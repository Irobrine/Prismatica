package com.prism.music

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import com.prism.music.bridge.BridgeLibraryProtocol
import com.prism.music.bridge.BridgeRenderTap
import com.prism.music.bridge.RenderTrace
import com.prism.music.playback.EdgeSilenceProcessor
import com.prism.music.playback.NormalizerProcessor
import com.prism.music.playback.ShiftProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Render mode's trace (docs/pc-library-sync.md, "Render streams", 1): what the edges (main player) and the shift (Mix's
 * tail) put out, run by run, and the effects keyed to the frame they start at.
 */
class RenderTraceTest {
    private val rate = 8_000
    private val noMetadata = AudioProcessor.StreamMetadata.Builder().build()

    private fun tone(seconds: Double) = FloatArray((seconds * rate).toInt()) { (0.3 * sin(2 * PI * 440 * it / rate + 1.0)).toFloat() }
    private fun silence(seconds: Double) = FloatArray((seconds * rate).toInt())
    private fun cat(vararg parts: FloatArray) = parts.reduce { a, b -> a + b }

    /** Songs one after another, as the player's timeline has them (name, seconds). */
    private class Songs(private val songs: List<Pair<String, Double>>) : Timeline() {
        override fun getWindowCount() = songs.size
        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window = window.set(
            songs[windowIndex].first, MediaItem.Builder().setMediaId(songs[windowIndex].first).build(), null, 0, 0, 0, true, false,
            null, 0, (songs[windowIndex].second * 1e6).toLong(), windowIndex, windowIndex, 0,
        )
        override fun getPeriodCount() = songs.size
        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
            period.set(songs[periodIndex].first, songs[periodIndex].first, periodIndex, (songs[periodIndex].second * 1e6).toLong(), 0)
        override fun getIndexOfPeriod(uid: Any) = songs.indexOfFirst { it.first == uid }.takeIf { it >= 0 } ?: C.INDEX_UNSET
        override fun getUidOfPeriod(periodIndex: Int): Any = songs[periodIndex].first
    }

    private fun songs(vararg lengths: Double) = Songs(lengths.mapIndexed { i, s -> "song$i" to s })

    private fun trace() = RenderTrace { "form-" + it.mediaId }

    private fun pcm(samples: FloatArray, from: Int, n: Int): ByteBuffer {
        val b = ByteBuffer.allocateDirect(n * 2).order(ByteOrder.nativeOrder())
        for (i in from until from + n) b.putShort((samples[i] * 32767).toInt().toShort())
        b.flip()
        return b
    }

    /** [samples] through [p] from the start of [songs]' first, [chunk] frames at a time; returns the frames out. */
    private fun play(p: AudioProcessor, samples: FloatArray, songs: Songs, chunk: Int = 1_000, startUs: Long = 0): Int {
        p.configure(AudioProcessor.AudioFormat(rate, 1, C.ENCODING_PCM_16BIT))
        p.flush(AudioProcessor.StreamMetadata.Builder().setTimeline(songs).setPeriodUid(songs.getUidOfPeriod(0)).setPositionOffsetUs(startUs).build())
        var out = 0
        for (from in samples.indices step chunk) {
            p.queueInput(pcm(samples, from, minOf(chunk, samples.size - from)))
            out += p.output.remaining() / 2
        }
        p.queueEndOfStream()
        out += p.output.remaining() / 2
        return out
    }

    /** What the trace holds, run by run, as "media/form@source×frames" (or "silence×frames"), taken off it. */
    private fun runs(t: RenderTrace): List<String> {
        val out = ArrayList<String>()
        while (true) {
            val r = t.head() ?: break
            out += r.toString()
            t.advance(r.frames)
        }
        return out
    }

    /** Skip silence: the trimmed start isn't in the trace; what goes out is one run from the first sound, as long as what came out. */
    @Test fun edgeTrimIsOneRunFromTheFirstSound() {
        val t = trace()
        val p = EdgeSilenceProcessor().apply { enabled = true; render = t }
        val out = play(p, cat(silence(1.0), tone(2.0), silence(1.0)), songs(4.0))
        val r = runs(t)
        assertEquals(1, r.size)
        assertTrue(r[0], r[0].startsWith("song0/form-song0@8000×"))
        assertEquals("song0/form-song0@8000×$out", r[0])
        assertTrue("about 2 s left: $out", out in 15_900..16_000)
    }

    /** A gapless move to the next song in the middle of a buffer: two runs, the second from that song's frame 0. */
    @Test fun gaplessBoundaryMidBuffer() {
        val t = trace()
        val p = EdgeSilenceProcessor().apply { enabled = false; render = t }
        val out = play(p, cat(tone(1.0), tone(1.0)), songs(1.0, 1.0), chunk = 3_000)
        assertEquals(16_000, out)
        assertEquals(listOf("song0/form-song0@0×8000", "song1/form-song1@0×8000"), runs(t))
    }

    /** Held-back silence near the end let through when sound comes back: one run, in order (held, then what follows). */
    @Test fun heldSilenceComesBackInPlace() {
        val t = trace()
        val p = EdgeSilenceProcessor().apply { enabled = true; render = t }
        val out = play(p, cat(tone(1.0), silence(0.5), tone(0.5)), songs(2.0))
        assertEquals(16_000, out)
        assertEquals(listOf("song0/form-song0@0×16000"), runs(t))
    }

    /** A seek (a flush with a place): the trace starts again, and the run starts at the song's frame there. */
    @Test fun aSeekStartsFromThePlace() {
        val t = trace()
        val p = EdgeSilenceProcessor().apply { enabled = false; render = t }
        play(p, tone(1.0), songs(10.0))
        runs(t)
        play(p, tone(1.0), songs(10.0), startUs = 5_000_000)
        assertEquals(listOf("song0/form-song0@40000×8000"), runs(t))
    }

    /** Mix's shift: frames skipped jump the source frame, silence added is silence, and the song's frames carry on. */
    @Test fun shiftSkipsAndAddsSilence() {
        val t = trace()
        val s = ShiftProcessor().apply { render = t }
        val songs = songs(10.0)
        s.configure(AudioProcessor.AudioFormat(rate, 1, C.ENCODING_PCM_16BIT))
        s.flush(AudioProcessor.StreamMetadata.Builder().setTimeline(songs).setPeriodUid(songs.getUidOfPeriod(0)).setPositionOffsetUs(0).build())
        val x = tone(1.0)
        s.queueInput(pcm(x, 0, 1_000)); s.output
        s.shift(100) // 800 frames ahead
        s.queueInput(pcm(x, 1_000, 1_000)); s.output
        s.shift(-50) // 400 frames of silence
        s.queueInput(pcm(x, 2_000, 1_000)); s.output
        assertEquals(
            listOf("song0/form-song0@0×1000", "song0/form-song0@1800×200", "silence×400", "song0/form-song0@2000×1000"),
            runs(t),
        )
    }

    /** A recording render stream (as the tap sends to one). */
    private class Port : RenderTrace.Port {
        override val streamId = 3
        val messages = ArrayList<ByteArray>()
        override fun send(message: ByteArray) { messages += message }
        override fun inlineRoom() = Int.MAX_VALUE
        override fun inline(at: Long, pcm: ByteBuffer, encoding: Int, frames: Int) = Unit

        /** RSTREAM_FX messages as (at, param, first value, second value). */
        fun fx(): List<List<Number>> = messages.filter { it[0].toInt() == BridgeLibraryProtocol.RSTREAM_FX }.map { m ->
            val p = ByteBuffer.wrap(m, 5, m.size - 5).order(ByteOrder.LITTLE_ENDIAN)
            p.int
            val at = p.long
            p.get()
            listOf(at, p.get().toInt(), p.float, p.float)
        }
    }

    private class Inner : AudioProcessorChain {
        override fun getAudioProcessors(): Array<AudioProcessor> = emptyArray()
        override fun applyPlaybackParameters(playbackParameters: PlaybackParameters) = playbackParameters
        override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean) = skipSilenceEnabled
        override fun getMediaDuration(playoutDuration: Long) = playoutDuration
        override fun getSkippedOutputFrameCount() = 0L
    }

    private fun tap(t: RenderTrace) = BridgeRenderTap(t) { _, _ -> true }.apply {
        configure(AudioProcessor.AudioFormat(rate, 1, C.ENCODING_PCM_16BIT))
        flush(noMetadata)
    }

    private fun through(tap: BridgeRenderTap, t: RenderTrace, frames: Int, source: Long) {
        t.onRun("a", "fa", source, frames)
        tap.queueInput(ByteBuffer.allocateDirect(frames * 2).order(ByteOrder.nativeOrder()))
        tap.output
    }

    /**
     * Speed and pitch (from the chain) start at the tap's next frame, also across the flush Media3 makes after it; the
     * normalizer's gain at its own frame since the flush. The stream's frame count goes on across the flush.
     */
    @Test fun speedAndGainEventsLandAtTheirFrames() {
        val t = trace()
        val port = Port()
        val tap = tap(t)
        t.attach(port)
        val chain = BridgeRenderTap.Chain(Inner(), t)
        through(tap, t, 1_000, 0)
        // The normalizer, ahead of the tap: its gain changes at its frame 1500 (since the flush).
        t.gainAt(1_500, -3f, 2f)
        through(tap, t, 1_000, 1_000)
        assertEquals(listOf<List<Number>>(listOf(1_500L, BridgeLibraryProtocol.FX_SONG_GAIN, -3f, 2f)), port.fx())
        // A speed change: Media3 drained, applies it, then flushes every processor (the edges first).
        chain.applyPlaybackParameters(PlaybackParameters(1.5f, 0.9f))
        t.onReset()
        tap.flush(noMetadata)
        assertEquals(listOf(2_000L, BridgeLibraryProtocol.FX_SPEED_PITCH, 1.5f, 0.9f), port.fx().last())
        // The normalizer's flush: its gain from its frame 0 again, which is the stream's 2000.
        t.gainAt(0, -3f, 0f)
        through(tap, t, 500, 2_000)
        assertEquals(listOf(2_000L, BridgeLibraryProtocol.FX_SONG_GAIN, -3f, 0f), port.fx().last())
        assertEquals(2_500L, t.streamFrames)
        // A new stream would open with them.
        assertEquals(listOf(BridgeLibraryProtocol.Fx.SongGain(-3f, 0f), BridgeLibraryProtocol.Fx.SpeedPitch(1.5f, 0.9f)), t.positional())
    }

    /** The normalizer's hook: its gain at its flush (at once), and a gain asked for later at the frame it's taken. */
    @Test fun theNormalizerSaysItsGainByFrame() {
        val heard = ArrayList<Triple<Long, Float, Float>>()
        val n = NormalizerProcessor()
        n.renderGain = NormalizerProcessor.GainSink { f, db, glide -> heard += Triple(f, db, glide) }
        n.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
        n.flush(noMetadata)
        n.queueInput(ByteBuffer.allocateDirect(1_000 * 4).order(ByteOrder.nativeOrder())); n.output
        n.setGainDb(-6f, 3f)
        n.queueInput(ByteBuffer.allocateDirect(1_000 * 4).order(ByteOrder.nativeOrder())); n.output
        assertEquals(0L, heard[0].first)
        assertEquals(0f, heard[0].second, 1e-4f)
        assertEquals(1_000L, heard.last().first)
        assertEquals(-6f, heard.last().second, 1e-3f)
        assertEquals(3f, heard.last().third, 1e-6f)
    }

    /** Nothing attached: the tap only keeps count, and the trace doesn't grow. */
    @Test fun withoutAStreamNothingPilesUp() {
        val t = trace()
        val tap = tap(t)
        repeat(50) { through(tap, t, 1_000, it * 1_000L) }
        assertEquals(0L, t.pending)
        assertEquals(50_000L, t.tapped)
    }
}
