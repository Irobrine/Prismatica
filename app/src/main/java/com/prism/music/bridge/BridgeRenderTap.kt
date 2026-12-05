package com.prism.music.bridge

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Render mode's tap (docs/pc-library-sync.md, "Render streams", 2): last in a player's processor list, it passes the
 * sound through untouched and only watches it. It counts the pre-Sonic frames it passes ([RenderTrace]: between the
 * edges/shift and here every processor is 1:1), and while a render stream is attached ([RenderTrace.port]) it says
 * what each run of them is:
 *
 * - **copy** (RSTREAM_PIECE 1) when the PC can play that part from its own copy ([copyable]: it holds the form, it isn't
 *   live or an episode under Media3's skipper (the trace names no form for those), and with Sing on it has the stems);
 * - **silence** (2) for the silence Mix's shift adds;
 * - **inline** (3) for the rest: the processed PCM itself goes to the stream, numbered in pre-Sonic frames.
 *
 * A new piece goes only where the kind changes, or a copy jumps (another form, or not the next source frame). Effects
 * due at a frame go as RSTREAM_FX there. Inline audio the stream has no room for yet is left in the input (Media3 hands
 * it again), so nothing inline is lost while the link is slow.
 *
 * Without a stream attached it only keeps count: the sound and the player are exactly as without it.
 */
@OptIn(UnstableApi::class)
class BridgeRenderTap(
    private val trace: RenderTrace,
    /** May the PC copy [formId] (of [mediaId]) now. Called once per run; an exception counts as no. */
    private val copyable: (mediaId: String, formId: String) -> Boolean,
) : BaseAudioProcessor() {
    private var encoding = C.ENCODING_PCM_16BIT
    private var frameBytes = 4

    /** The last piece sent: its kind, and for a copy its form and the source frame that continues it. */
    private var pieceKind = 0
    private var pieceForm = ""
    private var pieceNext = 0L
    private var serial = -1

    /** The run last decided on, and what was decided (once per run, not per buffer). */
    private var decided: RenderTrace.Run? = null
    private var decidedCopy = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val bytes = when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> return AudioProcessor.AudioFormat.NOT_SET
        }
        encoding = inputAudioFormat.encoding
        frameBytes = bytes * inputAudioFormat.channelCount
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytes = inputBuffer.remaining()
        if (bytes == 0) return
        val frames = bytes / frameBytes
        val start = inputBuffer.position()
        val port = trace.port
        var done = 0L
        if (port == null) {
            // Not rendering: only the count (and the effects' state, for the next stream's OPEN).
            while (done < frames) {
                trace.deliverDue()
                val n = minOf(frames - done, trace.untilEvent().coerceAtLeast(1))
                trace.advance(n)
                done += n
            }
        } else {
            if (serial != trace.attachSerial) {
                serial = trace.attachSerial
                pieceKind = 0
            }
            while (done < frames) {
                trace.deliverDue()
                val run = trace.head()
                var n = minOf(frames - done, trace.untilEvent().coerceAtLeast(1))
                if (run != null) n = minOf(n, run.frames)
                val kind = when {
                    run == null -> BridgeLibraryProtocol.PIECE_INLINE
                    run.silence -> BridgeLibraryProtocol.PIECE_SILENCE
                    copies(run) -> BridgeLibraryProtocol.PIECE_COPY
                    else -> BridgeLibraryProtocol.PIECE_INLINE
                }
                if (kind == BridgeLibraryProtocol.PIECE_INLINE) {
                    val room = runCatching { port.inlineRoom() }.getOrDefault(Int.MAX_VALUE)
                    if (room <= 0) break
                    n = minOf(n, room.toLong())
                }
                piece(port, kind, run, n)
                if (kind == BridgeLibraryProtocol.PIECE_INLINE) {
                    val slice = inputBuffer.duplicate().order(inputBuffer.order())
                    slice.position(start + (done * frameBytes).toInt())
                    slice.limit(start + ((done + n) * frameBytes).toInt())
                    runCatching { port.inline(trace.streamFrames, slice, encoding, n.toInt()) }
                }
                trace.advance(n)
                done += n
            }
        }
        val passBytes = (done * frameBytes).toInt()
        if (passBytes == 0) return
        val out = replaceOutputBuffer(passBytes)
        val limit = inputBuffer.limit()
        inputBuffer.limit(start + passBytes)
        out.put(inputBuffer)
        inputBuffer.limit(limit)
        out.flip()
    }

    private fun copies(run: RenderTrace.Run): Boolean {
        if (run !== decided) {
            decided = run
            decidedCopy = run.formId.isNotEmpty() && runCatching { copyable(run.mediaId, run.formId) }.getOrDefault(false)
        }
        return decidedCopy
    }

    /** The piece for the next [n] frames, when it isn't the one going on. */
    private fun piece(port: RenderTrace.Port, kind: Int, run: RenderTrace.Run?, n: Long) {
        val at = trace.streamFrames
        val m = when (kind) {
            BridgeLibraryProtocol.PIECE_COPY -> {
                run!!
                val continues = pieceKind == kind && pieceForm == run.formId && pieceNext == run.sourceFrame
                pieceForm = run.formId
                pieceNext = run.sourceFrame + n
                if (continues) null else BridgeLibraryProtocol.rstreamPieceCopy(port.streamId, at, run.formId, run.mediaId, run.sourceFrame)
            }
            BridgeLibraryProtocol.PIECE_SILENCE -> if (pieceKind == kind) null else BridgeLibraryProtocol.rstreamPieceSilence(port.streamId, at)
            else -> if (pieceKind == kind) null else BridgeLibraryProtocol.rstreamPieceInline(port.streamId, at)
        }
        pieceKind = kind
        if (m != null) runCatching { port.send(m) }
    }

    override fun onFlush() {
        trace.tapFlushed()
        decided = null
    }

    override fun onReset() {
        trace.tapFlushed()
        decided = null
    }

    /**
     * A player's processor chain with render mode's speed and pitch: what Sonic is set to goes into the trace as a
     * positional effect. Media3 applies new playback parameters after draining the processors (everything before the
     * change has passed the tap) and then flushes them, so the change starts at the tap's next frame.
     */
    class Chain(private val inner: AudioProcessorChain, private val sink: RenderTrace?) : AudioProcessorChain {
        override fun getAudioProcessors(): Array<AudioProcessor> = inner.audioProcessors
        override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters =
            inner.applyPlaybackParameters(playbackParameters).also { p ->
                sink?.let { s -> runCatching { s.onFx(BridgeLibraryProtocol.Fx.SpeedPitch(p.speed, p.pitch)) } }
            }
        /** And whether Media3's skipper is on: render streams can't number its frames ([RenderTrace.skipperOn]). */
        override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean =
            inner.applySkipSilenceEnabled(skipSilenceEnabled).also { on -> sink?.skipperChanged(on) }
        override fun getMediaDuration(playoutDuration: Long): Long = inner.getMediaDuration(playoutDuration)
        override fun getSkippedOutputFrameCount(): Long = inner.skippedOutputFrameCount
    }
}
