package desktop.feed

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import desktop.player.AudioOutput
import desktop.player.Decoder
import desktop.player.PcmChunk
import desktop.player.Track
import desktop.player.TrackOpener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/** DefaultFeedAudio with a fake TrackOpener and a silent spy output: clips, preload, pause/resume, mute, failure, release. */
class FeedAudioTest {
    private fun song(id: String) = Song(id, "Title $id", listOf(ArtistRef("Artist $id", "UC$id")), durationSec = 200)

    private fun await(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    private class FakeDecoder(
        override val sampleRate: Int = 48_000,
        private val totalFrames: Long = sampleRate * 120L,
        private val chunkFrames: Int = 512,
    ) : Decoder {
        private var pos = 0L
        var closed = false
        override val channels = 2
        override val durationFrames: Long get() = totalFrames
        override val codec = "fake"
        override fun seek(frame: Long) { pos = frame.coerceIn(0, totalFrames) }
        override fun read(): PcmChunk? {
            if (pos >= totalFrames) return null
            val n = minOf(chunkFrames.toLong(), totalFrames - pos).toInt()
            val data = FloatArray(n * 2) { i -> if (i % 2 == 0) 0.25f else -0.25f }
            val c = PcmChunk(data, n, pos)
            pos += n
            return c
        }
        override fun close() { closed = true }
    }

    private class FakeOpener(
        private val failing: Set<String> = emptySet(),
        private val failingOnce: Set<String> = emptySet(),
    ) : TrackOpener {
        val opened = CopyOnWriteArrayList<Pair<String, Long>>()
        val forgets = CopyOnWriteArrayList<String>()
        private val onceFailed: MutableSet<String> = ConcurrentHashMap.newKeySet()
        override fun open(song: Song, startMs: Long, key: Long): Track {
            opened += song.id to startMs
            if (song.id in failing) throw IOException("won't open ${song.id}")
            if (song.id in failingOnce && onceFailed.add(song.id)) throw IOException("first try fails ${song.id}")
            val d = FakeDecoder()
            if (startMs > 0) d.seek(startMs * d.sampleRate / 1000L)
            return Track(key, d, "fake")
        }
        override fun forget(song: Song, refused: Boolean, unavailable: Boolean) { forgets += song.id }
    }

    /** A silent, clock-paced output that keeps the last block's peak and open/pause counts. */
    private class ProbeOutput(override val rate: Int = 48_000, private val speed: Double = 16.0) : AudioOutput {
        private val lock = Any()
        private var written = 0L
        private var played = 0L
        private var lastNs = System.nanoTime()
        private var open = false
        private var paused = false
        @Volatile var writeBlocks = 0
        @Volatile var lastPeak = 0f
        @Volatile var peak = 0f
        @Volatile var pauseCalls = 0
        @Volatile var resumeCalls = 0
        @Volatile var flushes = 0
        override val isOpen: Boolean get() = synchronized(lock) { open }
        override val deviceName = "probe"

        private fun advanceLocked() {
            val now = System.nanoTime()
            if (open && !paused) {
                val delta = ((now - lastNs) * rate * speed / 1_000_000_000.0).toLong()
                if (delta > 0) {
                    played = minOf(written, played + delta)
                    lastNs = now
                }
            } else {
                lastNs = now
            }
        }

        override fun open() = synchronized(lock) {
            open = true
            paused = false
            written = 0
            played = 0
            lastNs = System.nanoTime()
        }

        override fun write(data: FloatArray, frames: Int) {
            var p = 0f
            for (i in 0 until frames * 2) {
                val a = abs(data[i])
                if (a > p) p = a
            }
            while (true) {
                val wait = synchronized(lock) {
                    if (!open) throw IllegalStateException("closed")
                    advanceLocked()
                    !paused && written - played > rate / 10
                }
                if (!wait) break
                Thread.sleep(1)
            }
            synchronized(lock) {
                if (!open) throw IllegalStateException("closed")
                lastPeak = p
                if (p > peak) peak = p
                writeBlocks++
                written += frames
            }
        }

        override fun framesPlayed(): Long = synchronized(lock) { advanceLocked(); played }
        override fun queuedFrames(): Int = synchronized(lock) { advanceLocked(); (written - played).toInt().coerceAtLeast(0) }
        override fun flush() {
            synchronized(lock) {
                advanceLocked()
                played = written
                flushes++
            }
        }
        override fun pause() = synchronized(lock) {
            advanceLocked()
            if (!paused) pauseCalls++
            paused = true
        }
        override fun resume() = synchronized(lock) {
            advanceLocked()
            if (paused) resumeCalls++
            paused = false
        }
        override fun close() = synchronized(lock) { open = false }
    }

    @Test fun clipDecoderLimitsToTheClipAndLoopsContinuously() {
        val inner = FakeDecoder(sampleRate = 1_000, totalFrames = 120_000)
        inner.seek(10_000)
        val loop = ClipLoopDecoder(inner, startMs = 10_000, clipMs = FeedStart.CLIP_MS, loop = true)
        var frames = 0L
        var expectedStart = 0L
        var chunks = 0
        while (frames < 3 * 25_000L) {
            val c = loop.read() ?: break
            assertEquals(expectedStart, c.startFrame)
            expectedStart += c.frames
            frames += c.frames
            chunks++
        }
        assertEquals(3 * 25_000L, frames)
        assertTrue("it looped through chunks: $chunks", chunks > 3)

        val onceInner = FakeDecoder(sampleRate = 1_000, totalFrames = 120_000)
        onceInner.seek(10_000)
        val once = ClipLoopDecoder(onceInner, startMs = 10_000, clipMs = FeedStart.CLIP_MS, loop = false)
        var onceFrames = 0L
        while (true) {
            val c = once.read() ?: break
            assertEquals(onceFrames, c.startFrame)
            onceFrames += c.frames
        }
        assertEquals(FeedStart.CLIP_MS, onceFrames)

        // Seeking to 0 restarts the clip from its beginning.
        once.seek(0)
        val restarted = once.read()
        assertEquals(0L, restarted?.startFrame)
    }

    @Test fun showOpensAtStartMsPlaysWithPreloadAndSwitchesCards() {
        val opener = FakeOpener()
        val outputs = CopyOnWriteArrayList<ProbeOutput>()
        val playing = CopyOnWriteArrayList<Boolean>()
        val failed = CopyOnWriteArrayList<String>()
        val audio = DefaultFeedAudio(
            opener = opener,
            output = { ProbeOutput().also { outputs += it } },
            volume = { 0.8f },
            rampMs = 25,
            onFailed = { failed += it },
            onPlaying = { playing += it },
        )
        try {
            val s1 = song("s1")
            val s2 = song("s2")
            audio.show(listOf(FeedAudio.Want(s1, 30_000), FeedAudio.Want(s2, 60_000)), play = true)
            assertEquals(setOf("s1", "s2"), audio.held)
            await("both cards opened") {
                opener.opened.any { it.first == "s1" } && opener.opened.any { it.first == "s2" } && outputs.size == 2
            }
            assertEquals("s1" to 30_000L, opener.opened.first { it.first == "s1" })
            assertEquals("s2" to 60_000L, opener.opened.first { it.first == "s2" })
            await("first card sounding") {
                outputs.count { it.isOpen } == 1 &&
                    outputs.single { it.isOpen }.writeBlocks > 2 &&
                    outputs.single { it.isOpen }.peak > 0.01f &&
                    playing.lastOrNull() == true
            }
            val firstOutput = outputs.single { it.isOpen }
            val preloadedOutput = outputs.single { it !== firstOutput }
            // The preloaded next card is not opening its output until it becomes current.
            await("second card stays paused") { preloadedOutput.writeBlocks == 0 && !preloadedOutput.isOpen }

            // Switching cards releases the first and starts the preloaded second.
            audio.show(listOf(FeedAudio.Want(s2, 60_000)), play = true)
            assertEquals(setOf("s2"), audio.held)
            await("second card sounding") {
                preloadedOutput.isOpen && preloadedOutput.writeBlocks > 2 && preloadedOutput.peak > 0.01f
            }
            await("first card released") { !firstOutput.isOpen }
            assertTrue("no re-open on switch: ${opener.opened}", opener.opened.count { it.first == "s2" } == 1)
            assertTrue(failed.isEmpty())
        } finally {
            audio.release()
        }
        assertEquals(emptySet<String>(), audio.held)
        assertTrue(outputs.none { it.isOpen })
    }

    @Test fun pauseAndResumeReuseTheSamePlayerAndMuteSilencesIt() {
        val opener = FakeOpener()
        val outputs = CopyOnWriteArrayList<ProbeOutput>()
        val playing = CopyOnWriteArrayList<Boolean>()
        val audio = DefaultFeedAudio(
            opener = opener,
            output = { ProbeOutput().also { outputs += it } },
            volume = { 0.8f },
            rampMs = 25,
            onPlaying = { playing += it },
        )
        try {
            val s1 = song("s1")
            audio.show(listOf(FeedAudio.Want(s1, 20_000)), play = true)
            await("playing") { outputs.size == 1 && outputs[0].peak > 0.01f && playing.lastOrNull() == true }

            audio.show(listOf(FeedAudio.Want(s1, 20_000)), play = false)
            await("paused") { outputs[0].pauseCalls >= 1 && playing.lastOrNull() == false }
            val openedOnce = opener.opened.size
            audio.show(listOf(FeedAudio.Want(s1, 20_000)), play = true)
            await("resumed") { outputs[0].resumeCalls >= 1 && playing.lastOrNull() == true && outputs[0].lastPeak > 0.01f }
            assertEquals("resume reuses the engine", openedOnce, opener.opened.size)

            audio.setMuted(true)
            val mark = outputs[0].writeBlocks
            await("muted silence") { outputs[0].writeBlocks > mark + 4 && outputs[0].lastPeak < 0.001f }
            audio.setMuted(false)
            val mark2 = outputs[0].writeBlocks
            await("unmuted sound") { outputs[0].writeBlocks > mark2 + 4 && outputs[0].lastPeak > 0.01f }
            assertTrue(outputs[0].isOpen)
        } finally {
            audio.release()
        }
        await("released output closed") { outputs.isNotEmpty() && outputs.none { it.isOpen } }
    }

    @Test fun oneRetrySucceedsAndAQueuedFailureCallsBack() {
        val retryOpener = FakeOpener(failingOnce = setOf("once"))
        val retryOut = CopyOnWriteArrayList<ProbeOutput>()
        val retryPlaying = CopyOnWriteArrayList<Boolean>()
        val retryFailed = CopyOnWriteArrayList<String>()
        val retry = DefaultFeedAudio(
            opener = retryOpener,
            output = { ProbeOutput().also { retryOut += it } },
            rampMs = 20,
            onFailed = { retryFailed += it },
            onPlaying = { retryPlaying += it },
        )
        try {
            retry.show(listOf(FeedAudio.Want(song("once"), 5_000)), play = true)
            await("retried and playing") { retryOpener.opened.size == 2 && retryOut.isNotEmpty() && retryOut[0].peak > 0.01f }
            assertTrue(retryFailed.isEmpty())
            assertEquals(1, retryOpener.forgets.size)
            assertTrue(retryPlaying.lastOrNull() == true)
        } finally {
            retry.release()
        }

        val badOpener = FakeOpener(failing = setOf("bad"))
        val badFailed = CopyOnWriteArrayList<String>()
        val badPlaying = CopyOnWriteArrayList<Boolean>()
        val bad = DefaultFeedAudio(
            opener = badOpener,
            output = { ProbeOutput() },
            onFailed = { badFailed += it },
            onPlaying = { badPlaying += it },
        )
        try {
            bad.show(listOf(FeedAudio.Want(song("bad"), 0)), play = true)
            await("failed callback") { badFailed.contains("bad") }
            assertEquals(2, badOpener.opened.size)
            assertEquals(1, badOpener.forgets.size)
            assertFalse(badPlaying.lastOrNull() == true)
            // A failed card isn't retried on the next show while it stays in the window.
            bad.show(listOf(FeedAudio.Want(song("bad"), 0)), play = true)
            Thread.sleep(100)
            assertEquals(2, badOpener.opened.size)
        } finally {
            bad.release()
        }
    }
}
