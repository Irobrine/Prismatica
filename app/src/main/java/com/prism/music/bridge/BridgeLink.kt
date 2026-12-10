package com.prism.music.bridge

import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The connection to Prismatica Bridge on a PC (docs/pc-bridge.md): keeps it up (connecting again on its own after a
 * loss), greets the PC, and carries the [LinkStream]s the bridge's audio outputs open, as FLAC, with the PC's reports of
 * what it has played coming back.
 *
 * Threads: one supervisor (connects, retries, and watches for a silent link), and per connection one reader (the PC's
 * messages) and one writer (control messages first, then audio, the stream furthest behind first, FLAC-encoded here,
 * off the playback threads). Everything shared is guarded by [lock].
 */
class BridgeLink(
    private val phoneName: String,
    private val appVersion: String,
    private val log: (String) -> Unit = {},
) {
    sealed interface State {
        /** Not asked to connect. */
        data object Off : State

        /** Connecting to [pc], or waiting [retryAt] (System.nanoTime) for the next try after [error]. */
        data class Connecting(val pc: String, val attempt: Int, val error: String?, val retryAt: Long = 0L) : State

        /** Connected and greeted: audio can go to [pcName]. */
        data class Connected(val pc: String, val pcName: String, val output: BridgeProtocol.Output?) : State

        /** The PC ended it and asked not to be called again ([reason]: a BYE reason); [retryNow] tries again. */
        data class Ended(val pc: String, val reason: Int, val message: String) : State
    }

    /** What is streaming now, for the settings page (updated about once a second while connected). */
    data class Stats(
        val streams: Int,
        /** The stream playing (or the newest): its FLAC bit depth, sample rate and channels, 0 with none. */
        val bits: Int,
        val sampleRate: Int,
        val channels: Int,
        /** The low bitrate mode's rate when it's Opus, 0 for FLAC. */
        val opusKbps: Int,
        /** How much the PC has buffered of it. */
        val bufferedMs: Long,
        val underruns: Long,
        val kbps: Int,
    )

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()
    private val _stats = MutableStateFlow<Stats?>(null)
    val stats: StateFlow<Stats?> = _stats.asStateFlow()
    /** Connected and greeted, so outputs may open streams. */
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    internal val lock = ReentrantLock()
    private val wake = lock.newCondition()

    /**
     * The link's round trip (PING to PONG), smoothed, in ns: a STATUS is about half of it old when it arrives, so the
     * place it gives is dated that much earlier (the phone's clock for the lyrics then runs with the PC, not behind it).
     */
    @Volatile var rttNanos = 0L
        private set

    /** What's playing, as the last NOW_PLAYING; sent again to each new connection once it's greeted. */
    private var nowPlaying: ByteArray? = null

    /**
     * A press on the PC (a [BridgeProtocol] CMD_ value, its argument for the seeks and the queued song's index, and the
     * song's uid for that), on the link's reader thread.
     */
    @Volatile var onCommand: ((cmd: Int, arg: Long, uid: String?) -> Unit)? = null

    /** The PC moved a queued song ([index]/[uid]) beside another ([toIndex]/[toUid]). Reader thread. */
    @Volatile var onMoveQueued: ((index: Int, uid: String, toIndex: Int, toUid: String) -> Unit)? = null

    /** The PC wants queue positions [first] .. [first] + [count] - 1 (it has [version]). Reader thread. */
    @Volatile var onQueueRequest: ((version: Long, first: Int, count: Int) -> Unit)? = null

    /**
     * The PC asked about lists, searched, wants lyrics, or plays from a list ([type]: LIST_REQUEST, SEARCH,
     * LYRICS_REQUEST, or COMMAND for CMD_PLAY_FROM_LIST with the payload after the command byte); [payload] is a copy.
     * Reader thread.
     */
    @Volatile var onListMessage: ((type: Int, payload: ByteBuffer) -> Unit)? = null

    /** The lists the PC can show (LISTS), as last told: again to each new connection. */
    private var lists: ByteArray? = null

    /** Tells the PC the lists there are (small: at once). Any thread. */
    fun setLists(m: ByteArray) {
        lock.withLock {
            lists = m
            session?.takeIf { it.greeted && it.alive }?.queue(m)
        }
    }

    /** The queue as last told (QUEUE, then the window of QUEUE_ITEMS around the song playing): again to each new connection. */
    private var queueInfo: ByteArray? = null
    private var queueWindow: List<ByteArray> = emptyList()

    /**
     * Tells the PC the queue changed or moved on ([info], a QUEUE, small: it goes at once, so the PC marks the song
     * playing as soon as it changes) and, when its songs changed, the songs around the one playing ([window],
     * QUEUE_ITEMS, after audio; null when only the place moved). Any thread.
     */
    fun setQueue(info: ByteArray, window: List<ByteArray>?) {
        lock.withLock {
            queueInfo = info
            if (window != null) queueWindow = window
            session?.takeIf { it.greeted && it.alive }?.let { s ->
                if (window != null) s.queueBulk(window, replace = true)
                s.queue(info)
            }
        }
    }

    /** Queue songs the PC asked for (QUEUE_ITEMS), after audio. Any thread. */
    fun sendQueueItems(items: List<ByteArray>) {
        lock.withLock { session?.takeIf { it.greeted && it.alive }?.queueBulk(items, replace = false) }
    }

    /** A stream started (or went on) playing on the PC: what's playing is sent again with the place. Reader thread. */
    @Volatile var onStreamPlaying: (() -> Unit)? = null

    // ---- The PC's lyrics engine (docs/pc-bridge.md, "Lyrics enhancement on the PC")

    /** What the PC said of its lyrics engine (ENGINE): only on the cable, so null on Bluetooth and between sessions. */
    data class Engine(val state: Int, val abilities: Int, val separator: String, val aligner: String, val detail: String) {
        val ready: Boolean get() = state == BridgeProtocol.ENGINE_READY
        fun can(ability: Int): Boolean = ready && abilities and ability == ability
    }

    private val _engine = MutableStateFlow<Engine?>(null)
    val engine: StateFlow<Engine?> = _engine.asStateFlow()

    // ---- Library sync and render streams (docs/pc-library-sync.md)

    /** The PC of the greeted session speaks the library messages (WELCOME's flags bit 0); false between sessions. */
    @Volatile var pcLibrary = false
        private set

    /** Handlers of the PC's library and render stream messages, by type (see [on]). */
    private val handlers = java.util.concurrent.ConcurrentHashMap<Int, (ByteBuffer) -> Unit>()

    /**
     * Registers [handler] for a PC → phone message of the library sync or render streams ([BridgeLibraryProtocol.LIBRARY],
     * LIB_CONTROL, LIB_HAVE, LIB_FILE_ACK, LIB_FILE_DONE, LIB_RESULT, RSTREAM_MISS), replacing any earlier one. It's
     * called on the link's reader thread, only in a greeted session, with a copy of the payload (little-endian); an
     * exception it throws is dropped. The session it belongs to is [sessionSerial] at the time.
     */
    fun on(type: Int, handler: (ByteBuffer) -> Unit) {
        require(type in BridgeLibraryProtocol.PC_TYPES) { "not a library message from the PC: 0x${type.toString(16)}" }
        handlers[type] = handler
    }

    /** A job's answer from the PC (JOB_PROGRESS, JOB_STEM, JOB_ALIGNED, JOB_DONE); [payload] is a copy. Reader thread. */
    @Volatile var onJobMessage: ((type: Int, payload: ByteBuffer) -> Unit)? = null

    /** The session the PC's jobs belong to ended (they're gone with it). The supervisor's thread. */
    @Volatile var onSessionEnded: (() -> Unit)? = null

    /** Grows with each greeted session: a job remembers the one it was sent on. */
    @Volatile var sessionSerial = 0L
        private set

    private val _serialFlow = MutableStateFlow(0L)
    /**
     * [sessionSerial] as a flow: a new value is a new greeted session. A connection dropped and made again in the same
     * breath changes this even while [ready] doesn't, so whoever follows sessions sees both.
     */
    val serialFlow: StateFlow<Long> = _serialFlow.asStateFlow()

    /** Something big to send in pieces after audio (a job's audio): [next] gives the next message, null when done. */
    interface Upload {
        fun next(): ByteArray?
    }

    /** Sends a small message now, on the session [serial] (when it's still the one): false when it isn't. Any thread. */
    fun sendNow(m: ByteArray, serial: Long): Boolean = lock.withLock {
        val s = session?.takeIf { it.greeted && it.alive && sessionSerial == serial } ?: return@withLock false
        s.queue(m)
        true
    }

    /** Sends [upload] after audio, a piece at a time, on the session [serial]: false when it isn't the one now. */
    fun addUpload(upload: Upload, serial: Long): Boolean = lock.withLock {
        val s = session?.takeIf { it.greeted && it.alive && sessionSerial == serial } ?: return@withLock false
        s.upload(upload)
        true
    }

    /** Stops sending [upload] (its job was cancelled). Any thread. */
    fun dropUpload(upload: Upload) {
        lock.withLock { session?.dropUpload(upload) }
    }

    /** A line for the PC's log (bridge.log), when connected: the phone's side of what happened. Any thread. */
    fun remoteLog(text: String) {
        val m = MessageWriter(text.length + 16).begin(BridgeProtocol.LOG).str(text).finish().toArray()
        lock.withLock { session?.takeIf { it.greeted && it.alive }?.queue(m) }
    }

    private var connector: BridgeConnector? = null
    private var supervisor: Thread? = null
    private var generation = 0
    private var session: Session? = null
    /** [retryNow] asked: skip the wait before the next attempt. */
    private var retryAsked = false

    /** Starts keeping a connection to [to] (replacing any other PC). Any thread. */
    /**
     * Connects to [to] (and keeps it connected), ending a connection to another first with [byeReason]: BYE 1 when
     * the listener moved to another PC, BYE 0 when it's the same PC by another way (the cable plugged in or out).
     */
    fun start(to: BridgeConnector, byeReason: Int = BridgeProtocol.BYE_USER) {
        lock.withLock {
            if (connector?.key == to.key && supervisor != null) return
            stopLocked(byeReason)
            connector = to
            val gen = ++generation
            _state.value = State.Connecting(to.label, 1, null)
            supervisor = Thread({ supervise(gen, to) }, "PrismBridge").apply { isDaemon = true; start() }
        }
    }

    /** Ends the connection (telling the PC, [byeReason]) and stops trying. Any thread. */
    fun stop(byeReason: Int = BridgeProtocol.BYE_USER) {
        lock.withLock {
            stopLocked(byeReason)
            _state.value = State.Off
            pcLibrary = false
        }
        _ready.value = false
        _stats.value = null
    }

    /** After the PC ended it, or while waiting between attempts: try again now. */
    fun retryNow() {
        val to: BridgeConnector
        lock.withLock {
            to = connector ?: return
            if (supervisor != null) {
                retryAsked = true
                wake.signalAll()
                return
            }
        }
        lock.withLock { connector = null }
        start(to)
    }

    /** Sets the state only while [gen] is still the connection asked for (a stopped one's thread says nothing more). */
    private fun publish(gen: Int, s: State) = lock.withLock { if (gen == generation) _state.value = s }

    private fun stopLocked(byeReason: Int) {
        generation++
        connector?.cancel()
        connector = null
        supervisor = null
        session?.end(byeReason, "turned off on the phone")
        wake.signalAll()
    }

    /**
     * Tells the PC what's playing ([title] empty: nothing). Any thread; kept for the next connection too. [flags]: bit 0
     * playing, bit 1 shuffle, bit 2 a next song, bit 3 a previous one; [repeat] 0 off, 1 all, 2 one.
     */
    fun setNowPlaying(
        title: String, artist: String, album: String, flags: Int, repeat: Int, durationMs: Long, positionMs: Long, songId: String = "",
        /** Bit 0 liked, 1 Not for me, 2 Sing on, 3 Sing can be used. */
        more: Int = 0, singLevel: Int = 0, singKey: Int = 0, lyricOffsetMs: Long = 0,
    ) {
        val m = MessageWriter(256).begin(BridgeProtocol.NOW_PLAYING).str(title).str(artist).str(album).u8(flags).u8(repeat)
            .u32(durationMs.coerceIn(0, 0xFFFF_FFFFL).toInt()).u32(positionMs.coerceIn(0, 0xFFFF_FFFFL).toInt()).str(songId)
            .u8(more).u8(singLevel.coerceIn(0, 100)).u8(singKey.coerceIn(-128, 127) and 0xFF)
            .u32(lyricOffsetMs.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()).finish().toArray()
        lock.withLock {
            if (nowPlaying.contentEquals(m)) return
            nowPlaying = m
            session?.takeIf { it.greeted && it.alive }?.queue(m)
        }
    }

    /**
     * A stream that goes nowhere: it takes no audio and stays at 0 (the player waits). For an output asked for while the
     * sound belongs to the PC but the link has just gone: the phone's speaker mustn't take over in that moment, and
     * [PcBridge] moves the player back to the phone (a seek, so a new output) as soon as it hears.
     */
    fun parkedStream(sampleRate: Int, channels: Int, bits: Int): LinkStream =
        LinkStream(this, -1, sampleRate, channels, bits, 0, 1f) {}.also { it.dead = true }

    /**
     * Opens a stream at this format, or null when not connected. Any thread (the playback threads). [opusKbps]: the low
     * bitrate mode's rate (Opus), 0 for lossless (FLAC); more than 2 channels are always FLAC.
     */
    fun openStream(sampleRate: Int, channels: Int, bits: Int, waveMask: Int, startThresholdMs: Int, gain: Float, opusKbps: Int = 0): LinkStream? =
        lock.withLock {
            // On the cable there's no bandwidth to save: lossless, whatever the setting says.
            val kbps = if (connector?.wired == true) 0 else opusKbps
            session?.takeIf { it.greeted && it.alive }?.open(sampleRate, channels, bits, waveMask, startThresholdMs, gain, kbps)
        }

    /**
     * Opens a render stream (docs/pc-library-sync.md, "Render streams"): RSTREAM_OPEN with the effects at its frame 0
     * ([fx]), sharing stream ids, PLAY…CLOSE and STATUS with the audio streams. Null when not connected or when this
     * PC doesn't speak them ([pcLibrary]). Any thread (the playback threads).
     */
    fun openRenderStream(
        sampleRate: Int, channels: Int, bits: Int, waveMask: Int, startThresholdMs: Int, gain: Float, fx: List<BridgeLibraryProtocol.Fx>,
    ): LinkStream? = lock.withLock {
        if (!pcLibrary) return@withLock null
        session?.takeIf { it.greeted && it.alive }?.openRender(sampleRate, channels, bits, waveMask, startThresholdMs, gain, fx)
    }

    /** The connection asked for is the USB cable. */
    val onWire: Boolean get() = lock.withLock { connector?.wired == true }

    private fun supervise(gen: Int, to: BridgeConnector) {
        var attempt = 1
        while (true) {
            if (lock.withLock { gen != generation }) return
            publish(gen, State.Connecting(to.label, attempt, (state.value as? State.Connecting)?.error))
            val transport = try {
                to.connect()
            } catch (e: Exception) {
                if (lock.withLock { gen != generation }) return
                val error = e.message ?: e.javaClass.simpleName
                log("couldn't connect to ${to.label} (attempt $attempt): $error")
                if (!waitToRetry(gen, to, attempt, error)) return
                attempt++
                continue
            }
            val s = Session(transport, gen)
            val ok = lock.withLock {
                if (gen != generation) false else { session = s; true }
            }
            if (!ok) { runCatching { transport.close() }; return }
            val end = s.run(to.label)
            val final = end.reason == BridgeProtocol.BYE_USER || end.reason == BridgeProtocol.BYE_REPLACED || end.reason == BridgeProtocol.BYE_VERSION
            val current = lock.withLock {
                if (session === s) session = null
                if (gen != generation) return@withLock false
                pcLibrary = false
                // The state first, then ready: whoever reacts to ready going sees why (ended by the PC, or only lost).
                if (final) {
                    supervisor = null
                    _state.value = State.Ended(to.label, end.reason, end.message)
                } else {
                    _state.value = State.Connecting(to.label, 1, end.message)
                }
                _ready.value = false
                _stats.value = null
                true
            }
            // Its jobs went with it, whatever comes next.
            _engine.value = null
            runCatching { onSessionEnded?.invoke() }
            if (!current) return
            if (final) {
                log("the PC ended the connection (${end.reason}: ${end.message}); not calling again")
                return
            }
            // A connection that worked: start the waits from the beginning.
            attempt = if (s.greeted) 1 else attempt + 1
            if (!waitToRetry(gen, to, attempt, end.message)) return
        }
    }

    /** Waits before attempt number [attempt] + 1; false when stopped meanwhile. */
    private fun waitToRetry(gen: Int, to: BridgeConnector, attempt: Int, error: String?): Boolean {
        val delayMs = RETRY_MS[(attempt - 1).coerceIn(0, RETRY_MS.lastIndex)]
        val until = System.nanoTime() + delayMs * 1_000_000
        publish(gen, State.Connecting(to.label, attempt, error, until))
        lock.withLock {
            while (gen == generation && !retryAsked) {
                val left = until - System.nanoTime()
                if (left <= 0) break
                wake.awaitNanos(left)
            }
            retryAsked = false
            return gen == generation
        }
    }

    private class End(val reason: Int, val message: String)

    /** One connection: its reader, its writer, and the streams on it. */
    private inner class Session(private val transport: BridgeTransport, private val gen: Int) {
        @Volatile var alive = true
        @Volatile var greeted = false
        private var end: End? = null
        private val controls = ArrayDeque<ByteArray>()
        /** Signalled when the session ends (the watchdog's wait). */
        private val ended = lock.newCondition()
        private val streams = LinkedHashMap<Int, LinkStream>()
        private var nextId = 1
        @Volatile private var lastReceived = System.nanoTime()
        private var byeToSend: ByteArray? = null
        private var sentBytes = 0L
        /** Time the writer spent in the socket's write (blocked by the link) and in FLAC, for the stats line. */
        private var writeNs = 0L
        private var encodeNs = 0L
        private var pcName = ""
        private var output: BridgeProtocol.Output? = null
        private var pcMaxAheadMs = DEFAULT_AHEAD_MS

        fun run(pc: String): End {
            val writer = Thread({ writeLoop() }, "PrismBridgeOut").apply { isDaemon = true; start() }
            val reader = Thread({ readLoop(pc) }, "PrismBridgeIn").apply { isDaemon = true; start() }
            // The watchdog: a link that has gone silent (out of range, the PC asleep) is given up on. Its own condition
            // ([ended]), woken once a second or at the end, not by every bit of audio.
            var lastStats = System.nanoTime()
            var lastSent = 0L
            var line = StatsLine(lastStats, 0, 0, 0, 0, emptyMap())
            lock.withLock {
                while (alive) {
                    val waitNs = if (streams.isEmpty()) {
                        (TIMEOUT_NS - (System.nanoTime() - lastReceived)).coerceIn(1_000_000_000L, 5_000_000_000L)
                    } else {
                        1_000_000_000L
                    }
                    ended.awaitNanos(waitNs)
                    val now = System.nanoTime()
                    if (now - lastReceived > TIMEOUT_NS) {
                        fail("nothing from the PC for ${TIMEOUT_NS / 1_000_000_000} s")
                        break
                    }
                    if (greeted && gen == generation && now - lastStats >= 1_000_000_000) {
                        val kbps = ((sentBytes - lastSent) * 8_000_000L / (now - lastStats).coerceAtLeast(1)).toInt()
                        lastSent = sentBytes
                        lastStats = now
                        if (streams.isEmpty()) {
                            if (_stats.value != null) _stats.value = null
                        } else {
                            _stats.value = statsLocked(kbps)
                        }
                    }
                    if (greeted && now - line.at >= STATS_LINE_NS) line = statsLine(line, now)
                }
            }
            runCatching { transport.close() }
            writer.join(2_000)
            reader.join(2_000)
            lock.withLock {
                for (s in streams.values) { s.dead = true; s.encoder?.release() }
                streams.clear()
                wake.signalAll()
            }
            return end ?: End(BridgeProtocol.BYE_NORMAL, "connection closed")
        }

        private inner class StatsLine(val at: Long, val sent: Long, val write: Long, val encode: Long, val underruns: Long, val accepted: Map<Int, Long>)

        /**
         * Every 10 s while streaming, a line in logcat (PrismBridge): what was sent, how much of the time the writer was
         * blocked in the socket (near 100 %: the link is what holds it up) or encoding, how fast the players handed audio
         * over against real time, what the PC has buffered and its underruns. Under [lock].
         */
        private fun statsLine(was: StatsLine, now: Long): StatsLine {
            val accepted = streams.mapValues { it.value.acceptedFrames }
            val underruns = streams.values.sumOf { it.pcUnderruns }
            val next = StatsLine(now, sentBytes, writeNs, encodeNs, underruns, accepted)
            if (streams.isEmpty()) return next
            val span = (now - was.at).coerceAtLeast(1)
            val kbps = (sentBytes - was.sent) * 8_000_000L / span
            val blocked = (writeNs - was.write) * 100 / span
            val encoding = (encodeNs - was.encode) * 100 / span
            val parts = streams.values.joinToString("; ") { s ->
                val handed = (s.acceptedFrames - (was.accepted[s.id] ?: s.acceptedFrames)) * 1_000_000_000.0 / s.sampleRate / span
                "stream ${s.id} handed ${"%.2f".format(handed)}x real time, PC ${"%.1f".format((s.pcReceived - s.pcPlayed).coerceAtLeast(0) / s.sampleRate.toDouble())} s buffered, " +
                    "state ${s.pcState}, ${(s.acceptedFrames - s.pcPlayed) / (s.sampleRate / 1000)} ms ahead"
            }
            val text = "stats: sent $kbps kbit/s, writes blocked $blocked% / encoding $encoding% of the time, ${underruns - was.underruns} new underruns; $parts"
            android.util.Log.i("PrismBridge", text)
            // Also into the PC's log: some phones (vivo's) keep no app logs at all.
            controls.add(MessageWriter(text.length + 16).begin(BridgeProtocol.LOG).str(text).finish().toArray())
            wake.signalAll()
            return next
        }

        private fun statsLocked(kbps: Int): Stats {
            val main = streams.values.lastOrNull { !it.closed && it.pcState == BridgeProtocol.STATE_PLAYING } ?: streams.values.lastOrNull { !it.closed }
            return Stats(
                streams = streams.values.count { !it.closed },
                bits = main?.bits ?: 0,
                sampleRate = main?.sampleRate ?: 0,
                channels = main?.channels ?: 0,
                opusKbps = main?.opusKbpsUsed ?: 0,
                bufferedMs = main?.let { (it.pcReceived - it.pcPlayed).coerceAtLeast(0) * 1000 / it.sampleRate } ?: 0,
                underruns = streams.values.sumOf { it.pcUnderruns },
                kbps = kbps,
            )
        }

        /** Ends the session with [reason] (sent to the PC as BYE when we're the ones ending it). Under [lock]. */
        fun end(reason: Int, message: String) {
            if (!alive) return
            byeToSend = MessageWriter().begin(BridgeProtocol.BYE).u8(reason).str(message).finish().let { it.bytes.copyOf(it.size) }
            end = End(reason, message)
            // The writer sends the BYE, then closes; a writer stuck on a full link is cut off by the close below.
            wake.signalAll()
            Thread({
                Thread.sleep(500)
                lock.withLock { alive = false; wake.signalAll(); ended.signalAll() }
                runCatching { transport.close() }
            }, "PrismBridgeBye").apply { isDaemon = true; start() }
        }

        /** Under [lock]. */
        private fun fail(message: String) {
            if (end == null) end = End(BridgeProtocol.BYE_NORMAL, message)
            alive = false
            wake.signalAll()
            ended.signalAll()
        }

        /** Sends a control message (under [lock]). */
        fun queue(m: ByteArray) {
            controls.add(m)
            wake.signalAll()
        }

        /** Messages that go after audio (the queue's text); [replace]: what's still waiting is out of date. Under [lock]. */
        private val bulk = ArrayDeque<ByteArray>()
        private var lastBulkAt = 0L

        fun queueBulk(ms: List<ByteArray>, replace: Boolean) {
            if (replace) bulk.clear()
            bulk.addAll(ms)
            wake.signalAll()
        }

        /** Jobs' audio for the PC, a piece at a time after audio (and the queue's text). Under [lock]. */
        private val uploads = ArrayDeque<Upload>()
        private var lastUploadAt = 0L

        fun upload(u: Upload) {
            uploads.add(u)
            wake.signalAll()
        }

        fun dropUpload(u: Upload) {
            uploads.remove(u)
        }

        fun open(sampleRate: Int, channels: Int, bits: Int, waveMask: Int, startThresholdMs: Int, gain: Float, opusKbps: Int): LinkStream {
            val id = nextId++
            val ahead = minOf(DEFAULT_AHEAD_MS, pcMaxAheadMs)
            val s = LinkStream(this@BridgeLink, id, sampleRate, channels, bits, (sampleRate * ahead / 1000).toInt(), gain, opusKbps) { wake.signalAll() }
            streams[id] = s
            val e = s.encoder ?: error("a stream to open has an encoder")
            val wireBits = if (e.codec == BridgeProtocol.CODEC_OPUS) 16 else bits
            controls.add(
                MessageWriter().begin(BridgeProtocol.STREAM_OPEN).u32(id).u8(e.codec).u32(e.wireRate)
                    .u8(channels).u8(wireBits).u32(waveMask).u32(startThresholdMs).f32(gain).also { e.openExtra(it) }.finish().toArray(),
            )
            wake.signalAll()
            ended.signalAll()
            log(if (e.codec == BridgeProtocol.CODEC_OPUS) "stream $id: Opus $opusKbps kbit/s from $sampleRate Hz, $channels ch" else "stream $id: FLAC $bits-bit $sampleRate Hz, $channels ch")
            return s
        }

        fun openRender(sampleRate: Int, channels: Int, bits: Int, waveMask: Int, startThresholdMs: Int, gain: Float, fx: List<BridgeLibraryProtocol.Fx>): LinkStream {
            val id = nextId++
            val ahead = minOf(DEFAULT_AHEAD_MS, pcMaxAheadMs)
            val s = LinkStream(this@BridgeLink, id, sampleRate, channels, bits, (sampleRate * ahead / 1000).toInt(), gain, 0, render = true) { wake.signalAll() }
            streams[id] = s
            controls.add(BridgeLibraryProtocol.rstreamOpen(id, sampleRate, channels, waveMask, startThresholdMs, gain, fx))
            wake.signalAll()
            ended.signalAll()
            log("stream $id: render, $sampleRate Hz, $channels ch (inline as FLAC $bits-bit)")
            return s
        }

        private fun readLoop(pc: String) {
            try {
                val reader = MessageReader(transport.input)
                while (alive) {
                    val type = reader.next()
                    val p = reader.last
                    lastReceived = System.nanoTime()
                    when (type) {
                        BridgeProtocol.WELCOME -> {
                            val w = BridgeProtocol.readWelcome(p)
                            if (w.version != BridgeProtocol.VERSION) {
                                lock.withLock { end(BridgeProtocol.BYE_VERSION, "Prismatica Bridge speaks version ${w.version}") }
                                return
                            }
                            lock.withLock {
                                pcName = w.pcName
                                pcMaxAheadMs = w.maxBufferMs.coerceIn(MIN_AHEAD_MS, DEFAULT_AHEAD_MS)
                                greeted = true
                                if (gen == generation) {
                                    sessionSerial++
                                    _serialFlow.value = sessionSerial
                                    // Before ready goes up: whoever reacts to it sees what this PC speaks.
                                    pcLibrary = w.library
                                }
                            }
                            log("connected to ${w.pcName} (Prismatica Bridge ${w.appVersion})")
                            lock.withLock {
                                if (gen == generation && alive) {
                                    _state.value = State.Connected(pc, w.pcName, null)
                                    _ready.value = true
                                    // The PC shows what's playing, and the queue, from the start.
                                    nowPlaying?.let { queue(it) }
                                    queueInfo?.let { queue(it); queueBulk(queueWindow, replace = true) }
                                    lists?.let { queue(it) }
                                }
                            }
                        }
                        BridgeProtocol.OUTPUT -> {
                            val o = BridgeProtocol.readOutput(p)
                            lock.withLock { output = o }
                            if (greeted) publish(gen, State.Connected(pc, pcName, o))
                        }
                        BridgeProtocol.STATUS -> {
                            val lines = BridgeProtocol.readStatus(p)
                            // When the PC took these figures: half a round trip ago.
                            val now = System.nanoTime() - rttNanos / 2
                            var started = false
                            lock.withLock {
                                for (l in lines) streams[l.id]?.let { if (it.status(l, now)) started = true }
                                // Streams closed on our side and no longer reported are done with.
                                streams.values.removeAll { it.closed && it.closeSent }
                            }
                            if (started) runCatching { onStreamPlaying?.invoke() }
                        }
                        BridgeProtocol.PONG -> if (p.remaining() >= 8) {
                            val rtt = System.nanoTime() - p.long
                            // Ignore what can't be a round trip (a PONG for a ping of another session, a clock jump).
                            if (rtt in 0..MAX_RTT_NS) rttNanos = if (rttNanos == 0L) rtt else (rttNanos * 3 + rtt) / 4
                        }
                        BridgeProtocol.COMMAND -> if (greeted) {
                            val cmd = p.get().toInt() and 0xFF
                            if (cmd == BridgeProtocol.CMD_PLAY_FROM_LIST) {
                                val copy = ByteBuffer.allocate(p.remaining()).order(java.nio.ByteOrder.LITTLE_ENDIAN).put(p).flip() as ByteBuffer
                                runCatching { onListMessage?.invoke(BridgeProtocol.COMMAND, copy) }
                                continue
                            }
                            if (cmd == BridgeProtocol.CMD_MOVE_QUEUED) {
                                fun str(): String? {
                                    if (p.remaining() < 2) return null
                                    val n = p.short.toInt() and 0xFFFF
                                    return if (p.remaining() >= n) String(ByteArray(n).also { p.get(it) }, Charsets.UTF_8) else null
                                }
                                val index = if (p.remaining() >= 4) p.int else -1
                                val uid = str()
                                val toIndex = if (p.remaining() >= 4) p.int else -1
                                val toUid = str()
                                if (index >= 0 && toIndex >= 0 && uid != null && toUid != null) runCatching { onMoveQueued?.invoke(index, uid, toIndex, toUid) }
                                continue
                            }
                            val arg = when {
                                p.remaining() < 4 -> 0L
                                cmd == BridgeProtocol.CMD_SEEK_TO || cmd == BridgeProtocol.CMD_PLAY_QUEUED || cmd == BridgeProtocol.CMD_REMOVE_QUEUED -> p.int.toLong() and 0xFFFF_FFFFL
                                else -> p.int.toLong()
                            }
                            val uid = if ((cmd == BridgeProtocol.CMD_PLAY_QUEUED || cmd == BridgeProtocol.CMD_REMOVE_QUEUED) && p.remaining() >= 2) {
                                val n = p.short.toInt() and 0xFFFF
                                if (p.remaining() >= n) String(ByteArray(n).also { p.get(it) }, Charsets.UTF_8) else null
                            } else null
                            runCatching { onCommand?.invoke(cmd, arg, uid) }
                        }
                        BridgeProtocol.LIST_REQUEST, BridgeProtocol.SEARCH, BridgeProtocol.LYRICS_REQUEST, BridgeProtocol.OPEN,
                        BridgeProtocol.SONG_ACTION, BridgeProtocol.SONG_ACTIONS, BridgeProtocol.ENHANCE_CONTROL, BridgeProtocol.LYRICS_SOURCES_REQUEST, BridgeProtocol.LYRICS_SOURCE -> if (greeted) {
                            val copy = ByteBuffer.allocate(p.remaining()).order(java.nio.ByteOrder.LITTLE_ENDIAN).put(p).flip() as ByteBuffer
                            runCatching { onListMessage?.invoke(type, copy) }
                        }
                        BridgeProtocol.ENGINE -> if (greeted && gen == generation) {
                            BridgeProtocol.readEngine(p)?.let { e ->
                                if (_engine.value != e) log("the PC's lyrics engine: state ${e.state}, ${e.detail}")
                                _engine.value = e
                            }
                        }
                        BridgeProtocol.JOB_PROGRESS, BridgeProtocol.JOB_STEM, BridgeProtocol.JOB_ALIGNED, BridgeProtocol.JOB_DONE -> if (greeted) {
                            val copy = ByteBuffer.allocate(p.remaining()).order(java.nio.ByteOrder.LITTLE_ENDIAN).put(p).flip() as ByteBuffer
                            runCatching { onJobMessage?.invoke(type, copy) }
                        }
                        in BridgeLibraryProtocol.PC_TYPES -> if (greeted) {
                            // Only a PC that said it speaks them sends these; a handler that isn't there skips it.
                            handlers[type]?.let { h ->
                                val copy = ByteBuffer.allocate(p.remaining()).order(java.nio.ByteOrder.LITTLE_ENDIAN).put(p).flip() as ByteBuffer
                                runCatching { h(copy) }
                            }
                        }
                        BridgeProtocol.QUEUE_REQUEST -> if (greeted && p.remaining() >= 10) {
                            val version = p.int.toLong() and 0xFFFF_FFFFL
                            val first = p.int
                            val count = (p.short.toInt() and 0xFFFF).coerceAtMost(BridgeProtocol.QUEUE_REQUEST_MAX)
                            if (first >= 0 && count > 0) runCatching { onQueueRequest?.invoke(version, first, count) }
                        }
                        BridgeProtocol.BYE -> {
                            val b = BridgeProtocol.readBye(p)
                            lock.withLock {
                                end = End(b.reason, b.message.ifBlank { "the PC disconnected" })
                                alive = false
                                wake.signalAll()
                                ended.signalAll()
                            }
                            return
                        }
                        else -> Unit // A newer PC's message: skipped.
                    }
                }
            } catch (e: Exception) {
                lock.withLock { fail(e.message ?: e.javaClass.simpleName) }
            }
        }

        private fun writeLoop() {
            val out = transport.output
            val msg = MessageWriter(64 * 1024)
            var samples = IntArray(FlacEncoder.DEFAULT_BLOCK * 2)
            var lastPing = 0L
            try {
                val hello = BridgeProtocol.hello(phoneName, appVersion).finish()
                out.write(hello.bytes, 0, hello.size)
                out.flush()
                while (true) {
                    var control: ByteArray? = null
                    var job: LinkStream? = null
                    var jobFrames = 0
                    var jobLast = false
                    var bye: ByteArray? = null
                    var upload: Upload? = null
                    lock.withLock {
                        while (true) {
                            bye = byeToSend
                            if (bye != null || !alive) break
                            control = controls.pollFirst()
                            if (control != null) break
                            if (greeted) {
                                for (s in streams.values) {
                                    s.takeControl()?.let { control = it }
                                    if (control != null) break
                                }
                                if (control != null) break
                                // The queue's text goes after audio, but never waits more than half a second: when it's
                                // due, it goes before any audio is taken out of a stream.
                                val now0 = System.nanoTime()
                                val ready = streams.values.filter { it.hasAudioToSend(now0) }.minByOrNull { it.ahead }
                                if (bulk.isNotEmpty() && (ready == null || now0 - lastBulkAt >= BULK_EVERY_NS)) {
                                    control = bulk.pollFirst()
                                    lastBulkAt = now0
                                    break
                                }
                                // A job's audio goes last of all (it's tens of megabytes, and only on the cable), but a
                                // piece at least every [UPLOAD_EVERY_NS] even while music is being sent.
                                if (uploads.isNotEmpty() && (ready == null || now0 - lastUploadAt >= UPLOAD_EVERY_NS)) {
                                    upload = uploads.peekFirst()
                                    lastUploadAt = now0
                                    break
                                }
                                job = ready
                                job?.let { s ->
                                    if (samples.size < FlacEncoder.DEFAULT_BLOCK * s.channels) samples = IntArray(FlacEncoder.DEFAULT_BLOCK * s.channels)
                                    jobFrames = s.takeBlock(samples, FlacEncoder.DEFAULT_BLOCK)
                                    // The stream's end: whatever the encoder holds goes with it, then DRAIN.
                                    jobLast = s.drainRequested && s.waiting == 0L
                                    if (jobLast) s.flushed = true
                                }
                                if (job != null) break
                            }
                            val now = System.nanoTime()
                            // While streams are open, a ping a second (the PC pauses playout after 5 s of silence, so
                            // a dead link doesn't play its buffer to nobody); otherwise every 4 s.
                            val pingNs = if (streams.isEmpty()) PING_NS else PING_STREAMING_NS
                            if (now - lastPing >= pingNs) {
                                lastPing = now
                                control = MessageWriter(16).begin(BridgeProtocol.PING).u64(now).finish().toArray()
                                break
                            }
                            // The end of some audio short of a block goes after [PARTIAL_NS]: woken for it only then.
                            val partial = streams.values.any { !it.closed && it.waiting > 0 }
                            var wait = if (partial) minOf(pingNs - (now - lastPing), PARTIAL_NS) else pingNs - (now - lastPing)
                            // A render stream's grant held back to coalesce goes once it's due (at least every 100 ms).
                            if (streams.values.any { it.grantWaiting }) wait = minOf(wait, LinkStream.GRANT_EVERY_NS)
                            wake.awaitNanos(wait)
                        }
                    }
                    bye?.let {
                        out.write(it)
                        out.flush()
                        lock.withLock { alive = false; wake.signalAll(); ended.signalAll() }
                        return
                    }
                    if (!alive) return
                    control?.let {
                        out.write(it)
                        lock.withLock { sentBytes += it.size }
                    }
                    upload?.let { u ->
                        // Read outside the lock (a file); a finished or failing upload leaves the lane.
                        val piece = runCatching { u.next() }.getOrNull()
                        if (piece == null) lock.withLock { uploads.remove(u) }
                        else {
                            out.write(piece)
                            lock.withLock { sentBytes += piece.size }
                        }
                    }
                    job?.let { s ->
                        val t0 = System.nanoTime()
                        val any = if (s.render) s.encodeInline(samples, jobFrames, msg) else s.encoder!!.encode(s.id, samples, jobFrames, jobLast, msg)
                        val t1 = System.nanoTime()
                        if (any) out.write(msg.bytes, 0, msg.size)
                        val t2 = System.nanoTime()
                        lock.withLock {
                            if (any) sentBytes += msg.size
                            encodeNs += t1 - t0
                            writeNs += t2 - t1
                        }
                    }
                    out.flush()
                }
            } catch (e: Exception) {
                lock.withLock { fail(e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    companion object {
        /** How far ahead of what the PC has played the phone sends at most (the PC's WELCOME may ask for less). */
        const val DEFAULT_AHEAD_MS = 8_000L
        const val MIN_AHEAD_MS = 2_000L
        /** Waits before the next attempt, by attempt number; the last repeats. */
        private val RETRY_MS = longArrayOf(1_000, 2_000, 5_000, 10_000, 15_000, 30_000, 60_000, 120_000)
        private const val TIMEOUT_NS = 15_000_000_000L
        private const val PING_NS = 4_000_000_000L
        private const val PING_STREAMING_NS = 1_000_000_000L
        private const val STATS_LINE_NS = 10_000_000_000L
        private const val BULK_EVERY_NS = 500_000_000L
        /** A job's audio goes at least this often, even while music is being sent (1 MiB a piece: ~20 MB/s at most). */
        private const val UPLOAD_EVERY_NS = 50_000_000L
        private const val MAX_RTT_NS = 2_000_000_000L
        /** Audio short of a whole FLAC block goes once nothing new has come for this long. */
        internal const val PARTIAL_NS = 100_000_000L
    }
}

internal fun MessageWriter.toArray(): ByteArray = bytes.copyOf(size)

/**
 * One audio stream to the PC (one player's output): PCM waiting to be sent, and what the PC says it has played. The
 * playback thread puts PCM in ([push]) and asks how far the PC has got; the link's writer takes it out as FLAC. Every
 * member is used under [BridgeLink.lock].
 */
class LinkStream internal constructor(
    private val link: BridgeLink,
    val id: Int,
    val sampleRate: Int,
    val channels: Int,
    val bits: Int,
    /** At most this many frames sent ahead of what the PC has played. */
    val maxAheadFrames: Int,
    gain: Float,
    /** The low bitrate mode's rate (Opus), 0 for lossless (FLAC). */
    private val opusKbps: Int = 0,
    /**
     * A render stream (docs/pc-library-sync.md, "Render streams"): the PC plays its own copy. [accept] counts the
     * output's frames (after Sonic) and they go as RSTREAM_GRANT; only the inline pieces' PCM is sent ([pushInline]:
     * FLAC frames numbered in pre-Sonic frames), and the tap's RSTREAM_PIECE/FX go in order ([queueRender]).
     */
    val render: Boolean = false,
    private val signal: () -> Unit,
) {
    /** The stream's encoder (a render stream sends only FLAC inline frames, so it makes none and holds none). */
    internal val encoder: StreamEncoder? = if (render) null else StreamEncoder.of(sampleRate, channels, bits, opusKbps)
    /** Opus' rate when this stream is Opus (more than 2 channels stay FLAC), else 0. */
    val opusKbpsUsed: Int get() = if (encoder?.codec == BridgeProtocol.CODEC_OPUS) opusKbps else 0
    /** The PC counts frames at the wire's rate (48 kHz for Opus); here everything is at the source's. */
    private val wireRate = encoder?.wireRate ?: sampleRate
    private val capacity = maxAheadFrames + FlacEncoder.DEFAULT_BLOCK
    // 16-bit audio (all of it, as Prismatica plays today) is kept as shorts: half the memory. A render stream's ring
    // (inline audio only) is made when the first inline audio comes.
    private var ring16 = if (bits == 16 && !render) ShortArray(capacity * channels) else null
    private var ring32 = if (bits == 16 || render) null else IntArray(capacity * channels)
    private val ringSize = capacity * channels

    /** Frames the output has handed over (a render stream: the output frames granted). */
    var acceptedFrames = 0L
        private set
    /** Frames taken for sending. */
    var sentFrames = 0L
        private set
    private var lastPushAt = 0L

    // What the PC last said (STATUS).
    var pcPlayed = 0L; private set
    var pcReceived = 0L; private set
    var pcState = BridgeProtocol.STATE_BUFFERING; private set
    var pcUnderruns = 0L; private set
    /** When that came (System.nanoTime), or 0 before any did. */
    var statusAt = 0L; private set

    /** The link this stream was on is gone: nothing more can be sent or played. */
    @Volatile var dead = false
        internal set
    var closed = false; private set
    internal var closeSent = false; private set
    private var drainAsked = false
    private var drainSent = false
    /** The encoder has been told the end came (and what it held has gone). Writer thread, under the lock. */
    internal var flushed = false
    internal val drainRequested: Boolean get() = drainAsked
    private var pendingPlay: Boolean? = null
    private var pendingGain: Float? = null
    private var gainNow = gain

    val lock get() = link.lock

    /** The link this stream belongs to is up now (a parked stream asks to be made again). */
    internal val linkReady: Boolean get() = link.ready.value

    /** Frames sent but not yet played by the PC: the stream furthest behind is fed first. */
    internal val ahead: Long get() = (if (render) acceptedFrames else sentFrames) - pcPlayed

    /** How many frames [push] (a render stream: [accept]) takes now. */
    fun room(): Int {
        if (dead || closed || drainAsked) return 0
        val byAhead = maxAheadFrames - (acceptedFrames - pcPlayed)
        // A render stream's grant holds no audio here: only how far ahead of the PC's playing it may go.
        val byRing = if (render) Long.MAX_VALUE else capacity - (acceptedFrames - sentFrames)
        return minOf(byAhead, byRing).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    }

    // ---- Render streams

    /** Inline frames put in and taken for sending; where each run of them is in the stream ([at], frames). */
    private var inlineIn = 0L
    private var inlineOut = 0L
    private val segments = ArrayDeque<LongArray>()
    /** The pre-Sonic frame the block [takeBlock] last took starts at (a render stream's). */
    private var blockAt = 0L
    /** RSTREAM_PIECE/FX waiting, in order. */
    private val renderOut = ArrayDeque<ByteArray>()
    private var grantSent = 0L
    private var grantAt = 0L
    /** Inline audio's FLAC (the writer's). */
    private val inlineFlac by lazy { FlacEncoder(sampleRate, channels, bits) }
    private val inlineSink by lazy { FlacSink() }

    /** The output took [frames] more (after Sonic): the PC may play that much further (RSTREAM_GRANT). */
    fun accept(frames: Int) {
        if (frames <= 0 || dead || closed || drainAsked) return
        acceptedFrames += frames
        signal()
    }

    /** A control message of the render stream (RSTREAM_PIECE, RSTREAM_FX), after those before it. */
    fun queueRender(m: ByteArray) {
        if (closed || dead) return
        renderOut.addLast(m)
        signal()
    }

    /** How many inline frames [pushInline] takes now; [Int.MAX_VALUE] when the stream is done with (they're dropped). */
    fun inlineRoom(): Int =
        if (dead || closed || drainAsked) Int.MAX_VALUE
        else (capacity - (inlineIn - inlineOut)).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    /** Inline audio: [frames] frames of [src] from pre-Sonic frame [at] (at most [inlineRoom]). */
    fun pushInline(at: Long, src: IntArray, frames: Int) {
        if (frames <= 0 || dead || closed || drainAsked) return
        if (ring16 == null && ring32 == null) {
            if (bits == 16) ring16 = ShortArray(ringSize) else ring32 = IntArray(ringSize)
        }
        var p = ((inlineIn % capacity) * channels).toInt()
        val n = frames * channels
        val r16 = ring16
        val r32 = ring32
        for (i in 0 until n) {
            if (r16 != null) r16[p] = src[i].toShort() else r32!![p] = src[i]
            if (++p == ringSize) p = 0
        }
        val last = segments.peekLast()
        if (last != null && last[0] + last[1] == at) last[1] += frames.toLong() else segments.addLast(longArrayOf(at, frames.toLong()))
        inlineIn += frames
        lastPushAt = System.nanoTime()
        signal()
    }

    /** Frames waiting to be sent (a render stream's: inline ones). */
    internal val waiting: Long get() = if (render) inlineIn - inlineOut else acceptedFrames - sentFrames

    /** A grant is held back for now (coalesced): the writer wakes for it. */
    internal val grantWaiting: Boolean get() = render && !closed && acceptedFrames > grantSent

    /** The inline block [takeBlock] took, as a STREAM_AUDIO message (one FLAC frame, numbered from its pre-Sonic frame). Writer thread. */
    internal fun encodeInline(samples: IntArray, frames: Int, msg: MessageWriter): Boolean {
        if (frames == 0) return false
        val sink = inlineSink
        sink.reset()
        inlineFlac.encodeFrame(samples, 0, frames, blockAt, sink)
        msg.begin(BridgeProtocol.STREAM_AUDIO).u32(id).u64(blockAt).u32(frames).bytes(sink.bytes, 0, sink.size).finish()
        return true
    }

    /** Adds [frames] frames of interleaved samples from [src] (at most [room]). */
    fun push(src: IntArray, frames: Int) {
        var at = ((acceptedFrames % capacity) * channels).toInt()
        val n = frames * channels
        var i = 0
        val r16 = ring16
        val r32 = ring32
        while (i < n) {
            if (r16 != null) r16[at] = src[i].toShort() else r32!![at] = src[i]
            i++
            at++
            if (at == ringSize) at = 0
        }
        acceptedFrames += frames
        lastPushAt = System.nanoTime()
        signal()
    }

    fun play(on: Boolean) {
        if (closed) return
        pendingPlay = on
        signal()
    }

    fun gain(v: Float) {
        if (closed || v == gainNow) return
        gainNow = v
        pendingGain = v
        signal()
    }

    /** No more audio: the PC plays out what it has, then reports ENDED. */
    fun drain() {
        if (closed || drainAsked) return
        drainAsked = true
        signal()
    }

    fun close() {
        if (closed) return
        closed = true
        signal()
    }

    /** All that was handed over has been played on the PC. */
    val ended: Boolean get() = pcState == BridgeProtocol.STATE_ENDED || (drainSent && pcPlayed >= acceptedFrames)

    /** The PC's report; returns whether the stream has just started (or gone on) playing there. */
    internal fun status(s: BridgeProtocol.StreamStatus, now: Long): Boolean {
        val wasPlaying = pcState == BridgeProtocol.STATE_PLAYING
        // A STATUS can't take the count back (a stale one crossing a newer one).
        pcPlayed = maxOf(pcPlayed, toSource(s.played))
        pcReceived = maxOf(pcReceived, toSource(s.received))
        pcState = s.state
        pcUnderruns = s.underruns
        statusAt = now
        return !closed && !wasPlaying && s.state == BridgeProtocol.STATE_PLAYING
    }

    private fun toSource(wireFrames: Long): Long = if (wireRate == sampleRate) wireFrames else wireFrames * sampleRate / wireRate

    /** The next control message this stream has for the PC, or null. Writer thread. */
    internal fun takeControl(): ByteArray? {
        if (closed) {
            if (closeSent) return null
            closeSent = true
            // Done with: the encoder lets go here, on the writer thread, where nothing can be encoding with it.
            encoder?.release()
            return MessageWriter(16).begin(BridgeProtocol.STREAM_CLOSE).u32(id).finish().toArray()
        }
        // A render stream's pieces and effects first: they say what the frames granted below are.
        renderOut.pollFirst()?.let { return it }
        pendingGain?.let { g ->
            pendingGain = null
            return MessageWriter(16).begin(BridgeProtocol.STREAM_GAIN).u32(id).f32(g).finish().toArray()
        }
        pendingPlay?.let { on ->
            pendingPlay = null
            return MessageWriter(16).begin(if (on) BridgeProtocol.STREAM_PLAY else BridgeProtocol.STREAM_PAUSE).u32(id).finish().toArray()
        }
        if (render && acceptedFrames > grantSent) {
            val now = System.nanoTime()
            // Coalesced: at most every GRANT_EVERY_NS, the last one at once when the stream ends.
            if (drainAsked || now - grantAt >= GRANT_EVERY_NS) {
                grantSent = acceptedFrames
                grantAt = now
                return BridgeLibraryProtocol.rstreamGrant(id, grantSent)
            }
        }
        if (drainAsked && !drainSent && waiting == 0L && flushed && (!render || grantSent == acceptedFrames)) {
            drainSent = true
            return MessageWriter(16).begin(BridgeProtocol.STREAM_DRAIN).u32(id).finish().toArray()
        }
        return null
    }

    internal fun hasAudioToSend(now: Long): Boolean {
        if (closed) return false
        val w = waiting
        // Drained with everything taken: one last call tells the encoder (Opus sends what it holds).
        if (w <= 0) return drainAsked && !flushed
        // Whole blocks go at once; the end of the audio goes when no more is coming (drained, or nothing new for a bit).
        // A render stream's inline run followed by another (a copy between) is whole too.
        return w >= FlacEncoder.DEFAULT_BLOCK || drainAsked || now - lastPushAt >= BridgeLink.PARTIAL_NS || (render && segments.size > 1)
    }

    /** Takes up to [max] frames for sending into [dst]; returns how many. Writer thread. */
    internal fun takeBlock(dst: IntArray, max: Int): Int {
        if (render) return takeInline(dst, max)
        val frames = minOf(max.toLong(), acceptedFrames - sentFrames).toInt()
        var at = ((sentFrames % capacity) * channels).toInt()
        val n = frames * channels
        var i = 0
        val r16 = ring16
        val r32 = ring32
        while (i < n) {
            dst[i] = if (r16 != null) r16[at].toInt() else r32!![at]
            i++
            at++
            if (at == ringSize) at = 0
        }
        sentFrames += frames
        return frames
    }

    /** A render stream's next inline block: never across a gap in its frame numbers (a copy between). */
    private fun takeInline(dst: IntArray, max: Int): Int {
        val seg = segments.peekFirst() ?: return 0
        val frames = minOf(max.toLong(), seg[1]).toInt()
        var p = ((inlineOut % capacity) * channels).toInt()
        val n = frames * channels
        val r16 = ring16
        val r32 = ring32
        for (i in 0 until n) {
            dst[i] = if (r16 != null) r16[p].toInt() else r32!![p]
            if (++p == ringSize) p = 0
        }
        blockAt = seg[0]
        seg[0] += frames
        seg[1] -= frames
        if (seg[1] == 0L) segments.pollFirst()
        inlineOut += frames
        sentFrames += frames
        return frames
    }

    internal companion object {
        /** A render stream's grant goes at most this often (coalesced), and so at least every 100 ms while it grows. */
        const val GRANT_EVERY_NS = 20_000_000L
    }
}
