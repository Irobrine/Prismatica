package com.prism.music

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.Song
import com.prism.music.playback.HistoryShuffleOrder
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.playback.toMediaItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Regression tests for playback/queue bug fixes:
 * - Offline tap with keepShuffle plays the tapped song instead of a random song.
 * - Add to queue while shuffled (with autoplay ahead, inside autoplay, or in a pre-fetched Radio).
 * - Tapping a song in Queue while shuffled jumps to it in the existing shuffle order instead of repopulating Up Next.
 */
@RunWith(RobolectricTestRunner::class)
class QueueFixesTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer

    private fun songs(vararg ids: String) = ids.map { Song(it, "Song $it", durationSec = 200) }

    private fun playOrderIds(): List<String> {
        val t = player.currentTimeline
        val out = mutableListOf<String>()
        var i = t.getFirstWindowIndex(player.shuffleModeEnabled)
        while (i != C.INDEX_UNSET && out.size < t.windowCount) {
            out += player.getMediaItemAt(i).mediaId
            i = t.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        }
        return out
    }

    private fun upcomingIds(): List<String> {
        val t = player.currentTimeline
        val out = mutableListOf<String>()
        var i = t.getNextWindowIndex(player.currentMediaItemIndex, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        while (i != C.INDEX_UNSET && out.size < t.windowCount) {
            out += player.getMediaItemAt(i).mediaId
            i = t.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        }
        return out
    }

    private fun playedIds(): List<String> {
        val t = player.currentTimeline
        val out = mutableListOf<String>()
        var i = t.getPreviousWindowIndex(player.currentMediaItemIndex, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        while (i != C.INDEX_UNSET && out.size < t.windowCount) {
            out += player.getMediaItemAt(i).mediaId
            i = t.getPreviousWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        }
        return out.asReversed()
    }

    private fun setKeepShuffle(on: Boolean) {
        runBlocking { c.settings.setKeepShuffle(on) }
        runBlocking { withTimeout(10_000) { c.settings.flow.first { it.behavior.keepShuffle == on } } }
        runBlocking { withTimeout(10_000) { c.settings.stored.first { it.behavior.keepShuffle == on } } }
    }

    @Before fun setUp() {
        runBlocking { c.settings.editNow { it.clear() } }
        player = ExoPlayer.Builder(app).build()
        player.setShuffleOrder(HistoryShuffleOrder(IntArray(0)) { player.currentMediaItemIndex })
        c.player.testPlayer = player
        c.player.testOffline = false
        c.queue.smartShuffle.value = false
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
    }

    @After fun tearDown() {
        c.player.testOffline = false
        c.player.testPlayer = null
        player.release()
        c.queue.smartShuffle.value = false
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    // --------------------------------------------------------- Bug 1: Offline tap with keepShuffle

    @Test fun offlineTapWithKeepShufflePlaysTheTappedSongNotARandomOne() {
        setKeepShuffle(true)
        // Previous queue was shuffled.
        c.player.playQueue(songs("prev0", "prev1", "prev2"), 0, QueueSource(QueueKind.PLAYLIST, "Prev"), shuffle = true)
        assertTrue(player.shuffleModeEnabled)

        // Now offline: tap a specific offline-available song in Library -> Songs (shuffle = false).
        c.player.testOffline = true
        val library = (0 until 20).map { Song("${Song.LOCAL_PREFIX}lib$it", "Lib $it", durationSec = 200) }
        // Repeat several times so a random pick would almost certainly fail.
        repeat(10) { round ->
            val pick = (round * 2) % library.size
            c.player.playQueue(library, pick, QueueSource(QueueKind.LIBRARY, "Songs $round"), shuffle = false)
            assertEquals("tapped song must start even offline with keepShuffle", "${Song.LOCAL_PREFIX}lib$pick", player.currentMediaItem?.mediaId)
            assertTrue("keepShuffle still keeps shuffle enabled for the rest", player.shuffleModeEnabled)
        }
    }

    // --------------------------------------------------------- Bug 2: addToQueue while shuffled / autoplay / radio

    @Test fun addToQueueWhileShuffledWithAutoplayAheadPlacesBeforeAutoplayEvenWhenLastRawSongPlayed() {
        // Queue: s0..s4 (original list), a0..a1 (autoplay at index 5..6).
        // Shuffle order: [s4, s2, s0 (playing), s1, s3, a0, a1] — note raw index 4 (auto - 1) was ALREADY played!
        val all = songs("s0", "s1", "s2", "s3", "s4", "a0", "a1")
        player.setMediaItems(all.map { it.toMediaItem() }, 0, 0)
        player.setShuffleOrder(HistoryShuffleOrder(intArrayOf(4, 2, 0, 1, 3, 5, 6)) { player.currentMediaItemIndex })
        player.shuffleModeEnabled = true
        c.queue.source.value = QueueSource(QueueKind.PLAYLIST, "My List")
        c.queue.autoplayStart.value = 5

        c.player.addToQueue(songs("q1"), null)
        assertEquals("autoplayStart shifted by 1", 6, c.queue.autoplayStart.value)
        assertEquals(listOf("s4", "s2", "s0", "s1", "s3", "q1", "a0", "a1"), playOrderIds())

        // Adding a second song lands right after q1, still before autoplay.
        c.player.addToQueue(songs("q2"), null)
        assertEquals("autoplayStart shifted by 2", 7, c.queue.autoplayStart.value)
        assertEquals(listOf("s4", "s2", "s0", "s1", "s3", "q1", "q2", "a0", "a1"), playOrderIds())
    }

    @Test fun addToQueueWhileShuffledAndAlreadyInAutoplayPlacesAfterCurrentAndQueued() {
        // Queue: s0, s1 (original), a0, a1, a2 (autoplay starting at 2). Currently playing a0 (index 2).
        val all = songs("s0", "s1", "a0", "a1", "a2")
        player.setMediaItems(all.map { it.toMediaItem() }, 2, 0)
        player.setShuffleOrder(HistoryShuffleOrder(intArrayOf(1, 0, 2, 3, 4)) { player.currentMediaItemIndex })
        player.shuffleModeEnabled = true
        c.queue.source.value = QueueSource(QueueKind.PLAYLIST, "My List")
        c.queue.autoplayStart.value = 2

        c.player.addToQueue(songs("q1"), null)
        c.player.addToQueue(songs("q2"), null)
        assertEquals(listOf("q1", "q2", "a1", "a2"), upcomingIds())
    }

    @Test fun addToQueueInPrefetchedRadioInsertsAfterCurrentAndQueuedNotAtEndOfRadio() {
        val radio = songs("r0", "r1", "r2", "r3", "r4")
        c.player.playQueue(radio, 0, QueueSource(QueueKind.RADIO, "Song Radio"), shuffle = false)
        assertEquals(-1, c.queue.autoplayStart.value)

        c.player.addToQueue(songs("q1"), null)
        c.player.addToQueue(songs("q2"), null)
        assertEquals(listOf("q1", "q2", "r1", "r2", "r3", "r4"), upcomingIds())
    }

    @Test fun addToQueueInShuffledPrefetchedRadioInsertsAfterCurrentAndQueued() {
        val radio = songs("r0", "r1", "r2", "r3", "r4")
        player.setMediaItems(radio.map { it.toMediaItem() }, 0, 0)
        player.setShuffleOrder(HistoryShuffleOrder(intArrayOf(0, 3, 1, 4, 2)) { player.currentMediaItemIndex })
        player.shuffleModeEnabled = true
        c.queue.source.value = QueueSource(QueueKind.RADIO, "Song Radio")
        c.queue.autoplayStart.value = -1

        c.player.addToQueue(songs("q1"), null)
        c.player.addToQueue(songs("q2"), null)
        assertEquals(listOf("q1", "q2", "r3", "r1", "r4", "r2"), upcomingIds())
    }

    // --------------------------------------------------------- Bug 3: skipTo while shuffled

    @Test fun skipToWhileShuffledJumpsInExistingOrderWithoutRepopulatingUpNext() {
        // Shuffle order: [A(0), B(1), C(2), D(3), E(4), F(5)], playing A(0).
        val all = songs("A", "B", "C", "D", "E", "F")
        player.setMediaItems(all.map { it.toMediaItem() }, 0, 0)
        player.setShuffleOrder(HistoryShuffleOrder(intArrayOf(0, 1, 2, 3, 4, 5)) { player.currentMediaItemIndex })
        player.shuffleModeEnabled = true
        runBlocking { c.settings.setQueueTapSkips(true); kotlinx.coroutines.withTimeout(5_000) { c.settings.flow.first { it.behavior.queueTapSkips } } }

        // Tap E (index 4) in Queue sheet.
        c.player.skipTo(4)

        assertEquals("E", player.currentMediaItem?.mediaId)
        assertEquals("only F remains in Up Next (B, C, D moved to Played)", listOf("F"), upcomingIds())
        assertEquals("A..D are now in Played", setOf("A", "B", "C", "D"), playedIds().toSet())
    }
}
