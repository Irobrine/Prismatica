package com.prism.music.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.prism.music.AppContainer
import com.prism.music.playback.AudioDiagnostics
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * The PC audio bridge (Settings → Speakers, TVs & browser → Play on a PC; docs/pc-bridge.md): keeps the connection to
 * the PC picked while it's on, routes the players' sound to it while connected ([routing], read by
 * [BridgeOutputProvider] and [BridgeEffectsProcessor]), and pauses when the PC goes, playing on when it's back unless
 * the listener paused or played meanwhile ([BridgeResume]).
 *
 * The phone stays in charge of everything; the PC only plays what it's sent. The playback service [attach]es its player
 * while it runs; with no player attached the connection isn't kept.
 */
class PcBridge(private val app: Context, private val c: AppContainer) {
    /** The service's side: what a switch between the phone and the PC needs from it. Main thread. */
    interface Hooks {
        /** Before the players' outputs are rebuilt: a blend in progress ends (its tail can't move mid-way). */
        fun beforeSwitch()
        /** After [routing] changed. */
        fun routingChanged()
    }

    val link = BridgeLink(phoneName(), appVersion()) { AudioDiagnostics.log("bridge", it) }

    /** The PC's lyrics engine, over the cable (docs/pc-bridge.md, "Lyrics enhancement on the PC"). */
    val enhance = PcEnhance(link)

    /** The low bitrate mode's rate in kbit/s (Opus), 0 for lossless; read when an output is made. */
    @Volatile var opusKbps = 0
        private set

    /** The players' sound goes to the PC (outputs made from now on are the PC's). */
    @Volatile var routing = false
        private set

    // ---- Render mode (docs/pc-library-sync.md, "Render streams")

    /** What the connected PC holds of the library (the sync keeps it); null: none known, no render streams by default. */
    @Volatile var inventory: PcInventory? = null

    /** Render mode as set: null follows the default (on while [inventory] is there). Off: today's streams. */
    @Volatile var renderMode: Boolean? = null

    /** The live effects for render streams (RSTREAM_OPEN, then FX now as they change); the playback service sets it. */
    @Volatile var renderFx: (() -> List<BridgeLibraryProtocol.Fx>)? = null

    /**
     * New outputs open render streams: the kill switch, a PC that speaks them ([BridgeLink.pcLibrary]), render mode on,
     * and lossless (a weak link's Opus stays as it is: inline parts would go as FLAC).
     */
    val renderNow: Boolean
        get() = RENDER_STREAMS && link.pcLibrary && renderable(inventory) && (opusKbps == 0 || link.onWire)

    /** Forms the PC said it can't copy after all (RSTREAM_MISS), with the session they were said in. */
    private val missing = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * May a render stream copy [formId] from the PC's copy now: it's held, not missed this session, and with Sing on
     * ([sing]) the PC has its stems and the backing is the song's own ([singOwnBacking]: a generated or the listener's
     * instrumental is only on the phone). The playback threads.
     */
    fun mayCopy(formId: String, sing: Boolean, singOwnBacking: Boolean = false): Boolean {
        if (formId.isEmpty() || singOwnBacking) return false
        val inv = inventory ?: return false
        if (missing[formId] == link.sessionSerial) return false
        return inv.hasForm(formId) && (!sing || inv.stems(formId))
    }

    /** RSTREAM_MISS: the form isn't copied again this session, and the player moves (a new stream sends it inline). */
    private fun missed(m: BridgeLibraryProtocol.RstreamMiss, scope: CoroutineScope) {
        missing[m.formId] = link.sessionSerial
        runCatching { inventory?.markMissing(m.formId) }
        // Once per stream: the seek makes new outputs for both players.
        if (!BridgeAudioOutput.renderStreams.remove(m.streamId)) return
        AudioDiagnostics.log("bridge", "the PC can't copy ${m.formId} (${m.reason}): inline from here")
        link.remoteLog("render stream ${m.streamId}: ${m.formId} missed (${m.reason}), reopening inline")
        scope.launch {
            val p = player ?: return@launch
            if (routing) switchOutputs(p)
        }
    }

    /** The playback service's scope, while attached (for [reopen]). */
    @Volatile private var scope: CoroutineScope? = null

    /**
     * The players' outputs are made again where they are ([why] for the logs): a render stream that can't go on as one
     * (Media3's silence skipper came on for an episode) is replaced, and the new output picks its path afresh. Any thread.
     */
    fun reopen(why: String) {
        val s = scope ?: return
        s.launch {
            val p = player ?: return@launch
            if (!routing) return@launch
            AudioDiagnostics.log("bridge", "outputs made again: $why")
            link.remoteLog("outputs made again: $why")
            switchOutputs(p)
        }
    }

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
        // The song's length is known once it's ready (a song just changed often isn't yet).
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) publishNowPlaying()
        }
        // A seek moves the PC's progress line: it's told the new place. And every jump goes into the PC's log while playing
        // there, with why: what's needed when a part of a song goes missing.
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) publishNowPlaying()
            if (routing) link.remoteLog("jump (${discontinuityName(reason)}): item ${oldPosition.mediaItemIndex} at ${oldPosition.positionMs} ms → item ${newPosition.mediaItemIndex} at ${newPosition.positionMs} ms")
        }
        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
            if (routing) link.remoteLog("song ${mediaItem?.mediaId} (${transitionName(reason)})")
        }
        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            if (routing || link.ready.value) link.remoteLog("player error ${error.errorCodeName}: ${error.message} (${error.cause?.javaClass?.simpleName})")
        }
    }

    /** The playback service's player, from its start ([scope]: its main-thread scope). */
    fun attach(player: ExoPlayer, hooks: Hooks, scope: CoroutineScope) {
        this.player = player
        this.hooks = hooks
        this.scope = scope
        player.addListener(listener)
        // Prismatica Bridge's buttons: carried out on the main thread as Prismatica's own buttons do.
        link.onCommand = { cmd, arg, uid -> scope.launch { command(cmd, arg, uid) } }
        // The PC's queue list scrolled to songs it hasn't got: those, from the queue as it is now.
        link.onQueueRequest = { _, first, count -> scope.launch { sendQueueItems(first, count) } }
        link.onMoveQueued = { index, uid, toIndex, toUid -> scope.launch { moveQueued(index, uid, toIndex, toUid) } }
        // Lists, search and lyrics on the PC (BridgeLists).
        val lists = BridgeLists(c, link, scope).also { this.lists = it; it.start() }
        link.onListMessage = { type, payload ->
            scope.launch {
                when (type) {
                    BridgeProtocol.LIST_REQUEST -> lists.request(payload)
                    BridgeProtocol.SEARCH -> lists.search(payload)
                    BridgeProtocol.OPEN -> lists.open(payload)
                    BridgeProtocol.SONG_ACTION -> lists.songAction(payload)
                    BridgeProtocol.SONG_ACTIONS -> lists.songActions(payload)
                    // The PC's Pause, Resume and Cancel for the enhancement queue (Cancel stops the job running too).
                    BridgeProtocol.ENHANCE_CONTROL -> if (payload.hasRemaining()) when (payload.get().toInt()) {
                        BridgeProtocol.CONTROL_PAUSE -> c.enhance.pause()
                        BridgeProtocol.CONTROL_RESUME -> c.enhance.resume()
                        BridgeProtocol.CONTROL_CANCEL -> { lists.cancelSync(); c.enhance.cancelAll() }
                    }
                    BridgeProtocol.LYRICS_SOURCES_REQUEST -> lists.lyricsSourcesRequest(payload)
                    BridgeProtocol.LYRICS_SOURCE -> lists.lyricsSource(payload)
                    BridgeProtocol.LYRICS_REQUEST -> lists.lyricsRequest(payload)
                    BridgeProtocol.COMMAND -> lists.play(payload)
                }
            }
        }
        // Render streams: a form the PC can't copy after all.
        link.on(BridgeLibraryProtocol.RSTREAM_MISS) { p -> missed(BridgeLibraryProtocol.readRstreamMiss(p), scope) }
        // The PC started playing a stream (after a skip, a seek, buffering): its clock starts from the place now.
        link.onStreamPlaying = { scope.launch { publishNowPlaying(); lists.streamStarted() } }
        // A queued song the PC's song menu acts on: by its uid (and index), as COMMAND 10 finds it.
        lists.queueSong = { index, uid -> c.player.queue.value.let { q -> (q.firstOrNull { it.index == index && it.uid == uid } ?: q.firstOrNull { it.uid == uid })?.song } }
        val pc = c.player
        jobs = listOf(
            // What's playing, on the PC (and its buttons' state): whenever any of it changes.
            scope.launch {
                kotlinx.coroutines.flow.combine(pc.currentSong, pc.isPlaying, pc.shuffle, pc.repeatMode, pc.hasNext) { _, _, _, _, _ -> }
                    .collect { publishNowPlaying() }
            },
            // The queue, as Up next shows it, on the PC (text only): at most every 300 ms.
            scope.launch {
                @OptIn(kotlinx.coroutines.FlowPreview::class)
                kotlinx.coroutines.flow.combine(pc.queue, pc.played, pc.upNext, pc.currentIndex) { q, played, next, cur -> QueueView.of(q, played, cur, next) }
                    .debounce(QUEUE_DEBOUNCE_MS)
                    .collect { publishQueue(it) }
            },
            // The song's lyrics follow it while the PC shows them, and so does the listener's lyric shift.
            scope.launch { pc.currentSong.collect { lists.songChanged(); lists.coverSongChanged() } },
            // Its like, Not for me, Sing and lyric offset, shown on the PC: whenever one changes.
            scope.launch {
                kotlinx.coroutines.flow.merge(c.library.likedIds, c.library.dislikedIds, c.sing.on, c.sing.level, c.sing.semitones, pc.lyricOffset)
                    .collect { publishNowPlaying() }
            },
            // A new connection: the cover of the song playing again.
            scope.launch { link.ready.collect { if (it) lists.connected() } },
            // What the phone's enhancement queue is doing, for the PC's window (ENHANCE_STATUS): the song, the step, how
            // far, and where a batch is. Again to a new connection.
            scope.launch {
                @OptIn(kotlinx.coroutines.FlowPreview::class)
                kotlinx.coroutines.flow.combine(
                    c.enhance.tasks, c.enhance.stage, c.enhance.note,
                    kotlinx.coroutines.flow.combine(c.enhance.paused, c.enhance.waitingForPc) { p, w -> p || w }, link.ready,
                ) { tasks, stage, note, paused, ready ->
                    if (ready) enhanceStatus(tasks, stage, note, paused) else null
                }.sample(ENHANCE_STATUS_EVERY_MS).distinctUntilChanged { a, b -> a?.contentEquals(b) ?: (b == null) }.collect { m ->
                    if (m != null) link.sendQueueItems(listOf(m))
                }
            },
            scope.launch { pc.lyricShift.collect { lists.shiftChanged() } },
            // And every 10 s while playing on the PC, so its clock never drifts from what's heard.
            scope.launch {
                combine(link.ready, pc.isPlaying) { ready, playing -> ready && playing }
                    .distinctUntilChanged()
                    .collectLatest { active ->
                        if (active) {
                            while (true) {
                                delay(NOW_PLAYING_EVERY_MS)
                                if (routing && pc.isPlaying.value) publishNowPlaying()
                            }
                        }
                    }
            },
            scope.launch {
                c.settings.flow.map { it.sound.pcBridge }.distinctUntilChanged().collect {
                    // A new quality applies from the next output (a seek, a skip, the next song in another format).
                    opusKbps = it.kbps
                    wanted = it.on && it.address.isNotBlank()
                    apply(it.on, it.address, it.name)
                    reconcile()
                }
            },
            scope.launch { link.ready.collect { reconcile() } },
            // And every few seconds while connected: whatever was missed (a change of the link seen out of order), the
            // sound goes where the link says. Only a comparison of two flags when nothing's wrong.
            scope.launch {
                link.ready.collectLatest { ready ->
                    if (ready) {
                        while (true) {
                            delay(RECONCILE_EVERY_MS)
                            reconcile()
                        }
                    }
                }
            },
            scope.launch {
                link.state.collect { s ->
                    // The PC said goodbye for good (Disconnect on the PC, another phone took it): no resume to wait for.
                    if (s is BridgeLink.State.Ended) resume.cancel()
                }
            },
        )
    }

    fun detach() {
        link.onCommand = null
        link.onQueueRequest = null
        link.onMoveQueued = null
        link.onListMessage = null
        lists?.stop()
        lists = null
        link.onStreamPlaying = null
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        player?.removeListener(listener)
        link.stop(BridgeProtocol.BYE_SHUTDOWN)
        wire?.stop()
        wire = null
        doorbell?.stop()
        doorbell = null
        setRouting(false)
        resume.cancel()
        player = null
        hooks = null
        scope = null
    }

    private var lists: BridgeLists? = null

    /** Listening for the PC's Reconnect while the bridge is on. */
    private var doorbell: Doorbell? = null

    /** The bridge is on with a PC picked (the setting). */
    private var wanted = false

    /**
     * The sound goes to the PC exactly while the link is up and the bridge is wanted: whichever is out of step is put
     * right (level, not edge: a missed change of the link can't leave the phone playing on its own while connected).
     */
    private fun reconcile() {
        val ready = link.ready.value
        if (ready && wanted && !routing) connected()
        else if (!ready && routing) lost()
    }

    private fun apply(on: Boolean, address: String, name: String) {
        if (!on || address.isBlank()) {
            // Turned off (or the phone's own output picked): the music comes back to the phone and carries on, as it
            // was; nothing waits for the PC. Moved before the link goes, so its going isn't taken for a loss.
            resume.cancel()
            leave()
            link.stop()
            picked = null
            wire?.stop()
            wire = null
            doorbell?.stop()
            doorbell = null
            return
        }
        picked = address to name.ifBlank { address }
        // The cable when it's there (and answers), else Bluetooth; the watcher moves it as the cable comes and goes.
        if (!link.onWire) link.start(BluetoothPc(address, name.ifBlank { address }))
        if (wire == null) wire = WireWatch()
        if (doorbell?.address != address) {
            doorbell?.stop()
            doorbell = Doorbell(address)
        }
    }

    /** Back to the phone on purpose: no pause, no resume. */
    private fun leave() {
        val p = player ?: return
        if (!routing) return
        AudioDiagnostics.log("bridge", "back to the phone")
        link.remoteLog("back to the phone (turned off there)")
        setRouting(false)
        switchOutputs(p)
    }

    /** Tells the PC what's playing now (docs/pc-bridge.md, NOW_PLAYING). Main thread. */
    /** When the enhancement queue last went from idle to busy: a batch's count starts there. */
    private var enhanceRunSince = 0L

    /**
     * ENHANCE_STATUS: the song being worked on and the step, how far (or -1 unknown), the run's songs done and in all,
     * and what's being got ready before jobs are queued. Idle: no song, no step.
     */
    private fun enhanceStatus(
        tasks: List<com.prism.music.data.enhance.EnhanceTask>,
        stage: String,
        note: String?,
        paused: Boolean,
    ): ByteArray {
        val live = tasks.filter { it.state == "queued" || it.state == "running" }
        if (live.isEmpty()) enhanceRunSince = 0L
        else if (enhanceRunSince == 0L) enhanceRunSince = live.minOf { it.createdAt }
        val running = tasks.firstOrNull { it.state == "running" }
        val done = if (enhanceRunSince == 0L) 0 else tasks.count { it.createdAt >= enhanceRunSince && it.state !in setOf("queued", "running", "interrupted") }
        val kind = when (running?.kind) {
            com.prism.music.data.enhance.EnhanceKind.LYRICS -> 1
            com.prism.music.data.enhance.EnhanceKind.VOCALS -> 2
            com.prism.music.data.enhance.EnhanceKind.INSTRUMENTAL -> 3
            else -> 0
        }
        val song = running?.song?.let { s -> if (s.artists.isEmpty()) s.title else "${s.title} — ${s.artistText}" }.orEmpty()
        return MessageWriter(256).begin(BridgeProtocol.ENHANCE_STATUS)
            .str(song).u8(kind).str(if (running != null) stage else "")
            .f32(running?.progress ?: -1f)
            .u16(done.coerceAtMost(0xFFFF)).u16((done + live.size).coerceAtMost(0xFFFF))
            .str(note.orEmpty())
            // Paused (added later): what's queued waits.
            .u8(if (paused && live.isNotEmpty()) 1 else 0)
            .finish().toArray()
    }

    private fun publishNowPlaying() {
        val p = player ?: return
        val pc = c.player
        val song = pc.currentSong.value
        val flags = (if (pc.isPlaying.value) 1 else 0) or (if (pc.shuffle.value) 2 else 0) or
            (if (pc.hasNext.value) 4 else 0) or (if (song != null) 8 else 0)
        val repeat = when (pc.repeatMode.value) { Player.REPEAT_MODE_ALL -> 1; Player.REPEAT_MODE_ONE -> 2; else -> 0 }
        val duration = p.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET && song?.isLive != true } ?: 0L
        val sing = c.sing
        val more = (if (song != null && song.id in c.library.likedIds.value) 1 else 0) or
            (if (song != null && c.library.isDisliked(song.id)) 2 else 0) or
            (if (sing.on.value) 4 else 0) or
            (if (song != null && sing.canSing(song) && sing.engineReady()) 8 else 0)
        link.setNowPlaying(
            song?.title.orEmpty(), song?.let { it.artistText }.orEmpty(), song?.album?.title.orEmpty(),
            flags, repeat, duration, p.currentPosition.coerceAtLeast(0), song?.id.orEmpty(),
            more, kotlin.math.round(sing.level.value * 100).toInt(), sing.semitones.value, pc.lyricOffset.value,
        )
    }

    /** The queue as last sent to the PC, and its version (changes when the list itself does). Main thread. */
    private var queueSent: QueueView? = null
    private var queueVersion = 0L

    private fun publishQueue(view: QueueView) {
        val was = queueSent
        val changed = was == null || was.uids != view.uids
        if (changed) queueVersion = (queueVersion + 1) and 0xFFFF_FFFFL
        queueSent = view
        val info = MessageWriter(32).begin(BridgeProtocol.QUEUE).u32(queueVersion.toInt()).u32(view.entries.size)
            .u32(if (view.current < 0) -1 else view.current).finish().toArray()
        // The songs around the one playing go with a change; a queue that only moved on needs just its place.
        val window = if (!changed) null else {
            // The songs around the one playing first (what the PC's list shows at once), then the rest of the window.
            val cur = maxOf(view.current, 0)
            val first = itemMessages(view, (cur - 5).coerceAtLeast(0), minOf(BridgeProtocol.QUEUE_ITEMS_MAX, view.entries.size - (cur - 5).coerceAtLeast(0)))
            val firstFrom = (cur - 5).coerceAtLeast(0)
            val firstTo = firstFrom + minOf(BridgeProtocol.QUEUE_ITEMS_MAX, view.entries.size - firstFrom)
            val from = (cur - QUEUE_BEFORE).coerceAtLeast(0)
            val to = (cur + QUEUE_AFTER).coerceAtMost(view.entries.size)
            first + itemMessages(view, firstTo, (to - firstTo).coerceAtLeast(0)) + itemMessages(view, from, (firstFrom - from).coerceAtLeast(0))
        }
        link.setQueue(info, window)
    }

    private fun sendQueueItems(first: Int, count: Int) {
        val view = queueSent ?: return
        if (first >= view.entries.size) return
        link.sendQueueItems(itemMessages(view, first, minOf(count, view.entries.size - first)))
    }

    /** QUEUE_ITEMS for positions [first] .. [first] + [count] - 1, at most QUEUE_ITEMS_MAX each. */
    private fun itemMessages(view: QueueView, first: Int, count: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var at = first
        val end = first + count
        while (at < end) {
            val n = minOf(BridgeProtocol.QUEUE_ITEMS_MAX, end - at)
            val m = MessageWriter(n * 160).begin(BridgeProtocol.QUEUE_ITEMS).u32(queueVersion.toInt()).u32(at).u16(n)
            for (i in at until at + n) {
                val e = view.entries[i]
                m.str(e.uid).u32(e.index).str(e.song.title.take(MAX_TEXT)).str(e.song.artistText.take(MAX_TEXT))
                    .u32((e.song.durationSec.coerceAtLeast(0) * 1000L).coerceAtMost(0xFFFF_FFFFL).toInt())
            }
            out += m.finish().toArray()
            at += n
        }
        return out
    }

    /**
     * A song moved in the PC's queue, beside another: as a drag in Up next moves it (in the list, or shuffled, in the play
     * order only), to the other song's place, the songs between moving along. Only songs still to come move. Main thread.
     */
    private fun moveQueued(index: Int, uid: String, toIndex: Int, toUid: String) {
        val pc = c.player
        val q = pc.queue.value
        val song = q.firstOrNull { it.index == index && it.uid == uid } ?: q.firstOrNull { it.uid == uid } ?: return
        val target = q.firstOrNull { it.index == toIndex && it.uid == toUid } ?: q.firstOrNull { it.uid == toUid } ?: return
        if (song.index == target.index) return
        val next = pc.upNext.value
        val from = next.indexOf(song.index)
        val to = next.indexOf(target.index)
        if (from < 0 || to < 0) return
        AudioDiagnostics.log("bridge", "the PC moved ${song.uid} beside ${target.uid}")
        if (!pc.shuffle.value) pc.move(song.index, target.index)
        else pc.moveInPlayOrder(song.index, target.index, after = to > from)
    }

    /** A press of one of Prismatica Bridge's buttons. Main thread. */
    private fun command(cmd: Int, arg: Long, uid: String?) {
        val pc = c.player
        AudioDiagnostics.log("bridge", "the PC asked for $cmd ($arg)")
        when (cmd) {
            BridgeProtocol.CMD_TOGGLE -> pc.togglePlay()
            BridgeProtocol.CMD_PLAY -> if (!pc.isPlaying.value) pc.togglePlay()
            BridgeProtocol.CMD_PAUSE -> if (pc.isPlaying.value) pc.togglePlay()
            BridgeProtocol.CMD_NEXT -> pc.next()
            BridgeProtocol.CMD_PREVIOUS -> pc.previous()
            BridgeProtocol.CMD_SHUFFLE -> pc.toggleShuffle()
            BridgeProtocol.CMD_REPEAT -> pc.cycleRepeat()
            // The PC's timeline and its arrow keys. A live stream has no place to go to.
            BridgeProtocol.CMD_SEEK_TO, BridgeProtocol.CMD_SEEK_BY -> {
                val p = player ?: return
                if (pc.currentSong.value?.isLive == true || !p.isCurrentMediaItemSeekable) return
                val to = if (cmd == BridgeProtocol.CMD_SEEK_TO) arg else p.currentPosition + arg
                val end = p.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET } ?: Long.MAX_VALUE
                pc.seekTo(to.coerceIn(0, (end - 1).coerceAtLeast(0)))
            }
            // A song picked in the PC's queue: the one with that uid (at that index if it's still there).
            BridgeProtocol.CMD_PLAY_QUEUED -> {
                val q = pc.queue.value
                val entry = q.firstOrNull { it.index == arg.toInt() && it.uid == uid } ?: q.firstOrNull { it.uid == uid } ?: return
                pc.skipTo(entry.index)
            }
            BridgeProtocol.CMD_LIKE -> pc.currentSong.value?.let { c.library.setLiked(it, arg != 0L) }
            // As the player's button: marked, the next song plays; again, undone (and nothing skips).
            BridgeProtocol.CMD_NOT_FOR_ME -> pc.currentSong.value?.let { s ->
                val on = arg != 0L
                c.library.setDisliked(s, on)
                if (on && pc.hasNext.value) pc.next()
            }
            BridgeProtocol.CMD_REMOVE_QUEUED -> {
                val q = pc.queue.value
                val entry = q.firstOrNull { it.index == arg.toInt() && it.uid == uid } ?: q.firstOrNull { it.uid == uid } ?: return
                // Up next never offers the song playing.
                if (entry.index == pc.currentIndex.value) return
                pc.removeAt(entry.index)
            }
            BridgeProtocol.CMD_CLEAR_QUEUE -> pc.clearUpcoming()
            // Sing's sound (its vocal removal and key) is in what the PC gets: the bridge takes the audio after it.
            BridgeProtocol.CMD_SING -> if (arg == 0L) c.sing.setOn(false) else if (c.sing.engineReady()) c.sing.setOn(true)
            BridgeProtocol.CMD_SING_LEVEL -> c.sing.setLevel(arg.coerceIn(0, 100) / 100f)
            BridgeProtocol.CMD_SING_KEY -> c.sing.setSemitones(arg.toInt())
            BridgeProtocol.CMD_LYRIC_OFFSET -> pc.setLyricOffset(arg.coerceIn(-MAX_LYRIC_OFFSET_MS, MAX_LYRIC_OFFSET_MS))
            else -> return // A newer PC's button: nothing here.
        }
    }

    private fun stateName(state: Int) = when (state) {
        Player.STATE_IDLE -> "idle"
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_READY -> "ready"
        else -> "ended"
    }

    private fun discontinuityName(reason: Int) = when (reason) {
        Player.DISCONTINUITY_REASON_AUTO_TRANSITION -> "on to the next"
        Player.DISCONTINUITY_REASON_SEEK -> "seek"
        Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT -> "seek adjusted"
        Player.DISCONTINUITY_REASON_SKIP -> "skipped"
        Player.DISCONTINUITY_REASON_REMOVE -> "removed"
        else -> "other $reason"
    }

    private fun transitionName(reason: Int) = when (reason) {
        Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "the last one ended"
        Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "picked or skipped"
        Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "repeated"
        Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "queue changed"
        else -> "other $reason"
    }

    /** "Connect" after the PC ended it, or to skip the wait between attempts. */
    fun connectNow() = link.retryNow()

    /** The PC the bridge is set to use (address, name), while it's on. */
    private var picked: Pair<String, String>? = null

    /**
     * Disconnect, from the player's PC button: the music comes back to the phone and carries on, the link ends (the PC
     * hears it was ended on the phone), and the bridge stays on: [reconnect], the PC's Reconnect or the next start of the
     * app connect again.
     */
    fun disconnect() {
        AudioDiagnostics.log("bridge", "disconnected on the phone")
        userStopped = true
        resume.cancel()
        leave()
        link.stop(BridgeProtocol.BYE_USER)
    }

    /** Connect again to the PC picked, after [disconnect] (or the PC's Disconnect). */
    fun reconnect() {
        val (address, name) = picked ?: return
        if (!wanted) return
        userStopped = false
        wire?.nudge()
        when (link.state.value) {
            is BridgeLink.State.Connected -> Unit
            is BridgeLink.State.Connecting -> link.retryNow()
            else -> link.start(BluetoothPc(address, name))
        }
    }

    /** The listener disconnected (the player's PC button): the cable doesn't connect it again on its own either. */
    @Volatile private var userStopped = false

    /** Watching for the USB cable while the bridge is on. */
    private var wire: WireWatch? = null

    /**
     * The USB cable (docs/pc-bridge.md, "Wired"): while USB debugging is on and the phone is plugged in, the PC's port
     * forwarded by `adb reverse` is tried; when it answers, the whole session moves to it, and back to Bluetooth when it
     * goes. Both are the same PC, so the old connection ends with BYE 0 (not "disconnected").
     *
     * Parks completely while unplugged on battery and wakes on [Intent.ACTION_POWER_CONNECTED] / [reconnect], with
     * backoff when plugged into a charger with no PC listening.
     */
    private inner class WireWatch {
        @Volatile private var running = true
        private val lock = ReentrantLock()
        private val wake = lock.newCondition()
        @Volatile private var probeMisses = 0
        @Volatile private var powerJustConnected = false
        private var registered = false
        private val main = android.os.Handler(android.os.Looper.getMainLooper())
        private val powerReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_POWER_CONNECTED) {
                    probeMisses = 0
                    powerJustConnected = true
                } else if (intent.action == Intent.ACTION_POWER_DISCONNECTED) {
                    powerJustConnected = false
                }
                nudge()
            }
        }
        private val thread = Thread({ loop() }, "PrismBridgeWire").apply { isDaemon = true }

        init {
            runCatching {
                ContextCompat.registerReceiver(
                    app,
                    powerReceiver,
                    IntentFilter().apply {
                        addAction(Intent.ACTION_POWER_CONNECTED)
                        addAction(Intent.ACTION_POWER_DISCONNECTED)
                    },
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                registered = true
            }
            thread.start()
        }

        fun nudge() {
            probeMisses = 0
            lock.withLock { wake.signalAll() }
        }

        private fun loop() {
            while (running) {
                val plugged = isPlugged()
                if (!plugged) {
                    probeMisses = 0
                    if (link.onWire) {
                        main.post {
                            if (!link.onWire) return@post
                            AudioDiagnostics.log("bridge", "the USB cable went: back to Bluetooth")
                            val (address, name) = picked ?: return@post
                            link.start(BluetoothPc(address, name), BridgeProtocol.BYE_NORMAL)
                        }
                    }
                    lock.withLock {
                        while (running && !isPlugged() && !powerJustConnected) {
                            try {
                                wake.await()
                            } catch (_: InterruptedException) {
                                return
                            }
                        }
                        powerJustConnected = false
                    }
                    continue
                }
                powerJustConnected = false
                if (picked == null || userStopped) {
                    if (!waitFor(WIRE_IDLE_CHECK_MS)) return
                    continue
                }
                val onWire = link.onWire
                if (!adbEnabled()) {
                    if (onWire) {
                        main.post {
                            if (!link.onWire) return@post
                            AudioDiagnostics.log("bridge", "the USB cable went: back to Bluetooth")
                            val (address, name) = picked ?: return@post
                            link.start(BluetoothPc(address, name), BridgeProtocol.BYE_NORMAL)
                        }
                    }
                    if (!waitFor(WIRE_IDLE_CHECK_MS)) return
                    continue
                }
                val wireFailing = onWire && (link.state.value as? BridgeLink.State.Connecting)?.let { it.attempt >= 2 } == true
                when {
                    onWire && !wireFailing -> {
                        if (!waitFor(WIRE_CONNECTED_CHECK_MS)) return
                    }
                    onWire && wireFailing -> {
                        main.post {
                            if (!link.onWire) return@post
                            AudioDiagnostics.log("bridge", "the USB cable went: back to Bluetooth")
                            val (address, name) = picked ?: return@post
                            link.start(BluetoothPc(address, name), BridgeProtocol.BYE_NORMAL)
                        }
                        if (!waitFor(WIRE_CHECK_MS)) return
                    }
                    !onWire && reachable() -> {
                        probeMisses = 0
                        main.post {
                            if (picked == null || userStopped || link.onWire) return@post
                            AudioDiagnostics.log("bridge", "the USB cable answers: the bridge moves to it")
                            link.remoteLog("moving to the USB cable")
                            link.start(TcpConnector(LOOPBACK, BridgeProtocol.TCP_PORT, wired = true, name = "USB"), BridgeProtocol.BYE_NORMAL)
                        }
                        if (!waitFor(WIRE_CONNECTED_CHECK_MS)) return
                    }
                    else -> {
                        val misses = ++probeMisses
                        val waitMs = if (misses <= 5) WIRE_CHECK_MS else WIRE_CHARGER_CHECK_MS
                        if (!waitFor(waitMs)) return
                    }
                }
            }
        }

        private fun waitFor(ms: Long): Boolean = lock.withLock {
            if (!running) return@withLock false
            try {
                wake.await(ms, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return@withLock false
            }
            running
        }

        /** Plugged in (to a PC or charger: draws power over USB/AC/wireless). */
        private fun isPlugged(): Boolean {
            val battery = runCatching { app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
            val plugged = battery?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            return plugged != 0
        }

        private fun adbEnabled(): Boolean =
            runCatching { android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.ADB_ENABLED, 0) == 1 }.getOrDefault(false)

        /** The PC's port at the phone's end of the cable answers (adb reverse is set up and the PC app listens). */
        private fun reachable(): Boolean = runCatching {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(LOOPBACK, BridgeProtocol.TCP_PORT), WIRE_PROBE_MS) }
            true
        }.getOrDefault(false)

        fun stop() {
            running = false
            if (registered) {
                runCatching { app.unregisterReceiver(powerReceiver) }
                registered = false
            }
            lock.withLock { wake.signalAll() }
            thread.interrupt()
        }
    }

    private fun connected() {
        val p = player ?: return
        link.remoteLog("routing to the PC (player ${stateName(p.playbackState)}, ${if (p.playWhenReady) "playing" else "paused"} at ${p.currentPosition} ms)")
        setRouting(true)
        switchOutputs(p)
        if (resume.returned(p.mediaItemCount > 0 && p.playbackState != Player.STATE_IDLE)) {
            AudioDiagnostics.log("bridge", "the PC is back: playing on")
            p.play()
        }
    }

    private fun lost() {
        val p = player ?: return
        if (!routing) return
        AudioDiagnostics.log("bridge", "the link went (${link.state.value::class.simpleName}) at ${p.currentPosition} ms")
        when (val s = link.state.value) {
            // Turned off on the phone: [apply] has already moved back.
            BridgeLink.State.Off -> { leave(); return }
            // Disconnect on the PC (or another phone took it): the music stops there and doesn't burst out of the
            // phone's speaker, and nothing waits to resume.
            is BridgeLink.State.Ended -> {
                AudioDiagnostics.log("bridge", "the PC ended it (${s.reason}): paused")
                setRouting(false)
                resume.cancel()
                if (p.playWhenReady) p.pause()
            }
            // Lost: paused where the PC confirmed, waiting for it to come back.
            else -> {
                setRouting(false)
                if (resume.lost(p.playWhenReady)) {
                    AudioDiagnostics.log("bridge", "the PC went: paused at ${p.currentPosition} ms, waiting for it")
                    p.pause()
                }
            }
        }
        switchOutputs(p)
    }

    private fun setRouting(on: Boolean) {
        if (routing == on) return
        routing = on
        hooks?.routingChanged()
    }

    /**
     * Makes the players build their outputs again (now the PC's, or the phone's): a seek to where the player is. While
     * the PC was playing, that is the last place it confirmed, so nothing is skipped when the PC goes.
     */
    private fun switchOutputs(p: ExoPlayer) {
        hooks?.beforeSwitch()
        if (p.mediaItemCount == 0 || p.playbackState == Player.STATE_IDLE) return
        // Not to the very place it is: Media3 does nothing for a seek to the current position (to the millisecond) while
        // ready, and the outputs then stayed as they were (the phone went on playing on its own with the PC "on", or
        // waited on a PC that was gone). A millisecond back (forward at the start) can't be heard and always rebuilds them.
        val at = p.currentPosition.coerceAtLeast(0)
        p.seekTo(p.currentMediaItemIndex, if (at > 0) at - 1 else 1)
    }

    /** A paired device, as the PC picker lists it. */
    data class Paired(val address: String, val name: String, val computer: Boolean)

    /** May Prismatica use Bluetooth connections (Android 12+ asks; before that it's granted with the app). */
    fun permitted(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** Bluetooth is there and on. */
    fun bluetoothOn(): Boolean = runCatching { adapter()?.isEnabled == true }.getOrDefault(false)

    /** The phone's paired devices, computers first, or empty without the permission or Bluetooth. */
    @SuppressLint("MissingPermission")
    fun paired(): List<Paired> {
        if (!permitted()) return emptyList()
        val devices = runCatching { adapter()?.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        return devices.map { d ->
            val name = runCatching { d.name }.getOrNull().orEmpty().ifBlank { d.address }
            val computer = runCatching { d.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER }.getOrDefault(false)
            Paired(d.address, name, computer)
        }.sortedWith(compareBy({ !it.computer }, { it.name.lowercase() }))
    }

    private fun adapter() = app.getSystemService(BluetoothManager::class.java)?.adapter

    /** The PC picked, over Bluetooth RFCOMM: checks Bluetooth and the permission on each attempt. */
    private inner class BluetoothPc(private val address: String, override val label: String) : BridgeConnector {
        override val key: String get() = address
        @Volatile private var current: RfcommConnector? = null

        @SuppressLint("MissingPermission")
        override fun connect(): BridgeTransport {
            if (!permitted()) throw IOException("Prismatica isn't allowed to use Bluetooth")
            val adapter = adapter() ?: throw IOException("this phone has no Bluetooth")
            if (!adapter.isEnabled) throw IOException("Bluetooth is off")
            // An ongoing scan slows a connection down a lot; Prismatica never scans, but another app may have.
            runCatching { adapter.cancelDiscovery() }
            val device = adapter.getRemoteDevice(address)
            val r = RfcommConnector(device, label)
            current = r
            try {
                return r.connect()
            } finally {
                current = null
            }
        }

        override fun cancel() {
            current?.cancel()
        }
    }

    /**
     * The PC's Reconnect (docs/pc-bridge.md, "Reconnecting from the PC"): while the bridge is on, the phone listens on
     * [BridgeProtocol.DOORBELL_UUID]. The PC picked knocking there (connecting and hanging up) has the phone call it now,
     * also after a Disconnect on the PC, which otherwise leaves the phone waiting to be asked. Nothing is read from it:
     * the connection itself stays the phone's call, as always. Another device knocking is ignored.
     */
    private inner class Doorbell(val address: String) {
        @Volatile private var running = true
        @Volatile private var server: BluetoothServerSocket? = null
        private val thread = Thread({ loop() }, "PrismBridgeDoorbell").apply { isDaemon = true; start() }

        @SuppressLint("MissingPermission")
        private fun loop() {
            while (running) {
                try {
                    val a = adapter()
                    if (!permitted() || a == null || !a.isEnabled) { pause(DOORBELL_RETRY_MS); continue }
                    val s = a.listenUsingRfcommWithServiceRecord("Prismatica PC bridge: reconnect", BridgeProtocol.DOORBELL_UUID)
                    server = s
                    if (!running) return
                    while (running) {
                        val knock = s.accept()
                        val from = runCatching { knock.remoteDevice?.address }.getOrNull()
                        runCatching { knock.close() }
                        if (!from.equals(address, ignoreCase = true)) continue
                        AudioDiagnostics.log("bridge", "the PC asks the phone to connect")
                        // Also after a Disconnect on the phone, which stopped the link (retrying alone wouldn't start it).
                        if (!link.ready.value) android.os.Handler(android.os.Looper.getMainLooper()).post { reconnect() }
                    }
                } catch (e: Exception) {
                    // Bluetooth turned off, or stopped: listened for again a little later.
                    if (running) pause(DOORBELL_RETRY_MS)
                } finally {
                    runCatching { server?.close() }
                    server = null
                }
            }
        }

        fun stop() {
            running = false
            runCatching { server?.close() }
            thread.interrupt()
        }

        private fun pause(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) { }
    }

    private companion object {
        /** Render streams' kill switch: false, and every output streams its audio as before render mode. */
        const val RENDER_STREAMS = true
        /** As the phone's lyric timing sheet. */
        const val MAX_LYRIC_OFFSET_MS = 120_000L
        const val LOOPBACK = "127.0.0.1"
        const val WIRE_CHECK_MS = 3_000L
        const val WIRE_CONNECTED_CHECK_MS = 10_000L
        const val WIRE_CHARGER_CHECK_MS = 15_000L
        const val WIRE_IDLE_CHECK_MS = 30_000L
        const val WIRE_PROBE_MS = 400
        const val DOORBELL_RETRY_MS = 10_000L
        const val NOW_PLAYING_EVERY_MS = 10_000L
        /** The enhancement status goes to the PC at most this often. */
        const val ENHANCE_STATUS_EVERY_MS = 250L
        const val RECONCILE_EVERY_MS = 5_000L
        /** Changes of the queue that come together (a jump moves the place and the order) go as one, this soon. */
        const val QUEUE_DEBOUNCE_MS = 100L
        /** The songs sent with a change of the queue: this many before the one playing and after it (about 10 KB). */
        const val QUEUE_BEFORE = 20
        const val QUEUE_AFTER = 50
        /** A title or artist is cut to this on the wire (a pathological one can't fill a message). */
        const val MAX_TEXT = 200
    }

    private fun phoneName(): String =
        runCatching { android.provider.Settings.Global.getString(app.contentResolver, android.provider.Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL

    private fun appVersion(): String =
        runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "?"
}

/**
 * The queue in play order, as Up next shows it ([QueueView.of]): the songs played, the one playing ([current], its
 * position, -1 with none), the songs to come (following shuffle). [uids] say whether the list itself changed.
 */
internal class QueueView(val entries: List<com.prism.music.playback.QueueEntry>, val current: Int) {
    val uids: List<String> = entries.map { it.uid }

    companion object {
        fun of(queue: List<com.prism.music.playback.QueueEntry>, played: List<Int>, current: Int, next: List<Int>): QueueView {
            if (queue.isEmpty()) return QueueView(emptyList(), -1)
            val byIndex = queue.associateBy { it.index }
            val order = ArrayList<com.prism.music.playback.QueueEntry>(queue.size)
            played.mapNotNullTo(order) { byIndex[it] }
            val cur = byIndex[current]
            val at = if (cur != null) { order += cur; order.size - 1 } else -1
            next.mapNotNullTo(order) { byIndex[it] }
            // Anything neither played nor to come (not yet known to the order): after, so the count is the queue's.
            if (order.size < queue.size) {
                val seen = order.mapTo(HashSet()) { it.index }
                queue.filterTo(order) { it.index !in seen }
            }
            return QueueView(order, at)
        }
    }
}
