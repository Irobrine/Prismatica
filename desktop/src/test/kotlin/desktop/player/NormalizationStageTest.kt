package desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The normalizer processor stage (the phone's NormalizerProcessor): squared volume curve, composed app/fade/sleep
 * volumes with a 30 ms glide, the instant-attack/150 ms-release peak limiter at 0.89 with a 0.99 hard clamp, the
 * engine's per-song gain glide and the engine's output safety limiter.
 */
class NormalizationStageTest {
    private val rate = 48_000

    private class ConstDecoder(override val sampleRate: Int, private val frames: Int, private val amp: Float) : Decoder {
        override val channels = 2
        override val durationFrames = frames.toLong()
        override val codec = "test-const"
        private var at = 0L
        override fun seek(frame: Long) { at = frame.coerceIn(0, frames.toLong()) }
        override fun read(): PcmChunk? {
            if (at >= frames) return null
            val n = minOf(960, frames - at.toInt())
            return PcmChunk(FloatArray(n * 2) { amp }, n, at).also { at += n }
        }
        override fun close() {}
    }

    private fun await(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(5)
        }
    }

    @Test fun volumeCurveIsSquared() {
        assertEquals(0f, NormalizerStage.volumeFor(0f), 0f)
        assertEquals(0.25f, NormalizerStage.volumeFor(0.5f), 1e-6f)
        assertEquals(1f, NormalizerStage.volumeFor(1f), 0f)
        assertEquals("clamped", 1f, NormalizerStage.volumeFor(2f), 0f)
        assertEquals("appVolume/fade/sleep compose with the squared slider", 0.25f * 0.5f * 0.5f * 0.5f,
            NormalizerStage().apply { appVolume = 0.5f; fadeVolume = 0.5f; sleepVolume = 0.5f }.volumeTarget(0.5f), 1e-6f)
    }

    @Test fun limiterHoldsTheCeilingAndClamps() {
        val stage = NormalizerStage()
        stage.resetVolume(1f)
        val frames = 4_800
        val data = FloatArray(frames * 2) { 1.0f }
        stage.process(data, frames, rate, 1f)
        val peak = data.maxOf { abs(it) }
        assertTrue("peak $peak never above the 0.89 ceiling", peak <= 0.891f)
        assertTrue("the hard clamp is 0.99", NormalizerStage.HARD_CLAMP == 0.99f)
        // The envelope starts at full scale, an instantaneous attack: the first sample is already limited.
        assertTrue(abs(data[0]) <= 0.891f)
        assertTrue(stage.envelope <= 1.001f)
    }

    @Test fun limiterReleasesSlowlyAfterALoudPeak() {
        val stage = NormalizerStage()
        stage.resetVolume(1f)
        val burst = FloatArray(480 * 2) { 1.0f }
        stage.process(burst, 480, rate, 1f)
        // 0.15 s release: the envelope is still high after a short quiet stretch, then lets go.
        val silence = FloatArray(48 * 2)
        stage.process(silence, 48, rate, 1f)
        assertTrue("still holding after 1 ms (${stage.envelope})", stage.envelope > 0.89f)
        val quiet = FloatArray(480 * 2) { 0.5f }
        stage.process(quiet, 480, rate, 1f)
        assertTrue("a 0.5 signal is held below itself while the envelope recovers (${abs(quiet[0])})", abs(quiet[0]) < 0.5f)
        val long = FloatArray(rate * 2 * 2)
        stage.process(long, rate * 2, rate, 1f)
        val after = FloatArray(960 * 2) { 0.5f }
        stage.process(after, 960, rate, 1f)
        assertEquals("released: the quiet signal passes", 0.5f, after[0], 0.01f)
    }

    @Test fun volumeGlidesOverThirtyMillisecondsAndSnapsOnReset() {
        val stage = NormalizerStage()
        stage.resetVolume(1f)
        val frames = 4_800 // 100 ms
        val data = FloatArray(frames * 2) { 0.1f }
        stage.process(data, frames, rate, 0.5f)
        // The phone's exponential ~30 ms glide hasn't fully settled after 100 ms (3.3 time constants): g is ~0.2768.
        assertEquals(0.027675f, data[(frames - 1) * 2], 1e-4f)
        assertEquals(0.27675f, stage.volumeGain, 1e-3f)
        // Within a second it has reached the target: 0.1 * 0.25 (squared slider), no limiter involved.
        val longer = FloatArray(rate * 2) { 0.1f }
        stage.process(longer, rate, rate, 0.5f)
        assertEquals(0.025f, longer.last(), 1e-4f)
        assertEquals(0.25f, stage.volumeGain, 1e-3f)
        // Reset snaps to the target (a new start/seek doesn't ramp down from an old volume).
        stage.resetVolume(0f)
        assertEquals(0f, stage.volumeGain, 0f)
    }

    @Test fun engineOutputUsesTheSquaredCurveAndNeverExceedsTheCeiling() {
        // Slider 0.5 -> squared 0.25: a 0.25 tone comes out at 0.0625, below the safety limiter.
        val out = NullOutput(paced = false, keep = true)
        val e = AudioEngine(out).apply { volume = 0.5f }
        try {
            e.flush(1, 0.0)
            e.decks[0].load(Track(1, ConstDecoder(rate, 24_000, 0.25f)))
            e.play()
            await("rendered") { e.framesRendered >= 12_000 }
            e.pause()
            val pcm = synchronized(out.kept) { out.kept.toArray() }
            val peak = pcm.maxOf { abs(it) }
            assertEquals("squared volume curve", 0.25f * 0.25f, peak, 0.002f)
        } finally {
            e.close()
        }
        // A hot master (0.98) is held at the normalizer's ceiling, under full scale.
        val hot = NullOutput(paced = false, keep = true)
        val e2 = AudioEngine(hot).apply { volume = 1f }
        try {
            e2.flush(1, 0.0)
            e2.decks[0].load(Track(1, ConstDecoder(rate, 24_000, 0.98f)))
            e2.play()
            await("rendered hot") { e2.framesRendered >= 12_000 }
            e2.pause()
            val pcm = synchronized(hot.kept) { hot.kept.toArray() }
            val peak = pcm.maxOf { abs(it) }
            assertTrue("limited peak $peak <= 0.891", peak <= 0.891f)
            assertTrue("limited peak $peak > 0.85", peak > 0.85f)
        } finally {
            e2.close()
        }
    }

    @Test
    fun engineLevelGainStartsAtTheSongGainAndGlidesAMidSongChange() {
        val out = NullOutput(paced = true, speed = 1.0)
        val e = AudioEngine(out).apply { volume = 0f }
        try {
            e.flush(1, 0.0)
            e.setSongGain(1, -6f, 0.1f)
            e.decks[0].load(Track(1, ConstDecoder(rate, rate * 3, 0.25f)))
            e.play()
            await("playing") { e.framesRendered > 4800 }
            assertEquals("first frames are at the song's own gain", Leveling.linear(-6f), e.levelGain, 0.02f)
            e.setSongGain(1, -12f, 0.5f)
            await("gliding") { e.framesRendered > 4800 + 4800 }
            val mid = e.levelGain
            assertTrue("eased (not jumped) mid-way: $mid", mid < Leveling.linear(-6f) && mid > Leveling.linear(-12f))
            await("settled to the new gain") { kotlin.math.abs(e.levelGain - Leveling.linear(-12f)) < 0.01f }
        } finally {
            e.close()
        }
    }

    @Test fun nonFiniteSamplesAndVolumesStayFiniteAndKeepTheLimiterWorking() {
        assertEquals(0f, NormalizerStage.volumeFor(Float.NaN), 0f)
        assertEquals(0f, NormalizerStage.volumeFor(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, NormalizerStage.volumeFor(Float.NEGATIVE_INFINITY), 0f)
        val stage = NormalizerStage()
        stage.resetVolume(1f)
        val dirty = floatArrayOf(
            Float.NaN, Float.NaN, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, 1f, 1f,
        )
        stage.process(dirty, 4, rate, 1f)
        assertTrue("all samples finite: ${dirty.toList()}", dirty.all { it.isFinite() })
        assertTrue("envelope finite", stage.envelope.isFinite())
        val burst = FloatArray(4800 * 2) { 1f }
        stage.process(burst, 4800, rate, 1f)
        assertTrue(burst.all { it.isFinite() && abs(it) <= NormalizerStage.HARD_CLAMP })
        assertTrue("limiter still enforced: ${burst.maxOf { abs(it) }}", burst.maxOf { abs(it) } <= NormalizerStage.CEILING + 0.002f)
        assertTrue(stage.envelope.isFinite())
        // Non-finite volume fields compose to silence, never a NaN gain.
        stage.appVolume = Float.NaN
        stage.fadeVolume = Float.POSITIVE_INFINITY
        stage.sleepVolume = Float.NEGATIVE_INFINITY
        assertTrue(stage.volumeTarget(0.5f).isFinite())
        val after = FloatArray(64) { 0.8f }
        stage.process(after, 32, rate, Float.NaN)
        assertTrue(after.all { it.isFinite() })
        assertTrue(stage.volumeGain.isFinite() && stage.envelope.isFinite())
        val reset = NormalizerStage().apply { appVolume = 0.5f; fadeVolume = 0.5f; sleepVolume = 0.5f }
        reset.resetVolume(Float.NaN)
        assertEquals(0f, reset.volumeGain, 0f)
    }

    @Test fun engineStartsTheFirstBlockAtTheComposedVolume() {
        val out = NullOutput(paced = false, keep = true)
        val e = AudioEngine(out).apply { volume = 0.5f; appVolume = 0.5f; sleepVolume = 0.5f }
        try {
            e.flush(1, 0.0)
            e.decks[0].load(Track(1, ConstDecoder(rate, 24_000, 0.25f)))
            e.play()
            await("rendered") { e.framesRendered >= 2_048 }
            e.pause()
            val pcm = synchronized(out.kept) { out.kept.toArray() }
            val expected = 0.25f * NormalizerStage.volumeFor(0.5f) * 0.5f * 0.5f
            assertEquals("first sample at the exact composed target", expected, pcm[0], 1e-6f)
            assertEquals(expected, pcm[1], 1e-6f)
        } finally {
            e.close()
        }
        // appVolume 0 is silent from the very first sample (no stale first-block blip).
        val silentOut = NullOutput(paced = false, keep = true)
        val e2 = AudioEngine(silentOut).apply { volume = 1f; appVolume = 0f; sleepVolume = 0.25f }
        try {
            e2.flush(1, 0.0)
            e2.decks[0].load(Track(1, ConstDecoder(rate, 24_000, 0.5f)))
            e2.play()
            await("rendered silent") { e2.framesRendered >= 4_800 }
            e2.pause()
            val pcm = synchronized(silentOut.kept) { silentOut.kept.toArray() }
            val first = minOf(pcm.size, 4_800 * 2)
            assertTrue("first block is silent", (0 until first).all { pcm[it] == 0f })
        } finally {
            e2.close()
        }
    }
}
