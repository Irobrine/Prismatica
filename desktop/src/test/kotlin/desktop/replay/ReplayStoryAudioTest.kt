package desktop.replay

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.prism.music.data.StoryPart
import com.prism.music.data.model.Song
import desktop.player.Decoder
import desktop.player.NullOutput
import desktop.player.PcmChunk
import desktop.player.Track
import desktop.player.TrackOpener
import desktop.replay.ui.DesktopStoryAudio
import desktop.replay.ui.DesktopStoryAudioFactory
import desktop.replay.ui.StoryAudio
import desktop.replay.ui.StoryAudioFactory
import desktop.replay.ui.StoryTags
import desktop.replay.ui.StoryView
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The story's own sound: best-part start/loop, mute, off-screen pause, release, and the UI's mute/now-playing/handoff. */
@OptIn(ExperimentalTestApi::class)
class ReplayStoryAudioTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private class ToneDecoder(override val sampleRate: Int = 48000, durationMs: Long = 1_000) : Decoder {
        override val channels = 2
        override val durationFrames = sampleRate * durationMs / 1000
        override val codec = "tone"
        @Volatile var seeks = 0
        private var pos = 0L
        override fun seek(frame: Long) {
            seeks++
            pos = frame.coerceIn(0, durationFrames)
        }
        override fun read(): PcmChunk? {
            if (pos >= durationFrames) return null
            val n = minOf(480L, durationFrames - pos).toInt()
            val data = FloatArray(n * 2) { 0.05f }
            val chunk = PcmChunk(data, n, pos)
            pos += n
            return chunk
        }
        override fun close() {}
    }

    private class FakeOpener(private val make: () -> Decoder) : TrackOpener {
        val opens = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Long>>()
        override fun open(song: Song, startMs: Long, key: Long): Track {
            opens += song.id to startMs
            val d = make()
            if (startMs > 0) d.seek(startMs * d.sampleRate / 1000)
            return Track(key, d, "tone")
        }
    }

    private fun await(what: String, timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(10)
        }
    }

    @Test fun desktopStoryAudioStartsAtBestPartLoopsMutesPausesAndReleases() {
        val out = NullOutput(paced = true, speed = 16.0)
        val decoder = ToneDecoder(durationMs = 1_000)
        val opener = FakeOpener { decoder }
        val audio = DesktopStoryAudio(opener, { out }, bestStart = { 200L })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val song = Song("s", "Made-up Song", durationSec = 200)
            audio.play(song, scope)
            await("opened") { opener.opens.isNotEmpty() }
            assertEquals("s" to 200L, opener.opens.first())
            assertEquals("s", audio.current?.id)
            await("writes") { out.written > 0 }
            await("looped") { decoder.seeks >= 2 }
            val engine = audio.engineForTest ?: error("no engine")
            audio.muted = true
            await("muted") { engine.volume == 0f }
            audio.muted = false
            await("unmuted") { engine.volume > 0f }
            audio.onScreen(false)
            await("paused off screen") { !engine.isPlaying }
            audio.onScreen(true)
            await("resumed on screen") { engine.isPlaying }
            audio.release()
            await("released") { !out.isOpen }
            assertNull(audio.current)
        } finally {
            scope.cancel()
            audio.release()
        }
    }

    @Test fun factoryPausesAndResumesMainOnlyWhenItWasPlaying() {
        var playing = true
        var pauses = 0
        var resumes = 0
        val factory = DesktopStoryAudioFactory(
            opener = FakeOpener { ToneDecoder() },
            output = { NullOutput() },
            isMainPlaying = { playing },
            pauseMainPlayer = { pauses++; playing = false },
            resumeMainPlayer = { resumes++; playing = true },
        )
        assertTrue(factory.pauseMain())
        assertEquals(1, pauses)
        assertFalse(playing)
        factory.resumeMain(true)
        assertEquals(1, resumes)
        assertTrue(playing)
        factory.resumeMain(false)
        assertEquals(1, resumes)
        playing = false
        assertFalse(factory.pauseMain())
        assertEquals(1, pauses)
        assertNotNull(factory.create())
    }

    private class FakeStoryAudio : StoryAudio {
        private var currentState by mutableStateOf<Song?>(null)
        override val current: Song? get() = currentState
        private var mutedState by mutableStateOf(false)
        override var muted: Boolean
            get() = mutedState
            set(v) { mutedState = v }
        override var onNoisy: () -> Unit = {}
        val played = mutableListOf<String>()
        val screen = mutableListOf<Boolean>()
        var released = 0
        override fun onScreen(on: Boolean) { screen += on }
        override fun play(song: Song, scope: CoroutineScope) {
            played += song.id
            currentState = song
        }
        override fun release() {
            released++
            currentState = null
        }
    }

    private class FakeStoryAudioFactory(var wasPlaying: Boolean = true) : StoryAudioFactory {
        val audio = FakeStoryAudio()
        var pauseCalls = 0
        val resumeCalls = mutableListOf<Boolean>()
        override fun create(): StoryAudio = audio
        override fun pauseMain(): Boolean {
            pauseCalls++
            return wasPlaying
        }
        override fun resumeMain(wasPlaying: Boolean) {
            resumeCalls += wasPlaying
        }
    }

    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)

    @Test fun storyPlaysSlideSongsShowsNowPlayingMuteAndResumesMainOnClose() {
        val story = ReplayFixtures.everySlide()
        val factory = FakeStoryAudioFactory(wasPlaying = true)
        rule.setContent {
            PrismDesktopTheme {
                var open by remember { mutableStateOf(true) }
                if (open) StoryView(story, onClose = { open = false }, onPlay = {}, autoAdvance = false, storyAudioFactory = factory)
            }
        }
        rule.waitUntil(5_000) { factory.audio.played.isNotEmpty() }
        assertEquals(1, factory.pauseCalls)
        assertEquals("s2", factory.audio.played.first())
        node(StoryTags.NOW_PLAYING).assertExists()
        node(StoryTags.MUTE).performClick()
        rule.waitUntil(5_000) { factory.audio.muted }
        // The next slide plays the song it maps to.
        node(StoryTags.STORY).performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitUntil(5_000) { factory.audio.played.size >= 2 }
        assertEquals("s3", factory.audio.played.last())
        node(StoryTags.CLOSE).performClick()
        rule.waitUntil(5_000) { factory.audio.released >= 1 }
        assertEquals(listOf(true), factory.resumeCalls)
        rule.waitForIdle()
        node(StoryTags.STORY).assertDoesNotExist()
    }

    @Test fun summaryPlayHandsOffAndDoesNotResumeTheOldQueue() {
        val story = ReplayFixtures.everySlide()
        val summary = story.parts.indexOf(StoryPart.SUMMARY)
        assertTrue(summary >= 0)
        val factory = FakeStoryAudioFactory(wasPlaying = true)
        var played: List<Song>? = null
        rule.setContent {
            PrismDesktopTheme {
                var open by remember { mutableStateOf(true) }
                if (open) StoryView(
                    story, onClose = { open = false }, onPlay = { played = it }, autoAdvance = false,
                    start = summary, storyAudioFactory = factory,
                )
            }
        }
        rule.waitUntil(5_000) { factory.audio.played.isNotEmpty() }
        node(StoryTags.PLAY).performClick()
        rule.waitUntil(5_000) { played != null }
        rule.waitUntil(5_000) { factory.audio.released >= 1 }
        rule.waitForIdle()
        assertTrue(played!!.isNotEmpty())
        assertTrue("the old queue must not resume after handoff: ${factory.resumeCalls}", factory.resumeCalls.isEmpty())
        node(StoryTags.STORY).assertDoesNotExist()
    }
}
