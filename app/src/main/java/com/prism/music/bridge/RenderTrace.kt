package com.prism.music.bridge

import androidx.media3.common.MediaItem
import com.prism.music.playback.NormalizerProcessor
import java.nio.ByteBuffer

/**
 * What the processors that place frames hold (docs/pc-library-sync.md, "Render streams"): a [RenderSink] that also says
 * which form a media item plays as. [EdgeSilenceProcessor][com.prism.music.playback.EdgeSilenceProcessor] (main) and
 * [ShiftProcessor][com.prism.music.playback.ShiftProcessor] (Mix's tail) take one.
 */
interface RenderRuns : RenderSink {
    /** The form [item] plays as, or "" when it can't be copied (live, an episode under Media3's skipper, unknown): inline. */
    fun formOf(item: MediaItem): String
}

/**
 * One player's trace for render mode (docs/pc-library-sync.md, "Render streams", 1): the runs the last processors that
 * change frame counts put out ([onRun], [onSilence]), in order, and the positional effects ([onFx] from them and the
 * chain's speed and pitch, [gainAt] from the normalizer), each keyed to the frame it starts at, counted since the
 * chain's last flush. Everything between those processors and [BridgeRenderTap] is 1:1, so the tap, counting the frames
 * it passes since the same flush, finds which run each of its frames is and which effects start where.
 *
 * The tap's frames are also counted per render stream ([streamFrames], from the stream's frame 0 at [attach]): the
 * pre-Sonic frames RSTREAM_PIECE and RSTREAM_FX are numbered in. A flush (a seek, a speed change, a new song in another
 * format) starts the "since flush" count again, not the stream's: Media3 flushes the processors after a speed change on
 * the same output (and drains them first, so nothing is lost); a new output comes with a new stream.
 *
 * Playback thread (one player's), except [detach] (Media3 may release an output elsewhere) and [port] reads.
 */
class RenderTrace(private val formResolver: (MediaItem) -> String = { "" }) : RenderRuns, NormalizerProcessor.GainSink {

    /** Where the tap's decisions go: a render stream's output ([BridgeAudioOutput] in render mode). */
    interface Port {
        val streamId: Int

        /** A control message for the stream (RSTREAM_PIECE, RSTREAM_FX), in order. */
        fun send(message: ByteArray)

        /** How many inline frames [inline] takes now; [Int.MAX_VALUE] when what it's given is dropped (a stream closed). */
        fun inlineRoom(): Int

        /** [frames] frames of [pcm] (from its position, in [encoding]) go inline, numbered from pre-Sonic frame [at]. */
        fun inline(at: Long, pcm: ByteBuffer, encoding: Int, frames: Int)
    }

    /** A run of frames as the edges/shift put them out: [mediaId]'s [formId] from [sourceFrame], or silence. */
    class Run internal constructor(
        val silence: Boolean,
        val mediaId: String,
        val formId: String,
        sourceFrame: Long,
        frames: Long,
    ) {
        /** The source frame of the run's next frame (moves on as the tap passes it). */
        var sourceFrame = sourceFrame
            internal set
        /** Frames of it the tap hasn't passed yet. */
        var frames = frames
            internal set

        override fun toString() = if (silence) "silence×$frames" else "$mediaId/$formId@$sourceFrame×$frames"
    }

    private class Event(val at: Long, val fx: BridgeLibraryProtocol.Fx)

    private val runs = ArrayDeque<Run>()
    private val events = ArrayList<Event>()
    /** Frames the edges/shift put out since the last flush. */
    private var produced = 0L
    /** Frames the tap passed since the last flush. */
    var tapped = 0L
        private set
    /** An upstream processor reported this flush already ([onReset]); the tap's own flush then doesn't again. */
    private var resetThisFlush = false

    /** The render stream attached, or null (not rendering: the tap only keeps count). */
    @Volatile var port: Port? = null
        private set
    /** Grows with each [attach]: the tap starts its pieces afresh. */
    var attachSerial = 0
        private set
    /** Pre-Sonic frames into the attached stream since [attach] (its frame numbers). */
    var streamFrames = 0L
        private set

    /** The song gain and speed/pitch as of the tap's position (for a new stream's RSTREAM_OPEN). */
    var songGain: BridgeLibraryProtocol.Fx.SongGain? = null
        private set
    var speedPitch: BridgeLibraryProtocol.Fx.SpeedPitch? = null
        private set

    /**
     * Media3's own silence skipper is on (podcast episodes; the chain says so as Media3 sets it). It runs after the tap,
     * so its frames can't be numbered there: such audio goes on today's path ([BridgeAudioOutput.renders]).
     */
    @Volatile var skipperOn = false
        private set

    /**
     * The skipper came on while a render stream is attached (an episode became current in a reused output, or its
     * setting arrived after the output opened): the outputs must be made again, on today's path. Playback thread.
     */
    @Volatile var onSkipper: (() -> Unit)? = null
    private var skipperSaidFor = -1

    /** The chain applied Media3's skipper setting. Playback thread. */
    fun skipperChanged(on: Boolean) {
        skipperOn = on
        if (on && port != null && skipperSaidFor != attachSerial) {
            skipperSaidFor = attachSerial
            runCatching { onSkipper?.invoke() }
        }
    }

    /** The positional effects as of the tap's position, for RSTREAM_OPEN. */
    fun positional(): List<BridgeLibraryProtocol.Fx> = listOfNotNull(songGain, speedPitch)

    override fun formOf(item: MediaItem): String = runCatching { formResolver(item) }.getOrDefault("")

    override fun onRun(mediaId: String, formId: String, sourceFrame: Long, frames: Int) {
        if (frames <= 0) return
        val last = runs.lastOrNull()
        if (last != null && !last.silence && last.mediaId == mediaId && last.formId == formId && last.sourceFrame + last.frames == sourceFrame) {
            last.frames += frames
        } else {
            runs.addLast(Run(false, mediaId, formId, sourceFrame, frames.toLong()))
        }
        produced += frames
    }

    override fun onSilence(frames: Int) {
        if (frames <= 0) return
        val last = runs.lastOrNull()
        if (last != null && last.silence) last.frames += frames
        else runs.addLast(Run(true, "", "", 0, frames.toLong()))
        produced += frames
    }

    /** In band: from the next frame the edges/shift put out (the chain's speed and pitch: from the tap's next frame). */
    override fun onFx(fx: BridgeLibraryProtocol.Fx) = insert(produced, fx)

    /** The normalizer's gain changes from its frame [frame] since the flush on. */
    override fun gainAt(frame: Long, gainDb: Float, glideS: Float) = insert(frame, BridgeLibraryProtocol.Fx.SongGain(gainDb, glideS))

    private fun insert(at: Long, fx: BridgeLibraryProtocol.Fx) {
        // Stable: after any at the same frame (they came first).
        var i = events.size
        while (i > 0 && events[i - 1].at > at) i--
        events.add(i, Event(at, fx))
    }

    /**
     * The chain was flushed: effects due where the tap is go now (a speed change comes just before its flush), what
     * hadn't reached the tap is gone with the flush, and the count starts again.
     */
    override fun onReset() {
        deliverDue()
        runs.clear()
        events.clear()
        produced = 0
        tapped = 0
        resetThisFlush = true
    }

    /** The tap was flushed: unless an upstream processor reported this flush, it's one now. */
    internal fun tapFlushed() {
        if (!resetThisFlush) onReset()
        resetThisFlush = false
    }

    /** A render stream starts: its frame 0 is the tap's next frame. Playback thread (the output is made there). */
    fun attach(p: Port) {
        port = p
        streamFrames = 0
        attachSerial++
    }

    /** The stream's output is done with. Any thread. */
    fun detach(p: Port) {
        if (port === p) port = null
    }

    // ---- For the tap

    /** The run at the tap's next frame, or null when none is known (frames nobody reported: inline). */
    internal fun head(): Run? {
        while (true) {
            val r = runs.firstOrNull() ?: return null
            if (r.frames > 0) return r
            runs.removeFirst()
        }
    }

    /** Frames from the tap's position to the next effect ([Long.MAX_VALUE]: none waiting). */
    internal fun untilEvent(): Long = events.firstOrNull()?.let { (it.at - tapped).coerceAtLeast(0) } ?: Long.MAX_VALUE

    /** Effects due at the tap's position: applied, and sent to the stream (at its frame now). */
    internal fun deliverDue() {
        while (events.isNotEmpty() && events[0].at <= tapped) {
            val e = events.removeAt(0)
            when (val fx = e.fx) {
                is BridgeLibraryProtocol.Fx.SongGain -> songGain = fx
                is BridgeLibraryProtocol.Fx.SpeedPitch -> speedPitch = fx
                else -> Unit
            }
            port?.let { p -> runCatching { p.send(BridgeLibraryProtocol.rstreamFx(p.streamId, streamFrames, listOf(e.fx))) } }
        }
    }

    /** The tap passed [n] frames: off the head run, on in both counts. */
    internal fun advance(n: Long) {
        var left = n
        while (left > 0) {
            val r = head() ?: break
            val k = minOf(left, r.frames)
            r.frames -= k
            if (!r.silence) r.sourceFrame += k
            left -= k
        }
        tapped += n
        streamFrames += n
    }

    /** Frames reported but not yet through the tap (for tests and checks). */
    internal val pending: Long get() = produced - tapped
}
