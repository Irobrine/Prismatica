package desktop.sync

import com.prism.music.sync.link.PcStreamWire
import com.prism.music.sync.link.SyncHandler
import com.prism.music.sync.link.SyncPeer
import desktop.player.AudioOutput
import desktop.player.defaultAudioOutput
import io.github.jaredmdobson.concentus.OpusDecoder as Concentus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** What a paired phone is playing now, sent with the playback stream for the desktop's status and controls. */
data class PhoneNowPlaying(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val songId: String = "",
    val durationMs: Long = 0,
    val positionMs: Long = 0,
    val playing: Boolean = false,
    val shuffle: Boolean = false,
    val repeatMode: Int = 0,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
    val liked: Boolean = false,
    val disliked: Boolean = false,
    /** When [positionMs] was taken (for the PC's clock between updates). */
    val atMs: Long = 0,
    val upNext: List<PcStreamWire.QueueItem> = emptyList(),
)

/** What the desktop is playing from a paired phone right now (for Settings / status). */
data class PlayingFromPhone(
    val peerId: String,
    val peerName: String,
    val streams: Int,
    val sampleRate: Int,
    val channels: Int,
    val state: Int,
    val underruns: Long,
    val codec: Int = PcStreamWire.CODEC_PCM,
    val kbps: Int = 0,
    val bufferedMs: Long = 0,
    val now: PhoneNowPlaying? = null,
)

/**
 * The desktop half of phone -> PC playback streaming, over the encrypted Prism sync link ([com.prism.music.sync.link.SyncNode]).
 * It sits beside the sync engine and GPU offload (frames with [PcStreamWire.TAG]) and never touches the desktop's own
 * player: each phone stream is buffered and played on the computer's default output device, at its own rate, with the
 * stream gain applied here. The phone keeps its player, queue, effects and clock; the PC reports what it actually played
 * so the phone's position and lyrics follow what is heard.
 */
class PlaybackStreamServer(
    private val outputFactory: (Int) -> AudioOutput = { rate -> defaultAudioOutput(rate) },
    private val log: (String) -> Unit = { System.err.println(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
) : Closeable {
    private data class Key(val peerId: String, val streamId: Int)
    private data class PendingCommand(val name: String, val arg: Long)

    private val streams = ConcurrentHashMap<Key, PcStream>()
    private val nowPlaying = ConcurrentHashMap<String, PhoneNowPlaying>()
    private val pendingCommands = ConcurrentHashMap<String, PendingCommand>()
    private val lastPeer = AtomicReference<String?>(null)
    private val _playing = MutableStateFlow<PlayingFromPhone?>(null)
    /** The stream being played from a phone, or null when nothing is streaming. */
    val playing: StateFlow<PlayingFromPhone?> = _playing.asStateFlow()
    private val nextLogAt = AtomicInteger(0)

    /**
     * The listener's own volume (the desktop app's player volume), applied as a master gain to the phone's stream too,
     * so the PC's volume is still the PC's. Read on each output chunk; clamped to 0..1.
     */
    @Volatile var masterVolume: () -> Float = { 1f }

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

    /** One raw [PcStreamWire] frame from a non-sync transport (Bluetooth RFCOMM), answered like a sync request. */
    fun handleFrame(peerId: String, peerName: String, raw: ByteArray): ByteArray =
        handle(SyncPeer(peerId, peerName), raw)

    /** A raw transport closed: its phone streams stop now rather than waiting for the 15 s idle reaper. */
    fun peerClosed(peerId: String) {
        val keys = streams.keys.filter { it.peerId == peerId }
        for (k in keys) streams.remove(k)?.close()
        nowPlaying.remove(peerId)
        updatePlaying()
    }

    /** Sends a transport command to the phone that is streaming now (the phone carries it out as its own button). */
    fun command(name: String, arg: Long = 0): Boolean {
        val peer = _playing.value?.peerId ?: lastPeer.get() ?: return false
        pendingCommands[peer] = PendingCommand(name, arg)
        return true
    }

    private fun handle(peer: SyncPeer, raw: ByteArray): ByteArray {
        notePeerName(peer)
        lastPeer.set(peer.device)
        reapStale()
        val request = try {
            PcStreamWire.decodeRequest(raw).first
        } catch (e: Throwable) {
            return error("malformed playback stream frame: ${e.message}")
        }
        val key = Key(peer.device, request.streamId)
        if (request.op != PcStreamWire.OP_OPEN && request.op != PcStreamWire.OP_PING && request.op != PcStreamWire.OP_NOW_PLAYING) {
            streams[key]?.touch()
        }
        val answer = try {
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
                PcStreamWire.OP_NOW_PLAYING -> {
                    streams.forEach { (k, stream) -> if (k.peerId == peer.device) stream.touch() }
                    if (request.deviceName.isNotBlank()) peerNames[peer.device] = request.deviceName
                    nowPlaying[peer.device] = PhoneNowPlaying(
                        title = request.title, artist = request.artist, album = request.album, songId = request.songId,
                        durationMs = request.durationMs, positionMs = request.positionMs, playing = request.playing,
                        shuffle = request.shuffle, repeatMode = request.repeatMode, hasNext = request.hasNext,
                        hasPrevious = request.hasPrevious, liked = request.liked, disliked = request.disliked, atMs = clock(),
                        upNext = request.upNext.take(25),
                    )
                    reply(PcStreamWire.Reply(ok = true))
                }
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
        }
        val withCommand = attachCommand(peer, answer)
        updatePlaying()
        return withCommand
    }

    private fun attachCommand(peer: SyncPeer, raw: ByteArray): ByteArray {
        val cmd = pendingCommands.remove(peer.device) ?: return raw
        val (reply, _) = runCatching { PcStreamWire.decodeReply(raw) }.getOrNull() ?: return raw
        if (!reply.ok) {
            pendingCommands.putIfAbsent(peer.device, cmd)
            return raw
        }
        return PcStreamWire.encodeReply(reply.copy(command = cmd.name, commandArg = cmd.arg))
    }

    private fun open(peer: SyncPeer, key: Key, request: PcStreamWire.Request): ByteArray {
        val opus = when (request.codec) {
            PcStreamWire.CODEC_PCM -> false
            PcStreamWire.CODEC_OPUS -> true
            else -> return error("unsupported codec ${request.codec}")
        }
        if (opus) {
            if (request.sampleRate != OPUS_RATE) return error("Opus requires $OPUS_RATE Hz, not ${request.sampleRate}")
            if (request.channels !in 1..2) return error("unsupported channel count ${request.channels}")
            if (request.bits != 16) return error("unsupported bit depth ${request.bits}")
            if (request.preSkip < 0 || request.preSkip > 48_000) return error("invalid Opus pre-skip ${request.preSkip}")
        } else {
            if (request.sampleRate !in 8_000..384_000) return error("invalid sample rate ${request.sampleRate}")
            if (request.channels !in 1..2) return error("unsupported channel count ${request.channels}")
            if (request.bits != 16) return error("unsupported bit depth ${request.bits}")
        }
        streams.remove(key)?.close()
        val stream = PcStream(
            key.streamId, request.sampleRate, request.channels,
            if (opus) PcStreamWire.CODEC_OPUS else PcStreamWire.CODEC_PCM, request.preSkip, request.kbps,
            request.startThresholdMs.coerceIn(50, 5_000), request.gain,
            outputFactory = outputFactory, clock = clock, masterVolume = { masterVolume() }, log = log,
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
        val cutoff = clock() - STALE_MS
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
            codec = snap.codec, kbps = snap.kbps, bufferedMs = snap.bufferedMs, now = nowPlaying[key.peerId],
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
        nowPlaying.clear()
        pendingCommands.clear()
        _playing.value = null
    }

    private companion object {
        const val STALE_MS = 15_000L
        const val LINK_STALL_MS = 5_000L
        const val OPUS_RATE = 48_000
    }

    /** One phone stream: a ring of stereo floats, an output thread and the state machine the phone's clock reads. */
    private class PcStream(
        val streamId: Int,
        val sampleRate: Int,
        val channels: Int,
        val codec: Int,
        preSkip: Int,
        val kbps: Int,
        startThresholdMs: Int,
        initialGain: Float,
        private val outputFactory: (Int) -> AudioOutput,
        private val clock: () -> Long,
        private val masterVolume: () -> Float,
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
        private var linkStalled = false
        private var drained = false
        private var closed = false
        private var underruns = 0L
        private var gainCurrent = initialGain.coerceIn(0f, 4f)
        private var gainTarget = gainCurrent
        private var gainStep = 0f
        private var gainRampLeft = 0
        private val outBuffer = FloatArray((chunkFrames * 2).toInt())
        private val opusDecoder: OpusStreamDecoder? = if (codec == PcStreamWire.CODEC_OPUS) OpusStreamDecoder(streamId, channels, preSkip) else null
        @Volatile var lastRequestAt: Long = clock()
            private set
        val receivedCount: Long get() = synchronized(lock) { receivedFrames }

        private val output: AudioOutput = outputFactory(sampleRate)
        private val thread: Thread

        init {
            output.open()
            thread = Thread({ runOutput() }, "prism-phone-audio-$streamId").apply { isDaemon = true; start() }
        }

        fun touch() {
            lastRequestAt = clock()
        }

        /** OP_AUDIO: PCM frames directly, or Opus packets decoded here (with pre-skip and announced counts). */
        fun append(firstFrame: Long, payload: ByteArray, frames: Int) {
            if (frames < 0) throw IOException("negative frame count")
            if (codec == PcStreamWire.CODEC_OPUS) {
                val decoded = opusDecoder ?: throw IOException("no Opus decoder")
                val chunk = decoded.decode(firstFrame, frames, payload)
                if (chunk != null) appendFloats(chunk.floats, chunk.frames)
                touch()
                return
            }
            if (frames == 0) return
            if (payload.size != frames * channels * 2) throw IOException("audio payload ${payload.size} bytes, expected ${frames * channels * 2}")
            val floats = FloatArray(frames * 2)
            var src = 0
            for (f in 0 until frames) {
                if (channels == 1) {
                    val v = readShort(payload, src) / 32768f
                    src += 2
                    floats[f * 2] = v
                    floats[f * 2 + 1] = v
                } else {
                    floats[f * 2] = readShort(payload, src) / 32768f
                    floats[f * 2 + 1] = readShort(payload, src + 2) / 32768f
                    src += 4
                }
            }
            appendFloats(floats, frames, firstFrame)
        }

        private fun appendFloats(floats: FloatArray, frames: Int, firstFrame: Long? = null) {
            synchronized(lock) {
                if (closed) throw IOException("stream closed")
                if (drained) throw IOException("audio after drain")
                val expected = firstFrame ?: receivedFrames
                if (expected != receivedFrames) throw IOException("audio starts at $expected, expected $receivedFrames")
                if (bufferedFrames + frames > maxFrames) throw IOException("more than $MAX_SECONDS s of audio buffered")
                ensureCapacity(bufferedFrames + frames)
                for (f in 0 until frames) {
                    val base = ((ringStart + bufferedFrames) % capacityFrames * 2).toInt()
                    ring[base] = floats[f * 2]
                    ring[base + 1] = floats[f * 2 + 1]
                    bufferedFrames++
                }
                receivedFrames += frames
                lock.notifyAll()
            }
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
            opusDecoder?.drain()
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
                linkStalled || starved -> PcStreamWire.STATE_STARVED
                !started -> PcStreamWire.STATE_BUFFERING
                else -> PcStreamWire.STATE_PLAYING
            }
            PcStreamWire.Reply(
                ok = true, played = played, received = receivedFrames, state = state, underruns = underruns,
                sampleRate = sampleRate, channels = channels, codec = codec, kbps = kbps,
                bufferedMs = bufferedFrames * 1000L / sampleRate.coerceAtLeast(1),
            )
        }

        fun reply(): ByteArray = PcStreamWire.encodeReply(snapshot())

        private fun playedFramesLocked(): Long {
            val device = runCatching { output.framesPlayed() }.getOrDefault(0L)
            return minOf(receivedFrames, handedFrames, device).coerceAtLeast(0L)
        }

        private fun requiredFrames(): Long {
            val mult = (1 + underruns).coerceAtMost(4L)
            return (thresholdFrames * mult).coerceAtMost(maxFrames / 2)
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
                            // Link stall: the phone went silent while playing. Hold the buffer and report STARVED
                            // (not an underrun) until a message arrives again.
                            if (started && clock() - lastRequestAt > LINK_STALL_MS) {
                                if (!linkStalled) {
                                    linkStalled = true
                                    if (!paused) { runCatching { output.pause() }; paused = true }
                                }
                                lock.wait(20)
                                continue
                            } else if (linkStalled) {
                                linkStalled = false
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
                                if (bufferedFrames >= requiredFrames() || drained) {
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
            val rawMaster = masterVolume()
            val master = if (rawMaster.isFinite()) rawMaster.coerceIn(0f, 1f) else 1f
            for (f in 0 until frames) {
                if (gainRampLeft > 0) {
                    gainCurrent = (gainCurrent + gainStep).coerceIn(0f, 4f)
                    gainRampLeft--
                }
                val base = (((ringStart + f) % capacityFrames) * 2).toInt()
                outBuffer[f * 2] = ring[base] * gainCurrent * master
                outBuffer[f * 2 + 1] = ring[base + 1] * gainCurrent * master
            }
        }

        private fun readShort(bytes: ByteArray, at: Int): Int =
            (bytes[at].toInt() and 0xFF) or (bytes[at + 1].toInt() shl 8)

        private companion object {
            const val MAX_SECONDS = 30
        }
    }

    /** One chunk of decoded stereo floats starting at the stream's current received frame. */
    private class DecodedChunk(val floats: FloatArray, val frames: Int)

    /**
     * Opus streams (the low-bitrate mode): every packet decoded in order by one decoder, the first pre-skip decoded
     * frames dropped, and never more appended than the messages' frame counts allow so far (first frame + count);
     * decoded frames beyond that wait for the next message and are dropped on DRAIN (the last packet's padding).
     */
    private class OpusStreamDecoder(
        private val streamId: Int,
        private val channels: Int,
        preSkip: Int,
    ) {
        private val decoder = Concentus(OPUS_RATE, channels)
        private val pcm = ShortArray(MAX_PACKET_FRAMES * channels)
        private var preSkipLeft = preSkip.toLong()
        /** Sum of the frame counts so far: the next message's first frame. */
        private var allowed = 0L
        /** Frames handed to the stream buffer. */
        private var appended = 0L
        private var held = FloatArray(0)
        private var heldFrames = 0
        private var drained = false

        fun decode(firstFrame: Long, frameCount: Int, payload: ByteArray): DecodedChunk? {
            if (drained) throw IOException("stream $streamId: audio after DRAIN")
            if (firstFrame != allowed) throw IOException("stream $streamId: audio starts at frame $firstFrame, expected $allowed")
            if (frameCount < 0) throw IOException("stream $streamId: negative frame count")
            val packets = PcStreamWire.decodeOpusPackets(payload)
            val nextAllowed = allowed + frameCount
            for (i in packets.indices) {
                val packet = packets[i]
                val n = try {
                    decoder.decode(packet, 0, packet.size, pcm, 0, MAX_PACKET_FRAMES, false)
                } catch (e: Throwable) {
                    throw IOException("stream $streamId: Opus packet $i of frame $firstFrame doesn't decode: ${e.message}", e)
                }
                if (n < 0) throw IOException("stream $streamId: Opus packet $i of frame $firstFrame doesn't decode ($n)")
                val skip = minOf(n.toLong(), preSkipLeft).toInt()
                preSkipLeft -= skip
                val keep = n - skip
                if (keep <= 0) continue
                hold(pcm, skip, keep)
            }
            val take = minOf(heldFrames.toLong(), (nextAllowed - appended).coerceAtLeast(0)).toInt()
            var chunk: DecodedChunk? = null
            if (take > 0) {
                val out = held.copyOfRange(0, take * 2)
                val restFrames = heldFrames - take
                if (restFrames > 0) System.arraycopy(held, take * 2, held, 0, restFrames * 2)
                heldFrames = restFrames
                appended += take
                chunk = DecodedChunk(out, take)
            }
            if (heldFrames > OPUS_RATE) throw IOException("stream $streamId: $heldFrames decoded frames beyond the frame counts sent")
            allowed = nextAllowed
            return chunk
        }

        private fun hold(pcm: ShortArray, skip: Int, frames: Int) {
            val need = (heldFrames + frames) * 2
            if (held.size < need) held = held.copyOf(maxOf(need, held.size * 2))
            var at = heldFrames * 2
            for (f in 0 until frames) {
                val src = (skip + f) * channels
                if (channels == 1) {
                    val v = pcm[src] / 32768f
                    held[at++] = v
                    held[at++] = v
                } else {
                    held[at++] = pcm[src] / 32768f
                    held[at++] = pcm[src + 1] / 32768f
                }
            }
            heldFrames += frames
        }

        fun drain() {
            drained = true
            heldFrames = 0
        }

        private companion object {
            const val OPUS_RATE = 48_000
            const val MAX_PACKET_FRAMES = 5760
        }
    }
}
