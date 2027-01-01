package desktop.sync

import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.BehaviorPrefs
import desktop.data.DesktopDatabase
import desktop.data.PlayHistory
import desktop.player.PlayerState
import desktop.player.QueueSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Desktop-originated plays carry the phone's source and taste-exclusion attribution into play_events (and so sync). */
class PlayHistoryAttributionTest {
    @get:Rule val tmp = TemporaryFolder()

    private val song = Song("aaaaaaaaaaa", "Made-up song", listOf(ArtistRef("Band", "UCmadeup")), durationSec = 200)

    @Test
    fun desktopPlaysCarryQueueSourceSmartAndExcluded() {
        val db = DesktopDatabase.open(File(tmp.newFolder("db"), "prism.db"))
        try {
            var clock = 0L
            var wall = 1_700_000_000_000L
            val history = PlayHistory(
                db, { BehaviorPrefs() },
                elapsedMs = { clock }, now = { wall },
                excluded = { _, source -> source.originId == "PLbad" },
            )
            fun state(queueSource: QueueSource, smartPicks: Set<Int> = emptySet(), djOn: Boolean = false, key: Long) = PlayerState(
                queue = listOf(song), index = 0, playing = true, durationMs = 200_000, playKey = key,
                queueSource = queueSource, smartPicks = smartPicks, djOn = djOn,
            )
            // A playlist left out of taste: source "playlist", excluded true.
            val playlist = QueueSource(QueueSource.Kind.PLAYLIST, "PLx", "List", originId = "PLbad")
            history.onState(state(playlist, key = 1))
            clock += 15_000; wall += 15_000
            history.onState(state(playlist, key = 1).copy(playing = false))
            // A Smart Shuffle pick: source "smart", not excluded.
            history.onState(state(QueueSource(QueueSource.Kind.ALBUM, "MPREb_x", "Album", originId = "MPREb_x"), smartPicks = setOf(0), key = 2))
            clock += 15_000; wall += 15_000
            history.onState(state(QueueSource(QueueSource.Kind.ALBUM, "MPREb_x", "Album", originId = "MPREb_x"), smartPicks = setOf(0), key = 2).copy(playing = false))
            // DJ mode: source "dj".
            history.onState(state(QueueSource(QueueSource.Kind.LIST, id = "x"), djOn = true, key = 3))
            clock += 15_000; wall += 15_000
            history.close()

            val plays: List<PlayEventEntity> = runBlocking { db.db.plays().eventsSince(0) }.sortedBy { it.timestamp }
            assertEquals(3, plays.size)
            assertEquals("playlist", plays[0].source)
            assertTrue(plays[0].excluded)
            assertEquals("smart", plays[1].source)
            assertFalse(plays[1].excluded)
            assertEquals("dj", plays[2].source)
        } finally {
            db.close()
        }
    }
}
