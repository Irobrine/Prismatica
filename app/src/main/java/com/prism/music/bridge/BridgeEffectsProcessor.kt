package com.prism.music.bridge

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.prism.music.data.prefs.EqSettings
import com.prism.music.playback.Biquad
import com.prism.music.playback.EqFilter
import com.prism.music.playback.EqPresets
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Prismatica's equalizer, bass boost and loudness boost, in the PCM, while the sound goes to the PC (docs/pc-bridge.md,
 * "Effects"). On the phone those are Android effects on the AudioTrack's session ([com.prism.music.playback.AudioEffects]),
 * which a stream to the PC never passes through. Here: the 10 bands as peaking filters at the same frequencies, the
 * preamp and loudness boost as gain, bass boost as a low shelf, then a peak limiter at −1 dBFS (as the one Prismatica
 * sets on DynamicsProcessing). Last in the chain, as Android's effects come after it.
 *
 * Passes the sound through untouched unless [routing] and the settings ask for something.
 */
@OptIn(UnstableApi::class)
class BridgeEffectsProcessor(
    private val routing: () -> Boolean,
    private val settings: () -> EqSettings,
) : BaseAudioProcessor() {
    private var rate = 48_000
    private var channels = 2
    private var float = false

    private var applied: EqSettings? = null
    private var filters: Array<Biquad> = emptyArray()
    private var gain = 1.0
    private var z1 = Array(2) { DoubleArray(0) }
    private var z2 = Array(2) { DoubleArray(0) }
    /** The limiter's gain now (1 = not limiting). */
    private var limit = 1.0
    private var release = 0.0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) return AudioProcessor.AudioFormat.NOT_SET
        rate = inputAudioFormat.sampleRate
        channels = inputAudioFormat.channelCount
        float = enc == C.ENCODING_PCM_FLOAT
        release = exp(-1.0 / (RELEASE_S * rate))
        applied = null
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytes = inputBuffer.remaining()
        if (bytes == 0) return
        val s = settings()
        if (!routing() || !asks(s)) {
            // Off: the next time it's on, the filters start afresh.
            applied = null
            replaceOutputBuffer(bytes).put(inputBuffer).flip()
            return
        }
        if (s != applied) build(s)
        val out = replaceOutputBuffer(bytes)
        val frames = bytes / ((if (float) 4 else 2) * channels)
        val frame = DoubleArray(channels)
        for (f in 0 until frames) {
            var peak = 0.0
            for (ch in 0 until channels) {
                var y = (if (float) inputBuffer.float.toDouble() else inputBuffer.short / 32768.0) * gain
                val s1 = z1[ch]; val s2 = z2[ch]
                for (k in filters.indices) {
                    val b = filters[k]
                    val o = b.b0 * y + s1[k]
                    s1[k] = b.b1 * y - b.a1 * o + s2[k]
                    s2[k] = b.b2 * y - b.a2 * o
                    y = o
                }
                frame[ch] = y
                peak = maxOf(peak, abs(y))
            }
            // Above the threshold, a 10:1 slope; down at once, back up over the release.
            val want = if (peak > THRESHOLD) (THRESHOLD + (peak - THRESHOLD) / RATIO) / peak else 1.0
            limit = if (want < limit) want else want - (want - limit) * release
            for (ch in 0 until channels) {
                val y = frame[ch] * limit
                if (float) out.putFloat(y.toFloat())
                else out.putShort((y * 32768.0).roundToInt().coerceIn(-32768, 32767).toShort())
            }
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    private fun build(s: EqSettings) {
        val list = ArrayList<Biquad>()
        for (i in EqPresets.frequencies.indices) {
            val db = s.bands.getOrElse(i) { 0f }.toDouble()
            if (db != 0.0) Biquad.of(EqFilter(EqFilter.Type.PEAK, EqPresets.frequencies[i].toDouble(), db, BAND_Q), rate)?.let { list += it }
        }
        if (s.bassBoost > 0) {
            Biquad.of(EqFilter(EqFilter.Type.LOW_SHELF, BASS_HZ, s.bassBoost.coerceIn(0, 1000) / 1000.0 * BASS_MAX_DB, 0.7), rate)?.let { list += it }
        }
        val keep = filters.size == list.size && applied != null
        filters = list.toTypedArray()
        // Same number of filters: their memory carries on (a dragged slider doesn't click); otherwise they start afresh.
        if (!keep) {
            z1 = Array(channels) { DoubleArray(filters.size) }
            z2 = Array(channels) { DoubleArray(filters.size) }
        }
        gain = 10.0.pow((s.preampDb + s.loudnessGainMb.coerceAtLeast(0) / 100f) / 20.0)
        applied = s
    }

    override fun onFlush() {
        z1.forEach { it.fill(0.0) }
        z2.forEach { it.fill(0.0) }
        limit = 1.0
    }

    override fun onReset() {
        applied = null
        filters = emptyArray()
        limit = 1.0
    }

    companion object {
        /** About an octave wide, as the bands are an octave apart. */
        private const val BAND_Q = 1.41
        private const val BASS_HZ = 100.0
        private const val BASS_MAX_DB = 12.0
        /** −1 dBFS, attack at once, 60 ms release, 10:1: the limiter AudioEffects sets on DynamicsProcessing. */
        private const val THRESHOLD = 0.891
        private const val RATIO = 10.0
        private const val RELEASE_S = 0.06

        /** Whether [s] asks for any processing (as [com.prism.music.playback.AudioEffects.Asks] does). */
        fun asks(s: EqSettings): Boolean =
            s.enabled && (s.preampDb != 0f || s.bands.any { it != 0f } || s.bassBoost > 0 || s.loudnessGainMb > 0)
    }
}
