package desktop.sync

import com.prism.music.sync.link.PcStreamWire
import com.prism.music.sync.link.SyncHandler
import com.prism.music.sync.link.SyncPeer
import desktop.player.AudioOutput
import desktop.player.defaultAudioOutput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** What the desktop is playing from a paired phone right now (for Settings / status). */
data class PlayingFromPhone(
    val peerId: String,
    val peerName: String,
    val streams: Int,
    val sampleRate: Int,
    val channels: Int,
    val state: Int,
    val underruns: Long,
)

/**
 * The desktop half of phone → PC playback streaming, over the encrypted Prism sync link ([com.prism.music.sync.link.SyncNode]).
 * It sits beside the sync engine and GPU offload (frames with [PcStreamWire.TAG]) and never touches the desktop's own
 * player: each phone stream is buffered and played on the computer's default output device, at its own rate, with the
 * stream gain applied here. The phone keeps its player, queue, effects and clock; the PC reports what it actually played
 * so the phone's position and lyrics follow what is heard.
 */
class PlaybackStreamServer(
    private val outputFactory: (Int) -> AudioOutput = { rate -> defaultAudioOutput(rate) },
    private val log: (String) -> Unit = { System.err.println(it) },
) : Closeable {
    private data class Key(val peerId: String, val streamId: Int)

    private val streams = ConcurrentHashMap<Key, PcStream>()
    private val _playing = MutableStateFlow<PlayingFromPhone?>(null)
    /** The stream being played from a phone, or null when nothing is streaming. */
    val playing: StateFlow<PlayingFromPhone?> = _playing.asStateFlow()
    private val nextLogAt = AtomicInteger(0)

    /**
     * Wraps [delegate] so playback-stream frames ([PcStreamWire.TAG]) are handled here and everything else (sync DATA,
     * LIVE, enhance offload) is forwarded untouched. The phone's pairing is proved by the sync session handshake before
     * any request reaches this handler.
     */
    fun wrap(delegate: SyncHandler?): SyncHandler = SyncHandler { peer, request ->
        if (request.isNotEmpty() && request[0] == PcStreamWire.TAG) {
            handle(peer, request)
        } else {
            delegate?.onRequest(peer, request)
                ?: throw IllegalStateException("no delegate handler for sync request")
        }
    }

    private suspend fun handle(peer: SyncPeer, raw: ByteArray): ByteArray {
        notePeerName(peer)
        reapStale()
        val request = try {
            PcStreamWire.decodeRequest(raw).first
        } catch (e: Throwable) {
            return error("malformed playback stream frame: ${e.message}")
        }
        val key = Key(peer.device, request.streamId)
        return try {
            when (request.op) {
                PcStreamWire.OP_OPEN -> open(peer, key, request)
                PcStreamWire.OP_AUDIO -> withStream(key) { stream ->
                    val (_, tail) = PcStreamWire.decodeRequest(raw)
                    stream.append(request.firstFrame, tail, request.frames)
                    stream.reply()
                }
                PcStreamWire.OP_PLAY -> withStream(key) { it.play(); it.reply() }
                PcStreamWire.OP_PAUSE -> withStream(key) { it.pause(); it.reply() }
                PcStreamWire.OP_GAIN -> withStream(key) { it.setGain(request.value); it.reply() }
                PcStreamWire.OP_DRAIN -> withStream(key) { it.drain(); it.reply() }
                PcStreamWire.OP_PING -> {
                    streams.forEach { (k, stream) -> if (k.peerId == peer.device) stream.touch() }
                    reply(PcStreamWire.Reply(ok = true))
                }
                PcStreamWire.OP_STATUS -> withStream(key) { it.reply() }
                PcStreamWire.OP_CLOSE -> {
                    val stream = streams.remove(key)
                    stream?.close()
                    updatePlaying()
                    reply(PcStreamWire.Reply(ok = true, state = PcStreamWire.STATE_ENDED))
                }
                else -> error("unknown playback stream op: ${request.op}")
            }
        } catch (e: Throwable) {
            log("playback-stream: ${request.op} from ${peer.name} failed: ${e.message}")
            error(e.message ?: e.javaClass.simpleName)
        }.also { updatePlaying() }
    }

    private fun open(peer: SyncPeer, key: Key, request: PcStreamWire.Request): ByteArray {
        if (request.sampleRate !in 8_000..384_000) return error("invalid sample rate ${request.sampleRate}")
        if (request.channels !in 1..2) return error("unsupported channel count ${request.channels}")
        if (request.bits != 16) return error("unsupported bit depth ${request.bits}")
        streams.remove(key)?.close()
        val stream = PcStream(
            key.streamId, request.sampleRate, request.channels,
            request.startThresholdMs.coerceIn(50, 5_000), request.gain,
            outputFactory = outputFactory, log = log,
        )
        streams[key] = stream
        return stream.reply()
    }

    private inline fun withStream(key: Key, block: (PcStream) -> ByteArray): ByteArray {
        val stream = streams[key] ?: return error("unknown stream ${key.streamId}")
        return block(stream)
    }

    private fun reply(reply: PcStreamWire.Reply): ByteArray = PcStreamWire.encodeReply(reply)

    private fun error(message: String): ByteArray = PcStreamWire.encodeReply(PcStreamWire.Reply(ok = false, error = message))

    private fun reapStale() {
        val cutoff = System.currentTimeMillis() - STALE_MS
        for ((key, stream) in streams) {
            if (stream.lastRequestAt < cutoff) {
                if (streams.remove(key, stream)) {
                    stream.close()
                    log("playback-stream: closed idle stream ${key.streamId} from ${key.peerId}")
                }
            }
        }
    }

    private fun updatePlaying() {
        val active = streams.entries.maxByOrNull { it.value.receivedCount }?.value
        if (active == null) {
            if (_playing.value != null) _playing.value = null
            return
        }
        val key = streams.entries.firstOrNull { it.value === active }?.key ?: return
        val snap = active.snapshot()
        val next = PlayingFromPhone(
            peerId = key.peerId, peerName = key.peerId, streams = streams.size,
            sampleRate = snap.sampleRate, channels = snap.channels, state = snap.state, underruns = snap.underruns,
        )
        // Keep the phone's friendly name when the peer is known.
        val named = peerNames[key.peerId]?.let { next.copy(peerName = it) } ?: next
        if (_playing.value != named) _playing.value = named
    }

    private val peerNames = ConcurrentHashMap<String, String>()

    /** Remembers the friendly name of a peer that just sent a frame (used by [playing]). */
    fun notePeerName(peer: SyncPeer) {
        if (peer.name.isNotBlank()) peerNames[peer.device] = peer.name
    }

    override fun close() {
        val all = streams.values.toList()
        streams.clear()
        all.forEach { it.close() }
        _playing.value = null
    }

    private companion object {
        const val STALE_MS = 15_000L
    }

    /** One phone stream: a ring of stereo floats, an output thread and the state machine the phone's clock reads. */
    private class PcStream(
        val streamId: Int,
        val sampleRate: Int,
        val channels: Int,
        startThresholdMs: Int,
        initialGain: Float,
        private val outputFactory: (Int) -> AudioOutput,
        private val log: (String) -> Unit,
    ) {
        private val lock = Object()
        private val maxFrames = sampleRate.toLong() * MAX_SECONDS
        private val thresholdFrames = minOf(sampleRate.toLong() * startThresholdMs / 1000L, maxFrames / 2).coerceAtLeast(1L)
        private val chunkFrames = maxOf(256, sampleRate / 50) // 20 ms
        private var capacityFrames = minOf(maxFrames, maxOf(4096L, sampleRate.toLong() * 2L))
        private var ring = FloatArray((capacityFrames * 2).toInt())
        private var ringStart = 0L
        private var bufferedFrames = 0L
        private var receivedFrames = 0L
        private var handedFrames = 0L
        private var playRequested = false
        private var started = false
        private var starved = false
        private var drained = false
        private var closed = false
        private var underruns = 0L
        private var gainCurrent = initialGain.coerceIn(0f, 4f)
        private var gainTarget = gainCurrent
        private var gainStep = 0f
        private var gainRampLeft = 0
        private val outBuffer = FloatArray((chunkFrames * 2).toInt())
        @Volatile var lastRequestAt: Long = System.currentTimeMillis()
            private set
        val receivedCount: Long get() = synchronized(lock) { receivedFrames }

        private val output: AudioOutput = outputFactory(sampleRate)
        private val thread: Thread

        init {
            output.open()
            thread = Thread({ runOutput() }, "prism-phone-audio-$streamId").apply { isDaemon = true; start() }
        }

        fun touch() {
            lastRequestAt = System.currentTimeMillis()
        }

        fun append(firstFrame: Long, pcm: ByteArray, frames: Int) {
            if (frames <= 0) return
            if (pcm.size != frames * channels * 2) throw IOException("audio payload ${pcm.size} bytes, expected ${frames * channels * 2}")
            val floats = FloatArray(frames * 2)
            var src = 0
            for (f in 0 until frames) {
                if (channels == 1) {
                    val v = readShort(pcm, src) / 32768f
                    src += 2
                    floats[f * 2] = v
                    floats[f * 2 + 1] = v
                } else {
                    floats[f * 2] = readShort(pcm, src) / 32768f
                    floats[f * 2 + 1] = readShort(pcm, src + 2) / 32768f
                    src += 4
                }
            }
            synchronized(lock) {
                if (closed) throw IOException("stream closed")
                if (drained) throw IOException("audio after drain")
                if (firstFrame != receivedFrames) throw IOException("audio starts at $firstFrame, expected $receivedFrames")
                if (bufferedFrames + frames > maxFrames) throw IOException("more than $MAX_SECONDS s of audio buffered")
                ensureCapacity(bufferedFrames + frames)
                for (i in 0 until frames * 2) {
                    ring[((ringStart + bufferedFrames) % capacityFrames * 2 + i).toInt()] = floats[i]
                }
                bufferedFrames += frames
                receivedFrames += frames
                lock.notifyAll()
            }
            touch()
        }

        private fun ensureCapacity(need: Long) {
            if (need <= capacityFrames) return
            var next = capacityFrames
            while (next < need) next = minOf(maxFrames, next * 2)
            val grown = FloatArray((next * 2).toInt())
            for (i in 0 until bufferedFrames * 2) {
                grown[(i % (next * 2)).toInt()] = ring[((ringStart * 2 + i) % (capacityFrames * 2)).toInt()]
            }
            ring = grown
            capacityFrames = next
            ringStart = 0L
        }

        fun play() {
            synchronized(lock) {
                playRequested = true
                lock.notifyAll()
            }
            touch()
        }

        fun pause() {
            synchronized(lock) {
                playRequested = false
                lock.notifyAll()
            }
            touch()
        }

        fun setGain(value: Float) {
            synchronized(lock) {
                gainTarget = if (value.isNaN()) gainTarget else value.coerceIn(0f, 4f)
                val rampFrames = maxOf(1, sampleRate / 100)
                gainStep = (gainTarget - gainCurrent) / rampFrames
                gainRampLeft = rampFrames
            }
            touch()
        }

        fun drain() {
            synchronized(lock) {
                drained = true
                lock.notifyAll()
            }
            touch()
        }

        fun close() {
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
            runCatching { thread.join(750) }
            runCatching { output.close() }
        }

        fun snapshot(): PcStreamWire.Reply = synchronized(lock) {
            val played = playedFramesLocked()
            val state = when {
                closed -> PcStreamWire.STATE_ENDED
                drained && played >= receivedFrames -> PcStreamWire.STATE_ENDED
                !playRequested -> PcStreamWire.STATE_PAUSED
                starved -> PcStreamWire.STATE_STARVED
                !started -> PcStreamWire.STATE_BUFFERING
                else -> PcStreamWire.STATE_PLAYING
            }
            PcStreamWire.Reply(
                ok = true, played = played, received = receivedFrames, state = state, underruns = underruns,
                sampleRate = sampleRate, channels = channels,
            )
        }

        fun reply(): ByteArray = PcStreamWire.encodeReply(snapshot())

        private fun playedFramesLocked(): Long {
            val device = runCatching { output.framesPlayed() }.getOrDefault(0L)
            return minOf(receivedFrames, handedFrames, device).coerceAtLeast(0L)
        }

        private fun runOutput() {
            var paused = true
            runCatching { output.pause() }
            try {
                while (true) {
                    var frames = 0
                    synchronized(lock) {
                        while (!closed) {
                            if (!playRequested) {
                                if (!paused) { runCatching { output.pause() }; paused = true }
                                lock.wait(25)
                                continue
                            }
                            if (drained && bufferedFrames == 0L && receivedFrames == handedFrames) {
                                // Let the device finish what it has, then pause once every frame was heard.
                                if (!paused && playedFramesLocked() >= receivedFrames) {
                                    runCatching { output.pause() }
                                    paused = true
                                }
                                lock.wait(25)
                                continue
                            }
                            if (!started) {
                                if (bufferedFrames >= thresholdFrames || drained) {
                                    started = true
                                    starved = false
                                } else {
                                    if (!paused) { runCatching { output.pause() }; paused = true }
                                    lock.wait(20)
                                    continue
                                }
                            }
                            if (bufferedFrames == 0L) {
                                if (drained) {
                                    lock.wait(20)
                                    continue
                                }
                                underruns++
                                starved = true
                                started = false
                                if (!paused) { runCatching { output.pause() }; paused = true }
                                lock.wait(20)
                                continue
                            }
                            frames = minOf(chunkFrames.toLong(), bufferedFrames).toInt()
                            copyOutLocked(frames)
                            bufferedFrames -= frames
                            ringStart = (ringStart + frames) % capacityFrames
                            handedFrames += frames
                            break
                        }
                        if (closed) break
                    }
                    if (paused) {
                        runCatching { output.resume() }
                        paused = false
                    }
                    try {
                        output.write(outBuffer, frames)
                    } catch (e: Exception) {
                        if (synchronized(lock) { closed }) break
                        // Device changed or vanished: reopen and carry on from what was handed over.
                        log("playback-stream: output error on stream $streamId: ${e.message}; reopening")
                        runCatching { output.open() }
                        runCatching { output.resume() }
                        paused = false
                        Thread.sleep(20)
                    }
                }
            } catch (_: InterruptedException) {
                // closing
            } finally {
                runCatching { output.close() }
            }
        }

        private fun copyOutLocked(frames: Int) {
            for (f in 0 until frames) {
                if (gainRampLeft > 0) {
                    gainCurrent = (gainCurrent + gainStep).coerceIn(0f, 4f)
                    gainRampLeft--
                }
                val base = (((ringStart + f) % capacityFrames) * 2).toInt()
                outBuffer[f * 2] = ring[base] * gainCurrent
                outBuffer[f * 2 + 1] = ring[base + 1] * gainCurrent
            }
        }

        private fun readShort(bytes: ByteArray, at: Int): Int =
            (bytes[at].toInt() and 0xFF) or (bytes[at + 1].toInt() shl 8)

        private companion object {
            const val MAX_SECONDS = 30
        }
    }
}
