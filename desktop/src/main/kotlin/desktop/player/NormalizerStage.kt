package desktop.player

import kotlin.math.abs
import kotlin.math.exp

/**
 * The desktop's own normalization processor, matching the phone's NormalizerProcessor's sound:
 *
 * - the player's volume slider goes through [volumeFor] (squared, so the slider's middle sounds half as loud);
 * - [appVolume] (Prism's own volume setting), [fadeVolume] (the sleep timer's fade) and [sleepVolume] (the sleep
 *   timer's session volume) compose on top, gliding over ~30 ms as the phone's `vol` does;
 * - a peak limiter with an instant attack and a ~150 ms release, ceiling [CEILING] (0.89, -1 dBFS) and a hard clamp at
 *   [HARD_CLAMP] (0.99) keeps lifted songs from clipping.
 *
 * Per-song gain/glide lives in [AudioEngine.level] (each deck piece has its song key and its own gain); this stage runs
 * on the mix after [SoundEffects] and the visualizer taps, before the output's safety [SoftLimiter]. It keeps its
 * limiter envelope across gapless song changes (the engine resets it on a flush/seek, not on a gapless join).
 */
class NormalizerStage {
    /** Prism's own volume setting (linear multiplier; 1 is full). */
    @Volatile var appVolume = 1f
    /** The fade volume (the sleep timer's fade; 1 except while fading). */
    @Volatile var fadeVolume = 1f
    /** The sleep timer's session volume (linear; 1 is the listener's usual volume). */
    @Volatile var sleepVolume = 1f

    // Render-thread state.
    private var rate = 48_000
    private var release = 1f - exp(-1f / (RELEASE_SEC * rate))
    private var vol = 1f
    private var env = 0f

    /** The volume multiplier now applied (diagnostics and tests). */
    val volumeGain: Float get() = vol
    /** The limiter's envelope now (diagnostics and tests). */
    val envelope: Float get() = env

    /** A finite volume in 0..1; a non-finite value is silence, never a poisoned gain. */
    private fun unit(v: Float): Float = if (v.isFinite()) v.coerceIn(0f, 1f) else 0f

    /** The volume target now: the composed slider place, app, fade and sleep volumes. */
    fun volumeTarget(slider: Float): Float =
        volumeFor(slider) * unit(appVolume) * unit(fadeVolume) * unit(sleepVolume)

    /**
     * Applies the composed volume and the peak limiter to [frames] stereo frames in [data] in place. The slider's place
     * is passed separately via [slider]; the other volumes come from this stage's fields.
     */
    fun process(data: FloatArray, frames: Int, rate: Int, slider: Float) {
        if (frames <= 0) return
        configure(rate)
        val target = volumeTarget(slider)
        val volGlide = 1f - exp(-1f / (VOL_GLIDE_SEC * this.rate))
        var g = if (vol.isFinite()) vol else target
        var e = if (env.isFinite()) env else 0f
        val n = frames * 2
        for (s in 0 until n) {
            if ((s and 1) == 0) {
                if (!g.isFinite()) g = target
                g += (target - g) * volGlide
                if (!g.isFinite()) g = target
                if (abs(target - g) < 1e-4f) g = target
            }
            val rawSample = data[s]
            val sample = if (rawSample.isFinite()) rawSample else 0f
            val raw = sample * g
            // Overflow from a huge finite sample is clamped by sign; a non-finite sample was already silenced.
            val x = if (raw.isFinite()) raw else if (raw > 0f) HARD_CLAMP else if (raw < 0f) -HARD_CLAMP else 0f
            // Peak limiter: instant attack, slow release, never above the ceiling.
            val a = abs(x)
            if (!e.isFinite()) e = 0f
            e = if (a > e) a else e + (a - e) * release
            if (!e.isFinite()) e = 0f
            var y = if (e > CEILING) x * (CEILING / e) else x
            if (!y.isFinite()) y = 0f
            if (y > HARD_CLAMP) y = HARD_CLAMP else if (y < -HARD_CLAMP) y = -HARD_CLAMP
            data[s] = y
        }
        vol = if (g.isFinite()) g else target
        env = if (e.isFinite()) e else 0f
    }

    /** A flush (a new song or a seek): the limiter doesn't hold the last sound's peaks down on the new one. */
    fun resetEnvelope() { env = 0f }

    /** A start/seek/play: the volume starts at its target (no ramp down from an old one on the first sample). */
    fun resetVolume(slider: Float) {
        vol = volumeTarget(slider)
    }

    private fun configure(rate: Int) {
        if (rate == this.rate && release > 0f) return
        this.rate = rate
        release = 1f - exp(-1f / (RELEASE_SEC * rate))
    }

    companion object {
        /** The limiter's ceiling (-1 dBFS), as the phone's NormalizerProcessor has it. */
        const val CEILING = 0.89f
        /** The hard clamp after the limiter (the phone clamps at ±0.99). */
        const val HARD_CLAMP = 0.99f
        /** Limiter release time (s). */
        const val RELEASE_SEC = 0.15f
        /** Volume glide time (s), the phone's app/fade/sleep volume glide. */
        const val VOL_GLIDE_SEC = 0.03f

        /** A slider's place (0 … 1) as a volume: squared, so the slider's middle sounds like half as loud. */
        fun volumeFor(slider: Float): Float =
            if (!slider.isFinite()) 0f else slider.coerceIn(0f, 1f).let { it * it }

        /** The gain (dB) for a song measured at [lufs] (the phone's NormalizerProcessor.gainFor). */
        fun gainFor(target: Float, lufs: Float, peakDb: Float? = null): Float = Leveling.gainFor(target, lufs, peakDb)

        /** Gain from YouTube's loudnessDb; it only ever turns a song down. */
        fun gainForYouTube(target: Float, ytLoudnessDb: Float): Float = Leveling.gainForYouTube(target, ytLoudnessDb)
    }
}
