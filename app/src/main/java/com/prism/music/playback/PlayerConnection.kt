package com.prism.music.playback

import com.prism.music.R
import com.prism.music.tr
import android.content.ComponentName
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.prism.music.AppContainer
import com.prism.music.data.Backup
import com.prism.music.data.SongVersions
import com.prism.music.data.currentOutput
import com.prism.music.data.db.VideoSongEntity
import com.prism.music.data.outputOptions
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class QueueEntry(val index: Int, val song: Song, val uid: String, /** I111: a copy the listener queued. */ val queuedMark: Boolean = false)

/** Repeat's next state, the player's and the lock screen's (1.8.3, D47) alike: off → all → one → off. */
fun nextRepeatMode(mode: Int): Int = when (mode) {
    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
    else -> Player.REPEAT_MODE_OFF
}

/** Shuffle as the listener has it: off, on, or Smart Shuffle (on, with recommendations mixed in). */
enum class ShuffleMode { OFF, SHUFFLE, SMART }

/**
 * Shuffle's button (the player's, the TV's, the browser remote's): off → shuffle → Smart Shuffle (where the queue
 * allows it) → off. With Settings → Playback → Shuffle button set to "Shuffle only" (1.8.4, D57) it's off → on → off,
 * and someone still in Smart Shuffle goes to off with the next tap.
 */
fun nextShuffle(now: ShuffleMode, button: com.prism.music.data.prefs.ShuffleButton, smartAllowed: Boolean): ShuffleMode = when (now) {
    ShuffleMode.OFF -> ShuffleMode.SHUFFLE
    ShuffleMode.SHUFFLE -> if (button == com.prism.music.data.prefs.ShuffleButton.SHUFFLE_AND_SMART && smartAllowed) ShuffleMode.SMART else ShuffleMode.OFF
    ShuffleMode.SMART -> ShuffleMode.OFF
}

/** What a new queue is, for [carryShuffle]. */
enum class StartKind {
    /** A list a song was tapped in, or played from the top: a playlist, an album, the library, Replay, a shelf. */
    LIST,
    /** One song (Search, a card): Autoplay follows it. */
    SINGLE,
    RADIO,
    /** "Play as a DJ set": DJ mode decides the order. */
    DJ_SET,
    /** Started as its music video. */
    VIDEO,
    /** A podcast episode or a live stream. */
    SPOKEN,
}

/** [StartKind] of the queue [songs] starting at [start]; [asVideo]: the first one plays as its video; [dj]: as a DJ set. */
fun startKind(source: QueueSource, songs: List<Song>, start: Int, asVideo: Boolean, dj: Boolean): StartKind {
    val first = songs.getOrNull(start)
    return when {
        dj -> StartKind.DJ_SET
        source.kind == QueueKind.RADIO -> StartKind.RADIO
        asVideo -> StartKind.VIDEO
        first?.isEpisode == true || first?.isLive == true -> StartKind.SPOKEN
        source.kind == QueueKind.SINGLE || songs.size < 2 -> StartKind.SINGLE
        else -> StartKind.LIST
    }
}

/**
 * The shuffle a new queue starts with. As always: on when its own Shuffle was pressed ([asked]), else off. With
 * Settings → Playback → "Keep shuffle on for the next list" ([keep]; 1.8.4, #416) a [StartKind.LIST] keeps what the
 * last queue had ([was]): the song it starts on plays first and the rest is shuffled. Smart Shuffle stays Smart Shuffle
 * where the new queue allows it ([smartAllowed]) and the button still offers it ([button]), plain shuffle otherwise.
 * Radios, single songs, DJ sets, videos and episodes are left alone.
 */
fun carryShuffle(
    was: ShuffleMode, keep: Boolean, kind: StartKind, asked: Boolean,
    button: com.prism.music.data.prefs.ShuffleButton, smartAllowed: Boolean,
): ShuffleMode = when {
    !keep || kind != StartKind.LIST -> if (asked) ShuffleMode.SHUFFLE else ShuffleMode.OFF
    !asked && was == ShuffleMode.OFF -> ShuffleMode.OFF
    was == ShuffleMode.SMART && button == com.prism.music.data.prefs.ShuffleButton.SHUFFLE_AND_SMART && smartAllowed -> ShuffleMode.SMART
    else -> ShuffleMode.SHUFFLE
}

/** Q3 (1.8.8.5, #604): [next] is the list already playing ([was]): the same album or playlist, by its id. */
fun sameList(was: QueueSource, next: QueueSource): Boolean =
    was.kind == next.kind && !was.originId.isNullOrBlank() && was.originId == next.originId &&
        (next.kind == QueueKind.PLAYLIST || next.kind == QueueKind.ALBUM)

/**
 * Added to the playhead to get the lyrics' time: the listener's nudge for this song, plus Settings → Lyrics → timing
 * for every song (1.8.4, #404; both positive = lyrics earlier), minus how far a music video runs behind its song.
 */
fun lyricShiftOf(songOffsetMs: Long, settingMs: Int, videoLagMs: Long): Long = songOffsetMs + settingMs - videoLagMs

/** A long list's later pages join the queue this many songs at a time (#356). */
private const val FILL_BATCH = 400
/** How many items are put into the player at a time once its first sound is out: small enough not to hold a frame. */
private const val FILL_ADD = 50
/** The longest a part of the queue filling in waits for a move on screen to end (see PlayerConnection.betweenMoves). */
private const val MOVE_WAIT_MS = 3_000L
/** With this little of the song left, the song after it stays where it is while a list fills in (#356). */
private const val SOON_MS = 30_000L
/** Minimum upcoming songs kept stable at the front of Up Next while paginated lists scatter later pages in. */
private const val FILL_KEEP_NEXT = 5
/**
 * A list longer than this starts on a window round the song picked, rather than building the whole queue on the main
 * thread first (a Downloads page can hold thousands; one tap waited a second on all of them). The rest joins behind it.
 * A shuffled start uses the same window (1.1.1): building 800 songs' media items before the first sound was the wait on
 * Shuffle, not the shuffle itself.
 */
private const val FAST_START_AT = 400
/** A few songs after the one picked start with it (enough for Play next); the rest joins once it's under way. */
private const val FAST_START_AFTER = 4
/** How often the library's music videos are got ready by themselves ([PlayerConnection]'s once-a-day run). */
private const val VIDEO_PREPARE_EVERY_MS = 24L * 60 * 60 * 1000

/** I294: how long a tapped clean song waits for the search for its explicit copy before the clean one plays (ms). */
private const val EXPLICIT_LOOKUP_MS = 1_500L

/** Outputs that take over when they connect (not microphones, call channels or the phone's own parts). */
private val NEW_OUTPUTS = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG,
    AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE, AudioDeviceInfo.TYPE_DOCK,
    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY,
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HEARING_AID,
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
)

sealed interface VideoSyncState {
    data object Off : VideoSyncState
    data object Measuring : VideoSyncState
    /** Video time minus song time. */
    data class Synced(val lagMs: Long) : VideoSyncState
    data object Unmatched : VideoSyncState
}

/**
 * UI-facing handle on playback. The service runs in-process, so once bound we
 * drive its ExoPlayer directly and mirror its state into flows for Compose.
 */
class PlayerConnection(private val context: Context, private val c: AppContainer) : Player.Listener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var service: PlaybackService? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val pending = mutableListOf<(ExoPlayer) -> Unit>()

    val player: ExoPlayer? get() = service?.player ?: testPlayer

    /** Tests only: a player to drive when the playback service isn't running (it has no notification, autoplay or effects). */
    @androidx.annotation.VisibleForTesting
    internal var testPlayer: ExoPlayer? = null
    /** Tests only: exercise the offline start path without binding a PlaybackService. */
    @androidx.annotation.VisibleForTesting
    internal var testOffline: Boolean = false

    private val _current = MutableStateFlow<Song?>(null)
    val currentSong: StateFlow<Song?> = _current
    private val _ready = MutableStateFlow(false)
    /** True once the service is attached and its player is this connection's: anything sent before waited for it. */
    val ready: StateFlow<Boolean> = _ready
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying
    private val _buffering = MutableStateFlow(false)
    val buffering: StateFlow<Boolean> = _buffering
    private val _playAsked = MutableStateFlow(false)
    /** [playWhenReady], followed: asked to play, heard yet or still loading. */
    val playAsked: StateFlow<Boolean> = _playAsked
    private val _queue = MutableStateFlow<List<QueueEntry>>(emptyList())
    val queue: StateFlow<List<QueueEntry>> = _queue
    private val _index = MutableStateFlow(0)
    val currentIndex: StateFlow<Int> = _index
    private val _shuffle = MutableStateFlow(false)
    val shuffle: StateFlow<Boolean> = _shuffle
    /** Queue indices in the order they'll actually play after the current one (follows shuffle). */
    private val _upNext = MutableStateFlow<List<Int>>(emptyList())
    val upNext: StateFlow<List<Int>> = _upNext
    private val _played = MutableStateFlow<List<Int>>(emptyList())
    /** Queue indices already played (before the current song in play order), oldest first. */
    val played: StateFlow<List<Int>> = _played
    private val _repeat = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeat
    private val _videoMode = MutableStateFlow(false)
    val videoMode: StateFlow<Boolean> = _videoMode
    private val _videoAvailable = MutableStateFlow(false)
    val videoAvailable: StateFlow<Boolean> = _videoAvailable
    private val _hasNext = MutableStateFlow(false)
    val hasNext: StateFlow<Boolean> = _hasNext
    private val _hasPrevious = MutableStateFlow(false)
    val hasPrevious: StateFlow<Boolean> = _hasPrevious
    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val errors = _errors.asSharedFlow()
    /** The sleep timer's deadline as wall-clock time (0 when none runs), for the countdown the UI shows. */
    val sleepAt: StateFlow<Long> get() = sleepTimer.wallDeadline
    private val _output = MutableStateFlow<AudioDeviceInfo?>(null)
    /** The output picked in Prism's device sheet; null follows the system (e.g. newly connected headphones). */
    val preferredOutput: StateFlow<AudioDeviceInfo?> = _output

    /** Picks the music up when the Bluetooth output a becoming-noisy pause lost comes back (Settings → Playback). */
    private val outputReturn = OutputReturn()
    /** The player's playWhenReady as last reported, so a reason-only change to a pause is told from a pause. */
    private var lastPlayWhenReady = false

    /**
     * A becoming-noisy pause is waiting for its Bluetooth output to come back ("Resume when Bluetooth comes back"): the
     * service keeps the song's own card up meanwhile instead of the persistent controls.
     */
    val awaitingOutput: Boolean
        get() = c.settings.current.behavior.resumeOnReturn && outputReturn.waiting(android.os.SystemClock.elapsedRealtime())

    /** "Pause when muted" paused at volume 0: on a TWS switch that is the pause the lost output caused (see [OutputReturn.muted]). */
    fun onPausedByMute() {
        if (!c.settings.current.behavior.resumeOnReturn) return
        outputReturn.muted(android.os.SystemClock.elapsedRealtime())
        if (outputReturn.waitingFor) AudioDiagnostics.log("route", "paused at volume 0 as the output went: waiting for it to come back")
    }

    init {
        context.getSystemService(AudioManager::class.java)?.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            private var primed = false
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (primed) AudioDiagnostics.log("device", "added: ${addedDevices.joinToString { AudioDiagnostics.describe(it) }}")
                // The callback reports existing devices once on registration; after that, a new output (headphones
                // plugged in, earbuds connected) takes over like it would elsewhere, which following the system does by
                // itself. So only an output the listener picked is let go, and only for a real new output: earbuds also
                // add their microphone and call channels, and AirPods add and drop entries with ear detection and the
                // case. Each of those used to re-point the player at "follow the system" (when it already was), and on
                // Bluetooth every such re-route is a moment's gap.
                if (primed && _output.value != null && addedDevices.any { it.isSink && it.type in NEW_OUTPUTS }) {
                    setOutput(null, "a new output was connected")
                }
                if (!primed || addedDevices.any { it.isSink }) rememberOutput()
                // The same pair connecting again after a pause the lost output caused: the music carries on by itself
                // (off, Settings → Playback → "Resume when Bluetooth comes back").
                if (primed) {
                    if (!c.settings.current.behavior.resumeOnReturn) outputReturn.played()
                    else if (canPlayReturnedOutput() &&
                        outputReturn.returned(addedDevices.filter { it.isSink }.map { it.toSink() }, android.os.SystemClock.elapsedRealtime())
                    ) {
                        resumeOnReturnedOutput()
                    }
                }
                primed = true
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                AudioDiagnostics.log("device", "removed: ${removedDevices.joinToString { AudioDiagnostics.describe(it) }}")
                outputReturn.removed(removedDevices.filter { it.isSink }.map { it.toSink() }, android.os.SystemClock.elapsedRealtime())
                // The pause came before the device list: the output it lost may already be back (a quick mode switch).
                if (outputReturn.waitingFor) checkOutputBack()
                if (removedDevices.any { it.id == _output.value?.id }) setOutput(null, "the picked output went away")
            }
        }, android.os.Handler(android.os.Looper.getMainLooper()))
    }

    // ------------------------------------------------------------ Lyric timing

    private val _videoSync = MutableStateFlow<VideoSyncState>(VideoSyncState.Off)
    /** How the lyrics are lined up with the current music video. */
    val videoSync: StateFlow<VideoSyncState> = _videoSync
    private val _lyricOffset = MutableStateFlow(0L)
    /** The listener's own nudge for this song (and mode), in ms; positive shows lyrics earlier. */
    val lyricOffset: StateFlow<Long> = _lyricOffset
    private val _lyricShift = MutableStateFlow(0L)
    /** Added to the playhead to get the lyrics' time ([lyricShiftOf]: this song's offset, Settings' for all, less any video lag). */
    val lyricShift: StateFlow<Long> = _lyricShift
    /** Settings → Lyrics → timing (#404), as last read: for every song, on top of [lyricOffset]. */
    private var lyricsSettingMs = 0

    init {
        // A change applies at once, while the song plays: every reader of the lyrics' time goes through [lyricShift].
        scope.launch {
            c.settings.flow.map { it.behavior.lyricsOffsetMs }.distinctUntilChanged().collect { lyricsSettingMs = it; updateShift() }
        }
    }
    private var syncKey: String? = null
    private var syncJob: kotlinx.coroutines.Job? = null

    /** The playhead in the song's (lyrics') timeline. */
    val lyricPosition: Long get() = (castTime()?.ms ?: position) + _lyricShift.value

    /** Whether the lyrics' time moves on now: the TV's while a Prism TV plays (I250), else this player's. Main thread. */
    val lyricMoving: Boolean get() = castTime()?.moving ?: (player?.isPlaying == true)

    /** How fast the lyrics' time moves on (the song's speed). Main thread. */
    val lyricSpeed: Float get() = castTime()?.rate ?: (player?.playbackParameters?.speed ?: 1f)

    /**
     * 1.8.9.5 I250: while a Prism TV plays, the lyrics go by the TV's place, smooth between its reports. The phone's own
     * player has its sound off then (I84), and Media3 moves its playhead in one-second steps: the lyrics stuttered.
     */
    private fun castTime() = if (c.castingNow) c.cast.lyricPlace(_current.value?.id) else null

    /**
     * I250: a Prism TV playing on counts as playing while this muted player is loading (a seek, a song's start), so the
     * lyrics (and the play button) don't stop then.
     */
    private fun castPlays(p: Player) = p.playWhenReady && castTime()?.moving == true

    /** The Prism TV's clock started or stopped (I250): [isPlaying] again. Main thread. */
    internal fun castClockMoved() {
        val p = player ?: return
        val (playing, _) = shownPlayState(p.playbackState, p.isPlaying, p.playWhenReady, c.mixState.carrying.value.let { it != null && it == p.currentMediaItem?.mediaId })
        _isPlaying.value = playing || castPlays(p)
    }

    fun seekToLyric(ms: Long) = seekTo((ms - _lyricShift.value).coerceAtLeast(0))

    private fun offsetKey(): String? {
        val song = _current.value ?: return null
        return song.id + if (player?.currentMediaItem?.videoModeId != null) ":video" else ""
    }

    fun setLyricOffset(ms: Long) {
        val key = offsetKey() ?: return
        c.lyricOffsets.edit().apply { if (ms == 0L) remove(key) else putLong(key, ms) }.apply()
        com.prism.music.sync.SyncSignal.changed()
        _lyricOffset.value = ms
        updateShift()
    }

    /** Incoming sync changes: the playing song's saved offset is read again from its file and applied (main thread). */
    fun reloadLyricOffset() {
        scope.launch {
            _lyricOffset.value = offsetKey()?.let { c.lyricOffsets.getLong(it, 0L) } ?: 0L
            updateShift()
        }
    }

    /** Drops the saved audio offset of a song that isn't playing, after its lyrics were timed anew. */
    fun forgetLyricOffset(songId: String) {
        if (!c.lyricOffsets.contains(songId)) return
        c.lyricOffsets.edit().remove(songId).apply()
        com.prism.music.sync.SyncSignal.changed()
    }

    private fun updateLyricTiming() {
        val song = _current.value
        val vid = player?.currentMediaItem?.videoModeId
        _lyricOffset.value = offsetKey()?.let { c.lyricOffsets.getLong(it, 0L) } ?: 0L
        val key = if (song != null && vid != null && vid != song.id) "${song.id}|$vid" else null
        if (key != syncKey) {
            syncKey = key
            syncJob?.cancel()
            if (key == null || song == null || vid == null) _videoSync.value = VideoSyncState.Off
            else {
                val known = c.videoSync.cached(song.id, vid)
                if (known != null) _videoSync.value = VideoSyncState.Synced(known)
                else {
                    _videoSync.value = VideoSyncState.Measuring
                    syncJob = scope.launch {
                        // #845: only while something wants the answer (the video or its lyrics seen); stopped when that
                        // ends, and asked again when it's back. The A16 measured one for six minutes, its screen off.
                        var lag: Long?
                        do {
                            c.syncWantedNow.first { it }
                            val stopped = java.util.concurrent.atomic.AtomicBoolean()
                            lag = c.videoSync.lagMs(song.id, vid) { c.syncWanted().also { if (!it) stopped.set(true) } }
                        } while (lag == null && stopped.get() && syncKey == key && !c.videoSync.settled(song.id, vid))
                        if (syncKey == key) {
                            _videoSync.value = lag?.let { VideoSyncState.Synced(it) } ?: VideoSyncState.Unmatched
                            updateShift()
                        }
                    }
                }
            }
        }
        updateShift()
    }

    /** Measures the current music video against the song again. */
    fun resyncVideo() {
        val song = _current.value ?: return
        val vid = player?.currentMediaItem?.videoModeId ?: return
        c.videoSync.forget(song.id, vid)
        syncKey = null
        updateLyricTiming()
    }

    private fun updateShift() {
        val lag = (_videoSync.value as? VideoSyncState.Synced)?.lagMs ?: 0L
        _lyricShift.value = lyricShiftOf(_lyricOffset.value, lyricsSettingMs, lag)
    }

    private val _episodeSpeed = MutableStateFlow(1f)
    /** Podcast episodes' playback speed (music always plays at 1×). */
    val episodeSpeed: StateFlow<Float> = _episodeSpeed

    fun setEpisodeSpeed(speed: Float) {
        _episodeSpeed.value = speed
        service?.episodeSpeed = speed
    }

    private val _musicSpeed = MutableStateFlow(1f)
    /**
     * Songs' playback speed (1.7.4, the Speed button under the player; 1.7.8's Speed & pitch sheet): for this session,
     * starting from Settings' default each time Prism starts.
     */
    val musicSpeed: StateFlow<Float> = _musicSpeed

    fun setMusicSpeed(speed: Float) {
        speedTouched = true
        _musicSpeed.value = speed.coerceIn(0.5f, 2f)
        service?.musicSpeed = _musicSpeed.value
    }

    private val _musicPitch = MutableStateFlow(0)
    /** Songs' pitch in semitones (1.7.8, R12), apart from Sing's key; for this session, as [musicSpeed]. */
    val musicPitch: StateFlow<Int> = _musicPitch

    fun setMusicPitch(semitones: Int) {
        speedTouched = true
        _musicPitch.value = semitones.coerceIn(-12, 12)
        service?.musicPitch = _musicPitch.value
    }

    /**
     * Listen together plays along on this phone at this speed (1, or within 1% of it); null when it doesn't. Kept here as
     * well, so a service started afresh in the middle of a session has it ([PlaybackService.partySpeed]).
     */
    var partySpeed: Float? = null
        set(v) { field = v; if (v == null) partyStops = false; service?.partySpeed = v }

    /** Listen together, as a guest: the song's end is waited at for the host to say what comes next (no going on by itself). */
    var partyStops = false
        set(v) { if (!v) partyStopped = false; if (field != v) { field = v; withPlayer { it.pauseAtEndOfMediaItems = v || sleepEndOfSong.value } } }

    /** It waits there now; anything that moves it from there (another song, a seek, the session's end) says it doesn't. */
    var partyStopped = false
        private set

    /** Listen together, as a guest: on to the next song of the queue, at [positionMs]. */
    fun partyNext(positionMs: Long) = withPlayer { p ->
        val next = p.nextMediaItemIndex
        if (next !in 0 until p.mediaItemCount) return@withPlayer
        partyStopped = false
        p.seekTo(next, positionMs)
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
    }

    /** Whether the phone's output can play at a speed other than 1× (lossless and float output can't, #510). */
    val speedPlays: Boolean get() = service?.speedPlays ?: true

    /** The sheet was used before Settings' defaults were read: those don't overwrite the listener's pick. */
    private var speedTouched = false

    init {
        scope.launch {
            val s = c.settings.flow.first().sound
            if (!speedTouched) {
                _musicSpeed.value = s.musicSpeed; _musicPitch.value = s.musicPitch
                service?.let { it.musicSpeed = s.musicSpeed; it.musicPitch = s.musicPitch }
            }
        }
    }

    fun setOutput(device: AudioDeviceInfo?, reason: String = "picked in the device sheet") {
        // Picking one of the phone's own outputs while casting brings the music back here, playing on.
        if (device != null && c.cast.casting) c.cast.disconnect(keepPlaying = true)
        // Already there: nothing to re-route (a re-route is a gap on Bluetooth).
        if (device?.id == _output.value?.id) return
        AudioDiagnostics.log("route", "player pointed at ${AudioDiagnostics.describe(device)} ($reason; was ${AudioDiagnostics.describe(_output.value)})")
        _output.value = device
        player?.setPreferredAudioDevice(device)
        if (device != null) {
            // A read started before the pick must not land after it.
            outputRead++
            outputReturn.current(device.toSink())
            // A pick of its own ends any wait for the output that went: the listener chose where the sound goes.
            outputReturn.played()
        }
    }

    /** The last output read off the main thread, newest wins (several reads can be in flight at once). */
    @Volatile private var outputRead = 0

    /**
     * Notes the output playing now, for [outputReturn] (a becoming-noisy pause asks which output it was). Android is
     * asked off the main thread: these are audio-service calls, and earbuds add and drop entries constantly.
     */
    private fun rememberOutput() {
        if (player == null) return
        val read = ++outputRead
        val preferred = _output.value
        scope.launch(Dispatchers.IO) {
            val sink = runCatching { currentOutput(context, preferred) }.getOrNull()?.toSink()
            withContext(Dispatchers.Main) { if (read == outputRead) outputReturn.current(sink) }
        }
    }

    /** Whether the music may start again by itself now: a queue is ready, nothing else is playing it, no call. */
    private fun canPlayReturnedOutput(): Boolean {
        if (!c.settings.current.behavior.resumeOnReturn) return false
        val p = player ?: return false
        if (c.cast.casting) return false
        if (p.mediaItemCount == 0) return false
        if (p.playbackState != Player.STATE_READY && p.playbackState != Player.STATE_BUFFERING) return false
        // Not while a call is coming, ringing or being talked on: the focus request would either be refused or play under
        // the call, both a surprise. The wait stays as it is (and runs out), so nothing starts later by itself.
        val mode = context.getSystemService(AudioManager::class.java)?.mode
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE) return false
        if (sleepAt.value > 0 && sleepAt.value <= System.currentTimeMillis()) return false
        return true
    }

    /**
     * A becoming-noisy pause whose output is already back when the pause lands (the device was added before the
     * broadcast reached us) has no add left to act on: look at the route once it has settled, and pick the music up.
     */
    private fun checkOutputBack() {
        if (!outputReturn.waitingFor) return
        scope.launch(Dispatchers.IO) {
            delay(400)
            val sinks = runCatching { outputOptions(context) }.getOrNull().orEmpty().map { it.toSink() }
            withContext(Dispatchers.Main) {
                if (canPlayReturnedOutput() && outputReturn.returnedAlready(sinks, android.os.SystemClock.elapsedRealtime())) {
                    resumeOnReturnedOutput()
                }
            }
        }
    }

    /**
     * A Bluetooth output came back after a becoming-noisy pause took the music: play on where it stopped. The service's
     * own gentle play fades it in when "Fade on pause and play" is on.
     */
    private fun resumeOnReturnedOutput() {
        if (!canPlayReturnedOutput()) return
        val p = player ?: return
        AudioDiagnostics.log("route", "the output came back: playing again")
        if (service?.gentle(true) != true) p.play()
    }

    fun connect() {
        if (controllerFuture != null) return
        val token = SessionToken(context, ComponentName(context, PlaybackServices.target(context)))
        controllerFuture = MediaController.Builder(context, token).buildAsync()
    }

    /** The listener is leaving Prism and wants the music to end with it (I441): stopped, the queue and place kept. */
    fun stopForLeaving() { service?.stopForLeaving() }

    internal fun attach(s: PlaybackService) {
        service = s
        s.episodeSpeed = _episodeSpeed.value
        s.musicSpeed = _musicSpeed.value
        s.musicPitch = _musicPitch.value
        s.partySpeed = partySpeed
        // #864: a service started afresh has a new player, which hasn't been told to stop at the song's end.
        s.player.pauseAtEndOfMediaItems = sleepEndOfSong.value || partyStops
        partyStopped = false
        // The new player goes by the output picked in the device sheet too, or it plays elsewhere than the sheet says.
        _output.value?.let { s.player.setPreferredAudioDevice(it) }
        s.player.addListener(this)
        lastPlayWhenReady = s.player.playWhenReady
        refresh(rebuildQueue = true)
        rememberOutput()
        // #610: the hand-over's end (the next song playing, or the blend over) is the engine's to say, not a player event.
        carryJob?.cancel()
        carryJob = scope.launch { c.mixState.carrying.drop(1).collect { refresh() } }
        runPending(s.player)
    }

    private fun runPending(p: ExoPlayer) {
        pending.toList().forEach { it(p) }
        pending.clear()
        _ready.value = true
    }

    /** Tests only: [p] comes up as the service's player would, and what waited for it runs. */
    @androidx.annotation.VisibleForTesting
    internal fun attachForTest(p: ExoPlayer) { testPlayer = p; runPending(p) }

    /** Follows [MixState.carrying] while a service is attached (#610). */
    private var carryJob: kotlinx.coroutines.Job? = null

    internal fun detach() {
        _ready.value = false
        carryJob?.cancel()
        carryJob = null
        // A recreated service (or a stopped one) has no playback for a countdown timer to belong to: end it,
        // while keeping standalone End-of-song (#864) armed for the new service's player.
        outputReturn.played()
        val keepEndOfSong = _endOfSongOnly.value
        cancelSleepTimer()
        if (keepEndOfSong) {
            _endOfSongOnly.value = true
            _sleepEndOfSong.value = true
        }
        service?.player?.removeListener(this)
        service = null
        listsTimeline = null // its play order holds on to the player
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
    }

    /**
     * Starts the playback service (not just binds to it) so it keeps running as
     * a media service — with its notification and system media controls — after
     * the app leaves the screen.
     */
    private fun ensureStarted() {
        runCatching { context.startService(android.content.Intent(context, PlaybackServices.target(context))) }
    }

    /**
     * 1.8.8 review: commands asked while a new queue waits on its fade-out ([startQueue]), run in order once it has
     * started; null when none is waiting. (A seek asked right after a new queue went to the song fading out.)
     */
    private var heldForQueue: MutableList<(ExoPlayer) -> Unit>? = null

    /** Tests only: what a new queue waits on before it starts (the service's [PlaybackService.newQueueFade]). */
    @androidx.annotation.VisibleForTesting
    internal var testQueueFade: ((() -> Unit) -> Unit)? = null

    private fun withPlayer(block: (ExoPlayer) -> Unit) {
        heldForQueue?.let { it += block; return }
        val p = player
        if (p != null) block(p) else {
            pending += block
            connect()
        }
    }

    fun reportError(msg: String) {
        _errors.tryEmit(msg)
    }

    /** A Radio button's "Radio started", said by the service when the radio's first songs are in. */
    val radioNotice = RadioNotice()

    // ------------------------------------------------------------ Commands

    private val _showPlayer = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Asks the UI to bring the full player up. */
    val showPlayer = _showPlayer.asSharedFlow()

    private var playToken = 0

    /**
     * [rest]: for a long list started from its first page (#356), gives the next page's songs each time it's asked, null
     * when there are no more. They join the queue behind the songs playing ([fillQueue]).
     */
    fun playQueue(listed: List<Song>, startIndex: Int = 0, source: QueueSource, shuffle: Boolean = false, rest: (suspend () -> List<Song>?)? = null) {
        if (listed.isEmpty()) return
        // I6: a file of the phone's remembered under an id it no longer has plays from where it is now.
        val songs = c.localMusic.relinked(listed)
        // Tapping a song already in the queue playing: move to it instead of building the whole list's media sources
        // again. In a long playlist that start held the tap's frame for 20-50 ms (setMediaItems and prepare on the
        // main thread), which is the mini player's first frames. The list is the same one (its title, and its origin
        // when both have one), all of it is in the queue, and the item at the tapped place is the tapped song.
        if (!shuffle) {
            val now = c.queue.source.value
            val sameList = now.title == source.title &&
                (now.originId == null || source.originId == null || now.originId == source.originId)
            val p = player
            val at = startIndex.coerceIn(0, songs.lastIndex)
            if (sameList && p != null && !p.shuffleModeEnabled && p.mediaItemCount >= songs.size) {
                val targetId = songs[at].id
                val found = when {
                    p.getMediaItemAt(at).mediaId == targetId -> at
                    p.shuffleModeEnabled -> (0 until p.mediaItemCount).firstOrNull { p.getMediaItemAt(it).mediaId == targetId } ?: -1
                    else -> -1
                }
                if (found >= 0) {
                    if (now != source) c.queue.source.value = source
                    p.seekToDefaultPosition(found)
                    p.play()
                    return
                }
            }
        }
        // "No repeats this session" (#159): a radio starts without what's been heard, on the song it starts on.
        if (source.kind == QueueKind.RADIO && c.settings.current.behavior.autoplayNoRepeats) {
            val (kept, at) = c.sessionHeard.radioStart(songs, startIndex)
            if (kept.size < songs.size) { startFiltered(kept, at, source, shuffle, rest); return }
        }
        startFiltered(songs, startIndex, source, shuffle, rest)
    }

    private fun startFiltered(songs: List<Song>, startIndex: Int, source: QueueSource, shuffle: Boolean, rest: (suspend () -> List<Song>?)?) {
        // I169: tracks YouTube greys out are left out of a queued list, but the one tapped still tries to play (the stream
        // resolver can often play them), and a list with nothing else in it plays as it is.
        if (songs.any { it.unavailable } && songs.any { !it.unavailable }) {
            val (kept, at) = OfflineQueue.withoutGreyed(songs, startIndex, shuffle) ?: return
            if (kept.size < songs.size) {
                val availRest = rest?.let { r -> suspend { r()?.filter { !it.unavailable } } }
                startFiltered(kept, at, source, shuffle, availRest)
                return
            }
        }
        // C5 (I124, I177): with no network only what plays without one goes in the queue, so play, shuffle and skip never
        // land on a song that would wait for a stream that can't come. Later pages of a long list are filtered the same way.
        // When none of them is on the phone the queue starts as it always did (the player says it's offline), rather
        // than not starting at all.
        if (songs.any { !c.availableOffline(it.id) } && songs.any { c.availableOffline(it.id) } && (!c.network.isOnline() || (c.offlineFirst() && songs.getOrNull(startIndex)?.id != c.playOnceSongId))) {
            val (kept, at) = OfflineQueue.playable(songs, startIndex) { c.availableOffline(it.id) } ?: return
            val offlineRest = rest?.let { r -> suspend { r()?.filter { c.availableOffline(it.id) } } }
            startFiltered(kept, at, source, shuffle, offlineRest)
            return
        }
        // #216: with the explicit filter on, explicit songs don't go in (a tapped one gives way to the next that may play).
        val mode = c.settings.current.behavior.explicitContent
        if (mode != com.prism.music.data.prefs.ExplicitContent.SHOW && songs.any { it.explicit }) {
            val (kept, at) = com.prism.music.data.ExplicitFilter.queue(mode, songs, startIndex) ?: run { reportError(tr(R.string.explicit_none_left)); return }
            if (!shuffle && songs.getOrNull(startIndex)?.explicit == true) reportError(tr(R.string.explicit_skipped))
            startFiltered(kept, at, source, shuffle, rest)
            return
        }
        source.page?.let { c.recentCollections.played(it) }
        val token = ++playToken
        val first = if (shuffle) songs.indices.random() else startIndex.coerceIn(0, songs.lastIndex)
        val tapped = songs[first]
        // I294 (#810): a clean song tapped plays as its explicit copy (same recording) when the switch is on and YouTube
        // has one: one search, kept for the session. A copy found before starts at once; otherwise the lookup gets
        // EXPLICIT_LOOKUP_MS, and when it's slower the clean copy plays (nothing waits on a slow network).
        if (SongVersions.looksForExplicit(tapped, c.settings.current.behavior.preferExplicit, mode, c.network.isOnline(), c.availableOffline(tapped.id))) {
            if (explicitCopies.containsKey(tapped.id)) {
                startResolved(withCopy(songs, first, explicitCopies[tapped.id]), first, source, shuffle, rest, token)
                return
            }
            scope.launch {
                val copy = kotlinx.coroutines.withTimeoutOrNull(EXPLICIT_LOOKUP_MS) {
                    SongVersions.preferringExplicit(tapped, true, mode, true, false) { s -> explicitSearch(s) }
                }
                if (token != playToken) return@launch
                startResolved(withCopy(songs, first, copy?.takeIf { it.id != tapped.id }), first, source, shuffle, rest, token)
            }
            return
        }
        startResolved(songs, first, source, shuffle, rest, token)
    }

    private fun withCopy(songs: List<Song>, at: Int, copy: Song?): List<Song> =
        if (copy == null) songs else songs.toMutableList().also { it[at] = copy }

    /** I294: songs' explicit copies found this session (a song with none is kept as null, so it's asked once). */
    private val explicitCopies = HashMap<String, Song?>()

    /** One search of YouTube Music for [song]'s other recordings; keeps what it gives. Null when it didn't answer (asked again next time). */
    private suspend fun explicitSearch(song: Song): List<Song>? {
        val found = withContext(Dispatchers.IO) {
            runCatching { c.ytm.search("${song.title} ${song.primaryArtist}".trim(), com.prism.music.data.innertube.SearchFilter.SONGS).items }.getOrNull()
        }?.filterIsInstance<com.prism.music.data.model.SongItem>()?.map { it.song } ?: return null
        if (explicitCopies.size > 300) explicitCopies.clear()
        explicitCopies[song.id] = SongVersions.explicitSibling(song, found)
        return found
    }

    /** [startFiltered]'s rest: the song to start on is settled ([first] in [songs], with its token). */
    private fun startResolved(songs: List<Song>, first: Int, source: QueueSource, shuffle: Boolean, rest: (suspend () -> List<Song>?)?, token: Int) {
        val tapped = songs[first]
        val everywhere = songsEverywhere()
        // #383: a playlist's videos, as YouTube pairs them with their songs (one request), for when each comes up.
        val pairsFrom = playlistToPair(everywhere, source, c.settings.current.isLoggedIn)
        // Live streams play as they are: they have no "song version" to swap in.
        // I238: a song on the phone starts from its file at once, not after a lookup of its song or video that weak data
        // makes slow (the lookup waits up to 4 s). A video saved on the phone keeps its own way in below.
        val onPhone = c.availableOffline(tapped.id) && !c.downloads.videoSaved(tapped.id)
        val known = if (onPhone && tapped.isVideo) c.plays.songFor(tapped)?.takeIf { c.network.isOnline() || c.availableOffline(it.id) } else null
        // I296 (#810): with "Open videos as songs" a video tapped (a shuffled start too) plays as its song, without its picture.
        val asSong = c.settings.current.behavior.videoAsSong
        if ((shuffle && !asSong) || playsAsItself(tapped, shuffle, everywhere, asSong, onPhone, known != null)) {
            if (pairsFrom != null) scope.launch { pairPlaylist(pairsFrom, tapped.id, source.title) }
            startQueue(songs, first, source, shuffle, null, rest = rest)
            return
        }
        // With the Song / Video switch off the player is audio only (#48): a music video plays as its song, or as
        // the video's sound when it has no song, never with its picture (there'd be no switch to turn it off).
        // "Songs, not videos" everywhere (#80) plays it as its song too, and so does a shuffled start.
        // On mobile data with "No videos on mobile data" (#281) too, unless the picture's kept on the phone.
        val audioOnly = videoAudioOnly(c.settings.current.showVideoSwitch, everywhere, shuffle, asSong, VideoOnData.off(c) && !c.downloads.videoSaved(tapped.id))
        // A music video or live performance opens as the song it's of, already showing the video (the Song button then
        // plays the track itself). With no song to match, the video plays as it is. The match is kept ([videoSongs]), so
        // the next play of it starts at once.
        if (!audioOnly) _showPlayer.tryEmit(Unit)
        // Known to have no separate song: it plays as the video it is, at once (no search waited on).
        if (tapped.id in noSongFor) {
            if (pairsFrom != null) scope.launch { pairPlaylist(pairsFrom, tapped.id, source.title) }
            startQueue(songs, first, source, shuffle, tapped.id.takeUnless { audioOnly }, rest = rest)
            return
        }
        scope.launch {
            // The matches kept from before: a video known to be of no separate song starts as itself at once, and one
            // whose song is known skips the search (the wait is only on the first tap after a start).
            if (!matchesLoaded.isCompleted) matchesLoaded.await()
            if (tapped.id in noSongFor) {
                if (pairsFrom != null) pairPlaylist(pairsFrom, tapped.id, source.title)
                if (token == playToken) startQueue(songs, first, source, shuffle, tapped.id.takeUnless { audioOnly }, rest = rest)
                return@launch
            }
            // The playlist's own pairing first (a playlist from Home: Prism's title search missed half of #383's).
            val started = android.os.SystemClock.elapsedRealtime()
            // With the song already known the playlist's pairing is for later rows only: nothing waits for it (I238).
            var paired = false
            if (pairsFrom != null) {
                if (known == null) paired = pairPlaylist(pairsFrom, tapped.id, source.title)
                else scope.launch { pairPlaylist(pairsFrom, tapped.id, source.title) }
            }
            // I320 (#588): when pairPlaylist already queried YouTube's watch queue for this video and found no pairing,
            // skip the redundant next() round-trip in songForVideo so the remaining timeout goes straight to search.
            val song = songFor(tapped, (4_000 - (android.os.SystemClock.elapsedRealtime() - started)).coerceAtLeast(500), usePairing = !paired)
            if (token != playToken) return@launch
            val list = if (song == null) songs else songs.toMutableList().also { it[first] = song }
            startQueue(list, first, source, shuffle, tapped.id.takeUnless { audioOnly }, rest = rest)
            if (song == null) scope.launch {
                // It wasn't matched in time, so this one plays as the video. Look again once it's under way, only to
                // remember the song: the next play of it then starts at once instead of waiting on the same search.
                kotlinx.coroutines.withTimeoutOrNull(2_000) { isPlaying.first { it } }
                if (token == playToken) songFor(tapped, 8_000)?.let { c.warmUp(it.id, cellular = c.settings.current.preloadCellular) }
            }
        }
    }

    /**
     * Holds a place for a queue still being looked up (a long press's Play or Shuffle, #356). [stillStarting] says no
     * once something else was played or the queue stopped meanwhile: that wins, and the lookup's songs aren't played.
     * The queue playing carries on as it was until there's a new one ([fillQueue] included): the lookup may come to nothing.
     */
    fun queueStarting(): Int = ++playToken
    fun stillStarting(token: Int) = token == playToken

    /** The job adding a long list's later pages to the queue (#356), or a shuffled queue's rest (1.1.1). */
    private var fill: kotlinx.coroutines.Job? = null

    /** What the last queue start built before playback could begin (tests read it; see [startQueue]). */
    internal data class QueueStart(val songs: Int, val builtBeforePlay: Int, val shuffled: Boolean, val ms: Long)

    @androidx.annotation.VisibleForTesting
    internal var lastQueueStart: QueueStart? = null

    private fun stopFill() {
        fill?.cancel()
        fill = null
        c.queue.filling = false
    }

    /**
     * Adds what [rest] gives to the queue behind the playing song: the rest of a long list, started from its first page
     * so nothing waits on the whole of it (#356). Songs the queue started with ([have]) aren't added twice and the
     * explicit filter applies as it did to them. Stops by itself when the queue is replaced, whoever replaces it: what's
     * started here, a car, a watch or a spoken request. Added a batch at a time, as each one makes the player rebuild
     * its timeline and the UI re-read the whole queue.
     */
    private fun fillQueue(rest: suspend () -> List<Song>?, source: QueueSource, have: List<Song>) {
        stopFill()
        c.queue.filling = true
        val mode = c.settings.current.behavior.explicitContent
        val seen = have.mapTo(HashSet()) { it.id }
        var job: kotlinx.coroutines.Job? = null
        // Not by [playToken], which moves as soon as anything is asked for, even what then fails to load: Prism's own
        // new queues end this with [stopFill], and what replaces the queue from outside changes its source.
        fun wanted() = job?.isActive == true && c.queue.source.value == source
        job = scope.launch {
            try {
                val waiting = ArrayList<Song>()
                while (true) {
                    val page = try {
                        withContext(Dispatchers.IO) { rest() }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // What came so far stays; the queue just ends sooner than the list.
                        AudioDiagnostics.log("queue", "the rest of \"${source.title}\" didn't load: ${e.message}")
                        null
                    } ?: break
                    if (!wanted()) return@launch
                    page.filterTo(waiting) {
                        com.prism.music.data.ExplicitFilter.plays(mode, it) && !c.snoozes.isSnoozed(it) && seen.add(it.id)
                    }
                    if (waiting.size >= FILL_BATCH) { addFilled(waiting, ::wanted); waiting.clear() }
                }
                if (wanted() && waiting.isNotEmpty()) addFilled(waiting, ::wanted)
            } finally {
                if (fill === job) { fill = null; c.queue.filling = false }
            }
            // The list is all in: only now can autoplay (and Smart Shuffle) tell the queue is nearly over.
            if (wanted()) service?.afterQueueFilled()
        }
        fill = job
    }

    /**
     * A part of a long list filling in waits for the player's move under way (opening, closing, a panel's rise or fall)
     * to end: each part changes the player's queue, and the media session answers every change by sending the whole
     * queue to the system again and rebuilding its notification, binder calls on the main thread. In the first seconds
     * after a song started from nothing that was up to 700 calls in one queue close, frames at 15–29 ms. Never longer
     * than [MOVE_WAIT_MS], so a move that never says it ended can't stall the queue. (A test's bare player doesn't wait.)
     */
    private suspend fun betweenMoves() {
        if (service == null || !com.prism.music.ui.FastRefresh.moving.value) return
        kotlinx.coroutines.withTimeoutOrNull(MOVE_WAIT_MS) { com.prism.music.ui.FastRefresh.moving.first { !it } }
    }

    /** [songs] at the end of the queue (before autoplay's suggestions), and shuffled in among what's still to come. */
    private suspend fun addFilled(songs: List<Song>, still: () -> Boolean = { true }) {
        // The file on the phone each is played from, chosen here, off the main thread: the factory then doesn't match
        // (and normalise) every item as it's added, which was 30 ms of a frame for a batch of a long queue.
        val items = withContext(Dispatchers.Default) {
            songs.map { it.toMediaItem(localFile = c.localFileFor(it), localReady = true) }
        }
        if (!still()) return
        val p = player ?: return
        val auto = c.queue.autoplayStart.value
        val at = if (auto in 0..p.mediaItemCount) auto else p.mediaItemCount
        // A little at a time, a frame apart: the whole of a long list going in at once held the main thread up for
        // whichever animation was running when it arrived (the mini player's entrance).
        var insertAt = at
        for (part in items.chunked(FILL_ADD)) {
            betweenMoves()
            if (!still()) return
            p.addMediaItems(insertAt, part)
            insertAt += part.size
            if (service != null) kotlinx.coroutines.delay(16)
        }
        if (auto >= 0) c.queue.autoplayStart.value = auto + items.size
        if (!p.shuffleModeEnabled) return
        val order = p.shuffleOrder as? HistoryShuffleOrder ?: return
        val playing = p.currentMediaItemIndex
        val ahead = playOrder(p).let { o -> o.drop(o.indexOf(playing) + 1) }
        // What the listener lined up with Play next stays next; so does a small buffer of upcoming songs so arriving
        // pages never churn "Next in queue" (or disturb a stream/crossfade already being readied).
        val queued = ahead.takeWhile(p.queuedTest(c.queue.userQueued.value, ahead)).size
        val soon = p.duration > 0 && p.duration - p.currentPosition < SOON_MS
        val keep = queued + maxOf(FILL_KEEP_NEXT, if (soon) 1 else 0)
        p.setShuffleOrder(order.scattered((at until at + items.size).toList(), playing, keep = keep))
    }

    /**
     * A shuffled start's rest (1.1.1): the remaining songs (already pre-shuffled in memory in [startQueue]), made into
     * media items off the main thread and appended strictly closest-in-queue first so "Next in queue" never churns
     * across waves. The first song plays while this runs, so a library's 800 songs aren't built before its first sound.
     */
    private fun fillShuffled(rest: List<Song>, token: Int) {
        if (rest.isEmpty()) {
            c.queue.filling = false
            return
        }
        c.queue.filling = true
        var job: kotlinx.coroutines.Job? = null
        job = scope.launch {
            try {
                // The first song's start and the mini player's slide come first; the rest of a long list joins after.
                // (A test's bare player has no chrome to wait for and no service clock: it fills at once.)
                if (service != null) {
                    kotlinx.coroutines.withTimeoutOrNull(2_000) { isPlaying.first { it } }
                    kotlinx.coroutines.delay(700)
                }
                // Built beside the first song, never before it: the call that started it has already prepared and
                // played, and this runs on the main thread only to put each batch in.
                for (chunk in rest.chunked(FILL_BATCH)) {
                    if (token != playToken) return@launch
                    val items = withContext(Dispatchers.Default) {
                        chunk.map { it.toMediaItem(localFile = c.localFileFor(it), localReady = true) }
                    }
                    if (token != playToken) return@launch
                    val p = player ?: return@launch
                    for (part in items.chunked(FILL_ADD)) {
                        betweenMoves()
                        if (token != playToken) return@launch
                        val auto = c.queue.autoplayStart.value
                        val at = if (auto in 0..p.mediaItemCount) auto else p.mediaItemCount
                        p.addMediaItems(at, part)
                        if (auto >= 0) c.queue.autoplayStart.value = auto + part.size
                        if (service != null) kotlinx.coroutines.delay(16)
                    }
                }
            } finally {
                if (fill === job) { fill = null; c.queue.filling = false }
            }
            if (token == playToken) service?.afterQueueFilled()
        }
        fill = job
    }

    /** Settings → Playback → "Songs, not videos" → Everywhere (#80). */
    fun songsEverywhere(): Boolean = c.settings.current.let { it.radioSongsOnly && it.songsEverywhere }

    /**
     * #383 (1.8.3): the playlist's watch queue, asked once, with YouTube's own song for each of its music videos: kept
     * with the other pairings ([com.prism.music.data.meta.PlaysAs]), so each video plays as its song when it comes up
     * (signed out YouTube pairs nothing there, and the title search alone missed many: Telugu film songs whose videos
     * are a label's uploads). 1.8.7: YouTube's own pairing stands over a title search's from earlier.
     */
    private suspend fun pairPlaylist(playlistId: String, startId: String, title: String): Boolean {
        val pairs = kotlinx.coroutines.withTimeoutOrNull(2_500) {
            runCatching { withContext(Dispatchers.IO) { c.ytm.next(startId, playlistId).videoSongs() } }.getOrNull()
        } ?: return false
        c.plays.learnAll(pairs.toList(), com.prism.music.data.meta.PairSource.PLAYLIST)
        AudioDiagnostics.log("queue", "\"$title\": YouTube pairs ${pairs.size} of its videos with their songs")
        return true
    }

    companion object {
        /**
         * I296 (1.8.9.6, #810): a tapped item plays as it is (not swapped for its song) when it isn't a music video, is live
         * or an episode, is on the phone with no known song, or the start is shuffled (unless Songs everywhere, or "Open
         * videos as songs" is on).
         */
        internal fun playsAsItself(tapped: Song, shuffle: Boolean, everywhere: Boolean, videoAsSong: Boolean, onPhone: Boolean, songKnown: Boolean): Boolean =
            (shuffle && !everywhere && !videoAsSong) || !tapped.isVideo || tapped.isLive || tapped.isEpisode || (onPhone && !songKnown)

        /** I296: a video swapped for its song plays audio only: Song / Video switch off, Songs everywhere, shuffled, "Open videos as songs", or no videos on mobile data. */
        internal fun videoAudioOnly(showVideoSwitch: Boolean, everywhere: Boolean, shuffle: Boolean, videoAsSong: Boolean, noVideoOnData: Boolean): Boolean =
            !showVideoSwitch || everywhere || shuffle || videoAsSong || noVideoOnData

        /** The playlist whose pairing is asked for ([pairPlaylist]): Everywhere, signed in, a playlist queue. */
        internal fun playlistToPair(everywhere: Boolean, source: QueueSource, signedIn: Boolean): String? =
            source.originId?.removePrefix("VL")?.takeIf { everywhere && signedIn && source.kind == QueueKind.PLAYLIST && it.isNotBlank() }
    }

    /** Lookups running right now, by video id, so a tap and a screen's prefetch don't search twice. */
    private val matchingSongs = java.util.concurrent.ConcurrentHashMap<String, Deferred<Song?>>()

    /**
     * Videos with no separate song of their own (the lookup answered, and answered nothing): they play as the video
     * they are, and a tap doesn't wait on the same search again. Not kept when the lookup itself failed (no network).
     */
    private val noSongFor = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Whether [videoId] is known to have no separate song (a video that plays as itself). */
    fun hasNoSongVersion(videoId: String): Boolean = videoId in noSongFor

    /** When the library's videos were last got ready by the once-a-day run ([prepareLibraryVideosByItself]). */
    private val videoPreparePrefs = context.getSharedPreferences("video_prepare", Context.MODE_PRIVATE)

    /**
     * Videos the table already answers for, with the song they're of ([knownSongs]) or that they're of none
     * ([noSongFor]): the ids alone, read once at start, so a tap after a restart doesn't search what's already known.
     * The songs themselves aren't decoded here: a library's worth of them at every start was tens of MB of memory the
     * phone needed for the player (and for a backup), so [songFor] reads the one row it's asked about.
     */
    private val knownSongs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Which videos the table answers for, and the id of each song's own video, read at start; the songs' text is read
     * as they're played. Kept as a [Deferred] so [songFor] can wait for it rather than searching what's already known.
     */
    private val matchesLoaded: Deferred<Unit> = scope.async(Dispatchers.IO) {
        // A restore's matches (they travel with the library, apart from the database): put in first, read back below.
        Backup.readPendingVideoSongs(context.filesDir)?.let { rows ->
            rows.chunked(500).forEach { chunk -> runCatching { c.db.videoSongs().putAll(chunk) } }
        }
        runCatching { c.db.videoSongs().ids() }.getOrNull().orEmpty().forEach { row ->
            // A song's own video is what its "Video" button offers: the pair itself is two ids, so it's kept for all.
            row.songId?.let { songId -> c.queue.counterparts.putIfAbsent(songId, row.videoId) }
            if (row.songId == null) noSongFor.add(row.videoId) else knownSongs.add(row.videoId)
        }
    }

    init {
        // Once a day by itself, after the matches are in so it reuses them; it waits for the library to be read.
        scope.launch(Dispatchers.IO) {
            matchesLoaded.await()
            prepareLibraryVideosByItself()
        }
    }

    /**
     * Remembers (and keeps for next time) what [videoId] was found to be of: [song], or null for a video that's of no
     * separate song. Suspends for the database write: call it off the main thread.
     */
    private suspend fun rememberVideoSong(videoId: String, song: Song?) {
        knownSongs.remove(videoId)
        if (song == null) noSongFor.add(videoId) else {
            noSongFor.remove(videoId)
            c.plays.learn(videoId, song, com.prism.music.data.meta.PairSource.VIDEO_MATCH)
            c.queue.counterparts[song.id] = videoId
            noteVideoSongForLists(videoId, song)
        }
        runCatching {
            c.db.videoSongs().put(
                VideoSongEntity(
                    videoId = videoId,
                    songId = song?.id,
                    songJson = song?.let { InnerTube.json.encodeToString(Song.serializer(), it) },
                    checkedAt = System.currentTimeMillis(),
                )
            )
        }
    }

    /**
     * A found pair is what lists show from now on — found while scrolling, playing, preparing or pairing a playlist
     * alike, so nothing has to be done by hand for it — and, with "Songs, not videos: Everywhere", what its download
     * follows.
     */
    private fun noteVideoSongForLists(videoId: String, song: Song) {
        c.videoListSongs.put(videoId, song)
        if (songsEverywhere()) c.downloads.videoPlaysAs(videoId, song.id)
    }

    /**
     * Gets the library's music videos ready by itself once a day (Settings' "Update music videos" is the same walk, by
     * hand): the matches are kept anyway, this re-resolves their stream addresses, which YouTube only honours for about
     * an hour. On mobile data only with Settings → Load ahead on mobile data, as that's the part that spends data. Waits
     * for the library to be read.
     */
    private suspend fun prepareLibraryVideosByItself() {
        // Data saver on mobile data pauses this background walk, as it pauses other syncs and prefetches.
        if (c.dataSaving()) return
        val videos = c.library.liked.first { it.isNotEmpty() }
            .filter { it.isVideo && !it.isLive && !it.isEpisode && !it.isLocal && !it.isRss }
        if (videos.isEmpty() || c.videoWalk.running.value) return
        val metered = c.network.isMeteredNow()
        if (metered && !c.settings.current.preloadCellular) return
        if (System.currentTimeMillis() - videoPreparePrefs.getLong("preparedAt", 0L) < VIDEO_PREPARE_EVERY_MS) return
        // A walk of the listener's, running or stopped part-way, is theirs: a start now would take its place (and its count).
        if (c.videoWalk.running.value || (c.videoWalk.progress.value != null && c.videoWalk.listeners)) return
        videoPreparePrefs.edit().putLong("preparedAt", System.currentTimeMillis()).apply()
        c.videoWalk.start(videos)
    }

    /**
     * Gets a music video's song ready while its row is on screen (Settings → Load ahead's mobile-data choice applies),
     * so a tap starts as the song at once rather than waiting on the search. Not beside a song that's loading.
     */
    fun prefetchSongFor(video: Song) {
        if (!video.isVideo || video.isLive || video.isEpisode || video.isLocal) return
        // Data saver on mobile data pauses this prefetch; the song is still found when the row is tapped.
        if (c.dataSaving()) return
        if (c.plays.songFor(video) != null || matchingSongs.containsKey(video.id)) return
        scope.launch(Dispatchers.IO) {
            // The match alone doesn't make the sound ready: its stream is resolved too (and its start saved on Wi-Fi, or
            // on mobile data when Load ahead allows it). [warmUp] keeps off the song that's loading, and on mobile data
            // stops after the address is known, so this costs no audio data there. A video with no song of its own gets
            // its own sound ready, so it can play at once too.
            val song = songFor(video, 8_000)
            val id = song?.id ?: video.id
            // Downloaded (or a whole cached song): the player reads it from the phone, so there's nothing to get ready.
            if (c.availableOffline(id)) return@launch
            c.warmUp(id, cellular = c.settings.current.preloadCellular)
        }
    }

    /**
     * "Prepare this video" (a video's menu): finds the song it's of and gets its sound ready now, on any network, so
     * the next tap plays it at once. [done] says whether both the match and its stream were got.
     */
    fun prepareVideoSong(video: Song, done: (Boolean) -> Unit) {
        if (!video.isVideo || video.isLive || video.isEpisode || video.isLocal) { done(false); return }
        scope.launch {
            // No separate song: the video plays as itself, so get its own sound ready instead.
            val id = songFor(video, 20_000)?.id ?: video.id
            // Downloaded, a file on the phone, or a whole cached song: it already starts at once, with no address.
            if (withContext(Dispatchers.IO) { c.availableOffline(id) }) { done(true); return@launch }
            // An explicit prepare may cache the start even on mobile data; it's the listener asking.
            val ok = runCatching { withContext(Dispatchers.IO) { c.streams.resolve(id) } }.isSuccess
            if (ok) runCatching { withContext(Dispatchers.IO) { c.warmUp(id, cellular = true) } }
            done(ok)
        }
    }

    /**
     * The song a music video plays as: the pairing [com.prism.music.data.meta.PlaysAs] knows (kept on the phone since
     * 1.8.7, whoever learned it), else the one [YouTubeMusic.songForVideo] finds, kept there; the video becomes the song's
     * counterpart (its Video button). Null when the listener picked a version for the video (it plays as itself, with the
     * pick), when there's none, or it took longer than [timeoutMs].
     */
    suspend fun songFor(video: Song, timeoutMs: Long = 8_000, usePairing: Boolean = true): Song? =
        c.plays.songForVideo(video) {
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                runCatching { kotlinx.coroutines.withContext(Dispatchers.IO) { c.ytm.songForVideo(video, usePairing = usePairing) } }.getOrNull()
            }
        }?.also { c.queue.counterparts[it.id] = video.id }

    private fun startQueue(songs: List<Song>, startIndex: Int, source: QueueSource, shuffle: Boolean, startVideo: String?, startMs: Long = 0, rest: (suspend () -> List<Song>?)? = null) {
        stopFill()
        // Before the player starts: autoplay would otherwise see a short first page as a queue nearly over.
        c.queue.filling = rest != null
        val token = playToken
        // DJ mode is for the queue it was turned on in; "Play as a DJ set" turns it on for the new one.
        val dj = djNext && !shuffle
        djNext = false
        c.dj.setOn(false)
        // A new queue starts as plain shuffle (or none); Smart Shuffle is turned on per queue. With "Keep shuffle on for
        // the next list" (#416) a list takes over what the queue before it had, Smart Shuffle too ([carryShuffle], below).
        val wasSmart = c.queue.smartShuffle.value
        // Q3 (1.8.8.5, #604): a song tapped on the page of the list playing shuffled keeps it shuffled, from that song.
        val sameList = sameList(c.queue.source.value, source)
        // I24 (1.8.8.5): with "Next, in the order added", the songs the listener queued that haven't played stay, right
        // after the new list's first song (they used to go with the old queue).
        val kept = keptQueued()
        c.queue.smartShuffle.value = false
        c.queue.smartPicks.value = emptySet()
        val previousSource = c.queue.source.value
        c.queue.source.value = source
        c.queue.autoplayContinuation = null
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        ensureStarted()
        // 1.8.8: with "Blend when I skip" on, the song playing fades out over 200 ms before the new queue takes over.
        // Whatever is asked after this (a seek into the new queue, say) waits for it to start, and then runs in order.
        startOrHold { p -> startNow(p, songs, startIndex, source, shuffle, startVideo, startMs, rest, dj, wasSmart, token, sameList, kept, previousSource) }
    }

    /** I24: the listener's queued songs still to come that a new list keeps ([QueueEdit.keptForNewList]); none as Prism comes. */
    private fun keptQueued(): List<Song> {
        if (c.settings.current.behavior.addToQueue != com.prism.music.data.prefs.AddToQueue.NEXT_IN_ORDER) return emptyList()
        val p = player ?: return emptyList()
        if (p.mediaItemCount == 0) return emptyList()
        val queued = c.queue.userQueued.value
        if (queued.isEmpty()) return emptyList()
        val order = playOrder(p)
        val ahead = order.drop(order.indexOf(p.currentMediaItemIndex) + 1)
        return QueueEdit.keptForNewList(ahead, p.queuedTest(queued, ahead)).mapNotNull { p.getMediaItemAt(it).toSong() }
    }

    /** [start] on the player, after the service's fade-out when it makes one; later commands are held until it has run. */
    private fun startOrHold(start: (ExoPlayer) -> Unit) {
        val p = player
        val fade = testQueueFade ?: service?.let { s -> { action: () -> Unit -> s.newQueueFade(action) } }
        if (p == null || fade == null) { withPlayer(start); return }
        // A new queue overtaking one still waiting (its fade-out cut short): what was asked after that one runs now,
        // on the player as it is (as it always did), before this queue starts.
        heldForQueue?.let { release(it, p) }
        val held = mutableListOf<(ExoPlayer) -> Unit>()
        heldForQueue = held
        var started = false
        try {
            fade {
                started = true
                try { start(player ?: p) } finally { release(held, p) }
            }
        } catch (e: Throwable) {
            // The fade failed without starting the queue: nothing stays held behind it.
            if (!started) release(held, p)
            throw e
        }
    }

    /** Runs what [held] kept, in order, once (and no longer holds what comes next behind it). */
    private fun release(held: MutableList<(ExoPlayer) -> Unit>, p: ExoPlayer) {
        if (heldForQueue === held) heldForQueue = null
        while (held.isNotEmpty()) {
            val block = held.removeAt(0)
            runCatching { block(player ?: p) }.onFailure { e -> AudioDiagnostics.log("queue", "a command after a new queue failed: $e") }
        }
    }

    /** [startQueue]'s change of queue on the player itself (kept apart so a fade-out can come first). */
    private fun startNow(
        p: ExoPlayer, songs: List<Song>, startIndex: Int, source: QueueSource, shuffle: Boolean, startVideo: String?, startMs: Long,
        rest: (suspend () -> List<Song>?)?, dj: Boolean, wasSmart: Boolean, token: Int, sameList: Boolean = false,
        keptQueued: List<Song> = emptyList(), previousSource: QueueSource = c.queue.source.value,
    ) {
        run {
            // Whatever Autoplay was still finding was for the queue going now: this one asks for its own, below.
            service?.dropAutoplay()
            val start = startIndex.coerceIn(0, songs.lastIndex)
            val was = when { !p.shuffleModeEnabled -> ShuffleMode.OFF; wasSmart -> ShuffleMode.SMART; else -> ShuffleMode.SHUFFLE }
            val prefs = c.settings.current.behavior
            val mode = carryShuffle(
                was, prefs.keepShuffle || sameList, startKind(source, songs, start, asVideo = startVideo != null, dj = dj), asked = shuffle,
                prefs.shuffleButton, c.queue.smartAllowed(),
            )
            // 1.8.5: what Prism picks by itself leaves snoozed tracks out. The song a queue starts on is the listener's
            // (a tap, a song just played), so it stays even when snoozed; a shuffle's start wasn't picked, so it gives
            // way too — to another random song: its fallback was the top of the queue, so with tracks snoozed a
            // library's shuffles kept starting near the top, once per snoozed pick. A list with nothing left plays as
            // it is rather than not at all.
            val starting = songs[start]
            val kept = c.snoozes.allowed(songs, keep = starting.takeUnless { shuffle })
            val queue = kept.ifEmpty { songs }
            val first = queue.indexOfFirst { it.id == starting.id }.let { at ->
                when {
                    at >= 0 -> at
                    // The shuffle's pick was a snoozed track: another random song, never the first one there.
                    shuffle -> queue.indices.random()
                    else -> 0
                }
            }
            val shuffled = mode != ShuffleMode.OFF
            // Offline, the song a queue would start on may not be on the phone. In the app (a service is attached) the
            // queue starts on the nearest one that is, so the first sound isn't a request that can't go anywhere; the
            // queue keeps every song, and [PlaybackService] passes over the rest as they come. Tests drive a bare
            // player with no service attached, and start exactly where they ask.
            val offlineStart = if ((service != null && (!c.network.isOnline() || c.offlineFirst())) || testOffline)
                OfflineQueue.start(queue, first, shuffle, playable = { c.availableOfflineOrUnknown(it.id) || it.id == c.playOnceSongId }) else first
            if (offlineStart == null) {
                // Nothing in the list is on the phone: the queue playing (if any) carries on as it was, with its own
                // source back, rather than this failed start leaving its name on it.
                c.queue.source.value = previousSource
                c.queue.filling = false
                c.player.reportError(tr(R.string.you_re_offline_and_this_song))
                return@run
            }
            // It starts on another song because the one asked for isn't on the phone: say so, rather than quietly
            // starting something else.
            if (!shuffle && offlineStart != first) c.player.reportError(
                tr(R.string.moving_on_after_refusal, queue[first].title, tr(R.string.you_re_offline_and_this_song)),
            )
            val playAt = offlineStart
            // A long list (Downloads can hold thousands, the library hundreds) isn't made into media items on the main
            // thread before the first sound: the picked song and a few after it start, and the rest joins once it's
            // under way. A shuffled queue pre-shuffles the remaining Song references in memory first so both the initial
            // window and later waves populate strictly closest-in-queue first without churning "Next in queue".
            val fastStart = !shuffled && rest == null && queue.size > FAST_START_AT
            val fastShuffle = shuffled && rest == null && queue.size > FAST_START_AT
            c.queue.filling = rest != null || fastShuffle || fastStart
            p.shuffleModeEnabled = shuffled
            val built = android.os.SystemClock.elapsedRealtime()
            val keep = keptQueued.filter { it.id != queue[playAt].id }
            val listed = if (keep.isEmpty()) queue.indices.toList()
                else QueueEdit.listBesideKept(queue.map { it.id }, playAt, keep.mapTo(HashSet()) { it.id }, shuffled)
            val list = listed.map { queue[it] }
            val listPlayAt = listed.indexOf(playAt).coerceAtLeast(0)
            val restShuffled: List<Song>
            val items: List<androidx.media3.common.MediaItem>
            val at: Int
            val to: Int
            if (fastShuffle) {
                val remaining = ArrayList<Song>(list.size - 1).apply {
                    if (listPlayAt > 0) addAll(list.subList(0, listPlayAt))
                    if (listPlayAt + 1 < list.size) addAll(list.subList(listPlayAt + 1, list.size))
                    shuffle()
                }
                val initial = ArrayList<Song>(1 + FAST_START_AFTER).apply {
                    add(list[listPlayAt])
                    addAll(remaining.take(FAST_START_AFTER))
                }
                restShuffled = remaining.drop(FAST_START_AFTER)
                at = 0
                to = initial.size
                items = initial.mapIndexed { i, s -> s.toMediaItem(if (i == 0 && playAt == first) startVideo else null) }
            } else {
                restShuffled = emptyList()
                val from = if (fastStart) listPlayAt else 0
                to = if (fastStart) (listPlayAt + FAST_START_AFTER + 1).coerceAtMost(list.size) else list.size
                at = listPlayAt - from
                items = list.subList(from, to).mapIndexed { i, s -> s.toMediaItem(if (i == at && playAt == first) startVideo else null) }
            }
            // #845: the player opens on it, so its picture is loaded with its sound.
            if (startVideo != null) service?.expectPicture()
            p.setMediaItems(items, at, startMs.coerceAtLeast(0))
            lastQueueStart = QueueStart(queue.size, items.size, shuffled, android.os.SystemClock.elapsedRealtime() - built)
            AudioDiagnostics.log(
                "queue",
                (if (fastShuffle) "shuffle " else "") + "${queue.size} songs: ${items.size} items in ${lastQueueStart!!.ms} ms before play",
            )
            // The song it starts on first, the rest in a new order. For fastShuffle the items are already in their final
            // shuffled order, so the shuffle order walks 0, 1, 2, ... as each wave appends to the tail.
            if (fastShuffle) p.setShuffleOrder(HistoryShuffleOrder(IntArray(items.size) { it }) { p.currentMediaItemIndex })
            else if (shuffled) reshuffle(p)
            // I24: the listener's queued songs next, in their order, then the list.
            if (keep.isNotEmpty()) insertQueued(p, p.currentMediaItemIndex + 1, keep)
            p.prepare()
            p.play()
            if (fastShuffle) fillShuffled(restShuffled, token)
            else if (fastStart) fillAround(queue, playAt, to - playAt, token)
            if (mode == ShuffleMode.SMART) {
                c.queue.smartShuffle.value = true
                // Its picks now: the service's Smart Shuffle collector never saw it go off and on again above.
                c.queue.smartStarted.value++
            }
            service?.maybeAutoplay()
            if (dj) c.dj.setOn(true)
            // The list's later pages don't bring a kept song in again either.
            if (rest != null && token == playToken) fillQueue(rest, source, queue + keep)
        }
    }

    /**
     * The songs either side of a long list's first few ([startQueue]'s fast start): made into media items off the main
     * thread once the picked song is playing (so the filling never slows its start), then put before and after it. Its
     * own place doesn't move.
     */
    private fun fillAround(all: List<Song>, start: Int, started: Int, token: Int) {
        val headEnd = start.coerceIn(0, all.size)
        val tailFrom = (start + started).coerceIn(headEnd, all.size)
        if (headEnd <= 0 && tailFrom >= all.size) {
            c.queue.filling = false
            return
        }
        c.queue.filling = true
        var job: kotlinx.coroutines.Job? = null
        job = scope.launch {
            try {
                // The first sound first: eight hundred songs made into items beside it was time it spent waiting.
                // And the mini player's slide (and anything else entering with the first song) is over before the rest of
                // the list starts joining in. (A test's bare player has no chrome to wait for and no service clock.)
                if (service != null) {
                    kotlinx.coroutines.withTimeoutOrNull(2_000) { isPlaying.first { it } }
                    kotlinx.coroutines.delay(700)
                }
                // Populate upcoming songs (tail) first closest-to-farthest, then already-played songs (head) backward.
                if (tailFrom < all.size) {
                    for (chunk in all.subList(tailFrom, all.size).chunked(FILL_BATCH)) {
                        if (token != playToken) return@launch
                        val tail = withContext(Dispatchers.Default) {
                            chunk.map { it.toMediaItem(localFile = c.localFileFor(it), localReady = true) }
                        }
                        if (token != playToken) return@launch
                        val p = player ?: return@launch
                        for (part in tail.chunked(FILL_ADD)) {
                            betweenMoves()
                            if (token != playToken) return@launch
                            val auto = c.queue.autoplayStart.value
                            val at = if (auto in 0..p.mediaItemCount) auto else p.mediaItemCount
                            val added = runCatching { p.addMediaItems(at, part) }.isSuccess
                            if (added && auto >= 0) c.queue.autoplayStart.value = auto + part.size
                            if (service != null) kotlinx.coroutines.delay(16)
                        }
                    }
                }
                if (headEnd > 0) {
                    for (chunk in all.subList(0, headEnd).chunked(FILL_BATCH).asReversed()) {
                        if (token != playToken) return@launch
                        val head = withContext(Dispatchers.Default) {
                            chunk.map { it.toMediaItem(localFile = c.localFileFor(it), localReady = true) }
                        }
                        if (token != playToken) return@launch
                        val p = player ?: return@launch
                        for (part in head.chunked(FILL_ADD).asReversed()) {
                            betweenMoves()
                            if (token != playToken) return@launch
                            val added = runCatching { p.addMediaItems(0, part) }.isSuccess
                            if (added && c.queue.autoplayStart.value >= 0) c.queue.autoplayStart.value += part.size
                            if (service != null) kotlinx.coroutines.delay(16)
                        }
                    }
                }
            } finally {
                if (fill === job) { fill = null; c.queue.filling = false }
            }
            if (token == playToken) service?.afterQueueFilled()
        }
        fill = job
    }

    private var djNext = false

    /** Plays [songs] as a DJ set (DJ mode on): from the first, then in the order that blends best (album/playlist menus). */
    fun playDjSet(songs: List<Song>, source: QueueSource) {
        djNext = true
        playQueue(songs, 0, source)
    }

    /** DJ mode on or off for the queue playing (the queue's switch). */
    fun setDjMode(on: Boolean) = withPlayer { p ->
        if (on && p.shuffleModeEnabled) p.shuffleModeEnabled = false
        c.dj.setOn(on)
    }

    /** Plays a lone song; autoplay then continues with similar music. */
    fun playSingle(song: Song) = playQueue(listOf(song), 0, QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id))

    /** [playSingle] from [startMs] in (a recognized song carrying on from what was heard, #215); 0 is the start. */
    fun playSingleFrom(song: Song, startMs: Long) {
        // The explicit filter (#216) has its say the usual way.
        if (startMs <= 0 || (song.explicit && c.settings.current.behavior.explicitContent != com.prism.music.data.prefs.ExplicitContent.SHOW)) { playSingle(song); return }
        ++playToken
        startQueue(listOf(song), 0, QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id), shuffle = false, startVideo = null, startMs = startMs)
    }

    /**
     * A lone song tapped in a list of results (Search's Songs chip, 1.8.8.5 check C50): [playSingle] as Prism comes; with
     * "Plays it now, keeps your queue" ([playTapped]) it plays now and the queue that was coming carries on after it.
     */
    fun playTappedSingle(song: Song) = playTapped(listOf(song), 0, QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id))

    /**
     * Plays [song] from its best part (its most replayed stretch, or its chorus), then on as [playSingle] would.
     * Without one it plays from the start, and says so.
     */
    fun playFromBestPart(song: Song) {
        val token = ++playToken
        scope.launch {
            val start = kotlinx.coroutines.withTimeoutOrNull(5_000) { runCatching { c.bestParts.startMs(song) }.getOrNull() }
            if (token != playToken) return@launch
            if (start == null) reportError(tr(R.string.prism_doesn_t_know_a_best, song.title))
            startQueue(listOf(song), 0, QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id), shuffle = false, startVideo = null, startMs = start ?: 0)
        }
    }

    /**
     * Plays [song] and then a radio of songs like it (YouTube Music's), whether or not Autoplay is on. The song playing
     * now carries on where it is, the radio lined up after it (#292: it started again from the top). [announce]: say
     * "Radio started" once its songs are in ([radioNotice]; the Radio buttons, 1.8.8).
     */
    fun playRadio(song: Song, announce: Boolean = false) {
        val source = QueueSource(QueueKind.RADIO, tr(R.string.radio, song.title), seedId = song.id)
        // Said only for a radio that gets going: not when the explicit filter leaves its first song out ([playable]).
        fun asked() { if (announce) radioNotice.asked(source) }
        val p = player
        if (p == null || p.mediaItemCount == 0 || heldForQueue != null) { asked(); playQueue(listOf(song), 0, source); return }
        val other = p.currentMediaItem?.mediaId != song.id
        // A video goes through playQueue, which finds its song version first (and so starts the queue afresh).
        if (other && song.isVideo && !song.isLive && !song.isEpisode) { asked(); playQueue(listOf(song), 0, source); return }
        val start = if (other) c.localMusic.relinked(listOf(song)).let { playable(it) ?: return }.first() else null
        asked()
        ++playToken
        stopFill()
        // I197 (#731): "Just played" is what was heard before, in the order heard: shuffled, that's the play order up to
        // the song playing, not the queue's places before it. From another song's menu, the one playing joins it too.
        val order = playOrder(p)
        val now = order.indexOf(p.currentMediaItemIndex).coerceAtLeast(0)
        val heard = order.take(if (other) now + 1 else now).map { p.getMediaItemAt(it) }
        p.shuffleModeEnabled = false
        if (start != null) {
            p.setMediaItems(heard + start.toMediaItem(), heard.size, 0)
        } else {
            val at = p.currentMediaItemIndex
            if (at + 1 < p.mediaItemCount) p.removeMediaItems(at + 1, p.mediaItemCount)
            if (at > 0) p.removeMediaItems(0, at)
            if (heard.isNotEmpty()) p.addMediaItems(0, heard)
        }
        // As a new queue would be: this song and the radio to follow, in order. I197 (#731): what was played before it
        // stays where it is, under "Just played".
        djNext = false
        c.dj.setOn(false)
        c.queue.smartShuffle.value = false
        c.queue.smartPicks.value = emptySet()
        c.queue.source.value = source
        c.queue.autoplayContinuation = null
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        if (!p.isPlaying) { ensureStarted(); if (p.playbackState == Player.STATE_IDLE) p.prepare(); p.play() }
        // An autoplay load still out for the old queue is dropped: the radio asks now rather than wait on it.
        service?.dropAutoplay()
        service?.maybeAutoplay()
    }

    /**
     * A song tapped in a list (Q2, 1.8.8.5, #453). As Prism comes, the list plays from it ([playQueue]); with "Plays it
     * now, keeps your queue" and something playing, it plays now and what was coming carries on after it.
     */
    /** Pending one-time mobile-data play confirmation when offline-first is effective. */
    val confirmMobilePlay = MutableStateFlow<(() -> Unit)?>(null)

    fun playTapped(songs: List<Song>, index: Int, source: QueueSource) {
        val song = songs.getOrNull(index)?.let { c.localMusic.relinked(listOf(it)).first() }
        if (song != null && c.offlineFirst() && !c.availableOffline(song.id) && c.playOnceSongId != song.id) {
            confirmMobilePlay.value = {
                c.playOnceSongId = song.id
                playTapped(songs, index, source)
            }
            return
        }
        val p = player
        val keeps = c.settings.current.behavior.tapSong == com.prism.music.data.prefs.TapSong.KEEPS_THE_QUEUE
        // Nothing playing (or the player not up yet): there's no queue to keep, so the list plays as it always did.
        if (song == null || !keeps || p == null || p.mediaItemCount == 0 || heldForQueue != null) {
            // I96 (1.8.9): with "Keep the order", a song already played of the list playing shuffled just plays again.
            val played = song?.let { playedAgain(it, source) }
            if (played != null) skipTo(played) else playQueue(songs, index, source)
            return
        }
        val allowed = playable(listOf(song)) ?: return
        val chosen = allowed.first()
        // I320 (#588): with "Songs, not videos: Everywhere", swap a known video for its song before jumping to it
        // (the song goes through the explicit filter too).
        val mode = c.settings.current.behavior.explicitContent
        val toPlay = if (songsEverywhere() && com.prism.music.data.meta.PlaysAsRules.canSwap(chosen)) {
            c.plays.songFor(chosen)
                ?.takeIf { c.network.isOnline() || c.availableOffline(it.id) }
                ?.takeIf { com.prism.music.data.ExplicitFilter.plays(mode, it) }
                ?.also { c.queue.counterparts[it.id] = chosen.id } ?: chosen
        } else chosen
        if (p.currentMediaItem?.mediaId.let { it == toPlay.id || it == chosen.id }) {
            if (!p.isPlaying) { if (p.playbackState == Player.STATE_IDLE) p.prepare(); p.play() }
            return
        }
        ++playToken
        if (toPlay.id != chosen.id) {
            // The tapped video is further down the queue: it goes (its song plays now, the rest keeps its order),
            // or its song would play again later as the video.
            val order = playOrder(p)
            order.drop(order.indexOf(p.currentMediaItemIndex) + 1)
                .filter { p.getMediaItemAt(it).mediaId == chosen.id }.sortedDescending().forEach { removeAt(it) }
        }
        // It plays at once: straight after the song heard, blend or not, so that the player's own next is it.
        putNext(p, listOf(toPlay), p.currentMediaItemIndex)
        val next = p.nextMediaItemIndex
        if (next != C.INDEX_UNSET) skipTo(next)
    }

    /**
     * I96: the queue index of [song] among the songs already played, when a tap on it keeps the shuffled order ("Keep the
     * order", [source] is the list playing and it's shuffled); null when the tap should start the list as ever.
     */
    private fun playedAgain(song: Song, source: QueueSource): Int? {
        val p = player ?: return null
        if (c.settings.current.behavior.playedTap != com.prism.music.data.prefs.PlayedTap.KEEP_ORDER) return null
        if (heldForQueue != null || !p.shuffleModeEnabled || !sameList(c.queue.source.value, source)) return null
        val order = playOrder(p)
        val now = order.indexOf(p.currentMediaItemIndex)
        return order.take(now.coerceAtLeast(0)).lastOrNull { p.getMediaItemAt(it).mediaId == song.id }
    }

    fun playNext(song: Song) = playNext(listOf(song), null)

    fun addToQueue(song: Song) = addToQueue(listOf(song), null)

    /** Songs the listener adds go in at [at]; autoplay's suggestions (after them) move along. */
    private fun insertQueued(p: ExoPlayer, at: Int, songs: List<Song>) {
        p.addMediaItems(at, songs.map { it.toMediaItem().withQueuedMark(true) })
        val auto = c.queue.autoplayStart.value
        if (auto >= at) c.queue.autoplayStart.value = auto + songs.size
        c.queue.userQueued.value = c.queue.userQueued.value + songs.map { it.id }
        // Queued by hand: autoplay's taste counts it as a song the listener reaches for.
        c.analysis.noteQueued(songs.map { it.id })
    }

    /**
     * #216: [songs] without the explicit ones when the filter is on (saying so when some were left out); null, having
     * said so, when none is left.
     */
    private fun playable(songs: List<Song>): List<Song>? {
        val avail = songs.filter { !it.unavailable }.ifEmpty { songs }
        val mode = c.settings.current.behavior.explicitContent
        val kept = avail.filter { com.prism.music.data.ExplicitFilter.plays(mode, it) }
        if (kept.isEmpty()) { reportError(tr(R.string.explicit_none_left)); return null }
        if (kept.size < avail.size) reportError(tr(R.string.explicit_skipped))
        return kept
    }

    /**
     * With nothing on, [songs] become the queue: one song as a single (its radio follows), several (songs picked with
     * Select many, which come with no [source], #476: only the first used to play) in their order.
     */
    private fun startWith(songs: List<Song>, source: QueueSource?) {
        if (source == null && songs.size == 1) playSingle(songs.first())
        else playQueue(songs, 0, source ?: QueueSource(QueueKind.OTHER, ""))
    }

    /**
     * Songs (one, or a whole album or playlist) straight after the current song, or played, with nothing on. With
     * "Append to Play Next" on they go at the end of "Next in queue" instead ([appendAfterQueued]).
     */
    fun playNext(songs: List<Song>, source: QueueSource?) {
        if (songs.isEmpty()) return
        val allowed = playable(songs) ?: return
        if (allowed.size < songs.size) return playNext(allowed, source)
        val append = c.settings.current.behavior.appendToPlayNext
        withPlayer { p ->
            if (p.mediaItemCount == 0) {
                startWith(songs, source)
            } else if (append) {
                appendAfterQueued(p, songs)
            } else {
                putNext(p, songs)
            }
        }
    }

    /**
     * The song the queue goes on from: the one playing, or during a skip-blend ("Blend when I skip") the one picked, which
     * the screen already shows while the player is still on the one it leaves. 1.9.1 check: songs added in those seconds
     * went in after the song being left, in front of the one picked, so the player's move jumped past them.
     */
    private fun queueFrom(p: ExoPlayer): Int =
        (testBlendTarget ?: service?.blendTarget())?.takeIf { it in 0 until p.mediaItemCount } ?: p.currentMediaItemIndex

    /** Tests: the place [PlaybackService.blendTarget] would give. */
    internal var testBlendTarget: Int? = null

    /** Shuffled, the [count] songs just put in at [at] play straight after [after], wherever their queue index puts them. */
    private fun playAfter(p: ExoPlayer, after: Int, at: Int, count: Int) {
        if (!p.shuffleModeEnabled) return
        val o = p.shuffleOrder as? HistoryShuffleOrder ?: return
        val placed = o.following(after, (at until at + count).toList())
        if (!placed.sameOrderAs(o)) p.setShuffleOrder(placed)
    }

    /** [songs] straight after the current song (the one at [from]) in the order they play. */
    private fun putNext(p: ExoPlayer, songs: List<Song>, from: Int = queueFrom(p)) {
        // #368: a song already coming up moves up (it used to go in a second time). Next already: nothing moves,
        // so a stream or a blend being got ready for it carries on.
        val order = playOrder(p)
        val playing = p.currentMediaItemIndex
        // Going back with a blend, the song being left is ahead of the one picked: it's still heard, so it never moves.
        val coming = order.drop(order.indexOf(from) + 1)
        val ahead = coming.filter { it != playing }
        val aheadIds = ahead.map { p.getMediaItemAt(it).mediaId }
        val ids = songs.map { it.id }
        if (coming.take(ids.size).map { p.getMediaItemAt(it).mediaId } == ids) {
            c.queue.userQueued.value = c.queue.userQueued.value + ids
            coming.take(ids.size).forEach { markIfCopied(p, it) }
            return
        }
        val moving = QueueEdit.copiesMovingUp(aheadIds, ids).map { ahead[it] }.sortedDescending()
        moving.forEach { removeAt(it) }
        val after = from - moving.count { it < from }
        insertQueued(p, after + 1, songs)
        if (from != playing) playAfter(p, after, after + 1, songs.size)
    }

    /**
     * "Append to Play Next": [songs] go at the end of "Next in queue", after the listener's own songs and before the
     * list's, instead of straight after the one playing, so several Play nexts keep the order they were tapped in.
     * #368 still holds: a copy already coming up moves there rather than going in twice. With nothing queued they are
     * still next, so the first Play next lands where it always did.
     */
    private fun appendAfterQueued(p: ExoPlayer, songs: List<Song>) {
        val ids = songs.map { it.id }
        val order = playOrder(p)
        val cur = order.indexOf(p.currentMediaItemIndex)
        val ahead = if (cur >= 0) order.drop(cur + 1) else emptyList()
        val aheadIds = ahead.map { p.getMediaItemAt(it).mediaId }
        // Already where they'd go — the end of Next in queue, or (none queued yet) right after the playing song:
        // nothing moves, so a stream or a blend being got ready for them carries on (#368).
        val run = queuedEnd(p).second
        if (run.size >= ids.size && run.subList(run.size - ids.size, run.size) == ids ||
            aheadIds.drop(run.size).take(ids.size) == ids
        ) {
            c.queue.userQueued.value = c.queue.userQueued.value + ids
            return
        }
        if (cur >= 0) {
            QueueEdit.copiesMovingUp(aheadIds, ids).map { ahead[it] }.sortedDescending().forEach { removeAt(it) }
        }
        val at = queuedEnd(p).first + 1
        val shuffle = p.shuffleOrder as? HistoryShuffleOrder
        insertQueued(p, at, songs)
        // Media3's shuffle slots a song added anywhere but straight after the playing one at a random place: while
        // shuffled, put these after the song they follow in play order instead.
        if (p.shuffleModeEnabled && shuffle != null) p.setShuffleOrder(shuffle.insertedAfter(at, songs.size, at - 1))
    }

    /**
     * Where "Next in queue" ends: the media index of its last song (the playing song when none of the listener's own
     * are coming up), and those songs' ids in play order.
     */
    private fun queuedEnd(p: ExoPlayer): Pair<Int, List<String>> {
        var anchor = p.currentMediaItemIndex
        val run = ArrayList<String>()
        val order = playOrder(p)
        val cur = order.indexOf(p.currentMediaItemIndex)
        if (cur < 0) return anchor to run
        val queued = c.queue.userQueued.value
        for (i in cur + 1 until order.size) {
            val at = order[i]
            val id = p.getMediaItemAt(at).mediaId
            if (id !in queued) break
            anchor = at
            run += id
        }
        return anchor to run
    }

    /**
     * Songs after what's queued, before autoplay's suggestions (they used to land after those, so a song added
     * to the queue could be a long way off). Played, with nothing on.
     */
    fun addToQueue(songs: List<Song>, source: QueueSource?) {
        if (songs.isEmpty()) return
        val allowed = playable(songs) ?: return
        if (allowed.size < songs.size) return addToQueue(allowed, source)
        withPlayer { p ->
            if (p.mediaItemCount == 0) {
                startWith(songs, source)
            } else {
                val auto = c.queue.autoplayStart.value
                val cur = queueFrom(p)
                val nextInOrder = c.settings.current.behavior.addToQueue == com.prism.music.data.prefs.AddToQueue.NEXT_IN_ORDER
                val inAutoplay = (auto in 0..cur) || (auto < 0 && c.queue.source.value.kind == QueueKind.RADIO)
                if (nextInOrder) {
                    // Q1: the song the add plays straight after (the listener's last queued song coming next, else the playing one).
                    val after = playOrder(p).let { o ->
                        val ahead = o.drop(o.indexOf(cur) + 1)
                        QueueEdit.nextInOrderAfter(ahead, cur, p.queuedTest(c.queue.userQueued.value, ahead))
                    }
                    val at = (after + 1).coerceIn(cur + 1, p.mediaItemCount)
                    insertQueued(p, at, songs)
                    if (p.shuffleModeEnabled) (p.shuffleOrder as? HistoryShuffleOrder)?.let { o ->
                        val placed = o.following(after, (at until at + songs.size).toList())
                        if (!placed.sameOrderAs(o)) p.setShuffleOrder(placed)
                    }
                } else if (p.shuffleModeEnabled) {
                    val shuffle = p.shuffleOrder as? HistoryShuffleOrder
                    val (at, anchor) = when {
                        // Already into autoplay (or a pre-fetched radio): after anything else queued, before the next suggestion.
                        inAutoplay -> {
                            val end = queuedEnd(p).first
                            (end + 1) to end
                        }
                        auto > cur -> {
                            val order = playOrder(p)
                            val curPos = order.indexOf(cur)
                            val firstAutoPos = if (curPos >= 0) (curPos + 1 until order.size).firstOrNull { order[it] >= auto } else null
                            val targetAnchor = when {
                                firstAutoPos != null -> order[firstAutoPos - 1]
                                order.isNotEmpty() -> order.last()
                                else -> cur
                            }
                            minOf(auto, p.mediaItemCount) to targetAnchor
                        }
                        else -> {
                            val order = playOrder(p)
                            p.mediaItemCount to (order.lastOrNull() ?: cur)
                        }
                    }
                    insertQueued(p, at, songs)
                    if (shuffle != null) p.setShuffleOrder(shuffle.insertedAfter(at, songs.size, anchor))
                } else {
                    val at = when {
                        // Already into autoplay's songs (or a pre-fetched radio): after anything else queued, before the next suggestion.
                        inAutoplay -> {
                            var i = cur + 1
                            val mine = p.queuedTest(c.queue.userQueued.value, (cur + 1 until p.mediaItemCount).toList())
                            while (i < p.mediaItemCount && mine(i)) i++
                            i
                        }
                        auto > cur -> minOf(auto, p.mediaItemCount)
                        else -> p.mediaItemCount
                    }
                    insertQueued(p, at, songs)
                }
            }
        }
    }

    /**
     * Listen Together, and a TV playing along with a phone: plays [songs] in order from the one at [index] (the current
     * one first by default), from [positionMs].
     */
    fun follow(songs: List<Song>, positionMs: Long?, title: String, playing: Boolean, index: Int = 0) {
        if (songs.isEmpty()) return
        partyStopped = false
        ++playToken
        stopFill()
        // DJ mode is for the queue it was turned on in: it would sort the host's songs its own way here.
        djNext = false
        c.dj.setOn(false)
        val source = QueueSource(QueueKind.OTHER, title)
        c.queue.source.value = source
        c.queue.autoplayContinuation = null
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        ensureStarted()
        withPlayer { p ->
            // (A service that only came up now has put the saved queue's back.)
            c.queue.source.value = source
            p.shuffleModeEnabled = false
            p.repeatMode = Player.REPEAT_MODE_OFF
            p.setMediaItems(songs.map { it.toMediaItem() }, index.coerceIn(0, songs.lastIndex), positionMs?.coerceAtLeast(0) ?: androidx.media3.common.C.TIME_UNSET)
            p.prepare()
            p.playWhenReady = playing
        }
    }

    /** A navigation voice has the music paused for a moment. */
    val heldForVoice: Boolean get() = service?.heldForVoice == true

    /** The queue there is, saved now: a party by link's songs are about to take its place. (With no player yet, the saved one is it.) */
    fun saveLineUp() {
        val s = service
        if (s != null) s.saveQueue(now = true)
        else player?.let { p -> runCatching { writeAtomically(java.io.File(context.filesDir, "queue.json"), queueTextOf(p, c.queue)()) } }
    }

    /** Whether the saved queue [text] has anything in it. */
    fun hasSongs(text: String?): Boolean =
        text != null && runCatching { com.prism.music.data.innertube.InnerTube.json.decodeFromString(SavedQueue.serializer(), text).songs.isNotEmpty() }.getOrDefault(false)

    /**
     * Puts the saved queue ([text], [saveLineUp]) back where it was, paused (a party by link that has ended or was left); null:
     * there was none. [source]: what it was started from, when that is still known.
     */
    fun bringBack(text: String?, source: QueueSource?) {
        val q = text?.let { runCatching { com.prism.music.data.innertube.InnerTube.json.decodeFromString(SavedQueue.serializer(), it) }.getOrNull() } ?: SavedQueue(emptyList(), 0, 0, "")
        val token = ++playToken
        stopFill()
        withPlayer { p ->
            // (Something else was asked for before the player was there.)
            if (token != playToken) return@withPlayer
            partyStopped = false
            djNext = false
            c.dj.setOn(false)
            c.queue.source.value = source ?: QueueSource(QueueKind.OTHER, q.title)
            c.queue.autoplayContinuation = null
            p.playWhenReady = false
            if (q.songs.isEmpty()) {
                p.stop()
                p.clearMediaItems()
                p.shuffleModeEnabled = q.shuffle
                p.repeatMode = q.repeat.coerceIn(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL)
                return@withPlayer
            }
            p.setMediaItems(queueItems(q.songs, q.marked.toSet()), q.index.coerceIn(0, q.songs.lastIndex), q.positionMs.coerceAtLeast(0))
            val shuffled = q.shuffle && q.shuffleOrder.size == q.songs.size && q.shuffleOrder.sorted() == q.songs.indices.toList()
            if (shuffled) p.setShuffleOrder(HistoryShuffleOrder(q.shuffleOrder.toIntArray()) { p.currentMediaItemIndex })
            p.shuffleModeEnabled = shuffled
            p.repeatMode = q.repeat.coerceIn(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL)
            c.queue.autoplayStart.value = q.autoplayStart.takeIf { it in 0..q.songs.size } ?: -1
            c.queue.userQueued.value = q.queued.toSet()
            c.queue.smartPicks.value = q.smartPicks.toSet()
            p.prepare()
        }
    }

    /**
     * First steps (1.8.8, plan-tour.md D12): [song] in the mini player, paused, as if it had been tapped and paused at
     * once (its Play plays it, then autoplay as after any song tapped).
     */
    fun cue(song: Song) {
        ++playToken
        stopFill()
        djNext = false
        c.dj.setOn(false)
        c.queue.source.value = QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id)
        c.queue.autoplayContinuation = null
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        ensureStarted()
        withPlayer { p ->
            p.setMediaItems(listOf(song.toMediaItem()), 0, 0)
            p.prepare()
            p.playWhenReady = false
        }
    }

    /**
     * Prism Connect handoff: another device's playback continues here, the whole queue from the same song and place,
     * in the same play order ([order]: queue indices as they play; null when not shuffled) and repeat mode. What comes
     * back says whether it's heard yet, and gives it up; null when there's nothing to play.
     */
    fun takeOver(songs: List<Song>, index: Int, positionMs: Long, playing: Boolean, order: List<Int>?, repeat: Int, title: String): TakeOver? {
        if (songs.isEmpty()) return null
        val asked = TakeOver(++playToken)
        stopFill()
        djNext = false
        c.dj.setOn(false)
        c.queue.smartShuffle.value = false
        c.queue.smartPicks.value = emptySet()
        c.queue.source.value = QueueSource(QueueKind.OTHER, title)
        c.queue.autoplayContinuation = null
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        ensureStarted()
        withPlayer { p ->
            if (asked.over) return@withPlayer
            asked.begin()
            val start = index.coerceIn(0, songs.lastIndex)
            p.setMediaItems(songs.map { it.toMediaItem() }, start, positionMs.coerceAtLeast(0))
            p.repeatMode = repeat.coerceIn(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL)
            val shuffled = order != null && order.size == songs.size && order.sorted() == songs.indices.toList()
            if (shuffled) p.setShuffleOrder(HistoryShuffleOrder(order!!.toIntArray()) { p.currentMediaItemIndex })
            p.shuffleModeEnabled = shuffled
            p.prepare()
            p.playWhenReady = playing
            service?.maybeAutoplay()
        }
        return asked
    }

    /** One [takeOver], until it's heard or given up (the device it came from plays on until then). Main thread. */
    inner class TakeOver internal constructor(private val token: Int) {
        /** The player has it (it may still be coming up, or fading another song out). */
        private var begun = false
        private var begunAt = 0L
        internal var over = false

        internal fun begin() { begun = true; begunAt = android.os.SystemClock.elapsedRealtime() }

        /** Something else was asked to play here since. */
        val overtaken: Boolean get() = token != playToken

        /**
         * Its own music is heard, never the song from before: a new queue leaves the player loading until its song is
         * ready. A Prism TV playing that song counts too (this muted player may load on), once it has said so itself: not
         * one still playing the song from before, nor because Play was pressed here ([castPlays]).
         */
        fun heard(): Boolean = begun && !overtaken && player?.let {
            it.isPlaying || it.playWhenReady && c.castingNow && c.cast.saidToPlay(it.currentMediaItem?.mediaId, begunAt)
        } == true

        /** It won't start here any more, now or later; false when it's heard after all. What was asked since is left alone. */
        fun giveUp(): Boolean {
            if (heard()) return false
            over = true
            if (begun && !overtaken) player?.pause()
            return true
        }
    }

    /** Listen Together: makes what plays after the current song match the host's. */
    fun replaceUpcoming(songs: List<Song>) = withPlayer { p ->
        val idx = p.currentMediaItemIndex
        val have = (idx + 1 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId }
        if (have == songs.map { it.id }) return@withPlayer
        if (idx + 1 < p.mediaItemCount) p.removeMediaItems(idx + 1, p.mediaItemCount)
        p.addMediaItems(songs.map { it.toMediaItem() })
    }

    /** The listener wants it playing (it may still be buffering). */
    val playWhenReady: Boolean get() = player?.playWhenReady ?: false

    /** A play control (Prism's play button, a widget, a remote): the guard takes it as an explicit play. */
    var onPlayFromControl: (() -> Unit)? = null

    fun setPlaying(playing: Boolean) = withPlayer { p ->
        if (playing) {
            onPlayFromControl?.invoke()
            ensureStarted()
            if (p.playbackState == Player.STATE_IDLE) p.prepare()
            p.play()
        } else { p.pause(); service?.listenerPaused() }
    }

    /** Takes everything that plays after the current song out of the queue (shuffled: by the play order, not the list's). */
    fun clearUpcoming() = withPlayer { p ->
        stopFill()
        val order = playOrder(p)
        takeOut(p, order.drop(order.indexOf(p.currentMediaItemIndex) + 1))
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
    }

    /** Stops and empties the queue, so the mini player goes (#59: swiped down). */
    fun stop() = withPlayer { p ->
        ++playToken
        stopFill()
        p.stop()
        p.clearMediaItems()
        c.queue.autoplayStart.value = -1
        c.queue.autoplayContinuation = null
        c.queue.userQueued.value = emptySet()
    }

    /** [loadingCounts]: pressed where it shows that the song is loading (or the next one, after one that won't play): that's stopped then. */
    fun togglePlay(loadingCounts: Boolean = false) = withPlayer { p ->
        if (loadingCounts && !p.isPlaying && p.playWhenReady && _buffering.value) { p.pause(); service?.listenerPaused(); return@withPlayer }
        if (!p.isPlaying) ensureStarted()
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0, 0)
        val play = !p.isPlaying
        // The play button is an explicit play (an override of the 2.4 GHz switch); choosing a song or playlist is not.
        if (play) onPlayFromControl?.invoke()
        // With "Fade on pause and play" (A5) the service fades it; else at once.
        if (service?.gentle(play) != true) { if (play) p.play() else { p.pause(); service?.listenerPaused() } }
    }

    /**
     * I412 (#868): resumes a saved queue from the Quick Settings tile when the player is gone or empty after hours
     * idle. Binds via [withPlayer] (safe from a tile on Android 12+; Media3 promotes the service to the foreground
     * once playback starts).
     */
    internal fun resumeSaved(resumption: Resumption) = withPlayer { p ->
        if (p.mediaItemCount == 0) {
            c.queue.source.value = QueueSource(QueueKind.OTHER, resumption.title)
            p.setMediaItems(queueItems(resumption.songs, resumption.marked), resumption.index, resumption.positionMs)
        }
        ensureStarted()
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0, 0)
        if (service?.gentle(true) != true) p.play()
    }

    // 1.8.8 (plan-mix §2.3a item 1): Prism's own skips go through the service's skip path first ("Blend when I skip"),
    // as the notification's, the car's and the headset's do; with it off (or not taken over) they are today's.
    fun next() = withPlayer { p -> if (service?.skipBlend(SkipKind.NEXT) != true) p.seekToNext() }
    /**
     * Previous: the song before near the start of this one, or this one's start again once past it. Settings → Gestures
     * & buttons → "Previous always goes back" goes to the song before wherever the playhead is (and starts this one
     * over only when there's nothing before it).
     */
    fun previous() = withPlayer { p ->
        if (c.settings.current.behavior.previousAlwaysBack) {
            val before = p.previousMediaItemIndex
            if (before != C.INDEX_UNSET && service?.skipBlend(SkipKind.PREVIOUS, before) == true) return@withPlayer
            previousToSongBefore(p)
        } else if (service?.skipBlend(SkipKind.PREVIOUS) != true) {
            p.seekToPrevious()
        }
    }
    /** The song before, wherever this one is (#481: Previous held): the player's own previous item, so shuffle's order. */
    fun previousSong() = withPlayer { p ->
        val before = p.previousMediaItemIndex
        if (before == C.INDEX_UNSET || service?.skipBlend(SkipKind.PREVIOUS, before) != true) p.seekToPreviousMediaItem()
    }
    /** The song before if there is one (the player's own, so shuffle's order), else this one from its start. */
    private fun previousToSongBefore(p: Player) {
        if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem() else p.seekToDefaultPosition()
    }

    /** Calls [done] once the player is reached (after commands asked for before it, such as a widget's), at once if it is. */
    fun afterPending(done: () -> Unit) = withPlayer { done() }
    // 1.8.8.5 check: during a skip-blend the player shows the chosen song (Q0), so a seek is in that song: the blend ends
    // on it at the place asked for. It used to move the song being left, and the blend then landed near the chosen song's start.
    fun seekTo(ms: Long) = withPlayer { p -> partyStopped = false; if (service?.blendSeek { _, _ -> ms } != true) p.seekTo(ms) }
    /** Moves the playhead by [ms] (negative goes back), kept inside the song. */
    fun seekBy(ms: Long) = withPlayer { p ->
        partyStopped = false
        if (service?.blendSeek { pos, length -> insideSong(pos + ms, length) } == true) return@withPlayer
        p.seekTo(insideSong(p.currentPosition + ms, p.duration))
    }
    private fun insideSong(ms: Long, length: Long): Long {
        val end = length.takeIf { it > 0 } ?: Long.MAX_VALUE
        return ms.coerceIn(0, (end - 1_000).coerceAtLeast(0))
    }
    fun skipTo(picked: Int): Unit = withPlayer { p ->
        val tappedSong = if (picked in 0 until p.mediaItemCount) p.getMediaItemAt(picked).toSong() else null
        if (tappedSong != null && c.offlineFirst() && !c.availableOffline(tappedSong.id) && c.playOnceSongId != tappedSong.id) {
            confirmMobilePlay.value = {
                c.playOnceSongId = tappedSong.id
                skipTo(picked)
            }
            return@withPlayer
        }
        var index = picked
        // Shuffled, the song picked plays next in the order, so Previous comes back to the one playing now (and the
        // listener's queued songs, after the playing one, follow it).
        // Q3 (1.8.8.5, #604): a song already played starts the queue again from it, every other song after it in a
        // fresh order (it used to be followed by only the songs not yet heard, so the queue soon ran out).
        if (p.shuffleModeEnabled) (p.shuffleOrder as? HistoryShuffleOrder)?.let {
            val order = playOrder(p)
            val played = order.indexOf(index).let { at -> at >= 0 && at < order.indexOf(p.currentMediaItemIndex) }
            // I96 (1.8.9): with "Keep the order", a played song just plays again and the order goes on from there.
            // I231 (1.8.9.5, #767): with "Tapping ahead skips the songs above it", they're passed over, not left to play after.
            if (!played) p.setShuffleOrder(
                if (c.settings.current.behavior.queueTapSkips) {
                    // The listener's own queued songs aren't passed over with "Next, in the order added" (as unshuffled).
                    val inOrder = c.settings.current.behavior.addToQueue == com.prism.music.data.prefs.AddToQueue.NEXT_IN_ORDER
                    val queued = if (inOrder) p.queuedTest(c.queue.userQueued.value, order.drop(order.indexOf(p.currentMediaItemIndex) + 1)) else { _: Int -> false }
                    it.skippingTo(p.currentMediaItemIndex, index, queued)
                } else it.playingNext(p.currentMediaItemIndex, index),
            )
            else if (c.settings.current.behavior.playedTap == com.prism.music.data.prefs.PlayedTap.NEW_SHUFFLE) {
                p.setShuffleOrder(HistoryShuffleOrder.shuffled(p.mediaItemCount, index) { p.currentMediaItemIndex })
                service?.freshOrder = true
            }
        }
        // I313 (1.9.0, #829): unshuffled with "Tapping ahead skips the songs above it" on, the tapped song plays now in
        // place and every song above it, the listener's queued ones too, counts as skipped (nothing is carried along).
        // Queued songs passed over leave "Next in queue" (unless another added copy of the song is still to come).
        else if (c.settings.current.behavior.queueTapSkips) {
            val now = p.currentMediaItemIndex
            if (now >= 0 && index in (now + 1) until p.mediaItemCount && c.queue.userQueued.value.isNotEmpty()) {
                val stillComing = (index + 1 until p.mediaItemCount).mapNotNull { i -> p.getMediaItemAt(i).takeIf { it.queuedMark }?.mediaId }.toHashSet()
                val drop = (now + 1 until index).map { p.getMediaItemAt(it).mediaId }.filter { it in c.queue.userQueued.value && it !in stillComing }
                if (drop.isNotEmpty()) c.queue.userQueued.value = c.queue.userQueued.value - drop.toSet()
            }
        }
        // Q1 (1.8.8.5): with "Next, in the order added", the listener's queued songs between the playing song and the one
        // tapped follow it, in their order, instead of being left behind.
        else if (c.settings.current.behavior.addToQueue == com.prism.music.data.prefs.AddToQueue.NEXT_IN_ORDER) {
            val ahead = (p.currentMediaItemIndex + 1 until p.mediaItemCount).toList()
            val carry = QueueEdit.carriedOnJump(p.currentMediaItemIndex, index, p.queuedTest(c.queue.userQueued.value, ahead))
            for (k in carry.asReversed()) {
                // Out from before the tapped song, in straight after it (which moves one place up each time).
                p.moveMediaItem(k, index)
                index--
            }
            val auto = c.queue.autoplayStart.value
            if (carry.isNotEmpty() && auto in 1..picked) c.queue.autoplayStart.value = auto - carry.count { it < auto }
        }
        // 1.8.8: blended into, while it plays ("Blend when I skip").
        if (service?.skipBlend(SkipKind.JUMP, index) == true) return@withPlayer
        p.seekToDefaultPosition(index)
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
    }
    fun removeAt(index: Int) = withPlayer { p ->
        // N1: a stale index (the web remote, a held skip-blend queue) is a no-op, as removeMediaItem's own was before 1.8.9.
        if (index !in 0 until p.mediaItemCount) return@withPlayer
        val gone = p.getMediaItemAt(index)
        val id = gone.mediaId
        if (gone.queuedMark && !copyComing(p, index)) c.queue.userQueued.value = c.queue.userQueued.value - id
        p.removeMediaItem(index)
        val auto = c.queue.autoplayStart.value
        if (auto > index) c.queue.autoplayStart.value = auto - 1
        forgetQueued(p, id)
    }

    /**
     * A song taken out of the queue is no longer one the listener queued ("Next in queue"), unless another copy of it
     * stays: the queue's heading and "Append to Play Next"'s end are read from this set, and a copy left behind used
     * to keep a song that's gone marking both.
     */
    private fun forgetQueued(p: ExoPlayer, id: String) {
        if (id !in c.queue.userQueued.value) return
        if ((0 until p.mediaItemCount).any { p.getMediaItemAt(it).mediaId == id }) return
        c.queue.userQueued.value = c.queue.userQueued.value - id
    }

    /**
     * Swaps the media item now playing for [song] without dropping the rest of the queue or the place in the song
     * (duplicate hiding uses this when the playing version becomes hidden). Direct playback never goes through here.
     */
    fun swapCurrentWith(song: Song) = withPlayer { p ->
        val at = p.currentMediaItemIndex
        val position = p.currentPosition
        if (at < 0 || at >= p.mediaItemCount) return@withPlayer
        val wasPlaying = p.isPlaying
        val items = (0 until p.mediaItemCount).map { i -> p.getMediaItemAt(i) }.toMutableList()
        items[at] = song.toMediaItem()
        p.setMediaItems(items, at, position)
        p.prepare()
        if (wasPlaying) p.play()
    }

    /**
     * Takes the song at [index] out (a swipe in the queue, #149) and returns how to put it back where it was, or null
     * when there's nothing there. The item itself goes back, so it keeps everything it was queued with.
     */
    fun removeForUndo(index: Int): (() -> Unit)? {
        val p = player ?: return null
        if (index !in 0 until p.mediaItemCount) return null
        val item = p.getMediaItemAt(index)
        val wasAuto = c.queue.autoplayStart.value.let { it in 0..index }
        // The queue shows the play order (shuffled, the shuffled one): Undo puts the song back in its place there, after
        // the song it followed (or before the one that followed it), on its side of the playing song, as the queue is
        // when Undo is tapped ([QueueEdit.undoSpot]; Reddit, 1.8.0 and 1.8.1.1). The songs are known by their ids.
        val order = playOrder(p)
        val pos = order.indexOf(index)
        val ahead = pos > order.indexOf(p.currentMediaItemIndex)
        val playedAfter = order.getOrNull(pos - 1)?.takeIf { pos > 0 }?.let { p.getMediaItemAt(it).mediaId }
        val playedBefore = order.getOrNull(pos + 1)?.takeIf { pos >= 0 }?.let { p.getMediaItemAt(it).mediaId }
        // Out of the queue, and out of "Next in queue" with it (unless another copy stays); Undo puts both back.
        val wasQueued = item.mediaId in c.queue.userQueued.value
        // I242: the playing song with nothing after it: the player goes back to the first song, so "on its side of the
        // playing song" would put it back at the top. Its place is the end.
        val wasLast = index == p.currentMediaItemIndex && playedBefore == null
        removeAt(index)
        return {
            withPlayer { q ->
                val now = playOrder(q)
                val spot = if (wasLast) now.size else QueueEdit.undoSpot(
                    now.map { q.getMediaItemAt(it).mediaId }, now.indexOf(q.currentMediaItemIndex), playedAfter, playedBefore, ahead,
                    near = pos.coerceAtLeast(0),
                )
                val shuffled = q.shuffleModeEnabled
                // In order, its place in the play order is its place in the list; shuffled, it goes back where it was in
                // the list and its place in the play order is set below.
                val at = if (shuffled) index.coerceAtMost(q.mediaItemCount) else now.getOrNull(spot) ?: q.mediaItemCount
                q.addMediaItem(at, item)
                if (wasQueued || item.queuedMark) c.queue.userQueued.value = c.queue.userQueued.value + item.mediaId
                val auto = c.queue.autoplayStart.value
                // Back among the songs it was with: before autoplay's suggestions, or one of them.
                if (auto >= 0 && (auto > at || auto == at && !wasAuto)) c.queue.autoplayStart.value = auto + 1
                if (shuffled) {
                    val placed = now.map { if (it >= at) it + 1 else it }.toMutableList().apply { add(spot.coerceIn(0, size), at) }
                    q.setShuffleOrder(HistoryShuffleOrder(placed.toIntArray()) { q.currentMediaItemIndex })
                }
            }
        }
    }
    fun move(from: Int, to: Int) = withPlayer { it.moveMediaItem(from, to) }

    // ---- Editing several songs at once (R11, #159): what the queue's selection and its rows' ⋯ menus do.

    /** [indices] in the order they play now (the queue lists them that way, shuffled or not). */
    private fun inPlayOrder(p: ExoPlayer, indices: Collection<Int>): List<Int> {
        val order = playOrder(p)
        return indices.distinct().filter { it in 0 until p.mediaItemCount }.sortedBy { order.indexOf(it).let { at -> if (at < 0) Int.MAX_VALUE else at } }
    }

    /**
     * Moves the songs at [indices] one after another into place, [to] giving each one's place in a running copy of the
     * queue's order ([list], the songs' original indices) once it's out. The songs moved are the listener's from then on;
     * autoplay's suggestions start again at the first of theirs that stayed.
     */
    private fun shift(p: ExoPlayer, indices: List<Int>, to: (MutableList<Int>, Int) -> Int) {
        val plan = QueueEdit.plan(p.mediaItemCount, indices, c.queue.autoplayStart.value, to)
        plan.moves.forEach { (from, at) -> p.moveMediaItem(from, at) }
        c.queue.autoplayStart.value = plan.autoplayStart
    }

    /** Whether an added copy of the song at [index] other than itself is still to come. */
    private fun copyComing(p: ExoPlayer, index: Int): Boolean {
        val id = p.getMediaItemAt(index).mediaId
        val order = playOrder(p)
        return order.drop(order.indexOf(p.currentMediaItemIndex) + 1).any { i ->
            i != index && p.getMediaItemAt(i).let { it.mediaId == id && it.queuedMark }
        }
    }

    /** I111: a song made "queued" where another copy of it is coming too needs the mark, or it would read as the list's. */
    private fun markIfCopied(p: ExoPlayer, index: Int) {
        val item = p.getMediaItemAt(index)
        if (!item.queuedMark && index != p.currentMediaItemIndex && copyAhead(p, index)) p.replaceKeepingOrder(index, item.withQueuedMark(true))
    }

    /** N4: another copy of the song at [index], marked or not, is still to come (the id alone can't tell the two apart). */
    private fun copyAhead(p: ExoPlayer, index: Int): Boolean {
        val id = p.getMediaItemAt(index).mediaId
        val order = playOrder(p)
        return order.drop(order.indexOf(p.currentMediaItemIndex) + 1).any { i -> i != index && p.getMediaItemAt(i).mediaId == id }
    }

    /** I113 (1.8.9): the song at [index], dragged across "Next in queue"'s edge, joins it ([on]) or leaves it. */
    fun setQueued(index: Int, on: Boolean) = withPlayer { p ->
        if (index !in 0 until p.mediaItemCount || index == p.currentMediaItemIndex) return@withPlayer
        val item = p.getMediaItemAt(index)
        if (on) {
            c.queue.userQueued.value = c.queue.userQueued.value + item.mediaId
            markIfCopied(p, index)
        } else {
            if (item.queuedMark) p.replaceKeepingOrder(index, item.withQueuedMark(false))
            // Another added copy still coming keeps the id: this one reads as the list's beside it.
            if (!copyComing(p, index)) c.queue.userQueued.value = c.queue.userQueued.value - item.mediaId
        }
    }

    /** The songs at [indices] play straight after the current one, in the order they're in now. */
    fun moveNext(indices: Collection<Int>) = withPlayer { p ->
        val cur = queueFrom(p)
        val picked = inPlayOrder(p, indices).filter { it != cur && it != p.currentMediaItemIndex }
        if (picked.isEmpty()) return@withPlayer
        c.queue.userQueued.value = c.queue.userQueued.value + picked.map { p.getMediaItemAt(it).mediaId }
        picked.forEach { markIfCopied(p, it) }
        if (p.shuffleModeEnabled) {
            // Each one straight after the current song, last first, so they end up in their order.
            picked.asReversed().forEach { moveInPlayOrder(it, cur, after = true) }
            return@withPlayer
        }
        var anchor = cur
        shift(p, picked) { list, s -> (list.indexOf(anchor) + 1).also { anchor = s } }
    }

    /** The songs at [indices] go to the end of what's queued, before autoplay's suggestions. */
    fun moveToEnd(indices: Collection<Int>) = withPlayer { p ->
        val cur = p.currentMediaItemIndex
        val picked = inPlayOrder(p, indices).filter { it != cur }
        if (picked.isEmpty()) return@withPlayer
        if (p.shuffleModeEnabled) {
            picked.forEach { s -> playOrder(p).lastOrNull { it != s }?.let { last -> moveInPlayOrder(s, last, after = true) } }
            return@withPlayer
        }
        val auto = c.queue.autoplayStart.value
        shift(p, picked) { list, _ ->
            // Before autoplay's first suggestion that stays one (its place in the running copy), or the very end.
            if (auto < 0) list.size else list.indices.firstOrNull { i -> list[i] >= auto && list[i] !in picked } ?: list.size
        }
    }

    /** Takes the songs at [indices] out (never the current one). */
    fun removeMany(indices: Collection<Int>) = withPlayer { p ->
        val cur = p.currentMediaItemIndex
        takeOut(p, indices.filter { it != cur && it in 0 until p.mediaItemCount })
    }

    /**
     * What [removeAt] does for each of [indices], at once: neighbors go together and the lists are made again after the last
     * of them (one at a time, clearing a queue of 1,000 songs froze Prism).
     */
    private fun takeOut(p: ExoPlayer, indices: Collection<Int>) {
        val going = indices.toHashSet()
        if (going.isEmpty()) return
        val notComing = going.mapNotNullTo(HashSet()) { i -> p.getMediaItemAt(i).takeIf { it.queuedMark }?.mediaId }
        val removedIds = going.mapTo(HashSet()) { i -> p.getMediaItemAt(i).mediaId }
        if (notComing.isNotEmpty()) {
            val order = playOrder(p)
            for (i in order.drop(order.indexOf(p.currentMediaItemIndex) + 1)) {
                if (i !in going) p.getMediaItemAt(i).let { if (it.queuedMark) notComing -= it.mediaId }
            }
            c.queue.userQueued.value = c.queue.userQueued.value - notComing
        }
        val sorted = going.sortedDescending()
        takingOut = true
        try {
            var to = sorted.first() + 1
            for ((n, i) in sorted.withIndex()) {
                val next = sorted.getOrNull(n + 1)
                if (next == i - 1) continue
                p.removeMediaItems(i, to)
                if (next != null) to = next + 1
            }
        } finally {
            takingOut = false
            removedIds.forEach { forgetQueued(p, it) }
            if (refreshDue) refresh()
        }
        val auto = c.queue.autoplayStart.value
        c.queue.autoplayStart.value = auto - going.count { it < auto }
    }

    /** While [takeOut] is at it, [refresh] waits ([refreshDue]) for its end. */
    private var takingOut = false
    private var refreshDue = false

    /** Takes out every song that plays after the one at [index] (the queue's "Clear everything after this"). */
    fun clearAfter(index: Int) = withPlayer { p ->
        val order = playOrder(p)
        val at = order.indexOf(index)
        if (at < 0) return@withPlayer
        stopFill()
        removeMany(order.drop(at + 1))
    }

    /** The songs at [indices], for adding them to a playlist. */
    fun songsAt(indices: Collection<Int>): List<Song> = player?.let { p ->
        inPlayOrder(p, indices).mapNotNull { p.getMediaItemAt(it).toSong() }
    } ?: emptyList()

    /**
     * Shuffled, a song dragged in the queue: the queue shows the play order then, so the song moves there, to just after
     * (or before) [beside], and the songs themselves stay where they are in the list behind it.
     */
    fun moveInPlayOrder(index: Int, beside: Int, after: Boolean) = withPlayer { p ->
        if (!p.shuffleModeEnabled) return@withPlayer
        val order = p.shuffleOrder as? HistoryShuffleOrder ?: HistoryShuffleOrder(playOrder(p).toIntArray()) { p.currentMediaItemIndex }
        p.setShuffleOrder(order.placed(index, beside, after))
    }

    /** The queue's indices in the order they'll play (shuffled or not). */
    private fun playOrder(p: ExoPlayer): List<Int> {
        val t = p.currentTimeline
        if (t.isEmpty) return emptyList()
        val out = mutableListOf<Int>()
        var i = t.getFirstWindowIndex(p.shuffleModeEnabled)
        while (i != C.INDEX_UNSET && out.size < t.windowCount) {
            out += i
            i = t.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, p.shuffleModeEnabled)
        }
        return out
    }
    /**
     * Shuffle's button (the player's, the TV's and the browser remote's all come here): off → shuffle → Smart Shuffle
     * (where the queue allows it) → off, or off → on → off with "Shuffle only" (D57): [nextShuffle].
     */
    fun toggleShuffle() = withPlayer {
        // #374: in DJ mode Shuffle deals a new DJ set; DJ mode stays on and its order stays the order (no Media3 shuffle).
        if (c.dj.onNow) {
            if (it.shuffleModeEnabled) it.shuffleModeEnabled = false
            c.dj.newSet()
            return@withPlayer
        }
        val now =when { !it.shuffleModeEnabled -> ShuffleMode.OFF; c.queue.smartShuffle.value -> ShuffleMode.SMART; else -> ShuffleMode.SHUFFLE }
        when (nextShuffle(now, c.settings.current.behavior.shuffleButton, c.queue.smartAllowed())) {
            ShuffleMode.SHUFFLE -> { reshuffle(it); it.shuffleModeEnabled = true }
            ShuffleMode.SMART -> c.queue.smartShuffle.value = true
            ShuffleMode.OFF -> { c.queue.smartShuffle.value = false; it.shuffleModeEnabled = false }
        }
    }

    /**
     * A fresh random order every time shuffle is pressed (the player otherwise keeps reusing its old one),
     * with the current song first so everything else is still ahead of it.
     */
    private fun reshuffle(p: ExoPlayer) {
        val n = p.mediaItemCount
        if (n < 2) return
        val cur = p.currentMediaItemIndex.coerceIn(0, n - 1)
        p.setShuffleOrder(HistoryShuffleOrder.shuffled(n, cur) { p.currentMediaItemIndex })
    }
    fun cycleRepeat() = withPlayer { it.repeatMode = nextRepeatMode(it.repeatMode) }

    private val _videoLoading = MutableStateFlow(false)
    /** True from tapping the video button until its first frame shows. */
    val videoLoading: StateFlow<Boolean> = _videoLoading

    /**
     * Runs [meanwhile] with [songId] stopped, if it's the song playing now, then starts it again where it was: its
     * sound changed (another version was picked), and what the player had loaded of the old one mustn't play on.
     */
    suspend fun reloadIfCurrent(songId: String, meanwhile: suspend () -> Unit) {
        val p = player
        if (p == null || p.currentMediaItem?.mediaId != songId) { meanwhile(); return }
        val at = p.currentPosition
        val play = p.playWhenReady
        p.stop()
        meanwhile()
        if (p.currentMediaItem?.mediaId != songId) return
        p.seekTo(at)
        p.prepare()
        p.playWhenReady = play
        // Its sound changed under it (another version picked): its own loudness figure, at once (1.1.3).
        service?.formChanged()
    }

    fun setVideoMode(enabled: Boolean) {
        val s = service ?: return
        if (enabled && c.cast.casting) {
            _errors.tryEmit(tr(R.string.videos_play_on_this_phone_while))
            return
        }
        // #281: asked for some way other than the button (a gesture, the web remote).
        if (enabled && _videoOffOnData.value) {
            _errors.tryEmit(tr(R.string.videos_are_off_on_mobile_data))
            return
        }
        _videoLoading.value = enabled
        // An episode's picture is that episode's own choice; only music turns "keep playing videos" on.
        if (s.player.currentMediaItem?.toSong()?.isEpisode != true || !enabled) s.videoWanted = enabled
        scope.launch {
            s.setVideoMode(enabled)?.let { _errors.tryEmit(it); _videoLoading.value = false }
            if (!enabled) _videoLoading.value = false
            refresh()
        }
    }

    override fun onRenderedFirstFrame() {
        _videoLoading.value = false
    }

    /** #305: a cover was picked (or put back) for a song or an album: the queue's songs it shows on take it up. */
    fun refreshCovers(shows: (Song) -> Boolean) = withPlayer { service?.refreshCovers(shows) }

    suspend fun videoIdFor(song: Song): String? = service?.videoIdFor(song)?.id ?: if (song.isVideo) song.id else null

    /** 1.8.8 Mix it yourself: a small player for the transition editor's Listen ([MixPreview]); null with no service. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun previewPlayer(item: androidx.media3.common.MediaItem, fx: TransitionFx): ExoPlayer? = service?.buildPreviewPlayer(item, fx)

    // ------------------------------------------------------------ Sleep timer

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private val sleepAudio = object : SleepAudio {
        override val itemKey: String?
            get() {
                val p = player ?: return null
                val item = p.currentMediaItem ?: return null
                // The song's own id, not the form's: a song ↔ video swap is the same listen, not a new song.
                return "${p.currentMediaItemIndex}:${item.toSong()?.id ?: item.mediaId}"
            }
        override val isPlaying: Boolean get() = player?.isPlaying == true
        override val positionMs: Long get() = position
        override val durationMs: Long get() = duration
        override val speed: Float get() = player?.playbackParameters?.speed ?: 1f

        override fun pause() { player?.pause() }
        override fun setPauseAtEnd(on: Boolean) {
            player?.pauseAtEndOfMediaItems = on || partyStops
            service?.songEndChanged()
        }
        override fun setFade(gain: Float) { NormalizerProcessor.fadeVolume = gain }
        override fun setSessionVolume(volume: Float) { NormalizerProcessor.sleepVolume = NormalizerProcessor.volumeFor(volume) }
        override fun restoreVolume() { NormalizerProcessor.fadeVolume = 1f; NormalizerProcessor.sleepVolume = 1f }
        override fun reportNoEligibleSongs(maxBpm: Int) { reportError(tr(R.string.sleep_bpm_none_left, maxBpm)) }
        override fun reportNoCalmSongs(minScore: Int) { reportError(tr(R.string.sleep_score_none_left, minScore)) }
    }

    /** The one running sleep session: its clock, fade and BPM gate (see [SleepTimerEngine]). */
    private val sleepTimer = SleepTimerEngine(
        audio = sleepAudio,
        bpmOf = { id -> c.mixTempo.djBpm(id) },
        sleepScoreOf = { id -> c.analysis.sleepScore(id) },
        onEnded = { onSleepSessionEnded() },
    )
    private var sleepJob: Job? = null
    private var sleepRestoreJob: Job? = null

    /** The track the timer handed over to when it finished (null: none), and its fade-in. */
    private var afterTimerSongId: String? = null
    private var afterTimerLoop = false
    private var afterTimerStarted = false
    private var afterTimerRestarting = false
    private var afterTimerPendingAt = 0L
    private var afterTimerFadeJob: Job? = null
    /** What played before the setup menu's volume preview, to put it back when the menu closes. */
    private var volumeBeforePreview: Float? = null

    /**
     * The BPM filter belonged to the session that just ran out: it goes back off for what plays next. Cancelling keeps
     * the listener's saved choices (the same as the timer's other settings). If the menu chose a track to play after the
     * timer, that starts here, fading in to the bedtime volume, which stays for as long as that track plays.
     */
    private fun onSleepSessionEnded() {
        pausedBySleepBpm = false
        c.sleepPrefs.setMaxBpm(0)
        c.sleepPrefs.setMinSleepScore(0)
        val choices = c.sleepPrefs.choices.value
        val song = choices.afterSong ?: return
        afterTimerFadeJob?.cancel()
        afterTimerSongId = song.id
        afterTimerLoop = choices.loopAfter
        afterTimerStarted = false
        afterTimerPendingAt = android.os.SystemClock.elapsedRealtime()
        // The after-track keeps the bedtime volume (that's the point of the sleep-timer slider): it starts silent and
        // fades up to it. The listener's own volume comes back when this track ends or something else plays.
        NormalizerProcessor.sleepVolume = NormalizerProcessor.volumeFor(choices.volume)
        NormalizerProcessor.fadeVolume = if (choices.fadeInSeconds > 0) 0f else 1f
        scope.launch { startAfterTimer(song, choices.fadeInSeconds * 1_000L) }
    }

    /** Starts [song] alone (the timer's work is done) and fades it in over [fadeInMs]. */
    private fun startAfterTimer(song: Song, fadeInMs: Long) {
        if (afterTimerSongId != song.id) return
        playSingle(song)
        afterTimerFadeJob?.cancel()
        if (fadeInMs <= 0L) {
            NormalizerProcessor.fadeVolume = 1f
            return
        }
        val from = android.os.SystemClock.elapsedRealtime()
        afterTimerFadeJob = scope.launch {
            while (afterTimerSongId == song.id) {
                val progress = ((android.os.SystemClock.elapsedRealtime() - from).toFloat() / fadeInMs).coerceIn(0f, 1f)
                NormalizerProcessor.fadeVolume = SleepFade.gainIn(progress)
                if (progress >= 1f) break
                kotlinx.coroutines.delay(40)
            }
            if (afterTimerSongId == song.id) NormalizerProcessor.fadeVolume = 1f
        }
    }

    /** Leaves the after-timer track's special handling (its fade, its loop) and puts normal volume back. */
    private fun stopAfterTimer() {
        afterTimerFadeJob?.cancel()
        afterTimerFadeJob = null
        afterTimerSongId = null
        afterTimerLoop = false
        afterTimerStarted = false
        afterTimerRestarting = false
        afterTimerPendingAt = 0L
        volumeBeforePreview = null
        NormalizerProcessor.fadeVolume = 1f
        NormalizerProcessor.sleepVolume = 1f
    }

    /**
     * The after-timer track is one song: when it ends it starts over if "Loop this track" is on (without changing the
     * player's own repeat setting), and the moment anything else plays the special handling is over.
     */
    private fun handleAfterTimer() {
        val id = afterTimerSongId ?: return
        val p = player ?: return
        val current = p.currentMediaItem?.toSong()?.id
        if (!afterTimerStarted) {
            if (current == id) afterTimerStarted = true
            else if (afterTimerPendingAt > 0 && android.os.SystemClock.elapsedRealtime() - afterTimerPendingAt > 5_000) stopAfterTimer()
            return
        }
        if (current != id) {
            stopAfterTimer()
            return
        }
        if (p.playbackState != Player.STATE_ENDED) return
        if (!afterTimerLoop) {
            stopAfterTimer()
            return
        }
        if (afterTimerRestarting) return
        afterTimerRestarting = true
        try {
            p.seekTo(0)
            p.play()
        } finally {
            afterTimerRestarting = false
        }
    }

    /** The timer's own pause, so switching the BPM limit off can bring the music back (a listener's pause stays). */
    private var pausedBySleepBpm = false

    /** "Finish current song": true while the sleep timer is set to finish the song or standalone End-of-song is armed. */
    private val _endOfSongOnly = MutableStateFlow(false)
    private val _sleepEndOfSong = MutableStateFlow(false)
    val sleepEndOfSong: StateFlow<Boolean> = _sleepEndOfSong.asStateFlow()
    init { scope.launch { sleepTimer.finishSong.collect { _sleepEndOfSong.value = it || _endOfSongOnly.value } } }

    /** The temporary "allow every BPM" override of the running session (false when none runs). */
    val sleepBpmDisabled: StateFlow<Boolean> = sleepTimer.bpmDisabled

    /** The limit the running session was started with (0 when none). */
    val sleepMaxBpm: StateFlow<Int> = sleepTimer.maxBpm

    /** The sleep-score limit the running session was started with (0 when none). */
    val sleepMinScore: StateFlow<Int> = sleepTimer.minSleepScore

    /** Whether a sleep session is running now (the sound analysis learns from what's skipped or heard through then). */
    val sleepActive: Boolean get() = sleepTimer.active.value

    /**
     * Starts the one sleep session from the menu's saved choices and the fade set in Settings. Any running session is
     * replaced, and the BPM limit (if one was picked) applies to the song playing now at once.
     */
    fun startSleepTimer(fadeSeconds: Int? = null) {
        stopAfterTimer()
        val choices = c.sleepPrefs.choices.value
        sleepTimer.start(
            SleepConfig(
                minutes = choices.minutes,
                // The menu's slider value is passed in: the settings store writes off the main thread, so a Start right
                // after a drag must still use what was shown, not the value before the write landed.
                fadeSeconds = fadeSeconds ?: c.settings.current.sound.sleepFadeSeconds,
                maxBpm = choices.maxBpm,
                minSleepScore = choices.minSleepScore,
                finishSong = choices.finishSong,
                volume = choices.volume,
            ),
        )
        runSleepLoop()
        enforceSleepBpm()
    }

    /** The old one-tap API (a chip's minutes): the same session with the saved choices, the time picked here. */
    fun setSleepTimer(minutes: Int) {
        if (minutes <= 0) { cancelSleepTimer(); return }
        stopAfterTimer()
        val choices = c.sleepPrefs.choices.value
        sleepTimer.start(
            SleepConfig(
                minutes = minutes,
                fadeSeconds = c.settings.current.sound.sleepFadeSeconds,
                maxBpm = choices.maxBpm,
                minSleepScore = choices.minSleepScore,
                finishSong = choices.finishSong,
                volume = choices.volume,
            ),
        )
        runSleepLoop()
        enforceSleepBpm()
    }

    /** The old end-of-song API: stops at the end of the current song. */
    fun setSleepEndOfSong(on: Boolean) {
        if (!on) {
            _endOfSongOnly.value = false
            _sleepEndOfSong.value = sleepTimer.finishSong.value
            if (sleepTimer.active.value) cancelSleepTimer()
            else {
                player?.pauseAtEndOfMediaItems = partyStops
                service?.songEndChanged()
            }
            return
        }
        cancelSleepTimer()
        _endOfSongOnly.value = true
        _sleepEndOfSong.value = true
        withPlayer {
            it.pauseAtEndOfMediaItems = true
            // #864: a crossfade coming up is dropped now, or planned again.
            service?.songEndChanged()
        }
    }

    /** Turns the timer off and puts the listener's own volume back (the saved choices stay as they are). */
    fun cancelSleepTimer() {
        _endOfSongOnly.value = false
        _sleepEndOfSong.value = false
        sleepJob?.cancel()
        sleepJob = null
        sleepRestoreJob?.cancel()
        sleepRestoreJob = null
        pausedBySleepBpm = false
        stopAfterTimer()
        sleepTimer.cancel()
        player?.pauseAtEndOfMediaItems = partyStops
        service?.songEndChanged()
    }

    /** -5 / +5 on the active timer: the deadline and the fade schedule move at once. */
    fun adjustSleepTimer(minutes: Int) {
        sleepTimer.adjust(minutes)
        if (sleepTimer.active.value && sleepJob?.isActive != true) runSleepLoop()
    }

    /**
     * The active timer's volume slider: heard at once. [remember] also makes it the menu's saved choice for next time
     * (the slider saves when the finger lifts, so a drag doesn't write to the store at every step).
     */
    fun setSleepVolume(volume: Float, remember: Boolean = false) {
        sleepTimer.setVolume(volume)
        if (remember) c.sleepPrefs.setVolume(volume)
    }

    /**
     * The configuration menu's volume while it's being set up: heard at once, though no timer runs yet. Closing the menu
     * calls [clearSleepVolumePreview], so the listener's own volume comes back (the chosen value stays remembered).
     */
    fun previewSleepVolume(volume: Float) {
        if (sleepTimer.active.value) return
        if (volumeBeforePreview == null) volumeBeforePreview = NormalizerProcessor.sleepVolume
        NormalizerProcessor.fadeVolume = 1f
        NormalizerProcessor.sleepVolume = NormalizerProcessor.volumeFor(volume)
    }

    /** Ends the configuration menu's volume preview, unless a timer started meanwhile (its own volume stays). */
    fun clearSleepVolumePreview() {
        if (sleepTimer.active.value) {
            volumeBeforePreview = null
            return
        }
        NormalizerProcessor.fadeVolume = 1f
        // What played before the menu: the listener's own volume, or the bedtime volume an after-timer track is using.
        NormalizerProcessor.sleepVolume = volumeBeforePreview
            ?: if (afterTimerSongId != null) NormalizerProcessor.volumeFor(c.sleepPrefs.choices.value.volume) else 1f
        volumeBeforePreview = null
    }

    /**
     * The active menu's temporary "allow every BPM" switch: off, songs the limit held back play again; on again, the
     * current song and the queue are checked immediately. The saved limit is never changed.
     */
    fun setSleepBpmDisabled(disabled: Boolean) {
        sleepTimer.setBpmDisabled(disabled)
        if (disabled) {
            if (pausedBySleepBpm) {
                pausedBySleepBpm = false
                player?.play()
            }
        } else {
            enforceSleepBpm()
        }
    }

    /** Whether the running session's limit rules [songId] out (false when no timer runs, or the override is on). */
    fun sleepBlocks(songId: String?): Boolean = sleepTimer.blocks(songId)

    /** Called by the service as an item starts: a finished song in overtime ends the session; either way, recalculate. */
    internal fun onSleepItemChanged() = sleepTimer.onItemChanged()

    /** A play, pause or seek changes when the current song ends: work the stop time out again at once. */
    internal fun onSleepPlaybackChanged() = sleepTimer.onPlaybackChanged()

    /**
     * Applies the BPM limit to what plays right now: the song itself is skipped for the next allowed one (in play order,
     * never wrapping), and when none is left the music stops instead of skipping for ever. Called when the timer starts,
     * when the restriction is switched back on, and when something starts while the limit holds.
     */
    fun enforceSleepBpm() {
        val p = player ?: return
        if (c.queue.followingHost) return
        service?.let {
            pausedBySleepBpm = it.enforceSleepBpm()
            return
        }
        val song = p.currentMediaItem?.toSong()
        if (!sleepTimer.blocks(song?.id) || p.mediaItemCount == 0) {
            pausedBySleepBpm = false
            return
        }
        val next = nextSleepAllowed(p)
        if (next != C.INDEX_UNSET) {
            pausedBySleepBpm = false
            p.seekTo(next, 0)
            return
        }
        pausedBySleepBpm = true
        p.pause()
        sleepTimer.reportNoneLeft()
    }

    internal fun reportSleepBpmExhausted() = sleepTimer.reportNoneLeft()

    /** The first item after the one playing (in play order) the limit allows, or [C.INDEX_UNSET] when none is left. */
    internal fun nextSleepAllowed(p: Player): Int {
        val tl = p.currentTimeline
        var i = tl.getNextWindowIndex(p.currentMediaItemIndex, Player.REPEAT_MODE_OFF, p.shuffleModeEnabled)
        var seen = 0
        while (i != C.INDEX_UNSET && seen < tl.windowCount) {
            if (!sleepTimer.blocks(p.getMediaItemAt(i).toSong()?.id)) return i
            i = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, p.shuffleModeEnabled)
            seen++
        }
        return C.INDEX_UNSET
    }

    /**
     * The session's clock: every tick reads the (monotonic) clock and works the fade out from it rather than stepping a
     * volume down, so a late tick lands on the right gain. At the end, what's already queued for the speaker plays out
     * silent before the listener's volume comes back; a new session started meanwhile wins.
     */
    private fun runSleepLoop() {
        sleepRestoreJob?.cancel()
        sleepJob?.cancel()
        sleepJob = scope.launch {
            while (true) {
                // The limit holds for the whole session, not only at a song change: a song whose tempo is measured late,
                // a queue edited under the current song, or one added by a car are checked here too.
                if (sleepTimer.active.value && player?.isPlaying == true) {
                    val song = player?.currentMediaItem?.toSong()
                    if (sleepTimer.blocks(song?.id)) enforceSleepBpm()
                }
                val wait = sleepTimer.tick()
                if (!sleepTimer.active.value) {
                    // A chosen after-timer track takes the volume over from here; otherwise let the buffer play out silent.
                    if (afterTimerSongId == null) {
                        sleepRestoreJob = scope.launch {
                            kotlinx.coroutines.delay(400)
                            if (!sleepTimer.active.value && afterTimerSongId == null) sleepAudio.restoreVolume()
                        }
                    }
                    return@launch
                }
                kotlinx.coroutines.delay(wait)
            }
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        // The after-timer track is one item: its end is where "Loop this track" starts it over (or the special handling
        // ends). Events also pass through refresh, but this is the one moment it matters.
        if (afterTimerSongId != null && playbackState == Player.STATE_ENDED) handleAfterTimer()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        // Media3 also reports a new reason for a pause that already happened: the persistent card's silent track taking
        // audio focus, or headphones going after the listener's own pause. Neither is a pause of its own: the wait for
        // the output stays as it was (a focus loss used to end it), and no wait starts for music already paused (an
        // unplug after a pause used to arm one, and the music came back by itself).
        val wasPlaying = lastPlayWhenReady
        lastPlayWhenReady = playWhenReady
        // The timer's wait stands still while the phone sleeps: one whose end went by in the meantime is over, not still to come.
        if (playWhenReady && sleepAt.value in 1..System.currentTimeMillis()) cancelSleepTimer()
        val endOfSongNow = _endOfSongOnly.value || sleepTimer.finishSong.value
        partyStopped = !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && partyStops && !endOfSongNow
        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && endOfSongNow) {
            if (_endOfSongOnly.value) setSleepEndOfSong(false)
            else {
                sleepTimer.finish()
                player?.pauseAtEndOfMediaItems = partyStops
                service?.songEndChanged()
            }
            if (!wasPlaying) return
        } else if (!playWhenReady && !wasPlaying) {
            return
        }
        // Output return (Settings → Playback): remember only a pause the audio output itself caused, so the same
        // Bluetooth output coming back can pick the music up; any other pause, and any play, ends the wait.
        if (playWhenReady) {
            outputReturn.played()
            rememberOutput()
        } else if (c.settings.current.behavior.resumeOnReturn) {
            outputReturn.paused(reason, android.os.SystemClock.elapsedRealtime())
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                AudioDiagnostics.log("route", "paused because the output went away: waiting for it to come back")
                checkOutputBack()
            }
        } else outputReturn.played()
        // Paused at the end of the song for the sleep timer: the finish-current-song overtime is done (its BPM filter, if
        // any, was only for this session, so it goes back off).
        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && sleepEndOfSong.value) {
            sleepTimer.finish()
            return
        }
        if (playWhenReady) onSleepPlaybackChanged()
    }

    // The player may only be asked on its own thread (main). Asked from anywhere else (Compose's test clock can run a frame
    // on a worker, which made QuickPicksPlayingTest fail now and then), these give the last value read on that thread.
    @Volatile private var lastPosition = 0L
    @Volatile private var lastDuration = 0L
    @Volatile private var lastBuffered = 0L

    val position: Long get() {
        val p = player ?: return 0
        return if (android.os.Looper.myLooper() == p.applicationLooper) p.currentPosition.also { lastPosition = it } else lastPosition
    }
    val duration: Long get() {
        val p = player
        val d = when {
            p == null -> 0L
            android.os.Looper.myLooper() == p.applicationLooper -> p.duration.also { lastDuration = it }
            else -> lastDuration
        }
        return d.takeIf { it > 0 } ?: ((_current.value?.durationSec ?: 0) * 1000L)
    }
    /** C3 (1.8.8.5): how long the player has [id] (its file as it plays) when it's the song on now; else null. */
    fun playedLengthOf(id: String): Long? {
        val p = player ?: return null
        if (android.os.Looper.myLooper() != p.applicationLooper || p.currentMediaItem?.mediaId != id) return null
        return p.duration.takeIf { it > 0 && it != C.TIME_UNSET }
    }

    /**
     * Q0 (1.8.8.5): the playhead the player shows. During a skip-blend the player shows the chosen song while the main
     * player is still on the one fading out, so the place and length come from the chosen song's own player ([shownTime]).
     */
    val shownPosition: Long get() = shown().first
    val shownDuration: Long get() = shown().second

    private fun shown(): Pair<Long, Long> {
        val blend = c.mixState.blend.value
        val main = position to duration
        if (blend == null) return main
        val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        val head = if (onMain) runCatching { c.mixState.headTime?.invoke() }.getOrNull() else null
        val songMs = queue.value.firstOrNull { it.song.id == blend.toId }?.song?.durationSec?.let { it * 1000L }
        return shownTime(_current.value?.id, blend, main, head, songMs)
    }

    val bufferedPosition: Long get() {
        val p = player ?: return 0
        return if (android.os.Looper.myLooper() == p.applicationLooper) p.bufferedPosition.also { lastBuffered = it } else lastBuffered
    }

    // ------------------------------------------------------------ State mirroring

    /** A finger is on the progress bar: the player's controls don't hide by themselves meanwhile. */
    var scrubbing by androidx.compose.runtime.mutableStateOf(false)

    /** A test's player has no service to say it changed. */
    internal fun refreshForTest() = refresh(rebuildQueue = true)
    /** The service moves on from a song that won't play, or no longer. */
    internal fun movingOnChanged() = refresh()

    /**
     * The queue's songs as read from their items, each once: every player event comes to [refresh], also each step of a
     * fade's volume, and a long queue's JSON read again each time kept the main thread busy for a whole crossfade.
     */
    private var songsRead = java.util.IdentityHashMap<MediaItem, Song?>()
    /** What the lists were last made from: a timeline never changes, any change to the queue or its order is a new one. */
    private var listsTimeline: Timeline? = null
    private var listsIndex = C.INDEX_UNSET
    private var listsShuffled = false

    /** Tests only: how many songs were read from their items' JSON. */
    @androidx.annotation.VisibleForTesting
    internal var songReads = 0

    private fun songOf(item: MediaItem): Song? {
        if (!songsRead.containsKey(item)) { songsRead[item] = item.toSong(); songReads++ }
        return songsRead[item]
    }

    private fun refresh(rebuildQueue: Boolean = false) {
        if (takingOut) { refreshDue = true; return }
        refreshDue = false
        val p = player ?: return
        val item = p.currentMediaItem
        val song = item?.let { songOf(it) }
        val changed = song?.id != _current.value?.id
        val wasLive = _current.value?.isLive == true
        if (changed) _videoFailedFor.value = null
        _current.value = song
        // #610: at a crossfade's hand-over the next song loads while Mix's second player plays the ending one: playing.
        val (playing, loading) = shownPlayState(p.playbackState, p.isPlaying, p.playWhenReady, c.mixState.carrying.value.let { it != null && it == item?.mediaId })
        _isPlaying.value = playing || castPlays(p)
        _buffering.value = loading || p.playbackState == Player.STATE_IDLE && p.playWhenReady && service?.movingOn == true
        _playAsked.value = p.playWhenReady
        _index.value = p.currentMediaItemIndex
        _shuffle.value = p.shuffleModeEnabled
        _repeat.value = p.repeatMode
        _videoMode.value = item?.videoModeId != null
        _hasNext.value = p.hasNextMediaItem()
        _hasPrevious.value = p.hasPreviousMediaItem()
        refreshLists(p, forceQueue = rebuildQueue)
        if (song != null && (changed || song.isLive != wasLive)) checkVideo(song)
        updateLyricTiming()
        // A seek, a pause or a queue change moves where the current song ends: the running timer works its stop out again.
        if (sleepTimer.active.value) sleepTimer.tick()
        if (afterTimerSongId != null) handleAfterTimer()
    }

    /** [queue], [upNext] and [played], when what they're made from has changed. */
    private fun refreshLists(p: ExoPlayer, forceQueue: Boolean = false) {
        val tl = p.currentTimeline
        val index = p.currentMediaItemIndex
        val shuffled = p.shuffleModeEnabled
        val newQueue = forceQueue || tl !== listsTimeline
        if (!newQueue && index == listsIndex && shuffled == listsShuffled) return
        listsTimeline = tl
        listsIndex = index
        listsShuffled = shuffled
        if (newQueue) {
            // Keys stay stable when items move (id + occurrence), so a dragged row keeps its gesture.
            val seen = HashMap<String, Int>()
            val kept = java.util.IdentityHashMap<MediaItem, Song?>()
            _queue.value = (0 until p.mediaItemCount).mapNotNull { i ->
                val mi: MediaItem = p.getMediaItemAt(i)
                val n = seen.merge(mi.mediaId, 1, Int::plus) ?: 1
                songOf(mi).also { kept[mi] = it }?.let { QueueEntry(i, it, "${mi.mediaId}#$n", mi.queuedMark) }
            }
            songsRead = kept
        }
        _upNext.value = buildList {
            if (tl.isEmpty || index !in 0 until tl.windowCount) return@buildList
            var i = tl.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, shuffled)
            while (i != C.INDEX_UNSET && size < tl.windowCount) { add(i); i = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, shuffled) }
        }
        // Before the current song in play order, oldest first (#68: the queue only went forward).
        _played.value = buildList {
            if (tl.isEmpty || index !in 0 until tl.windowCount) return@buildList
            var i = tl.getPreviousWindowIndex(index, Player.REPEAT_MODE_OFF, shuffled)
            while (i != C.INDEX_UNSET && size < tl.windowCount) { add(i); i = tl.getPreviousWindowIndex(i, Player.REPEAT_MODE_OFF, shuffled) }
        }.asReversed()
    }

    /** Called when a music video failed to load; the button stays usable so it can be tried again. */
    internal fun onVideoFailed(songId: String) {
        _videoLoading.value = false
        _videoFailedFor.value = songId
    }

    private val _videoFailedFor = MutableStateFlow<String?>(null)
    /**
     * The song (playing now) whose music video didn't load, so its song plays instead; null once another song plays.
     * The TV's video screen says so rather than showing only the cover.
     */
    val videoFailedFor: StateFlow<String?> = _videoFailedFor

    private val _videoOffOnData = MutableStateFlow(false)
    /** #281: the song playing has no video for now, because videos are off on mobile data ([VideoOnData]). */
    val videoOffOnData: StateFlow<Boolean> = _videoOffOnData

    /** #281: the network or the setting changed, so the Video button may have too. */
    internal fun recheckVideo() {
        _current.value?.let { checkVideo(it) }
    }

    /**
     * Finds the song's music video as it starts (and warms it up), so the
     * button is ready. Greyed out only when there definitely isn't a video;
     * if YouTube couldn't be reached, it stays tappable to try again.
     */
    private fun checkVideo(song: Song) {
        _videoLoading.value = false
        val saved = c.downloads.downloadedVideoId(song.id)
        // #281: nothing's looked up or warmed up either: that's data too.
        _videoOffOnData.value = VideoOnData.stops(VideoOnData.off(c), saved != null)
        if (_videoOffOnData.value) { _videoAvailable.value = false; return }
        // A live stream carries its own picture (the same HLS stream), so there's nothing to look up.
        if (song.isLive) { _videoAvailable.value = true; return }
        if (saved == null && song.id in c.queue.noVideo) { _videoAvailable.value = false; return }
        val known = if (song.isVideo || (song.isEpisode && !song.isRss) || c.hasRssVideo(song)) song.id else saved ?: c.queue.counterparts[song.id]
        _videoAvailable.value = known != null
        val s = service ?: return
        if (known != null) { s.prefetchVideo(song, known); return }
        scope.launch {
            val found = s.videoIdFor(song)
            // (Mobile data began while it was looked up: off, until [recheckVideo] says otherwise.)
            if (_current.value?.id != song.id || _videoOffOnData.value) return@launch
            _videoAvailable.value = found.id != null || found.lookupFailed
            found.id?.let { s.prefetchVideo(song, it) }
        }
    }

    private val _jumps = MutableStateFlow(0)
    /** Moves on with every seek or jump of the playhead (the web remote sends its new place at once). */
    val jumps: StateFlow<Int> = _jumps

    override fun onEvents(player: Player, events: Player.Events) {
        refresh()
        if (events.contains(Player.EVENT_POSITION_DISCONTINUITY)) _jumps.value++
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        refresh(rebuildQueue = true)
    }
}
