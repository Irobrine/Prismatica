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
import com.prism.music.playback.AudioDiagnostics
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

/**
 * Where a player's finished audio goes: the phone's own AudioTrack as always, or, while [PcBridge] routes to the PC,
 * a [BridgeAudioOutput]. Media3's `DefaultAudioSink` asks for a new output after every flush (each seek, a new song
 * in another format), so a switch takes effect at the next one; [PcBridge] makes one by seeking to where it is.
 */
@OptIn(UnstableApi::class)
class BridgeOutputProvider(
    context: Context,
    private val bridge: PcBridge,
    /** This player's render trace (its chain has the hooks and the [BridgeRenderTap]); null: never a render stream. */
    private val trace: RenderTrace? = null,
) : ForwardingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build()) {

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        if (bridge.routing) {
            // A format the bridge can't carry (encoded passthrough, more than 8 channels) plays on the phone as before.
            val format = BridgeAudioOutput.Format.of(config) ?: run {
                bridge.link.remoteLog("output: on the phone (the bridge can't carry encoding ${config.encoding}, mask ${config.channelMask})")
                return super.getAudioOutput(config)
            }
            // A PC with the library's copy: it plays from that (docs/pc-library-sync.md, "Render streams").
            if (BridgeAudioOutput.renders(trace, bridge.renderNow)) {
                BridgeAudioOutput.openRender(bridge.link, config, format, trace!!, bridge.renderFx)?.let { return it }
            }
            // Connected: to the PC. The link just gone (the bridge hasn't switched back yet): parked, not the phone's
            // speaker (with Android's equalizer on top of the bridge's) for a moment before it pauses.
            BridgeAudioOutput.open(bridge.link, config, format, bridge.opusKbps)?.let { return it }
            AudioDiagnostics.log("bridge", "output parked: the link isn't up")
            return BridgeAudioOutput.parked(bridge.link, config, format)
        }
        return super.getAudioOutput(config)
    }
}

/**
 * One player's output to the PC: the PCM `DefaultAudioSink` writes (after every processor) goes to a [LinkStream], and
 * the position it reports is the PC's: what has actually been played there. So the player's position, the lyrics, Mix's
 * timing and the end of a song follow what is heard. The player's volume (Mix's crossfade, the play/pause fade,
 * ducking) is sent along and applied on the PC as it plays, as an AudioTrack applies it.
 */
@OptIn(UnstableApi::class)
class BridgeAudioOutput internal constructor(
    private val stream: LinkStream,
    private val config: AudioOutputProvider.OutputConfig,
    /** Bytes per frame as written to us. */
    private val frameBytes: Int,
    /**
     * Render mode (docs/pc-library-sync.md, "Render streams", 3): [stream] is a render stream and this player's trace
     * feeds it. The PCM written here is taken as always (`min(want, room)`), then dropped: it only moves the grant.
     */
    private val trace: RenderTrace? = null,
    /** The live effects (EQ, headphone EQ, spatial, chain volume, Sing), sent as RSTREAM_FX now when they change. */
    private val fxNow: (() -> List<BridgeLibraryProtocol.Fx>)? = null,
    /** The live effects as RSTREAM_OPEN carried them. */
    fxAtOpen: List<BridgeLibraryProtocol.Fx> = emptyList(),
) : AudioOutput {
    private val rate = config.sampleRate
    private val listeners = CopyOnWriteArrayList<AudioOutput.Listener>()
    private var scratch = IntArray(0)
    private var playing = false
    /** The last position reported, in frames: it never goes back. */
    private var reported = 0L
    private var advancingSaid = false
    private var underrunsSeen = 0L

    /** Where the tap's pieces, effects and inline audio go (render mode). */
    private val port: RenderTrace.Port? = if (trace == null) null else object : RenderTrace.Port {
        private var samples = IntArray(0)
        override val streamId: Int get() = stream.id
        override fun send(message: ByteArray) = stream.lock.withLock { stream.queueRender(message) }
        override fun inlineRoom(): Int = stream.lock.withLock { stream.inlineRoom() }
        override fun inline(at: Long, pcm: ByteBuffer, encoding: Int, frames: Int) {
            val n = frames * stream.channels
            if (samples.size < n) samples = IntArray(n)
            toSamples(pcm, encoding, n, samples)
            stream.lock.withLock { stream.pushInline(at, samples, frames) }
        }
    }

    init {
        port?.let { p ->
            trace!!.attach(p)
            renderStreams += stream.id
        }
    }

    /** The live effects last sent, by parameter, and when they were last looked at. */
    private val fxSent = HashMap<Int, BridgeLibraryProtocol.Fx>().apply { fxAtOpen.forEach { put(it.param, it) } }
    private var fxLookedAt = System.nanoTime()

    override fun play() {
        playing = true
        stream.lock.withLock { stream.play(true) }
    }

    override fun pause() {
        playing = false
        stream.lock.withLock { stream.play(false) }
    }

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        val wantFrames = buffer.remaining() / frameBytes
        if (wantFrames == 0) return true
        if (port != null) {
            // Render mode: the PC renders this from its copy (or the inline audio the tap sent); here it only says how far.
            val take = stream.lock.withLock { minOf(wantFrames, stream.room()) }
            if (take > 0) {
                buffer.position(buffer.position() + take * frameBytes)
                stream.lock.withLock { stream.accept(take) }
            }
            liveFx()
            return !buffer.hasRemaining()
        }
        val take = stream.lock.withLock { minOf(wantFrames, stream.room()) }
        if (take > 0) {
            val n = take * stream.channels
            if (scratch.size < n) scratch = IntArray(n)
            toSamples(buffer, config.encoding, n, scratch)
            stream.lock.withLock { stream.push(scratch, take) }
        }
        return !buffer.hasRemaining()
    }

    /** Render mode: the live effects that changed since last sent go as RSTREAM_FX now (looked at every 100 ms). */
    private fun liveFx() {
        val f = fxNow ?: return
        val now = System.nanoTime()
        if (now - fxLookedAt < FX_EVERY_NS) return
        fxLookedAt = now
        val all = runCatching { f() }.getOrNull() ?: return
        val changed = all.filter { fxSent[it.param] != it }
        if (changed.isEmpty()) return
        for (fx in changed) fxSent[fx.param] = fx
        stream.lock.withLock { stream.queueRender(BridgeLibraryProtocol.rstreamFx(stream.id, BridgeLibraryProtocol.AT_NOW, changed)) }
    }

    private fun letGo() {
        port?.let { p ->
            trace!!.detach(p)
            renderStreams -= stream.id
        }
    }

    override fun flush() {
        // Media3 releases the output on a flush rather than flushing it; should it flush, what was sent is dropped.
        letGo()
        stream.lock.withLock { stream.close() }
    }

    override fun stop() {
        stream.lock.withLock { stream.drain() }
    }

    override fun release() {
        letGo()
        stream.lock.withLock { stream.close() }
        for (l in listeners) l.onReleased()
    }

    override fun setVolume(volume: Float) {
        stream.lock.withLock { stream.gain(volume) }
    }

    override fun isOffloadedPlayback() = false
    override fun getAudioSessionId() = config.audioSessionId
    override fun getSampleRate() = rate
    /**
     * Small, like a phone's own output: Media3 only uses it to decide how long the playback thread may sleep (half of it),
     * and at a second it woke twice a second, so the player's position (the lyrics, the progress) moved in half-second
     * steps. How much goes to the PC is limited by [LinkStream.room], not by this.
     */
    override fun getBufferSizeInFrames(): Long = rate / 25L

    /**
     * The position, as a clock: while the PC plays it runs in real time and is pulled gently towards what the PC reports
     * (every 100 ms, dated by the link's round trip), so the lyrics and the progress move smoothly with what's heard
     * instead of stepping with each report. A big difference (a seek, a stall) is taken at once. Never back, never past
     * what the PC has.
     */
    private var clock = 0.0
    private var clockAt = 0L
    private var clockRunning = false

    override fun getPositionUs(): Long {
        val now = System.nanoTime()
        var frames: Long
        var underruns: Long
        var advancing = false
        var cap = Long.MAX_VALUE
        stream.lock.withLock {
            frames = stream.pcPlayed
            underruns = stream.pcUnderruns
            // Played to the end on the PC: all of it, exactly (an Opus stream's frames, counted at 48 kHz and brought
            // back to the song's rate, can come out a frame short, and the player would wait for that frame forever).
            if (stream.pcState == BridgeProtocol.STATE_ENDED) frames = stream.acceptedFrames
            // Between the PC's reports the position moves on in real time, but no further than the PC had, and not at all
            // once its reports stop coming (a link going down keeps the last place confirmed).
            val age = now - stream.statusAt
            if (playing && stream.pcState == BridgeProtocol.STATE_PLAYING && stream.statusAt != 0L && age in 0 until FRESH_NS) {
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
    /**
     * A parked output (made while the link was down) that has taken nothing yet asks to be made again once the link is
     * back: Media3 then builds a new output, which goes to the PC (nothing heard is lost; at most the buffer in hand).
     * A stream that was playing when the link went is left to [PcBridge] (a seek back to the place the PC confirmed).
     */
    override fun isStalled() = stream.id < 0 && stream.lock.withLock { stream.acceptedFrames == 0L } && stream.linkReady
    override fun addListener(listener: AudioOutput.Listener) { listeners += listener }
    override fun removeListener(listener: AudioOutput.Listener) { listeners -= listener }
    // Speed and pitch are Sonic's, in the processor chain ([open] only takes outputs that don't do them).
    override fun setPlaybackParameters(playbackParams: PlaybackParameters) = Unit
    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) = Unit
    override fun setOffloadEndOfStream() = Unit
    override fun attachAuxEffect(effectId: Int) = Unit
    override fun setAuxEffectSendLevel(level: Float) = Unit
    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) = Unit

    /** What the bridge carries for an output config: FLAC [bits], [channels], and the bytes per frame it's written in. */
    class Format(val bits: Int, val channels: Int, val frameBytes: Int) {
        companion object {
            /** Null when the bridge can't take it (not PCM, more than 8 channels, speed done by the output). */
            fun of(config: AudioOutputProvider.OutputConfig): Format? {
                if (config.isOffload || config.isTunneling || config.usePlaybackParameters) return null
                val bits = bitsFor(config.encoding) ?: return null
                val channels = Integer.bitCount(config.channelMask)
                if (channels !in 1..8) return null
                val inBytes = when (config.encoding) {
                    C.ENCODING_PCM_8BIT -> 1
                    C.ENCODING_PCM_16BIT -> 2
                    C.ENCODING_PCM_24BIT -> 3
                    else -> 4
                }
                return Format(bits, channels, inBytes * channels)
            }
        }
    }

    companion object {
        /** The clock follows the PC's reports over this long, and jumps to them past [SNAP_S] seconds apart. */
        private const val SLEW_NS = 400_000_000.0
        private const val SNAP_S = 0.25
        /** How long a PC report is good for: past it the position waits for the next one. */
        private const val FRESH_NS = 500_000_000L
        /** A stream starts on the PC once this much is there (and again after running dry). */
        const val START_THRESHOLD_MS = 1_000
        /** A render stream starts once the PC has rendered this much (docs/pc-library-sync.md, "Render streams", 6). */
        const val RENDER_START_THRESHOLD_MS = 250
        /** How often render mode looks at the live effects. */
        private const val FX_EVERY_NS = 100_000_000L

        /** The render streams open now (their ids): RSTREAM_MISS for one of them moves the player ([PcBridge]). */
        internal val renderStreams: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /**
         * Whether a new output opens a render stream: a player with a trace, render mode on for this PC ([renderNow]),
         * and Media3's own silence skipper off (an episode under it plays on today's path, exactly as before: the
         * skipper runs after the tap, so a render stream's numbering would drift).
         */
        fun renders(trace: RenderTrace?, renderNow: Boolean): Boolean = trace != null && renderNow && !trace.skipperOn

        /** An output to the PC for [config] in [format], or null when not connected. */
        fun open(link: BridgeLink, config: AudioOutputProvider.OutputConfig, format: Format, opusKbps: Int = 0): BridgeAudioOutput? {
            val stream = link.openStream(config.sampleRate, format.channels, format.bits, waveMask(config.channelMask), START_THRESHOLD_MS, 1f, opusKbps) ?: return null
            return BridgeAudioOutput(stream, config, format.frameBytes)
        }

        /**
         * A render stream's output for [config] in [format], fed by [trace] (its tap), with [fxNow]'s effects and the
         * trace's song gain and speed at its frame 0; null when not connected or the PC doesn't take render streams.
         * Playback thread (the stream's frame 0 is the tap's next frame).
         */
        fun openRender(
            link: BridgeLink, config: AudioOutputProvider.OutputConfig, format: Format, trace: RenderTrace,
            fxNow: (() -> List<BridgeLibraryProtocol.Fx>)?,
        ): BridgeAudioOutput? {
            val live = fxNow?.let { f -> runCatching { f() }.getOrNull() }.orEmpty()
            val stream = link.openRenderStream(
                config.sampleRate, format.channels, format.bits, waveMask(config.channelMask), RENDER_START_THRESHOLD_MS, 1f,
                live + trace.positional(),
            ) ?: return null
            return BridgeAudioOutput(stream, config, format.frameBytes, trace, fxNow, live)
        }

        /** An output that takes nothing and stays put, until the player is moved back to the phone. */
        fun parked(link: BridgeLink, config: AudioOutputProvider.OutputConfig, format: Format): BridgeAudioOutput =
            BridgeAudioOutput(link.parkedStream(config.sampleRate, format.channels, format.bits), config, format.frameBytes)

        /** The FLAC bit depth for a PCM encoding: 16-bit stays 16, 24/32-bit and float go as 24 (FLAC has no float). */
        internal fun bitsFor(encoding: Int): Int? = when (encoding) {
            C.ENCODING_PCM_8BIT, C.ENCODING_PCM_16BIT -> 16
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 24
            else -> null
        }

        /**
         * Android's output channel mask as WAVE's `SPEAKER_*` bits: Android's positions from front left to side right
         * are WAVE's, two bits up, in the same order (which is also both sides' interleaving order). Android's mono is
         * its front-left bit; on the PC it is front centre, as WAVE's mono is (front left would play on one side only).
         */
        internal fun waveMask(androidMask: Int): Int =
            if (Integer.bitCount(androidMask) == 1) SPEAKER_FRONT_CENTER else (androidMask and 0x1FFC) ushr 2

        private const val SPEAKER_FRONT_CENTER = 0x4

        /** Reads [n] samples of [encoding] PCM from [src] (advancing it) into [dst] as integers at [bitsFor]'s depth. */
        internal fun toSamples(src: ByteBuffer, encoding: Int, n: Int, dst: IntArray) {
            val b = src.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            when (encoding) {
                C.ENCODING_PCM_16BIT -> {
                    val s = b.asShortBuffer()
                    for (i in 0 until n) dst[i] = s.get(i).toInt()
                    src.position(src.position() + n * 2)
                }
                C.ENCODING_PCM_8BIT -> {
                    // Unsigned 8-bit, placed in 16 bits exactly.
                    var p = src.position()
                    for (i in 0 until n) dst[i] = ((b.get(p++).toInt() and 0xFF) - 128) shl 8
                    src.position(p)
                }
                C.ENCODING_PCM_24BIT -> {
                    var p = src.position()
                    for (i in 0 until n) {
                        val v = (b.get(p).toInt() and 0xFF) or ((b.get(p + 1).toInt() and 0xFF) shl 8) or (b.get(p + 2).toInt() shl 16)
                        dst[i] = v
                        p += 3
                    }
                    src.position(p)
                }
                C.ENCODING_PCM_32BIT -> {
                    val s = b.asIntBuffer()
                    for (i in 0 until n) {
                        // Rounded to 24 bits (FLAC frames carry at most 24 here).
                        val v = s.get(i).toLong()
                        dst[i] = ((v + 128) shr 8).coerceIn(-8_388_608L, 8_388_607L).toInt()
                    }
                    src.position(src.position() + n * 4)
                }
                C.ENCODING_PCM_FLOAT -> {
                    val s = b.asFloatBuffer()
                    for (i in 0 until n) dst[i] = (s.get(i) * 8_388_608f).roundToInt().coerceIn(-8_388_608, 8_388_607)
                    src.position(src.position() + n * 4)
                }
                else -> error("not PCM: $encoding")
            }
        }
    }
}
