package com.prism.music.bridge

import android.content.Context
import android.media.AudioDeviceInfo
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import com.prism.music.sync.link.PcStreamWire
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

/**
 * Where a player's finished audio goes: the phone's own AudioTrack as always, or, while [PcAudioBridge] routes to the
 * PC, a [PcAudioOutput]. Media3's DefaultAudioSink asks for a new output after every flush (each seek, a new song in
 * another format), so a switch takes effect at the next one; [PcAudioBridge] makes one by seeking to where it is.
 */
@OptIn(UnstableApi::class)
class PcOutputProvider(
    context: Context,
    private val bridge: PcAudioBridge,
) : ForwardingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build()) {

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        if (bridge.routing) {
            val format = PcAudioOutput.Format.of(config)
            if (format != null) {
                PcAudioOutput.open(bridge, config, format)?.let { return it }
            }
        }
        return super.getAudioOutput(config)
    }
}

/**
 * One player's output to the PC: the finished PCM DefaultAudioSink writes goes to the PC as stereo 16-bit frames,
 * paced by how much the PC has actually played. The position it reports is the PC's clock, smoothed between reports,
 * so the player's position, lyrics and Mix timing follow what is heard.
 */
@OptIn(UnstableApi::class)
class PcAudioOutput internal constructor(
    private val stream: PcAudioBridge.PcStreamHandle,
    private val config: AudioOutputProvider.OutputConfig,
    /** Bytes per source frame as written to us. */
    private val frameBytes: Int,
    /** Source channel count (the stream sent to the PC is always stereo 16-bit). */
    private val sourceChannels: Int,
) : AudioOutput {
    private val rate = config.sampleRate
    private val listeners = CopyOnWriteArrayList<AudioOutput.Listener>()
    private var playing = false
    /** The last position reported, in frames: it never goes back. */
    private var reported = 0L
    private var advancingSaid = false
    private var underrunsSeen = 0L
    private var pcm = ByteArray(0)

    private var clock = 0.0
    private var clockAt = 0L
    private var clockRunning = false

    override fun play() {
        playing = true
        stream.control(PcStreamWire.OP_PLAY)
    }

    override fun pause() {
        playing = false
        stream.control(PcStreamWire.OP_PAUSE)
    }

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        val wantFrames = buffer.remaining() / frameBytes
        if (wantFrames == 0) return true
        val take = minOf(wantFrames, stream.room())
        if (take <= 0) {
            // Buffer full: ask the PC how far it has played so room opens up (and keep the position fresh).
            stream.refreshStatus()
            return false
        }
        val bytes = take * 4
        if (pcm.size < bytes) pcm = ByteArray(bytes)
        encodeStereo16(buffer, config.encoding, sourceChannels, take, pcm)
        val firstFrame = synchronized(stream.lock) { stream.acceptedFrames }
        if (!stream.push(firstFrame, take, pcm.copyOf(bytes))) return false
        buffer.position(buffer.position() + take * frameBytes)
        return !buffer.hasRemaining()
    }

    override fun flush() {
        stream.closeStream()
    }

    override fun stop() {
        stream.control(PcStreamWire.OP_DRAIN)
    }

    override fun release() {
        stream.closeStream()
        for (l in listeners) l.onReleased()
    }

    override fun setVolume(volume: Float) {
        stream.control(PcStreamWire.OP_GAIN, volume)
    }

    override fun isOffloadedPlayback() = false
    override fun getAudioSessionId() = config.audioSessionId
    override fun getSampleRate() = rate
    override fun getBufferSizeInFrames(): Long = rate / 25L

    override fun getPositionUs(): Long {
        val now = System.nanoTime()
        var frames: Long
        var underruns: Long
        var advancing = false
        var cap = Long.MAX_VALUE
        synchronized(stream.lock) {
            frames = stream.pcPlayed
            underruns = stream.pcUnderruns
            if (stream.pcState == PcStreamWire.STATE_ENDED) frames = stream.acceptedFrames
            val age = now - stream.statusAt
            if (playing && stream.pcState == PcStreamWire.STATE_PLAYING && stream.statusAt != 0L && age in 0 until FRESH_NS) {
                advancing = true
                cap = minOf(stream.pcReceived, stream.acceptedFrames)
                frames = minOf(frames + age * rate / 1_000_000_000L, cap)
            }
        }
        if (!advancing) {
            clockRunning = false
        } else if (!clockRunning || now - clockAt > FRESH_NS) {
            clock = maxOf(frames, reported).toDouble()
            clockRunning = true
        } else {
            val dt = (now - clockAt).toDouble()
            var next = clock + dt * rate / 1e9
            val err = frames - next
            next += if (kotlin.math.abs(err) > SNAP_S * rate) err else err * minOf(1.0, dt / SLEW_NS)
            clock = next
            frames = minOf(next.toLong(), cap)
        }
        clockAt = now
        if (frames < reported) frames = reported
        reported = frames
        if (!advancingSaid && frames > 0) {
            advancingSaid = true
            val startedAt = System.currentTimeMillis() - frames * 1000 / rate
            for (l in listeners) l.onPositionAdvancing(startedAt)
        }
        if (underruns > underrunsSeen) {
            underrunsSeen = underruns
            for (l in listeners) l.onUnderrun()
        }
        return frames * 1_000_000L / rate
    }

    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
    override fun isStalled() = false
    override fun addListener(listener: AudioOutput.Listener) { listeners += listener }
    override fun removeListener(listener: AudioOutput.Listener) { listeners -= listener }
    override fun setPlaybackParameters(playbackParams: PlaybackParameters) = Unit
    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) = Unit
    override fun setOffloadEndOfStream() = Unit
    override fun attachAuxEffect(effectId: Int) = Unit
    override fun setAuxEffectSendLevel(level: Float) = Unit
    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) = Unit

    /** What the bridge carries for an output config: source channel count and bytes per frame. */
    class Format(val channels: Int, val frameBytes: Int) {
        companion object {
            fun of(config: AudioOutputProvider.OutputConfig): Format? {
                if (config.isOffload || config.isTunneling || config.usePlaybackParameters) return null
                val inBytes = when (config.encoding) {
                    C.ENCODING_PCM_8BIT -> 1
                    C.ENCODING_PCM_16BIT -> 2
                    C.ENCODING_PCM_24BIT -> 3
                    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
                    else -> return null
                }
                val channels = Integer.bitCount(config.channelMask).let { if (it == 0) 2 else it }
                if (channels !in 1..8) return null
                return Format(channels, inBytes * channels)
            }
        }
    }

    companion object {
        private const val SLEW_NS = 400_000_000.0
        private const val SNAP_S = 0.25
        private const val FRESH_NS = 500_000_000L
        /** A stream starts on the PC once this much is there (and again after running dry). */
        const val START_THRESHOLD_MS = 250

        /** An output to the PC for [config] in [format], or null when no session is up. */
        fun open(bridge: PcAudioBridge, config: AudioOutputProvider.OutputConfig, format: Format): PcAudioOutput? {
            val stream = bridge.openStream(config.sampleRate, 2, 16, START_THRESHOLD_MS, 1f) ?: return null
            return PcAudioOutput(stream, config, format.frameBytes, format.channels)
        }

        /**
         * Reads [frames] source frames of [encoding] PCM from [src] (without advancing it) and writes them as stereo
         * 16-bit little-endian PCM into [dst]. Mono is copied to both sides; more than two channels are folded down to
         * left/right.
         */
        internal fun encodeStereo16(src: ByteBuffer, encoding: Int, channels: Int, frames: Int, dst: ByteArray) {
            val b = src.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val base = src.position()
            var p = base
            var out = 0
            fun sample(index: Int): Float = when (encoding) {
                C.ENCODING_PCM_16BIT -> b.getShort(p + index * 2) / 32768f
                C.ENCODING_PCM_8BIT -> ((b.get(p + index).toInt() and 0xFF) - 128) / 128f
                C.ENCODING_PCM_24BIT -> {
                    val at = p + index * 3
                    val v = (b.get(at).toInt() and 0xFF) or ((b.get(at + 1).toInt() and 0xFF) shl 8) or (b.get(at + 2).toInt() shl 16)
                    v / 8388608f
                }
                C.ENCODING_PCM_32BIT -> b.getInt(p + index * 4) / 2147483648f
                C.ENCODING_PCM_FLOAT -> b.getFloat(p + index * 4)
                else -> 0f
            }
            val step = when (encoding) {
                C.ENCODING_PCM_8BIT -> 1
                C.ENCODING_PCM_16BIT -> 2
                C.ENCODING_PCM_24BIT -> 3
                else -> 4
            } * channels
            for (f in 0 until frames) {
                val left: Float
                val right: Float
                if (channels == 1) {
                    left = sample(0)
                    right = left
                } else if (channels == 2) {
                    left = sample(0)
                    right = sample(1)
                } else {
                    var l = sample(0)
                    var r = sample(1)
                    for (c in 2 until channels) {
                        val v = sample(c) * 0.5f
                        l += v
                        r += v
                    }
                    left = l
                    right = r
                }
                val l = (left.coerceIn(-1f, 1f) * 32767f).roundToInt().coerceIn(-32768, 32767)
                val r = (right.coerceIn(-1f, 1f) * 32767f).roundToInt().coerceIn(-32768, 32767)
                dst[out++] = (l and 0xFF).toByte()
                dst[out++] = ((l shr 8) and 0xFF).toByte()
                dst[out++] = (r and 0xFF).toByte()
                dst[out++] = ((r shr 8) and 0xFF).toByte()
                p += step
            }
        }
    }
}
