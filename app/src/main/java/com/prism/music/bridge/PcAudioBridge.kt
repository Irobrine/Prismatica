package com.prism.music.bridge

import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.prism.music.AppContainer
import com.prism.music.playback.AudioDiagnostics
import com.prism.music.sync.link.PcStreamWire
import com.prism.music.sync.link.SyncConversation
import com.prism.music.sync.link.SyncIds
import com.prism.music.sync.link.SyncPeer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Play on a PC, in the consolidated app: the phone keeps playing and doing all of Prism's processing, and a paired
 * Prismatica Desktop plays the finished sound, losslessly (PCM) or Opus in the low-bitrate mode, on its default output
 * device. Unlike the old separate bridge it rides the encrypted Prism sync link
 * ([com.prism.music.sync.link.SyncNode]) that already connects the phone to a paired computer over the home network or
 * USB, so no Bluetooth pairing or extra PC app is needed.
 *
 * The phone stays in charge of the queue, controls, effects and clock. Each player output opens a stream on the
 * desktop and sends stereo 16-bit PCM (or Opus packets) in small chunks, paced by how much the desktop has actually
 * played; the desktop reports what it played, so the phone's position, lyrics and Mix timing follow what is heard.
 * It also sends what is playing so the desktop can show it and its transport buttons, and carries the PC's commands
 * back on its next request's answer.
 */
class PcAudioBridge(private val app: Context, private val c: AppContainer) {
    /** What the playback service needs when the sound moves between the phone and the PC. */
    interface Hooks {
        /** Before the players' outputs are rebuilt: a blend in progress ends (its tail can't move mid-way). */
        fun beforeSwitch()
        /** After [routing] changed. */
        fun routingChanged()
    }

    sealed interface State {
        data object Off : State
        /** Connecting to [pc], or waiting after [error] for the next try. */
        data class Connecting(val pc: String, val error: String? = null) : State
        /** Connected to [pcName] over [transport]: the phone's sound goes there. */
        data class Connected(val pc: String, val pcName: String, val transport: String = TRANSPORT_NETWORK) : State
        /** The listener disconnected, or the bridge was turned off. */
        data class Ended(val pc: String, val reason: String) : State
    }

    /** What is streaming now, for the settings page. */
    data class Stats(
        val streams: Int,
        val sampleRate: Int,
        val channels: Int,
        val bufferedMs: Long,
        val underruns: Long,
        val codec: Int = PcStreamWire.CODEC_PCM,
        val kbps: Int = 0,
    )

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()
    private val _stats = MutableStateFlow<Stats?>(null)
    val stats: StateFlow<Stats?> = _stats.asStateFlow()

    /** The players' sound goes to the PC (outputs made from now on are the PC's). */
    @Volatile var routing: Boolean = false
        private set

    /** Quality: 0 lossless (PCM), else Opus at this many kbit/s. Applies from the next output. */
    @Volatile var opusKbps: Int = 0
        private set

    /** The active connection is the USB cable (no compression there, whatever the Quality setting). */
    @Volatile var onUsb: Boolean = false
        private set
    @Volatile private var currentTransport = TRANSPORT_NETWORK

    private val resume = BridgeResume()
    /** The bridge paused and will play again when the PC is back ([BridgeResume.waiting]). */
    val waiting: Boolean get() = resume.waiting

    private var player: ExoPlayer? = null
    private var hooks: Hooks? = null
    private var jobs = emptyList<Job>()
    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = resume.changed(playWhenReady)
        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            if (timeline.isEmpty) resume.cancel()
        }
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION || reason == Player.DISCONTINUITY_REASON_REMOVE) publishNowPlaying()
        }
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY || state == Player.STATE_ENDED) publishNowPlaying()
        }
        override fun onRepeatModeChanged(repeatMode: Int) = publishNowPlaying()
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = publishNowPlaying()
        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) = publishNowPlaying()
    }
    /** The playback service's scope (main thread), while attached. */
    @Volatile private var mainScope: CoroutineScope? = null

    /** The sync session currently open, if any. */
    @Volatile private var activeSession: PcSession? = null

    private val linkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var linkJob: Job? = null
    private var linkGeneration = 0

    /** The bridge is on with a PC picked (the setting). */
    @Volatile private var wanted = false
    @Volatile private var pickedId: String = ""
    @Volatile private var pickedName: String = ""
    /** Disconnect was pressed: don't reconnect by itself until asked (or the setting is toggled). */
    @Volatile private var userStopped = false

    /** The playback service's player, from its start ([scope]: its main-thread scope). */
    fun attach(player: ExoPlayer, hooks: Hooks, scope: CoroutineScope) {
        this.player = player
        this.hooks = hooks
        this.mainScope = scope
        player.addListener(listener)
        jobs = listOf(
            scope.launch {
                c.settings.flow.map { it.sound.pcBridge }.distinctUntilChanged().collect { pc ->
                    apply(pc.on, pc.address, pc.name, pc.kbps)
                }
            },
            scope.launch {
                // What's playing, for the PC's status and transport buttons: whenever a part of it changes.
                combine(c.player.currentSong, c.player.isPlaying, c.player.shuffle, c.player.repeatMode) { _, _, _, _ -> }
                    .collect { publishNowPlaying() }
            },
            scope.launch {
                combine(c.player.queue, c.player.upNext, c.player.currentIndex) { _, _, _ -> }.collect { publishNowPlaying() }
            },
            scope.launch {
                combine(c.library.likedIds, c.library.dislikedIds) { _, _ -> }.collect { publishNowPlaying() }
            },
            scope.launch {
                while (true) {
                    delay(NOW_PLAYING_EVERY_MS)
                    if (routing) publishNowPlaying()
                }
            },
            scope.launch { usbWatch() },
        )
    }

    fun detach() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        player?.removeListener(listener)
        stopLink()
        setRouting(false)
        resume.cancel()
        player = null
        hooks = null
        mainScope = null
        wanted = false
        _state.value = State.Off
        _stats.value = null
    }

    private fun apply(on: Boolean, address: String, name: String, kbps: Int = 0) {
        opusKbps = kbps.coerceIn(0, 512)
        val peerId = address.trim()
        val pcName = name.trim().ifBlank { peerId }
        if (!on || peerId.isEmpty()) {
            // Turned off: the music comes back to the phone and carries on.
            resume.cancel()
            leave()
            wanted = false
            pickedId = ""
            pickedName = ""
            stopLink()
            _state.value = State.Off
            _stats.value = null
            return
        }
        val changed = !wanted || pickedId != peerId
        wanted = true
        pickedId = peerId
        pickedName = pcName
        userStopped = false
        if (changed || linkJob?.isActive != true) {
            stopLink()
            startLink()
        }
    }

    private fun startLink() {
        val id = pickedId
        val pcLabel = pickedName.ifBlank { id.removePrefix(BT_PREFIX) }
        if (id.isEmpty() || !wanted) return
        val gen = ++linkGeneration
        linkJob = linkScope.launch {
            var attempt = 1
            while (isActive && gen == linkGeneration && wanted && !userStopped) {
                _state.value = State.Connecting(pcLabel, (state.value as? State.Connecting)?.error)
                var lastError: String? = null
                var ran = false
                try {
                    if (id.startsWith(BT_PREFIX)) {
                        ran = runBluetooth(gen, SyncPeer(id, pcLabel))
                    } else {
                        // 1. The USB cable (adb reverse): no network or Bluetooth needed.
                        if (usbCableReady()) {
                            try {
                                ran = runSync(gen, TRANSPORT_USB, SyncPeer(id, pcLabel), usb = true)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                lastError = e.message ?: e.javaClass.simpleName
                            }
                        }
                        // 2. The home network (the sync link).
                        if (!ran && gen == linkGeneration && isActive && wanted && !userStopped) {
                            val peer = findPeer(id)
                            if (peer != null) {
                                try {
                                    ran = runSync(gen, TRANSPORT_NETWORK, peer, usb = false)
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    lastError = e.message ?: e.javaClass.simpleName
                                }
                            } else if (!usbCableReady()) {
                                // 3. A paired Bluetooth PC with the same name: the old Bridge's mode, without Wi-Fi.
                                val bt = runCatching { PcBluetooth.findByName(app, pcLabel) }.getOrNull()
                                if (bt != null) {
                                    try {
                                        ran = runBluetooth(gen, SyncPeer(id, pcLabel), bt.address)
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        lastError = e.message ?: e.javaClass.simpleName
                                    }
                                }
                            }
                            if (!ran && lastError == null) {
                                _state.value = State.Connecting(pcLabel, "Can't find $pcLabel. Is Prism open on the PC?")
                                delay(2_000)
                                attempt++
                                continue
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    lastError = e.message ?: e.javaClass.simpleName
                }
                if (gen != linkGeneration) return@launch
                postMain {
                    if (gen == linkGeneration && activeSession == null) disconnected(lastError)
                }
                if (!wanted || userStopped || gen != linkGeneration) break
                _state.value = State.Connecting(pcLabel, lastError)
                delay(RETRY_MS[(attempt - 1).coerceIn(0, RETRY_MS.lastIndex)])
                attempt++
            }
        }
    }

    private suspend fun findPeer(id: String): SyncPeer? {
        if (c.syncLink.homeNetwork == null) return null
        c.syncLink.peers().value.firstOrNull { it.device == id }?.let { return it }
        c.syncLink.lastKnown(id)?.let { return it }
        return withTimeoutOrNull(FIND_MS) {
            c.syncLink.peers().first { list -> list.any { it.device == id } }
        }?.firstOrNull { it.device == id }
    }

    /** Runs one sync-link session (network or USB). Returns true once it was opened and ran. */
    private suspend fun runSync(gen: Int, transport: String, peer: SyncPeer, usb: Boolean): Boolean {
        val block: suspend (SyncConversation) -> Unit = { conv ->
            runPcSession(gen, transport, peer, PcSession(SyncPcExchange(conv), this))
        }
        if (usb) c.syncLink.usbSession(pickedId, block) else c.syncLink.session(peer, block)
        return true
    }

    /** Runs one Bluetooth RFCOMM session to [address] (the picked Bluetooth PC, or a paired fallback). */
    private suspend fun runBluetooth(gen: Int, peer: SyncPeer, address: String = pickedId.removePrefix(BT_PREFIX)): Boolean {
        val socket = PcBluetooth.connect(app, address)
        runPcSession(gen, TRANSPORT_BLUETOOTH, peer, PcSession(RfcommPcExchange(socket), this))
        return true
    }

    private suspend fun runPcSession(gen: Int, transport: String, peer: SyncPeer, s: PcSession) {
        activeSession = s
        currentTransport = transport
        onUsb = transport == TRANSPORT_USB
        postMain {
            if (gen == linkGeneration && activeSession === s) connected(peer)
        }
        try {
            s.run()
        } finally {
            if (activeSession === s) {
                activeSession = null
                onUsb = false
            }
            s.close()
        }
    }

    /** While connected over the network, moves to the USB cable when it appears, and back when it goes. */
    private suspend fun usbWatch() {
        while (true) {
            delay(USB_WATCH_MS)
            val id = pickedId
            if (!wanted || userStopped || id.isBlank() || id.startsWith(BT_PREFIX)) continue
            val session = activeSession ?: continue
            val cable = withContext(Dispatchers.IO) { usbCableReady() }
            if (onUsb && !cable) {
                AudioDiagnostics.log("bridge", "the USB cable went: switching transport")
                postMain {
                    if (activeSession === session && linkGeneration > 0) {
                        stopLink()
                        startLink()
                    }
                }
            } else if (!onUsb && cable) {
                val reachable = withContext(Dispatchers.IO) { usbReachable() }
                if (reachable) {
                    AudioDiagnostics.log("bridge", "the USB cable answers: moving to USB")
                    postMain {
                        if (activeSession === session) {
                            stopLink()
                            startLink()
                        }
                    }
                }
            }
        }
    }

    private fun isPlugged(): Boolean {
        val battery = runCatching { app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        return (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    private fun adbEnabled(): Boolean =
        runCatching { android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.ADB_ENABLED, 0) == 1 }.getOrDefault(false)

    private fun usbCableReady(): Boolean = isPlugged() && adbEnabled()

    private fun usbReachable(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", SyncIds.PORT), USB_PROBE_MS); true }
    }.getOrDefault(false)

    private fun stopLink() {
        linkGeneration++
        linkJob?.cancel()
        linkJob = null
        activeSession?.close()
        activeSession = null
    }

    private fun postMain(block: () -> Unit) {
        val scope = mainScope
        if (scope != null) scope.launch { runCatching(block) } else linkScope.launch(Dispatchers.Main) { runCatching(block) }
    }

    private fun connected(peer: SyncPeer) {
        val p = player ?: return
        if (!wanted || userStopped) return
        val transport = currentTransport
        _state.value = State.Connected(pickedId, peer.name.ifBlank { pickedName }, transport)
        AudioDiagnostics.log("bridge", "connected to ${peer.name} over $transport; routing the sound to the PC")
        if (!routing) {
            setRouting(true)
            switchOutputs(p)
        }
        if (resume.returned(p.mediaItemCount > 0 && p.playbackState != Player.STATE_IDLE)) {
            AudioDiagnostics.log("bridge", "the PC is back: playing on")
            p.play()
        }
        publishNowPlaying()
    }

    private fun disconnected(error: String?) {
        val p = player
        val wasRouting = routing
        _state.value = State.Connecting(pickedName.ifBlank { pickedId }, error)
        _stats.value = null
        if (wasRouting) {
            AudioDiagnostics.log("bridge", "the link went: ${error ?: "connection closed"}")
            setRouting(false)
            if (p != null) {
                if (resume.lost(p.playWhenReady)) {
                    AudioDiagnostics.log("bridge", "the PC went: paused, waiting for it")
                    p.pause()
                }
                switchOutputs(p)
            }
        }
    }

    /** Back to the phone on purpose: no pause, no resume. */
    private fun leave() {
        val p = player ?: return
        if (!routing) return
        AudioDiagnostics.log("bridge", "back to the phone")
        setRouting(false)
        switchOutputs(p)
    }

    private fun setRouting(on: Boolean) {
        if (routing == on) return
        routing = on
        hooks?.routingChanged()
    }

    /**
     * Makes the players build their outputs again (now the PC's, or the phone's): a seek to where the player is. While
     * the PC was playing that is the last place it confirmed, so nothing is skipped when the PC goes.
     */
    private fun switchOutputs(p: ExoPlayer) {
        hooks?.beforeSwitch()
        if (p.mediaItemCount == 0 || p.playbackState == Player.STATE_IDLE) return
        val at = p.currentPosition.coerceAtLeast(0)
        p.seekTo(p.currentMediaItemIndex, if (at > 0) at - 1 else 1)
    }

    /** Disconnect from the PC (the music comes back to the phone and carries on). */
    fun disconnect() {
        AudioDiagnostics.log("bridge", "disconnected on the phone")
        userStopped = true
        resume.cancel()
        leave()
        stopLink()
        _state.value = State.Ended(pickedName.ifBlank { pickedId }, "Disconnected")
        _stats.value = null
    }

    /** Connect again after [disconnect] (or to skip the wait between tries). */
    fun connectNow() {
        if (!wanted || pickedId.isBlank()) return
        userStopped = false
        if (activeSession != null) return
        // Restart now instead of waiting out the retry delay.
        stopLink()
        startLink()
    }

    /** Alias kept for the settings row's wording. */
    fun reconnect() = connectNow()

    /** The PC's queued command from a reply: carried out on the main thread as Prism's own controls do. Any thread. */
    internal fun onCommand(command: String, arg: Long) {
        postMain { runCatching { handleCommand(command, arg) } }
    }

    private fun handleCommand(cmd: String, arg: Long) {
        val pc = c.player
        AudioDiagnostics.log("bridge", "the PC asked for $cmd ($arg)")
        when (cmd) {
            PcStreamWire.CMD_TOGGLE -> pc.togglePlay()
            PcStreamWire.CMD_PLAY -> if (!pc.isPlaying.value) pc.togglePlay()
            PcStreamWire.CMD_PAUSE -> if (pc.isPlaying.value) pc.togglePlay()
            PcStreamWire.CMD_NEXT -> pc.next()
            PcStreamWire.CMD_PREVIOUS -> pc.previous()
            PcStreamWire.CMD_SHUFFLE -> pc.toggleShuffle()
            PcStreamWire.CMD_REPEAT -> pc.cycleRepeat()
            PcStreamWire.CMD_SEEK_TO, PcStreamWire.CMD_SEEK_BY -> {
                val p = player ?: return
                if (pc.currentSong.value?.isLive == true || !p.isCurrentMediaItemSeekable) return
                val to = if (cmd == PcStreamWire.CMD_SEEK_TO) arg else p.currentPosition + arg
                val end = p.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET } ?: Long.MAX_VALUE
                pc.seekTo(to.coerceIn(0, (end - 1).coerceAtLeast(0)))
            }
            PcStreamWire.CMD_LIKE -> pc.currentSong.value?.let { c.library.setLiked(it, arg != 0L) }
            PcStreamWire.CMD_NOT_FOR_ME -> pc.currentSong.value?.let { s ->
                val on = arg != 0L
                c.library.setDisliked(s, on)
                if (on && pc.hasNext.value) pc.next()
            }
            PcStreamWire.CMD_PLAY_QUEUED -> pc.skipTo(arg.toInt())

            // A newer PC's button: nothing here.
        }
    }

    /** Sends what the phone plays to the PC (title, position, buttons' state). Main thread. */
    private fun publishNowPlaying() {
        val p = player ?: return
        val s = activeSession ?: return
        val pc = c.player
        val song = pc.currentSong.value
        val duration = p.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET && it > 0 && song?.isLive != true }
            ?: (song?.durationSec?.toLong()?.times(1_000) ?: 0L)
        s.notify(
            PcStreamWire.Request(
                op = PcStreamWire.OP_NOW_PLAYING,
                title = song?.title.orEmpty(),
                artist = song?.artists?.joinToString(", ") { it.name }.orEmpty(),
                album = song?.album?.title.orEmpty(),
                durationMs = duration,
                positionMs = p.currentPosition.coerceAtLeast(0),
                playing = pc.isPlaying.value,
                shuffle = pc.shuffle.value,
                repeatMode = when (pc.repeatMode.value) {
                    Player.REPEAT_MODE_ALL -> 1
                    Player.REPEAT_MODE_ONE -> 2
                    else -> 0
                },
                hasNext = pc.hasNext.value,
                hasPrevious = pc.hasPrevious.value,
                liked = song != null && song.id in c.library.likedIds.value,
                disliked = song != null && c.library.isDisliked(song.id),
                songId = song?.id.orEmpty(),
                deviceName = phoneName(),
                upNext = run {
                    val q = pc.queue.value
                    pc.upNext.value.take(15).mapNotNull { idx ->
                        val e = q.getOrNull(idx) ?: return@mapNotNull null
                        PcStreamWire.QueueItem(
                            index = e.index, songId = e.song.id, title = e.song.title,
                            artist = e.song.artists.joinToString(", ") { it.name },
                            durationMs = e.song.durationSec.toLong() * 1_000L,
                        )
                    }
                },
            ),
        )
    }

    private fun phoneName(): String =
        runCatching { android.provider.Settings.Global.getString(app.contentResolver, android.provider.Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL

    /** Opens a stream on the connected PC, or null when no session is up. Playback thread. */
    internal fun openStream(sampleRate: Int, channels: Int, bits: Int, thresholdMs: Int, gain: Float): PcStreamHandle? =
        activeSession?.openStream(sampleRate, channels, bits, thresholdMs, gain, if (onUsb) 0 else opusKbps)

    /** Recomputes the stats line from the active session's streams. Any thread. */
    internal fun refreshStats(session: PcSession) {
        if (activeSession !== session) return
        val all = session.handles()
        val main = all.lastOrNull { it.pcState == PcStreamWire.STATE_PLAYING } ?: all.lastOrNull() ?: return
        val buffered = ((main.pcReceived - main.pcPlayed).coerceAtLeast(0) * 1000L / main.rate.coerceAtLeast(1))
        val next = Stats(
            streams = all.size,
            sampleRate = main.rate,
            channels = 2,
            bufferedMs = buffered,
            underruns = all.sumOf { it.pcUnderruns },
            codec = main.codec,
            kbps = main.kbps,
        )
        if (_stats.value != next) _stats.value = next
    }

    private companion object {
        const val FIND_MS = 15_000L
        const val USB_WATCH_MS = 2_000L
        const val USB_PROBE_MS = 400
        const val NOW_PLAYING_EVERY_MS = 5_000L
        const val BT_PREFIX = "bt:"
        const val TRANSPORT_NETWORK = "network"
        const val TRANSPORT_USB = "usb"
        const val TRANSPORT_BLUETOOTH = "bluetooth"
        val RETRY_MS = longArrayOf(1_000L, 2_000L, 5_000L, 10_000L, 15_000L, 30_000L, 60_000L, 120_000L)
    }

    /** One request on the wire, waiting for its answer. */
    private class Outgoing(val bytes: ByteArray, val future: CompletableFuture<ByteArray>)

    /** How a session's requests and answers travel: the sync link, USB (through it) or Bluetooth RFCOMM. */
    internal interface PcExchange {
        suspend fun exchange(request: ByteArray): ByteArray
        fun close() {}
    }

    private class SyncPcExchange(private val conv: SyncConversation) : PcExchange {
        override suspend fun exchange(request: ByteArray): ByteArray = conv.exchange(request)
    }

    /** A secure Bluetooth Classic RFCOMM socket carrying length-prefixed [PcStreamWire] frames. */
    private class RfcommPcExchange(private val socket: BluetoothSocket) : PcExchange {
        private val input = socket.inputStream
        private val output = socket.outputStream
        private val ioLock = Any()
        override suspend fun exchange(request: ByteArray): ByteArray = withContext(Dispatchers.IO) {
            synchronized(ioLock) {
                PcStreamWire.writeFrame(output, request)
                PcStreamWire.readFrame(input) ?: throw IOException("the PC closed the connection")
            }
        }
        override fun close() { runCatching { socket.close() } }
    }

    /**
     * One open sync session to a paired computer. Requests are sent one at a time on the session's own coroutine; the
     * playback threads enqueue requests and wait for their answers (so audio is naturally paced by the link).
     */
    internal class PcSession(private val link: PcExchange, val bridge: PcAudioBridge) {
        private val queue = LinkedBlockingDeque<Outgoing>()
        private val streams = java.util.concurrent.ConcurrentHashMap<Int, PcStreamHandle>()
        private val nextStreamId = AtomicInteger(1)
        @Volatile var alive = true
            private set

        suspend fun run() {
            var lastSent = System.nanoTime()
            try {
                while (alive) {
                    val out = queue.poll(100, TimeUnit.MILLISECONDS)
                    if (out == null) {
                        // Keep the session (and its paused stream) alive through the desktop's idle timeout, and pick up
                        // any command the PC queued while the phone was paused.
                        if (System.nanoTime() - lastSent > PING_NS) {
                            try {
                                val raw = link.exchange(PcStreamWire.encodeRequest(PcStreamWire.Request(op = PcStreamWire.OP_PING)))
                                lastSent = System.nanoTime()
                                handleCommandIn(raw)
                            } catch (e: Throwable) {
                                alive = false
                                failAll(e)
                                throw e
                            }
                        }
                        continue
                    }
                    if (!alive) {
                        out.future.completeExceptionally(IOException("connection closed"))
                        break
                    }
                    try {
                        val raw = link.exchange(out.bytes)
                        lastSent = System.nanoTime()
                        handleCommandIn(raw)
                        out.future.complete(raw)
                    } catch (e: Throwable) {
                        alive = false
                        out.future.completeExceptionally(IOException(e.message ?: "connection lost"))
                        failAll(e)
                        throw e
                    }
                }
            } finally {
                alive = false
                failAll(IOException("connection closed"))
            }
        }

        private fun handleCommandIn(raw: ByteArray) {
            val reply = runCatching { PcStreamWire.decodeReply(raw).first }.getOrNull() ?: return
            reply.command?.let { bridge.onCommand(it, reply.commandArg) }
        }

        fun request(req: PcStreamWire.Request, tail: ByteArray? = null, timeoutMs: Long = 5_000): PcStreamWire.Reply {
            if (!alive) throw IOException("the connection to the PC is closed")
            val out = Outgoing(PcStreamWire.encodeRequest(req, tail), CompletableFuture())
            queue.offerLast(out)
            return try {
                val raw = out.future.get(timeoutMs, TimeUnit.MILLISECONDS)
                val (reply, _) = PcStreamWire.decodeReply(raw)
                if (!reply.ok) throw IOException(reply.error ?: "the PC refused")
                reply
            } catch (e: TimeoutException) {
                out.future.cancel(true)
                throw IOException("the PC didn't answer")
            } catch (e: ExecutionException) {
                throw (e.cause as? IOException) ?: IOException(e.cause?.message ?: "connection lost")
            }
        }

        /** Sends a notification (now playing) without blocking; its answer is read for commands by [run]. */
        fun notify(req: PcStreamWire.Request) {
            if (!alive) return
            val out = Outgoing(PcStreamWire.encodeRequest(req), CompletableFuture())
            out.future.whenComplete { _, _ -> }
            queue.offerLast(out)
        }

        fun openStream(sourceRate: Int, channels: Int, bits: Int, thresholdMs: Int, gain: Float, opusKbps: Int): PcStreamHandle? {
            if (!alive) return null
            val id = nextStreamId.getAndIncrement()
            val encoder = if (opusKbps > 0 && channels in 1..2) {
                runCatching { PcOpusEncoder(sourceRate, channels, opusKbps) }.getOrNull()
            } else null
            val codec = if (encoder != null) PcStreamWire.CODEC_OPUS else PcStreamWire.CODEC_PCM
            val wireRate = encoder?.wireRate ?: sourceRate
            val reply = runCatching {
                request(
                    PcStreamWire.Request(
                        op = PcStreamWire.OP_OPEN, streamId = id, sampleRate = wireRate, channels = channels,
                        bits = bits, startThresholdMs = thresholdMs, gain = gain, codec = codec,
                        preSkip = encoder?.preSkip ?: 0, kbps = if (encoder != null) opusKbps else 0,
                    ),
                )
            }.getOrNull()
            if (reply == null) {
                encoder?.release()
                return null
            }
            val handle = PcStreamHandle(id, sourceRate, wireRate, codec, if (encoder != null) opusKbps else 0, encoder, reply, this)
            streams[id] = handle
            return handle
        }

        fun handles(): List<PcStreamHandle> = streams.values.toList()

        fun removeStream(id: Int) {
            streams.remove(id)?.encoder?.release()
        }

        fun close() {
            alive = false
            failAll(IOException("connection closed"))
            queue.clear()
            streams.values.forEach { it.encoder?.release(); it.markDead() }
            streams.clear()
            runCatching { link.close() }
        }

        private fun failAll(e: Throwable) {
            val list = ArrayList<Outgoing>()
            queue.drainTo(list)
            val cause = if (e is kotlinx.coroutines.CancellationException) IOException("connection closed") else e
            list.forEach { it.future.completeExceptionally(IOException(cause.message ?: "connection lost")) }
        }

        private companion object {
            const val PING_NS = 1_000_000_000L
        }
    }

    /**
     * One stream opened on the desktop: its id, format and last reported state. The playback threads push stereo
     * 16-bit PCM chunks (encoded to Opus here when the low-bitrate mode is on) and read how much the PC has played;
     * [room] keeps at most [MAX_AHEAD_MS] ahead.
     */
    internal class PcStreamHandle(
        val id: Int,
        /** The player's own rate (what Media3 asks the position in). */
        val rate: Int,
        val wireRate: Int,
        val codec: Int,
        val kbps: Int,
        internal val encoder: PcOpusEncoder?,
        initial: PcStreamWire.Reply,
        private val session: PcSession,
    ) {
        val lock = Any()
        @Volatile var dead = false
        @Volatile var closed = false
        var acceptedFrames = 0L
        @Volatile var pcPlayed = 0L
        @Volatile var pcReceived = 0L
        @Volatile var pcState = initial.state
        @Volatile var pcUnderruns = initial.underruns
        @Volatile var statusAt = 0L

        private val maxAheadFrames = rate.toLong() * MAX_AHEAD_MS / 1000L

        private fun toSource(frames: Long): Long =
            if (wireRate == rate) frames else (frames * rate + wireRate / 2) / wireRate

        private fun update(reply: PcStreamWire.Reply) {
            synchronized(lock) {
                pcPlayed = toSource(reply.played)
                pcReceived = toSource(reply.received)
                pcState = reply.state
                pcUnderruns = reply.underruns
                statusAt = System.nanoTime()
            }
        }

        fun room(): Int = synchronized(lock) {
            if (dead || closed) 0
            else (maxAheadFrames - (acceptedFrames - pcPlayed)).coerceIn(0L, maxAheadFrames).toInt()
        }

        /** Sends [frames] stereo 16-bit little-endian PCM frames; true when the PC took them. */
        fun push(frames: Int, pcm: ByteArray): Boolean {
            if (dead || closed || frames <= 0) return false
            return try {
                if (codec == PcStreamWire.CODEC_OPUS && encoder != null) {
                    val msg = encoder.encode(pcm, frames, last = false)
                    if (msg != null && msg.frames >= 0) sendOpus(msg)
                    synchronized(lock) { acceptedFrames += frames }
                } else {
                    val firstFrame = synchronized(lock) { acceptedFrames }
                    val reply = session.request(
                        PcStreamWire.Request(op = PcStreamWire.OP_AUDIO, streamId = id, firstFrame = firstFrame, frames = frames),
                        pcm, timeoutMs = 5_000,
                    )
                    synchronized(lock) { acceptedFrames = firstFrame + frames }
                    update(reply)
                }
                session.bridge.refreshStats(session)
                true
            } catch (e: Exception) {
                markDead()
                false
            }
        }

        private fun sendOpus(msg: PcOpusEncoder.Message) {
            val payload = PcStreamWire.encodeOpusPackets(msg.packets)
            val reply = session.request(
                PcStreamWire.Request(
                    op = PcStreamWire.OP_AUDIO, streamId = id, firstFrame = msg.firstFrame, frames = msg.frames,
                ),
                payload, timeoutMs = 5_000,
            )
            update(reply)
        }

        /** End of stream: flush the Opus encoder's remaining audio, then tell the PC to drain. */
        fun drain() {
            if (dead || closed) return
            runCatching {
                if (codec == PcStreamWire.CODEC_OPUS && encoder != null) {
                    val msg = encoder.encodeSamples(ShortArray(0), 0, last = true)
                    if (msg != null) sendOpus(msg)
                }
                val reply = session.request(PcStreamWire.Request(op = PcStreamWire.OP_DRAIN, streamId = id), timeoutMs = 3_000)
                update(reply)
                session.bridge.refreshStats(session)
            }.onFailure { markDead() }
        }

        /** Asks the PC for fresh played/received counters (when the send buffer is full and no audio flows). */
        fun refreshStatus() {
            if (dead || closed) return
            val now = System.nanoTime()
            synchronized(lock) {
                if (now - lastRefreshAt < REFRESH_EVERY_NS) return
                lastRefreshAt = now
            }
            runCatching {
                val reply = session.request(PcStreamWire.Request(op = PcStreamWire.OP_STATUS, streamId = id), timeoutMs = 1_500)
                update(reply)
                session.bridge.refreshStats(session)
            }.onFailure { markDead() }
        }

        private var lastRefreshAt = 0L

        fun control(op: String, value: Float = 0f) {
            if (dead || closed) return
            runCatching {
                val reply = session.request(PcStreamWire.Request(op = op, streamId = id, value = value), timeoutMs = 3_000)
                update(reply)
                session.bridge.refreshStats(session)
            }.onFailure { if (op == PcStreamWire.OP_CLOSE) dead = true }
        }

        fun closeStream() {
            if (closed) return
            closed = true
            encoder?.release()
            if (dead) return
            runCatching {
                session.request(PcStreamWire.Request(op = PcStreamWire.OP_CLOSE, streamId = id), timeoutMs = 1_500)
            }
            session.removeStream(id)
        }

        fun markDead() {
            dead = true
        }

        private companion object {
            const val MAX_AHEAD_MS = 2_000L
            const val REFRESH_EVERY_NS = 20_000_000L
        }
    }
}
