package com.prism.music.bridge

import com.prism.music.playback.AudioDiagnostics
import com.prism.music.sync.link.PcStreamWire
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The low-bitrate mode of Play on a PC: Opus at 48 kHz (a song at another rate is resampled first by [SincResampler]).
 * Kept from the old Prismatica Bridge: each message carries packets and says how many content frames the stream has
 * once decoded (after the encoder's look-ahead, its pre-skip), so the PC never plays the last packet's padding and its
 * count of received frames matches what was handed over exactly.
 */
internal class PcOpusEncoder(
    private val sourceRate: Int,
    private val channels: Int,
    kbps: Int,
    private val packets: OpusPackets = OpusPackets.create(channels, kbps),
) {
    /** One OP_AUDIO message's audio: content frames starting at [firstFrame] (48 kHz frames after pre-skip). */
    data class Message(val firstFrame: Long, val frames: Int, val packets: List<ByteArray>)

    val wireRate: Int = RATE
    val preSkip: Int = packets.preSkip

    private val resampler = if (sourceRate == RATE) null else SincResampler(sourceRate, RATE, channels)
    /** 48 kHz frames waiting for a whole packet. */
    private var pending = ShortArray(PACKET * channels * 4)
    private var pendingFrames = 0
    /** Real (not padding) 48 kHz frames produced so far, and the frames the packets sent decode to. */
    private var produced = 0L
    private var packetFrames = 0L
    /** Frames announced to the PC so far (the next message's first frame). */
    private var announced = 0L
    private val chunk = ShortArray(PACKET * channels)
    private var resampled = FloatArray(0)
    private var finished = false

    val holding: Boolean get() = pendingFrames > 0 || (resampler?.holding ?: false) || packets.holding

    /** Takes stereo 16-bit little-endian PCM [pcm] ([sourceFrames] frames at [sourceRate]). */
    fun encode(pcm: ByteArray, sourceFrames: Int, last: Boolean = false): Message? {
        val need = sourceFrames * channels
        val shorts = ShortArray(need)
        for (i in 0 until need) {
            val at = i * 2
            shorts[i] = ((pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)).toShort()
        }
        return encodeSamples(shorts, sourceFrames, last)
    }

    fun encodeSamples(samples: ShortArray, frames: Int, last: Boolean = false): Message? {
        if (finished) return null
        if (resampler == null) {
            ensure(pendingFrames + frames)
            System.arraycopy(samples, 0, pending, pendingFrames * channels, frames * channels)
            pendingFrames += frames
            produced += frames
        } else {
            resampler.push(samples, frames)
            if (last) resampler.finish()
            val n = resampler.available()
            if (resampled.size < n * channels) resampled = FloatArray(n * channels)
            resampler.pull(resampled, n)
            ensure(pendingFrames + n)
            for (i in 0 until n * channels) pending[pendingFrames * channels + i] = (resampled[i] * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
            pendingFrames += n
            produced += n
        }
        val list = ArrayList<ByteArray>()
        val sink: (ByteArray, Int) -> Unit = { data, len ->
            val packet = data.copyOf(len)
            list += packet
            packetFrames += PcStreamWire.opusPacketFrames(packet)
        }
        while (pendingFrames >= PACKET) feed(PACKET, sink)
        if (last) {
            // The rest, padded with silence; then silence until what's decoded (it lags by the pre-skip) reaches the last
            // real frame, counting what the encoder still holds; then everything inside it comes out.
            if (pendingFrames > 0) feed(pendingFrames, sink)
            var fed = packetFrames + packets.heldFrames
            while (fed - preSkip < produced) {
                chunk.fill(0)
                packets.encode(chunk, PACKET, sink)
                fed += PACKET
            }
            packets.finish(sink)
            finished = true
        }
        if (list.isEmpty()) return null
        val decoded = (packetFrames - preSkip).coerceAtLeast(0)
        val upTo = if (last) produced else minOf(decoded, produced)
        val first = announced
        val count = (upTo - announced).coerceAtLeast(0).toInt()
        announced = upTo
        return Message(first, count, list)
    }

    /** Encodes the first [frames] pending frames (padded to a packet with silence). */
    private fun feed(frames: Int, sink: (ByteArray, Int) -> Unit) {
        System.arraycopy(pending, 0, chunk, 0, frames * channels)
        if (frames < PACKET) chunk.fill(0, frames * channels, PACKET * channels)
        System.arraycopy(pending, frames * channels, pending, 0, (pendingFrames - frames) * channels)
        pendingFrames -= frames
        packets.encode(chunk, PACKET, sink)
    }

    private fun ensure(frames: Int) {
        if (pending.size < frames * channels) pending = pending.copyOf(maxOf(frames * channels, pending.size * 2))
    }

    fun release() = packets.release()

    companion object {
        const val RATE = 48_000
        /** 20 ms. */
        const val PACKET = 960
        /** The rates the setting offers, in kbit/s (0 is lossless). */
        val CHOICES = listOf(0, 320, 256, 192, 128)
    }
}

/** Where Opus packets come from: 48 kHz PCM in ([encode]), packets out to a sink, in order. Writer thread only. */
internal interface OpusPackets {
    /** Decoded frames to drop at the stream's start (the encoder's look-ahead). */
    val preSkip: Int
    /** Frames taken in whose packets haven't come out yet. */
    val heldFrames: Long get() = 0
    val holding: Boolean get() = heldFrames > 0
    /** Encodes [frames] frames (interleaved 16-bit); packets come out to [sink] now or with later calls. */
    fun encode(pcm: ShortArray, frames: Int, sink: (ByteArray, Int) -> Unit)
    /** No more input: everything still inside comes out. */
    fun finish(sink: (ByteArray, Int) -> Unit) {}
    fun release() {}

    companion object {
        /** Android's encoder (10+) where it can be made, else Concentus. */
        fun create(channels: Int, kbps: Int): OpusPackets =
            (if (android.os.Build.VERSION.SDK_INT >= 29) runCatching { MediaCodecOpus(channels, kbps) }.getOrNull() else null)
                ?: ConcentusOpus(channels, kbps)
    }
}

/** Concentus (pure Java libopus): constrained VBR, 20 ms packets. The fallback: it allocates a lot. */
internal class ConcentusOpus(channels: Int, kbps: Int) : OpusPackets {
    private val encoder = OpusEncoder(PcOpusEncoder.RATE, channels, OpusApplication.OPUS_APPLICATION_AUDIO).apply {
        setBitrate(kbps * 1000)
        setUseVBR(true)
        setUseConstrainedVBR(true)
        setSignalType(OpusSignal.OPUS_SIGNAL_MUSIC)
        setComplexity(COMPLEXITY)
    }
    override val preSkip = encoder.lookahead
    private val packet = ByteArray(PcStreamWire.MAX_OPUS_PACKET_BYTES)

    override fun encode(pcm: ShortArray, frames: Int, sink: (ByteArray, Int) -> Unit) {
        val len = encoder.encode(pcm, 0, frames, packet, 0, packet.size)
        if (len > 0) sink(packet, len)
    }

    private companion object {
        const val COMPLEXITY = 8
    }
}

/**
 * Android's own Opus encoder (MediaCodec, libopus underneath): native, no garbage. Fed on the link's writer thread, in
 * the synchronous way; its packets may come out a call or two later, and [finish] empties it.
 */
internal class MediaCodecOpus(private val channels: Int, kbps: Int) : OpusPackets {
    private val codec = android.media.MediaCodec.createEncoderByType(android.media.MediaFormat.MIMETYPE_AUDIO_OPUS).also { c ->
        try {
            val f = android.media.MediaFormat.createAudioFormat(android.media.MediaFormat.MIMETYPE_AUDIO_OPUS, PcOpusEncoder.RATE, channels)
            f.setInteger(android.media.MediaFormat.KEY_BIT_RATE, kbps * 1000)
            f.setInteger(android.media.MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
            f.setInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE, PcOpusEncoder.PACKET * channels * 2 * 4)
            c.configure(f, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
        } catch (e: Exception) {
            c.release()
            throw e
        }
    }

    /** libopus' look-ahead for music at 48 kHz (2.5 ms + 4 ms); checked against the encoder's own header when it comes. */
    override val preSkip = 312
    private val info = android.media.MediaCodec.BufferInfo()
    private val out = ByteArray(PcStreamWire.MAX_OPUS_PACKET_BYTES)
    private var inFrames = 0L
    private var outFrames = 0L
    private var eos = false
    private var released = false

    override val heldFrames: Long get() = (inFrames - outFrames).coerceAtLeast(0)

    override fun encode(pcm: ShortArray, frames: Int, sink: (ByteArray, Int) -> Unit) {
        var off = 0
        var waits = 0
        while (off < frames) {
            val i = codec.dequeueInputBuffer(WAIT_US)
            if (i < 0) {
                drain(sink)
                check(++waits < 200) { "Opus encoder takes no input" }
                continue
            }
            val buf = codec.getInputBuffer(i) ?: continue
            buf.clear()
            buf.order(java.nio.ByteOrder.nativeOrder())
            val n = minOf(frames - off, buf.remaining() / (2 * channels))
            buf.asShortBuffer().put(pcm, off * channels, n * channels)
            codec.queueInputBuffer(i, 0, n * 2 * channels, inFrames * 1_000_000L / PcOpusEncoder.RATE, 0)
            inFrames += n
            off += n
            drain(sink)
        }
    }

    override fun finish(sink: (ByteArray, Int) -> Unit) {
        val i = codec.dequeueInputBuffer(WAIT_US * 50)
        if (i >= 0) codec.queueInputBuffer(i, 0, 0, inFrames * 1_000_000L / PcOpusEncoder.RATE, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        var tries = 0
        while (!eos && tries++ < 200) drain(sink, WAIT_US)
    }

    private fun drain(sink: (ByteArray, Int) -> Unit, waitUs: Long = 0) {
        while (true) {
            val o = codec.dequeueOutputBuffer(info, waitUs)
            if (o == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (o < 0) return
            val buf = codec.getOutputBuffer(o)
            if (buf != null && info.size > 0) {
                buf.position(info.offset)
                val len = minOf(info.size, out.size)
                buf.get(out, 0, len)
                if (info.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) checkHeader(len)
                else {
                    outFrames += PcStreamWire.opusPacketFrames(out.copyOf(len))
                    sink(out, len)
                }
            }
            codec.releaseOutputBuffer(o, false)
            if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { eos = true; return }
        }
    }

    /** The encoder's OpusHead: its pre-skip should be the one announced; if not, said in the log (a few ms off at most). */
    private fun checkHeader(len: Int) {
        if (len < 12 || String(out, 0, 8, Charsets.US_ASCII) != "OpusHead") return
        val skip = (out[10].toInt() and 0xFF) or ((out[11].toInt() and 0xFF) shl 8)
        if (skip != preSkip) AudioDiagnostics.log("bridge", "Opus encoder's pre-skip is $skip, not $preSkip")
    }

    override fun release() {
        if (released) return
        released = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private companion object {
        const val WAIT_US = 10_000L
    }
}

/**
 * A windowed-sinc resampler (Kaiser window, 32 taps a side, 256 phases with linear interpolation between them), for the
 * low bitrate mode only: Opus is 48 kHz, a 44.1 kHz song isn't. Zero-phase: output frame k is the input at time
 * k / [outRate], so nothing is shifted; the end is flushed by [finish] (the input past the last frame counts as silence),
 * and exactly round(input x out / in) frames come out.
 */
internal class SincResampler(private val inRate: Int, private val outRate: Int, private val channels: Int) {
    private val cutoff = 0.97 * minOf(1.0, outRate.toDouble() / inRate)
    private val table = Array(PHASES + 1) { p ->
        val frac = p.toDouble() / PHASES
        FloatArray(2 * HALF) { j ->
            val d = (j - HALF + 1) - frac
            (cutoff * sinc(cutoff * d) * kaiser(d / HALF)).toFloat()
        }
    }
    /** Input kept: frames from [base] on, interleaved. */
    private var input = FloatArray(4096 * channels)
    private var inputFrames = 0
    private var base = -HALF.toLong()
    private var totalIn = 0L
    private var nextOut = 0L
    private var finished = false
    private var outLimit = Long.MAX_VALUE

    init {
        inputFrames = HALF
    }

    val holding: Boolean get() = !finished && totalIn > 0

    fun push(samples: ShortArray, frames: Int) {
        ensure(inputFrames + frames)
        val at = inputFrames * channels
        for (i in 0 until frames * channels) input[at + i] = samples[i] / 32768f
        inputFrames += frames
        totalIn += frames
    }

    fun finish() {
        if (finished) return
        finished = true
        outLimit = (totalIn * outRate + inRate / 2) / inRate
        ensure(inputFrames + HALF + 1)
        input.fill(0f, inputFrames * channels, (inputFrames + HALF + 1) * channels)
        inputFrames += HALF + 1
    }

    fun available(): Int {
        var n = 0L
        var k = nextOut
        while (k < outLimit) {
            val i0 = k * inRate / outRate
            if (i0 + HALF >= base + inputFrames) break
            n++
            k++
        }
        return n.toInt()
    }

    fun pull(out: FloatArray, frames: Int) {
        for (f in 0 until frames) {
            val num = nextOut * inRate
            val i0 = num / outRate
            val rem = (num % outRate).toDouble() / outRate
            val pos = rem * PHASES
            val p = pos.toInt()
            val t = (pos - p).toFloat()
            val a = table[p]
            val b = table[p + 1]
            val start = (i0 - HALF + 1 - base).toInt()
            for (c in 0 until channels) {
                var acc = 0f
                var idx = start * channels + c
                for (j in 0 until 2 * HALF) {
                    acc += input[idx] * (a[j] + (b[j] - a[j]) * t)
                    idx += channels
                }
                out[f * channels + c] = acc
            }
            nextOut++
        }
        val keepFrom = nextOut * inRate / outRate - HALF + 1
        val drop = (keepFrom - base).toInt()
        if (drop > 0 && drop <= inputFrames) {
            System.arraycopy(input, drop * channels, input, 0, (inputFrames - drop) * channels)
            inputFrames -= drop
            base += drop
        }
    }

    private fun ensure(frames: Int) {
        if (input.size < frames * channels) input = input.copyOf(maxOf(frames * channels, input.size * 2))
    }

    private companion object {
        const val HALF = 32
        const val PHASES = 256
        const val BETA = 9.0

        fun sinc(x: Double): Double = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)

        fun kaiser(x: Double): Double {
            if (abs(x) >= 1) return 0.0
            return bessel0(BETA * sqrt(1 - x * x)) / bessel0(BETA)
        }

        fun bessel0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            var k = 1
            while (term > 1e-12 * sum) {
                term *= (x / (2 * k)) * (x / (2 * k))
                sum += term
                k++
            }
            return sum
        }
    }
}
