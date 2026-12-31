package desktop.data

import com.prism.music.data.db.LyricsEntity
import com.prism.music.data.db.ReleaseEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The phone's LyricsSearchDao and ReleaseDao over the existing v16 schema (no schema change). */
class DatabaseWave5DaoTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun open() = DesktopDatabase.open(File(tmp.newFolder(), "prism.db"))

    @Test
    fun lyricsSearchDaoFindsContentAndPagesByRowId() = open().use { db ->
        runBlocking {
            db.write { r ->
                r.lyrics().put(LyricsEntity("s1", "LRCLIB", true, "Hello wonderful world", 100))
                r.lyrics().put(LyricsEntity("s2", "Genius", true, "Another line with Hello", 200))
            }
            val hits = db.read { it.lyricsSearch().containing("wonder", 10) }
            assertEquals(1, hits.size)
            assertEquals("s1", hits.single().songId)
            assertTrue(hits.single().content.contains("wonder"))

            val page1 = db.read { it.lyricsSearch().savedAfter(0, 1) }
            assertEquals(1, page1.size)
            assertTrue(page1.single().row > 0)
            val page2 = db.read { it.lyricsSearch().savedAfter(page1.single().row, 10) }
            assertEquals(1, page2.size)
            assertEquals("s2", page2.single().songId)
            assertEquals("Genius", page2.single().source)
            assertEquals(200, page2.single().fetchedAt)
            assertTrue(page2.single().row > page1.single().row)

            // A REPLACE writes a new rowid above the others, as the phone's lyrics mode relies on.
            db.write { r -> r.lyrics().put(LyricsEntity("s1", "LRCLIB", true, "Hello updated", 300)) }
            val newest = db.read { it.lyricsSearch().savedAfter(page2.single().row, 10) }
            assertEquals(listOf("s1"), newest.map { it.songId })
            assertEquals("Hello updated", newest.single().content)
        }
    }

    @Test
    fun releaseDaoInsertsListsMarksNotifiedAndReadsFresh() = open().use { db ->
        runBlocking {
            val old = ReleaseEntity(
                id = "MPREb_old", artistId = "UCa", artistName = "Artist A", title = "Old Album", kind = "Album",
                year = 2010, releaseDate = "2010-01-01", thumbnail = null, playlistId = null, firstSeenAt = 10, baseline = false,
            )
            val baseline = ReleaseEntity(
                id = "MPREb_base", artistId = "UCa", artistName = "Artist A", title = "Back Catalogue", kind = "Album",
                year = 2020, releaseDate = "2020-01-01", thumbnail = null, playlistId = null, firstSeenAt = 20, baseline = true,
            )
            val fresh = ReleaseEntity(
                id = "MPREb_new", artistId = "UCb", artistName = "Artist B", title = "New Single", kind = "Single",
                year = 2026, releaseDate = "2026-05-05", thumbnail = "https://example.invalid/a.jpg", playlistId = "MPREb_new",
                firstSeenAt = 30, baseline = false,
            )
            db.write { r -> r.releases().insertAll(listOf(old, baseline, fresh, fresh)) }

            assertEquals(listOf("MPREb_old", "MPREb_base"), db.read { it.releases().idsFor("UCa") })
            val listed = db.read { it.releases().fresh(2000) }
            assertEquals(listOf("MPREb_new", "MPREb_old"), listed.map { it.id })
            val flow = db.read { it.releases().freshFlow(2000).first() }
            assertEquals(listOf("MPREb_new", "MPREb_old"), flow.map { it.id })
            // The year floor filters older releases.
            assertEquals(listOf("MPREb_new"), db.read { it.releases().fresh(2020) }.map { it.id })

            db.write { r -> r.releases().setNotified(listOf("MPREb_new"), 999) }
            val notified = db.read { it.releases().fresh(2020) }.first { it.id == "MPREb_new" }
            assertEquals(999, notified.notifiedAt)
            assertNotNull(db.read { it.releases().fresh(2026) }.firstOrNull { it.id == "MPREb_new" })
            // The baseline release never shows as fresh.
            assertTrue(db.read { it.releases().fresh(0) }.none { it.id == "MPREb_base" })
        }
    }
}
