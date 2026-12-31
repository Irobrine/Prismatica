package desktop.anki

import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.db.VocabBookmarkStatus
import com.prism.music.data.db.bookmarkKey
import com.prism.music.data.db.graded
import com.prism.music.data.db.isDue
import com.prism.music.data.db.isMastered
import desktop.data.DesktopDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VocabBookmarksStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun entity(
        id: String = bookmarkKey("君", "きみ"),
        lemma: String = "君",
        reading: String = "きみ",
        meaning: String = "you",
        createdAt: Long = 1000L,
    ) = VocabBookmarkEntity(
        id = id,
        lemma = lemma,
        surface = lemma,
        reading = reading,
        meaning = meaning,
        partOfSpeech = "Noun",
        jlpt = "N5",
        pitchAccent = "[1] 頭高",
        contextLine = "君の名は",
        songId = "s1",
        songTitle = "夜に駆ける",
        songArtist = "YOASOBI",
        createdAt = createdAt,
    )

    @Test
    fun daoStoreRoundTripsThroughRoomDatabaseAndExports() = runBlocking {
        val file = File(tmp.newFolder("db"), "prism.db")
        val db = DesktopDatabase.open(file)
        try {
            val store = VocabBookmarksStore(db)
            assertTrue(store.all().isEmpty())
            store.put(entity())
            store.put(entity(id = bookmarkKey("夜", "よる"), lemma = "夜", reading = "よる", meaning = "night", createdAt = 2000L))

            assertEquals(2, store.all().size)
            assertEquals("夜", store.all().first().lemma) // newest first
            assertEquals("you", store.get(bookmarkKey("君", "きみ"))!!.meaning)
            assertEquals(setOf(bookmarkKey("夜", "よる"), bookmarkKey("君", "きみ")), store.idsFlow().first().toSet())
            val statuses = store.statusesFlow().first()
            assertEquals(2, statuses.size)
            assertTrue(statuses.all { it.mastery == VocabBookmarkEntity.MASTERY_LEARNING })

            store.updateReview(bookmarkKey("君", "きみ"), VocabBookmarkEntity.MASTERY_MASTERED, 3, 9999L)
            val updated = store.get(bookmarkKey("君", "きみ"))!!
            assertEquals(VocabBookmarkEntity.MASTERY_MASTERED, updated.mastery)
            assertEquals(3, updated.reviewCount)
            assertEquals(9999L, updated.nextReviewAt)
            assertTrue(updated.isMastered)
            assertFalse(updated.isDue(10_000L))
            assertTrue(store.statusesFlow().first().first { it.id == updated.id }.mastery == VocabBookmarkEntity.MASTERY_MASTERED)

            // A live flow follows the database.
            val live = withTimeout(5_000) { store.allFlow().first { it.size == 2 } }
            assertEquals(2, live.size)

            // Export from the store's bookmarks produces the same cards/TSV/APKG as the phone's mapping.
            val cards = AnkiExporter.fromBookmarks(store.all())
            assertEquals(2, cards.size)
            assertEquals("君", cards.first { it.word == "君" }.word)
            assertEquals("JLPT N5", cards.first { it.word == "君" }.jlpt)
            val outDir = tmp.newFolder("exports")
            val tsv = AnkiExporter.exportTsv("Prismatica::Saved", cards, File(outDir, "saved.tsv"))
            assertTrue(tsv.isFile)
            assertTrue(tsv.readText().startsWith("#separator:tab\n#html:false\n#deck:Prismatica::Saved\n#tags column:11\n"))
            val apkg = AnkiExporter.exportApkg("Prismatica::Saved", cards, File(outDir, "saved.apkg"))
            assertTrue(apkg.isFile)
            assertTrue(apkg.length() > 0)

            store.delete(bookmarkKey("夜", "よる"))
            assertEquals(1, store.all().size)
            assertNull(store.get(bookmarkKey("夜", "よる")))
            store.clearAll()
            assertTrue(store.all().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun memoryStoreFlowsAndEntityHelpersWork() = runBlocking {
        val store = MemoryVocabBookmarksStore()
        assertTrue(store.all().isEmpty())
        val item = entity()
        val id = bookmarkKey(item.lemma, item.reading)
        assertEquals(id, item.id)
        store.put(item)
        assertEquals(listOf(item), store.all())
        assertEquals(listOf(id), store.idsFlow().first())
        assertEquals(listOf(VocabBookmarkStatus(id, 0)), store.statusesFlow().first())
        store.updateReview(id, 1, 2, 500L)
        val updated = store.get(id)!!
        assertEquals(1, updated.mastery)
        assertEquals(2, updated.reviewCount)
        assertEquals(500L, updated.nextReviewAt)
        store.delete(id)
        assertTrue(store.all().isEmpty())

        // Graded schedule mirrors the phone's VocabBookmarkEntity.graded.
        val now = 1_000_000L
        val again = item.graded(0, now)
        assertEquals(VocabBookmarkEntity.MASTERY_LEARNING, again.mastery)
        assertEquals(0, again.reviewCount)
        assertEquals(now + 10 * 60 * 1000L, again.nextReviewAt)
        val good1 = item.graded(1, now)
        assertEquals(VocabBookmarkEntity.MASTERY_REVIEWING, good1.mastery)
        assertEquals(1, good1.reviewCount)
        assertEquals(now + 24L * 60 * 60 * 1000, good1.nextReviewAt)
        val mastered = item.copy(reviewCount = 4).graded(1, now)
        assertEquals(VocabBookmarkEntity.MASTERY_MASTERED, mastered.mastery)
        assertEquals(5, mastered.reviewCount)
        val instant = item.graded(2, now)
        assertEquals(VocabBookmarkEntity.MASTERY_MASTERED, instant.mastery)
        assertEquals(now + 60L * 24 * 60 * 60 * 1000, instant.nextReviewAt)
    }

    @Test
    fun appContainerExposesRepositoryAndStatusFlow() = runBlocking {
        val store = MemoryVocabBookmarksStore()
        val container = com.prism.music.AppContainer(vocabStore = store)
        val item = entity()
        container.vocabBookmarks.put(item)
        assertEquals(1, container.vocabBookmarks.all().size)
        assertTrue(withTimeout(5_000) {
            while (container.vocabBookmarks.statusesFlow().value.isEmpty()) {
                kotlinx.coroutines.delay(10)
            }
            container.vocabBookmarks.statusesFlow().value.single().id == item.id
        })
        container.vocabBookmarks.delete(item.id)
        assertTrue(container.vocabBookmarks.all().isEmpty())
    }
}
