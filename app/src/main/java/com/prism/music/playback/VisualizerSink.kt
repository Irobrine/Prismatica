package com.prism.music.playback

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.ToFloatPcmAudioProcessor
import java.nio.ByteBuffer

/**
 * I106 (#673): the visualizer's ear and volume normalizer on the Lossless float path. With float output on,
 * `DefaultAudioSink` sends hi-res PCM (24-bit FLAC and the like) past Prism's whole processor chain (normalizer and
 * visualizer's tee included), so hi-res files played unnormalized and the bars stood still. This sink runs
 * [NormalizerProcessor] (converting non-float hi-res PCM to float via [ToFloatPcmAudioProcessor] first) and hands the
 * normalized buffers to [VisualizerTap] as the inner sink takes them: only the bytes consumed in each call, read in
 * place (no copy), and only while a visualizer is on screen.
 *
 * Everything else (16-bit sources, compressed streams, Lossless off) still goes through the chain; this sink then
 * only forwards. [floatOutput] must be the inner sink's own `setEnableFloatOutput` value.
 */
@UnstableApi
class VisualizerSink(
    sink: AudioSink,
    private val floatOutput: Boolean,
    private val normalizer: NormalizerProcessor? = null,
) : ForwardingAudioSink(sink) {
    // The input format while it skips the chain; 0 channels otherwise. Set as the sink is configured: every buffer
    // after that is in the new format (the old one's leftovers drain through the old chain, which has its own tee).
    @Volatile private var encoding = 0
    @Volatile private var channels = 0
    @Volatile private var rate = 0

    private val toFloat = ToFloatPcmAudioProcessor()
    private var normalizing = false
    private var pending: ByteBuffer? = null
    private var pendingPresentationTimeUs = C.TIME_UNSET
    private var pendingAccessUnitCount = 1
    private var pendingEndOfStream = false

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        val format = audioSinkConfig.format
        val bypassesChain = skipsChain(floatOutput, format.sampleMimeType, format.pcmEncoding)
        if (bypassesChain && normalizer != null) {
            val inFmt = AudioProcessor.AudioFormat(format.sampleRate, format.channelCount, format.pcmEncoding)
            val floatFmt = if (format.pcmEncoding == C.ENCODING_PCM_FLOAT) {
                toFloat.reset()
                inFmt
            } else {
                toFloat.configure(inFmt)
            }
            normalizer.configure(floatFmt)
            val meta = AudioProcessor.StreamMetadata.DEFAULT.buildUpon()
                .setTimeline(audioSinkConfig.timeline)
                .setPeriodUid(audioSinkConfig.mediaPeriodId?.periodUid)
                .build()
            if (toFloat.isActive) toFloat.flush(meta)
            normalizer.flush(meta)
            pending = null
            pendingEndOfStream = false
            normalizing = true
            encoding = C.ENCODING_PCM_FLOAT
            rate = format.sampleRate
            channels = format.channelCount
            val innerConfig = if (format.pcmEncoding == C.ENCODING_PCM_FLOAT) {
                audioSinkConfig
            } else {
                AudioSink.AudioSinkConfig.Builder(format.buildUpon().setPcmEncoding(C.ENCODING_PCM_FLOAT).build())
                    .setOutputChannelMapping(audioSinkConfig.outputChannelMapping)
                    .setTimeline(audioSinkConfig.timeline)
                    .setMediaPeriodId(audioSinkConfig.mediaPeriodId)
                    .build()
            }
            super.configure(innerConfig)
            return
        }
        if (normalizing) {
            normalizer?.reset()
            toFloat.reset()
            pending = null
            pendingEndOfStream = false
            normalizing = false
        }
        super.configure(audioSinkConfig)
        encoding = format.pcmEncoding
        rate = format.sampleRate
        channels = if (bypassesChain) format.channelCount else 0
    }

    private fun drainPending(): Boolean {
        val out = pending ?: return true
        if (!out.hasRemaining()) {
            pending = null
            return true
        }
        val from = out.position()
        val handled = super.handleBuffer(out, pendingPresentationTimeUs, pendingAccessUnitCount)
        val to = out.position()
        if (to > from && VisualizerTap.listening && channels > 0) {
            VisualizerTap.feed(out, from, to, C.ENCODING_PCM_FLOAT, channels, rate)
        }
        if (handled && !out.hasRemaining()) {
            pending = null
            return true
        }
        return false
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (normalizing) {
            if (pending != null) return drainPending()
            if (!buffer.hasRemaining()) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            val floatInput = if (toFloat.isActive) {
                toFloat.queueInput(buffer)
                toFloat.output
            } else {
                buffer
            }
            normalizer!!.queueInput(floatInput)
            pending = normalizer.output
            pendingPresentationTimeUs = presentationTimeUs
            pendingAccessUnitCount = encodedAccessUnitCount
            return drainPending()
        }
        val ch = channels
        if (ch <= 0 || !VisualizerTap.listening) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        val from = buffer.position()
        val handled = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        val to = buffer.position()
        if (to > from) VisualizerTap.feed(buffer, from, to, encoding, ch, rate)
        return handled
    }

    override fun playToEndOfStream() {
        if (normalizing) {
            if (!drainPending()) {
                pendingEndOfStream = true
                return
            }
            normalizer?.queueEndOfStream()
            pendingEndOfStream = false
        }
        super.playToEndOfStream()
    }

    override fun isEnded(): Boolean {
        if (pendingEndOfStream) {
            if (!drainPending()) return false
            pendingEndOfStream = false
            normalizer?.queueEndOfStream()
            super.playToEndOfStream()
        }
        return super.isEnded()
    }

    override fun hasPendingData(): Boolean =
        (pending?.hasRemaining() == true) || pendingEndOfStream || super.hasPendingData()

    override fun flush() {
        pending = null
        pendingEndOfStream = false
        if (normalizing) {
            if (toFloat.isActive) toFloat.flush(AudioProcessor.StreamMetadata.DEFAULT)
            normalizer?.flush(AudioProcessor.StreamMetadata.DEFAULT)
        }
        super.flush()
    }

    override fun reset() {
        pending = null
        pendingEndOfStream = false
        normalizing = false
        channels = 0
        toFloat.reset()
        normalizer?.reset()
        super.reset()
    }

    companion object {
        /** `DefaultAudioSink`'s own rule (`shouldUseFloatOutput`): float output on and a PCM input deeper than 16 bits. */
        fun skipsChain(floatOutput: Boolean, mime: String?, pcmEncoding: Int): Boolean =
            floatOutput && mime == MimeTypes.AUDIO_RAW && Util.isEncodingHighResolutionPcm(pcmEncoding)
    }
}
