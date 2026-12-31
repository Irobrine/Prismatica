package desktop.data

import com.prism.music.data.db.SleepVoteEntity
import com.prism.music.data.db.SongAnalysisEntity
import com.prism.music.data.db.SongAutoTagEntity
import com.prism.music.data.db.SongEntity
import com.prism.music.data.db.SongSignalEntity
import desktop.scan.analysis.DesktopAnalysisDao
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The new AnalysisDao over the existing schema: rows round-trip and the forwarding desktop DAO follows the holder. */
class AnalysisDaoTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun open() = DesktopDatabase.open(File(tmp.newFolder(), "prism.db"))

    private fun song(id: String, title: String, artist: String = "Some Artist") = SongEntity(
        id = id, title = title, artistName = artist, artistId = null, albumTitle = null, albumId = null, durationSec = 200,
        thumbnail = null,
    )

    private fun analysis(id: String) = SongAnalysisEntity(
        songId = id, algorithmVersion = 4, taggerId = "yamnet", taggerVersion = 1, analyzedAt = 123L,
        featuresJson = "{}", scores = byteArrayOf(1, 2, 3), embedding = byteArrayOf(-1, 0, 1), sleepScore = 72,
    )

    @Test
    fun analysisRowsRoundTrip() = open().use { db ->
        runBlocking {
            val dao = db.db.analysis()
            db.write { it.songs().upsert(song("s1", "Calm Song")) }
            dao.put(analysis("s1"))
            assertEquals(72, dao.get("s1")!!.sleepScore)
            assertEquals("Calm Song", db.db.songs().get("s1")!!.title)
            assertArrayEquals(byteArrayOf(1, 2, 3), dao.get("s1")!!.scores)
            assertArrayEquals(byteArrayOf(-1, 0, 1), dao.get("s1")!!.embedding)
            assertEquals(1, dao.count())
            assertEquals(listOf("s1"), dao.getAll(listOf("s1")).map { it.songId })
            assertEquals(listOf("s1"), dao.versions().map { it.songId })
            assertEquals(listOf("s1"), dao.all().map { it.songId })

            val now = 1_000L
            dao.replaceMachineTags("s1", listOf(
                SongAutoTagEntity("s1", "instrument:piano", "INSTRUMENT", 0.8f, "yamnet:1", 0, now),
                SongAutoTagEntity("s1", "instrument:strings", "INSTRUMENT", 0.15f, "yamnet:1", 1, now),
                SongAutoTagEntity("s1", "mood:tender", "MOOD", 0.2f, "yamnet:1", 1, now),
            ))
            assertEquals(3, dao.tags("s1").size)
            assertEquals(3, dao.tagsFlow("s1").first().size)
            assertEquals(2, dao.reviewCount().first())
            assertEquals("s1", dao.toReview(10).first().songId)
            assertNotNull(dao.toReview(10).first().title)
            // A listener's decisions outlive re-analysis; the old review guesses are replaced.
            dao.setStatus("s1", "instrument:strings", 2, now)
            dao.replaceMachineTags("s1", listOf(
                SongAutoTagEntity("s1", "instrument:piano", "INSTRUMENT", 0.8f, "yamnet:1", 0, now),
                SongAutoTagEntity("s1", "instrument:strings", "INSTRUMENT", 0.2f, "yamnet:1", 1, now),
                SongAutoTagEntity("s1", "mood:tender", "MOOD", 0.2f, "yamnet:1", 1, now),
            ))
            val after = dao.tags("s1").associateBy { it.tag }
            assertEquals(2, after.getValue("instrument:strings").status)
            assertEquals(1, dao.deleteByTag("mood:tender"))

            dao.putVote(SleepVoteEntity("s1", 1, now))
            assertEquals(1, dao.vote("s1"))
            assertEquals(listOf("s1"), dao.votes().map { it.songId })
            dao.clearVote("s1")
            assertNull(dao.vote("s1"))

            dao.bump("s1", queued = 2, sleepSkips = 1)
            dao.bump("s1", sleepFinishes = 3)
            val signal = dao.signal("s1")!!
            assertEquals(SongSignalEntity("s1", 2, 1, 3, signal.updatedAt), signal)
            assertEquals(listOf("s1"), dao.signals().map { it.songId })
        }
    }

    @Test
    fun forwardingDaoUsesTheDatabaseHolderAndLiveFlows() = open().use { db ->
        val dao = DesktopAnalysisDao(db)
        runBlocking {
            db.write { it.songs().upsert(song("s2", "Forwarded Song")) }
            dao.put(analysis("s2"))
            dao.replaceMachineTags("s2", listOf(
                SongAutoTagEntity("s2", "mood:tender", "MOOD", 0.2f, "yamnet:1", 1, 10L),
            ))
            assertEquals("s2", dao.get("s2")!!.songId)
            assertEquals(1, dao.count())
            assertEquals(1, dao.reviewCount().first())
            assertEquals("Forwarded Song", dao.toReview(5).single().title)
            dao.setStatus("s2", "mood:tender", 2, 20L)
            assertEquals(0, dao.reviewCount().first())
            dao.bump("s2", queued = 1)
            assertEquals(1, dao.signal("s2")!!.queued)
            dao.putVote(SleepVoteEntity("s2", 1, 10L))
            assertEquals(1, dao.vote("s2"))
            assertTrue(dao.deleteByTag("mood:tender") == 1)
        }
    }
}
