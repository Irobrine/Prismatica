package desktop.feed

import android.content.FilePrefs
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import desktop.data.extras.OwnBestParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** DesktopFeed controller: loading/start times, preload window, pause/away, like/notForMe/playWhole and cleanup. */
class DesktopFeedTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun song(id: String, artist: String = "Artist $id", sec: Int = 200) =
        Song(id, "Title $id", listOf(ArtistRef(artist, "UC$artist")), durationSec = sec)

    private fun songs(vararg list: Song) = DesktopFeedSongs(
        newToYou = { list.toList() },
        shuffle = { it },
        shufflePlaylists = { it },
        onLog = {},
    )

    private fun await(what: String, timeoutMs: Long = 4_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    private class FakeAudio : FeedAudio {
        override var onFailed: (String) -> Unit = {}
        override var onPlaying: (Boolean) -> Unit = {}
        @Volatile var lastWanted: List<FeedAudio.Want> = emptyList()
        @Volatile var lastPlay: Boolean? = null
        val shows = java.util.concurrent.CopyOnWriteArrayList<Pair<List<FeedAudio.Want>, Boolean>>()
        @Volatile var muted: Boolean? = null
        @Volatile var released = 0
        override val held: Set<String> get() = lastWanted.map { it.song.id }.toSet()
        override fun setMuted(muted: Boolean) { this.muted = muted }
        override fun show(wanted: List<FeedAudio.Want>, play: Boolean) {
            lastWanted = wanted
            lastPlay = play
            shows += wanted to play
            onPlaying(play && wanted.isNotEmpty())
        }
        override fun release() {
            released++
            lastWanted = emptyList()
            lastPlay = false
            onPlaying(false)
        }
    }

    private fun makeEvents(): Pair<DesktopFeed.Callbacks, MutableList<String>> {
        val events = mutableListOf<String>()
        val cb = DesktopFeed.Callbacks(
            onLike = { events += "like:${it.id}" },
            onDislike = { events += "dislike:${it.id}" },
            onPlayWhole = { events += "whole:${it.id}" },
            onPauseMain = { events += "pauseMain" },
        )
        return cb to events
    }

    @Test fun cardsGetTheirStartFromOwnBestPartHeatChorusAndFallback() {
        val parts = OwnBestParts(FilePrefs(File(tmp.root, "best_part_mine.json")))
        parts.set("mine", 12_000L)
        val lines = listOf(
            LyricLine(10_000, "Here it comes"), LyricLine(30_000, "Verse line"), LyricLine(50_000, "Another verse"),
            LyricLine(70_000, "Here it comes"), LyricLine(90_000, "Bridge"), LyricLine(130_000, "Here it comes"),
        )
        val audio = FakeAudio()
        val s = listOf(song("mine"), song("heat"), song("chorus"), song("plain"))
        val controller = DesktopFeed(
            songs = songs(*s.toTypedArray()),
            audio = audio,
            ownBestParts = parts,
            bestPart = { if (it.id == "heat") 80_000L else null },
            chorus = { if (it.id == "chorus" || it.id == "plain") lines else null },
            autoLoad = true,
        )
        try {
            await("cards") { controller.cards.value.size == 4 }
            // The controller resolves the current card and the next two ahead; show the third to reach the fourth.
            controller.show(2)
            await("cards and starts") { controller.cards.value.all { it.startMs != null } }
            val byId = controller.cards.value.associate { it.song.id to it.startMs }
            assertEquals(12_000L, byId["mine"])
            assertEquals(79_000L, byId["heat"])
            assertEquals(69_750L, byId["chorus"])
            // The chorus lines repeat for "plain" too: it gets the same snapped chorus start.
            assertEquals(69_750L, byId["plain"])
        } finally {
            controller.close()
        }

        // No own, heat or chorus at all: 30% into the song (200 s -> 60 s).
        val plainAudio = FakeAudio()
        val plain = DesktopFeed(songs = songs(song("only")), audio = plainAudio, autoLoad = true)
        try {
            await("default start") { plain.cards.value.singleOrNull()?.startMs != null }
            assertEquals(60_000L, plain.cards.value.single().startMs)
        } finally {
            plain.close()
        }
    }

    @Test fun preloadWindowShowsTheCurrentAndNextAndDataSaverOnlyCurrent() {
        val audio = FakeAudio()
        val s = (1..4).map { song("s$it") }
        val controller = DesktopFeed(songs = songs(*s.toTypedArray()), audio = audio, autoLoad = true)
        try {
            await("window current+next") {
                controller.cards.value.size == 4 && audio.lastWanted.map { it.song.id } == listOf("s1", "s2") && audio.lastPlay == true
            }
            controller.show(2)
            await("window moved") { audio.lastWanted.map { it.song.id } == listOf("s3", "s4") }
            assertEquals(2, controller.current.value)
            assertEquals(setOf("s3", "s4"), audio.held)
        } finally {
            controller.close()
        }

        val savingAudio = FakeAudio()
        val saving = DesktopFeed(songs = songs(*s.toTypedArray()), audio = savingAudio, dataSaving = { true }, autoLoad = true)
        try {
            await("data saver window") {
                saving.cards.value.size == 4 && savingAudio.lastWanted.map { it.song.id } == listOf("s1")
            }
        } finally {
            saving.close()
        }
    }

    @Test fun pauseAndAwayStopMuteAndResumeTheCard() {
        val audio = FakeAudio()
        val controller = DesktopFeed(songs = songs(song("s1"), song("s2")), audio = audio, autoLoad = true)
        try {
            await("playing") { controller.cards.value.size == 2 && audio.lastPlay == true && controller.playing.value }
            controller.togglePause()
            assertTrue(controller.paused.value)
            assertFalse(controller.playing.value)
            assertEquals(false, audio.lastPlay)
            controller.togglePause()
            assertFalse(controller.paused.value)
            assertEquals(true, audio.lastPlay)
            controller.away(true)
            assertEquals(true, audio.muted)
            assertEquals(false, audio.lastPlay)
            assertFalse(controller.playing.value)
            controller.away(false)
            assertEquals(false, audio.muted)
            assertEquals(true, audio.lastPlay)
        } finally {
            controller.close()
        }
    }

    @Test fun notForMeRemovesTheCardCallsTheDislikeAndShowsTheNext() {
        val (cb, events) = makeEvents()
        val audio = FakeAudio()
        val s = (1..3).map { song("s$it") }
        val controller = DesktopFeed(songs = songs(*s.toTypedArray()), audio = audio, callbacks = cb, autoLoad = true)
        try {
            await("3 cards") { controller.cards.value.size == 3 && audio.lastWanted.size == 2 }
            controller.show(1)
            await("second card") { audio.lastWanted.firstOrNull()?.song?.id == "s2" }
            controller.notForMe(s[1])
            assertEquals(listOf("s1", "s3"), controller.cards.value.map { it.song.id })
            assertTrue(events.contains("dislike:s2"))
            controller.notForMe(s[2])
            assertEquals(listOf("s1"), controller.cards.value.map { it.song.id })
            assertEquals(0, controller.current.value)
            assertTrue(events.contains("dislike:s3"))
        } finally {
            controller.close()
        }
    }

    @Test fun likeAndPlayWholeGoThroughCallbacksAndPlayWholeStopsTheFeed() {
        val (cb, events) = makeEvents()
        val audio = FakeAudio()
        val s = listOf(song("s1"), song("s2"))
        val controller = DesktopFeed(songs = songs(*s.toTypedArray()), audio = audio, callbacks = cb, autoLoad = true)
        try {
            await("loaded") { controller.cards.value.size == 2 && audio.lastPlay == true }
            controller.like(s[0])
            assertTrue(events.contains("like:s1"))
            controller.playWhole(s[0])
            assertTrue(events.contains("whole:s1"))
            assertTrue(audio.released >= 1)
            assertFalse(controller.playing.value)
            val showsBefore = audio.shows.size
            controller.show(1)
            controller.togglePause()
            controller.addMore()
            assertEquals("nothing applies after playWhole", showsBefore, audio.shows.size)
        } finally {
            controller.close()
        }
    }

    @Test fun failedCardsAreTrackedAndEmptyOfflineStatesFollowTheNetwork() {
        val audio = FakeAudio()
        val controller = DesktopFeed(songs = songs(song("s1")), audio = audio, autoLoad = true)
        try {
            await("loaded") { controller.cards.value.size == 1 && audio.lastPlay == true }
            audio.onFailed("s1")
            assertTrue("s1" in controller.failed.value)
        } finally {
            controller.close()
        }

        val offlineAudio = FakeAudio()
        val offline = DesktopFeed(songs = songs(), audio = offlineAudio, online = { false }, autoLoad = true)
        try {
            await("offline") { offline.loading.value == DesktopFeed.Loading.OFFLINE }
            assertTrue(offline.cards.value.isEmpty())
        } finally {
            offline.close()
        }

        val emptyAudio = FakeAudio()
        val empty = DesktopFeed(songs = songs(), audio = emptyAudio, online = { true }, autoLoad = true)
        try {
            await("empty") { empty.loading.value == DesktopFeed.Loading.EMPTY }
            assertTrue(empty.cards.value.isEmpty())
        } finally {
            empty.close()
        }

    }

    @Test fun addMoreRefillsAfterEmpty() {
        var calls = 0
        val source = DesktopFeedSongs(
            newToYou = { emptyList() },
            startingSongs = { if (calls++ == 0) emptyList() else listOf(listOf(song("late", "Late"))) },
            shuffle = { it },
            onLog = {},
        )
        val audio = FakeAudio()
        val controller = DesktopFeed(songs = source, audio = audio, autoLoad = true)
        try {
            await("empty first") { controller.loading.value == DesktopFeed.Loading.EMPTY }
            controller.addMore()
            await("late card") { controller.cards.value.map { it.song.id } == listOf("late") && controller.loading.value == DesktopFeed.Loading.READY }
        } finally {
            controller.close()
        }
    }

    @Test fun closeReleasesAudioAndIsIdempotent() {
        val audio = FakeAudio()
        val controller = DesktopFeed(songs = songs(song("s1")), audio = audio, autoLoad = true)
        await("loaded") { controller.cards.value.size == 1 }
        controller.close()
        controller.close()
        assertEquals(1, audio.released)
    }
}
