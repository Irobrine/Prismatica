package desktop.data

import com.prism.music.data.db.HistoryRow
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** History's database removal/Undo, searching, the ListeningData fallback and day groupings. */
class HistoryDataTest {
    @get:Rule val tmp = TemporaryFolder()

    private var db: DesktopDatabase? = null

    @After fun close() {
        db?.close()
    }

    private fun openDb(): DesktopDatabase =
        DesktopDatabase.open(File(tmp.newFolder("db"), "prism.db")).also { db = it }

    private val songA = Song("songA", "Glass Hours", listOf(ArtistRef("Lumen Bay")), durationSec = 200)
    private val songB = Song("songB", "Late Drive", listOf(ArtistRef("Rue Laurel")), durationSec = 180)

    private fun seed(database: DesktopDatabase, events: List<PlayEventEntity>) = runBlocking {
        database.write { db ->
            db.songs().upsert(songA.toEntity().copy(lastPlayed = 2_000))
            db.songs().upsert(songB.toEntity())
            events.forEach { db.plays().insert(it) }
        }
    }

    private fun eventsOf(database: DesktopDatabase) = runBlocking {
        database.read { it.plays().eventsSince(0) }
    }

    @Test fun databaseHistoryListsSearchesAndRemovesWithUndoInTransactions() = runBlocking {
        val database = openDb()
        seed(database, listOf(
            PlayEventEntity(songId = "songA", timestamp = 1_000, playedMs = 60_000),
            PlayEventEntity(songId = "songA", timestamp = 2_000, playedMs = 60_000),
            PlayEventEntity(songId = "songB", timestamp = 3_000, playedMs = 60_000),
        ))
        val history = DatabaseHistory(database)
        assertTrue(history.canRemove)
        val rows = history.rows(10).first()
        assertEquals(listOf("songB", "songA", "songA"), rows.map { it.song.id })
        assertEquals(2_000L, history.rows(10).first().first { it.song.id == "songA" }.playedAt)

        // Full-history search matches words anywhere, without minding accents or case.
        assertEquals(listOf("songA", "songA"), history.search("lumen", 10).map { it.song.id })
        assertEquals(listOf("songB"), history.search("LATE", 10).map { it.song.id })
        assertEquals(emptyList<String>(), history.search("zzz", 10).map { it.song.id })
        assertEquals(listOf("songB", "songA"), history.allSongs("").map { it.id })
        assertEquals(listOf("songA"), history.allSongs("glass").map { it.id })

        // Removing one play updates the song's "last played" to its previous play, and keeps the row for Undo.
        val latestA = rows.first { it.song.id == "songA" }
        val removed = history.remove(listOf(latestA.eventId))
        assertNotNull(removed)
        assertEquals(1, removed!!.count)
        assertEquals(2_000L, removed.lastPlayed["songA"])
        assertEquals(1_000L, database.read { it.songs().get("songA")!!.lastPlayed })
        assertEquals(listOf("songB", "songA"), history.rows(10).first().map { it.song.id })

        history.restore(removed)
        assertEquals(listOf("songB", "songA", "songA"), history.rows(10).first().map { it.song.id })
        assertEquals(2_000L, database.read { it.songs().get("songA")!!.lastPlayed })

        // Remove all plays of a song in one go.
        val allA = history.removeAllOfSong("songA")
        assertNotNull(allA)
        assertEquals(2, allA!!.count)
        assertTrue(history.rows(10).first().none { it.song.id == "songA" })
        history.restore(allA)
        assertEquals(3, history.rows(10).first().size)
        assertNull(history.remove(emptyList()))
        assertNull(history.removeAllOfSong("no-such-song"))
    }

    @Test fun listeningFallbackIsReadOnlyAndSearchable() = runBlocking {
        val played = listOf(
            Played(songA, 1_000, 60_000),
            Played(songB, 3_000, 60_000),
            Played(songA, 2_000, 60_000),
        )
        val listening = object : ListeningData {
            override suspend fun plays(since: Long): List<Played> = played
            override suspend fun liked(): List<Song> = emptyList()
        }
        val history = HistoryData.of(null, listening)
        assertFalse(history.canRemove)
        val rows = history.rows(10).first()
        assertEquals(listOf("songB", "songA", "songA"), rows.map { it.song.id })
        assertEquals(listOf("songB"), history.search("late", 10).map { it.song.id })
        assertEquals(listOf("songA"), history.allSongs("lumen").map { it.id })
        assertNull(history.remove(listOf(1L)))
        assertNull(history.removeAllOfSong("songA"))
    }

    private fun row(song: Song, at: Long, eventId: Long = at) =
        HistoryRow(playedAt = at, playedFor = 60_000, song = song.toEntity(), eventId = eventId)

    @Test fun historyByDayGroupsUnderHeadingsAndFoldsRepeatsInARow() {
        val calendar = Calendar.getInstance().apply {
            set(2026, Calendar.JUNE, 15, 12, 0, 0); set(Calendar.MILLISECOND, 0)
        }
        val now = calendar.timeInMillis
        fun daysAgo(days: Int, hour: Int = 10): Long {
            val c = calendar.clone() as Calendar
            c.timeInMillis = now
            c.add(Calendar.DAY_OF_YEAR, -days)
            c.set(Calendar.HOUR_OF_DAY, hour); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
            return c.timeInMillis
        }
        val today1 = daysAgo(0, 10)
        val today2 = daysAgo(0, 11)
        val yesterday = daysAgo(1)
        val threeDays = daysAgo(3)
        val tenDays = daysAgo(10)
        val rows = listOf(
            row(songA, today2, eventId = 4),
            row(songA, today1, eventId = 3),
            row(songB, yesterday, eventId = 2),
            row(songA, threeDays, eventId = 1),
            row(songB, tenDays, eventId = 0),
        )
        val days = historyByDay(rows, now = now)
        assertEquals(4, days.size)
        assertEquals("Today", days[0].first)
        assertEquals("the two plays of songA today fold into one row", 1, days[0].second.size)
        assertEquals(2, days[0].second.single().times)
        assertEquals(listOf(4L, 3L), days[0].second.single().ids)
        assertEquals("Yesterday", days[1].first)
        assertEquals(SimpleDateFormat("EEEE", Locale.getDefault()).format(Date(threeDays)), days[2].first)
        assertTrue(days[3].first.isNotBlank())
        assertTrue(days[3].first != "Today" && days[3].first != "Yesterday")
        assertTrue(days[3].first != days[2].first)
    }
}
