package com.prism.music.playback

import com.prism.music.tr
import com.prism.music.data.friendlyMessage
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.withTimeoutOrNull
import android.os.Bundle
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import com.prism.music.data.prefs.PersistentAction
import com.prism.music.data.prefs.SessionButton
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.guava.future
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionError
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.prism.music.MainActivity
import com.prism.music.PrismActivity
import com.prism.music.R
import com.prism.music.container
import com.prism.music.data.SongsFrom
import com.prism.music.data.librarySongs
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.foryou.MadeForYou
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.model.quickPicks
import com.prism.music.ui.screens.RecognizeActivity
import com.prism.music.ui.theme.AppIcons
import com.prism.music.ui.tv.TvDevice
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import kotlin.math.roundToInt

data class VideoLookup(val id: String?, val lookupFailed: Boolean = false)

/**
 * Whether a song may cross into the next by their albums ([from] and [to] album ids): not while an album plays through
 * ([albumPlaying]), and with "Keep an album's songs whole" ([keepAlbums], #247) not wherever two of an album's songs
 * meet (a playlist, shuffle, a radio). An album played as a DJ set ([dj]) is a set: it blends.
 */
internal fun blendsAcrossAlbum(from: String?, to: String?, albumPlaying: Boolean, keepAlbums: Boolean, dj: Boolean): Boolean {
    val sameAlbum = from != null && from == to
    return dj || !(sameAlbum && (albumPlaying || keepAlbums))
}

@Serializable
internal data class SavedQueue(
    val songs: List<Song>, val index: Int, val positionMs: Long, val title: String,
    // Shuffle (with its order) and repeat, so a restart keeps them (#101: shuffle was off again after Prism restarted).
    val shuffle: Boolean = false, val shuffleOrder: List<Int> = emptyList(), val repeat: Int = Player.REPEAT_MODE_OFF,
    // I147 (#699): where Autoplay's songs begin and which the listener added ([marked]: the added copies' indices,
    // [queued]: their ids). Without these a restart listed them all as "Next from", and the next add went in front.
    val autoplayStart: Int = -1, val marked: List<Int> = emptyList(), val queued: List<String> = emptyList(),
    // I257 (#787): Smart Shuffle and the songs it added (✦), so they outlast a restart. With it on, also the kind of
    // queue and the list's id ([smartKind], [smartOrigin]): Smart Shuffle only adds to some kinds ([QueueState.smartAllowed]).
    val smart: Boolean = false, val smartPicks: List<String> = emptyList(), val smartKind: String = "", val smartOrigin: String? = null,
)

/**
 * queue.json's text from what the player holds: each lined-up item's stored song ([songJson], as [toMediaItem] put it in
 * the item; null or unreadable ones are left out), where playback is, and shuffle ([order]: the play order by index,
 * kept only when every item made it into the list) and repeat; [autoplayStart], [marked] (item indices) and [queued]
 * as [SavedQueue] holds them; [smart] is the queue's source while Smart Shuffle is on (null when off) and [smartPicks]
 * the songs it added. 1.8.7: the songs are read and written again here, off the
 * main thread (with 1,100 songs lined up it held the main thread for up to 200 ms after every song change on the A16).
 */
internal fun savedQueueText(
    songJson: List<String?>, index: Int, positionMs: Long, title: String, shuffle: Boolean, order: List<Int>, repeat: Int,
    autoplayStart: Int = -1, marked: Set<Int> = emptySet(), queued: Collection<String> = emptyList(),
    smart: QueueSource? = null, smartPicks: Set<String> = emptySet(),
): String {
    val read = songJson.map { s -> s?.let { runCatching { InnerTube.json.decodeFromString(Song.serializer(), it) }.getOrNull() } }
    val songs = read.filterNotNull()
    // The items' own indices of the songs kept: one left out moves those after it up.
    val kept = read.indices.filter { read[it] != null }
    val q = SavedQueue(
        songs, index, positionMs, title, shuffle = shuffle, shuffleOrder = if (shuffle && songs.size == songJson.size) order else emptyList(), repeat = repeat,
        autoplayStart = if (autoplayStart < 0) -1 else kept.count { it < autoplayStart },
        marked = kept.indices.filter { kept[it] in marked }, queued = queued.toList(),
        smart = smart != null, smartPicks = if (smartPicks.isEmpty()) emptyList() else songs.mapNotNull { s -> s.id.takeIf { it in smartPicks } }.distinct(),
        smartKind = smart?.kind?.name.orEmpty(), smartOrigin = smart?.originId,
    )
    return InnerTube.json.encodeToString(SavedQueue.serializer(), q)
}

/**
 * What the player holds as queue.json's text ([savedQueueText]). Here only what the player has to be asked for is read (the
 * main thread): each item's stored song as it is, the place, and the play order while shuffled, walked from its first song.
 * The text itself is put together by whoever calls the result.
 */
internal fun queueTextOf(player: ExoPlayer, q: QueueState): () -> String {
    val count = player.mediaItemCount
    val songJson = List(count) { player.getMediaItemAt(it).mediaMetadata.extras?.getString(EXTRA_SONG) }
    val shuffle = player.shuffleModeEnabled
    val order = if (shuffle) player.shuffleOrder.let { so ->
        generateSequence(so.firstIndex.takeIf { it != androidx.media3.common.C.INDEX_UNSET }) { i -> so.getNextIndex(i).takeIf { it != androidx.media3.common.C.INDEX_UNSET } }
            .take(count).toList()
    } else emptyList()
    val index = player.currentMediaItemIndex; val position = player.currentPosition
    val title = q.source.value.title; val repeat = player.repeatMode
    val autoplayStart = q.autoplayStart.value; val queued = q.userQueued.value
    val marked = (0 until count).filterTo(HashSet()) { player.getMediaItemAt(it).queuedMark }
    // I257: Smart Shuffle only while it's really on for this queue.
    val smart = q.source.value.takeIf { shuffle && q.smartShuffle.value && q.smartAllowed() }
    val smartPicks = q.smartPicks.value
    return { savedQueueText(songJson, index, position, title, shuffle, order, repeat, autoplayStart, marked, queued, smart, smartPicks) }
}

/** What a resumed Prism plays ([resumptionOf]): the saved queue's songs, from [index] at [positionMs]. */
internal data class Resumption(val songs: List<Song>, val index: Int, val positionMs: Long, val title: String, val marked: Set<Int> = emptySet())

/**
 * What a headset button or the system's resume card starts after Prism was closed or killed (#388): the saved queue
 * ([queueText], queue.json) at the kept place ([place], queue-place.json, when newer and its song is still queued), else
 * at the queue file's own place. Null when nothing was saved or it can't be read.
 */
internal fun resumptionOf(queueText: String?, place: QueuePlace?): Resumption? {
    val q = queueText?.let { runCatching { InnerTube.json.decodeFromString(SavedQueue.serializer(), it) }.getOrNull() } ?: return null
    if (q.songs.isEmpty()) return null
    val (index, position) = PlaceKeeper.start(q.songs.map { it.id }, q.index, q.positionMs, place, placeIsNewer = true)
    return Resumption(q.songs, index.coerceIn(0, q.songs.lastIndex), position.coerceAtLeast(0), q.title, q.marked.toSet())
}

/** Reads the saved queue (`queue.json` and newer `queue-place.json`), matching [PlaybackService.onPlaybackResumption]. */
internal fun savedResumption(context: Context): Resumption? {
    val queueFile = File(context.filesDir, "queue.json")
    val queueText = runCatching { queueFile.readText() }.getOrNull() ?: return null
    val placeFile = File(context.filesDir, "queue-place.json")
    val place = runCatching {
        if (!placeFile.exists() || placeFile.lastModified() < queueFile.lastModified()) null
        else InnerTube.json.decodeFromString(QueuePlace.serializer(), placeFile.readText())
    }.getOrNull()
    return resumptionOf(queueText, place)
}

/** A saved queue's songs as the player's items, the listener's added copies marked again. */
internal fun queueItems(songs: List<Song>, marked: Set<Int>) =
    songs.mapIndexed { i, s -> s.toMediaItem().let { if (i in marked) it.withQueuedMark(true) else it } }

private val MUSIC_AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
    .setUsage(C.USAGE_MEDIA)
    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
    .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_AUTO)
    .build()
@OptIn(UnstableApi::class)
open class PlaybackService : MediaLibraryService(), Player.Listener {
    private val c by lazy { container }
    lateinit var player: ExoPlayer
        private set
    private lateinit var session: MediaLibrarySession
    private val tree by lazy { MediaTree(c) }
    lateinit var effects: AudioEffects
        private set
    /** Headphone correction (AutoEq): first, so the spatializer and the limiter work on the corrected sound. */
    /** Sing: the song's vocals taken out as it plays (first, on the music as it came from the decoder). */
    private val vocalsMade = lazy { com.prism.music.playback.sing.VocalStemProcessor(c.sing) }
    private val vocals by vocalsMade
    private val headphoneEq = ParametricEqProcessor()
    /** Skip silence for songs: their start and end only (#210); episodes keep Media3's skipper. */
    private val edges = EdgeSilenceProcessor()
    /**
     * Automix's effects on the song playing (1.8.8, plan-mix §3.3.2): after the silence trimmer (its song time counts
     * what that left out) and before the EQ. With no transition under way it copies the sound through untouched.
     */
    private val transitionFx = TransitionFx(shiftMs = { edges.skippedMs })
    private val spatial = SpatialAudioProcessor()
    /** Told of each stream looked up; a field, so this service takes back only its own ([onDestroy]). */
    private val streamResolved: (String) -> Unit = { id -> scope.launch { applyStreamStats(id) } }
    /** "Pause when muted" (#157). */
    private val muteWatch by lazy { MuteWatch(this, player, casting = { c.cast.casting || c.pcBridge.routing }, on = { c.settings.current.behavior.pauseOnMute }, onPausedByMute = { c.player.onPausedByMute() }) }
    /** "Play only when it can be heard": holds a play request while it would be silent (Settings → Playback). */
    private var guardAttached = false
    private val playbackGuard by lazy {
        PlaybackGuard(
            PlaybackGuard.AndroidWatcher(this),
            { c.settings.current.behavior.playOnlyWhenAudible },
            { c.settings.current.behavior.pauseOnMute },
            { c.settings.current.behavior.switchDevices },
            object : PlaybackGuard.Controls {
                override val silent: Boolean
                    get() = runCatching {
                        val s = c.settings.current
                        val phoneMuted = (audioManager?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: 1) == 0
                        // Prism's own volume can be at 0 with the phone's up; the phone's 0 silences Prism's sound either way.
                        phoneMuted || (s.volumeControl == com.prism.music.data.prefs.VolumeControl.PRISM && s.appVolume <= 0f)
                    }.getOrDefault(false)
                override val routedOutput: OutputReturn.Sink?
                    get() = runCatching {
                        // The route carrying media, not merely a connected device: during a switch the new pair or dongle
                        // can be listed while the sound still comes out of the phone.
                        com.prism.music.data.currentOutput(this@PlaybackService, c.player.preferredOutput.value)?.toSink()
                    }.getOrNull()
                override val awaitingReturn: Boolean get() = c.player.awaitingOutput
                override val speakerPicked: Boolean
                    get() = c.player.preferredOutput.value?.let { com.prism.music.data.isPhoneOutput(it.type) } == true
                // Playing on a PC: the phone's own output (its volume, what's connected to it) isn't what's heard.
                override val blocked: Boolean get() = c.cast.casting || carControllers.isNotEmpty() || inCall() || c.pcBridge.routing
                override val playWhenReady: Boolean get() = player.playWhenReady
                override fun pause() = player.pause()
                override fun play() = player.play()
            },
            memory = PlaybackGuard.AndroidMemory(this),
        )
    }
    /** "Pause when face down" (1.8.5): made only while the setting is on ([faceDownSetting]); null otherwise. */
    private var faceDown: FaceDown? = null
    /** "Pause for navigation voice" (1.8.9.5, I41 #627): made only while it holds focus ([focusRoute]); null otherwise. */
    private var pauseOnDuck: PauseOnDuckFocus? = null
    /** I41: who holds audio focus, ExoPlayer or [pauseOnDuck] (or nobody while casting); made right after the player. */
    private lateinit var focusRoute: FocusRoute
    private val normalizer = NormalizerProcessor()
    private val hiResNormalizer = NormalizerProcessor()
    /** Play on a PC: the equalizer, bass and loudness boost in the sound itself while it goes to the PC (Android's effects don't). */
    private val bridgeFx = com.prism.music.bridge.BridgeEffectsProcessor({ c.pcBridge.routing }, { eqNow })
    /** 1.8.8.5: how loud the main player's sound is now, and the skip-blend head's ([SkipFade]'s level match). */
    private val mainLevel = LevelMeter()
    /**
     * #761: the main player's sound as it comes from the decoder (first in its chain), compared with a blend's second
     * player's to find what their positions can't show. Only kept while a blend's second player is around ([mixTail]).
     */
    private val soundProbe = SoundProbe()
    private val soundAligner by lazy { SoundAligner(soundProbe.ring, scope) }
    private val soundWatch by lazy { SoundWatch(soundProbe.ring, soundAligner) }
    @Volatile private var headLevel: LevelMeter? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val likeCommand = SessionCommand("prism.LIKE", Bundle.EMPTY)
    private val shuffleCommand = SessionCommand("prism.SHUFFLE", Bundle.EMPTY)
    private val repeatCommand = SessionCommand("prism.REPEAT", Bundle.EMPTY)
    private val lyricsCommand = SessionCommand("prism.CAR_LYRICS", Bundle.EMPTY)
    private val radioCommand = SessionCommand("prism.RADIO", Bundle.EMPTY)
    private val dislikeCommand = SessionCommand("prism.DISLIKE", Bundle.EMPTY)
    // 1.7.4: buttons the listener can put beside play (Settings → Player → Buttons → Notification and car).
    private val back10Command = SessionCommand("prism.BACK_10", Bundle.EMPTY)
    private val ahead30Command = SessionCommand("prism.AHEAD_30", Bundle.EMPTY)
    /** The persistent card's buttons (Settings → Gestures & buttons → Persistent controls), one command each. */
    private val persistentCommands = PersistentAction.entries.associateWith { SessionCommand("prism.PERSISTENT.${it.key}", Bundle.EMPTY) }
    /**
     * The compatibility card's Play slot: that card hides the native play/pause, so this is its play control (and so
     * releases the 2.4 GHz switch, unlike the card's shuffle/quick-pick buttons).
     */
    private val cardPlayCommand = SessionCommand("prism.CARD_PLAY", Bundle.EMPTY)
    private val customCommands get() = listOf(likeCommand, shuffleCommand, repeatCommand, lyricsCommand, radioCommand, dislikeCommand, back10Command, ahead30Command) + persistentCommands.values + cardPlayCommand
    /** What the media session (Android Auto, the notification) sees: the player, with lyrics laid over the title and cover. */
    private lateinit var sessionPlayer: LyricsOverlayPlayer
    private lateinit var carLyrics: CarLyrics
    /** Android Auto's connections to Prism. */
    private val carControllers = HashSet<MediaSession.ControllerInfo>()
    /** I203: the song [id] can play with no connection: a download (lossless files count), a file on the phone, or fully cached. */
    private fun canPlayHere(id: String?): Boolean {
        if (c.network.isOnline()) return true
        if (id.isNullOrBlank()) return false
        // Downloaded or a file on the phone or fully cached; or a music video kept under its song's download.
        return c.availableOffline(id) || c.downloadStandIns.value[id]?.let { c.downloads.isDownloaded(it) } == true
    }


    /**
     * #741: the restored queue was got ready for a car that connected ([prepareForCar]) and hasn't been ready or played
     * since. An error now leaves it where it is, paused ([onPlayerError]): nothing skips or starts by itself.
     */
    private var carQuietPrepare = false
    /** The queue came back with this service ([restoreQueue]) and hasn't been got ready, played or closed since. */
    private var restoredIdle = false
    private var playStartedAt = 0L
    private var accumulatedMs = 0L
    private var trackedSong: Song? = null
    /** What [trackedSong] is playing as part of, read when it starts (the queue may change before its play is counted). */
    private var trackedSource: String? = null
    /** The tracked play doesn't count towards taste (an excluded song, playlist or artist). */
    private var trackedExcluded = false
    private val retries = HashMap<String, Int>()
    /** A song whose connection failed is tried again in place, or waited on while offline (1.8.7, plan 4.4). */
    private val netRetry = NetworkRetry()
    private var netJob: Job? = null
    /** Songs that failed on this network: their stream block is lifted when the phone moves to another one. */
    private val failedHere = FailedOnThisNetwork()
    /** #845: a song's refused link is forgotten as it comes, also while the song is read ahead, and only so often. */
    private val refusedLinks = RefusedLinks { id, code, count ->
        AudioDiagnostics.log("stream", "$id's link was refused ($code) as it loaded, $count of ${RefusedLinks.MAX}" + if (count < RefusedLinks.MAX) ": asking for another" else ": no more tries for now")
        c.streams.invalidate(c.soundFrom[id] ?: id, refused = code == 403)
        AudioDiagnostics.session.reResolve()
    }
    /** When each music video last got its streams asked for afresh after an error ([videoRetryAllowed]). */
    private val videoRetriedAt = HashMap<String, Long>()
    private var saveJob: Job? = null
    private var extrasJob: Job? = null
    /** YouTube's loudness figure for the form now playing (its video's, the picked version's; 1.1.3). */
    private var formExtrasJob: Job? = null
    /** The Quick picks made behind the music, and the library brought up to date behind it (one of each at a time). */
    private var quickPicksJob: Job? = null
    private var librarySyncJob: Job? = null
    /** When each was last done, so pressing the button again doesn't sync the same thing over and over. */
    private var quickPicksMadeAt = 0L
    private var librarySyncedAt = 0L
    /** The persistent card's shuffle buttons: one set being made at a time, a burst of taps is one press ([PressGate]). */
    private val persistentPress = PressGate<PersistentAction>()

    private lateinit var lockScreen: com.prism.music.ui.lockscreen.LockScreenGate
    private val silentKeepAlive by lazy { SilentKeepAlive(this) }
    /** The persistent card's notification, with the play/pause button left out while it reports playing. */
    private lateinit var notificationProvider: PersistentNotificationProvider
    /** A real song that isn't playing: the persistent card takes its place while Prism is out of sight. */
    private var pausedForControls = false
    /** The persistent card's reactivation (see [reactivatePersistentCard]). */
    private var reactivatingCard = false
    /** Set when a card dismissal arrives while the screen is off, so reactivation waits until it turns back on. */
    private var pendingCardReactivation = false
    /** When Prism's own player last stopped playing ([SystemClock.elapsedRealtime]), so the silent pulse doesn't yield to our own draining audio. */
    private var lastOwnPlaybackAt = 0L
    /** Which placeholder item the card shows: a new one on each reactivation (see [placeholderItem]). */
    private var placeholderPulse = 0
    /** How far ahead a picture is loaded on this network, kept as the settings or the network change: it's asked often. */
    @Volatile private var pictureAheadUs = PictureGate.AHEAD_US
    /** #845: how much of a music video's picture is loaded: a little ahead while it's seen, none while it isn't. */
    internal val pictures = PictureGate(
        aheadUs = { pictureAheadUs },
        soundRunsAhead = PlayerBuffers.mainBytes() >= PlayerBuffers.MAIN_MAX_BYTES,
    )
    internal lateinit var pictureSight: PictureSight

    /** A video was just asked for with Prism on screen: the player opens on it. */
    internal fun expectPicture() { if (::pictureSight.isInitialized) pictureSight.expect() }
    /** L2's bubble: stopped by hand in [onDestroy], before the player goes, not left to the scope's end. */
    private var floatingLyrics: com.prism.music.ui.floating.FloatingLyrics? = null

    /**
     * #569: another of the per-icon services ([PlaybackServices]) was already running in this process when this one was
     * made (an icon change, then the system's media controls or a car reaching the old one while Prism reached the new).
     * Two sessions closed Prism, music and all. This one makes no player and no session and stops itself; it plays only
     * if something connects to it again once the other has gone ([onGetSession]).
     */
    private var standby = false

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val other = PlaybackServices.running
        if (other != null && other != this::class.java) {
            standby = true
            AudioDiagnostics.init(this)
            val line = "a second playback service (${this::class.java.simpleName}) started beside ${other.simpleName}: stopped"
            android.util.Log.w("PrismControl", line)
            AudioDiagnostics.log("control", line)
            stopSelf()
            return
        }
        begin()
    }

    /** Everything the service is: its player, its session and what follows the settings. */
    private fun begin() {
        notificationProvider = PersistentNotificationProvider(this)
        setMediaNotificationProvider(notificationProvider)
        PlaybackServices.running = this::class.java
        if (com.prism.music.BuildConfig.DEBUG) {
            PlaybackServices.failForTest = { onPlayerError(it) }
            PlaybackServices.taskRemovedForTest = { onTaskRemoved(null) }
        }
        AudioDiagnostics.init(this)
        AudioDiagnostics.session.reset()
        // Media3's own audio warnings (spurious AudioTrack timestamps, position jumps…) go into the diagnostics too.
        androidx.media3.common.util.Log.setLogger(object : androidx.media3.common.util.Log.Logger {
            private val system = androidx.media3.common.util.Log.Logger.DEFAULT
            override fun d(tag: String, message: String, throwable: Throwable?) = system.d(tag, message, throwable)
            override fun i(tag: String, message: String, throwable: Throwable?) = system.i(tag, message, throwable)
            override fun w(tag: String, message: String, throwable: Throwable?) {
                system.w(tag, message, throwable)
                AudioDiagnostics.log("media3", "W $tag: $message" + (throwable?.let { " ($it)" } ?: ""))
            }
            override fun e(tag: String, message: String, throwable: Throwable?) {
                system.e(tag, message, throwable)
                AudioDiagnostics.log("media3", "E $tag: $message" + (throwable?.let { " ($it)" } ?: ""))
            }
        })
        effects = AudioEffects(this)
        // D62: each song's gain from its very first sample, not the last song's until the main thread catches up.
        normalizer.songGainDb = ::startingGain
        hiResNormalizer.songGainDb = ::startingGain
        // 1.8.8.1: debug builds' output recorder (OutputTap); null in release builds.
        OutputTap.installIfDebug(this)
        val mainTap = OutputTap.recorder?.processor("main") { edges.skippedMs }
        // Lossless mode keeps hi-res files (24-bit FLAC) at full resolution instead of rounding to 16-bit.
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink {
                val floatOutput = enableFloatOutput || c.settings.current.lossless
                // I106: hi-res PCM skips the chain below on float output, tee included, so the sink taps it itself.
                return VisualizerSink(DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(floatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    // The phone's AudioTrack, or the PC while playing on one.
                    .setAudioOutputProvider(com.prism.music.bridge.PcOutputProvider(context, c.pcBridge))
                    // The visualizer's tap last (1.7.4): what you hear; it passes the sound through untouched and
                    // only copies it while a visualizer is on screen. Songs' silence is trimmed after Sing (which
                    // counts the song's own frames) and before the effects, through a chain that tells the player what
                    // was left out (#210).
                    .setAudioProcessorChain(
                        EdgeSilenceProcessor.Chain(
                            edges, listOfNotNull(soundProbe, vocals, edges, transitionFx, headphoneEq, spatial, normalizer, bridgeFx, mainLevel, mainTap, androidx.media3.exoplayer.audio.TeeAudioProcessor(VisualizerTap)).toTypedArray(),
                        )
                    )
                    .build(), floatOutput, hiResNormalizer)
            }

            override fun buildAudioRenderers(
                context: Context, extensionRendererMode: Int, mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.audio.AudioRendererEventListener, out: ArrayList<androidx.media3.exoplayer.Renderer>,
            ) {
                super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
                FlacFloatGuardRenderer.install(out, context, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener)
            }
        }
        // #845: a picture that comes back joins the sound when it's there; the sound doesn't stop for it.
        renderers.setAllowedVideoJoiningTimeMs(PictureGate.JOIN_MS)
        // One reading of "Pause for navigation voice" for both the builder and [focusRoute], so they can't disagree (I41).
        val pauseOnDuckAtStart = c.settings.current.behavior.pauseOnDuck
        player = ExoPlayer.Builder(this, renderers)
            // Start (and resume after a switch to video) once 1 s is buffered rather than 2.5 s. Ahead of that, the whole
            // song: it used to keep only 30–60 s, so a signal drop longer than that (a tunnel, a lift, a weak spot) stalled
            // a streamed song even though the rest of it is only a few MB. Kept loading in one go (min = max), and the
            // song cache keeps what's loaded. 32 MB at most (a music video's picture has a limit of its own, [pictures]);
            // a quarter of the heap on a phone with a small one (I75: a 48 MB heap ran out with a blend's player beside it).
            .setLoadControl(PlayerBuffers.mainLoadControl(WHOLE_SONG_MS))
            .setTrackSelector(pictures.selector(this))
            .setMediaSourceFactory(
                PrismMediaSourceFactory(
                    c.playbackDataSourceFactory(), c.videoDataSourceFactory(),
                    localFiles(),
                    localAudio = { item -> losslessFileFor(item) },
                    liveDsf = c.liveDataSourceFactory(),
                    prepareGate = c.cast.prepareGate,
                    // C27: offline past the grace, a stream that can't be had is reported at once (not after 3 s of retries);
                    // a moment's loss (a handover, a flap) still gets Media3's retries.
                    offline = { c.network.offlineForMs() >= com.prism.music.data.NetworkState.OFFLINE_GRACE_MS },
                    refusals = refusedLinks,
                    pictures = pictures,
                )
            )
            .setAudioAttributes(
                MUSIC_AUDIO_ATTRIBUTES,
                focusHolder(local = true, pauseOnDuck = pauseOnDuckAtStart) == FocusHolder.PLAYER,
            )
            .setHandleAudioBecomingNoisy(true)
            // Wi-Fi kept awake too to start with; once the songs playing now and next are known to be on the phone,
            // only the processor ([applyWakeMode]).
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        // Matching the display to the video's frame rate also throttled the whole
        // app (lyrics included) to 60 Hz; the UI should stay at the panel's full rate.
        player.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        // Shuffled, Previous goes back to the song played last (see HistoryShuffleOrder).
        player.setShuffleOrder(HistoryShuffleOrder(IntArray(0)) { player.currentMediaItemIndex })
        player.addListener(this)
        // Attached now, not from the settings collector later: with the setting on, ExoPlayer was built without focus,
        // so [PauseOnDuckFocus] must hold it from the first play (I41).
        focusRoute = FocusRoute(pauseOnDuckPort, pauseOnDuck = pauseOnDuckAtStart)
        player.addAnalyticsListener(StatsListener())
        player.addAnalyticsListener(DiagnosticsListener())
        if (com.prism.music.BuildConfig.DEBUG) PlaybackServices.playerForTest = player
        // (Its position already counts the silence left out.)
        mainTap?.let { OutputTap.recorder?.watch(it, player) { 0L } }
        applySkipSilence()
        pictureSight = PictureSight(
            pictures, player, c.visible, scope,
            shown = { player.surfaceSize.width > 0 || !c.cast.casting && c.playerInSight() && PictureSight.videoNext(player) },
        ) { seen ->
            c.pictureSeen.value = seen
            if (player.currentMediaItem?.videoModeId != null) AudioDiagnostics.log("video", if (seen) "the picture is seen: it's loaded again" else "nobody can see the picture: no more of it is loaded")
        }.also { it.start() }
        scope.launch { c.playerShown.collect { pictureSight.look() } }
        lockScreen = com.prism.music.ui.lockscreen.LockScreenGate(this, c.settings.flow, player, scope).also { it.start() }
        // L2 floating lyrics (off by default): taken down with [scope] as the service ends.
        floatingLyrics = com.prism.music.ui.floating.FloatingLyrics.startFor(this, c, player, scope)

        sessionPlayer = LyricsOverlayPlayer(player) { c.settings.current.behavior.previousAlwaysBack }
        // Compatibility mode (on by default for vivo/iQOO): report the placeholder as playing, since OriginOS hides a
        // paused media session's card on the lock screen and in the shade.
        sessionPlayer.setPlaceholderAsPlaying(c.settings.current.persistent.compatibility)
        // The persistent card's own item: no URI, only the title, subtitle and the app's icon. (Android needs a window
        // in the session's timeline to show controls at all.)
        sessionPlayer.setPlaceholderItem(placeholderItem())
        sessionPlayer.onPlaceholderPlay = { pressCardPlay() }
        sessionPlayer.onPlaceholderPaused = { reactivatePersistentCard() }
        carLyrics = CarLyrics(this, c, player, sessionPlayer, scope)
        // The lyrics button works the car's switch in a car and the notification's elsewhere (#392).
        carLyrics.onPlaceChange = { updateButtons() }
        carLyrics.start()
        session = MediaLibrarySession.Builder(this, sessionPlayer, LibraryCallback())
            // #569: each icon's service has a session id of its own, so two alive at once can never throw "Session ID must
            // be unique" (which closed Prism). Media3's default is "" for every one.
            .setId(this::class.java.name)
            // Covers for the notification, lock screen and car come through Prism's image loader, so saved ones show offline (#54).
            // Each request gets a fresh copy: a ROM that recycles the session's cover can't crash the next update (#594).
            .setBitmapLoader(CoilBitmapLoader.forSession(CoilBitmapLoader(this, scope)))
            .setSessionActivity(
                PendingIntent.getActivity(
                    this, 0,
                    // On a TV, Prism TV's own screen (1.8.0).
                    Intent(this, if (com.prism.music.ui.tv.TvDevice.isTv(this)) com.prism.music.TvActivity::class.java else com.prism.music.PrismActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            )
            .build()
        // A car's Library and Liked songs fill in when the library loads or changes after they were opened (Reddit 1.8.8).
        tree.watchLibrary(scope) { id, count -> session.notifyChildrenChanged(id, count, null) }
        // Wear OS (a watch's media controls) has its own keys for keeping the skip
        // buttons: without them it puts the first custom buttons (like, shuffle) where
        // previous/next go. Media3 only sets the phone/Auto equivalents. Set after build():
        // only a change of session extras reaches the platform session's extras.
        session.setSessionExtras(Bundle().apply {
            putBoolean("android.support.wearable.media.extra.RESERVE_SLOT_SKIP_TO_PREVIOUS", true)
            putBoolean("android.support.wearable.media.extra.RESERVE_SLOT_SKIP_TO_NEXT", true)
        })
        // PersistentNotificationProvider (set at the start of begin()) provides the notification icon and compatibility controls.
        // Keep the media notification (and the system media controls) up for a
        // paused or restored queue, not only while audio is actively playing.
        // Not after the listener swiped it away, until something plays again ([closedFromNotification]).
        setShowNotificationForIdlePlayer(
            if (notificationClosed()) MediaSessionService.SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER
            else MediaSessionService.SHOW_NOTIFICATION_FOR_IDLE_PLAYER_ALWAYS,
        )
        // Android refuses a foreground service started from the background unless the start is exempt (a media button,
        // the system's own media controls); a play from another app then can't make sound. Logged for #187.
        setListener(object : MediaSessionService.Listener {
            override fun onForegroundServiceStartNotAllowedException() =
                AudioDiagnostics.log("control", "Android refused to bring playback to the foreground (started from the background)")
        })

        effects.attach(player.audioSessionId)
        // #519: the effects are made once the session has a track on it, never on an empty one (AudioEffects' note).
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
                effects.trackReady()
                // #510: whether this output can play a speed or pitch other than 1× ([speedPlays]).
                val could = speedPlays
                speedPlays = SpeedOutput.plays(audioTrackConfig.encoding, audioTrackConfig.offload, audioTrackConfig.tunneling)
                if (!speedPlays && could) AudioDiagnostics.log("speed", "this output plays at 1× only (${AudioEffects.encodingName(audioTrackConfig.encoding)}): the picked speed and pitch wait")
                if (speedPlays && !could) { restoreMusicSpeed(); if (!mixing()) applyPitch() }
            }
        })
        scope.launch { effects.refused.collect { c.eqRefused.value = it } }
        c.onStreamResolved = streamResolved
        // The equalizer as set, or the preset picked for the output playing now (the car's, the earbuds'; A3).
        scope.launch {
            kotlinx.coroutines.flow.combine(c.settings.flow.map { it.eq }, c.headphoneEq.output, c.eqPresets.outputs, c.eqPresets.saved) { eq, out, map, saved ->
                com.prism.music.data.prefs.EqPresetStore.effective(eq, out?.key, map, saved)
            }.distinctUntilChanged().collect { eqNow = it; effects.apply(it) }
        }
        scope.launch { c.settings.flow.map { it.skipSilence to it.sound.skipSilenceEpisodes }.distinctUntilChanged().collect { applySkipSilence() } }
        scope.launch { c.settings.flow.map { it.sound.normalizeTarget to it.sound.normalizeAlbums }.distinctUntilChanged().drop(1).collect { applyNormalization(GainReason.SETTINGS) } }
        sessionPlayer.gentle = ::gentle
        // I41: a pause asked while "Pause for navigation voice" holds the music paused cancels the resume.
        sessionPlayer.pauseAsked = { pauseOnDuck?.listenerPaused() }
        scope.launch {
            c.settings.flow
                .map {
                    Triple(
                        it.behavior.pauseOnMute,
                        it.behavior.playOnlyWhenAudible,
                        if (it.volumeControl == com.prism.music.data.prefs.VolumeControl.PRISM) it.appVolume else 1f,
                    )
                }
                .distinctUntilChanged()
                .collect {
                    muteWatch.update()
                    if (!guardAttached) {
                        player.addListener(playbackGuard)
                        guardAttached = true
                        c.player.onPlayFromControl = { playbackGuard.playFromControl() }
                        sessionPlayer.onPlayFromControl = { sessionPlayControl() }
                    }
                    playbackGuard.update()
                }
        }
        scope.launch { c.settings.flow.map { it.behavior.faceDownPause }.distinctUntilChanged().collect { faceDownSetting(it) } }
        scope.launch { c.settings.flow.map { it.behavior.pauseOnDuck }.distinctUntilChanged().collect { focusRoute.update(pauseOnDuck = it) } }
        scope.launch { c.settings.flow.map { it.audioDiagnostics }.distinctUntilChanged().collect { on -> AudioDiagnostics.setEnabled(on) { AudioDiagnostics.about(c) } } }
        // The buttons beside play follow Settings → Player → Buttons as soon as they're changed.
        scope.launch { c.settings.flow.map { it.sessionButtons }.distinctUntilChanged().drop(1).collect { updateButtons() } }
        // Persistent controls: the master switch, compatibility mode and its four buttons, live.
        scope.launch {
            c.settings.flow.map { it.persistent }.distinctUntilChanged().collect {
                syncPlaceholder()
                updateButtons()
            }
        }
        sightWatch()
        scope.launch {
            kotlinx.coroutines.flow.combine(c.settings.flow, c.network.metered) { s, metered ->
                val q = com.prism.music.data.stream.AudioPick.quality(s.audioQuality, s.cellularQuality, s.lossless, s.dataSaver, metered, premiumInHand = false)
                PictureGate.aheadUs(low = q.quality == com.prism.music.data.prefs.AudioQuality.LOW, saving = s.dataSaver && metered)
            }.collect { pictureAheadUs = it }
        }
        // The waveform progress bar picked: the playing song (and what's next) get their outlines now, not at the next song.
        scope.launch {
            c.settings.flow.map { it.scrubberStyle == com.prism.music.data.prefs.ScrubberStyle.WAVE }.distinctUntilChanged().drop(1).collect { on ->
                if (on && ::player.isInitialized) scanAhead(player.currentMediaItem, *upcoming(QUEUE_AHEAD).toTypedArray())
            }
        }
        scope.launch { c.settings.flow.map { it.autoplay }.distinctUntilChanged().drop(1).collect { onAutoplayChanged(it) } }
        // "Keep playing videos" switched off: songs already lined up as their videos go back to songs.
        scope.launch { c.settings.flow.map { it.videoContinues }.distinctUntilChanged().drop(1).collect { if (it) armNextVideo() else disarmVideos() } }
        // Download songs ahead: a new number takes effect for the queue playing now.
        scope.launch { c.settings.flow.map { it.downloadQueueAhead }.distinctUntilChanged().drop(1).collect { downloadUpcoming() } }
        // #281: videos off on mobile data. Nothing happens here for anyone who hasn't chosen it: it never changes.
        scope.launch {
            kotlinx.coroutines.flow.combine(
                c.settings.flow.map { it.behavior.noVideoOnData && it.dataSaver }.distinctUntilChanged(), c.network.online, c.network.metered,
            ) { chosen, online, metered -> VideoOnData.off(chosen, true, online, metered) }
                .distinctUntilChanged().drop(1)
                .collectLatest { off ->
                    if (off) delay(VideoOnData.SETTLE_MS)
                    onVideosOffChanged(off)
                }
        }
        scope.launch { c.settings.flow.map { it.spatial to it.spatialAmount }.distinctUntilChanged().collect { (on, amount) -> spatial.configure(on, amount) } }
        scope.launch { c.settings.flow.map { it.normalize }.distinctUntilChanged().collect { applyNormalization(GainReason.SETTINGS); scanAhead() } }
        // Prism's own volume (#116), when the player's slider is set to it; full otherwise (the phone's volume rules).
        scope.launch {
            c.settings.flow.map { if (it.volumeControl == com.prism.music.data.prefs.VolumeControl.PRISM) it.appVolume else 1f }.distinctUntilChanged()
                .collect { NormalizerProcessor.appVolume = NormalizerProcessor.volumeFor(it) }
        }
        // The correction for whatever headphones are playing (none for the speaker, the car, or anything not picked for).
        scope.launch {
            c.headphoneEq.active.collect { b ->
                headphoneEq.configure(b?.profile, b?.strength ?: 1f)
            }
        }
        scope.launch { c.library.likedIds.collect { updateButtons() } }
        // I203: the download list loads in the background; a car that connected before it arrived gets the restored song when it does.
        // Only that restored queue: one the listener stopped (Prism swiped away, I330) stays stopped (1.9.0 check, P3).
        scope.launch { c.downloads.downloads.collect { if (carControllers.isNotEmpty() && restoredIdle) prepareForCar() } }
        // Sing: getting the playing and next songs ready, and the key moved for the singer.
        scope.launch {
            kotlinx.coroutines.flow.combine(c.sing.on, c.sing.semitones) { on, st -> on to st }.collect { (on, _) ->
                val pitch = applyPitch()
                AudioDiagnostics.log("sing", "key ${c.sing.semitones.value} (pitch %.3f), Sing ${if (on) "on" else "off"}".format(pitch))
                if (on) singAhead()
            }
        }
        // "Get songs ready while Sing is off" switched on: start with the playing song.
        scope.launch { c.settings.flow.map { it.singAlwaysReady }.distinctUntilChanged().collect { if (it) singAhead() } }
        // Smart Shuffle: picks go in when it's turned on, and leave when it's turned off.
        scope.launch { c.queue.smartOn.collect { on -> if (on) smartAhead() else dropSmartPicks() } }
        // I257: saved with the queue, also when nothing in the queue moves (no pick found, or one kept).
        scope.launch { kotlinx.coroutines.flow.merge(c.queue.smartShuffle.drop(1), c.queue.smartPicks.drop(1)).collect { scheduleSave() } }
        // DJ mode: the set is worked out when it's turned on, and again when its energy curve changes.
        scope.launch { c.dj.on.collect { on -> if (on) djAhead() else { djJob?.cancel(); djSoon?.cancel() } } }
        scope.launch { c.dj.rescan.drop(1).collect { if (c.dj.onNow) djAhead() } }
        scope.launch { c.dj.newSets.drop(1).collect { djNewSet() } }
        // Another network (or back online): songs that failed on the old one may play now (plan 4.4), and the one coming up
        // is looked up afresh too (its lookup ahead of time may have failed, and a link can be bound to the old address).
        scope.launch {
            c.network.changes.drop(1).collect {
                val next = player.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }?.let { player.getMediaItemAt(it).mediaId }
                val ids = failedHere.take(listOf(next)).filterNot { it.startsWith(Song.LOCAL_PREFIX) || it.startsWith(Song.RSS_PREFIX) }
                ids.forEach { c.streams.invalidate(it) }
                c.streams.anotherNetwork()
                refusedLinks.clear()
                AudioDiagnostics.log("network", "another network: ${ids.size} songs' streams asked for afresh (${ids.take(5).joinToString()})")
            }
        }
        scope.launch { c.settings.flow.map { it.djFlow }.distinctUntilChanged().drop(1).collect { resequence() } }
        scope.launch {
            c.settings.flow.map { listOf(it.carLyrics, it.carLyricsStyle, it.carLyricsOnPhone, it.behavior.carLyricsLines) }.distinctUntilChanged().collect {
                carLyrics.refresh(); updateButtons()
            }
        }
        scope.launch {
            var tick = 0
            while (isActive) {
                delay(1000)
                // A held play (volume, no output, headphones away) can end without a device event: a 2.4 GHz dongle
                // already connected becomes the route, or the volume/app volume changes in Prism's own control. A set
                // 2.4 GHz switch is watched too, so music moved back to the chosen pair is held again.
                if (guardAttached && (playbackGuard.holding != null || playbackGuard.switchedNow)) playbackGuard.check()
                // An episode's place is saved every few seconds while it plays.
                if (++tick % 5 == 0 && player.isPlaying) saveEpisodePosition()
                // The persistent card can be swiped away too, and some phones leave no trace of that (no delete intent
                // at all): put it back a moment later. Only while the screen is on, which is when it can be dismissed,
                // and only once it's really gone (posting it again every two seconds kept the phone redrawing it).
                if (tick % 2 == 0 && ::sessionPlayer.isInitialized && sessionPlayer.placeholder && screenOn() && !cardPosted()) triggerNotificationUpdate()
                // A paused song has no card on phones that hide a paused session (OriginOS). Once Prism is out of sight
                // (the card swiped away, the app closed, the screen locked), the persistent controls take its place. Not
                // while the song only waits to be heard or for its Bluetooth output to come back: it's about to play on
                // by itself, so it keeps its own card (and the card's silent track doesn't take the audio focus).
                if (pausedAway()) {
                    if (++pausedAwayTicks >= 2) { pausedAwayTicks = 0; showPersistentControls() }
                } else pausedAwayTicks = 0
                // Widgets' progress bars move on every 15 s (more often would cost battery for little); with the screen
                // off nobody sees them, so they catch up the moment it's back on instead.
                if (tick % 15 == 0 && player.isPlaying) pushWidgets(progressOnly = true)
                else if (widgetsBehind && screenOn()) pushWidgets()
                // Diagnostics: every 10 s of playing, how far ahead it's loaded and what Prism's own processing cost.
                // With the sitting's counts (1.8.7), also kept in diagnostics-summary.json for the soak.
                if (tick % 10 == 0 && player.isPlaying && AudioDiagnostics.enabled) AudioDiagnostics.tick(
                    "at ${player.currentPosition / 1000} s, ${(player.bufferedPosition - player.currentPosition).coerceAtLeast(0) / 1000} s loaded ahead; " +
                        (AudioDiagnostics.summary() ?: "no processing measured"),
                )
                // A song tried again after its connection failed: once it has played well past that place, it starts afresh.
                if (player.isPlaying) player.currentMediaItem?.mediaId?.let { netRetry.playing(it, player.currentPosition) }
                // (Nothing else reads these: with no one looking, no copy is made every second.)
                if (player.mediaItemCount > 0 && (c.nerdStats.subscriptionCount.value > 0 || AudioDiagnostics.enabled)) c.nerdStats.value = c.nerdStats.value.copy(
                    bufferMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0),
                    effects = listOfNotNull(
                        effects.activeSummary.takeIf { it.isNotBlank() && it != "None" },
                        headphoneEq.active?.let { "Headphone correction: ${it.name}" },
                    ).joinToString(" · ").ifEmpty { "None" },
                    audioSessionId = player.audioSessionId,
                )
                // Nothing above has anything to do (paused out of sight, say): asleep until the player, the screen or
                // Prism's screens change, instead of waking the phone every second for nothing. Looked at again now
                // and then all the same, for a change that comes without any of those.
                tickWake.tryReceive()
                if (!tickWanted()) tickWake.receive()
            }
        }
        // The tick wakes for the things its steps follow that the player doesn't report.
        screenIsOn.value = screenOn()
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this, screenReceiver,
                android.content.IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) },
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        scope.launch {
            kotlinx.coroutines.flow.combine(c.visible, screenIsOn, c.settings.flow.map { it.persistent.controls }) { _, _, _ -> Unit }
                .collect { tickWake.trySend(Unit) }
        }
        // A music video nobody can see (none of Prism's screens showing, picture-in-picture counting as one, or the
        // screen off) plays on as its sound: its picture is neither fetched nor decoded until it can be seen again
        // ([applyLiveVideo]).
        scope.launch {
            kotlinx.coroutines.flow.combine(c.visible, screenIsOn) { visible, on -> !visible || !on }
                .distinctUntilChanged()
                .collectLatest { unseen ->
                    // Only after a moment out of sight: turning the phone, or going from one of Prism's screens to
                    // another, hides it for an instant, and the picture would only have to load again.
                    if (unseen) delay(VIDEO_UNSEEN_AFTER_MS)
                    if (videoUnseen == unseen) return@collectLatest
                    videoUnseen = unseen
                    applyLiveVideo()
                    // A video that started out of sight hasn't shown it has a picture: the watchdog looks now.
                    if (!unseen) player.currentMediaItem?.let { item ->
                        if (item.videoModeId != null && videoSeenFine != videoKey(item) && videoWatchdog?.isActive != true) watchVideo(item.mediaId)
                    }
                }
        }
        // The player keeps Wi-Fi awake only while the music may need it ([applyWakeMode]): casting, Listen together
        // and downloads change that without the player hearing of it.
        scope.launch {
            c.downloadState.map { all -> all.values.any { it.state == androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING || it.state == androidx.media3.exoplayer.offline.Download.STATE_QUEUED || it.state == androidx.media3.exoplayer.offline.Download.STATE_RESTARTING } }
                .flowOn(Dispatchers.Default)
                .distinctUntilChanged()
                .collect { downloadsActive = it; applyWakeMode() }
        }
        scope.launch { c.together.state.map { it !is com.prism.music.playback.together.TogetherState.Idle }.distinctUntilChanged().collect { applyWakeMode() } }
        // Measured only while something asks for it (each sample of all that plays is looked at).
        scope.launch { c.settings.flow.map { it.sound.skipBlend }.distinctUntilChanged().collect { mainLevel.on = it } }
        // 1.8.8 "Blend when I skip" (#481): every skip comes through here, the session player's and Prism's own buttons'.
        skipFade = SkipFade(
            main = player,
            buildHead = { item ->
                val level = LevelMeter().also { headLevel = it }
                buildTailPlayer(ShiftProcessor(), startingGain(item, player.currentTimeline) ?: normalizeGainDb, level = level)
            },
            // 1.8.8.5: the chosen song comes in at the level of the one it leaves.
            mainDb = { mainLevel.db },
            headDb = { headLevel?.db ?: Float.NaN },
            mainPeak = { mainLevel.peak },
            headPeak = { headLevel?.peak ?: Float.NaN },
            firstSoundMs = { id -> c.mixTempo.cached(id)?.firstSoundMs ?: 0L },
            on = { c.settings.current.sound.skipBlend },
            light = { c.settings.current.performanceMode || (getSystemService(POWER_SERVICE) as? android.os.PowerManager)?.isPowerSaveMode == true },
            allowed = ::maySkipBlend,
            warm = { item, isNext -> isNext || item.mediaId.startsWith(Song.LOCAL_PREFIX) || c.availableOffline(item.mediaId) },
            held = { c.cast.casting || togetherNow() },
            speed = { musicSpeed },
            pitch = ::pitchNow,
            curve = { c.settings.current.sound.crossfadeCurve },
            state = c.mixState,
            onSettled = ::restoreMusicSpeed,
        )
        sessionPlayer.skipHook = { index, command -> sessionSkipKind(command)?.let { skipFade.press(it, index) } == true }
        // I92: the session shows the chosen song from the press; the heart follows it.
        // (Every change of the song shown, or of the blend's phase: tellShown already skips repeats. A cache of the id
        // here went stale across normal song changes, so a blend back to a song kept the last one's heart.)
        sessionPlayer.follow(skipFade) { updateButtons() }
        if (com.prism.music.BuildConfig.DEBUG) PlaybackServices.skipFadeForTest = skipFade
        mix = MixEngine(
            main = player,
            scope = scope,
            tempo = c.mixTempo,
            // DJ mode blends every song into the next, beat-matched, at Crossfade's automatic length, or at the
            // listener's own when they set one (#502, [DjBlend]).
            // Not while casting: the renderer plays one song at a time (and the phone's own player is muted).
            mixMs = { c.settings.current.let { s -> if ((s.mix.on || c.dj.onNow) && !c.cast.casting) s.mix.seconds * 1000L else null } },
            auto = { c.settings.current.mix.let { m -> DjBlend.automatic(m.on, m.auto, c.dj.onNow) } },
            beatMatch = { c.settings.current.mix.beatMatch || c.dj.onNow },
            harmonic = { from, to ->
                val m = c.settings.current.mix
                if (!DjBlend.keysSetLength(c.dj.onNow, DjBlend.automatic(m.on, m.auto, c.dj.onNow))) null else {
                    val a = c.mixTempo.key(from); val b = c.mixTempo.key(to)
                    if (a?.sure == true && b?.sure == true) MusicKey.clash(a, b) else null
                }
            },
            allowed = ::mayBlend,
            // What the songs can't say about a refusal (#493): which of Sing, casting or Listen together it was.
            whyNot = { from, to -> mixWhyNot(from, to, mixWhyHeld(c.sing.onNow, c.cast.casting, togetherNow())) },
            // Its song's end is waiting for it: no scan makes way for the listener's touches meanwhile (#343).
            scanFromPhone = { id -> scope.launch { MixTempo.urgently { c.mixTempo.measure(id, network = false) } } },
            buildTail = { shift -> mixTail(shift, buildTailPlayer(shift)) },
            onSettled = ::restoreMusicSpeed,
            pitch = ::pitchNow,
            curve = { c.settings.current.sound.crossfadeCurve },
            state = c.mixState,
            skip = skipFade,
            // 1.8.8 Mix it yourself: a playlist's own transitions, from memory (the store follows the queue's playlist).
            playlist = { c.queue.source.value.takeIf { it.kind == QueueKind.PLAYLIST }?.originId },
            custom = { playlist, from, to -> c.transitions.cached(playlist, from, to) },
            customPlayed = { playlist, from, to -> c.transitions.used(playlist, from, to) },
            // 1.8.8 Automix: its effects on both players, the move picked by the songs' scans, keys and shapes.
            // Crossfade's fourth choice (Settings → Playback → Crossfade → Automix).
            automix = { c.settings.current.mix.let { it.on && it.automix } },
            mainFx = transitionFx,
            buildFxTail = { shift, fx -> mixTail(shift, buildTailPlayer(shift, normalizeGainDb, fx)) },
            shapeOf = { id -> c.waves.shape(id) },
            soundApart = { shift -> soundAligner.apart(shift.heard) },
        ).also { it.start() }
        if (com.prism.music.BuildConfig.DEBUG) PlaybackServices.mixForTest = mix
        // Crossfade waits asleep while it's off or nothing plays: what turns it on (the setting, DJ mode, casting
        // ending) wakes it. Casting also changes whether Wi-Fi is kept awake ([applyWakeMode]).
        scope.launch {
            kotlinx.coroutines.flow.combine(c.settings.flow.map { it.mix.on to it.mix.seconds }.distinctUntilChanged(), c.dj.on, c.cast.state) { _, _, _ -> Unit }
                .collect {
                    mix.poke()
                    applyWakeMode()
                }
        }
        // Prism Connect: the speaker or TV being cast to plays what this player plays, and its volume is the session's.
        sessionPlayer.remote = object : LyricsOverlayPlayer.Remote {
            override val volume: Int? get() = if (c.cast.casting) c.cast.volume else null
            override fun setVolume(v: Int) = c.cast.setVolume(v)
        }
        c.cast.attach(player, object : com.prism.music.connect.Cast.Hooks {
            override fun beforeCasting() {
                mix.stopBlend()
                scanJob?.cancel()
                if (c.sing.onNow) c.sing.setOn(false)
                // The renderer gets the sound only: a video goes back to the song synchronously (before casting starts
                // sending state, I73), and episodes play at 1×.
                videoWanted = false
                exitVideoMode()
                c.player.setVideoMode(false) // its spinner too, with a video still being looked up
                if (player.playbackParameters != androidx.media3.common.PlaybackParameters.DEFAULT) player.playbackParameters = androidx.media3.common.PlaybackParameters.DEFAULT
            }

            override fun afterCasting() {
                val now = player.currentMediaItem?.toSong()
                if (now != null) speedFor(now).let { if (it != 1f) player.setPlaybackSpeed(it) }
                applyPitch()
            }

            override fun remoteChanged() = sessionPlayer.remoteChanged()

            // I41: casting decides who holds audio focus together with "Pause for navigation voice" ([focusRoute]).
            override fun phoneSoundChanged(here: Boolean) = focusRoute.update(local = here)
        })
        // Play on a PC: the players' sound goes there while connected, and playback pauses when it goes.
        c.pcBridge.attach(player, object : com.prism.music.bridge.PcAudioBridge.Hooks {
            override fun beforeSwitch() = mix.stopForOutputSwitch()
            override fun routingChanged() {
                // Unplugged headphones on the phone aren't what's heard while the PC plays. (Casting sets its own.)
                if (!c.cast.casting) player.setHandleAudioBecomingNoisy(!c.pcBridge.routing)
                if (guardAttached) playbackGuard.update()
                muteWatch.update()
            }
        }, scope)
        if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
            restoreQueueSync()
            c.player.attach(this@PlaybackService)
            syncPlaceholder()
        } else scope.launch {
            // The saved queue is read and its songs made ready off the main thread, then the connection attaches: a
            // two-thousand-song restore used to hold the main thread for over 100 ms as Prism came up, which landed on
            // the mini player's first slide. The UI waits on `ready` for this, and a command that arrives meanwhile is
            // queued by the connection.
            try {
                restoreQueue()
            } finally {
                // A saved queue that can't be read doesn't leave the player unattached (nothing would play at all).
                c.player.attach(this@PlaybackService)
                syncPlaceholder()
            }
        }
    }

    private lateinit var mix: MixEngine
    private lateinit var skipFade: SkipFade

    /** The song the notification shows, and its buttons act on: the chosen one during a skip-blend (I92). */
    private fun songShown(): MediaItem? = (if (::skipFade.isInitialized) skipFade.shown?.item else null) ?: player.currentMediaItem
    /** How a skip asked through the session player goes ([LyricsOverlayPlayer.skipHook]); null for a move inside the song. */
    private fun sessionSkipKind(command: Int): SkipKind? = when (command) {
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> SkipKind.NEXT
        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> SkipKind.PREVIOUS
        Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION -> SkipKind.JUMP
        else -> null
    }

    /**
     * 1.8.8 (plan-mix §2.3a item 1): Prism's own Next, Previous and queue taps ([PlayerConnection]), which drive the player
     * directly, go through the same skip path as the session player's. [index] for a place given (a queue tap, the song
     * before); otherwise worked out as the player's own Next and Previous would. True when it was taken over.
     */
    internal fun skipBlend(kind: SkipKind, index: Int = C.INDEX_UNSET): Boolean {
        if (!::skipFade.isInitialized) return false
        val target = if (index != C.INDEX_UNSET || kind == SkipKind.JUMP) index else when (kind) {
            SkipKind.NEXT -> player.nextMediaItemIndex
            // As seekToPrevious: the song before only near this one's start, else this one again (which isn't blended).
            SkipKind.PREVIOUS -> if (player.hasPreviousMediaItem() && player.currentPosition <= player.maxSeekToPreviousPosition) player.previousMediaItemIndex else player.currentMediaItemIndex
            SkipKind.JUMP -> index
        }
        return skipFade.press(kind, target)
    }

    /** 1.8.8.5 check: a seek asked for in Prism during a skip-blend lands in the chosen song ([SkipFade.seekChosen]). */
    /** After [index] in the queue, as Player's own Next counts (repeat one moves on as if off): is there a song? */
    internal fun hasNextAfter(index: Int): Boolean = hasNextAfter(player.currentTimeline, index, player.repeatMode, player.shuffleModeEnabled)

    /** #864: the sleep timer's "End of song" went on or off: the crossfade engine looks at once ([MixEngine.wake]). */
    internal fun songEndChanged() { if (::mix.isInitialized) mix.wake() }

    /** The queue place of the song a skip-blend is on its way to, until the player itself has moved there; else null. */
    internal fun blendTarget(): Int? = if (::skipFade.isInitialized) skipFade.shown?.index else null

    internal fun blendSeek(to: (positionMs: Long, durationMs: Long) -> Long): Boolean =
        ::skipFade.isInitialized && skipFade.seekChosen(to)
    /** A new queue replaces what plays ([action]): with "Blend when I skip" on, the song fades out over 200 ms first. */
    internal fun newQueueFade(action: () -> Unit) {
        if (::skipFade.isInitialized) skipFade.fadeOutThen(action) else action()
    }
    /** The equalizer in use now (as set, or the output's own preset). Read on the playback threads too ([bridgeFx]). */
    @Volatile private var eqNow = com.prism.music.data.prefs.EqSettings()

    /** Playing along with others: following a host, or hosting a Listen together session (not a guest who only adds songs). */
    private fun togetherNow(): Boolean =
        c.queue.followingHost || c.together.playsAlong

    /** The last two songs [mayBlend] read: Mix asks at each step (up to 100 a second), and each read decodes the whole song. */
    private var songsRead = listOf<Pair<MediaItem, Song?>>()

    private fun songOf(item: MediaItem): Song? {
        songsRead.firstOrNull { it.first === item }?.let { return it.second }
        return item.toSong().also { songsRead = listOf(item to it) + songsRead.take(1) }
    }

    /**
     * Whether Mix may blend these two: not an album running into its own next track (albums are made to flow on
     * as they are), not live streams or music videos, and not while playing along with others (Listen Together
     * keeps everyone on the same song).
     */
    private fun mayBlend(from: MediaItem, to: MediaItem): Boolean {
        if (!maySkipBlend(from, to)) return false
        val a = songOf(from) ?: return false
        val b = songOf(to) ?: return false
        // Only while an album plays through (a radio or playlist that puts two of an album's songs side by side blends).
        // An album played as a DJ set is a set: it blends.
        return blendsAcrossAlbum(a.album?.id, b.album?.id, c.queue.source.value.kind == QueueKind.ALBUM, c.settings.current.mix.keepAlbums, c.dj.onNow)
    }

    /**
     * [mayBlend] without the album rule, for "Blend when I skip" (plan-mix §2.1: a skip inside an album isn't gapless
     * listening): not live streams or music videos, not podcasts, not while singing along, casting or playing with others.
     */
    private fun maySkipBlend(from: MediaItem, to: MediaItem): Boolean {
        val a = songOf(from) ?: return false
        val b = songOf(to) ?: return false
        if (a.isLive || b.isLive || from.videoModeId != null || to.videoModeId != null) return false
        // Talk doesn't blend.
        if (a.isEpisode || b.isEpisode) return false
        // Singing along: each song plays whole, with its own vocals taken out.
        if (c.sing.onNow) return false
        if (c.cast.casting) return false
        if (togetherNow()) return false
        return true
    }

    /**
     * The second player Mix plays a song's ending on while the next one fades in: the same sources, the same
     * effects (spatial audio, the ending song's normalization, and the equalizer through the shared audio
     * session), on the same output, and no audio focus of its own.
     */
    private fun buildTailPlayer(shift: ShiftProcessor): ExoPlayer = buildTailPlayer(shift, normalizeGainDb)

    /** #761: a blend's second player: its sound and the main player's are kept ([SoundAligner]) until it's released. */
    private fun mixTail(shift: ShiftProcessor, t: ExoPlayer): ExoPlayer {
        soundWatch.made(shift)
        t.addAnalyticsListener(object : AnalyticsListener {
            override fun onPlayerReleased(eventTime: AnalyticsListener.EventTime) = soundWatch.released(shift)
        })
        return t
    }
    /**
     * 1.8.8 Mix it yourself: one of the transition editor's two small players ([MixPreview]) for [item]: the queue's
     * second player's sources and sound at the song's own normalization, with [fx] (Automix's effects) after the shift.
     */
    internal fun buildPreviewPlayer(item: MediaItem, fx: TransitionFx): ExoPlayer =
        buildTailPlayer(ShiftProcessor(), startingGain(item, player.currentTimeline) ?: normalizeGainDb, fx)

    /** [buildTailPlayer] at [gainDb]: a skip-blend's head plays the chosen song at its own normalization (1.8.8). */
    private fun buildTailPlayer(shift: ShiftProcessor, gainDb: Float, fx: TransitionFx? = null, level: LevelMeter? = null): ExoPlayer {
        val s = c.settings.current
        val tailSpatial = SpatialAudioProcessor().apply { configure(s.spatial, s.spatialAmount) }
        val tailNormalizer = NormalizerProcessor().apply { setGainDb(gainDb) }
        // The same headphone correction as the main player, so a blend doesn't change the sound.
        val tailEq = ParametricEqProcessor().apply { c.headphoneEq.active.value.let { configure(it?.profile, it?.strength ?: 1f) } }
        // 1.8.8.1: debug builds' output recorder (OutputTap); null in release builds.
        val tap = OutputTap.recorder?.processor("second") { shift.shiftedMs }
        // Audio renderers only: it plays a song's ending and nothing else (plan 5.1).
        val renderers = object : AudioOnlyRenderers(this) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioOutputProvider(com.prism.music.bridge.PcOutputProvider(context, c.pcBridge))
                    .setAudioProcessors(
                        listOfNotNull(
                            shift, fx, tailEq, tailSpatial, tailNormalizer,
                            com.prism.music.bridge.BridgeEffectsProcessor({ c.pcBridge.routing }, { eqNow }), level, tap,
                        ).toTypedArray()
                    )
                    .build()

            override fun buildAudioRenderers(
                context: Context, extensionRendererMode: Int, mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.audio.AudioRendererEventListener, out: ArrayList<androidx.media3.exoplayer.Renderer>,
            ) {
                super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
                FlacFloatGuardRenderer.install(out, context, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener)
            }
        }
        return ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(
                PrismMediaSourceFactory(
                    c.playbackDataSourceFactory(), c.videoDataSourceFactory(),
                    localFiles(),
                    localAudio = { item -> losslessFileFor(item) },
                    liveDsf = c.liveDataSourceFactory(),
                )
            )
            // The whole ending (a blend plus its lead-in is at most 35 s, #351) is loaded as soon as the tail is made, seconds
            // before it plays along: with only part of it loaded, a slow connection made the tail stop to load mid-blend.
            // (Within an eighth of the heap on a phone with a small one, I75.)
            .setLoadControl(PlayerBuffers.tailLoadControl(MixEngine.TAIL_BUFFER_MS.toInt()))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                false,
            )
            .build()
            .also {
                it.skipSilenceEnabled = false
                // (Its position lags the song by what the shift moved.)
                tap?.let { t -> OutputTap.recorder?.watch(t, it) { shift.shiftedMs } }
                // Where the main player plays: the output picked in the device sheet (plan 5.1).
                it.playOnPicked(c.player.preferredOutput.value)
                // #364: the main player's underruns are logged; the ending song's, heard through the blend, too.
                it.addAnalyticsListener(object : AnalyticsListener {
                    override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                        AudioDiagnostics.session.underrun()
                        AudioDiagnostics.log("underrun", "the ending song's player ran dry: buffer $bufferSizeMs ms, last fed $elapsedSinceLastFeedMs ms before")
                    }
                    // I85: it has the same renderers, Prism's ALAC decoder after the phone's. If the phone's fails here
                    // first (a skip-blend's head), the blend gives up as on any error and the fallback is on from then.
                    override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
                        if (AlacFallback.takeOver(error)) AudioDiagnostics.log("error", "the second player's ALAC decoder failed (${error.errorCodeName}): Prism's own decoder plays ALAC from now on")
                    }
                })
                // The ending song in the key it was playing in (Sing): the blend used to drop back to the original key.
                pitchNow().takeIf { p -> p != 1f }?.let { p -> it.playbackParameters = androidx.media3.common.PlaybackParameters(1f, p) }
                // With the equalizer on, the tail gets its own audio session and its own copy of the equalizer (Reddit R3:
                // "crossfade breaks while the equalizer is on"). Two players on one session share one effect chain, which
                // the platform rebuilds as the tail's track comes and goes. Without the equalizer, or with it on but making
                // nothing (flat, #610 / #581: [AudioEffects.tailOwnSession]), it shares the main session, as before (other
                // apps' effects such as Dolby follow that one).
                val eq = eqNow
                if (AudioEffects.tailOwnSession(eq)) {
                    val session = androidx.media3.common.util.Util.generateAudioSessionIdV21(this)
                    it.setAudioSessionId(session)
                    val tailEffects = AudioEffects(this, announce = false).apply { apply(eq); attach(session) }
                    it.addAnalyticsListener(object : AnalyticsListener {
                        // Made once the tail's track is (#519: never on a session with nothing on it yet).
                        override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) =
                            tailEffects.trackReady()
                        override fun onPlayerReleased(eventTime: AnalyticsListener.EventTime) = tailEffects.shutdown()
                    })
                    AudioDiagnostics.log("mix", "tail on its own session $session with the equalizer (${eq.preset})")
                } else it.setAudioSessionId(player.audioSessionId)
            }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        if (standby) {
            val other = PlaybackServices.running
            // The other one still plays: no second player for anyone (#569). Media3 turns the connection down.
            if (other != null && other != this::class.java) return null
            // It has gone, and something connects here (Prism itself, once the other one stopped): this one plays now.
            standby = false
            android.util.Log.i("PrismControl", "${this::class.java.simpleName} takes over: the other playback service has gone")
            begin()
            AudioDiagnostics.log("control", "${this::class.java.simpleName} takes over: the other playback service has gone")
        }
        return session
    }

    /**
     * #239 (1.8.3): while casting, the service stays in the foreground whatever the muted phone player is doing. Out of
     * it, Android blocks a background app's network a few seconds after it leaves the screen: the speaker could no longer
     * be reached (or fetch the song from the phone), and casting ended as "lost the connection" ~30 s later.
     *
     * 1.8.5: the persistent controls stay foreground too, while they're on: the placeholder has no playback, and a
     * paused song must keep its controls. (The deprecated [onUpdateNotification] can't change this: the service uses
     * the flag given to this method when it starts the foreground service.)
     */
    @OptIn(UnstableApi::class)
    override fun onUpdateNotificationAsync(
        session: MediaSession,
        startInForegroundRequired: Boolean,
    ): ListenableFuture<Void?> = super.onUpdateNotificationAsync(
        session,
        startInForegroundRequired || c.castingNow || c.settings.current.persistent.controls,
    )

    /** Whether this service is in the foreground now (only known on Android 10+; below, it says yes). */
    private fun inForeground(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || foregroundServiceType != 0

    /**
     * #569: a standby service can still be started as a foreground service (a media button or the system's media controls
     * reaching the newly enabled icon's service while the old one plays). Media3 finds no session and never goes to the
     * foreground, and Android then closes Prism for not doing so in time. It goes to the foreground for a moment with a
     * plain notification of its own (never the playing one's id), and leaves.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!standby) return super.onStartCommand(intent, flags, startId)
        runCatching { standbyForeground() }.onFailure {
            AudioDiagnostics.log("control", "a second playback service could not go to the foreground: ${it.javaClass.simpleName}")
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun standbyForeground() {
        val manager = androidx.core.app.NotificationManagerCompat.from(this)
        val channel = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(channel) == null) {
            manager.createNotificationChannel(
                androidx.core.app.NotificationChannelCompat.Builder(channel, androidx.core.app.NotificationManagerCompat.IMPORTANCE_LOW)
                    .setName(getString(androidx.media3.session.R.string.default_notification_channel_name)).build(),
            )
        }
        val note = androidx.core.app.NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification).setSilent(true).build()
        androidx.core.app.ServiceCompat.startForeground(
            this, STANDBY_NOTIFICATION_ID, note,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
        )
        androidx.core.app.ServiceCompat.stopForeground(this, androidx.core.app.ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // A second service that never played (#569) has nothing to stop.
        if (standby) return
        // The lock screen player has a task of its own, and Android tells the service when any of Prism's tasks goes: every
        // unlock closing it isn't the listener closing Prism (it stopped the music with "Stop when swiped away" on, and a
        // paused song's notification with it; 1.8.2's check on a real lock screen).
        if (rootIntent?.component?.className == com.prism.music.ui.lockscreen.LockScreenActivity::class.java.name) return
        android.util.Log.i("PrismControl", "swiped away: wants to play ${player.playWhenReady}, ${player.mediaItemCount} songs, stop on swipe ${c.settings.current.stopOnSwipeAway}")
        saveQueue(now = true)
        // Persistent controls (1.8.5): Prism closes and the card stays. The song is stopped only with "Stop when swiped
        // away" on; off, what was playing (or paused) keeps its own controls.
        if (c.settings.current.persistent.controls) {
            flushPlayTime()
            saveEpisodePosition()
            if (c.settings.current.stopOnSwipeAway) {
                if (player.isPlaying) lastOwnPlaybackAt = SystemClock.elapsedRealtime()
                player.pause()
                player.stop()
            }
            // The queue is stopped/left behind: a 2.4 GHz hold has nothing to wait for, so the card may start something.
            if (guardAttached) playbackGuard.stopped()
            setNotificationClosed(false)
            // Closing Prism while a song is paused leaves the persistent controls (a paused card is hidden on some
            // phones); a playing song keeps its own card.
            if (!player.isPlaying) showPersistentControls() else syncPlaceholder()
            triggerNotificationUpdate()
            // vivo can kill even a foreground service when its task is dismissed: let WorkManager bring it back.
            runCatching {
                WorkManager.getInstance(this).enqueueUniqueWork(
                    "prism-persistent-restart",
                    ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<PersistentRestartWorker>().setInitialDelay(5, TimeUnit.SECONDS).build(),
                )
            }
            return
        }
        // Settings → Playback → "Stop when swiped away" (#45): closing Prism from Recents ends the music too (some
        // phones, Samsung's among them, otherwise keep it playing with no app on screen).
        if (c.settings.current.stopOnSwipeAway) {
            stopForGood()
            return
        }
        // Paused (#274): the notification goes too. stopSelf alone left it, and the service, while anything else was
        // still connected (the system's media controls, a watch, a widget), sometimes one that couldn't be swiped away.
        // The queue is saved above, and Play from anywhere picks it up again. Marked closed first: the service shows a
        // stopped player's notification otherwise (idle mode ALWAYS), until something plays again.
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            flushPlayTime()
            saveEpisodePosition()
            android.util.Log.i("PrismControl", "swiped away while paused: stopping, notification closed until something plays")
            AudioDiagnostics.log("control", "swiped away while paused: Prism stops until something plays")
            setNotificationClosed(true)
            player.stop()
            stopSelf()
            // A Listen together session hosted here is over with it: nobody could see it, and its ports stayed open.
            c.together.endHosting()
        }
    }

    /** I441 (#887): Back left Prism TV with "Stop the music when you leave with Back" on. */
    internal fun stopForLeaving() {
        if (standby) return
        saveQueue(now = true)
        stopForGood()
    }

    /** The music ends with Prism's screen: where the listener was is kept (the queue is saved by the caller). */
    private fun stopForGood() {
        // I330 (Reddit, Xiaomi HyperOS): the music stopped but its notification stayed while anything was still
        // connected (here Prism's own screen), and its Play started the music again. As with a paused swipe
        // ([onTaskRemoved]): marked closed, then stopped, since Media3 keeps a merely paused (ready) player's notification
        // either way.
        setNotificationClosed(true)
        flushPlayTime()
        saveEpisodePosition()
        pauseAllPlayersAndStopSelf()
        player.pause() // stop() alone would leave it set to play again when next prepared
        player.stop()
        c.together.endHosting()
    }

    override fun onDestroy() {
        // A second service that never played (#569): nothing of its own, and nothing of the running one's to clear.
        if (standby) { super.onDestroy(); return }
        runCatching { unregisterReceiver(screenReceiver) }
        silentKeepAlive.shutdown()
        // Cleared first: a service of another icon connected to while this one is still releasing may take over at once
        // (each session has its own id now, so the two can't collide, #569).
        if (PlaybackServices.running == this::class.java) PlaybackServices.running = null
        lockScreen.stop()
        c.pictureSeen.value = false
        // Before player.release() and the scope's end: the window and the receiver go now, whatever a busy child still does.
        floatingLyrics?.stop()
        floatingLyrics = null
        PlaybackServices.failForTest = null
        PlaybackServices.taskRemovedForTest = null
        if (PlaybackServices.playerForTest === player) PlaybackServices.playerForTest = null
        if (::skipFade.isInitialized && PlaybackServices.skipFadeForTest === skipFade) PlaybackServices.skipFadeForTest = null
        if (::mix.isInitialized && PlaybackServices.mixForTest === mix) PlaybackServices.mixForTest = null
        flushPlayTime()
        saveEpisodePosition()
        saveQueue(now = true)
        val last = player.currentMediaItem?.toSong()
        com.prism.music.family.DoorNow.seen(this, player, last, false, last != null && last.id in c.library.likedIds.value)
        last?.let { song ->
            com.prism.music.widget.Widgets.update(this, song, false, song.id in c.library.likedIds.value, player.currentPosition, player.duration.takeIf { it > 0 })
        }
        mix.release()
        muteWatch.release()
        if (guardAttached) {
            player.removeListener(playbackGuard)
            playbackGuard.release()
            guardAttached = false
        }
        c.player.onPlayFromControl = null
        sessionPlayer.onPlayFromControl = null
        faceDown?.release()
        focusRoute.release()
        c.cast.detach(player)
        c.pcBridge.detach()
        c.player.detach()
        carLyrics.stop()
        cancelPendingCarSkip()
        carHold.clearPendingCommand()
        // Released on the effects thread, after anything still queued there: a stalled audio server can't hold this up.
        runCatching { effects.shutdown() }
        // The Equalizer screen's refusal line is about the effects this service had.
        c.eqRefused.value = false
        // Left there, it kept this service and its player in memory for as long as Prism runs.
        if (c.onStreamResolved === streamResolved) c.onStreamResolved = null
        if (::session.isInitialized) runCatching { session.release() }
        if (::player.isInitialized) runCatching { player.release() }
        if (vocalsMade.isInitialized()) runCatching { vocals.close() }
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------ Player events

    /** Id of the song being swapped in place (song ↔ video, audio ↔ live): the same listen goes on. */
    private var swappingInPlace: String? = null

    /** Replaces the item at [idx] with another form of the same song, without counting a new play. */
    private fun swapInPlace(idx: Int, item: MediaItem) {
        swappingInPlace = item.mediaId
        try { player.replaceKeepingOrder(idx, item) } finally { swappingInPlace = null }
    }

    /** The queue place the last song change landed on, to tell Next from Previous ([OfflineQueue.passOver]). */
    private var lastWindow = C.INDEX_UNSET

    /** #699: gone back past with Previous, a song the listener added is "Next in queue" again, and the next one added goes after it. */
    private fun nextInQueueAgain(index: Int) {
        val item = player.getMediaItemAt(index)
        if (!item.queuedMark || item.mediaId in c.queue.userQueued.value) return
        c.queue.userQueued.value = c.queue.userQueued.value + item.mediaId
        scheduleSave()
    }

    /** A played song was tapped and the shuffled order made afresh from it: the next song change is no Previous, whatever the new order says. */
    internal var freshOrder = false

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        syncPlaceholder()
        // Song ↔ video and the like swap the item but it's still the same listen: the play time
        // keeps adding up, and nothing that starts a new song (history, lyrics, prefetch) runs again.
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED && mediaItem != null &&
            mediaItem.mediaId == swappingInPlace && mediaItem.mediaId == trackedSong?.id
        ) {
            applyLiveVideo()
            // The same listen in another form (the song ↔ its video): its audio's own level, not the other form's, and
            // its own measurement for the next time.
            mediaItem.toSong()?.let { loadFormLoudness(it) } ?: applyNormalization(GainReason.FORM)
            scanAhead(player.currentMediaItem, *upcoming(QUEUE_AHEAD).toTypedArray())
            updateButtons()
            scheduleSave()
            return
        }
        // Next pressed (or a song picked) before this one had its say: a skip, for recommendations' sake.
        flushPlayTime(skipped = reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        // The sleep timer hears of every new item: its overtime ("finish current song") stops here, and its fade's stop
        // time is worked out again from the new song.
        c.player.onSleepItemChanged()
        applyLiveVideo()
        val song = mediaItem?.toSong()
        // The sleep timer's BPM limit (A5, extended): a song faster than the limit, or one whose tempo isn't known, is
        // passed over for the next one that fits. Nothing is taken out of the queue, so switching the limit off brings
        // those songs back; when nothing fits, playback stops rather than skipping for ever.
        if (mediaItem != null && !c.queue.followingHost && c.player.sleepBlocks(song?.id)) {
            untrack()
            val next = c.player.nextSleepAllowed(player)
            if (next != C.INDEX_UNSET) { player.seekTo(next, 0); return }
            player.pause()
            c.player.reportSleepBpmExhausted()
            return
        }
        if (song == null) {
            // A file opened with Prism (1.8.5) has no Song that can round-trip ([Song.trusted] refuses its address, as
            // another app could set one): it still plays, and Normalize gives it the file's own level and measures it
            // like any other local one, rather than leaving it at 0 dB for good (1.2.1).
            if (mediaItem != null && mediaItem.mediaId.startsWith(Song.LOCAL_PREFIX)) {
                applyNormalization(GainReason.FORM)
                scanAhead()
            }
            return
        }
        // Disliked songs are passed over when the queue reaches them on its own (tapping one still plays it), and so are
        // artists the listener doesn't want played when a radio or autoplay brought them (a playlist they picked plays as it is).
        val picked = c.queue.source.value.kind == QueueKind.RADIO || player.currentMediaItemIndex >= c.queue.autoplayStart.value.let { if (it < 0) Int.MAX_VALUE else it }
        val unwanted = c.library.isDisliked(song.id) || (picked && (c.exclusions.blocks(song) || c.soundProof.blocks(song, com.prism.music.data.soundproof.SoundProofSurface.AUTOPLAY)))
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && !c.queue.followingHost && unwanted && player.hasNextMediaItem()) {
            untrack()
            player.seekToNextMediaItem()
            return
        }
        // I335 ("Skip AI-made songs"): a song Prism picked (it came on by itself in a radio or autoplay) is checked once for
        // YouTube's own "AI" label as it starts, and passed over when it has one. Never a song the listener tapped or lined up.
        // A crossfade's or Mix's hand-over counts as coming on by itself, though it arrives as a seek (1.9.0 check, P1).
        val afterAiSkip = aiSkipped && reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
        aiSkipped = false
        val cameOnByItself = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || afterAiSkip || (::mix.isInitialized && mix.handingOver)
        if (picked && song.id !in c.queue.userQueued.value && cameOnByItself && !c.queue.followingHost && c.exclusions.aiSongs?.on == true) {
            scope.launch {
                val ai = c.exclusions.aiSongs ?: return@launch
                if (!ai.labelled(song)) return@launch
                // A blend isn't cut short for it: passed over once it has ended and the tempo has settled.
                while (mixing() && player.currentMediaItem?.mediaId == song.id) delay(200)
                if (player.currentMediaItem?.mediaId == song.id && player.hasNextMediaItem()) {
                    aiSkipped = true
                    untrack()
                    player.seekToNextMediaItem()
                }
            }
        }
        // Which way it was going, for the songs passed over below: Previous passes them over backwards.
        val before = lastWindow
        lastWindow = player.currentMediaItemIndex
        // Previous: the song left is the one that comes next again.
        val mayBeBack = reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && !freshOrder && before >= 0 && before < player.mediaItemCount
        freshOrder = false
        val oneBack = mayBeBack && player.currentTimeline.getPreviousWindowIndex(before, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled) == player.currentMediaItemIndex
        // "Blend when I skip": Previous pressed twice goes straight to the song before the one before.
        val twoBack = if (!mayBeBack || oneBack || !::skipFade.isInitialized || !skipFade.cutBack) emptyList()
            else generateSequence(before) { i -> player.currentTimeline.getPreviousWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled).takeIf { it != C.INDEX_UNSET } }
                .toList().let { way -> way.indexOf(player.currentMediaItemIndex).let { if (it > 0) way.take(it) else emptyList() } }
        val back = oneBack || twoBack.isNotEmpty()
        // Two songs going round (Repeat all): Next leads to the same song as Previous, so neither counts.
        if (oneBack && !(player.mediaItemCount == 2 && player.repeatMode == Player.REPEAT_MODE_ALL)) nextInQueueAgain(before)
        twoBack.forEach(::nextInQueueAgain)
        // #216: with the explicit filter on, an explicit song that got into the queue anyway (a mix, the DJ, a Look's
        // shuffle) is passed over for the next one that may play; with none left, the music stops there.
        val explicitMode = c.settings.current.behavior.explicitContent
        if (!c.queue.followingHost && !com.prism.music.data.ExplicitFilter.plays(explicitMode, song)) {
            // Passed over unheard: the seek's own transition mustn't count the song that just finished a second time,
            // and with none left nothing is credited while the explicit song sits there ([onPlayWhenReadyChanged] keeps it paused).
            untrack()
            val tl = player.currentTimeline
            val from = player.currentMediaItemIndex
            val shuffled = player.shuffleModeEnabled
            val next = { i: Int -> tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, shuffled) }
            val previous = { i: Int -> tl.getPreviousWindowIndex(i, Player.REPEAT_MODE_OFF, shuffled) }
            val plays = { i: Int -> player.getMediaItemAt(i).toSong().let { it == null || com.prism.music.data.ExplicitFilter.plays(explicitMode, it) } }
            // Previous goes further back; with nothing there that may play, on to the next one after all.
            val earlier = if (back) OfflineQueue.passOver(from, previous, plays) else null
            if (earlier != null) generateSequence(from) { previous(it) }.takeWhile { it != earlier }.forEach(::nextInQueueAgain)
            val to = earlier ?: OfflineQueue.passOver(from, next, plays)
            if (to != null) { player.seekTo(to, 0); return }
            player.pause()
            c.player.reportError(tr(R.string.explicit_none_left))
            return
        }
        // Offline, songs that aren't on the phone are passed over too (#55): they'd play as far as any cached start
        // goes and then cut to the next song. C5 (I124, I177): on Next and Previous too, each the way it was going.
        // C27: only when advancing (AUTO/SEEK), not when a queue is first placed (PLAYLIST_CHANGED), so a brief flap rides out its grace.
        val skipping = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
        if (!restoring && skipping && OfflineQueue.shouldSkipSong(
                online = c.network.online.value,
                offlineFirst = c.offlineFirst(),
                isLive = song.isLive,
                followingHost = c.queue.followingHost,
                availableOffline = c.availableOfflineOrUnknown(song.id),
                songId = song.id,
                playOnceId = c.playOnceSongId,
            )) {
            val tl = player.currentTimeline
            val shuffled = player.shuffleModeEnabled
            val step = { i: Int -> (if (back) tl.getPreviousWindowIndex(i, Player.REPEAT_MODE_OFF, shuffled) else tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, shuffled)).let { if (it == C.INDEX_UNSET) -1 else it } }
            val to = OfflineQueue.passOver(player.currentMediaItemIndex, step) { i -> player.getMediaItemAt(i).let { it.toSong()?.isLive == true || c.availableOfflineOrUnknown(it.mediaId) } }
            if (to != null) {
                if (back) generateSequence(player.currentMediaItemIndex) { i -> step(i).takeIf { it >= 0 } }.takeWhile { it != to }.forEach(::nextInQueueAgain)
                untrack(); player.seekTo(to, 0); return
            }
            // Nothing after it is here either. A stream that can't be fetched would only fail a moment later, so the
            // phone says why it stopped instead of trying and skipping one song at a time.
            player.pause()
            c.player.reportError(tr(R.string.you_re_offline_and_this_song))
            return
        }
        trackedSong = song
        if (c.playOnceSongId != null && c.playOnceSongId != song.id) c.playOnceSongId = null
        // For "No repeats this session": heard, however briefly (a quick skip never reaches the history).
        if (!song.isEpisode) c.sessionHeard.note(song, c.queue.counterparts[song.id] ?: c.plays.videoOf(song.id))
        trackedSource = sourceOf(mediaItem)
        trackedRecommended = picked || mediaItem.mediaId in c.queue.smartPicks.value ||
            c.queue.source.value.originId?.let { com.prism.music.data.foryou.ForYou.isMixId(it) } == true
        // Not while history is paused (#296): no "now playing" on Last.fm either.
        if (!com.prism.music.data.HistoryPause.paused(c.settings.current.behavior)) c.lastFm.started(song)
        trackedExcluded = c.exclusions.outOfTaste(song, c.queue.source.value.originId)
        // Podcast episodes pick up where they were left, and play at the speed picked for episodes.
        if (song.isEpisode) {
            val resume = c.episodes.positionOf(song.id)
            if (resume > 0 && player.currentPosition < 5_000) player.seekTo(resume)
            // (At 1× while casting: the speaker or TV plays at its own speed.)
            val speed = speedFor(song)
            if (player.playbackParameters.speed != speed) player.setPlaybackSpeed(speed)
        } else {
            // Songs at the speed picked with the Speed button (1.7.4; 1× unless picked, always 1× live or casting).
            val speed = speedFor(song)
            // Not mid-blend: the blend sets the tempo itself, and the picked speed comes back once it settles.
            if (player.playbackParameters.speed != speed && (lastWasEpisode || !mixing())) player.setPlaybackSpeed(speed)
            // Watching a podcast isn't a wish for music videos: music after it starts as the song.
            if (lastWasEpisode) videoWanted = false
        }
        lastWasEpisode = song.isEpisode
        applyPitch()
        applySkipSilence()
        // Already playing: a seamless move on (gapless, or a Mix blend); nothing to time.
        startedLoading = if (player.isPlaying) null else song.id to SystemClock.elapsedRealtime()
        RetryKeys.onSongChange(retries) // every once-only retry, "file:"/"cache:" too (1.8.7)
        // A queued song that's playing now isn't "next in queue" any more.
        if (song.id in c.queue.userQueued.value) {
            // I111: a copy playing (the list's, or one of two added) doesn't take an added copy still to come out of the queue.
            if (!player.addedCopyComing(song.id)) c.queue.userQueued.value = c.queue.userQueued.value - song.id
        }
        if (player.isPlaying) playStartedAt = SystemClock.elapsedRealtime()
        c.nerdStats.value = NerdStats(videoId = song.id, outputDevice = AudioEffects.outputDevice(this))
        c.streamDetails[song.id]?.let { applyStreamStats(song.id) }
        // Recently played (#296: not while history is paused).
        toRecord = song
        if (player.isPlaying) recordHeard()
        // (A song of the listener's own choosing starts the count of refused ones over.)
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) refusals.over()
        scope.launch { c.bestParts.onSongStarted(song) }
        singAhead()
        djAhead()
        smartAhead()
        loadExtras(song)
        // Audio only (the Song / Video switch is off): nothing plays as its video, whatever lined it up (#48).
        // Posted: swapping the item from inside this callback would report its transition after the swap was over.
        if (!c.settings.current.showVideoSwitch && mediaItem.videoModeId != null && !song.isLive) scope.launch {
            if (!c.settings.current.showVideoSwitch && player.currentMediaItem?.mediaId == song.id) setVideoMode(false)
        }
        // Every new song starts as the song; the track that just finished goes back to audio too,
        // so returning to it doesn't land in its video (#455: and Previous still reaches it, shuffled).
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK || !c.settings.current.showVideoSwitch) {
            disarmVideos()
        }
        continueVideo()
        maybeAutoplay()
        prefetchNext()
        autoDownloadOnStream(song, mediaItem.videoModeId != null)
        val curIdx = player.currentMediaItemIndex
        if (shouldSwapVideo(curIdx, mediaItem) && !togetherNow() && !mixing() &&
            com.prism.music.data.meta.PlaysAsRules.canSwap(song) && !c.plays.picked(song.id)
        ) {
            songForCurrentVideo(song)
        } else {
            songCoverForVideo(song)
        }
        albumForSong(song)
        updateButtons()
        carLyrics.refresh()
        scheduleSave()
    }

    /** The song or video that just started, saved once it's under way (a download beside the stream slowed its start). */
    private var onStreamDownloadJob: Job? = null
    /** The next queue songs, saved once the playing one is under way. */
    private var aheadDownloadJob: Job? = null

    /**
     * This branch's "always download": with it on, a song (or the music video being watched) is saved for offline once
     * it has started playing. Waiting until then matters: adding the download while the stream was still being opened
     * made a tapped song take noticeably longer to start. [downloadWifiOnly] still applies to when the download runs;
     * live streams, episodes and songs on this phone have nothing to save.
     */
    private fun autoDownloadOnStream(song: Song, videoMode: Boolean) {
        if (song.isLive || song.isEpisode) return
        // Data saver on mobile data pauses whole-song/video downloads started by playback.
        if (c.dataSaving()) return
        val s = c.settings.current
        if (!s.downloadOnStream && !(videoMode && s.downloadVideoOnStream)) return
        onStreamDownloadJob?.cancel()
        onStreamDownloadJob = scope.launch {
            untilUnderWay(song.id, DOWNLOAD_ON_STREAM_MS)
            if (player.currentMediaItem?.mediaId != song.id) return@launch
            val now = c.settings.current
            if (now.downloadOnStream) c.downloads.download(song, priority = com.prism.music.download.DownloadPriority.PLAYING)
            if (videoMode && now.downloadVideoOnStream && player.currentMediaItem?.videoModeId != null) {
                c.downloads.downloadVideo(song, priority = com.prism.music.download.DownloadPriority.PLAYING)
            }
        }
    }

    /** Podcast episodes' playback speed (the player's ⋯ sets it); music always plays at 1×. */
    var episodeSpeed = 1f
        set(v) {
            field = v
            if (player.currentMediaItem?.toSong()?.isEpisode == true && !c.cast.casting && partySpeed == null) player.setPlaybackSpeed(v)
        }
    private var lastWasEpisode = false

    /**
     * Songs' playback speed (1.7.4, the Speed button the listener can put under the player); 1× unless they pick another.
     * A crossfade blends at the songs' own speed and settles back to 1×, after which [onPlaybackParametersChanged] puts
     * this speed back.
     */
    var musicSpeed = 1f
        set(v) {
            field = v
            val song = player.currentMediaItem?.toSong() ?: return
            if (!song.isEpisode && !song.isLive && !c.cast.casting && partySpeed == null) player.setPlaybackSpeed(v)
        }

    /**
     * Listen together (1.9.1): while this phone plays along in a session (as its host or a guest), songs and episodes play at
     * 1×, moved by 1% at most to stay in step with the others, at their own pitch and with no silence skipped. Null: no
     * session. Nothing the listener picked is changed, only not used: it's back with the null that ends the session, and a
     * service (or a Prism) started afresh never hears of it.
     */
    var partySpeed: Float? = null
        set(v) {
            val was = field
            if (was == v) return
            field = v
            if (!::player.isInitialized) return
            // (No new blend starts in a session, [togetherNow]; one under way ends here, before the speed is set.)
            if (was == null && ::mix.isInitialized) mix.stopBlend(together = true)
            if ((was == null) != (v == null)) { applyPitch(); applySkipSilence() }
            val song = player.currentMediaItem?.toSong() ?: return
            val speed = speedFor(song)
            if (speed == 1f || speedPlays) player.setPlaybackSpeed(speed)
        }

    /** A navigation voice has the music paused, and it plays on when the voice ends ([PauseOnDuckFocus]). */
    val heldForVoice: Boolean get() = pauseOnDuck?.waitingToResume == true

    /** The speed [song] plays at now: 1× live or casting, the session's in Listen together, else the listener's own. */
    private fun speedFor(song: Song): Float = when {
        c.cast.casting || song.isLive && !song.isEpisode -> 1f
        else -> partySpeed ?: if (song.isEpisode) episodeSpeed else musicSpeed
    }

    /** Songs' own pitch in semitones (1.7.8, R12; the Speed & pitch sheet), apart from Sing's key. */
    var musicPitch = 0
        set(v) { field = v; if (::player.isInitialized) applyPitch() }

    /** The pitch to play at now: Sing's key and the listener's own pitch, for songs (episodes, live and casting at 1). */
    private fun pitchNow(): Float {
        val song = player.currentMediaItem?.toSong()
        val own = if (song == null || song.isEpisode || song.isLive || c.cast.casting || partySpeed != null) 0 else musicPitch
        return singPitch() * Math.pow(2.0, own / 12.0).toFloat()
    }

    /** Puts [pitchNow] on the player (the speed stays); returns it. */
    private fun applyPitch(): Float {
        val pitch = pitchNow()
        if (player.playbackParameters.pitch != pitch) player.playbackParameters = androidx.media3.common.PlaybackParameters(player.playbackParameters.speed, pitch)
        return pitch
    }

    /**
     * Skip silence for what's playing: songs and podcast episodes each have their own switch (1.7.8, A4). Songs only
     * lose the silence at their start and end ([edges], #210); an episode's pauses are shortened too (Media3's skipper).
     */
    private fun applySkipSilence() {
        val s = c.settings.current
        // (Not in a Listen together session: what's skipped here would be ahead of the others.)
        val alone = partySpeed == null
        edges.enabled = s.skipSilence && alone
        // #325: "Songs only" leaves episodes alone ([EdgeSilenceProcessor.trims] never touches them).
        val on = alone && EdgeSilenceProcessor.pausesSkipped(player.currentMediaItem?.toSong()?.isEpisode == true, s.sound.skipSilenceEpisodes)
        if (player.skipSilenceEnabled != on) player.skipSilenceEnabled = on
    }

    private var fadeJob: Job? = null

    /**
     * "Fade on pause and play" (1.7.8, A5): a pause fades the sound out over a quarter of a second first, a play starts
     * silent and comes up. Through the player's own volume (heard at once). Not mid-crossfade (the blend owns the volume)
     * or while casting. Returns false when the change should simply be made.
     */
    /**
     * I41: the listener paused outside the media session (the app's own button, the sleep timer, the web remote): a
     * resume "Pause for navigation voice" had waiting is called off, as a pause through the session does ([LyricsOverlayPlayer.pauseAsked]).
     */
    internal fun listenerPaused() { pauseOnDuck?.listenerPaused() }

    internal fun gentle(play: Boolean): Boolean {
        if (!c.settings.current.sound.pauseFade || mixing() || c.cast.casting) return false
        if (play == player.playWhenReady && fadeJob?.isActive != true) return false
        fadeJob?.cancel()
        fadeJob = scope.launch {
            if (!play) {
                val from = player.volume
                for (i in 1..PAUSE_FADE_STEPS) {
                    player.volume = from * (1f - i.toFloat() / PAUSE_FADE_STEPS).let { it * it }
                    delay(PAUSE_FADE_STEP_MS)
                }
                player.pause()
                // I41: a fade-out the navigation voice cut into is still the listener's pause.
                pauseOnDuck?.listenerPaused()
                player.volume = 1f
            } else {
                val from = if (player.playWhenReady) player.volume else 0f
                player.volume = from
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
                for (i in 1..PAUSE_FADE_STEPS) {
                    delay(PAUSE_FADE_STEP_MS)
                    player.volume = from + (1f - from) * (i.toFloat() / PAUSE_FADE_STEPS).let { it * it }
                }
                player.volume = 1f
            }
        }
        return true
    }

    /** A blend owns the volume and speed now: an end-of-song one, or a skip-blend (1.8.8: so the listener's speed isn't reset). */
    private fun mixing() = (::mix.isInitialized && mix.blending) || (::skipFade.isInitialized && skipFade.active)

    /**
     * #510: the audio output can play a speed or pitch other than 1× ([SpeedOutput.plays]); false while the track made
     * last is float PCM, which Media3 sends past every audio processor, its speed changer too.
     */
    internal var speedPlays = true
        private set

    override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
        if (playbackParameters.speed == 1f) restoreMusicSpeed()
        tellDoor()
    }

    /**
     * The picked speed back on a song, once nothing else is steering it: after a blend, which ends at 1× either by
     * settling (still marked as blending while it sets 1×) or without changing the speed at all.
     */
    private fun restoreMusicSpeed() {
        val wanted = partySpeed ?: musicSpeed
        if (wanted == 1f || mixing() || player.playbackParameters.speed == wanted) return
        // #510: an output that can't play it puts the speed back to 1× itself; putting the picked one back each time
        // made the two go back and forth for as long as Prism ran.
        if (!speedPlays) return
        val song = player.currentMediaItem?.toSong() ?: return
        if (!song.isEpisode && !song.isLive && !c.cast.casting) player.setPlaybackSpeed(wanted)
    }

    /** Remembers how far into the playing episode the listener is (see [com.prism.music.data.EpisodeProgress]). */
    private fun saveEpisodePosition() {
        val song = player.currentMediaItem?.toSong()?.takeIf { it.isEpisode } ?: return
        c.episodes.save(song, player.currentPosition, player.duration.takeIf { it > 0 } ?: song.durationSec * 1000L)
    }

    /** The song that just came up and when, until it's heard: how long starting a song takes (logcat tag PrismStream). */
    private var startedLoading: Pair<String, Long>? = null
    /** Consecutive ticks in which a paused song has been out of Prism's sight (see the service's tick). */
    private var pausedAwayTicks = 0

    /** Wakes the service's once-a-second tick while it sleeps for want of anything to do ([tickWanted]). */
    private val tickWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** Whether the screen is on, as the phone last said ([screenReceiver]). */
    private val screenIsOn = kotlinx.coroutines.flow.MutableStateFlow(true)
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val on = intent.action != Intent.ACTION_SCREEN_OFF
            screenIsOn.value = on
            if (!on) {
                silentKeepAlive.onScreenOff()
            } else if (::sessionPlayer.isInitialized && sessionPlayer.placeholder && c.settings.current.persistent.controls) {
                if (pendingCardReactivation) {
                    pendingCardReactivation = false
                    reactivatePersistentCard()
                } else if (c.settings.current.persistent.compatibility) {
                    silentKeepAlive.onScreenOn(cardMissing = !cardPosted())
                }
            }
        }
    }

    /** Whether the player is playing, for a wait that only counts time played ([loadExtras]'s history wait). */
    private val playingNow = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** A paused song out of Prism's sight, which the persistent controls take the place of (see the service's tick). */
    private fun pausedAway(): Boolean = ::sessionPlayer.isInitialized && !sessionPlayer.placeholder &&
        c.settings.current.persistent.controls && player.mediaItemCount > 0 &&
        player.playbackState == Player.STATE_READY && !player.playWhenReady && !uiInFront() &&
        !waitingToPlayOn()

    /** Whether any of the tick's steps has something to do: while none has, it sleeps. */
    private fun tickWanted(): Boolean =
        player.isPlaying ||
            (guardAttached && (playbackGuard.holding != null || playbackGuard.switchedNow)) ||
            (::sessionPlayer.isInitialized && sessionPlayer.placeholder && screenOn()) ||
            pausedAway() ||
            (widgetsBehind && screenOn()) ||
            // Nerd stats say how far ahead it's loaded, which goes on while paused, on a screen that may be showing.
            (uiInFront() && player.mediaItemCount > 0)

    /** Whether the media notification (the persistent card, while it's up) is posted; not knowing counts as no. */
    private fun cardPosted(): Boolean = runCatching {
        getSystemService(android.app.NotificationManager::class.java)?.activeNotifications
            ?.any { it.id == DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID }
    }.getOrNull() ?: false

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(
                Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
            )
        ) applyWakeMode()
        // Anything the player does may give the sleeping tick something to do.
        tickWake.trySend(Unit)
    }

    /** The player's wake mode as last set ([applyWakeMode]); the player is built keeping Wi-Fi awake. */
    private var wakeMode = C.WAKE_MODE_NETWORK
    /** A download is under way or waiting (Download ahead's among them). */
    private var downloadsActive = false

    /**
     * Keeps Wi-Fi awake beside the processor only while the music may need the network ([playbackWakeMode]): the Wi-Fi
     * lock was held through a whole evening of downloaded songs.
     */
    private fun applyWakeMode() {
        if (!::player.isInitialized) return
        val current = player.currentMediaItem
        val nextIndex = player.nextMediaItemIndex
        val next = if (nextIndex == C.INDEX_UNSET || nextIndex >= player.mediaItemCount) null else player.getMediaItemAt(nextIndex)
        val mode = playbackWakeMode(
            currentOffline = current != null && playsOffline(current),
            nextOffline = next?.let(::playsOffline),
            casting = c.castingNow,
            together = togetherNow(),
            downloading = downloadsActive,
        )
        if (mode == wakeMode) return
        wakeMode = mode
        player.setWakeMode(mode)
    }

    /** Whether [item] plays from what's on the phone: a local file, a download, or a song wholly in the song cache. */
    private fun playsOffline(item: MediaItem): Boolean {
        // A video's picture and a live stream come from the network.
        if (item.videoModeId != null) return false
        val song = item.toSong() ?: return false
        if (song.isLive) return false
        return runCatching { c.availableOffline(song.id) }.getOrDefault(false)
    }

    /** Nobody can see a video now: no Prism screen showing (picture-in-picture counts as showing) or the screen off. */
    private var videoUnseen = false
    /** The video ([videoKey]) the watchdog last found playing with its picture. */
    private var videoSeenFine: String? = null
    private fun videoKey(item: MediaItem) = item.mediaId + "|" + item.videoModeId

    /** Whether the listener swiped the notification away and nothing has played since. */
    private fun notificationClosed() = getSharedPreferences("playback_service", MODE_PRIVATE).getBoolean("notification_closed", false)

    private fun setNotificationClosed(closed: Boolean) {
        restoredIdle = false
        if (notificationClosed() == closed) return
        getSharedPreferences("playback_service", MODE_PRIVATE).edit().putBoolean("notification_closed", closed).apply()
        setShowNotificationForIdlePlayer(
            if (closed) MediaSessionService.SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER
            else MediaSessionService.SHOW_NOTIFICATION_FOR_IDLE_PLAYER_ALWAYS,
        )
    }

    /**
     * The paused song's notification was swiped away: that's the listener closing Prism. Where they were is saved, the
     * notification stays away until something plays, and the service stops (it had stayed in the foreground, listed in
     * Android's "background activity" until stopped there).
     */
    private fun closedFromNotification() {
        if (c.settings.current.persistent.controls) {
            // The persistent card itself was swiped away: put it straight back (it stays while the controls are on).
            if (::sessionPlayer.isInitialized && sessionPlayer.placeholder) {
                android.util.Log.i("PrismControl", "the persistent card was dismissed: putting it back")
                setNotificationClosed(false)
                reactivatePersistentCard()
                return
            }
            // Dismissing a song's card leaves the persistent controls (rather than keeping the paused song).
            android.util.Log.i("PrismControl", "the card was dismissed: showing the persistent controls")
            if (player.isPlaying) lastOwnPlaybackAt = SystemClock.elapsedRealtime()
            player.pause()
            if (guardAttached) playbackGuard.stopped()
            showPersistentControls()
            return
        }
        if (player.isPlaying) return
        android.util.Log.i("PrismControl", "the notification was swiped away: stopping until something plays")
        AudioDiagnostics.log("control", "the notification was swiped away: Prism stops until something plays")
        setNotificationClosed(true)
        flushPlayTime()
        saveEpisodePosition()
        saveQueue(now = true)
        pauseAllPlayersAndStopSelf()
    }

    /**
     * Puts the persistent controls up in place of a song that isn't playing (a paused song's own card is hidden on
     * phones such as OriginOS's, and swiping its card away only pauses it). The queue and its place are kept, and the
     * card's Play picks the song up exactly where it stopped.
     */
    private fun showPersistentControls() {
        if (!c.settings.current.persistent.controls) return
        // The song is only waiting to play on by itself (a held play, the Bluetooth output, the volume): it keeps its
        // own card, and the card's silent track mustn't take the audio focus from the wait.
        if (waitingToPlayOn()) return
        if (pausedForControls) return
        if (player.isPlaying) return
        pausedForControls = true
        flushPlayTime()
        saveEpisodePosition()
        saveQueue(now = true)
        setNotificationClosed(false)
        syncPlaceholder()
        triggerNotificationUpdate()
    }

    /**
     * A pause that isn't the listener's and will end by itself: "Play only when it can be heard" holds a play,
     * "Resume when Bluetooth comes back" waits for the output that went, or "Pause when muted" waits for the volume.
     * A 2.4 GHz switch keeps the card away through that held play; once the song's own card is dismissed the guard
     * drops the hold ([PlaybackGuard.stopped]) and the persistent card takes its place as it does without a switch.
     */
    private fun waitingToPlayOn(): Boolean {
        // An empty or stopped queue has nothing to play on: the card may start something else, whatever is waiting.
        if (player.mediaItemCount == 0) return false
        return (guardAttached && playbackGuard.holding != null) || c.player.awaitingOutput || muteWatch.waiting || c.pcBridge.waiting
    }

    /** Whether one of Prism's own screens is showing (a foreground service alone doesn't count). */
    private fun uiInFront(): Boolean = c.visible.value

    /**
     * The persistent card was dismissed: the phone paused or stopped it ([LyricsOverlayPlayer.onPlaceholderPaused]),
     * or told us it was swiped away. A plain re-post is ignored once a phone has hidden a card, so report a pause and
     * a play again, with a new item id: a state and media change is what makes the card come back.
     */
    private fun reactivatePersistentCard() {
        if (!c.settings.current.persistent.controls) return
        if (!::sessionPlayer.isInitialized || !sessionPlayer.placeholder) return
        if (!screenOn()) {
            pendingCardReactivation = true
            return
        }
        pendingCardReactivation = false
        if (reactivatingCard) return
        reactivatingCard = true
        android.util.Log.i("PrismControl", "the persistent card was dismissed: bringing it back")
        sessionPlayer.placeholderPulsing = true
        triggerNotificationUpdate()
        scope.launch {
            // Long enough for the phone to take the pause, short enough not to be seen.
            delay(150)
            placeholderPulse++
            sessionPlayer.setPlaceholderItem(placeholderItem())
            sessionPlayer.placeholderPulsing = false
            syncPlaceholder()
            if (c.settings.current.persistent.controls && c.settings.current.persistent.compatibility && placeholderWanted() && screenOn()) {
                silentKeepAlive.repulse(screenOn = true, respectOtherAudio = true)
            }
            triggerNotificationUpdate()
            delay(500)
            reactivatingCard = false
        }
    }

    /** The current song, until it's heard: one that wouldn't play isn't "recently played" (Home's tiles filled with them). */
    private var toRecord: Song? = null

    private fun recordHeard() {
        val song = toRecord ?: return
        toRecord = null
        if (!com.prism.music.data.HistoryPause.paused(c.settings.current.behavior)) scope.launch(Dispatchers.IO) { c.library.recordPlayed(song) }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        playingNow.value = isPlaying
        if (isPlaying) {
            setNotificationClosed(false); if (::mix.isInitialized) mix.wake()
            recordHeard()
            if (refusals.over()) maybeAutoplay()
        }
        val now = SystemClock.elapsedRealtime()
        if (isPlaying) startedLoading?.let { (id, at) ->
            if (id == player.currentMediaItem?.mediaId) android.util.Log.i("PrismStream", "$id playing ${now - at} ms after it came up (${c.streamDetails[id]?.first ?: "?"})")
            startedLoading = null
        }
        if (!isPlaying) {
            lastOwnPlaybackAt = now
            saveEpisodePosition()
        }
        pushWidgets()
        // #388: the place in the song is kept every 10 s while playing, for a restart after a crash.
        placeJob?.cancel()
        placeJob = if (isPlaying) scope.launch { while (true) { delay(PlaceKeeper.EVERY_MS); placeKeeper.tick(currentPlace()) } } else null
        if (isPlaying) playStartedAt = now
        else if (playStartedAt > 0) {
            accumulatedMs += now - playStartedAt
            playStartedAt = 0
            scheduleSave()
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        // Something started (the listener pressed Play, a call ended, the card's Play): the song's own controls are back.
        if (playWhenReady) {
            pausedForControls = false
            carQuietPrepare = false
        }
        syncPlaceholder()
        // #216: the explicit song left current when none that may play came after it stays paused, whatever presses Play.
        if (!playWhenReady || c.queue.followingHost) return
        val song = player.currentMediaItem?.toSong() ?: return
        if (!com.prism.music.data.ExplicitFilter.plays(c.settings.current.behavior.explicitContent, song)) {
            player.pause()
            c.player.reportError(tr(R.string.explicit_none_left))
            return
        }
        // Pressing Play while the sleep timer's BPM limit rules the song out: the next song that fits plays instead, and
        // with none left it stays paused (the limit never lets an unknown or faster song through).
        if (!c.queue.followingHost && c.player.sleepBlocks(song.id)) {
            val next = c.player.nextSleepAllowed(player)
            if (next != C.INDEX_UNSET) player.seekTo(next, 0) else {
                player.pause()
                c.player.reportSleepBpmExhausted()
            }
            return
        }
        // Pressing Play while offline-first on mobile data or in Offline mode on a song that isn't on the phone:
        // the next one that is plays instead. (When simply offline without Offline mode, C27's error path rides out the grace.)
        if ((c.offlineFirst() || c.network.isOfflineMode()) && OfflineQueue.shouldSkipSong(
                online = c.network.isOnline(),
                offlineFirst = c.offlineFirst(),
                isLive = song.isLive,
                followingHost = c.queue.followingHost || partySpeed != null,
                availableOffline = c.availableOfflineOrUnknown(song.id),
                songId = song.id,
                playOnceId = c.playOnceSongId,
            )) {
            val next = nextOfflineSong(player.currentMediaItemIndex)
            if (next != C.INDEX_UNSET) player.seekTo(next, 0) else {
                player.pause()
                c.player.reportError(tr(R.string.you_re_offline_and_this_song))
            }
        }
    }

    /**
     * Applies the sleep timer's BPM limit to what plays right now, for the menu and the timer's start (the connection
     * works on a test player when there's no service). Returns whether it had to stop playback (no allowed song left).
     */
    internal fun enforceSleepBpm(): Boolean {
        if (c.queue.followingHost) return false
        val song = player.currentMediaItem?.toSong()
        if (!c.player.sleepBlocks(song?.id) || player.mediaItemCount == 0) return false
        val next = c.player.nextSleepAllowed(player)
        if (next != C.INDEX_UNSET) { untrack(); player.seekTo(next, 0); return false }
        player.pause()
        c.player.reportSleepBpmExhausted()
        return true
    }

    /** The song [prefetchNext] last got ready. */
    private var warmedNext: String? = null

    /**
     * The queue changed under the current song (autoplay's suggestions landed, something was queued or moved):
     * if a different song is next now, get that one ready instead. Playing a single song used to leave its first
     * radio song cold, since the suggestions arrive after the song has started.
     */
    override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
        syncPlaceholder()
        // The queue was emptied (stopped, swiped away): no song is waiting to play on, so the card may start one.
        if (player.mediaItemCount == 0 && guardAttached) playbackGuard.stopped()
        // A queue that was just replaced or added to can put a song the sleep timer's BPM limit rules out in front: the
        // limit applies to it at once, not only when a later song starts.
        c.player.enforceSleepBpm()
        // The processors that follow songs across gapless moves count by the timeline as it is now (a queue change
        // doesn't flush them), and learn a song's length once it's known.
        edges.timelineChanged(timeline)
        // C3 (#741): this player has held songs, so emptying it later is the listener's and gets saved.
        if (!timeline.isEmpty) heldSongs = true
        vocals.timelineChanged(timeline)
        if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
        // A spoken request's songs are in: they play (the phone's VoicePlayActivity leaves that to here, so a request
        // that found nothing doesn't resume the old queue).
        if (voiceAnsweredAt > 0 && SystemClock.elapsedRealtime() - voiceAnsweredAt < VOICE_START_MS) {
            voiceAnsweredAt = 0
            scope.launch { if (player.playbackState == Player.STATE_IDLE) player.prepare(); player.play() }
        }
        // What's lined up changed (songs added, moved, removed, the queue emptied): kept for the next start. It was only
        // saved on a song change, play / pause, shuffle or repeat, so an emptied or edited queue could come back as it was.
        scheduleSave()
        val i = player.nextMediaItemIndex
        val next = if (i == C.INDEX_UNSET) null else player.getMediaItemAt(i).mediaId
        if (next != null && next != warmedNext && player.currentMediaItem != null) prefetchNext()
        // Songs added while DJ mode is on (autoplay's, queued ones) join the set; DJ mode's own moves don't count.
        if (c.dj.onNow && !djMoving) {
            djSoon?.cancel()
            djSoon = scope.launch { delay(1_500); djAhead() }
        }
    }

    /** When a spoken request last found something to play (elapsed realtime), till its songs are in; 0: none waiting. */
    private var voiceAnsweredAt = 0L

    /** When playback stalled waiting for data (logged with how long, tag PrismStream). */
    private var stalledAt = 0L

    override fun onPlaybackStateChanged(playbackState: Int) {
        syncPlaceholder()
        val now = SystemClock.elapsedRealtime()
        // The sitting's counts (1.8.7): a wait for data while playing, till it plays again or stops.
        if (playbackState == Player.STATE_BUFFERING && player.playWhenReady && startedLoading == null) AudioDiagnostics.session.bufferingStarted()
        else if (playbackState != Player.STATE_BUFFERING) AudioDiagnostics.session.bufferingEnded()
        if (playbackState == Player.STATE_BUFFERING && player.playWhenReady && startedLoading == null) stalledAt = now
        else if (playbackState == Player.STATE_READY && stalledAt > 0) {
            android.util.Log.i("PrismStream", "${player.currentMediaItem?.mediaId} stalled ${now - stalledAt} ms at ${player.currentPosition} ms")
            stalledAt = 0
        }
        if (playbackState == Player.STATE_READY) { carQuietPrepare = false; checkLength() }
    }

    /** The song whose length was last checked against what's playing ([checkLength]). */
    private var lengthChecked: String? = null

    /**
     * Notes in diagnostics when what plays runs much longer or shorter than the song (Reddit, 1.7.9: an album song
     * played as someone's guitar cover). The release check's night hunt looks for these lines; nothing else changes.
     */
    private fun checkLength() {
        val item = player.currentMediaItem ?: return
        if (item.mediaId == lengthChecked) return
        val song = item.toSong() ?: return
        val playing = player.duration
        if (playing <= 0 || song.durationSec <= 0 || song.isLive || song.isEpisode || song.isLocal) return
        lengthChecked = item.mediaId
        val diff = playing / 1000 - song.durationSec
        if (kotlin.math.abs(diff) > LENGTH_MISMATCH_SEC) AudioDiagnostics.log(
            "song",
            "length mismatch: ${song.id} \"${song.title}\" is ${song.durationSec} s but ${playing / 1000} s plays" +
                (c.versions.of(song.id)?.let { " (picked version $it)" } ?: c.soundFrom[song.id]?.let { " (from its video $it)" } ?: "") +
                (if (item.videoModeId != null) " (video mode)" else ""),
        )
    }

    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        // #374: Shuffle in DJ mode (from the notification, the car, anywhere) deals a new DJ set; DJ mode stays on and
        // its order stays the order, so Media3's shuffle goes back off (the player's button never turns it on).
        if (shuffleModeEnabled && c.dj.onNow) {
            player.shuffleModeEnabled = false
            c.dj.newSet()
            return
        }
        vocals.shuffle = shuffleModeEnabled
        edges.shuffle = shuffleModeEnabled
        // Shuffle off (from anywhere: the notification, the car) is Smart Shuffle off too.
        if (!shuffleModeEnabled && c.queue.smartShuffle.value) c.queue.smartShuffle.value = false
        updateButtons()
        // Shuffling picks a different next song.
        prefetchNext()
        scheduleSave()
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        vocals.repeatMode = repeatMode
        edges.repeatMode = repeatMode
        updateButtons()
        scheduleSave()
    }

    override fun onAudioSessionIdChanged(audioSessionId: Int) {
        effects.attach(audioSessionId)
    }

    /**
     * The next place after [from] (in play order) whose song plays with no connection: one on the phone, or a live stream
     * (which has no copy to keep). C.INDEX_UNSET when none does.
     */
    private fun nextOfflineSong(from: Int): Int {
        val tl = player.currentTimeline
        var i = tl.getNextWindowIndex(from, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        while (i != C.INDEX_UNSET) {
            val next = player.getMediaItemAt(i)
            if (next.toSong()?.isLive == true || c.availableOfflineOrUnknown(next.mediaId)) return i
            i = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        }
        return C.INDEX_UNSET
    }

    /**
     * Next, Previous, a song picked or the scrubber moved while the player stands stopped on an error: Media3 moves the
     * place but stays stopped, so the new song sat at 0:00 and every button seemed dead (Reddit, Prism TV, 1.8.1). Whoever
     * did the moving (the remote, the notification, a car), the song there starts loading.
     */
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        // Told before the song's change: the place it left as it is now, also after songs above it were taken out.
        lastWindow = oldPosition.mediaItemIndex
        if (reason == Player.DISCONTINUITY_REASON_SEEK && player.playbackState == Player.STATE_IDLE && player.playerError != null) player.prepare()
        // 1.8.8: a seek by the listener during a skip-blend finishes it at once on the new song.
        if (::skipFade.isInitialized) skipFade.discontinuity(reason)
        tellDoor()
    }

    override fun onPlayerError(error: PlaybackException) {
        AudioDiagnostics.session.error(
            error.errorCodeName,
            error.causeOf<HttpDataSource.InvalidResponseCodeException>()?.responseCode,
        )
        val id = player.currentMediaItem?.mediaId ?: return
        // #741: the song got ready for a car failed before anything played (offline, a stream refused): it stays where it
        // is, paused, as the car found it. Play gets it ready again (Media3 prepares an idle player on play).
        if (carQuietPrepare && !player.playWhenReady) {
            carQuietPrepare = false
            AudioDiagnostics.log("song", "$id couldn't be got ready for the car (${error.errorCodeName}): left paused where it was")
            return
        }
        // The next song couldn't be had, found as the playing one's last sound is read: the player reports that as the
        // playing song's failure, which would then have its music video looked up and be retried for what isn't its fault.
        // On to the song it's about, whose failure this then is.
        val failedSong = error.causeOf<com.prism.music.data.stream.SongStreamException>()?.songId
            ?: refusedLinks.songOf(error)
        val nextItem = player.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }?.let { player.getMediaItemAt(it) }
        if (readAheadFailed(failedSong, setOfNotNull(id, player.currentMediaItem?.videoModeId), setOfNotNull(nextItem?.mediaId, nextItem?.videoModeId))) {
            AudioDiagnostics.log("song", "$failedSong couldn't be had as $id ends (${(error.cause ?: error).message?.take(80)}): on to it")
            player.seekToNextMediaItem()
            player.prepare()
            player.play()
            return
        }
        // Media3 gives up on a "playing" song whose position hasn't moved for 10 s (Reddit, 1.8.1.1: stuck at 0:00 over
        // Bluetooth, with its English message). The song isn't at fault: the sound isn't getting out, or the decoder stopped.
        // It plays on from there with a new decoder and audio track, twice at most, before it counts as a failed song.
        val stuckKey = "stuck:$id"
        val stuckTries = retries[stuckKey] ?: 0
        if (stuckPlaying(error) && stuckTries < STUCK_TRIES) {
            retries[stuckKey] = stuckTries + 1
            val pos = player.currentPosition
            AudioDiagnostics.log("song", "$id: no progress for 10 s at ${pos / 1000} s on ${AudioEffects.outputDevice(this)} (${player.audioFormat?.sampleMimeType}): trying it again")
            scope.launch {
                delay(300)
                playOnFrom(id, pos)
            }
            return
        }
        // An Apple Lossless file this phone has no decoder for (#135) and Prism's own (I85) can't play either: the lossless
        // add-on's file is set aside and the song's stream plays; a file of your own says so and stays put rather than
        // being skipped.
        val format = (error as? androidx.media3.exoplayer.ExoPlaybackException)?.takeIf { it.type == androidx.media3.exoplayer.ExoPlaybackException.TYPE_RENDERER }?.rendererFormat
        if (format?.sampleMimeType?.contains("alac", true) == true) {
            val idx = player.currentMediaItemIndex
            // I85 (#657): the phone's decoder failed on it (a vivo's starts, then throws on the first frame). Prism's
            // own decoder takes ALAC from now on and the song plays on from where it stopped, once per song: a file
            // Prism's decoder can't play either goes on below. Lossless add-on files too: they're the listener's own
            // files, chosen for their sound, and the stream below is the lesser copy.
            val alacKey = "alac:$id"
            if (alacKey !in retries && AlacFallback.takeOver(error)) {
                retries[alacKey] = 1
                AudioDiagnostics.log("error", "$id: this phone's ALAC decoder failed (${error.errorCodeName}): Prism's own decoder plays it")
                playOnFrom(id, player.currentPosition)
                return
            }
            if (id.startsWith(Song.LOCAL_PREFIX)) {
                AudioDiagnostics.log("error", "$id is ALAC and this phone can't decode it (${error.errorCodeName})")
                c.player.reportError(tr(R.string.this_phone_can_t_play_apple))
                return
            }
            // Only once per file: one that can't be told apart (or was already set aside) fails as usual, never loops.
            // Set aside, the song is noted, and Stats for nerds says on it why the stream plays (1.8.4.1).
            if (!c.localLossless.setAside(id)) { failAndSkip(error); return }
            AudioDiagnostics.log("error", "$id's ALAC file won't decode here: its stream plays instead")
            c.nerdStats.value = c.nerdStats.value.copy(undecodedFile = c.localLossless.streamInstead[id].orEmpty())
            player.seekToDefaultPosition(idx)
            player.prepare() // (It plays on if it was playing; paused, it stays paused. The same below.)
            return
        }
        // It turned out to be a live stream (a "Listen together" station): play it again as one, from its HLS manifest.
        val live = error.causeOf<com.prism.music.data.stream.LiveStreamException>()
        if (live != null) {
            val idx = player.currentMediaItemIndex
            val song = player.currentMediaItem?.toSong()
            if (song != null && !song.isLive) {
                swapInPlace(idx, song.copy(isLive = true).toMediaItem())
                applyLiveVideo()
                player.seekToDefaultPosition(idx)
                player.prepare()
                return
            }
        }
        val httpCode = error.causeOf<HttpDataSource.InvalidResponseCodeException>()?.responseCode
        // A music video that won't load gets one more go with its streams asked for afresh (YouTube now and then turns
        // a direct link away, and the next answer comes the other way, through NewPipe); after that it falls back to
        // the song itself — never skip ahead.
        player.currentMediaItem?.videoModeId?.let { videoId ->
            val parse = error.causeOf<androidx.media3.common.ParserException>() != null
            // A dropped connection or a timeout (a long seek on a slow TV, a fast skip) is worth one more go too. One
            // go a minute per video: it used to be one per session, so a second refused link hours later (a seek far
            // into the video) sent it back to the song for good.
            val network = error.errorCode in PlaybackException.ERROR_CODE_IO_UNSPECIFIED..PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
            val at = SystemClock.elapsedRealtime()
            // #411: which part failed (the picture or the sound) and what it was read from, and what the picture streams as.
            val about = "${VideoLegs.lastFor(videoId, at)?.describe() ?: "which part failed isn't known"}; picture ${c.streams.pictureOf(videoId) ?: "not looked up"}" +
                (runCatching { c.downloadCache.getCachedBytes("video:$videoId", 0, Long.MAX_VALUE) }.getOrDefault(0L).takeIf { it > 0 }?.let { "; Downloads hold $it bytes of it" } ?: "")
            // #558: no way left that YouTube hadn't just refused it by: back to the song at once.
            val noWayLeft = error.causeOf<com.prism.music.data.stream.VideoNoWayLeftException>() != null
            val retry = if (!com.prism.music.data.podcast.videoRetries(videoId)) null else videoRetry(httpCode, parse, network, videoRetriedAt[videoId], at, noWayLeft)
            if (retry != null) {
                videoRetriedAt[videoId] = at
                AudioDiagnostics.log("video", "video $videoId failed (${httpCode ?: if (parse) "unreadable" else error.errorCodeName}; $about): trying its streams afresh")
                // #514: a server answering 5xx isn't a refused link: another way first, not the same one over IPv4 only.
                c.streams.invalidate(videoId, refused = !retry.serverBusy, unavailable = retry.serverBusy)
                AudioDiagnostics.session.reResolve()
                val pos = player.currentPosition
                if (retry.forgetCachedSound) {
                    // Its sound's cached part goes too, as a song's does (below): asked afresh, the same bytes were read again.
                    scope.launch {
                        withContext(Dispatchers.IO) { c.forgetCachedAudio(videoId) }
                        playOnFrom(id, pos)
                    }
                    return
                }
                // Paused, it stays paused (C27: offline the failure now comes at once, while paused too).
                val wasPlaying = player.playWhenReady
                player.prepare()
                player.seekTo(pos)
                if (wasPlaying) player.play()
                return
            }
            AudioDiagnostics.log("video", "video $videoId failed (${httpCode ?: error.errorCodeName}: ${(error.cause ?: error).message?.take(80)}; $about): back to the song")
            scope.launch { revertVideo(id) }
            return
        }
        val attempts = retries[id] ?: 0
        // A download whose file can't be read (#183: "Skipping atom with length > 2147483647", stitched from two formats
        // by a download that resumed in another one): it's fetched again, and the song streams meanwhile.
        // Also the reader tripping over the bytes (1.7.9's check, "Woke Up Older": a cached part that mixed two versions
        // of the song threw ArrayIndexOutOfBounds in the loader, "Unexpected exception loading stream"): every tap after
        // read the same part and failed, since only a ParserException let it go.
        val unreadable = error.causes().any {
            it is androidx.media3.common.ParserException || it is androidx.media3.exoplayer.upstream.Loader.UnexpectedLoaderException
        }
        if (unreadable && retries["file:$id"] == null && c.downloads.redownload(id)) {
            retries["file:$id"] = 1
            AudioDiagnostics.log("song", "$id: its download can't be read (${(error.cause ?: error).message?.take(80)}); downloading it again and streaming it now")
            val pos = player.currentPosition
            scope.launch {
                // The download's removal lands on the download manager's thread first, so the player reads from the
                // network. A fixed 0.6 s wasn't always enough (the owner's phone, 1.7.9's check): the broken file was
                // read again and the song skipped.
                withTimeoutOrNull(8_000) { while (withContext(Dispatchers.IO) { c.downloadedWhole(id) }) delay(100) }
                playOnFrom(id, pos)
            }
            return
        }
        // I299 (#817): a feed episode whose cached spans belong to another version of the file (the host serves a different
        // one each time): its cached spans go and it plays on from here, once; a second failure is the normal error.
        var evicting: kotlinx.coroutines.Job? = null // the cache's lock blocks: off the main thread, and the retry waits for it
        if (RssCacheRecovery.onError(id, error, error.errorCode, retries) { evicting = scope.launch(Dispatchers.IO) { c.forgetRssAudio(it) } }) {
            AudioDiagnostics.log("song", "$id: its cached part is from another version of the file (${error.errorCodeName}); playing it afresh from ${player.currentPosition / 1000} s")
            val pos = player.currentPosition
            scope.launch {
                evicting?.join()
                playOnFrom(id, pos)
            }
            return
        }
        // A streamed song whose bytes can't be read (Reddit, 1.7.7: "Element 134 must be in a TrackEntry", one song every
        // time): its cached part came from another format than today's stream, and the two were joined. Its cached bytes
        // go and it's asked for afresh, once.
        if (unreadable && retries["cache:$id"] == null && !id.startsWith(Song.LOCAL_PREFIX)) {
            retries["cache:$id"] = 1
            AudioDiagnostics.log("song", "$id: its cached part can't be read (${(error.cause ?: error).message?.take(80)}); playing it afresh")
            val pos = player.currentPosition
            scope.launch {
                withContext(Dispatchers.IO) { c.forgetCachedAudio(id) }
                c.streams.invalidate(id)
                AudioDiagnostics.session.reResolve()
                playOnFrom(id, pos)
            }
            return
        }
        // The phone took the audio decoder away mid-song (1.7.9's night check: screen off, Prism in the background,
        // "releaseOutputBuffer() is valid only at Executing states; currently at Released state" at 0:58.9, and the
        // song was skipped). The song itself is fine: it plays on from where it stopped with a new decoder, twice at most.
        val codecKey = "codec:$id"
        val codecTries = retries[codecKey] ?: 0
        if (decoderLost(error) && codecTries < 2) {
            retries[codecKey] = codecTries + 1
            AudioDiagnostics.log("song", "$id: the phone released its decoder (${error.errorCodeName}); playing on from ${player.currentPosition / 1000} s")
            val pos = player.currentPosition
            scope.launch {
                delay(300)
                playOnFrom(id, pos)
            }
            return
        }
        // 1.8.7 (plan 4.4): the connection failed (a timeout mid-song, a dropped or refused connection), not the song. It
        // plays on from where it stopped after a short wait, three times at most ([NetworkRetry]); offline, it waits for
        // the network to come back without using up a try. Only then is it skipped, with the reason. Before, a timeout
        // skipped the song at once, and a failed connection had two immediate tries.
        if (httpCode == null && !id.startsWith(Song.LOCAL_PREFIX) && networkFailure(error.errorCode, error)) {
            val pos = player.currentPosition
            val what = error.errorCodeName
            netJob?.cancel()
            when (val step = netRetry.failed(id, pos, c.network.isOnline(), what)) {
                is NetworkRetry.Step.Retry -> {
                    AudioDiagnostics.log("song", "$id: $what at ${pos / 1000} s (${(error.cause ?: error).message?.take(80)}): trying it again in place in ${step.afterMs} ms (${step.attempt} of ${NetworkRetry.BACKOFF_MS.size})")
                    netJob = scope.launch {
                        delay(step.afterMs)
                        // The last try asks for the stream afresh too: its link may have gone stale while the connection was down.
                        if (step.last) { c.streams.invalidate(id); AudioDiagnostics.session.reResolve() }
                        playOnFrom(id, step.positionMs)
                    }
                }
                is NetworkRetry.Step.WaitForNetwork -> {
                    AudioDiagnostics.log("song", "$id: $what at ${pos / 1000} s while offline: waiting for the network (${step.wait} of ${NetworkRetry.MAX_WAITS})")
                    if (step.wait == 1) c.player.reportError(c.network.offlineMessage())
                    // C27 (1.8.9.6; 1.8.9.5's night hunt: a streamed song lost the network at 6:24 and sat stopped 73 s,
                    // until the Wi-Fi came back, with songs on the phone further on): playing, a streamed song that can't
                    // go on offline gives way to the next song on the phone, in play order. Only once the network has been
                    // gone for the grace ([NetworkState.OFFLINE_GRACE_MS]: a handover or a flap comes back within it, and
                    // the song plays on), and only if it's still gone then. Paused, following a host, casting, on Repeat
                    // one, or with no song on the phone ahead, nothing moves: it waits for the network as before.
                    val moveOn = player.playWhenReady && offlineMoveAllowed() && !c.availableOffline(id) && nextOnPhone() != null
                    netJob = scope.launch {
                        if (moveOn) {
                            val graceLeft = com.prism.music.data.NetworkState.OFFLINE_GRACE_MS - c.network.offlineForMs()
                            val back = graceLeft > 0 && withTimeoutOrNull(graceLeft) { awaitOnline(c.network.online, { c.network.isOnline() }) } != null
                            val to = if (!back && stoppedOn(id) && player.playWhenReady && offlineMoveAllowed() && !c.network.isOnline()) nextOnPhone() else null
                            if (to != null) {
                                AudioDiagnostics.log("song", "$id: still offline: on to ${player.getMediaItemAt(to).mediaId}, which is on the phone")
                                player.seekTo(to, 0)
                                player.prepare()
                                player.play()
                                return@launch
                            }
                        }
                        awaitOnline(c.network.online, { c.network.isOnline() })
                        delay(NetworkRetry.BACK_ONLINE_MS)
                        AudioDiagnostics.log("song", "$id: back online: playing on from ${step.positionMs / 1000} s")
                        playOnFrom(id, step.positionMs)
                    }
                }
                is NetworkRetry.Step.Skip -> {
                    AudioDiagnostics.log("error", "$id: skipped: ${step.reason}")
                    failAndSkip(error)
                }
            }
            return
        }
        // A song refused every way isn't asked for again here; a server's hiccup (5xx) still is.
        val refusedEnough = (httpCode == 403 || httpCode == 410) && refusedLinks.spent(id)
        if (attempts < 3 && !refusedEnough && (httpCode == 403 || httpCode == 410 || error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)) {
            retries[id] = attempts + 1
            // #514: a 5xx after the stream's own quick retries: looked up again another way first (and played on from here).
            // A refusal was told as it came (#845): told twice, the resolver would skip a way.
            if (refusedLinks.songOf(error) == null) {
                c.streams.invalidate(id, refused = httpCode == 403, unavailable = com.prism.music.data.stream.serverBusy(httpCode))
                AudioDiagnostics.session.reResolve()
            }
            val pos = player.currentPosition
            player.prepare()
            player.seekTo(pos)
            return
        }
        // #93: a song YouTube won't play where the listener is, though its music video plays there: the video's sound
        // takes its place (the song stays the song: its lyrics, likes and history are its own).
        val song = player.currentMediaItem?.toSong()
        // Reddit R2: also a song whose stream YouTube keeps refusing ("BUZZ" skipped while its video played), since the
        // video has to be the song's length (below), so it's the same recording.
        if (song != null && !song.isVideo && !song.isLocal && !song.isLive && !song.isEpisode && !c.soundFrom.containsKey(id) && wontPlayHere(error, refused = httpCode == 403)) {
            scope.launch {
                val video = videoIdFor(song).id?.takeIf { it != id }
                // Only a video of the same length: one with a long intro or a second song in it (Reddit R1, "Death &
                // Romance" as its 8-minute video) would play something else under this song's title and lyrics.
                val videoSec = video?.let { v -> withContext(Dispatchers.IO) { runCatching { c.streams.durationSec(v, video = true) }.getOrDefault(0L) } } ?: 0L
                // The video must resolve too (offline or blocked, it wouldn't play either, and it'd stay swapped in).
                val fits = videoSec > 0 && (song.durationSec <= 0 || kotlin.math.abs(videoSec - song.durationSec) <= SOUND_FROM_SLACK_SEC)
                if (player.currentMediaItem?.mediaId != id) return@launch
                if (video != null && !fits) AudioDiagnostics.log("song", "$id isn't available here; its music video $video runs ${videoSec}s, not ${song.durationSec}s: not played in its place")
                if (video == null || !fits) { failAndSkip(error); return@launch }
                c.soundFrom[id] = video
                refusedLinks.forgive(id)
                val here = unavailableHere(error)
                AudioDiagnostics.log("song", "$id ${if (here) "isn't available here" else "won't play (${(error.cause ?: error).message})"}: playing its music video $video's sound")
                c.player.reportError(tr(R.string.so_its_music_video_s_sound, song.title, if (here) tr(R.string.isn_t_available_where_you_are) else tr(R.string.wouldn_t_play)))
                player.prepare()
                player.play()
                // The video's sound is the form from here on, mid-listen: its own figure is put on and asked for, and
                // the scan queued, rather than the whole listen playing at nothing known of it ([formChanged]'s rule).
                loadFormLoudness(song)
                scanAhead()
            }
            return
        }
        failAndSkip(error)
    }

    /**
     * After a moment's wait, a song that failed plays on from [pos]: unless the listener has gone somewhere else meanwhile,
     * and a song they skipped to would be sent to the old one's place. By the song, not its number in the queue: that
     * changes when songs above it are added or taken out while it waits.
     */
    private fun playOnFrom(id: String, pos: Long) {
        if (!stoppedOn(id)) return
        // Paused by the listener while it waited: it's made ready where it stopped, and stays paused.
        val paused = !player.playWhenReady
        player.prepare()
        player.seekTo(pos)
        if (!paused) player.play()
    }

    /** The player still stands stopped on the song [id] that failed. */
    private fun stoppedOn(id: String?): Boolean = player.playbackState == Player.STATE_IDLE && player.currentMediaItem?.mediaId == id

    /**
     * C27: whether Prism may leave a song that lost its network for one on the phone. Not for a Listen together guest (the
     * host's queue leads), not while casting (the TV or speaker plays what it plays), not on Repeat one (the listener
     * asked for this song).
     */
    private fun offlineMoveAllowed(): Boolean =
        !togetherNow() && !c.cast.casting && player.repeatMode != Player.REPEAT_MODE_ONE

    /**
     * C27: the next song after the current one, in play order (round to the start on Repeat all), that plays without a
     * network and that the explicit filter lets play; null when there's none.
     */
    private fun nextOnPhone(): Int? {
        val tl = player.currentTimeline
        val from = player.currentMediaItemIndex
        if (tl.isEmpty || from !in 0 until tl.windowCount) return null
        val shuffled = player.shuffleModeEnabled
        val repeat = if (player.repeatMode == Player.REPEAT_MODE_ALL) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
        val explicit = c.settings.current.behavior.explicitContent
        return OfflineQueue.passOver(from, { i -> tl.getNextWindowIndex(i, repeat, shuffled).let { if (it == C.INDEX_UNSET || it == from) -1 else it } }) { i ->
            val item = player.getMediaItemAt(i)
            val song = item.toSong()
            song?.isLive != true && c.availableOffline(item.mediaId) && (song == null || com.prism.music.data.ExplicitFilter.plays(explicit, song))
        }
    }

    /** The move to the next song after one that wouldn't play, while it's waiting. */
    private var skipJob: kotlinx.coroutines.Job? = null
    val movingOn: Boolean get() = skipJob?.isActive == true

    /** How many songs in a row wouldn't play. */
    private val refusals = RefusalRun()

    /**
     * Says why a song didn't play, and moves on to the next one (Reddit, Prism TV, 1.8.1: the player sat at 0:00 with
     * YouTube's "Video unavailable"). With nothing queued after it, Autoplay's songs are waited for; with none of those
     * either it says so and stops, as it does when song after song won't play ([RefusalRun]). If the listener has gone
     * somewhere else meanwhile, that stands.
     */
    private fun failAndSkip(error: PlaybackException) {
        val item = player.currentMediaItem
        val id = item?.mediaId
        val song = item?.toSong()
        val title = song?.title.orEmpty()
        val cause = error.cause ?: error
        val why = (com.prism.music.data.podcast.episodeFailureText(song, error) ?: cause.friendlyMessage(tr(R.string.playback_failed))).trimEnd('.', ' ')
        AudioDiagnostics.log("error", "$id won't play (${error.errorCodeName}: ${cause.message?.take(120)})")
        AudioDiagnostics.session.skippedByError()
        id?.let { failedHere.failed(it) }
        fun stillThere() = stoppedOn(id)
        skipJob?.cancel()
        // A Listen together guest's song: the host decides what's next, so it's waited out here (the party screen says so).
        if (partySpeed != null && c.queue.followingHost) { c.queue.refusedHere = id; return }
        if (refusals.refused()) {
            AudioDiagnostics.log("error", "${RefusalRun.MOST} songs in a row wouldn't play: stopped")
            c.player.reportError(tr(R.string.stopped_after_many_refusals))
            player.pause()
            return
        }
        if (player.hasNextMediaItem()) c.player.reportError(tr(R.string.moving_on_after_refusal, title, why))
        else {
            maybeAutoplay()
            if (c.queue.autoplayLoading) c.player.reportError(why)
        }
        skipJob = scope.launch {
            if (player.hasNextMediaItem()) delay(SKIP_AFTER_FAILURE_MS)
            else {
                val until = SystemClock.elapsedRealtime() + AUTOPLAY_WAIT_MS
                while (!player.hasNextMediaItem() && c.queue.autoplayLoading && SystemClock.elapsedRealtime() < until) delay(200)
            }
            if (!stillThere()) return@launch
            if (!player.hasNextMediaItem()) {
                c.player.reportError(tr(R.string.stopped_after_refusal, title, why))
                return@launch
            }
            // (Not play(): paused meanwhile, the next song waits paused.)
            player.seekToNextMediaItem()
            player.prepare()
        }
        c.player.movingOnChanged()
        skipJob?.invokeOnCompletion { scope.launch { c.player.movingOnChanged() } }
    }

    // ------------------------------------------------------------ Features

    /**
     * Normalization: every form heard — a song, its music video, the version picked for it, the file picked for it — gets
     * its own gain from its own loudness ([Loudness.figure]: measured best, YouTube's until then, with the song's for a
     * video just switched to), as far as its peaks allow ([NormalizerProcessor.gainFor]; the limiter keeps a lifted one
     * from clipping). 1.1.3: figures are filed per form, so a video and its song, or two versions of one, no longer take
     * each other's levels.
     *
     * This is the gain now applied (the ending song's, when a Mix blend's tail takes it over).
     */
    private var normalizeGainDb = 0f

    /** The form whose audio plays now, and when it started (elapsedRealtime): [catchUp]'s clock. */
    private var heardForm: String? = null
    private var heardFormAt = 0L

    /**
     * The better figures a form may still take in its first [CATCHUP_MS] (1.1.3): a scan's own figure lands there, seconds
     * into the sound, and used to be kept for the next play only ([LoudnessCatchUp]).
     */
    private val catchUp = LoudnessCatchUp()

    /**
     * "Albums as they are" (A2): while an album plays through, every song gets the same gain, set by the loudest of its
     * songs measured so far, so a quiet interlude stays quiet next to the single. Null otherwise.
     */
    private fun albumLoudness(): Pair<Float, Float?>? =
        albumLoudness(trackedSong, (0 until player.mediaItemCount).map { player.getMediaItemAt(it) })

    /**
     * What "Albums as they are" groups songs by: the album's id, or — for a song from the phone, whose album is a title
     * and artists and has no id ([com.prism.music.data.model.AlbumRef]) — its title and artist (1.2.1). Before, a file on
     * the phone was never part of its album's level: with the rest of an album streamed or downloaded, the file played at
     * its own figure while the others shared the album's, so it was louder or quieter than the same album.
     */
    private fun albumKey(song: Song): String? = song.album?.let { a ->
        a.id?.takeIf { it.isNotBlank() } ?: "${song.primaryArtist}\u0000${a.title}".lowercase()
    }

    /** [albumLoudness] for [song] among [queue] (the player's items, or its timeline's on the audio thread). Any thread. */
    private fun albumLoudness(song: Song?, queue: List<MediaItem>): Pair<Float, Float?>? {
        if (!c.settings.current.sound.normalizeAlbums || c.queue.source.value.kind != QueueKind.ALBUM) return null
        val album = song?.let(::albumKey) ?: return null
        fun current(id: String) = c.loudnessIndex.measured(id)?.takeIf { c.loudnessIndex.measuredCurrent(id) }
        // What each song is heard as ([Loudness.formId]): an item armed as its video is heard as the video, so that form's
        // figure is used once measured (its song's stands in until then, as in [Loudness.figure]); a picked version is
        // another recording, so it counts once its own figure is measured and not before.
        fun heardAs(item: MediaItem): String? {
            val s = item.toSong() ?: return null
            val form = c.loudnessIndex.formId(s.id, item.videoModeId)
            if (current(form) != null) return form
            return if (item.videoModeId != null) s.id.takeIf { current(it) != null } else null
        }
        val songs = queue.filter { it.toSong()?.let(::albumKey) == album }.mapNotNull(::heardAs)
        val loudest = songs.maxOfOrNull { current(it)!! } ?: return null
        // The album's highest peak bounds how far all of it can be lifted (unknown while any song's is).
        val peaks = songs.map { c.loudnessIndex.peak(it) }
        return loudest to (if (null in peaks) null else peaks.maxOf { it!! })
    }

    /**
     * [Loudness.figure] for a form about to start, or its album's (A2), on the audio thread (D62): it reads only settings
     * and stored figures, so it answers with what [applyNormalization] sets a moment later. Null: nothing to ask for (no
     * song), and the gain set stays.
     */
    private fun startingGain(item: MediaItem, timeline: androidx.media3.common.Timeline): Float? {
        val settings = c.settings.current
        if (!settings.normalize) return 0f
        val target = settings.sound.normalizeTarget.toFloat()
        val song = item.toSong()
        // A file opened with Prism (1.8.5): its id is the form heard, though its Song can't round-trip with it
        // ([Song.trusted] refuses an address with slashes, as another app could set one), so it's measured and
        // normalized as the file it is rather than playing at 0 dB.
        if (song == null) return if (item.mediaId.startsWith(Song.LOCAL_PREFIX))
            c.loudnessIndex.figure(item.mediaId, item.videoModeId, target).gainDb else null
        val queue = if (!settings.sound.normalizeAlbums) emptyList()
            else (0 until timeline.windowCount).map { timeline.getWindow(it, androidx.media3.common.Timeline.Window()).mediaItem }
        albumLoudness(song, queue)?.let { return NormalizerProcessor.gainFor(target, it.first, it.second) }
        return c.loudnessIndex.figure(song.id, item.videoModeId, target).gainDb
    }

    /**
     * The id of the audio actually heard now ([Loudness.formId]): the video's while watching one, the picked version's
     * while one plays, the song's own otherwise. The player's item says which; the tracked song stands in without one.
     */
    private fun currentFormId(): String? {
        val item = player.currentMediaItem
        if (item != null) {
            val song = item.toSong()
            return if (song != null) c.loudnessIndex.formId(song.id, item.videoModeId) else item.audioId
        }
        return trackedSong?.let { c.loudnessIndex.formId(it.id, null) }
    }

    /** Why a gain is worked out: a form starting, a figure landing, or a setting changing. */
    private enum class GainReason { FORM, FIGURE, SETTINGS }

    /**
     * The sound under the playing song changed (another version picked, or its own again: [com.prism.music.AppContainer.pickVersion]):
     * its own figure now, where the song's own figure played a moment ago — and, when none is known for it yet, the
     * same asking and queueing a song's own start does ([loadFormLoudness], [scanAhead]).
     *
     * Without that, a version picked mid-song that was never heard before (no measured figure, no YouTube one) played at
     * 0 dB for the rest of the listen — "it doesn't normalize until I change to another song and back", the next song's
     * own start being what fetched and measured it. A picked version is a form that starts here, mid-song, and its
     * catch-up window opens from here ([LoudnessCatchUp]), so whatever lands in the next seconds still sets its level.
     */
    internal fun formChanged() {
        val song = trackedSong
        if (song != null) loadFormLoudness(song) else applyNormalization(GainReason.FORM)
        scanAhead()
    }

    /**
     * Sets the playing form's volume: its figure, or its album's with "Albums as they are". [reason] says why it's asked:
     * a form starting (its figure at once), a figure landing (the catch-up window, [LoudnessCatchUp]), or a setting
     * changed (the target, "Albums as they are", Normalize itself: a mid-form change of at least
     * [MIN_MIDSONG_CHANGE_DB]). Before the form's sound is under way the right level is set at once, with no threshold:
     * the listener is about to hear it from its first sample (D62).
     */
    private fun applyNormalization(reason: GainReason) {
        val item = player.currentMediaItem
        // An item from another app has no song of ours to take a figure from: it plays as it is (a moment without an
        // item at all still has the tracked song). The same guard keeps a foreign item off the tracked song's level.
        // A file opened with Prism has no Song that round-trips ([Song.trusted]) but is still one of the phone's files:
        // its id is the form heard, so it's normalized like any other local file rather than passed through at 0 dB.
        val song = if (item != null) item.toSong() else trackedSong
        val form = currentFormId()
        val now = SystemClock.elapsedRealtime()
        // A form starting is a new listen even when it's the same form again (repeat one, or the same song twice
        // running): the window opens for it too, rather than carrying the last listen's spent one.
        if (reason == GainReason.FORM || form != heardForm) {
            heardForm = form
            heardFormAt = now
            catchUp.start(form, now)
        }
        val settings = c.settings.current
        val target = settings.sound.normalizeTarget.toFloat()
        val figure = when {
            song != null -> c.loudnessIndex.figure(song.id, item?.videoModeId, target)
            // A file opened with Prism has no Song that round-trips ([Song.trusted]) but is still one of the phone's
            // files: its id is the form heard, so it's normalized like any other local file rather than passed at 0 dB.
            item != null && item.mediaId.startsWith(Song.LOCAL_PREFIX) ->
                c.loudnessIndex.figure(item.mediaId, item.videoModeId, target)
            else -> Loudness.Figure(0f, Loudness.Source.NONE)
        }
        val album = albumLoudness()
        val gain = when {
            !settings.normalize -> 0f
            album != null -> NormalizerProcessor.gainFor(target, album.first, album.second)
            else -> figure.gainDb
        }
        val elapsed = now - heardFormAt
        val underWay = player.isPlaying && player.currentPosition > 400
        // A better figure still moves the volume once, in the form's first [CATCHUP_MS]; a setting changed later eases in
        // over two seconds when it's worth hearing; and one that isn't worth hearing mid-form is left alone.
        val catchUpWanted = reason == GainReason.FIGURE && elapsed >= SETTLE_MS && catchUp.wants(form, figure, normalizeGainDb, now)
        val apply = when (reason) {
            GainReason.FORM -> true
            GainReason.SETTINGS -> !(underWay && kotlin.math.abs(gain - normalizeGainDb) < MIN_MIDSONG_CHANGE_DB)
            GainReason.FIGURE -> if (elapsed >= SETTLE_MS) catchUpWanted
                else !(underWay && kotlin.math.abs(gain - normalizeGainDb) < MIN_MIDSONG_CHANGE_DB)
        }
        if (!apply) return
        val glide = when {
            !underWay -> 0.1f
            catchUpWanted -> CATCHUP_GLIDE_SEC
            else -> 2f
        }
        // For this form only: a figure landing as it ended, after the audio moved on to the next (or to its video), isn't
        // put on that one. The processor knows each sound by its media item's audio id (the video's while watching it).
        val audioId = item?.audioId ?: song?.id
        normalizer.setGainDb(gain, glide, audioId)
        hiResNormalizer.setGainDb(gain, glide, audioId)
        if (catchUpWanted) catchUp.took(form, figure) else catchUp.note(form, figure)
        if (gain != normalizeGainDb) AudioDiagnostics.log(
            "normalize",
            "gain %.1f dB (%s%s) at %d s".format(
                gain, if (album != null) "the album's" else figure.source.label,
                if (form != null && form != song?.id) ", form $form" else "", player.currentPosition / 1000,
            ),
        )
        normalizeGainDb = gain
        // The stats overlay shows LUFS as measured and anything else as YouTube's dB: a figure borrowed from the song
        // while its video just started is a measurement, but not this form's, so it isn't shown as one (1.1.3).
        val shown = figure.level?.takeIf { figure.source != Loudness.Source.MEASURED_FALLBACK }
        c.nerdStats.value = c.nerdStats.value.copy(
            loudnessDb = shown?.toDouble(), loudnessMeasured = figure.source == Loudness.Source.MEASURED,
            normalizationGainDb = gain,
        )
        val level = figure.level
        android.util.Log.i(
            "PrismNormalize",
            (if (level == null) "no figure"
            else if (figure.source == Loudness.Source.MEASURED || figure.source == Loudness.Source.MEASURED_FALLBACK) "measured %.1f LUFS".format(level)
            else "YouTube's figure %.1f dB".format(level)) +
                " -> gain %.1f dB (normalize ${settings.normalize})".format(gain),
        )
    }

    /**
     * The form now playing ([Loudness.formId]) may be the song's video, the version picked for it, or the video whose
     * sound plays in its place: its YouTube figure may not be known yet, and its own is asked for here — the figure is
     * the form's, never the song's. What's known is put on now ([applyNormalization]), so a video and its song play at
     * the same level rather than the video keeping the song's gain.
     *
     * [fetch]: whether to ask YouTube when the form has no figure yet. The song's own start asks for it itself
     * ([loadExtras], which needs the answer for its history sync anyway) and passes false here.
     */
    private fun loadFormLoudness(song: Song, fetch: Boolean = true) {
        applyNormalization(GainReason.FORM)
        formExtrasJob?.cancel()
        if (!fetch) return
        val form = currentFormId() ?: return
        // Nothing to ask: a file on the phone, an episode from its own feed. Measured already (or measured now by
        // scanAhead): a measured figure is the better one, so only YouTube's would be worth asking for, and it isn't.
        if (song.isRss || c.loudnessIndex.isLocal(form) || c.loudnessIndex.hasYoutube(form) || c.loudnessIndex.measured(form) != null) return
        formExtrasJob = scope.launch {
            val ex = runCatching { withContext(Dispatchers.IO) { c.ytm.playerExtras(form, c.streams.signatureTimestamp()) } }.getOrNull()
            val loud = ex?.loudnessDb?.toFloat() ?: return@launch
            c.loudnessIndex.rememberYoutube(form, loud)
            // Just switched to ([LoudnessCatchUp]): its own figure takes over; later in the form, a jump would be heard.
            if (currentFormId() == form) applyNormalization(GainReason.FIGURE)
        }
    }

    /**
     * Scans the playing and next songs ([MixTempo]): how their music starts and ends and their beat, for Crossfade, and
     * their loudness, for normalization. From the phone when the song's there (downloaded, cached, a local file),
     * else a small download, on Wi-Fi unless mobile data is allowed. Each song is scanned once. A playing song with no
     * figure yet is scanned too, even out of sight, so its next play starts at its own level — and first, when that
     * figure is what the listen now is waiting for (1.2.1, [MixTempo.scanOrder]): a file on the phone has no YouTube
     * figure to stand in, so a scan that queued behind other songs left it playing at 0 dB for the whole listen.
     *
     * Called with nothing, it scans what's playing and what's next: the calls that only say "the sound under this song
     * changed" (a picked version, a video's sound in its place) used to scan nothing at all, the list being empty.
     *
     * Not until the playing song is under way: a scan fetches a whole song (and asks YouTube for its streams) and
     * decodes it, and run as a song changed it held up that song's own start, which buffered for longer. A form already
     * on the phone (a local file) needs no fetch, so its scan starts almost at once instead.
     */
    internal fun scanAhead(vararg items: MediaItem?) {
        // While casting, Mix and normalization stay off on the phone: don't download whole songs to scan them (I84).
        if (c.cast.casting) return
        val s = c.settings.current
        // The waveform progress bar is drawn from the scan too (1.7.4); only needed when on screen.
        val wave = c.visible.value && s.scrubberStyle == com.prism.music.data.prefs.ScrubberStyle.WAVE
        val playingItem = player.currentMediaItem
        val playingMedia = playingItem?.mediaId
        // The audio actually heard is the form scanned ([Loudness.formId]): a queued item armed as its video is scanned
        // as that video, one that will play a picked version as the version, so the figure of what plays is known when
        // it starts (and not only its song's). A file opened with Prism has no Song that round-trips ([Song.trusted]):
        // its id is the form, and it's measured from the file like any other local one.
        fun formOf(item: MediaItem?): Pair<Song?, String>? {
            val item = item ?: return null
            val song = item.toSong()
            if (song?.isLive == true || song?.isEpisode == true) return null
            // A file opened with Prism: its id is the form, and there's no Song to carry it.
            if (song == null) return if (item.mediaId.startsWith(Song.LOCAL_PREFIX)) null to item.mediaId else null
            return song to c.loudnessIndex.formId(song.id, item.videoModeId)
        }
        val playingForm = formOf(playingItem)
        val playing = playingForm?.second
        // A song heard whose analysis is from older descriptors (or an older tagger) is scanned again to redo it: the
        // score, tags and similar songs in hand then follow the version that's running, not the one before it. One decode
        // per song, once, and only for songs analysed before (a song never analysed is the walks' work, not a play's).
        // Either of its rows counts (the recording's, or the song's when it was filed there).
        val staleAnalysis = (c.visible.value || isCharging()) && playing != null && listOfNotNull(playing, playingForm?.first?.id).any { c.analysis.stale(it) }
        // A radio tuned calm or energetic goes by what's been scanned, so songs heard are scanned for it too.
        if (!s.mix.on && !s.normalize && !wave && s.behavior.radioTune.energy == 0f && !staleAnalysis) return
        // Data saver on mobile data pauses fetching songs to scan; phone files and cached songs still scan.
        fun network() = !c.network.isOfflineMode() && !c.dataSaving() &&
            (c.settings.current.mix.tempoOnCellular || getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered != true)
        // With nothing named, the playing song and what's next: the player's own item is always one of them.
        val targets = if (items.isNotEmpty()) items.toList()
            else listOf(playingItem) + upcoming(QUEUE_AHEAD)
        // Whether the form heard now still has no figure of its own: its scan is the one this listen is waiting for, so
        // it's scanned first and outranks a walk of songs the listener set going ([MixTempo.measure]'s priority).
        val playingNeedsFigure = playing != null && s.normalize &&
            (c.loudnessIndex.measured(playing) == null || !c.loudnessIndex.measuredCurrent(playing))
        // With "Albums as they are", the loudest of the album's measured songs sets every song's level (A2): all of the
        // album is scanned, not only the few ahead, so that figure is known early rather than settling as it plays.
        // A file on the phone's album is its title and artist, not an id ([albumKey]).
        val album = if (s.normalize && s.sound.normalizeAlbums && c.queue.source.value.kind == QueueKind.ALBUM && (c.visible.value || isCharging())) {
            val albumOf = (playingItem?.toSong() ?: trackedSong)?.let(::albumKey)
            if (albumOf == null) emptyList()
            else (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }.filter { it.toSong()?.let(::albumKey) == albumOf }
        } else emptyList()
        val all = (targets + album + if (staleAnalysis) listOfNotNull(playingItem) else emptyList())
            .mapNotNull(::formOf).distinctBy { it.second }
        fun worth(): List<String> {
            val usual = MixTempo.worthScanning(
                all.map { it.second }, playing, c.visible.value, s.mix.on || wave, QUEUE_AHEAD,
                playingUnmeasured = playingNeedsFigure,
            )
            val withAlbum = if (album.isEmpty()) usual else (usual + album.mapNotNull(::formOf).map { it.second }).distinct()
            // The heard song's own out-of-date analysis is reason enough for its scan, whichever screen is up.
            return if (staleAnalysis && playing != null) (withAlbum + playing).distinct() else withAlbum
        }
        val worth = worth()
        val scans = all.filter { it.second in worth }
        if (scans.isEmpty()) return
        // Songs scanned before fade-outs and intros were measured are scanned again only for Crossfade's automatic length.
        val edges = s.mix.on && s.mix.auto
        // A form on the phone is ready to scan as soon as its sound is: no fetch or resolution to wait for.
        val onPhone = playing != null && c.loudnessIndex.isLocal(playing)
        val order = MixTempo.scanOrder(scans.map { it.second }, playing, playingNeedsFigure, wave)
        scanJob?.cancel()
        scanJob = scope.launch {
            if (playingMedia != null) untilUnderWay(playingMedia, if (onPhone) LOCAL_FORM_UNDER_WAY_MS else UNDER_WAY_MS)
            // YouTube's loudness figure for each queued form not known yet: quick, and enough to start it at the right
            // volume if it comes up before it's been measured (a skip). A file on the phone has none to ask for.
            if (s.normalize) for ((_, form) in scans) {
                if (form == playing || c.loudnessIndex.isLocal(form) || c.loudnessIndex.hasYoutube(form) || c.loudnessIndex.measured(form) != null) continue
                withContext(Dispatchers.IO) { runCatching { c.ytm.playerExtras(form, c.streams.signatureTimestamp()).loudnessDb } }
                    .getOrNull()?.let { c.loudnessIndex.rememberYoutube(form, it.toFloat()) }
            }
            // Then measured, in [order]: the form heard now first when its volume waits for it, then the queued songs
            // (their volume is set as they start), the playing one last otherwise (Crossfade reads its ending near the
            // end). The heard form's scan outranks a walk's ([MixTempo.measure]), so a "Measure songs now" in progress
            // can't push it past the window its figure still sets the volume in ([LoudnessCatchUp]).
            val streamed = MixTempo.playersOwn(targets.map { it?.mediaId }, playingMedia)
            fun owned(id: String) = id in streamed || id == player.currentMediaItem?.mediaId ||
                player.nextMediaItemIndex.let { it != C.INDEX_UNSET && player.getMediaItemAt(it).mediaId == id }
            kotlinx.coroutines.coroutineScope {
                suspend fun scanOne(song: Song?, form: String) {
                    if (form !in worth()) return
                    val own = owned(form)
                    c.mixTempo.measure(
                        form, network(), edges, wave = wave, peak = s.normalize, sourceSongId = song?.id,
                        // Only a scan the listen is waiting for outranks the walk: its own volume's figure, or the bar's.
                        priority = form == playing && (playingNeedsFigure || wave),
                        refresh = form == playing && staleAnalysis,
                        upNext = own,
                        ahead = !own,
                    )
                    // Its own figure landed while the form just started: it takes over ([LoudnessCatchUp]); later in the
                    // form, a jump would be heard.
                    if (currentFormId() == form) applyNormalization(GainReason.FIGURE)
                    // #845: it became the player's while it was fetched, which stopped that ([prefetchNext]): from its copy, then.
                    if (!own && owned(form)) launch { scanOne(song, form) }
                }
                val ordered = scans.sortedBy { order.indexOf(it.second) }
                val (ownScans, aheadScans) = ordered.partition { owned(it.second) }
                // Songs the player itself streams wait for the player's own copy; don't let that wait block ahead scans.
                for ((song, form) in ownScans) launch { scanOne(song, form) }
                for ((song, form) in aheadScans) scanOne(song, form)
            }
        }
    }

    private fun isCharging(): Boolean = runCatching {
        val battery = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        (battery?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }.getOrDefault(false)

    private fun loadExtras(song: Song) {
        extrasJob?.cancel()
        // Remembered loudness applies straight away (and offline): the form heard now may be the song's video, or the
        // version picked for it, and its own figure is put on (not the song's). The network refresh is asked for below,
        // for that same form.
        loadFormLoudness(song, fetch = false)
        // A file on the phone (or an episode from its own feed) has nothing on YouTube to fetch or report.
        if (song.isLocal || song.isRss) return
        val form = currentFormId() ?: song.id
        // Nor has a file picked to play in the song's place.
        if (c.loudnessIndex.isLocal(form)) return
        extrasJob = scope.launch {
            // The form's own figure; its answer is what the account's history hears of this play too.
            val asked = runCatching { withContext(Dispatchers.IO) { c.ytm.playerExtras(form, c.streams.signatureTimestamp()) } }
            val ex = asked.getOrNull()
            // #377: where a play's way to the account's history ends, for a diagnostics log.
            if (ex == null && c.settings.current.isLoggedIn && asked.exceptionOrNull() !is kotlinx.coroutines.CancellationException) {
                AudioDiagnostics.log("history", "${song.id}: not sent: couldn't ask YouTube (${asked.exceptionOrNull()?.message?.take(120)})")
            }
            ex?.loudnessDb?.toFloat()?.let { loud ->
                c.loudnessIndex.rememberYoutube(form, loud)
                // Only while the form is just starting ([LoudnessCatchUp]): later, the volume jumping is worse than a
                // figure that's a little off (it's kept, so the form plays at it from the start next time).
                if (currentFormId() == form) applyNormalization(GainReason.FIGURE)
            }
            if (ex != null && c.settings.current.isLoggedIn) {
                // #263: with "Same for your YouTube Music history" on, the account hears of the play once it counts here
                // too (this job is cancelled by the next song, so a song skipped first isn't sent). Off: at once, as before.
                val after = com.prism.music.data.PlayCount.accountAfterMs(c.settings.current.behavior)
                // Paused, nothing adds up: it waits for the music to play again rather than looking twice a second,
                // and while playing it sleeps until the time is up.
                if (after > 0) while (trackedSong?.id == song.id) {
                    val left = after - heardMs()
                    if (left <= 0) break
                    if (!playingNow.value) playingNow.first { it }
                    else delay(left.coerceIn(100, HISTORY_PAUSED_LOOK_MS))
                }
                // #296: nothing goes to the account's history while history is paused.
                if (com.prism.music.data.HistoryPause.paused(c.settings.current.behavior)) AudioDiagnostics.log("history", "${song.id}: not sent: history is paused in Prism")
                if (trackedSong?.id == song.id && !com.prism.music.data.HistoryPause.paused(c.settings.current.behavior)) {
                    withContext(Dispatchers.IO) {
                        val sent = runCatching { c.ytm.registerPlayback(ex, song.id) }.getOrDefault(false)
                        // YouTube Music (live) then knows this one at the top of the account's history as Prism's own
                        // (only when YouTube took it: else a play elsewhere would be taken for Prism's).
                        if (sent) runCatching { com.prism.music.data.imports.YouTubeLive.noteSent(c.app, song.id, com.prism.music.data.imports.YouTubeLive.keyOf(song)) }
                    }
                }
            }
        }
    }

    /**
     * The queue just finished arriving (a shuffled start's window, or a long list's later pages): its autoplay
     * suggestions and Smart Shuffle's picks can be worked out now that the whole queue is there.
     */
    internal fun afterQueueFilled() {
        smartAhead()
        maybeAutoplay()
    }

    /**
     * With Autoplay on, keeps the queue topped up with YouTube Music radio
     * suggestions as it nears its end: seeded by the song for a single-song
     * play, or by the last track of an album / playlist.
     */
    fun maybeAutoplay() {
        val src = c.queue.source.value
        // Still looking for a queue that's been replaced, whoever replaced it (a car, a watch, a spoken request).
        if (autoplayJob != null && autoplayFor !== src) dropAutoplay()
        // A song's radio (Quick picks, "Radio" in a song's menu) keeps going whether or not Autoplay is on: that's what it is.
        val radio = src.isSongRadio
        if ((!c.settings.current.autoplay && !radio) || player.mediaItemCount == 0 || c.queue.followingHost || c.queue.filling) return
        // Song after song won't play: more of them wouldn't either. Looked at again once one is heard.
        if (refusals.holdsAutoplay) return
        // No music radio after a podcast episode.
        if (player.currentMediaItem?.toSong()?.isEpisode == true) return
        if (src.kind != QueueKind.SINGLE && !radio && player.repeatMode != Player.REPEAT_MODE_OFF) return
        // Songs still to come in play order: shuffled, the place in the list says nothing about how many are left.
        if (upcoming(3).size >= 3 || c.queue.autoplayLoading) return
        // A radio that ran dry may have moved on to another song's radio (No repeats this session).
        val seed = c.queue.reseededFor(src) ?: src.seedId ?: player.getMediaItemAt(player.mediaItemCount - 1).mediaId.takeIf { it.isNotBlank() } ?: return
        val behavior = c.settings.current.behavior
        val noRepeats = behavior.autoplayNoRepeats
        val tune = behavior.radioTune
        // Where the songs come from (Settings → Playback & sound → Autoplay from): your own music (Prism's radio, made on
        // the phone from your plays, likes, downloads and files), YouTube Music's radio, or both. A song's radio (Quick
        // picks, "Radio") is YouTube's; with no connection, or after a file on the phone, only your own music can follow.
        val offline = !c.network.isOnline() || c.offlineFirst()
        val mode = c.settings.current.autoplaySource
        val seedLocal = seed.startsWith(Song.LOCAL_PREFIX)
        // Tuned towards the familiar, a song's radio takes in your own music too.
        val useYours = offline || seedLocal || (!radio && mode != com.prism.music.data.prefs.AutoplaySource.YOUTUBE) || tune.newness < 0f
        val useYouTube = !offline && !seedLocal && (radio || mode != com.prism.music.data.prefs.AutoplaySource.YOURS)
        val seeds = (maxOf(0, player.mediaItemCount - 3) until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }.filter { it.isNotBlank() }
        c.queue.autoplayLoading = true
        autoplayFor = src
        val job = scope.launch {
            val existing = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }.toSet()
            val session = c.sessionHeard
            // With no repeats on, a wider draw: most of Prism's best picks for a song may well have played by now.
            suspend fun ownRadio(): List<com.prism.music.data.foryou.LocalRadio.Pick> = runCatching {
                withContext(Dispatchers.IO) { c.yourMusic.radio(seeds, existing, if (noRepeats) 60 else 15, offlineOnly = offline) }
            }.onFailure { android.util.Log.w("PrismRadio", "Prism radio failed", it) }.getOrNull().orEmpty()
                .let { picks -> if (noRepeats) picks.filter { !session.has(it.song) }.take(15) else picks }
            val ownPicks = if (!useYours) emptyList() else ownRadio()
            // "Your music": YouTube only fills in when your own music has too little to follow with.
            val wantYouTube = useYouTube && (radio || mode != com.prism.music.data.prefs.AutoplaySource.YOURS || ownPicks.size < 5)
            suspend fun askRadio(from: String, token: String?) = runCatching {
                withContext(Dispatchers.IO) { c.radio(from, "RDAMVM$from", continuation = token) }
            }.getOrNull()
            val r = if (!wantYouTube) null else askRadio(seed, c.queue.autoplayContinuation)
            // #461: beside YouTube's radio, only your songs close to the seed (or by artists on that radio).
            val mine = com.prism.music.data.foryou.LocalRadio.besideYouTube(
                ownPicks, onlyYours = !useYouTube || mode == com.prism.music.data.prefs.AutoplaySource.YOURS, radio = r?.songs.orEmpty(),
            ).map { it.song }
            // Dropped if the queue was replaced, or Autoplay was switched off, while loading. (With no repeats on, having
            // nothing from either isn't the end yet: [RadioTopUp.next] looks further.)
            if ((!noRepeats && r == null && mine.isEmpty()) || c.queue.source.value !== src || (!c.settings.current.autoplay && !radio)) return@launch
            val heardLately = withContext(Dispatchers.IO) {
                runCatching { c.db.plays().eventsSince(System.currentTimeMillis() - RADIO_REST_MS).map { it.songId }.toSet() }.getOrDefault(emptySet())
            }
            val fb = c.recFeedback
            val explicit = behavior.explicitContent
            val rules = com.prism.music.data.foryou.RadioTopUp.Rules(
                existing, heardLately, turnedDown = { fb.turnedDown(it.id, known = false) },
                allowed = {
                    // 1.8.5: a snoozed track isn't added by itself (a radio the listener started follows the same rule;
                    // the one playing stays, and Add to queue and Play next are the listener's own).
                    !c.snoozes.isSnoozed(it) &&
                        !c.library.isDisliked(it.id) && !c.exclusions.blocks(it) && !c.soundProof.blocks(it, com.prism.music.data.soundproof.SoundProofSurface.AUTOPLAY) && com.prism.music.data.ExplicitFilter.plays(explicit, it) &&
                        // The sleep timer's BPM limit: autoplay's and a radio's additions keep to it, so a bedtime queue
                        // doesn't keep handing over songs it would immediately pass over.
                        !c.player.sleepBlocks(it.id) &&
                        // #299: Autoplay's own songs only: a radio the listener started is left as it is.
                        (radio || com.prism.music.data.AutoplayLength.fits(it, behavior.autoplayMaxMinutes))
                },
            )
            val first = r?.let { com.prism.music.data.foryou.RadioTopUp.Page(it.songs, it.continuation) }
            val signals = if (tune.neutral) com.prism.music.data.foryou.RadioSignals()
                else withContext(Dispatchers.IO) { c.discover.radioSignals(mine + r?.songs.orEmpty(), tune) }
            val askPage: suspend (String, String?) -> com.prism.music.data.foryou.RadioTopUp.Page? = { from, token ->
                askRadio(from, token)?.let { com.prism.music.data.foryou.RadioTopUp.Page(it.songs, it.continuation) }
            }
            val answer = com.prism.music.data.foryou.RadioTopUp.next(
                first, seed, c.queue.autoplayContinuation, mine, radio, rules, tune, signals, seed.hashCode().toLong() + player.mediaItemCount,
                noRepeats = if (!noRepeats) null else com.prism.music.data.foryou.RadioTopUp.NoRepeats(
                    heard = session::has,
                    otherSeeds = com.prism.music.data.foryou.RadioTopUp.otherSeeds(session.oldestFirst(), player.currentMediaItem?.toSong()),
                    ask = askPage.takeIf { wantYouTube },
                    ownRadio = { ownRadio().map { it.song } },
                    // The queue's songs behind the one playing, and the session's; what's still to come would only repeat sooner.
                    again = {
                        val ahead = (player.currentMediaItemIndex until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }.toSet()
                        ((0 until player.currentMediaItemIndex).mapNotNull { player.getMediaItemAt(it).toSong() } + session.oldestFirst())
                            .filter { it.id !in ahead && (!offline || c.availableOffline(it.id)) && !it.isLive && !it.isEpisode }
                    },
                    heardAt = session::heardAt,
                ),
                // #461: "Your music in the mix: A little" (only with "When the queue ends" on Both).
                littleOwn = mode == com.prism.music.data.prefs.AutoplaySource.MIXED && behavior.ownInMix == com.prism.music.data.prefs.OwnInMix.LITTLE,
            )
            // Replaced or switched off while it looked further. (Its asks swallow a cancellation, so that's checked too.)
            if (!isActive || c.queue.source.value !== src || (!c.settings.current.autoplay && !radio)) return@launch
            c.queue.autoplayContinuation = answer.continuation
            if (answer.seed != seed) c.queue.reseed(src, answer.seed)
            android.util.Log.i("PrismRadio", "autoplay after ${answer.seed}: ${mine.size} of yours, ${r?.songs?.size ?: 0} from YouTube, adding ${answer.add.size} ($mode${if (offline) ", offline" else ""}${if (noRepeats) ", no repeats" else ""}${if (answer.cameRound) ", coming round" else ""})")
            if (answer.add.isNotEmpty()) {
                if (c.queue.autoplayStart.value < 0) c.queue.autoplayStart.value = player.mediaItemCount
                player.addMediaItems(answer.add.map { it.toMediaItem() })
                fb.served(answer.add.map { it.id })
                if (answer.cameRound) c.player.reportError(tr(R.string.no_repeats_ran_out))
                // A Radio button's notice (1.8.8): the radio has really started.
                else if (c.player.radioNotice.take(src, answer.add.size)) c.player.reportError(tr(R.string.radio_started))
            }
        }
        autoplayJob = job
        // Loading until the songs are in, or it's known none are coming (a song that wouldn't play waits on this). A job
        // dropped for a new queue may end long after the new queue's own started (it's in a network request): that isn't this.
        job.invokeOnCompletion {
            if (autoplayJob === job) {
                autoplayJob = null
                c.queue.autoplayLoading = false
            }
        }
    }

    /** Autoplay's look for more songs, while it's out, and the queue it's for. */
    @Volatile private var autoplayJob: kotlinx.coroutines.Job? = null
    private var autoplayFor: QueueSource? = null

    /** The queue is being replaced: what's being found for this one won't join the next, or hold back the next's own. */
    fun dropAutoplay() {
        val job = autoplayJob
        autoplayJob = null
        job?.cancel()
        c.queue.autoplayLoading = false
    }

    /** Switching Autoplay off takes its suggestions back out of the queue; on, fetches them. */
    private fun onAutoplayChanged(enabled: Boolean) {
        if (enabled) { maybeAutoplay(); return }
        if (c.queue.source.value.isSongRadio) return
        val start = c.queue.autoplayStart.value
        if (start >= 0 && start < player.mediaItemCount) {
            val from = maxOf(start, player.currentMediaItemIndex + 1)
            if (from < player.mediaItemCount) player.removeMediaItems(from, player.mediaItemCount)
        }
        c.queue.autoplayStart.value = -1
        c.queue.autoplayContinuation = null
    }

    /**
     * The song's music video id. Null with [lookupFailed] = true means YouTube
     * couldn't be reached (worth trying again); otherwise there simply isn't one.
     */
    suspend fun videoIdFor(song: Song): VideoLookup {
        // An episode from a feed has a picture only when its feed publishes a video file for it (I307b): its video is
        // that file, kept under the episode's own id.
        if (song.isRss) return VideoLookup(song.id.takeIf { c.hasRssVideo(song) })
        // An episode is a YouTube video already: its video is itself.
        if (song.isVideo || song.isEpisode) return VideoLookup(song.id)
        // A file on the phone has no music video, and neither has the listener's own upload (#101: the lookup found the
        // official recording's video for it by title).
        if (song.isLocal || song.isUpload) return VideoLookup(null)
        // A saved video plays offline, so it's known without asking YouTube.
        c.downloads.downloadedVideoId(song.id)?.let { return VideoLookup(it) }
        c.queue.counterparts[song.id]?.let { return VideoLookup(it) }
        if (song.id in c.queue.noVideo) return VideoLookup(null)
        val found = runCatching { withContext(Dispatchers.IO) { c.ytm.findMusicVideo(song) } }
        found.getOrNull()?.let { c.queue.counterparts[song.id] = it; return VideoLookup(it) }
        found.exceptionOrNull()?.let { android.util.Log.w("PrismVideo", "video lookup for ${song.id} failed: $it") }
        if (found.isSuccess) c.queue.noVideo.add(song.id)
        return VideoLookup(null, lookupFailed = found.isFailure)
    }

    /**
     * Gets a song's video ready before it's asked for: the video's streams are
     * resolved (the slow part of switching), and on Wi-Fi the lyric/position
     * offset is measured, so the video button switches straight away.
     */
    fun prefetchVideo(song: Song, videoId: String) {
        // A feed's video file is a plain link: there are no streams to resolve ahead.
        if (song.isLocal || song.isRss || videoId in prefetched) return
        // Data saver on mobile data pauses this prefetch (the video is still resolved when it's actually asked for).
        if (c.dataSaving()) return
        // Nobody taps Video on a screen that isn't showing, unless videos are what they watch.
        val watches = videoWanted || c.videoSync.watchesVideos()
        if (!watches && !c.visible.value) return
        prefetched += videoId
        scope.launch(Dispatchers.IO) {
            // Not alongside the song's own start: it was one of the resolves slowing that down.
            c.waitForPlaying(null)
            runCatching { c.streams.resolve(videoId, withVideo = true) }.onFailure { prefetched -= videoId }
            val metered = c.network.isOfflineMode() || (getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered == true)
            if (!watches || metered || videoId == song.id || c.videoSync.cached(song.id, videoId) != null) return@launch
            // Measured once the song is under way: a long video ("Alright" runs three minutes past its song) means
            // minutes of audio to fetch and analyse, which slowed the song's own start when it ran at once.
            withContext(Dispatchers.Main) { untilUnderWay(song.id) }
            // #845: and only while someone can see the player (a tap on Video needs it then); the player coming up
            // asks again ([sightWatch]). With the player closed and the screen off, one ran for nearly five minutes.
            if (!c.playerInSight()) { prefetched -= videoId; return@launch }
            // Stopped part-way when the player goes out of sight; asked again when it's back. Anything short of a kept
            // answer (stopped, a network failure) leaves it to be asked again, whether the player is in sight now or not.
            runCatching { c.videoSync.lagMs(song.id, videoId) { c.playerInSight() } }
            if (!c.videoSync.settled(song.id, videoId)) prefetched -= videoId
        }
    }

    /**
     * #845: the player coming into sight (the screen on and the full player up), what waited for it starts: the loops of
     * the songs ahead and the playing song's music-video sync measure.
     */
    private fun sightWatch() {
        scope.launch {
            kotlinx.coroutines.flow.combine(c.visible, c.playerShown) { v, p -> v && p }.distinctUntilChanged().drop(1).collect { inSight ->
                if (!inSight || !::player.isInitialized) return@collect
                c.canvasAhead.ahead(upcoming(com.prism.music.data.canvas.CanvasAhead.AHEAD).mapNotNull { if (it.videoModeId == null) it.toSong() else null })
                val song = player.currentMediaItem?.takeIf { it.videoModeId == null }?.toSong() ?: return@collect
                c.queue.counterparts[song.id]?.let { prefetchVideo(song, it) }
            }
        }
    }

    /** Returns once [songId] has played [afterMs] (~10 s; or something else is playing: it was lined up as the next song). */
    private suspend fun untilUnderWay(songId: String, afterMs: Long = 10_000) {
        delay(minOf(3_000, afterMs))
        repeat(60) {
            if (player.currentMediaItem?.mediaId != songId || (player.isPlaying && player.currentPosition > afterMs)) return
            delay(1_000)
        }
    }

    /** The next [n] songs in the order they'll play (shuffled or not). */
    private fun upcoming(n: Int): List<MediaItem> {
        val tl = player.currentTimeline
        val out = ArrayList<MediaItem>(n)
        // An empty queue has no next song (an empty timeline still answers index + 1).
        if (tl.isEmpty) return out
        var i = player.currentMediaItemIndex
        while (out.size < n) {
            i = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
            if (i == C.INDEX_UNSET || i >= tl.windowCount) break
            out += player.getMediaItemAt(i)
        }
        return out
    }

    /** The queued songs' scans and loudness figures, under way (a newer queue replaces it). */
    private var scanJob: kotlinx.coroutines.Job? = null
    internal val isScanScheduled: Boolean get() = scanJob?.isActive == true
    /** Whole queued songs being loaded ahead (Settings → Load ahead; a newer queue replaces it). */
    private var preloadJob: kotlinx.coroutines.Job? = null
    /** Getting the next song ready; a newer next song ends it, so songs skipped past aren't looked up. */
    private var nextJob: kotlinx.coroutines.Job? = null

    /**
     * Resolves the next song's stream while this one plays (the slow part of starting a song), so
     * skipping ahead or moving on starts straight away. Downloaded songs don't need it.
     */
    private fun prefetchNext() {
        nextJob?.cancel()
        player.currentMediaItem?.mediaId?.let(c::stopSavingAhead)
        // The playing form's own scan is queued even when nothing follows it, unless a running scan job is already
        // handling the transition onto the last song (#845: don't cancel its own scan-from-player handoff).
        if (player.nextMediaItemIndex != C.INDEX_UNSET || scanJob?.isActive != true) {
            scanAhead(player.currentMediaItem, *upcoming(QUEUE_AHEAD).toTypedArray())
        }
        // 1.8.6 Canvas: the next two songs' loops, on Wi-Fi, once this one has played a few seconds (a newer queue cancels).
        // (One lined up as its video shows the video, not a canvas.)
        c.canvasAhead.ahead(upcoming(com.prism.music.data.canvas.CanvasAhead.AHEAD).mapNotNull { if (it.videoModeId == null) it.toSong() else null })
        val i = player.nextMediaItemIndex
        if (i == C.INDEX_UNSET) return
        songForNextVideo(player.getMediaItemAt(i))
        val next = player.getMediaItemAt(i).mediaId.takeIf { it.isNotBlank() } ?: return
        warmedNext = next
        // #845: the next song is the player's own to fetch now: not saved beside it for a scan any more.
        c.stopSavingAhead(next)
        // Settings → Load ahead: the next song or three loaded whole, once this one is under way.
        val preload = com.prism.music.data.prefs.effectivePreload(c.settings.current.preload, c.dataSaving())
        preloadJob?.cancel()
        if (preload.songs > 0) {
            val playing = player.currentMediaItem?.mediaId
            val ids = upcoming(preload.songs).map { it.mediaId }.filter { it.isNotBlank() && !c.downloads.isDownloaded(it) }
            preloadJob = scope.launch {
                if (playing != null) untilUnderWay(playing, UNDER_WAY_MS)
                for (id in ids) {
                    if (c.dataSaving()) break
                    c.waitForPlaying(id)
                    withContext(Dispatchers.IO) { c.warmUp(id, whole = true, cellular = c.settings.current.preloadCellular, waited = true) }
                }
            }
        }
        // Settings → Downloads → Download songs ahead: the next few in the queue saved for offline too.
        downloadUpcoming()
        if (next.startsWith(Song.LOCAL_PREFIX) || next.startsWith(Song.RSS_PREFIX)) return
        // Its "Most replayed" curve (for the best part), ready before it plays, and the one after's (a double skip).
        val coming = listOfNotNull(player.getMediaItemAt(i).toSong(), upcoming(2).getOrNull(1)?.toSong())
        scope.launch { coming.forEach { s -> c.bestParts.prefetch(s) } }
        if (c.downloads.isDownloaded(next)) { armNextVideo(); return }
        // The song after it is resolved too (no audio fetched): skipping twice used to land on one that wasn't, which
        // took ~2 s to start. Each song is resolved once either way, only earlier.
        val afterNext = upcoming(2).getOrNull(1)?.mediaId
            ?.takeIf { it.isNotBlank() && !it.startsWith(Song.LOCAL_PREFIX) && !it.startsWith(Song.RSS_PREFIX) && !c.downloads.isDownloaded(it) }
        nextJob = scope.launch(Dispatchers.IO) {
            c.waitForPlaying(next)
            c.warmUp(next, cellular = c.settings.current.preloadCellular, waited = true)
            ensureActive()
            // A song whole on the phone plays from there: no link is looked up for it (#845).
            if (!c.dataSaving()) afterNext?.takeIf { !c.availableOffline(it) }?.let { c.streams.prefetch(it) }
            // A live stream coming up is lined up as one, so it starts without a failed attempt first.
            if (!c.availableOffline(next) && runCatching { c.streams.isLive(next) }.getOrDefault(false)) withContext(Dispatchers.Main) {
                val at = (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == next && it != player.currentMediaItemIndex }
                val song = at?.let { player.getMediaItemAt(it).toSong() }
                if (at != null && song != null && !song.isLive) {
                    player.replaceKeepingOrder(at, song.copy(isLive = true).toMediaItem(player.getMediaItemAt(at).videoModeId?.let { song.id }))
                }
            }
        }
        armNextVideo()
    }

    /**
     * Settings → Downloads → Download songs ahead: the songs after the one playing are kept downloaded too
     * ([com.prism.music.data.prefs.AppSettings.downloadQueueAhead], 1 to 5; 0 is off). They start once the playing song
     * is under way, with a short gap between them, so the stream being opened is never held up. Live streams and
     * episodes have no download, and one already here or queued is left as it is.
     */
    private fun downloadUpcoming() {
        val ahead = c.settings.current.downloadQueueAhead
        if (ahead <= 0) return
        // Data saver on mobile data pauses the queue's downloads ahead (a prefetch).
        if (c.dataSaving()) return
        aheadDownloadJob?.cancel()
        aheadDownloadJob = scope.launch {
            val playing = player.currentMediaItem?.mediaId ?: return@launch
            untilUnderWay(playing, DOWNLOAD_AHEAD_MS)
            if (player.currentMediaItem?.mediaId != playing) return@launch
            val n = c.settings.current.downloadQueueAhead.coerceIn(0, 5)
            if (n <= 0) return@launch
            upcoming(n).forEachIndexed { index, item ->
                if (player.currentMediaItem?.mediaId != playing) return@launch
                val song = item.toSong() ?: return@forEachIndexed
                if (song.isLive || song.isEpisode || song.isLocal || song.isRss) return@forEachIndexed
                c.downloads.download(song, priority = com.prism.music.download.DownloadPriority.ahead(index))
                delay(DOWNLOAD_AHEAD_GAP_MS)
            }
        }
    }

    /** Music videos whose song is being looked up for [songForNextVideo]. */
    private val findingSongs = HashSet<String>()

    private fun shouldSwapVideo(at: Int, item: MediaItem): Boolean {
        if (item.videoModeId != null) return false
        if (c.player.songsEverywhere()) return true
        // A radio or mix's videos too, with just "Songs, not videos" on (#138): YouTube stopped pairing them with their songs
        // when the queue is made (2026-10), so a Discovery Mix came through as videos. Each is matched as it comes up next.
        if (!c.settings.current.radioSongsOnly) return false
        val auto = c.queue.autoplayStart.value
        return c.queue.source.value.kind == QueueKind.RADIO || (auto in 0..at)
    }

    /** Whether [video], the current item, may swap for [found] now (every rule re-checked after any wait, [CurrentSwap]). */
    private fun currentSwapOk(video: Song, found: Song): Boolean {
        val now = player.currentMediaItem ?: return false
        if (now.mediaId != video.id || now.videoModeId != null) return false
        if (c.plays.picked(video.id)) return false
        return CurrentSwap.allowed(
            applies = shouldSwapVideo(player.currentMediaItemIndex, now),
            together = togetherNow(), mixing = mixing(),
            positionMs = player.currentPosition, online = c.network.isOnline(),
            videoOffline = c.availableOffline(video.id), songOffline = c.availableOffline(found.id),
        )
    }

    /** Swaps the current music video for its song when [currentSwapOk]; its stream is warmed first so the swap doesn't stall. */
    private suspend fun swapCurrentFor(video: Song, found: Song) {
        if (!currentSwapOk(video, found)) return
        if (!c.availableOffline(found.id)) {
            val warm = scope.launch(Dispatchers.IO) { c.warmUp(found.id, cellular = c.settings.current.preloadCellular) }
            // On a background thread: the wait is real time whatever the main loop is doing.
            withContext(Dispatchers.Default) { kotlinx.coroutines.withTimeoutOrNull(CURRENT_WARM_MAX_MS) { warm.join() } }
            if (!currentSwapOk(video, found)) return
        }
        val wasIdle = player.playbackState == Player.STATE_IDLE
        swapForSong(player.currentMediaItemIndex, found)
        // The swap can drop a playing player to idle; one that was stopped (a sleep timer, a stop) stays so.
        if (!wasIdle && player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    /**
     * I320 (#588): a music video that became the current item before [songForNextVideo] could swap it (a fast skip,
     * a jump in the queue, "Plays it now, keeps your queue", or a timed-out playlist lookup) still swaps for its
     * studio song while "Songs, not videos" applies, and falls back to the song's cover when no studio song exists.
     * One lookup per video: one already running for [songForNextVideo] finishes the job itself.
     */
    private fun songForCurrentVideo(video: Song) {
        if (!findingSongs.add(video.id)) return
        scope.launch {
            try {
                val found = c.player.songFor(video)
                if (found == null) { songCoverForVideo(video, songKnownMissing = true); return@launch }
                swapCurrentFor(video, found)
            } finally {
                findingSongs.remove(video.id)
            }
        }
    }

    /**
     * "Songs, not videos" everywhere (#80): a music video coming up next (a liked video, an album or playlist's video
     * track) is swapped for its song before it plays, the song's title, album and cover with it; the video stays the
     * Video button's. One lined up as its video on purpose (Keep playing videos) is left alone, and so is one with no
     * song. Offline, a downloaded video keeps its own sound unless its song is on the phone too. (The replaced item
     * changes the timeline, so [prefetchNext] then gets the song ready.)
     */
    private fun songForNextVideo(item: MediaItem) {
        val nextAt = (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == item.mediaId } ?: -1
        if (!shouldSwapVideo(nextAt, item)) return
        val video = item.toSong()?.takeIf { it.isVideo && !it.isLive && !it.isEpisode && !it.isLocal } ?: return
        // A version the listener picked for the video plays in its place, and shows as that one already (#328, 1.8.7 §3.2).
        if (c.plays.picked(video.id)) return
        if (!findingSongs.add(video.id)) return
        scope.launch {
            try {
                fun queued() = (0 until player.mediaItemCount).firstOrNull {
                    it != player.currentMediaItemIndex && player.getMediaItemAt(it).let { m -> m.mediaId == video.id && m.videoModeId == null }
                }
                val song = c.player.songFor(video) ?: run {
                    // #328: no song of its length, so its own sound plays; its song's cover and album are there from
                    // the start, not seconds after it begins ([songCoverForVideo]). Same address: nothing reloads.
                    val found = coverSongFor(video) ?: return@launch
                    val cover = found.thumbnail?.takeIf { it != video.thumbnail } ?: return@launch
                    val at = queued() ?: return@launch songCoverForVideo(video, songKnownMissing = true)
                    val now = player.getMediaItemAt(at).toSong() ?: return@launch
                    player.replaceKeepingOrder(at, VideoCover.withSong(now, found, cover).toMediaItem())
                    return@launch
                }
                if (!c.network.online.value && !c.availableOffline(song.id)) return@launch
                val at = queued() ?: return@launch swapCurrentFor(video, song)
                swapForSong(at, song)
            } finally {
                findingSongs.remove(video.id)
            }
        }
    }

    /**
     * The video at [at] gives way to [song], which has another id. I147 (#699): one the listener added stays theirs.
     * [QueueState.userQueued] holds ids, so it dropped out of "Next in queue" and took every song added after it along:
     * the next add went in front of them all.
     */
    private fun swapForSong(at: Int, song: Song) {
        val video = player.getMediaItemAt(at).mediaId
        val ahead = upcomingIndices()
        if (at !in ahead || !player.queuedTest(c.queue.userQueued.value, ahead)(at)) {
            player.replaceKeepingOrder(at, song.toMediaItem())
            return
        }
        c.queue.userQueued.value = c.queue.userQueued.value + song.id
        player.replaceKeepingOrder(at, song.toMediaItem().withQueuedMark(true))
        if (!player.addedCopyComing(video)) c.queue.userQueued.value = c.queue.userQueued.value - video
    }

    /** The queue indices still to come, in the order they play. */
    private fun upcomingIndices(): List<Int> {
        val tl = player.currentTimeline
        val out = ArrayList<Int>()
        var i = player.currentMediaItemIndex
        if (i !in 0 until tl.windowCount) return out
        while (out.size < tl.windowCount) {
            i = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
            if (i == C.INDEX_UNSET) break
            out += i
        }
        return out
    }

    /**
     * The listener picked the video (and hasn't gone back to the song since). With "Keep playing videos"
     * on, each new song then plays as its video too.
     */
    var videoWanted = false
        set(v) {
            field = v
            if (v) armNextVideo() else disarmVideos()
        }

    private fun keepVideos() = videoWanted && c.settings.current.videoContinues && c.settings.current.showVideoSwitch

    /** #281: whether [song]'s video can't play now: videos are off on mobile data, and it isn't downloaded. */
    private fun videoOffFor(song: Song) = VideoOnData.stops(VideoOnData.off(c), c.downloads.downloadedVideoId(song.id) != null)

    /**
     * #281: the phone moved onto mobile data, or off it. On it, a video playing carries on as audio, keeping what the
     * listener asked for ([videoWanted]): the next song on Wi-Fi is a video again. The song playing stays as it is when
     * Wi-Fi comes back, as jumping into the video by itself would be a surprise.
     */
    private fun onVideosOffChanged(off: Boolean) {
        if (off) {
            val song = player.currentMediaItem?.takeIf { it.videoModeId != null }?.toSong()
            if (song != null && videoOffFor(song)) scope.launch {
                setVideoMode(false)
                c.player.reportError(tr(R.string.video_stopped_on_mobile_data))
            }
            disarmVideos(::videoOffFor)
        } else armNextVideo()
        c.player.recheckVideo()
    }

    /**
     * A new song started while videos are wanted. The next song is usually lined up as its video
     * already ([armNextVideo]); if it wasn't ready (a quick skip), it switches here. Songs without a
     * video just play as songs, quietly.
     */
    private fun continueVideo() {
        if (!keepVideos()) return
        val item = player.currentMediaItem ?: return
        val song = item.toSong() ?: return
        if (item.videoModeId != null) { watchVideo(song.id); return }
        if (videoOffFor(song)) return
        scope.launch { setVideoMode(true) }
    }

    /** Lines the next song up as its video, so moving on to it is seamless. */
    private fun armNextVideo() {
        if (!keepVideos()) return
        val i = player.nextMediaItemIndex
        if (i == C.INDEX_UNSET) return
        val item = player.getMediaItemAt(i)
        if (item.videoModeId != null) return
        val song = item.toSong() ?: return
        if (videoOffFor(song)) return
        scope.launch {
            val vid = if (song.isLive) song.id else videoIdFor(song).id ?: return@launch
            val at = player.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET } ?: return@launch
            val next = player.getMediaItemAt(at)
            if (!keepVideos() || next.mediaId != song.id || next.videoModeId != null || videoOffFor(song)) return@launch
            val nextSong = next.toSong() ?: return@launch
            if (failedVideos.remove(vid)) c.streams.invalidate(vid)
            player.replaceKeepingOrder(at, nextSong.toMediaItem(if (nextSong.isLive) nextSong.id else vid))
            if (!nextSong.isLive) prefetchVideo(nextSong, vid)
        }
    }

    /** Back to songs: anything lined up as a video (other than what's playing) goes back to audio, if [only] says so. */
    private fun disarmVideos(only: (Song) -> Boolean = { true }) {
        for (i in 0 until player.mediaItemCount) {
            if (i == player.currentMediaItemIndex) continue
            val other = player.getMediaItemAt(i)
            if (other.videoModeId != null) other.toSong()?.takeIf(only)?.let { player.replaceKeepingOrder(i, it.toMediaItem(null)) }
        }
    }

    private val prefetched = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    /** Videos that failed to play; their streams are re-resolved on the next try. */
    private val failedVideos = HashSet<String>()
    /** Videos given one more go after failing past their song's end ([videoTakeOver]): once each this session. */
    private val outroRetried = HashSet<String>()

    /** How often the song was asked for in the video's place: a video still being looked up then stays out ([setVideoMode]). */
    private var videoStops = 0

    /** Synchronously leaves music-video mode for the current song (audio item at its synced position). */
    internal fun exitVideoMode() {
        videoStops++
        val idx = player.currentMediaItemIndex
        val item = player.currentMediaItem ?: return
        val song = item.toSong() ?: return
        val vid = item.videoModeId ?: return
        if (song.isLive) {
            // The picture is already in the stream: same item, video track off, no seeking about.
            swapInPlace(idx, song.toMediaItem(null))
            applyLiveVideo()
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            videoWatchdog?.cancel()
            return
        }
        val known = c.videoSync.cached(song.id, vid)?.let { -it }
        val pos = (player.currentPosition + (known ?: 0L)).coerceAtLeast(0)
        val playWhenReady = player.playWhenReady
        swapInPlace(idx, song.toMediaItem(null))
        player.seekTo(idx, pos)
        player.playWhenReady = playWhenReady
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        videoWatchdog?.cancel()
    }

    /** Swaps the current item between its audio track and its music video. Returns an error message, if any. */
    suspend fun setVideoMode(enabled: Boolean): String? {
        if (!enabled) {
            exitVideoMode()
            return null
        }
        val item = player.currentMediaItem ?: return null
        val song = item.toSong() ?: return null
        if (item.videoModeId != null) return null
        if (videoOffFor(song)) return tr(R.string.videos_are_off_on_mobile_data)
        if (song.isLive) {
            // The picture is already in the stream: same item, video track on, no seeking about.
            swapInPlace(player.currentMediaItemIndex, song.toMediaItem(song.id))
            applyLiveVideo()
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            videoWatchdog?.cancel()
            watchVideo(song.id)
            return null
        }
        val stops = videoStops
        val found = videoIdFor(song)
        // Meanwhile the listener went back to the song, cast it, or moved on.
        if (stops != videoStops || player.currentMediaItem?.mediaId != song.id) return null
        val vid = found.id ?: return if (found.lookupFailed) tr(R.string.couldn_t_reach_youtube_for_the) else tr(R.string.no_music_video_for_this_song)
        // Asked twice meanwhile (the service as the song started, and a screen showing video): the first already
        // swapped it, so the second doesn't load it again.
        if (player.currentMediaItem?.videoModeId != null) return null
        val idx = player.currentMediaItemIndex // now: songs above it may have come or gone during the lookup
        if (failedVideos.remove(vid)) c.streams.invalidate(vid)
        // Videos often have an intro, so the same moment falls at a different time: carry the
        // listener to the matching spot. Uses the measured offset if it's ready (it's prefetched);
        // otherwise switch now and correct the position as soon as it's known.
        val known = c.videoSync.cached(song.id, vid)
        val now = player.currentPosition
        val pos = (now + (known ?: 0L)).coerceAtLeast(0)
        val playWhenReady = player.playWhenReady
        // #845: its view comes with it when the player is up; closed, only its sound is loaded.
        if (c.playerInSight()) expectPicture()
        swapInPlace(idx, song.toMediaItem(vid))
        player.seekTo(idx, pos)
        player.playWhenReady = playWhenReady
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        videoWatchdog?.cancel()
        c.videoSync.noteWatched()
        val switchedAt = android.os.SystemClock.elapsedRealtime()
        if (known == null && vid != song.id && now > 1_500) scope.launch {
            // #845: wanted here only for as long as the video may still be moved by it (below), and only if it's seen.
            val lag = c.videoSync.lagMs(song.id, vid) {
                c.syncWanted() && android.os.SystemClock.elapsedRealtime() - switchedAt < LATE_VIDEO_SEEK_MS
            } ?: return@launch
            val current = player.currentMediaItem
            // Only if the listener is still on this video, and only right after switching: later, it's a jump in
            // the middle of the video (#203: the measure took 14 s and moved it 7.9 s on). The lyrics follow the
            // video by the same measure either way (PlayerConnection's video sync).
            if (kotlin.math.abs(lag) >= 1_000 && current?.mediaId == song.id && current.videoModeId == vid &&
                android.os.SystemClock.elapsedRealtime() - switchedAt < LATE_VIDEO_SEEK_MS
            ) player.seekTo(player.currentPosition + lag)
        }
        return null
    }

    private var videoWatchdog: Job? = null

    /**
     * A music video playing as a song shows its song's album cover, not a frame of the video (Reddit, 2026-10: "Carl
     * Sagan" by Night Moves played with a still from its video), when its song can be found (YouTube's pairing, or a
     * search for the same title by the same artist, once per video). Only the cover changes: the item keeps its address (and
     * its video mode), so Media3 swaps it without a pause, and the video and its sound play on as they were.
     */
    /**
     * A song that came without its album (#312: Speed dial's tiles, and other Home cards, carry only a title and the
     * artist) gets it from YouTube's own queue for it, whose first item is the song with its album: the player's
     * album link, "From the album" and the history row then have it. Same address, so it plays on untouched.
     */
    private fun albumForSong(song: Song) {
        if (!AlbumFill.wanted(song)) return
        // A background lookup: data saver on mobile data leaves it until then.
        if (c.dataSaving()) return
        scope.launch {
            val found = runCatching { withContext(Dispatchers.IO) { c.ytm.next(song.id, "RDAMVM${song.id}").songs.take(3) } }.getOrNull() ?: return@launch
            val now = player.currentMediaItem
            if (now?.mediaId != song.id) return@launch
            val current = now.toSong() ?: return@launch
            val filled = AlbumFill.withAlbum(current, found) ?: return@launch
            swapInPlace(player.currentMediaItemIndex, filled.toMediaItem(now.videoModeId))
            withContext(Dispatchers.IO) { runCatching { c.db.songs().put(filled) } }
        }
    }

    /**
     * #305: the queue's songs that [shows] the cover just picked (or put back) for, made again with it, so the
     * notification, the lock screen and the car show it. Only the cover changes: the same address, so nothing pauses.
     */
    fun refreshCovers(shows: (Song) -> Boolean) {
        for (i in 0 until player.mediaItemCount) {
            val item = player.getMediaItemAt(i)
            val song = item.toSong() ?: continue
            if (shows(song)) swapInPlace(i, song.toMediaItem(item.videoModeId))
        }
    }

    /**
     * The song whose cover and album a music video playing as itself shows: one known already (1.8.7 §3.2), else the
     * same title by the same artist at any length, kept as a cover-only pairing ([com.prism.music.data.meta.PairSource.COVER]).
     */
    private suspend fun coverSongFor(video: Song): Song? =
        c.plays.coverSong(video.id) ?: runCatching { withContext(Dispatchers.IO) { c.ytm.songForVideo(video, anyLength = true) } }.getOrNull()
            ?.also { c.plays.learn(video.id, it, com.prism.music.data.meta.PairSource.COVER) }

    private fun songCoverForVideo(song: Song, songKnownMissing: Boolean = false) {
        if (!song.isVideo || song.isLive || song.isLocal || song.isEpisode || song.isUpload) return
        // A background lookup: data saver on mobile data leaves the video's own frame.
        if (c.dataSaving()) return
        // A version picked to play in its place shows as that one already (#328).
        if (c.plays.picked(song.id)) return
        val item = player.currentMediaItem ?: return
        // A video found as a song's video already shows its song's cover; a video with no song found when it was
        // tapped (PlayerConnection.playQueue waits 4 s for it) is the item itself, shown as its video or, after Song, as its sound.
        if (item.videoModeId != null && item.videoModeId != song.id) return
        scope.launch {
            // Its song if one was found to play, else the same title by the same artist at any length: only for the
            // cover, so it's never kept as the song to play in its place ([coverSongFor]).
            val found = (if (songKnownMissing) null else c.player.songFor(song)) ?: coverSongFor(song)
            android.util.Log.i("PrismVideo", "cover for video ${song.id} \"${song.title}\": song ${found?.id} ${found?.thumbnail}")
            if (found == null) return@launch
            val cover = found.thumbnail?.takeIf { it != song.thumbnail } ?: return@launch
            val idx = player.currentMediaItemIndex
            val now = player.currentMediaItem
            // Still this video; its picture or sound goes on as it is (the same address: same video mode).
            if (now?.mediaId != song.id) return@launch
            val current = now.toSong() ?: return@launch
            swapInPlace(idx, VideoCover.withSong(current, found, cover).toMediaItem(now.videoModeId))
        }
    }

    /**
     * No picture after a fair wait: fall back to the song (the button stays usable). While the video is still loading
     * (a slow TV after a fast skip or a long seek) it waits on, up to [VIDEO_WAIT_MAX_MS]; the song playing on without
     * a picture is the failure.
     */
    private fun watchVideo(songId: String) {
        videoWatchdog?.cancel()
        videoWatchdog = scope.launch {
            var waited = 0L
            while (true) {
                delay(VIDEO_WATCH_STEP_MS)
                waited += VIDEO_WATCH_STEP_MS
                val cur = player.currentMediaItem
                if (cur?.mediaId != songId || cur.videoModeId == null) return@launch
                // Nobody can see it, so its picture is off ([videoUnseen]) and there's none to find: it's looked at again
                // once it can be seen.
                if (videoUnseen) return@launch
                // A picture can only be expected with the screen on and a video view attached (the player's own).
                val canShow = player.surfaceSize.width > 0 && pictures.isSeen && getSystemService(android.os.PowerManager::class.java)?.isInteractive != false
                // (A picture on its way back is loading too, while the sound plays on, #845.)
                val loading = player.playbackState == Player.STATE_BUFFERING || pictures.coming
                when (videoWatchVerdict(player.videoSize.width > 0, loading, waited, canShow)) {
                    VideoWatch.FINE -> return@launch
                    VideoWatch.WAIT -> Unit
                    VideoWatch.UNSEEN -> waited = 0L
                    VideoWatch.GIVE_UP -> { revertVideo(songId); return@launch }
                }
            }
        }
    }

    /**
     * A live stream's HLS variants carry video and audio together, so in audio mode its video track is turned off
     * (nothing to decode, and the player can take a lighter variant); other items leave video on for music videos,
     * except while nobody can see them ([videoUnseen]): then a music video plays on as its sound alone. One decision
     * for both, so neither turns the picture back on while the other wants it off.
     */
    private fun applyLiveVideo() {
        val item = player.currentMediaItem
        // A feed's video file played for its sound (I307b) has its picture turned off the same way.
        val off = videoUnseen || (item != null && item.videoModeId == null && item.toSong()?.let { it.isLive || (it.isRss && c.hasRssVideo(it)) } == true)
        val params = player.trackSelectionParameters
        if ((C.TRACK_TYPE_VIDEO in params.disabledTrackTypes) != off) {
            player.trackSelectionParameters = params.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, off).build()
        }
    }

    /** Switches back to the audio version after a video failure; the video can be tried again. */
    private suspend fun revertVideo(songId: String) {
        videoWatchdog?.cancel()
        val idx = player.currentMediaItemIndex
        val current = player.currentMediaItem ?: return
        // The listener has moved on from the song whose video failed (from PR #240, CodeWormer): this one's left as it is.
        if (current.mediaId != songId) return
        val song = current.toSong() ?: return
        if (song.isLive) {
            swapInPlace(idx, song.toMediaItem(null))
            applyLiveVideo()
            if (player.playbackState == Player.STATE_IDLE) { val wasPlaying = player.playWhenReady; player.prepare(); if (wasPlaying) player.play() }
            c.player.onVideoFailed(songId)
            c.player.reportError(tr(R.string.the_live_video_didn_t_load))
            return
        }
        val lag = current.videoModeId?.takeIf { it != song.id }?.let { c.videoSync.cached(song.id, it) } ?: 0L
        val videoPos = player.currentPosition
        // Ko-fi (Android TV): a video that failed past its song's end (its outro) went back to a song that was already
        // over, and so on to the next song before the video had ended. It gets one more go where it was (once).
        val vid = current.videoModeId
        val failed = player.playerError != null
        val takeOver = videoTakeOver(videoPos, lag, song.durationSec * 1000L, triedAgain = !failed || vid == null || vid in outroRetried)
        if (takeOver == VideoTakeOver.VideoAgain && vid != null) {
            outroRetried += vid
            AudioDiagnostics.log("video", "video $vid for $songId failed at $videoPos ms, past its song's end (${song.durationSec} s): one more go, not on to the next song")
            c.streams.invalidate(vid)
            val wasPlaying = player.playWhenReady
            player.prepare()
            player.seekTo(idx, videoPos)
            if (wasPlaying) player.play()
            return
        }
        current.videoModeId?.let { failedVideos += it; prefetched -= it }
        android.util.Log.w("PrismVideo", "video ${current.videoModeId} for $songId didn't load (${player.playerError?.errorCodeName ?: "no picture in time"}); back to the song")
        val pos = (takeOver as? VideoTakeOver.Song)?.atMs ?: (videoPos - lag).coerceAtLeast(0)
        // Paused, the song comes back paused (C27).
        val wasPlaying = player.playWhenReady
        swapInPlace(idx, song.toMediaItem(null))
        player.seekTo(idx, pos)
        player.prepare()
        if (wasPlaying) player.play()
        c.player.onVideoFailed(songId)
        c.player.reportError(tr(R.string.the_music_video_didn_t_load))
    }

    /** Whether the song being heard was Prism's or YouTube's suggestion (radio, autoplay, a mix, Smart Shuffle). */
    private var trackedRecommended = false

    /** How long the song being tracked has been heard so far (what [flushPlayTime] would count now). */
    private fun heardMs(): Long = accumulatedMs + (if (playStartedAt > 0) SystemClock.elapsedRealtime() - playStartedAt else 0L)

    /** I335: the last transition was this service passing over an AI-labelled song (so the next song is checked too). */
    private var aiSkipped = false

    /** Nothing is being heard as a play: a song passed over at once ([onMediaItemTransition]) isn't tracked. */
    private fun untrack() {
        trackedSong = null
        trackedRecommended = false
    }

    private fun flushPlayTime(skipped: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (playStartedAt > 0) accumulatedMs += now - playStartedAt
        playStartedAt = if (::player.isInitialized && player.isPlaying) now else 0
        val song = trackedSong
        val source = trackedSource
        val excluded = trackedExcluded
        val ms = accumulatedMs
        accumulatedMs = 0
        // History paused (#296): a private stretch, as Spotify's private session: no scrobbles, nothing learned from it.
        val paused = com.prism.music.data.HistoryPause.paused(c.settings.current.behavior)
        // Last.fm counts every stretch heard (#133); it scrobbles once the play is long enough.
        if (song != null && ms > 0 && !paused) c.lastFm.heard(song, ms)
        // What the listener made of a suggestion (1.7.9): skipped within its first moments, it's left out of them for a while;
        // heard through, it's welcome. Under ten seconds a play isn't kept at all, so this is the only trace of a quick skip.
        if (song != null && trackedRecommended && !song.isEpisode && !song.isLive && !paused) {
            val length = song.durationSec * 1000L
            when {
                skipped && ms < minOf(30_000L, if (length > 0) length * 3 / 10 else 30_000L) -> c.recFeedback.skipped(song.id, song.primaryArtist)
                length > 0 && ms >= length * 7 / 10 -> c.recFeedback.heard(song.id, song.primaryArtist)
            }
        }
        // While the sleep timer runs, what's skipped (in its first half) isn't for sleep and what's heard through a little
        // is: the sleep score learns the listener's own taste from it (only for songs it has analysed).
        // A song the timer's own limit passed over isn't the listener's skip.
        if (song != null && !song.isEpisode && !song.isLive && !paused && c.player.sleepActive && c.analysis.has(song.id) && !c.player.sleepBlocks(song.id)) {
            val length = song.durationSec * 1000L
            when {
                skipped && (length <= 0 || ms < length / 2) -> c.analysis.noteSleepListen(song.id, skipped = true)
                length > 0 && ms >= length * 8 / 10 -> c.analysis.noteSleepListen(song.id, skipped = false)
            }
        }
        // Replay, smart downloads and search taste are about music: episodes aren't counted. Long enough to be a play
        // (#263: ten seconds unless the listener picked otherwise), and not while history is paused (#296).
        if (song != null && com.prism.music.data.HistoryPause.keepsPlay(c.settings.current.behavior, ms, song.isEpisode)) {
            scope.launch(Dispatchers.IO) {
                val event = PlayEventEntity(songId = song.id, timestamp = System.currentTimeMillis(), playedMs = ms, source = source, excluded = excluded)
                c.db.plays().insert(event)
                // Phone/desktop sync: the play goes to the other devices too (one item per play, songId@time).
                com.prism.music.sync.PhoneSync.current?.let { sync -> runCatching { sync.recordPlay(event, c.db.songs().get(song.id)) } }
                c.milestones.afterPlay()
            }
            // Auto snooze (the snoozed tracks' list): the same plays add up, and enough of them snooze the track.
            c.snoozes.countPlay(song)
        }
    }

    /**
     * Sing on (or set to get songs ready while it's off): the playing song's vocals first, then the next song's, so
     * it's ready when it starts.
     */
    private fun singAhead() {
        if (!c.sing.onNow && !c.settings.current.singAlwaysReady) return
        val songs = listOfNotNull(player.currentMediaItem, *upcoming(1).toTypedArray()).filter { it.videoModeId == null }.mapNotNull { it.toSong() }
        // Where the playing song is: Sing switched on part way through starts there (1.8.x).
        c.sing.prepare(songs, player.currentPosition)
    }

    /** What a play of [item] is counted as (play_events.source): the kind of queue it's in. */
    private fun sourceOf(item: MediaItem): String = when {
        c.sing.onNow -> "sing"
        c.dj.onNow -> "dj"
        item.mediaId in c.queue.smartPicks.value -> "smart"
        else -> c.queue.source.value.kind.name.lowercase()
    }

    // ------------------------------------------------------------------ Smart Shuffle

    private var smartJob: kotlinx.coroutines.Job? = null
    /** Recommendations ready to slip in (from radios of the queue's own songs). */
    private val smartPool = ArrayDeque<Song>()
    private var smartPoolFor: QueueSource? = null

    /**
     * Smart Shuffle: a recommendation after every three or four of the queue's own songs, in the shuffled order (each
     * goes in at the queue index after one of the songs coming up, which [HistoryShuffleOrder] keeps beside it). Only
     * the next dozen songs are looked at, so it keeps step as the queue plays; Smart Shuffle off takes the ones not
     * played yet back out.
     */
    private fun smartAhead() {
        smartJob?.cancel()
        if (!c.queue.smartShuffle.value || !player.shuffleModeEnabled || !c.queue.smartAllowed()) return
        // A queue still being filled (a shuffled start, a long list) has only its first few songs yet: its picks go in
        // once the rest is there ([afterQueueFilled]), not at the wrong place in a queue that's still arriving.
        if (c.queue.filling) return
        smartJob = scope.launch {
            val picks = c.queue.smartPicks.value
            val tl = player.currentTimeline
            var i = player.currentMediaItemIndex
            if (i == C.INDEX_UNSET) return@launch
            // Own songs since the last pick, counting the one playing.
            var run = if (player.getMediaItemAt(i).mediaId in picks) 0 else 1
            val anchors = ArrayList<Int>()
            // I147: the songs the listener added aren't the list's: no pick among them (it cut "Next in queue" in two).
            val mine = player.queuedTest(c.queue.userQueued.value, upcomingIndices())
            var seen = 0
            while (seen < SMART_LOOK_AHEAD && anchors.size < 2) {
                val next = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, true)
                if (next == C.INDEX_UNSET) break
                seen++
                if (player.getMediaItemAt(next).mediaId in picks) { run = 0; i = next; continue }
                if (mine(next)) { i = next; continue }
                run++
                // Three or four own songs between picks, alternately.
                val gap = 3 + (picks.size + anchors.size) % 2
                val after = tl.getNextWindowIndex(next, Player.REPEAT_MODE_OFF, true)
                if (run >= gap && (after == C.INDEX_UNSET || player.getMediaItemAt(after).mediaId !in picks)) { anchors += next; run = 0 }
                i = next
            }
            if (anchors.isEmpty()) return@launch
            val src = c.queue.source.value
            if (smartPoolFor !== src) { smartPool.clear(); smartPoolFor = src }
            if (smartPool.size < anchors.size) fillSmartPool()
            ensureActive() // called off during it (another song, another order): the anchors are another queue's by now
            // Highest index first, so the other anchors' indices stay put.
            for (a in anchors.sortedDescending()) {
                if (!c.queue.smartShuffle.value || c.queue.source.value !== src) return@launch
                val pickAt = smartPool.indexOfFirst { !c.snoozes.isSnoozed(it) }
                if (pickAt < 0) break
                val song = smartPool.removeAt(pickAt)
                val at = a + 1
                if (c.queue.autoplayStart.value >= at) c.queue.autoplayStart.value += 1
                c.queue.smartPicks.value = c.queue.smartPicks.value + song.id
                player.addMediaItem(at, song.toMediaItem())
            }
        }
    }

    /** More recommendations: radios from a few of the queue's own songs, less what's queued, disliked or excluded. */
    private suspend fun fillSmartPool() {
        val inQueue = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }.toSet()
        // Two at random, one at a time: reading every song of a long queue for them took the main thread a while.
        val own = (0 until player.mediaItemCount).shuffled().asSequence().map(player::getMediaItemAt)
            .filter { it.mediaId !in c.queue.smartPicks.value }.mapNotNull { it.toSong() }.filter { !it.isLocal && !it.isEpisode && !it.isLive }.take(2).toList()
        if (own.isEmpty()) return
        val recent = c.library.recent.value.take(50).map { it.id }.toSet()
        // Offline, YouTube's radios have nowhere to go: Smart Shuffle's picks come from the phone, as Autoplay's do
        // (#55), rather than a few requests that can only time out.
        if (!c.network.isOnline() || c.offlineFirst()) {
            val phone = runCatching { withContext(Dispatchers.IO) { c.yourMusic.offlinePicks() } }.getOrDefault(emptyList())
            val picks = phone.filter { s ->
                s.id !in inQueue && !c.snoozes.isSnoozed(s) && !s.isVideo && !s.isLive && !c.library.isDisliked(s.id) &&
                    !c.exclusions.blocks(s) && !c.soundProof.blocks(s, com.prism.music.data.soundproof.SoundProofSurface.AUTOPLAY) && !c.player.sleepBlocks(s.id) &&
                    smartPool.none { it.id == s.id } && c.availableOfflineOrUnknown(s.id)
            }.shuffled().take(12)
            if (picks.isNotEmpty()) {
                smartPool += picks
                return
            }
            if (c.offlineFirst() || c.network.isOfflineMode()) return
        }
        for (seed in own) {
            val r = runCatching { withContext(Dispatchers.IO) { c.radio(seed.id, "RDAMVM${seed.id}") } }.getOrNull() ?: continue
            r.songs.filter { s ->
                s.id !in inQueue && !c.snoozes.isSnoozed(s) && s.id !in recent && !s.isVideo && !s.isLive && !c.library.isDisliked(s.id) && !c.exclusions.blocks(s) && !c.soundProof.blocks(s, com.prism.music.data.soundproof.SoundProofSurface.AUTOPLAY) &&
                    !c.player.sleepBlocks(s.id) &&
                    smartPool.none { it.id == s.id } && !c.recFeedback.turnedDown(s.id, known = false) &&
                    // One offered in the last day or two (and not taken up) waits its turn.
                    (c.recFeedback.servedDaysAgo(s.id) ?: 99) > 1
            }.shuffled().take(6).forEach { smartPool += it }
        c.recFeedback.served(smartPool.map { it.id })
        }
    }

    /** Smart Shuffle off: its picks still to come leave the queue (the one playing stays). */
    private fun dropSmartPicks() {
        smartJob?.cancel()
        val picks = c.queue.smartPicks.value
        if (picks.isEmpty()) return
        val cur = player.currentMediaItemIndex
        for (i in player.mediaItemCount - 1 downTo 0) {
            if (i == cur || player.getMediaItemAt(i).mediaId !in picks) continue
            player.removeMediaItem(i)
            if (c.queue.autoplayStart.value > i) c.queue.autoplayStart.value -= 1
        }
        c.queue.smartPicks.value = player.currentMediaItem?.mediaId?.takeIf { it in picks }?.let { setOf(it) } ?: emptySet()
    }

    // ------------------------------------------------------------------ DJ mode

    private var djJob: kotlinx.coroutines.Job? = null
    private var djSoon: kotlinx.coroutines.Job? = null
    /** DJ mode is moving songs itself (the timeline changes that causes aren't new songs). */
    private var djMoving = false

    /**
     * DJ mode: the songs ahead get a quick scan each (key, tempo, loudness from three stretches of the song,
     * [MixTempo.quickScan]), a few at once, the next ones first, and are put in DJ order ([resequence]) as the scans come
     * in. A song not on the phone is fetched (only the stretches) on Wi-Fi, or on mobile data when "Measure songs on
     * mobile data" is on; the queue says when songs are waiting for Wi-Fi, and offers mobile data.
     */
    private fun djAhead() {
        djJob?.cancel()
        if (!c.dj.onNow) return
        if (player.shuffleModeEnabled) player.shuffleModeEnabled = false
        djJob = scope.launch {
            val s = c.settings.current
            // Data saver on mobile data pauses fetching songs to quick-scan; phone files and cached songs still scan.
            val network = !c.network.isOfflineMode() && !c.dataSaving() && (c.dj.dataAllowed || s.mix.tempoOnCellular || !c.network.isMeteredNow())
            resequence()
            val cur = player.currentMediaItemIndex
            // The songs after the playing one, in queue order (the next ones matter first); the playing one last.
            val ahead = (cur + 1 until minOf(player.mediaItemCount, cur + 2 + DJ_WINDOW))
                .map { player.getMediaItemAt(it) }.filter { djTrack(it) != null }.map { it.mediaId }
            val ids = (ahead + listOfNotNull(player.currentMediaItem?.takeIf { djTrack(it) != null }?.mediaId)).distinct()
            var looked = 0; var keyed = 0; var needNetwork = 0
            fun publish() = c.dj.setProgress(DjProgress(looked, ids.size, keyed, needNetwork))
            for (id in ids) if (c.mixTempo.keyed(id)) { looked++; keyed++ }
            publish()
            val started = SystemClock.elapsedRealtime()
            kotlinx.coroutines.coroutineScope {
                for (id in ids.filter { !c.mixTempo.keyed(it) }) launch {
                    val r = c.mixTempo.quickScan(id, network)
                    looked++
                    when (r) {
                        MixTempo.QuickResult.KEYED -> keyed++
                        MixTempo.QuickResult.NEEDS_NETWORK -> needNetwork++
                        MixTempo.QuickResult.FAILED -> {}
                    }
                    publish()
                    c.dj.bump()
                    if (r == MixTempo.QuickResult.KEYED) resequenceSoon()
                }
            }
            android.util.Log.i("PrismDj", "looked at ${ids.size} songs in ${SystemClock.elapsedRealtime() - started} ms: $keyed keyed, $needNetwork waiting for Wi-Fi")
        }
    }

    /** A queue item as DJ mode sees it (null for what it leaves where it is: live streams, podcasts, videos). */
    private fun djTrack(item: MediaItem, id: String = item.mediaId): DjTrack? {
        val song = item.toSong() ?: return null
        if (song.isLive || song.isEpisode || item.videoModeId != null) return null
        return DjTrack(id, c.mixTempo.key(song.id), c.mixTempo.djBpm(song.id), c.mixTempo.djLoudness(song.id), song.artists.firstOrNull()?.name)
    }

    /**
     * Puts the songs ahead in DJ order: the playing song and the next stay (the next is already being got ready, and
     * may be blending in), as do songs the listener queued themselves; up to [DJ_WINDOW] after those are ordered to
     * follow on from the next song. Songs not scanned yet keep their places after the scanned ones, and join the
     * order as their scans land. Only moves songs (nothing reloads).
     */
    private fun resequence() {
        if (!c.dj.onNow || player.shuffleModeEnabled) return
        val cur = player.currentMediaItemIndex
        if (cur == C.INDEX_UNSET || cur + 1 >= player.mediaItemCount) return
        val queued = player.queuedTest(c.queue.userQueued.value, (cur + 1 until player.mediaItemCount).toList())
        var base = cur + 2
        while (base < player.mediaItemCount && queued(base)) base++
        // A new set's first song (#374) stays first after the listener's queued songs.
        if (base < player.mediaItemCount && player.getMediaItemAt(base).mediaId == djLead) base++
        // Within the queue's own songs, or within autoplay's, so neither list in the queue gets the other's songs.
        val autoplay = c.queue.autoplayStart.value.takeIf { it > 0 } ?: Int.MAX_VALUE
        val limit = if (base < autoplay) minOf(autoplay, player.mediaItemCount) else player.mediaItemCount
        val end = minOf(limit, base + DJ_WINDOW)
        if (end - base < 2) return
        // The set follows on from the song just before it: the next one, or the last song the listener queued (#374:
        // so a new set dealt after those isn't put back in the old order).
        val anchor = djTrack(player.getMediaItemAt(base - 1)) ?: return
        val items = (base until end).map { player.getMediaItemAt(it) }
        val tracks = items.mapIndexed { i, item -> if (c.mixTempo.keyed(item.mediaId)) djTrack(item, id = i.toString()) else null }
        val known = tracks.filterNotNull()
        if (known.size < 2) return
        val set = DjSequencer.order(anchor, known, c.settings.current.djFlow)
        android.util.Log.d("PrismDj", "set after ${anchor.id}: " + (listOf(anchor) + set).joinToString(" → ") { t ->
            (t.key?.takeIf { it.sure }?.camelot ?: "?") + "/" + (t.bpm?.toInt() ?: "?")
        } + " (+${items.size - known.size} not scanned)")
        val ordered = set.map { it.id.toInt() }
        val desired = ordered + items.indices.filter { tracks[it] == null }
        if (desired == items.indices.toList()) return
        // One change for the whole new order (Reddit/owner 1.7.2: the queue lagged with DJ mode on): it used to be one
        // move per song, each a separate queue change sent on to the player screen, the session and the car.
        djMoving = true
        try {
            player.replaceMediaItems(base, end, desired.map { items[it] })
        } finally {
            djMoving = false
        }
    }

    /**
     * #374: Shuffle with DJ mode on. The songs after the playing one (after those the listener queued with "Play next",
     * which keep their place) are dealt as a new DJ set: another song next, picked at random among those that blend
     * well, and the rest in the order that follows on from it ([DjSequencer.newSet]). The same window [resequence]
     * orders, so its next pass keeps the new set. Only moves songs.
     */
    /** The song a new set put first ([djNewSet]); [resequence] leaves it there. */
    private var djLead: String? = null

    private fun djNewSet() {
        if (!c.dj.onNow || player.shuffleModeEnabled) return
        val cur = player.currentMediaItemIndex
        if (cur == C.INDEX_UNSET) return
        val queued = player.queuedTest(c.queue.userQueued.value, (cur + 1 until player.mediaItemCount).toList())
        var base = cur + 1
        while (base < player.mediaItemCount && queued(base)) base++
        val autoplay = c.queue.autoplayStart.value.takeIf { it > 0 } ?: Int.MAX_VALUE
        val limit = if (base < autoplay) minOf(autoplay, player.mediaItemCount) else player.mediaItemCount
        val end = minOf(limit, base + 1 + DJ_WINDOW)
        if (end - base < 2) return
        val items = (base until end).map { player.getMediaItemAt(it) }
        val window = items.mapIndexed { i, item -> if (c.mixTempo.keyed(item.mediaId)) djTrack(item, id = i.toString()) else null }
        val start = djTrack(player.getMediaItemAt(base - 1))
        val desired = DjSequencer.newSet(start, window, c.settings.current.djFlow, java.util.Random()) ?: return
        if (desired == items.indices.toList()) return
        android.util.Log.d("PrismDj", "new set: ${items[desired.first()].mediaId} next (was ${items.first().mediaId})")
        djLead = items[desired.first()].mediaId
        djMoving = true
        try {
            player.replaceMediaItems(base, end, desired.map { items[it] })
        } finally {
            djMoving = false
        }
        // Shuffling picks a different next song.
        prefetchNext()
        scheduleSave()
    }

    /**
     * "Pause when face down" switched on or off (and at start): on, a [FaceDown] listens to the player and takes the
     * accelerometer while music plays; off, it's let go and nothing of it is left (no listener, no sensor).
     */
    private fun faceDownSetting(on: Boolean) {
        if (!on) {
            faceDown?.let { player.removeListener(it); it.release() }
            faceDown = null
            return
        }
        val f = faceDown ?: FaceDown(FaceDown.Accelerometer(this), { c.settings.current.behavior.faceDownPause }, object : FaceDown.Controls {
            override val playing get() = player.playWhenReady && (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
            // Not while the music goes to another device (Cast, Prism Connect), the car (Android Auto), or in a call.
            override val blocked get() = c.cast.casting || carControllers.isNotEmpty() || inCall()
            override fun pause() = player.pause()
            override fun play() = player.play()
        }, stayPaused = { c.settings.current.behavior.faceDownStayPaused }, sensitivity = { c.settings.current.behavior.faceDownSensitivity })
            .also { faceDown = it; player.addListener(it) }
        f.update()
    }

    /**
     * "Pause for navigation voice" (1.8.9.5, I41 #627): what [focusRoute] does to the player. While [PauseOnDuckFocus]
     * holds focus (the setting on, the phone playing its own sound) ExoPlayer's own handling is off, keeping
     * `AUDIO_CONTENT_TYPE_MUSIC`; otherwise [PauseOnDuckFocus] is let go.
     */
    private val pauseOnDuckPort = object : FocusRoute.Port {
        override fun setPlayerHandlesFocus(on: Boolean) = player.setAudioAttributes(MUSIC_AUDIO_ATTRIBUTES, on)

        // A player message runs after the player's playback thread has worked through what it was asked before it
        // (the focus hand-back included), then comes back to the main thread.
        override fun afterPlayer(block: () -> Unit) {
            player.createMessage { _, _ -> block() }.setLooper(player.applicationLooper).send()
        }

        override fun startOurs() {
            if (pauseOnDuck != null) return
            val focus = PauseOnDuckFocus(
                PauseOnDuckFocus.PlatformFocus(this@PlaybackService),
                object : PauseOnDuckFocus.Controls {
                    override val playWhenReady get() = player.playWhenReady
                    override val playbackState get() = player.playbackState
                    override fun pause() = player.pause()
                    override fun play() = player.play()
                },
            )
            pauseOnDuck = focus
            player.addListener(focus)
            focus.sync()
        }

        override fun stopOurs(): Boolean {
            val waiting = pauseOnDuck?.waitingToResume == true
            pauseOnDuck?.let { player.removeListener(it); it.release() }
            pauseOnDuck = null
            return waiting
        }

        override fun resume() = player.play()
    }

    private val audioManager by lazy { getSystemService(android.media.AudioManager::class.java) }

    /** A phone or voice call (ringing, or on one). */
    private fun inCall(): Boolean = when (runCatching { audioManager?.mode }.getOrNull()) {
        android.media.AudioManager.MODE_IN_CALL, android.media.AudioManager.MODE_IN_COMMUNICATION, android.media.AudioManager.MODE_RINGTONE -> true
        else -> false
    }

    private var resequenceJob: kotlinx.coroutines.Job? = null

    /** [resequence] once things settle: scans landing one after another reorder the queue once, not each time. */
    private fun resequenceSoon() {
        if (resequenceJob?.isActive == true) return
        resequenceJob = scope.launch { delay(RESEQUENCE_GAP_MS); resequence() }
    }

    /** The pitch music plays at: Sing's key while Sing is on (−6…+6 semitones), else the song's own. */
    private fun singPitch(): Float = if (c.sing.onNow) Math.pow(2.0, c.sing.semitones.value / 12.0).toFloat() else 1f

    /** A Wear OS watch's companion app (Pixel Watch, Wear OS) is on the phone ([updateButtons]). */
    private val watchPaired by lazy {
        WATCH_COMPANIONS.any { p -> runCatching { packageManager.getPackageInfo(p, 0) }.isSuccess }
    }

    /**
     * Buttons beside play/pause/skip, in the listener's order (Settings → Player → Buttons, 1.7.4; like, shuffle, repeat,
     * lyrics, start radio and "not for me" by default). The phone's media controls show the first two; the watch keeps
     * previous/next beside play (see the session extras); Android Auto shows them all.
     */
    private fun updateButtons() {
        if (!::session.isInitialized) return
        if (::sessionPlayer.isInitialized && sessionPlayer.placeholder) {
            // The persistent card: four buttons the listener picked. The back/forward places are free because the
            // placeholder player takes previous/next away (see LyricsOverlayPlayer).
            val buttons = if (sessionPlayer.placeholderAsPlaying) {
                // Compatibility mode: no play/pause command is exposed, so the first slot is a Play button that resumes
                // the last song and releases a 2.4 GHz switch; the next three slots are the listener's first three.
                val play = CommandButton.Builder(CommandButton.ICON_PLAY)
                    .setDisplayName(tr(R.string.persistent_last_played))
                    .setSessionCommand(cardPlayCommand)
                    .setSlots(CommandButton.SLOT_BACK)
                    .build()
                val rest = c.settings.current.persistent.buttons.take(3).mapIndexed { i, action ->
                    persistentButton(action, intArrayOf(CommandButton.SLOT_FORWARD, CommandButton.SLOT_OVERFLOW, CommandButton.SLOT_OVERFLOW)[i])
                }
                listOf(play) + rest
            } else {
                val slots = intArrayOf(
                    CommandButton.SLOT_BACK, CommandButton.SLOT_FORWARD, CommandButton.SLOT_OVERFLOW, CommandButton.SLOT_OVERFLOW,
                )
                c.settings.current.persistent.buttons.take(PersistentAction.SLOTS).mapIndexed { i, action ->
                    persistentButton(action, slots.getOrElse(i) { CommandButton.SLOT_OVERFLOW })
                }
            }
            session.setMediaButtonPreferences(buttons)
            return
        }
        val id = songShown()?.mediaId
        val liked = id != null && id in c.library.likedIds.value
        fun button(icon: Int, name: String, command: SessionCommand) =
            CommandButton.Builder(icon).setDisplayName(name).setSessionCommand(command).setSlots(CommandButton.SLOT_OVERFLOW).build()
        val custom = c.settings.current.sessionButtons.map { b ->
            when (b) {
                SessionButton.LIKE -> button(if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED, if (liked) tr(R.string.remove_from_liked) else tr(R.string.widget_like), likeCommand)
                SessionButton.SHUFFLE -> button(if (player.shuffleModeEnabled) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF, if (player.shuffleModeEnabled) tr(R.string.shuffle_off) else tr(R.string.shuffle), shuffleCommand)
                SessionButton.REPEAT -> when (player.repeatMode) {
                    Player.REPEAT_MODE_ALL -> button(CommandButton.ICON_REPEAT_ALL, tr(R.string.repeat_one), repeatCommand)
                    Player.REPEAT_MODE_ONE -> button(CommandButton.ICON_REPEAT_ONE, tr(R.string.repeat_off), repeatCommand)
                    else -> button(CommandButton.ICON_REPEAT_OFF, tr(R.string.repeat), repeatCommand)
                }
                SessionButton.CAR_LYRICS -> if (carLyrics.button.showing) button(CommandButton.ICON_SUBTITLES, tr(R.string.hide_lyrics), lyricsCommand)
                    else button(CommandButton.ICON_SUBTITLES_OFF, tr(R.string.show_lyrics), lyricsCommand)
                SessionButton.RADIO -> button(CommandButton.ICON_RADIO, tr(R.string.start_radio), radioCommand)
                SessionButton.DISLIKE -> button(CommandButton.ICON_THUMB_DOWN_UNFILLED, tr(R.string.not_for_me), dislikeCommand)
                SessionButton.BACK_10 -> button(CommandButton.ICON_SKIP_BACK_10, tr(R.string.back_10_seconds), back10Command)
                SessionButton.AHEAD_30 -> button(CommandButton.ICON_SKIP_FORWARD_30, tr(R.string.ahead_30_seconds), ahead30Command)
            }
        }
        // Previous/next named for their slots outright: with only custom buttons, a controller that lays out by slots (the
        // Pixel Watch's media controls) filled the back/forward places with like and shuffle (1.6.1). But with them
        // Media3 takes the standard skip actions off the phone's media session, so widgets and "Dynamic Island" apps
        // that read those couldn't skip (Reddit R4). So they're only named when a watch's companion app is on the phone.
        val buttons = (if (watchPaired) listOf(
            CommandButton.Builder(CommandButton.ICON_PREVIOUS).setDisplayName(tr(R.string.widget_previous))
                .setPlayerCommand(Player.COMMAND_SEEK_TO_PREVIOUS).setSlots(CommandButton.SLOT_BACK).build(),
            CommandButton.Builder(CommandButton.ICON_NEXT).setDisplayName(tr(R.string.widget_next))
                .setPlayerCommand(Player.COMMAND_SEEK_TO_NEXT).setSlots(CommandButton.SLOT_FORWARD).build(),
        ) else emptyList()) + custom
        session.setMediaButtonPreferences(buttons)
        pushWidgets()
    }

    // ---- Persistent media controls (1.8.5): the card when nothing plays, its four actions and the service staying up

    /** The placeholder item: no URI (nothing to play), just the title, subtitle and Prism's own icon. */
    private fun placeholderItem(): MediaItem {
        val artwork = Uri.parse("android.resource://$packageName/${AppIcons.current(this).foreground}")
        val silence = Uri.parse("android.resource://$packageName/${R.raw.persistent_silence}")
        return MediaItem.Builder()
            // A different id each time the card is brought back: the phone reads it as new media, not the card it hid.
            .setMediaId("prism:persistent-placeholder-$placeholderPulse")
            // A real (silent) resource: some phones only show a media card for a session whose item can be played.
            .setUri(silence)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(tr(R.string.app_name))
                    // Zero-width spaces (invisible), a different count each time, so even the notification's text is
                    // new to the phone that hid the last card.
                    .setArtist(tr(R.string.persistent_nothing_playing) + "\u200B".repeat(placeholderPulse % 4 + 1))
                    .setArtworkUri(artwork)
                    .build()
            )
            .build()
    }

    /**
     * Whether the persistent card shows: switched on, and nothing playing. A paused song is ready and keeps its own
     * controls while Prism is in front; out of sight it gives them to the persistent card ([pausedForControls]),
     * since some phones hide a paused session's card.
     */
    private fun placeholderWanted(): Boolean = c.settings.current.persistent.controls &&
        // Not while the song is only waiting to play on by itself (a held play, the Bluetooth output, the volume): the
        // card's silent track would take the audio focus and its item would replace the song.
        !waitingToPlayOn() &&
        (pausedForControls || player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED)

    private fun syncPlaceholder() {
        if (!::sessionPlayer.isInitialized || !::player.isInitialized) return
        sessionPlayer.setPlaceholderAsPlaying(c.settings.current.persistent.compatibility)
        if (::notificationProvider.isInitialized) notificationProvider.hidePlayPause = sessionPlayer.placeholderAsPlaying
        val on = placeholderWanted()
        val justStoppedOwn = lastOwnPlaybackAt > 0L && SystemClock.elapsedRealtime() - lastOwnPlaybackAt < 1_500L
        // Compatibility mode pulses a brief silent track on a lit screen so the phone sees a playing media session
        // without holding an AudioTrack or AudioMix wakelock while asleep.
        if (c.settings.current.persistent.controls && c.settings.current.persistent.compatibility && on) {
            silentKeepAlive.start(screenOn = screenOn(), respectOtherAudio = !justStoppedOwn)
        } else {
            silentKeepAlive.stop()
        }
        if (!on) pendingCardReactivation = false
        if (sessionPlayer.placeholder == on) return
        sessionPlayer.setPlaceholder(on)
        android.util.Log.i("PrismControl", if (on) "persistent card on (${if (pausedForControls) "paused out of sight" else "idle or empty"})" else "persistent card off: ${player.mediaItemCount} songs, playWhenReady ${player.playWhenReady}")
        if (on) setNotificationClosed(false)
        updateButtons()
    }

    /** One button of the persistent card: its icon, the command the service handles, and the slot it prefers. */
    private fun persistentButton(action: PersistentAction, slot: Int): CommandButton {
        val builder = when (action) {
            PersistentAction.QUICK_PICKS -> CommandButton.Builder(CommandButton.ICON_SHUFFLE_STAR)
            PersistentAction.LIBRARY_SONGS -> CommandButton.Builder(CommandButton.ICON_SHUFFLE_ON)
            PersistentAction.LAST_PLAYED -> CommandButton.Builder(CommandButton.ICON_PLAY)
            PersistentAction.DAILY_1, PersistentAction.DAILY_2, PersistentAction.DAILY_3, PersistentAction.DAILY_4 ->
                CommandButton.Builder(CommandButton.ICON_UNDEFINED).setCustomIconResId(R.drawable.ic_auto_dj)
            PersistentAction.OPEN_HOME -> CommandButton.Builder(CommandButton.ICON_FEED)
            PersistentAction.OPEN_SEARCH -> CommandButton.Builder(CommandButton.ICON_UNDEFINED).setCustomIconResId(R.drawable.ic_s_search)
            PersistentAction.OPEN_LIBRARY -> CommandButton.Builder(CommandButton.ICON_ALBUM)
            PersistentAction.OPEN_REPLAY -> CommandButton.Builder(CommandButton.ICON_SYNC)
            PersistentAction.OPEN_SETTINGS -> CommandButton.Builder(CommandButton.ICON_SETTINGS)
            PersistentAction.OPEN_LOCAL -> CommandButton.Builder(CommandButton.ICON_ARTIST)
            PersistentAction.OPEN_DOWNLOADS -> CommandButton.Builder(CommandButton.ICON_UNDEFINED).setCustomIconResId(R.drawable.ic_s_downloads)
            PersistentAction.OPEN_LIKED -> CommandButton.Builder(CommandButton.ICON_HEART_FILLED)
            PersistentAction.OPEN_PODCASTS -> CommandButton.Builder(CommandButton.ICON_FEED)
            PersistentAction.RECOGNIZE -> CommandButton.Builder(CommandButton.ICON_UNDEFINED).setCustomIconResId(R.drawable.ic_tile_recognize)
        }
        return builder
            .setDisplayName(action.label)
            .setSessionCommand(persistentCommands.getValue(action))
            .setSlots(slot)
            .build()
    }

    /** When a Bluetooth device's play key last arrived ([onMediaButtonEvent]); 0 for none. */
    private var bluetoothPlayKeyAt = 0L

    /**
     * A play through the media session (the system's controls, the lock screen, a watch, the persistent card): a play
     * control, which releases a 2.4 GHz switch. Not when it is a Bluetooth device's play key arriving through the
     * session: a device's play is the guard's to judge ([PlaybackGuard.onRemotePlay] — the chosen pair's ends the switch,
     * another pair's must not).
     */
    private fun sessionPlayControl() {
        if (!guardAttached) return
        if (bluetoothPlayKeyAt != 0L && SystemClock.elapsedRealtime() - bluetoothPlayKeyAt <= BLUETOOTH_KEY_PLAY_MS) {
            android.util.Log.i("PrismControl", "a Bluetooth play key, not a play control: the 2.4 GHz switch is left to the guard")
            return
        }
        playbackGuard.playFromControl()
    }

    /**
     * The persistent card's Play (the native one, or the compatibility card's own Play slot): a play control, so it
     * releases a 2.4 GHz switch, then resumes the last song (or starts a set when there is nothing to resume).
     */
    private fun pressCardPlay() {
        sessionPlayControl()
        // A set that was being made when it was pressed mustn't replace what it starts.
        val press = if (persistentPress.isRunning) persistentPress.supersede() else null
        scope.launch { if (!playLastPlayed(press)) runPersistentAction(PersistentAction.LIBRARY_SONGS, press) }
    }

    /**
     * A press of one of the persistent card's buttons. Quick picks and the mixes take seconds the first time and the
     * card stays tappable while they do, so the same button pressed again while it is still making its set is the same
     * press: it is dropped here rather than run a second time (each finished set started the music afresh, so a burst of
     * taps shuffled through several songs as they arrived). A press of another button is the listener's newer wish: it
     * runs, and the set still on its way is made and kept but doesn't start the music. Opening a tab or the recognizer
     * plays nothing, so a set being made doesn't hold it up.
     */
    private fun pressPersistent(action: PersistentAction) {
        if (!action.playsSomething()) {
            scope.launch { runPersistentAction(action) }
            return
        }
        val press = persistentPress.start(action, SystemClock.elapsedRealtime()) ?: return
        scope.launch {
            try {
                runPersistentAction(action, press)
            } finally {
                persistentPress.finish(action, press, SystemClock.elapsedRealtime())
            }
        }
    }

    /** Whether a press is still the newest one, and so the one whose set starts the music. */
    private fun stillWanted(press: Int?): Boolean = persistentPress.isCurrent(press)

    /** The persistent buttons that start the music: Quick picks, Library songs, Last played and a Daily Mix. */
    private fun PersistentAction.playsSomething(): Boolean = when (this) {
        PersistentAction.QUICK_PICKS, PersistentAction.LIBRARY_SONGS, PersistentAction.LAST_PLAYED,
        PersistentAction.DAILY_1, PersistentAction.DAILY_2, PersistentAction.DAILY_3, PersistentAction.DAILY_4 -> true
        PersistentAction.OPEN_HOME, PersistentAction.OPEN_SEARCH, PersistentAction.OPEN_LIBRARY,
        PersistentAction.OPEN_REPLAY, PersistentAction.OPEN_SETTINGS, PersistentAction.OPEN_LOCAL,
        PersistentAction.OPEN_DOWNLOADS, PersistentAction.OPEN_LIKED, PersistentAction.OPEN_PODCASTS,
        PersistentAction.RECOGNIZE -> false
    }

    /**
     * Runs a persistent button's action. Playback actions never bring Prism's screen up; Open Tab is the one that does,
     * and Recognize opens the same listening card the widget does.
     *
     * [press] is the generation of the press that got here, if any: once a newer press has the card, the helpers below
     * make and keep their set without starting it, and say true ("handled") so this doesn't fall back or say it found
     * no songs.
     */
    private suspend fun runPersistentAction(action: PersistentAction, press: Int? = null) {
        if (!stillWanted(press)) return
        val played = when (action) {
            PersistentAction.QUICK_PICKS -> shuffleQuickPicks(press) || shuffleLibrarySongs(press)
            PersistentAction.LIBRARY_SONGS -> shuffleLibrarySongs(press)
            PersistentAction.LAST_PLAYED -> playLastPlayed(press) || shuffleLibrarySongs(press)
            PersistentAction.DAILY_1 -> shuffleDailyMix(1, press) || shuffleQuickPicks(press) || shuffleLibrarySongs(press)
            PersistentAction.DAILY_2 -> shuffleDailyMix(2, press) || shuffleQuickPicks(press) || shuffleLibrarySongs(press)
            PersistentAction.DAILY_3 -> shuffleDailyMix(3, press) || shuffleQuickPicks(press) || shuffleLibrarySongs(press)
            PersistentAction.DAILY_4 -> shuffleDailyMix(4, press) || shuffleQuickPicks(press) || shuffleLibrarySongs(press)
            PersistentAction.OPEN_HOME, PersistentAction.OPEN_SEARCH, PersistentAction.OPEN_LIBRARY,
            PersistentAction.OPEN_REPLAY, PersistentAction.OPEN_SETTINGS, PersistentAction.OPEN_LOCAL,
            PersistentAction.OPEN_DOWNLOADS, PersistentAction.OPEN_LIKED, PersistentAction.OPEN_PODCASTS -> {
                openTab(action)
                true
            }
            PersistentAction.RECOGNIZE -> {
                openRecognizer()
                true
            }
        }
        if (!played) toast(tr(R.string.persistent_no_songs))
    }

    /**
     * Quick picks: the set made today, if it has been, starts at once; then a fresh one is made behind the music (it
     * means a Home page and three radios, about 5 s) and kept for the next press. Without a set for today the first
     * one has to be made now.
     */
    private suspend fun shuffleQuickPicks(press: Int?): Boolean {
        val settings = c.settings.current
        val owner = settings.accountName
        val whose = "${settings.authUser}|${settings.dataSyncId}|${settings.accountName}"
        val day = java.time.LocalDate.now().toString()
        val kept = playableOffline(runCatching { c.homeCache.readPicks(day, whose) }.getOrNull().orEmpty())
        if (kept.isNotEmpty()) {
            playQuickPicks(kept, press)
            // Today's set again behind the music now and then, so a later press (and tomorrow) has a fresh one.
            val now = SystemClock.elapsedRealtime()
            if (quickPicksJob?.isActive != true && (quickPicksMadeAt == 0L || now - quickPicksMadeAt > QUICK_PICKS_REFRESH_EVERY_MS)) {
                quickPicksMadeAt = now
                quickPicksJob = c.scope.launch(Dispatchers.IO) { runCatching { makeQuickPicks(owner, whose, day) } }
            }
            return true
        }
        toast(tr(R.string.persistent_getting_quick_picks))
        val songs = makeQuickPicks(owner, whose, day)
        // A set made while the listener pressed something else is kept for the next press, but doesn't start the music.
        if (!stillWanted(press)) return true
        if (songs.isEmpty()) return false
        quickPicksMadeAt = SystemClock.elapsedRealtime()
        return playQuickPicks(songs, press)
    }

    /** Starts [songs] shuffled; offline only those on the phone, and false when there are none (the caller falls back). */
    private suspend fun playQuickPicks(songs: List<Song>, press: Int?): Boolean {
        if (!stillWanted(press)) return true
        val play = playableOffline(songs).filterNot { c.soundProof.blocks(it, com.prism.music.data.soundproof.SoundProofSurface.QUICK_PICKS) }
        if (play.isEmpty()) return false
        c.player.playQueue(play, 0, QueueSource(QueueKind.OTHER, tr(R.string.persistent_quick_picks)), shuffle = true)
        return true
    }

    /**
     * The songs that can play now: every one when there's a connection, and only the phone's own when there isn't
     * (#55). A shuffle offline mustn't start on a stream it can't reach, any more than a tap may.
     */
    private suspend fun playableOffline(songs: List<Song>): List<Song> =
        if (c.network.isOnline() && !c.offlineFirst()) songs
        // Off the main thread: a library can be thousands of songs, each a cache lookup.
        else withContext(Dispatchers.IO) { songs.filter { c.availableOfflineOrUnknown(it.id) } }

    /**
     * Quick picks made afresh (YouTube's own and, unless the listener chose YouTube's only, the set around their
     * artists), then kept for the rest of the day. The Home pages after the one Quick picks is on only matter to Home,
     * so they aren't waited for.
     */
    private suspend fun makeQuickPicks(owner: String, whose: String, day: String): List<Song> {
        // Offline there's no feed to ask: the phone's own picks start at once, rather than two requests that can only
        // time out (20 s then 25 s) before the same answer.
        if (!c.network.isOnline() || c.offlineFirst()) return runCatching { c.yourMusic.offlinePicks() }.getOrDefault(emptyList())
        val shelves = withTimeoutOrNull(20_000) {
            runCatching {
                c.ytm.fullHomePages(pages = 1, maxPages = 8) { got -> got.quickPicks(owner) != null }.first
            }.getOrNull()
        }.orEmpty()
        val youtube = shelves.quickPicks(owner)?.items?.filterIsInstance<SongItem>()?.map { it.song }.orEmpty()
        val youtubeOnly = c.settings.current.behavior.quickPicksSource == com.prism.music.data.prefs.QuickPicksSource.YOUTUBE
        var songs = if (youtubeOnly) youtube else withTimeoutOrNull(25_000) {
            runCatching {
                c.yourMusic.quickPicks(youtube, radioOf = { seed: Song -> c.ytm.next(seed.id, playlistId = "RDAMVM${seed.id}").songs })
            }.getOrNull()
        }.orEmpty()
        if (songs.isEmpty()) songs = youtube
        if (songs.isEmpty()) songs = runCatching { c.homeCache.readPicks(day, whose) }.getOrNull().orEmpty()
        if (songs.isEmpty()) songs = runCatching { c.yourMusic.offlinePicks() }.getOrDefault(emptyList())
        if (songs.isNotEmpty()) runCatching { c.homeCache.writePicks(day, whose, songs) }
        return songs
    }

    /**
     * Library → Songs as the listener has it (liked songs plus the playlists picked under "From"), then shuffled.
     * What the phone already keeps starts at once; syncing the library and checking the playlists for new songs happens
     * behind the music (it means the whole liked library and a page of each playlist), so the next press has what's new.
     */
    private suspend fun shuffleLibrarySongs(press: Int?): Boolean {
        val settings = c.settings.current
        val from = SongsFrom.decode(c.library.sortOf(SongsFrom.KEY))
        var songs = librarySongsNow(from)
        if (songs.isEmpty()) {
            // Nothing kept yet (a new install or a new account): this first time has to wait for the sync.
            toast(tr(R.string.persistent_getting_library_songs))
            if (settings.isLoggedIn) runCatching { c.library.sync() }
            // The flow that Home and Library read gets the freshly synced likes on its own collector: give it a moment.
            delay(250)
            songs = librarySongsNow(from)
        } else if (!c.dataSaving() && librarySyncJob?.isActive != true && (librarySyncedAt == 0L || SystemClock.elapsedRealtime() - librarySyncedAt > LIBRARY_REFRESH_EVERY_MS)) {
            librarySyncedAt = SystemClock.elapsedRealtime()
            librarySyncJob = c.scope.launch(Dispatchers.IO) {
                // A moment first, so the song that just started isn't held up by the sync.
                delay(3_000)
                if (settings.isLoggedIn) runCatching { c.library.sync() }
                val own = c.prismLibrary.lists.value.map { it.id }.toSet()
                from.playlists.filter { it !in own }.forEach { id ->
                    c.playlistSongs.refresh(id)
                    runCatching { c.playlistSongs.songs(id) }
                }
            }
        }
        if (!stillWanted(press)) return true
        if (songs.isEmpty()) return false
        val play = playableOffline(songs)
        if (play.isEmpty()) return false
        c.player.playQueue(play, 0, QueueSource(QueueKind.LIBRARY, tr(R.string.library)), shuffle = true)
        return true
    }

    /** Library → Songs' songs from what the phone keeps, without asking YouTube. */
    private suspend fun librarySongsNow(from: SongsFrom): List<Song> = c.librarySongs(from)

    /**
     * Resumes what was playing before Prism stopped, at the place it stopped; the queue file keeps that place. True is
     * "handled": a newer press has the card, so this one neither plays nor lets the caller fall back.
     */
    private suspend fun playLastPlayed(press: Int?): Boolean {
        if (!stillWanted(press)) return true
        // Paused (Prism was only closed): the queue is still loaded, so resume it where it is, exactly. Stopped or a new
        // process: the saved queue has the place it stopped at.
        if (player.mediaItemCount == 0 || player.playbackState == Player.STATE_IDLE) {
            if (queueFile.exists()) restoreQueue()
        }
        if (player.mediaItemCount == 0) return false
        pausedForControls = false
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
        syncPlaceholder()
        return true
    }

    /** A Daily Mix, made again if needed; the caller falls back to Quick picks, then Library songs. */
    private suspend fun shuffleDailyMix(n: Int, press: Int?): Boolean {
        val id = MadeForYou.daily(n)
        var mix = c.forYou.mix(id)
        if (mix == null || mix.songs.isEmpty()) {
            // Offline there is nothing to make a mix from: the caller's fallback (Quick picks, then Library songs) keeps
            // to what's here instead of waiting out a minute-long refresh.
            if (!c.network.isOnline()) return false
            toast(tr(R.string.persistent_making_mix, n))
            withTimeoutOrNull(60_000) { runCatching { c.forYou.refresh(force = true) } }
            mix = c.forYou.mix(id)
        }
        val songs = mix?.songs.orEmpty()
        if (!stillWanted(press)) return true
        if (songs.isEmpty()) return false
        val play = playableOffline(songs)
        if (play.isEmpty()) return false
        c.player.playQueue(play, 0, QueueSource(QueueKind.OTHER, mix?.title ?: tr(R.string.persistent_daily_mix, n)), shuffle = true)
        return true
    }

    /** Open Tab: the app comes up (or forward) on the tab, with search's keyboard as the tab bar leaves it. */
    private fun openTab(action: PersistentAction) {
        val host = action.key.removePrefix("open_")
        // From the notification shade the activity may already be running: SINGLE_TOP hands it the tab through
        // [MainActivity.onNewIntent]; when it isn't, this starts it there. (The system keeps its shade over a start
        // made by an app; only a notification's own PendingIntent closes it.)
        val intent = Intent(this, if (TvDevice.isTv(this)) com.prism.music.TvActivity::class.java else PrismActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .setData(Uri.parse("prism://$host"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { startActivity(intent) }.onFailure {
            AudioDiagnostics.log("control", "couldn't open $host: ${it.message}")
        }
    }

    /** The widget's listening card, from the controls. */
    private fun openRecognizer() {
        val intent = Intent(this, RecognizeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        runCatching { startActivity(intent) }.onFailure {
            AudioDiagnostics.log("control", "couldn't open recognition: ${it.message}")
        }
    }

    private fun toast(message: String) {
        runCatching { android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show() }
    }

    /** Home screen widgets follow what's playing (nothing happens when none is placed). */
    /** A progress-only widget refresh was skipped with the screen off (see the service's tick). */
    private var widgetsBehind = false

    private fun screenOn(): Boolean = (getSystemService(POWER_SERVICE) as? android.os.PowerManager)?.isInteractive != false

    /**
     * The widgets (and Discord) brought up to date. [progressOnly]: only the playhead has moved since the last time,
     * which waits while the screen is off (each refresh sends the launcher the cover again).
     */
    private fun pushWidgets(progressOnly: Boolean = false) {
        if (!::player.isInitialized) return
        val song = player.currentMediaItem?.toSong()
        tellDoor(song)
        if (progressOnly && !screenOn()) widgetsBehind = true
        else {
            widgetsBehind = false
            com.prism.music.widget.Widgets.update(
                this, song, player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE,
                song != null && song.id in c.library.likedIds.value,
                player.currentPosition, player.duration.takeIf { it > 0 },
            )
        }
        // Discord shows what's playing too, when that's on (it only sends what changed).
        c.discord.show(song, player.isPlaying, player.currentPosition, player.duration.takeIf { it > 0 } ?: 0)
    }

    /** The family door's copy of what's playing (it only announces what changed). */
    private fun tellDoor(song: Song? = player.currentMediaItem?.toSong()) = com.prism.music.family.DoorNow.seen(
        this, player, song,
        player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE,
        song != null && song.id in c.library.likedIds.value,
    )

    /** A fresh shuffle order each time shuffle goes on, current song first. */
    private fun reshuffle() {
        val n = player.mediaItemCount
        if (n < 2) return
        val cur = player.currentMediaItemIndex.coerceIn(0, n - 1)
        player.setShuffleOrder(HistoryShuffleOrder.shuffled(n, cur) { player.currentMediaItemIndex })
    }

    /** Swaps everything after the current song for a radio station seeded by it. */
    private fun startRadio() {
        val song = player.currentMediaItem?.toSong() ?: return
        scope.launch {
            val r = runCatching { withContext(Dispatchers.IO) { c.radio(song.id, "RDAMVM${song.id}") } }.getOrNull() ?: return@launch
            if (player.currentMediaItem?.mediaId != song.id) return@launch
            val explicit = c.settings.current.behavior.explicitContent
            val all = r.songs.filter { it.id != song.id && !c.snoozes.isSnoozed(it) && !c.library.isDisliked(it.id) && !c.exclusions.blocks(it) && !c.soundProof.blocks(it, com.prism.music.data.soundproof.SoundProofSurface.AUTOPLAY) && com.prism.music.data.ExplicitFilter.plays(explicit, it) && !c.player.sleepBlocks(it.id) }
            // No repeats this session; with nothing else in this answer, the radio still starts.
            val add = if (c.settings.current.behavior.autoplayNoRepeats) all.filter { !c.sessionHeard.has(it) }.ifEmpty { all } else all
            if (add.isEmpty()) return@launch
            val idx = player.currentMediaItemIndex
            if (idx + 1 < player.mediaItemCount) player.removeMediaItems(idx + 1, player.mediaItemCount)
            if (idx > 0) player.removeMediaItems(0, idx)
            player.shuffleModeEnabled = false
            player.addMediaItems(add.map { it.toMediaItem() })
            c.queue.source.value = QueueSource(QueueKind.RADIO, tr(R.string.radio_3, song.title), seedId = song.id)
            c.queue.autoplayStart.value = -1
            c.queue.autoplayContinuation = r.continuation
        }
    }

    /** I297 (1.8.9.6, #812): which presses of the car's next / previous are a hold ([CarHoldSeek]). */
    private val carHold = CarHoldSeek()
    private val carHoldHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var pendingCarSkip: Runnable? = null
    private var pendingCarSkipCommand: Int = 0

    private fun cancelPendingCarSkip() {
        pendingCarSkip?.let { carHoldHandler.removeCallbacks(it) }
        pendingCarSkip = null
        pendingCarSkipCommand = 0
    }

    private fun flushPendingCarSkip() {
        val cmd = pendingCarSkipCommand
        cancelPendingCarSkip()
        if (cmd != 0) performCarSkip(cmd)
    }

    private fun performCarSkip(playerCommand: Int) {
        if (!::sessionPlayer.isInitialized) return
        when (playerCommand) {
            Player.COMMAND_SEEK_TO_NEXT -> sessionPlayer.seekToNext()
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> sessionPlayer.seekToNextMediaItem()
            Player.COMMAND_SEEK_TO_PREVIOUS -> sessionPlayer.seekToPrevious()
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> sessionPlayer.seekToPreviousMediaItem()
        }
    }

    /**
     * I297: a hold seeks [deltaMs] in the song shown (the chosen one during a skip-blend), kept inside it ([CarHoldSeek.target]).
     * A song still loading (the hold's first press has just skipped to it) has no length in the player yet: the song's own
     * is used, and with neither a forward hold stays put. Playing or paused stays as it was. Returns where it landed.
     */
    private fun holdSeek(deltaMs: Long): Long {
        val songMs = (songShown()?.toSong()?.durationSec ?: 0) * 1000L
        var landed = 0L
        if (blendSeek { pos, length -> CarHoldSeek.target(pos, deltaMs, CarHoldSeek.lengthMs(length, songMs)).also { landed = it } }) return landed
        return CarHoldSeek.target(player.currentPosition, deltaMs, CarHoldSeek.lengthMs(player.duration, songMs)).also { player.seekTo(it) }
    }

    /** I297: the diagnostics log's line for one press of next / previous, held or not, so a log shows what a car sends. */
    private fun logHold(what: String, from: String, press: CarHoldSeek.Press, on: Boolean, landedMs: Long?) {
        if (!AudioDiagnostics.enabled) return
        val gap = press.gapMs?.let { "$it ms after the last" } ?: "the first"
        val seek = press.seekMs ?: 0L
        val outcome = when {
            landedMs != null -> "a hold: seek ${if (seek > 0) "+" else ""}${seek / 1000} s to ${landedMs / 1000} s, kept ${player.currentMediaItem?.mediaId}"
            press.waitMs > 0L -> "holding ${press.waitMs} ms to check for hold"
            !on && press.hold -> "would be a hold, but \"Hold next or previous in the car to seek\" is off: a skip"
            else -> "a skip"
        }
        AudioDiagnostics.log("control", "hold check: $what from $from, $gap (${press.why}): $outcome")
    }

    /**
     * I297: a next / previous from a car controller (Android Auto's wheel and screen buttons arrive this way, as two
     * commands ~500 ms apart for a hold and one for a press). With the switch on, the first press waits
     * [CarHoldSeek.COMMAND_HOLD_WAIT_MS] before skipping; a second one from the same car in that time cancels the skip
     * and seeks instead. With the switch off, returns null so Media3 skips immediately.
     */
    private fun carHoldCommand(controller: MediaSession.ControllerInfo, playerCommand: Int): Int? {
        val forward = when (playerCommand) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> true
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> false
            else -> return null
        }
        val s = c.settings.current
        val on = s.behavior.carHoldSeeks
        val from = "${controller.packageName}/${controller.uid}"
        val now = SystemClock.uptimeMillis()
        val what = if (forward) "next" else "previous"
        val press = carHold.command(from, forward, now, on, s.holdSeekSeconds)
        if (press.waitMs > 0L) {
            // A previous press from a different direction or car still waiting finishes first.
            flushPendingCarSkip()
            logHold(what, controller.packageName, press, on, null)
            val runnable = Runnable {
                pendingCarSkip = null
                pendingCarSkipCommand = 0
                if (carHold.takePendingCommand(from, forward, now)) {
                    performCarSkip(playerCommand)
                    if (AudioDiagnostics.enabled) AudioDiagnostics.log("control", "hold check: $what from ${controller.packageName}: wait elapsed, a skip")
                }
            }
            pendingCarSkip = runnable
            pendingCarSkipCommand = playerCommand
            carHoldHandler.postDelayed(runnable, press.waitMs)
            return SessionResult.RESULT_INFO_SKIPPED
        }
        cancelPendingCarSkip()
        val landed = press.seekMs?.let { holdSeek(it) }
        logHold(what, controller.packageName, press, on, landed)
        return if (landed != null) SessionResult.RESULT_INFO_SKIPPED else null
    }

    /**
     * I297: a media key (Bluetooth, wired, a car without Android Auto). A held next / previous (repeat count, pressed
     * again while still down, or again within [CarHoldSeek.WINDOW_MS]) seeks with the switch on; true when it did.
     *
     * Never for the notification's own buttons (or Prism's own screens): Media3 1.11 sends each tap there as a lone
     * ACTION_DOWN key event, no release (PlaybackPendingIntentBuilder), through the service's start, from the media
     * notification controller, or with that not connected yet, a stand-in caller named after Prism's own package or
     * [MEDIA3_SERVICE_CALLER]. Those taps always skip.
     */
    private fun carHoldKey(session: MediaSession, controller: MediaSession.ControllerInfo, key: android.view.KeyEvent): Boolean {
        val notification = runCatching { session.isMediaNotificationController(controller) }.getOrDefault(false)
        if (notification || controller.packageName == packageName || controller.packageName == MEDIA3_SERVICE_CALLER) return false
        val down = key.action == android.view.KeyEvent.ACTION_DOWN
        if (!down && key.action != android.view.KeyEvent.ACTION_UP) return false
        val s = c.settings.current
        val on = s.behavior.carHoldSeeks
        val press = carHold.key("${controller.packageName}/${controller.uid}", key.keyCode, down, key.repeatCount, SystemClock.uptimeMillis(), on, s.holdSeekSeconds)
            ?: return false
        val landed = press.seekMs?.let { holdSeek(it) }
        logHold(android.view.KeyEvent.keyCodeToString(key.keyCode), controller.packageName, press, on, landed)
        return landed != null
    }

    private fun isCar(session: MediaSession, controller: MediaSession.ControllerInfo) =
        controller.packageName == "com.google.android.projection.gearhead" ||
            runCatching { session.isAutoCompanionController(controller) || session.isAutomotiveController(controller) }.getOrDefault(false)

    fun applyStreamStats(id: String) {
        val (source, s) = c.streamDetails[id] ?: return
        if (player.currentMediaItem?.mediaId != id && player.currentMediaItem?.videoModeId != id) return
        // Downloaded and cached songs have no stream info this session: work the bitrate out
        // from the saved file's size over the song's length.
        val savedBytes = if (s == null) savedLength(id) else 0L
        val durationMs = player.duration.takeIf { it > 0 && it != C.TIME_UNSET }
            ?: player.currentMediaItem?.toSong()?.durationSec?.takeIf { it > 0 }?.times(1000L) ?: 0L
        val savedKbps = if (savedBytes > 0 && durationMs > 0) (savedBytes * 8 / durationMs).toInt() else 0
        c.nerdStats.value = c.nerdStats.value.copy(
            source = source,
            itag = s?.itag ?: 0,
            container = s?.mimeType ?: c.nerdStats.value.container,
            codec = s?.codec ?: c.nerdStats.value.codec,
            streamBitrateKbps = s?.bitrate ?: savedKbps.takeIf { it > 0 } ?: c.nerdStats.value.streamBitrateKbps,
            contentLength = s?.contentLength ?: savedBytes,
            client = s?.client ?: "",
            undecodedFile = c.localLossless.streamInstead[id].orEmpty(),
        )
    }

    /**
     * The lossless add-on: a matching FLAC / WAV / AIFF on the phone, when lossless mode and the add-on are on; and since
     * 1.8.1 one of your own MP3 / AAC / Ogg files when "Use your own song files" is on.
     */
    /** Files on the phone, read as the player loads them (a test holds the loading here: [TestHooks.songLoads]). */
    private fun localFiles(): androidx.media3.datasource.DataSource.Factory {
        val files = androidx.media3.datasource.DefaultDataSource.Factory(this)
        return androidx.media3.datasource.ResolvingDataSource.Factory(files) { spec -> if (com.prism.music.TestHooks.singHolding) com.prism.music.TestHooks.songLoads(); spec }
    }

    private fun losslessFileFor(item: MediaItem): android.net.Uri? {
        // The choice itself is shared with the queue builder, which makes it off the main thread for a long queue
        // ([AppContainer.localFileFor]). The song's stats are applied when it starts ([onMediaItemTransition]), so
        // adding a queue of thousands doesn't launch a coroutine per item.
        val song = item.toSong() ?: return null
        return c.localFileFor(song)
    }

    private fun savedLength(id: String): Long = c.localLossless.matched[id]?.size ?: runCatching {
        listOf(c.downloadCache to id, c.playerCache to c.songCacheKey(id)).firstNotNullOfOrNull { (cache, key) ->
            androidx.media3.datasource.cache.ContentMetadata.getContentLength(cache.getContentMetadata(key)).takeIf { it > 0 }
        } ?: 0L
    }.getOrDefault(0L)

    // ------------------------------------------------------------ Queue persistence

    private val queueFile get() = File(filesDir, "queue.json")
    private val placeFile get() = File(filesDir, "queue-place.json")
    private var placeJob: Job? = null
    private val placeKeeper = PlaceKeeper { p ->
        val text = InnerTube.json.encodeToString(QueuePlace.serializer(), p)
        // Whole or not at all (1.8.7): a write cut short by a kill left a broken place file, and the place from before.
        scope.launch(queueWriter) { runCatching { writeAtomically(placeFile, text) } }
    }

    private fun currentPlace(): QueuePlace? {
        if (!::player.isInitialized || c.queue.partyHolds) return null
        val id = player.currentMediaItem?.mediaId ?: return null
        return QueuePlace(id, player.currentMediaItemIndex, player.currentPosition)
    }

    /** The kept place, when it was written after queue.json (else the queue file's own place is the newer one). */
    private fun keptPlace(): QueuePlace? = runCatching {
        val f = placeFile
        if (!f.exists() || f.lastModified() < queueFile.lastModified()) null
        else InnerTube.json.decodeFromString(QueuePlace.serializer(), f.readText())
    }.getOrNull()

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = scope.launch { delay(2000); saveQueue() }
    }

    /**
     * Writes what's lined up to queue.json. [now]: on this thread, for the last save as the service ends (1.7.9.3: it
     * went through [scope], which onDestroy cancels right after, so the final save could be dropped and the queue from
     * before came back; the in-app test PlaybackModesTest failed on it about every other run). Other saves go through
     * one writer, in order, and every write goes to a temporary file first, then takes the real one's place.
     */
    internal fun saveQueue(now: Boolean = false) {
        // (A party by link's songs aren't the listener's queue: that stays saved, [QueueState.partyHolds].)
        if (!::player.isInitialized || c.queue.partyHolds) return
        val count = player.mediaItemCount
        // 1.8.9.5 (I203, #741): the car disconnecting ends a service that came up empty (the car started it, nothing was
        // restored or played yet). No save of it (the last one, or a delayed one after the car changes shuffle or repeat)
        // may replace the queue on disk with an empty one: the next reconnect's resume would find nothing. A queue the
        // listener cleared is still saved: the player held songs before (see [heldSongs], also set as the timeline fills).
        if (count > 0) heldSongs = true else if (!heldSongs) return
        val text = queueTextOf(player, c.queue)
        placeKeeper.saved(currentPlace())
        if (now) writeQueue(text()) else scope.launch(queueWriter) { writeQueue(text()) }
    }

    /** Whether this service's player has held songs yet (see [saveQueue]). */
    private var heldSongs = false

    private val queueWriter = Dispatchers.IO.limitedParallelism(1)

    @Synchronized private fun writeQueue(text: String) {
        runCatching { writeAtomically(queueFile, text) }
    }

    /** A saved queue's songs as the player's items, the listener's added copies marked again. */
    private fun queueItems(songs: List<Song>, marked: Set<Int>, resolveLocal: Boolean = false) =
        songs.mapIndexed { i, s ->
            val mi = if (resolveLocal) s.toMediaItem(localFile = c.localFileFor(s), localReady = true) else s.toMediaItem()
            if (i in marked) mi.withQueuedMark(true) else mi
        }

    /** True while [restoreQueue] puts the saved queue back: the offline rule leaves the place it stopped at alone. */
    private var restoring = false
    /** One restore at a time: the startup's, and one a press asked for while it was still reading. */
    private val restoreLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun restoreQueue() = restoreLock.withLock {
        // Something (a press, a car, a spoken request) has the queue already: it wins over the one saved before launch.
        if (player.mediaItemCount > 0) return@withLock
        restoring = true
        try {
            restoreQueueNow()
        } finally {
            restoring = false
        }
    }

    private fun restoreQueueSync() {
        if (player.mediaItemCount > 0) return
        val q = runCatching { InnerTube.json.decodeFromString(SavedQueue.serializer(), queueFile.readText()) }.getOrNull() ?: return
        applyRestoredQueue(q, queueItems(q.songs, q.marked.toSet(), resolveLocal = false))
    }

    private suspend fun restoreQueueNow() {
        // The file and its JSON: a queue of thousands is megabytes, and this is the app's first frame.
        val q = withContext(Dispatchers.IO) {
            runCatching { InnerTube.json.decodeFromString(SavedQueue.serializer(), queueFile.readText()) }.getOrNull()
        } ?: return
        if (q.songs.isEmpty()) {
            if (q.repeat != Player.REPEAT_MODE_OFF) player.repeatMode = q.repeat
            if (q.shuffle) player.shuffleModeEnabled = true
            return
        }
        // Each song's item, and the file on the phone it plays from: off the main thread, so the factory doesn't have to
        // normalise and match every song as it's added.
        val items = withContext(Dispatchers.Default) {
            queueItems(q.songs, q.marked.toSet(), resolveLocal = true)
        }
        // A press that came while the queue was read has it now.
        if (player.mediaItemCount > 0) return
        applyRestoredQueue(q, items)
    }

    private fun applyRestoredQueue(q: SavedQueue, items: List<MediaItem>) {
        // Repeat and shuffle are how the listener listens, kept with nothing lined up too (#241: the song swiped away from
        // the mini player, then Prism closed, and repeat was off again).
        if (q.songs.isEmpty()) {
            if (q.repeat != Player.REPEAT_MODE_OFF) player.repeatMode = q.repeat
            if (q.shuffle) player.shuffleModeEnabled = true
            return
        }
        // A queue started while the player was still coming up has set its own bookkeeping already: that stays.
        val before = c.queue.source.value
        val untouched = before == QueueSource(QueueKind.OTHER, "")
        // I257: a queue saved in Smart Shuffle keeps its kind, or no more picks would be added to it. [still]: only the
        // service ended, and the app still holds this queue (a list just started has Smart Shuffle off at this point).
        val smartKind = QueueKind.entries.firstOrNull { q.smart && q.shuffle && it.name == q.smartKind }
        val still = smartKind != null && c.queue.smartShuffle.value && before.kind == smartKind && before.title == q.title
        c.queue.source.value = when {
            still -> before
            smartKind != null && untouched -> QueueSource(smartKind, q.title, originId = q.smartOrigin)
            else -> QueueSource(QueueKind.OTHER, q.title)
        }
        val (index, position) = PlaceKeeper.start(q.songs.map { it.id }, q.index, q.positionMs, keptPlace(), placeIsNewer = true)
        player.setMediaItems(items, index.coerceIn(0, q.songs.lastIndex), position)
        restoredIdle = true
        // Shuffle and repeat as they were, in the same order.
        if (q.shuffle) {
            if (q.shuffleOrder.size == q.songs.size && q.shuffleOrder.sorted() == q.songs.indices.toList()) {
                player.setShuffleOrder(HistoryShuffleOrder(q.shuffleOrder.toIntArray()) { player.currentMediaItemIndex })
            } else reshuffle()
            player.shuffleModeEnabled = true
        }
        if (q.repeat != Player.REPEAT_MODE_OFF) player.repeatMode = q.repeat
        // Only now, in play order (I147): set before the items, their transition looked for added copies still to come
        // with shuffle not back on yet, and dropped one that comes later only in shuffle order.
        if (untouched) {
            c.queue.autoplayStart.value = q.autoplayStart.takeIf { it in 0..q.songs.size } ?: -1
            c.queue.userQueued.value = q.queued.toSet()
            // As on that transition: the song playing isn't "next in queue" unless an added copy of it is still to come.
            player.currentMediaItem?.mediaId?.let { if (!player.addedCopyComing(it)) c.queue.userQueued.value -= it }
            // I257: after shuffle is back on. The [QueueState.smartOn] collector starts after onCreate, so this isn't
            // heard as Smart Shuffle being turned on: no new picks until the songs move on, as usual.
            c.queue.smartPicks.value = q.smartPicks.toSet()
            c.queue.smartShuffle.value = smartKind != null
        }
        // The mini player shows this song: get it ready, so Play starts it straight away.
        player.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() }?.let { id -> scope.launch(Dispatchers.IO) { c.warmUp(id) } }
        // And the one after it (otherwise only a song coming up warms its successor).
        prefetchNext()
    }

    /**
     * #741: a queue restored after a restart sits idle ([restoreQueue] doesn't prepare it), and Android Auto reads an idle
     * session as "nothing playing" (Media3 maps STATE_IDLE to the legacy STATE_NONE): the car showed nothing to resume.
     * When a car connects, the restored song is got ready at its place, paused, as on every good reconnect: the car shows
     * it and one tap resumes it. Offline it is only got ready when the song plays from here (downloaded, or a file on the phone: I203); otherwise it
     * stays as it was (its stream couldn't be had). An error while getting it
     * ready leaves it paused on the same song ([carQuietPrepare]).
     */
    private fun prepareForCar() {
        if (player.playbackState != Player.STATE_IDLE || player.mediaItemCount == 0 || player.playerError != null) return
        if (player.playWhenReady || !canPlayHere(player.currentMediaItem?.mediaId)) return
        carQuietPrepare = true
        restoredIdle = false
        AudioDiagnostics.log("control", "a car connected to the restored queue: getting ${player.currentMediaItem?.mediaId} ready at ${player.currentPosition / 1000} s, paused")
        player.prepare()
    }

    // ------------------------------------------------------------ Session

    private inner class LibraryCallback : MediaLibrarySession.Callback {
        /** Only Prism and the system (Android Auto, Assistant, a watch the system relays) see the library; others only control. */
        private fun mayBrowse(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
            controller.packageName == packageName || controller.isTrusted || isCar(session, controller)

        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            if (isCar(session, controller)) {
                carControllers += controller
                carLyrics.carConnected = true
                prepareForCar()
            }
            if (controller.packageName != packageName) {
                AudioDiagnostics.log("control", "connected: ${controller.packageName} (${if (controller.isTrusted) "trusted" else "not trusted"})")
            }
            val browse = mayBrowse(session, controller)
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailableSessionCommands(
                    (if (browse) MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS else MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS)
                        .buildUpon().apply { if (browse) customCommands.forEach { add(it) } }.build(),
                )
                // Every app may play, pause and skip (#178, #187). Media3 1.11 gives apps it doesn't count as trusted only
                // the read-only player commands, so KDE Connect, "dynamic island" apps and launcher widgets showed the song
                // but their pause and skip were dropped without a word. Android already limits who can reach a media
                // session (the system, notification listeners, apps bound to the exported service), and a music player is
                // there to be controlled.
                .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                .build()
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (carControllers.remove(controller)) carLyrics.carConnected = carControllers.isNotEmpty()
        }

        // Every play, pause or skip another app sends (a widget, KDE Connect, a watch…), so a diagnostics log shows
        // whether a command arrived at all and from whom (#187, #178). Prism's own screens aren't logged.
        override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int {
            if (AudioDiagnostics.enabled && controller.packageName != packageName) {
                val what = when (playerCommand) {
                    Player.COMMAND_PLAY_PAUSE -> "play/pause"
                    Player.COMMAND_STOP -> "stop"
                    Player.COMMAND_PREPARE -> "prepare"
                    Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> "next"
                    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> "previous"
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> "seek"
                    else -> null
                }
                if (what != null) {
                    AudioDiagnostics.log(
                        "control",
                        "$what from ${controller.packageName} (${if (controller.isTrusted) "trusted" else "not trusted"}, " +
                            "service ${if (inForeground()) "in the foreground" else "in the background"}, ${this@PlaybackService.javaClass.simpleName})",
                    )
                }
            }
            // I297 (#812): a car's held next / previous seeks instead of skipping song after song (switch on).
            if (controller.packageName != packageName && isCar(session, controller)) carHoldCommand(controller, playerCommand)?.let { return it }
            return super.onPlayerCommandRequest(session, controller, playerCommand)
        }

        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
            val key = runCatching {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT)
            }.getOrNull()
            val bluetoothKey = key?.action == android.view.KeyEvent.ACTION_DOWN &&
                controllerInfo.packageName == "com.android.bluetooth" && guardAttached
            val toggleKey = key?.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                key?.keyCode == android.view.KeyEvent.KEYCODE_HEADSETHOOK
            val wasPlaying = player.playWhenReady
            if (key?.action == android.view.KeyEvent.ACTION_DOWN) {
                AudioDiagnostics.log("control", "media button ${android.view.KeyEvent.keyCodeToString(key.keyCode)} from ${controllerInfo.packageName}")
                // A pause from the Bluetooth device: on a TWS that can be the switch to its 2.4 GHz receiver. The guard
                // holds it (and keeps the persistent card away) until the pair plays on.
                if (bluetoothKey) when {
                    key.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> playbackGuard.onRemotePause()
                    key.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> {
                        bluetoothPlayKeyAt = SystemClock.elapsedRealtime()
                        playbackGuard.onRemotePlay()
                    }
                    // A single play/pause button, paused: the pair is playing, so this is its switch back.
                    toggleKey && !wasPlaying -> {
                        bluetoothPlayKeyAt = SystemClock.elapsedRealtime()
                        playbackGuard.onRemotePlayToggle()
                    }
                }
            }
            // The notification swiped away (Media3 sends it as a media button with this extra): the listener is closing
            // Prism (Reddit, 1.7.7: it came back once, then sat in "background activity" until stopped by hand).
            if (intent.getBooleanExtra(NOTIFICATION_DISMISSED, false)) {
                val handled = super.onMediaButtonEvent(session, controllerInfo, intent)
                scope.launch { closedFromNotification() }
                return handled
            }
            // I297 (#812): a held next / previous seeks instead of skipping song after song (switch on). Media3 itself
            // drops a key's repeats and skips on every fresh press, which is what a car's hold sends over Bluetooth.
            if (key != null && carHoldKey(session, controllerInfo, key)) return true
            val handled = super.onMediaButtonEvent(session, controllerInfo, intent)
            // A single play/pause button that paused: after the toggle lands, record the possible 2.4 GHz switch.
            if (bluetoothKey && toggleKey && wasPlaying) playbackGuard.onRemotePause()
            return handled
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            // A custom command is Prism's library (like, radio, lyrics), not transport: only for a controller that may browse.
            if (!mayBrowse(session, controller)) return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            if (customCommand.customAction == cardPlayCommand.customAction) {
                // The compatibility card's own Play slot: a play control, not one of its song-choosing buttons.
                pressCardPlay()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            persistentCommands.entries.firstOrNull { it.value.customAction == customCommand.customAction }?.let { (action, _) ->
                pressPersistent(action)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            when (customCommand.customAction) {
                likeCommand.customAction -> songShown()?.toSong()?.let { c.library.toggleLike(it) }
                shuffleCommand.customAction -> {
                    if (!player.shuffleModeEnabled) reshuffle()
                    player.shuffleModeEnabled = !player.shuffleModeEnabled
                }
                repeatCommand.customAction -> player.repeatMode = when (player.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
                lyricsCommand.customAction -> carLyrics.toggle()
                radioCommand.customAction -> player.currentMediaItem?.toSong()?.let { c.player.playRadio(it, announce = true) }
                dislikeCommand.customAction -> songShown()?.toSong()?.let { song ->
                    c.library.setDisliked(song, true)
                    // In a skip-blend: on from the song shown, as a second Next.
                    // The last song in the queue, repeat off: nothing after it (a Next there would restart this song).
                    val shown = if (::skipFade.isInitialized) skipFade.shown else null
                    if (shown != null) { if (hasNextAfter(shown.index)) skipBlend(SkipKind.NEXT) }
                    else if (player.hasNextMediaItem()) player.seekToNextMediaItem()
                }
                back10Command.customAction -> if (!blendSeek { pos, _ -> (pos - 10_000).coerceAtLeast(0) }) {
                    player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0))
                }
                ahead30Command.customAction -> if (!blendSeek { pos, dur -> ahead30(pos, dur) }) {
                    player.seekTo(ahead30(player.currentPosition, player.duration))
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        // ---- Browsing (Android Auto, Assistant, other media browsers)

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            if (!mayBrowse(session, browser)) Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED))
            else
            // Android Auto / the system ask for a "recent" root to offer a resume card. The root's hints say how the car shows
            // folders (cover tiles with the grid on) unless a folder says otherwise.
            Futures.immediateFuture(LibraryResult.ofItem(
                if (params?.isRecent == true) tree.recentRoot() else tree.root(),
                if (params?.isRecent == true) params else tree.rootExtras()?.let { hints ->
                    LibraryParams.Builder().setExtras(android.os.Bundle(params?.extras ?: android.os.Bundle.EMPTY).apply { putAll(hints) })
                        .setOffline(params?.isOffline == true).setSuggested(params?.isSuggested == true).build()
                } ?: params,
            ))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            if (!mayBrowse(session, browser)) return@future LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED)
            val all = tree.children(parentId)
            val from = (page * pageSize).coerceAtMost(all.size)
            LibraryResult.ofItemList(all.subList(from, (from + pageSize).coerceAtMost(all.size)), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
            if (!mayBrowse(session, browser)) return@future LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED)
            tree.item(mediaId)?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = scope.future {
            if (!mayBrowse(session, browser)) return@future LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED)
            val count = tree.search(query)
            session.notifySearchResultChanged(browser, query, count, params)
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            if (!mayBrowse(session, browser)) return@future LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED)
            // This query's results (searched now if the car asks for them without a search first), not the last search's.
            val all = tree.searchItems(query)
            // A car that asks for no pages gets page 0 of Int.MAX_VALUE: worked out in Long, so it can't overflow.
            val from = (page.toLong() * pageSize).coerceIn(0, all.size.toLong()).toInt()
            LibraryResult.ofItemList(all.subList(from, (from.toLong() + pageSize).coerceAtMost(all.size.toLong()).toInt()), params)
        }

        // ---- Playing what a controller picked

        /** A car or voice request starts a new queue: the old one's added songs and Autoplay start go, as on the phone. */
        private fun forgetOldQueue() {
            c.queue.autoplayStart.value = -1
            c.queue.userQueued.value = emptySet()
            c.queue.partySource = null
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> = scope.future {
            mediaItems.flatMap { item ->
                if (item.mediaId.startsWith(MediaTree.SHUFFLE)) tree.shuffleSongs(item.mediaId)?.second.orEmpty().shuffled().map { it.toMediaItem() }
                else if (item.mediaId.startsWith(MediaTree.DJ)) tree.shuffleSongs(item.mediaId)?.second.orEmpty().map { it.toMediaItem() }
                else listOfNotNull((item.toSong() ?: tree.song(item.mediaId, item))?.toMediaItem())
            }
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            val single = mediaItems.singleOrNull()
            // "Hey Google, play … on Prism" (the phone's VoicePlayActivity, or the car's voice button through the
            // session's play-from-search): words and voice extras instead of an id.
            if (single != null && single.mediaId.isBlank() && single.toSong() == null) {
                return@future playVoice(mediaSession, controller, single.requestMetadata.searchQuery, single.requestMetadata.extras)
                    .also { voiceAnsweredAt = SystemClock.elapsedRealtime() }
            }
            // "Shuffle play" at the top of a list.
            if (single != null && single.mediaId.startsWith(MediaTree.SHUFFLE)) {
                tree.shuffleSongs(single.mediaId)?.takeIf { it.second.isNotEmpty() }?.let { (title, list) ->
                    c.queue.source.value = QueueSource(QueueKind.PLAYLIST, title)
                    forgetOldQueue()
                    // A new queue, shuffled: DJ mode ends with the old one (Shuffle in DJ mode would deal a DJ set, #374).
                    c.dj.setOn(false)
                    player.shuffleModeEnabled = true
                    // Shuffled here too, so each "Shuffle play" is a new order rather than the player's last one.
                    return@future MediaSession.MediaItemsWithStartPosition(list.shuffled().map { it.toMediaItem() }, 0, C.TIME_UNSET)
                }
            }
            // "Play as a DJ set" at the top of a list: from the first song, then in the order that blends best (DJ mode,
            // switched on once the songs are in, as the phone's "Play as a DJ set" does).
            if (single != null && single.mediaId.startsWith(MediaTree.DJ)) {
                tree.shuffleSongs(single.mediaId)?.takeIf { it.second.size > 1 }?.let { (title, list) ->
                    c.queue.source.value = QueueSource(QueueKind.PLAYLIST, title)
                    forgetOldQueue()
                    c.dj.setOn(false)
                    player.shuffleModeEnabled = false
                    val first = list.first().id
                    scope.launch {
                        kotlinx.coroutines.withTimeoutOrNull(5_000) {
                            while (player.currentMediaItem?.mediaId != first) kotlinx.coroutines.delay(100)
                        } ?: return@launch
                        c.dj.setOn(true)
                    }
                    return@future MediaSession.MediaItemsWithStartPosition(list.map { it.toMediaItem() }, 0, C.TIME_UNSET)
                }
            }
            // One song tapped in a list: play the list from that song.
            if (single != null && single.toSong() == null) {
                tree.folderOf(single.mediaId)?.let { (title, list) ->
                    val index = list.indexOfFirst { it.id == single.mediaId }.coerceAtLeast(0)
                    c.queue.source.value = QueueSource(QueueKind.PLAYLIST, title)
                    forgetOldQueue()
                    return@future MediaSession.MediaItemsWithStartPosition(list.map { it.toMediaItem() }, index, startPositionMs)
                }
                tree.song(single.mediaId, single)?.let { song ->
                    c.queue.source.value = QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id)
                    forgetOldQueue()
                    c.queue.autoplayContinuation = null
                    return@future MediaSession.MediaItemsWithStartPosition(listOf(song.toMediaItem()), 0, startPositionMs)
                }
            }
            val resolved = mediaItems.mapNotNull { item -> (item.toSong() ?: tree.song(item.mediaId, item))?.toMediaItem() }
            if (resolved.isNotEmpty()) forgetOldQueue()
            MediaSession.MediaItemsWithStartPosition(resolved, startIndex.coerceIn(0, (resolved.size - 1).coerceAtLeast(0)), startPositionMs)
        }

        /**
         * A spoken request ([VoiceSearch]): an artist's songs, an album, a playlist (the listener's own first), liked songs,
         * downloads, a song and its radio, or Search's Top result; "play music" carries on with the last queue. With
         * nothing found the queue is left as it was (it used to be cleared, so the car went silent) and the asker is told
         * why, which Android Auto shows.
         */
        private suspend fun playVoice(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            query: String?,
            extras: Bundle?,
        ): MediaSession.MediaItemsWithStartPosition {
            val request = VoiceSearch.parse(query, extras)
            AudioDiagnostics.log("voice", "\"${query.orEmpty()}\" (${extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_FOCUS) ?: "no focus"}) from ${controller.packageName}: $request")
            if (request == VoiceRequest.Resume) return onPlaybackResumption(session, controller, true).await()
            val pick = try {
                tree.voice(request)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AudioDiagnostics.log("voice", "couldn't search: ${e.javaClass.simpleName} ${e.message.orEmpty()}")
                session.sendError(controller, SessionError(SessionError.ERROR_IO, tr(R.string.voice_search_offline)))
                throw VoiceNotFound(request)
            }
            if (pick == null) {
                AudioDiagnostics.log("voice", "nothing found")
                val heard = query?.trim()?.takeIf { it.isNotEmpty() } ?: request.toString()
                session.sendError(controller, SessionError(SessionError.ERROR_BAD_VALUE, tr(R.string.voice_nothing_found, heard)))
                throw VoiceNotFound(request)
            }
            AudioDiagnostics.log("voice", "playing \"${pick.title}\": ${pick.songs.size} songs")
            forgetOldQueue()
            c.queue.autoplayContinuation = null
            if (pick.radio) {
                val song = pick.songs.first()
                c.queue.source.value = QueueSource(QueueKind.SINGLE, pick.title, seedId = song.id)
                player.shuffleModeEnabled = false
                return MediaSession.MediaItemsWithStartPosition(listOf(song.toMediaItem()), 0, C.TIME_UNSET)
            }
            c.queue.source.value = QueueSource(QueueKind.PLAYLIST, pick.title)
            // Asked to shuffle: shuffled here too, so it's a new order each time (as the car's "Shuffle play" is);
            // otherwise in order, whatever shuffle was left on.
            // A new queue asked shuffled: DJ mode ends with the old one (Shuffle in DJ mode would deal a DJ set, #374).
            if (request.shuffle && pick.songs.size > 1) c.dj.setOn(false)
            player.shuffleModeEnabled = request.shuffle && pick.songs.size > 1
            val list = if (player.shuffleModeEnabled) pick.songs.shuffled() else pick.songs
            return MediaSession.MediaItemsWithStartPosition(list.map { it.toMediaItem() }, pick.start.coerceIn(0, list.lastIndex), C.TIME_UNSET)
        }

        /** Lets the system media controls (and the car) resume the last queue after Prism was closed. */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            val r = withContext(Dispatchers.IO) { resumptionOf(runCatching { queueFile.readText() }.getOrNull(), keptPlace()) }
            AudioDiagnostics.log("control", "resume asked by ${controller.packageName}: " + (r?.let { "${it.songs[it.index].id} at ${it.positionMs / 1000} s" } ?: "nothing saved"))
            if (r == null) {
                MediaSession.MediaItemsWithStartPosition(emptyList(), 0, C.TIME_UNSET)
            } else {
                // (What they had on, whatever it is called: never a party by link's songs.)
                c.queue.partySource = null
                c.queue.source.value = QueueSource(QueueKind.OTHER, r.title)
                MediaSession.MediaItemsWithStartPosition(queueItems(r.songs, r.marked), r.index, r.positionMs)
            }
        }
    }
    // ------------------------------------------------------------ Stats for nerds

    private inner class StatsListener : AnalyticsListener {
        private fun update(block: NerdStats.() -> NerdStats) {
            c.nerdStats.value = c.nerdStats.value.block()
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) = update {
            copy(
                codec = format.codecs ?: format.sampleMimeType ?: codec,
                sampleRate = format.sampleRate.takeIf { it > 0 } ?: sampleRate,
                bitDepth = when (format.pcmEncoding) {
                    C.ENCODING_PCM_8BIT -> 8
                    C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 16
                    C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
                    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 32
                    else -> 0
                },
                channels = format.channelCount.takeIf { it > 0 } ?: channels,
                container = format.containerMimeType ?: container,
                streamBitrateKbps = streamBitrateKbps.takeIf { it > 0 }
                    ?: (format.averageBitrate.takeIf { it > 0 } ?: format.bitrate.takeIf { it > 0 })?.let { it / 1000 } ?: 0,
            )
        }

        // The length isn't always known when a downloaded song starts; fill its bitrate in once it is.
        override fun onTimelineChanged(eventTime: AnalyticsListener.EventTime, reason: Int) {
            val id = player.currentMediaItem?.mediaId ?: return
            if (c.nerdStats.value.streamBitrateKbps <= 0) applyStreamStats(id)
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) = update { copy(decoder = decoderName) }

        override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) =
            update {
                copy(
                    outputEncoding = AudioEffects.encodingName(audioTrackConfig.encoding),
                    outputSampleRate = audioTrackConfig.sampleRate,
                    offload = audioTrackConfig.offload,
                    spatializer = c.settings.current.let { s ->
                        if (s.spatial) "Prism Spatial · ${(s.spatialAmount * 100).roundToInt()}%" else "Off"
                    },
                )
            }

        override fun onBandwidthEstimate(
            eventTime: AnalyticsListener.EventTime,
            totalLoadTimeMs: Int,
            totalBytesLoaded: Long,
            bitrateEstimate: Long,
        ) = update { copy(bandwidthKbps = bitrateEstimate / 1000) }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) = update {
            copy(
                videoResolution = "${format.width}×${format.height}" + if (format.frameRate > 0) " @ ${format.frameRate.toInt()}fps" else "",
                videoCodec = format.codecs ?: format.sampleMimeType ?: "",
            )
        }

        override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) =
            update { copy(droppedFrames = this.droppedFrames + droppedFrames) }

        override fun onAudioUnderrun(
            eventTime: AnalyticsListener.EventTime,
            bufferSize: Int,
            bufferSizeMs: Long,
            elapsedSinceLastFeedMs: Long,
        ): Unit {
            // Background scans back off while the sound is running dry (MixTempo.ease).
            MixTempo.lastUnderrunAt = SystemClock.elapsedRealtime()
            update { copy(underruns = underruns + 1) }
            AudioDiagnostics.session.underrun()
        }
    }

    // ------------------------------------------------------------ Playback diagnostics

    /** What the audio does, for [AudioDiagnostics] (only written while it's on). */
    private inner class DiagnosticsListener : AnalyticsListener {
        private fun at(t: AnalyticsListener.EventTime) = "at ${formatMs(t.currentPlaybackPositionMs)}"
        private fun formatMs(ms: Long) = if (ms < 0) "?" else "%d:%02d.%d".format(ms / 60_000, ms / 1000 % 60, ms / 100 % 10)
        private fun track(cfg: AudioSink.AudioTrackConfig) =
            "${AudioEffects.encodingName(cfg.encoding)} ${cfg.sampleRate} Hz, channel mask ${cfg.channelConfig}, buffer ${cfg.bufferSize} bytes" +
                (if (cfg.offload) ", offload" else "") + (if (cfg.tunneling) ", tunneling" else "")

        override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
            // I310: the track's buffer in ms, for the next output change's line.
            val cfg = audioTrackConfig
            val frameBytes = if (androidx.media3.common.util.Util.isEncodingLinearPcm(cfg.encoding))
                androidx.media3.common.util.Util.getPcmFrameSize(cfg.encoding, Integer.bitCount(cfg.channelConfig)) else 0
            AudioDiagnostics.trackMade(cfg.bufferSize, cfg.sampleRate, frameBytes)
            AudioDiagnostics.log("track", "made: ${track(cfg)} ${at(eventTime)}; outputs ${AudioDiagnostics.devices(this@PlaybackService)}")
        }

        override fun onAudioTrackReleased(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) =
            AudioDiagnostics.log("track", "released: ${track(audioTrackConfig)} ${at(eventTime)}")

        override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) =
            AudioDiagnostics.log("underrun", "the output ran dry ${at(eventTime)}: buffer ${bufferSizeMs} ms, last fed ${elapsedSinceLastFeedMs} ms before")

        override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) =
            AudioDiagnostics.log("sink-error", "${audioSinkError.javaClass.simpleName}: ${audioSinkError.message} ${at(eventTime)}")

        override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) =
            AudioDiagnostics.log("codec-error", "${audioCodecError.javaClass.simpleName}: ${audioCodecError.message} ${at(eventTime)}")

        override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) =
            AudioDiagnostics.log("playing", "audio started coming out ${at(eventTime)}")

        override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) =
            AudioDiagnostics.log("format", "${format.codecs ?: format.sampleMimeType} ${format.sampleRate} Hz ${format.channelCount} ch, pcm ${format.pcmEncoding}")

        override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) =
            AudioDiagnostics.log("decoder", "$decoderName (${initializationDurationMs} ms to start)")

        override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) = AudioDiagnostics.log(
            "state",
            when (state) { Player.STATE_BUFFERING -> "buffering"; Player.STATE_READY -> "ready"; Player.STATE_ENDED -> "ended"; else -> "idle" } +
                " ${at(eventTime)}, ${(player.bufferedPosition - player.currentPosition).coerceAtLeast(0) / 1000} s loaded ahead",
        )

        override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) =
            AudioDiagnostics.log("state", (if (isPlaying) "playing" else "not playing (${player.playbackSuppressionReason.let { if (it == 0) "paused or waiting" else "suppressed: $it" }})") + " ${at(eventTime)}")

        // Why play/pause changed: a refused audio focus (Android 15+ refuses it to apps in the background without a
        // foreground service) shows up here as "audio focus loss" right after a play from another app (#187).
        override fun onPlayWhenReadyChanged(eventTime: AnalyticsListener.EventTime, playWhenReady: Boolean, reason: Int) =
            AudioDiagnostics.log(
                "state",
                (if (playWhenReady) "play" else "pause") + " (" + when (reason) {
                    Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "asked"
                    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "audio focus loss"
                    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "headphones unplugged"
                    Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote"
                    Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "end of song"
                    Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "suppressed too long"
                    else -> "reason $reason"
                } + ") ${at(eventTime)}",
            )

        override fun onMediaItemTransition(eventTime: AnalyticsListener.EventTime, mediaItem: MediaItem?, reason: Int) =
            AudioDiagnostics.log(
                "song",
                if (mediaItem == null) "none (the queue is empty), reason $reason"
                else "${mediaItem.mediaMetadata.title} – ${mediaItem.mediaMetadata.artist} (${mediaItem.mediaId}), reason $reason",
            )

        override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) =
            AudioDiagnostics.log("error", "${error.errorCodeName}: ${error.message} ${at(eventTime)}")
    }
}

/** Normalization's level: songs are brought to this loudness (integrated LUFS, as Spotify and YouTube use). */
/** How YouTube says a song can't be played where the listener is (#93). */
private val UNAVAILABLE = listOf("not available", "unavailable", "isn't available", "in your country")

/**
 * Whether [error] (or what caused it) is YouTube saying the song isn't available, in the listener's country mostly
 * (#93). Not age-restricted or Premium-only songs: those need an account, not another recording.
 */
internal fun unavailableHere(error: Throwable): Boolean =
    error.causes().any { e ->
        if (e is org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException ||
            e is org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException) return@any false
        e is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException ||
            e.message?.let { m -> UNAVAILABLE.any { m.contains(it, ignoreCase = true) } } == true
    }

/** Wear OS watches' companion apps (also in the manifest's `<queries>`): their media controls lay buttons out by slot. */
private val WATCH_COMPANIONS = listOf("com.google.android.apps.wear.companion", "com.google.android.wearable.app")

/** How a stream refusal reads when only an account (age, Premium) or another network would help, not another recording. */
private val NEEDS_MORE_THAN_A_VIDEO = listOf("age-restricted", "Premium", "limiting playback", "sign in to confirm")

/**
 * Whether a song that failed may play from its music video's sound instead (#93, Reddit R2): YouTube says it isn't
 * available here ([unavailableHere]), its stream couldn't be got, or its server kept turning it away ([refused], after
 * the retries). Never for age-restricted or Premium-only songs or a blocked network: the video won't help there.
 */
internal fun wontPlayHere(error: Throwable, refused: Boolean = false): Boolean {
    val chain = error.causes().toList()
    if (chain.any { e ->
            e is org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException ||
                e is org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException ||
                e.message?.let { m -> NEEDS_MORE_THAN_A_VIDEO.any { m.contains(it, ignoreCase = true) } } == true
        }) return false
    return unavailableHere(error) || refused || chain.any { it is com.prism.music.data.stream.StreamException }
}

/**
 * Whether a failure the player reports as the current song's is really about the next one: [failedSong]'s stream, the id
 * the failed lookup was for, read ahead for as the current one ends. [current] and [next]: each song's id and its video's.
 */
internal fun readAheadFailed(failedSong: String?, current: Set<String>, next: Set<String>): Boolean =
    failedSong != null && failedSong !in current && failedSong in next

/**
 * The persistent card's notification: Media3's own, with the system play/pause button left out while the card reports
 * playing. The command itself stays available, because a phone's swipe-away reaches the session as a pause: that is how
 * the card knows it was dismissed and comes back.
 */
@OptIn(UnstableApi::class)
private class PersistentNotificationProvider(context: Context) : DefaultMediaNotificationProvider(context) {
    /** Whether the card is the placeholder, reported as playing. */
    @Volatile var hidePlayPause = false

    override fun getMediaButtons(
        session: MediaSession,
        playerCommands: Player.Commands,
        mediaButtonPreferences: ImmutableList<CommandButton>,
        showPauseButton: Boolean,
    ): ImmutableList<CommandButton> {
        val buttons = super.getMediaButtons(session, playerCommands, mediaButtonPreferences, showPauseButton)
        if (!hidePlayPause) return buttons
        return ImmutableList.copyOf(buttons.filter { it.playerCommand != Player.COMMAND_PLAY_PAUSE })
    }
}

/** How long a song that wouldn't play is shown, with its reason, before the next one starts. */
private const val SKIP_AFTER_FAILURE_MS = 1_500L
/** How long Autoplay's songs are waited for after a last song that wouldn't play. */
private const val AUTOPLAY_WAIT_MS = 15_000L
/** How often the persistent card's Shuffle Quick picks makes today's set again behind the music. */
private const val QUICK_PICKS_REFRESH_EVERY_MS = 30 * 60_000L
/** How often its Shuffle Library songs brings the library and its playlists up to date behind the music. */
private const val LIBRARY_REFRESH_EVERY_MS = 10 * 60_000L
/** How often the service's tick looks anyway while it sleeps with nothing to do. */
private const val TICK_IDLE_LOOK_MS = 30_000L
/** How long a video is out of sight before its picture is turned off (a rotation hides it only for an instant). */
private const val VIDEO_UNSEEN_AFTER_MS = 3_000L
/** While paused, how often the account-history wait looks anyway; and the longest it sleeps at once while playing. */
private const val HISTORY_PAUSED_LOOK_MS = 60_000L

/**
 * The player's wake mode: the processor and Wi-Fi kept awake ([C.WAKE_MODE_NETWORK]), or only the processor
 * ([C.WAKE_MODE_LOCAL]). Only the processor when the song playing ([currentOffline]) and the one after it ([nextOffline],
 * null when there's none) both play from the phone, and nothing else needs the network meanwhile: casting and Listen
 * together talk to other devices, and a download (Download ahead's too) fetches while the music plays. When in doubt,
 * the network.
 */
internal fun playbackWakeMode(currentOffline: Boolean, nextOffline: Boolean?, casting: Boolean, together: Boolean, downloading: Boolean): Int =
    if (currentOffline && nextOffline != false && !casting && !together && !downloading) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK

/**
 * Whether [error] is the audio decoder failing or going away rather than the song's bytes: Android releases a background
 * app's codecs when another one needs them (1.7.9's night check). Unreadable bytes are a [androidx.media3.common.ParserException],
 * handled on their own; a format this phone can't decode has its own error codes and isn't retried.
 */
internal fun stuckPlaying(error: Throwable): Boolean = error.causes().any {
    it is androidx.media3.common.util.StuckPlayerException && it.stuckType == androidx.media3.common.util.StuckPlayerException.STUCK_PLAYING_NO_PROGRESS
}

/** How many times a song whose position stopped moving is tried again ([stuckPlaying]) before it counts as failed. */
private const val STUCK_TRIES = 2

/** The standby service's moment in the foreground (#569): its own id, never Media3's 1001 that the playing one uses. */
private const val STANDBY_NOTIFICATION_ID = 1569

internal fun decoderLost(error: PlaybackException): Boolean =
    (error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED || error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED) &&
        error.causeOf<androidx.media3.common.ParserException>() == null

/** The extra Media3 puts on the media button it sends when its notification is swiped away. */
private const val NOTIFICATION_DISMISSED = "androidx.media3.session.NOTIFICATION_DISMISSED_EVENT_KEY"
/** I297: the name Media3 1.11 gives a media button's caller when the intent names no component (MediaSessionService). */
private const val MEDIA3_SERVICE_CALLER = "androidx.media3.session.MediaSessionService"
/** "Fade on pause and play" (A5): 8 steps of 30 ms. */
private const val PAUSE_FADE_STEPS = 8
private const val PAUSE_FADE_STEP_MS = 30L

/** How far a music video's length may be from its song's for its sound to play in the song's place (#93, Reddit R1). */
private const val SOUND_FROM_SLACK_SEC = 8
/** How long a swap of the current music video waits for its song's stream to be warm (I320, #588). */
private const val CURRENT_WARM_MAX_MS = 1_500L

/** A form's volume (normalization) can still be set this far into it as it was: a figure at the start is no jump. */
private const val SETTLE_MS = 2_000L
/** A form already playing only has its volume changed for a better loudness figure this much apart (dB). */
private const val MIN_MIDSONG_CHANGE_DB = 1.5f
/**
 * A better figure still sets a form's volume this far into it (1.1.3): its measured loudness comes from a scan of the
 * whole song, which lands seconds into the sound, and a first play then lands where every later one does.
 */
internal const val CATCHUP_MS = 20_000L
/** A better figure landing after [SETTLE_MS] has to be at least this far from the one in use to be worth hearing (dB). */
internal const val CATCHUP_MIN_CHANGE_DB = 0.5f
/** How long that change takes (s): slow enough not to be a jump, quick enough to be at the right level through the song. */
internal const val CATCHUP_GLIDE_SEC = 1.5f
/** Queued songs are got ready once the playing one has played this long (not as it starts: that slowed its loading). */
private const val UNDER_WAY_MS = 5_000L
/** The same for a form already on the phone (a local file): nothing is fetched, so its own figure can come sooner. */
private const val LOCAL_FORM_UNDER_WAY_MS = 1_000L
/** "Download on stream" starts saving once the playing song has played this long (starting with it slowed the tap). */
private const val DOWNLOAD_ON_STREAM_MS = 1_500L
/** "Download songs ahead" waits a little longer, so it never competes with the playing song's own stream. */
private const val DOWNLOAD_AHEAD_MS = 2_500L
/** Between the ahead songs saved, so the main thread stays free for playback. */
private const val DOWNLOAD_AHEAD_GAP_MS = 75L
/**
 * How long after switching to a music video its measured offset may still move it to the matching moment (#203);
 * later the video stays where it is and only the lyrics follow the offset.
 */
private const val LATE_VIDEO_SEEK_MS = 3_000L

/** How far what plays may run from the song's own length before diagnostics note it ([PlaybackService.checkLength]). */
private const val LENGTH_MISMATCH_SEC = 8

/** Songs heard this recently aren't added by radio or autoplay again (1.7.9, Reddit: "the same songs over and over"). */
private const val RADIO_REST_MS = 4 * 3_600_000L
/** How long after a spoken request found its songs they may still come in and start playing. */
private const val VOICE_START_MS = 10_000L
/**
 * How long after a Bluetooth device's play key the session's play is that key's (Media3 turns it into a session play,
 * after a double-tap wait for a single play/pause button), not a play control the listener pressed on the phone.
 */
private const val BLUETOOTH_KEY_PLAY_MS = 1_500L
/** How many songs ahead DJ mode scans and orders (a quick scan each: three stretches of the song, a few at once). */
private const val DJ_WINDOW = 40
/** How long DJ mode waits for more scans before putting the queue in order again. */
private const val RESEQUENCE_GAP_MS = 1_500L
/** How many songs ahead (in play order) Smart Shuffle places its picks among. */
private const val SMART_LOOK_AHEAD = 12
/** How many queued songs ahead are got ready (their loudness and edges). */
private const val QUEUE_AHEAD = 3
/** How far ahead the player loads: a whole song (and the start of the next, near its end). */
private const val WHOLE_SONG_MS = 300_000
/** The notification's "ahead 30 s": 30 s on, but never past a second before the song's end ([durationMs] unknown: no end). */
internal fun ahead30(positionMs: Long, durationMs: Long): Long {
    val end = durationMs.takeIf { it != C.TIME_UNSET && it > 0 } ?: Long.MAX_VALUE
    return (positionMs + 30_000).coerceAtMost((end - 1_000).coerceAtLeast(0))
}

/** After [index] in [tl], as Player's own Next counts (repeat one moves on as if it were off): is there a song? */
internal fun hasNextAfter(tl: androidx.media3.common.Timeline, index: Int, repeatMode: Int, shuffle: Boolean): Boolean {
    if (index !in 0 until tl.windowCount) return false
    val repeat = if (repeatMode == Player.REPEAT_MODE_ONE) Player.REPEAT_MODE_OFF else repeatMode
    return tl.getNextWindowIndex(index, repeat, shuffle) != C.INDEX_UNSET
}
