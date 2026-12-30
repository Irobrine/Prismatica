package com.prism.music.download

import com.prism.music.tr
import android.app.Notification
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.media3.exoplayer.scheduler.Scheduler
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.container
import com.prism.music.data.Notifications
import com.prism.music.data.db.toEntity
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AudioQuality
import com.prism.music.data.scan.LyricsScanSnapshot
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.scanJson
import com.prism.music.data.songsByIds
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors

const val DOWNLOAD_CHANNEL = "downloads_quiet"
private const val LEGACY_DOWNLOAD_CHANNEL = "downloads"

/**
 * Ensures the download notification channel uses [NotificationManagerCompat.IMPORTANCE_MIN] and silent presentation
 * so active playback controls stay prominent above downloading progress (I109).
 */
internal fun ensureDownloadChannel(context: Context) {
    val nm = NotificationManagerCompat.from(context)
    nm.deleteNotificationChannel(LEGACY_DOWNLOAD_CHANNEL)
    nm.createNotificationChannel(
        NotificationChannelCompat.Builder(DOWNLOAD_CHANNEL, NotificationManagerCompat.IMPORTANCE_MIN)
            .setName(tr(R.string.downloads))
            .setSound(null, null)
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
    )
}

/**
 * [lossless]: a file on the phone that lossless sync matched to this song (see [LosslessSync]): a lossless one, or with
 * [ownFile] one of your own MP3/AAC/Ogg files (1.8.1, #314), whose quality that is ("MP3 · 320 kbps").
 */
data class DownloadInfo(val song: Song?, val state: Int, val percent: Float, val bytes: Long, val addedAt: Long = 0, val lossless: Boolean = false, val ownFile: String? = null)

/**
 * A list row's download: its own, or for a music video that was downloaded as its song ("Songs, not videos"), the
 * song's ([standIns]: video id -> song id). #315: a playlist's video rows showed as not downloaded.
 */
fun Map<String, DownloadInfo>.forRow(id: String, standIns: Map<String, String>): DownloadInfo? = this[id] ?: standIns[id]?.let { this[it] }

/** [work] for each of [songs], one after another (#621: never all at once, however many there are). */
internal suspend fun inTurn(songs: List<Song>, work: suspend (Song) -> Unit) {
    for (s in songs) work(s)
}

/**
 * A song row's downloaded mark (#385, 1.8.3): downloaded under its id or its song's (#315), or it plays from a file on
 * the phone. Playing matches a file by the song (title, artist, length), while the mark went by id only, so another
 * playlist's id for the same song played the FLAC with no mark. [fromPhone] is asked only while lossless sync has
 * files at all.
 */
fun rowDownloaded(
    song: Song,
    downloads: Map<String, DownloadInfo>,
    standIns: Map<String, String>,
    fromPhone: (Song) -> Boolean,
    /** Whether any download is a lossless file at all, worked out once for the list rather than once per row. */
    anyLossless: Boolean = downloads.values.any { it.lossless },
): Boolean {
    if (downloads.forRow(song.id, standIns)?.state == Download.STATE_COMPLETED) return true
    return anyLossless && !song.isLocal && !song.isVideo && fromPhone(song)
}

/** A song's music video saved for offline: its picture, plus the video's own audio when that isn't the song's. */
data class VideoDownload(val videoId: String, val state: Int, val percent: Float, val bytes: Long)

/** What each part of a video download carries: the song it belongs to and the video's id. */
@kotlinx.serialization.Serializable
private data class VideoPart(val song: Song, val videoId: String)

/** Request ids of a video download's parts (kept apart from song downloads, so they don't list as songs). */
private const val VIDEO_PICTURE = "vpic:"
private const val VIDEO_AUDIO = "vaud:"

/**
 * Where a download waits in the queue, lower first: the song playing now, then the songs after it in the order they'll
 * play, then everything else. A download already coming down is never moved, so it finishes first.
 */
object DownloadPriority {
    /** The song (or video) streaming now: the next one to start. */
    const val PLAYING = 0
    /** The songs after it; [ahead] gives each its turn. */
    const val AHEAD = 1
    /** Anything else (a playlist's Download all, Smart Downloads, a like). */
    const val REST = Int.MAX_VALUE

    /** The rank of the [index]th song after the one playing (0 is the next song). */
    fun ahead(index: Int): Int = AHEAD + index.coerceAtLeast(0)
}

/** [items] in the order a download queue should run them: by [priorityOf], keeping their own order where it's equal. */
internal fun <T> inDownloadPriorityOrder(items: List<T>, id: (T) -> String, priorityOf: (String) -> Int): List<T> =
    items.sortedWith(compareBy { priorityOf(id(it)) })
/** How often a download YouTube refused (403) tries again by itself ([DownloadRepository.retryFailed]). */
private const val AUTO_RETRY_GAP_MS = 6 * 60 * 60_000L
private fun isVideoPart(id: String) = id.startsWith(VIDEO_PICTURE) || id.startsWith(VIDEO_AUDIO)
private fun partSongId(id: String) = id.substringAfter(':')

/**
 * How many songs the listener's own lyrics pass ("Get missing lyrics", "Scan a set of songs") works on at once. A song's
 * time is nearly all waiting on lyric services (several asked per song, some taking seconds to say they haven't got it),
 * so a few at once go through a big set several times as fast; more would ask the same services too much at once and get
 * turned away. The pass at launch stays at one: it runs unasked, in the background.
 */
private const val LISTENER_LYRICS_WIDTH = 3

/**
 * Where a lyrics pass notes (by song id after it, in the lyrics' own tries) that a song's romanized lines couldn't be
 * kept: no song id starts with it, and the note waits as a lyrics look does before the song is tried again.
 */
private const val ROMAN_TRIED = "roman:"

/** How many songs the listener's lyrics pass looks at at once while working out which need anything (local reads only). */
private const val PRE_PASS_WIDTH = 6

/** A lyrics pass's songs, worked through by a few workers at once ([DownloadRepository.backfillLyrics]). */
internal object PassWorkers {
    /**
     * [work]s through [items] with up to [width] at once, each worker taking the next item in order when it's free. [go]
     * is asked before each item is started: once it says no, nothing more is started, and the items under way finish
     * (they're not cancelled: their lyrics are saved first). Returns when every worker has stopped.
     */
    suspend fun <T> run(items: List<T>, width: Int, go: () -> Boolean, work: suspend (T) -> Unit) = kotlinx.coroutines.coroutineScope {
        val next = java.util.concurrent.atomic.AtomicInteger()
        repeat(width.coerceIn(1, items.size.coerceAtLeast(1))) {
            launch {
                while (go()) {
                    val i = next.getAndIncrement()
                    if (i >= items.size) break
                    work(items[i])
                }
            }
        }
    }
}

/**
 * Whether a music video downloads as its song (#186). #390 (1.8.3): only when it would also play as its song ("Songs, not
 * videos: Everywhere"); with "Radios" a video picked from search plays with its own sound, so it downloads that way too,
 * not as the album track.
 */
internal fun downloadsAsSong(song: Song, s: com.prism.music.data.prefs.AppSettings): Boolean =
    song.isVideo && !song.isUpload && !song.isLive && !song.isEpisode && swapsVideos(s)

/** The download stand-ins as kept since 1.8.1 (#315, "download_standins"): video id -> the song id it came down as. */
internal fun readStandIns(prefs: android.content.SharedPreferences): Map<String, String> =
    prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

/** "Songs, not videos: Everywhere" (#80): a music video in any list plays, and downloads, as its song. */
fun swapsVideos(s: com.prism.music.data.prefs.AppSettings): Boolean = s.radioSongsOnly && s.songsEverywhere

/**
 * "Also download each music video's song" (Settings → Scans → Music videos): whether a music video's song is queued for
 * download. Only for a video downloaded (or being downloaded) as itself — one kept as its song's stand-in already is the
 * song — and only while the song has no download of any kind: one here, waiting or failed is left as it is (Failed
 * downloads tries a failed one again). A song the listener deleted, or marked to skip in lists' downloads, stays away.
 */
internal fun alsoGetSong(on: Boolean, videoKeptAsItself: Boolean, songState: Int?, removedByYou: Boolean, skipped: Boolean): Boolean =
    on && videoKeptAsItself && songState == null && !removedByYou && !skipped

@OptIn(UnstableApi::class)
class DownloadRepository(private val context: Context, private val c: AppContainer, scope: CoroutineScope) {

    val manager: DownloadManager = DownloadManager(
        context,
        c.databaseProvider,
        c.downloadCache,
        c.downloadDataSourceFactory(),
        Executors.newFixedThreadPool(4),
    ).apply {
        maxParallelDownloads = 4
        // Each of Media3's tries has a fresh link: as many as there are ways to get one, no more (#185's log: the same
        // refused songs fetched and refused all day long). It was 3 while there were three.
        minRetryCount = com.prism.music.data.stream.LinkTries.FRESH
        requirements = Requirements(if (c.settings.current.downloadWifiOnly) Requirements.NETWORK_UNMETERED else Requirements.NETWORK)
    }

    /** Downloads Prism made itself, and lossless files on the phone ([LosslessSync]); both show as downloads. */
    private val _media = MutableStateFlow<Map<String, DownloadInfo>>(emptyMap())
    private val _lossless = MutableStateFlow<Map<String, DownloadInfo>>(emptyMap())
    private val _downloads = MutableStateFlow<Map<String, DownloadInfo>>(emptyMap())
    val downloads: StateFlow<Map<String, DownloadInfo>> = _downloads
    /**
     * Music videos that were downloaded as their song (#186, "Songs, not videos"), video id -> the song's id: a
     * playlist's video row shows its song's download (#315: those rows read "not downloaded" whatever was saved).
     */
    private val standInPrefs = context.getSharedPreferences("download_standins", Context.MODE_PRIVATE)
    private val _standIns = MutableStateFlow(readStandIns(standInPrefs))

    private fun standIn(videoId: String, songId: String) {
        if (videoId == songId || _standIns.value[videoId] == songId) return
        _standIns.value = _standIns.value + (videoId to songId)
        standInPrefs.edit().putString(videoId, songId).apply()
        publish()
    }

    /**
     * Downloads the listener deleted themselves, by id, until they download that song again: "Also download each music
     * video's song" doesn't fetch them back. Kept apart from [KeptPlaylists]' notes, which only last while a playlist is
     * kept, and in the Downloads part of backups.
     */
    private val removedPrefs = context.getSharedPreferences("download_removed_by_you", Context.MODE_PRIVATE)

    /** When each finished download completed (ms), for Library → Songs' "Date added"; missing ones fall back to Media3's start time. */
    private val completedPrefs = context.getSharedPreferences("download_added_times", Context.MODE_PRIVATE)

    private fun noteRemovedByYou(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val e = removedPrefs.edit()
        ids.forEach { e.putBoolean(it, true) }
        e.apply()
    }

    private fun forgetRemoved(ids: Collection<String>) {
        val had = ids.filter(removedPrefs::contains)
        if (had.isEmpty()) return
        val e = removedPrefs.edit()
        had.forEach(e::remove)
        e.apply()
    }

    /**
     * The id a download is kept under: a music video downloaded as its song is kept under the song's, and so (1.8.7
     * §3.2) is one whose song is known while videos play as their songs: the same rows the downloaded mark goes by.
     */
    private fun keptAs(id: String): String = if (id in _media.value || id in _lossless.value) id else rowsKeptAs()[id] ?: id

    /** Row id -> the song id its download is kept under ([com.prism.music.data.meta.PlaysAsRules.keptAs]). */
    private fun rowsKeptAs(): Map<String, String> = c.downloadStandIns.value

    private fun publish() {
        _downloads.value = _lossless.value + _media.value
        // The stand-ins are one of PlaysAs' sources; what rows are kept as comes back from it.
        c.plays.setDownloaded(_standIns.value) { id -> _downloads.value[id]?.song }
        c.downloadStandIns.value = c.plays.keptAs(swapsVideos(c.settings.current))
        c.downloadState.value = _downloads.value
        c.smartPickBytes = _smartIds.value.sumOf { _media.value[it]?.bytes ?: 0L }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Songs Smart Downloads picked (the songs table's `smartDownload` flag), so their space and network rule are known. */
    private val _smartIds = MutableStateFlow<Set<String>>(emptySet())
    val smartIds: StateFlow<Set<String>> = _smartIds

    /** Re-reads which downloads are Smart Downloads' picks (after it adds or drops some). */
    fun refreshSmartIds() {
        c.scope.launch(Dispatchers.IO) {
            _smartIds.value = runCatching { c.db.songs().smartDownloads().map { it.id }.toSet() }.getOrDefault(_smartIds.value)
            publish()
            applyRequirements()
            c.trimSongCache()
        }
    }

    /**
     * Downloads wait for Wi-Fi when they're set to; Smart Downloads' picks may use mobile data when it's allowed to,
     * so while only picks are waiting, any network will do (a song you download yourself still waits for Wi-Fi).
     */
    private fun applyRequirements() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { mainHandler.post { applyRequirements() }; return }
        val s = c.settings.current
        val waiting = { d: DownloadInfo -> d.state == Download.STATE_QUEUED || d.state == Download.STATE_DOWNLOADING }
        val smart = _smartIds.value
        val picksOnly = s.smartDownloads && s.smartDownloadsCellular && !c.dataSaving() &&
            _media.value.any { (id, d) -> id in smart && waiting(d) } &&
            _media.value.none { (id, d) -> id !in smart && waiting(d) } &&
            _videoParts.value.values.none { it.state == Download.STATE_QUEUED || it.state == Download.STATE_DOWNLOADING }
        // I296 (1.8.9.6): "Download now" on the Waiting for Wi-Fi hint lets the songs asked for that way use mobile data once.
        // The network rule is one for all downloads, so any other song still waiting is held (stopped) meanwhile.
        // An id stays only while its download waits (or just asked: it may not have reached the list yet); on an unmetered
        // network nothing needs holding any more.
        if (_cellularOnce.isNotEmpty()) _cellularOnce = OnceOnMobile.prune(
            _cellularOnce, _media.value.filterValues(waiting).keys, android.os.SystemClock.elapsedRealtime(), unmetered = !c.network.metered.value,
        )
        val once = OnceOnMobile.plan(
            songs = _media.value.filterValues(waiting).keys,
            videoParts = _videoParts.value.filterValues { it.state == Download.STATE_QUEUED || it.state == Download.STATE_DOWNLOADING }.keys,
            once = _cellularOnce.keys, held = _wifiHeld,
        )
        if (_cellularOnce.isNotEmpty()) {
            for (id in once.hold) { manager.setStopReason(id, WIFI_HOLD_STOP); _wifiHeld += id }
        } else if (_wifiHeld.isNotEmpty()) {
            for (id in _wifiHeld) manager.setStopReason(id, Download.STOP_REASON_NONE)
            _wifiHeld = emptySet()
        }
        val req = Requirements(if (s.downloadWifiOnly && !picksOnly && !once.mobile) Requirements.NETWORK_UNMETERED else Requirements.NETWORK)
        if (manager.requirements != req) manager.requirements = req
    }

    /** Songs the listener let download over mobile data once ("Download now"), and the others held back meanwhile (main thread). */
    private var _cellularOnce: Map<String, Long> = emptyMap()
    private var _wifiHeld: Set<String> = emptySet()
    private val wifiHint = WifiHint { android.os.SystemClock.elapsedRealtime() }

    /**
     * A tap on a Download button (the ⋯ menu, the player's button, its options). Downloads like [download], and when
     * the song has to wait because the phone is on mobile data with "Wi-Fi only" on, says so once a minute, with a way
     * to download this one song now (I296, #810).
     */
    fun wouldHint(song: Song): Boolean =
        !song.isLocal && !song.isRss && wifiHint.peek(c.settings.current.downloadWifiOnly, c.network.online.value, c.network.metered.value)

    fun downloadFromTap(song: Song) {
        download(song)
        if (song.isLocal || song.isRss) return
        if (!wifiHint.take(c.settings.current.downloadWifiOnly, c.network.online.value, c.network.metered.value)) return
        c.looks.offerAction(tr(R.string.waiting_for_wi_fi), tr(R.string.download_now)) { downloadNow(song) }
    }

    /** "Download now": this song, over mobile data, this once. */
    fun downloadNow(song: Song) {
        c.scope.launch {
            // The id that really downloads: a music video comes down as its song (when that is how it plays).
            val real = if (!song.isLocal && downloadsAsSong(song, c.settings.current)) runCatching { c.player.songFor(song)?.id }.getOrNull() else null
            mainHandler.post {
                val now = android.os.SystemClock.elapsedRealtime()
                _cellularOnce = _cellularOnce + listOfNotNull(song.id, keptAs(song.id), real).associateWith { now }
                applyRequirements()
                // Past the grace time an id that never showed up in the list stops holding the others.
                mainHandler.postDelayed({ applyRequirements() }, OnceOnMobile.GRACE_MS + 1_000)
            }
        }
    }

    /** Video download parts by request id, and the videos they add up to, by song id. */
    private val _videoParts = MutableStateFlow<Map<String, Download>>(emptyMap())
    private val _videos = MutableStateFlow<Map<String, VideoDownload>>(emptyMap())
    val videos: StateFlow<Map<String, VideoDownload>> = _videos

    private fun publishVideos() {
        _videos.value = _videoParts.value.values.groupBy { partSongId(it.request.id) }.mapNotNull { (songId, parts) ->
            val videoId = parts.firstNotNullOfOrNull { it.part()?.videoId } ?: return@mapNotNull null
            val state = when {
                parts.all { it.state == Download.STATE_COMPLETED } -> Download.STATE_COMPLETED
                parts.any { it.state == Download.STATE_FAILED } -> Download.STATE_FAILED
                parts.any { it.state == Download.STATE_DOWNLOADING } -> Download.STATE_DOWNLOADING
                else -> Download.STATE_QUEUED
            }
            songId to VideoDownload(videoId, state, parts.map { it.percentDownloaded.coerceAtLeast(0f) }.average().toFloat(), parts.sumOf { it.bytesDownloaded })
        }.toMap()
        c.videoState.value = _videos.value
    }

    private fun Download.part(): VideoPart? = runCatching { InnerTube.json.decodeFromString(VideoPart.serializer(), String(request.data)) }.getOrNull()

    private val lyricTries = context.getSharedPreferences("download_lyrics", Context.MODE_PRIVATE)
    /**
     * How many songs' lyrics are asked for at once, between a lyrics pass and the downloads finishing: room for the
     * listener's pass's [LISTENER_LYRICS_WIDTH] songs and one download's besides, so a download landing mid-pass doesn't
     * slow the pass down to two, nor wait for it to end.
     */
    private val lyricGate = kotlinx.coroutines.sync.Semaphore(LISTENER_LYRICS_WIDTH + 1)
    private val _lyricsWorking = MutableStateFlow(0)
    /** How many downloaded songs are having their lyrics fetched right now. */
    val lyricsWorking: StateFlow<Int> = _lyricsWorking
    private val _lyricsPass = MutableStateFlow<Pair<Int, Int>?>(null)
    /** The lyrics pass over downloads under way: songs done and songs it's getting lyrics for. Null when none runs. */
    val lyricsPass: StateFlow<Pair<Int, Int>?> = _lyricsPass
    private var lyricsJob: kotlinx.coroutines.Job? = null
    /** The current pass's stop: set by a Stop, or by a newer pass taking over once the song it's on is saved. */
    private var lyricsStop: java.util.concurrent.atomic.AtomicBoolean? = null
    /**
     * The listener's pass's songs not done yet (by id, in the pass's order), and how many it set out with: a stopped one
     * carries on from them. Guarded by [lyricTries]: several songs finish at once ([LISTENER_LYRICS_WIDTH]).
     */
    private val lyricsLeft = LinkedHashMap<String, Song>()
    @Volatile private var lyricsTotal = 0
    /** Whether the listener's pass under way (or stopped part-way) asks again for songs looked up in the last few days. */
    @Volatile private var lyricsSkipWait = true
    /** The explicit catalogue a forced pass was started with, kept across a stop and a process restart. */
    @Volatile private var lyricsPassSongs: List<Song>? = null
    /** A keep-up's pass (Keep sets scanned): as wide as the listener's, but none started while music plays. */
    @Volatile private var lyricsGentle = false
    /** Whether [lyricsStop] is a forced pass with a durable record, and which orchestration owns that record. */
    @Volatile private var lyricsCheckpointed = false
    @Volatile private var lyricsOwner: String? = null
    /** The current forced pass's identity; a queued Stop may act only on the run it belongs to. */
    @Volatile private var lyricsRunId: String? = null
    private val _lyricsRunning = MutableStateFlow(false)
    /** A Get missing lyrics pass is under way (or about to start): [LyricsService] keeps it going and shows it. */
    val lyricsRunning: StateFlow<Boolean> = _lyricsRunning
    private val _lyricsPaused = MutableStateFlow(false)
    /** A Get missing lyrics pass was stopped part-way: [lyricsPass] keeps its count, and the next one carries on. */
    val lyricsPaused: StateFlow<Boolean> = _lyricsPaused
    private val _lyricLevels = MutableStateFlow<Map<String, Int>>(emptyMap())
    /** Saved lyrics per downloaded song, as [com.prism.music.data.lyrics.LyricsRepository.level]. */
    val lyricLevels: StateFlow<Map<String, Int>> = _lyricLevels
    // Above init: its background work and listeners use them straight away.
    private val _waiting = MutableStateFlow(false)
    /** Downloads are held back by their network rule (waiting for Wi-Fi). */
    val waitingForNetwork: StateFlow<Boolean> = _waiting
    private val failurePrefs = context.getSharedPreferences("download_failures", Context.MODE_PRIVATE)
    private val _failures = MutableStateFlow(failurePrefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap())
    /** Why each failed download failed, in words ([DownloadFailures], #98); kept until it finishes or is removed. */
    val failures: StateFlow<Map<String, String>> = _failures
    private val premiumFailurePrefs = context.getSharedPreferences("download_failure_premium", Context.MODE_PRIVATE)
    private val _premiumFailures = MutableStateFlow(premiumFailurePrefs.all.mapNotNull { (k, v) -> (v as? Boolean)?.let { k to it } }.toMap())
    /** Whether each failed download failed due to YouTube Music Premium restrictions. */
    val premiumFailures: StateFlow<Map<String, Boolean>> = _premiumFailures

    fun isPremiumFailure(
        id: String,
        failuresMap: Map<String, String> = _failures.value,
        premiumMap: Map<String, Boolean> = _premiumFailures.value,
    ): Boolean = premiumMap[id] ?: DownloadFailures.isPremiumReason(failuresMap[id])

    private fun noteFailure(id: String, why: String?, isPremium: Boolean = false) {
        if (why == null) {
            if (id in _failures.value) {
                _failures.update { it - id }
                failurePrefs.edit().remove(id).apply()
            }
            if (id in _premiumFailures.value) {
                _premiumFailures.update { it - id }
                premiumFailurePrefs.edit().remove(id).apply()
            }
        } else {
            _failures.update { it + (id to why) }
            failurePrefs.edit().putString(id, why).apply()
            _premiumFailures.update { it + (id to isPremium) }
            premiumFailurePrefs.edit().putBoolean(id, isPremium).apply()
        }
    }
    /** Bytes each running download had at the last look, and how many looks in a row it hasn't moved. */
    private val progressSeen = HashMap<String, Pair<Long, Int>>()
    /** The [retryFailedWhenQuiet] waiting for Prism to be on screen, if one is (declared before init, which starts it). */
    private var retryWait: kotlinx.coroutines.Job? = null
    private val retryLock = Any()
    private val loaded = CompletableDeferred<Unit>()

    /** Waits until [downloads] and [videos] hold what was here before Prism started. */
    suspend fun awaitLoaded() = loaded.await()

    init {
        ensureDownloadChannel(context)
        scope.launch(Dispatchers.IO) {
            val map = mutableMapOf<String, DownloadInfo>()
            val parts = mutableMapOf<String, Download>()
            val stuck = mutableListOf<String>()
            runCatching {
                manager.downloadIndex.getDownloads().use { cursor ->
                    while (cursor.moveToNext()) {
                        val d = cursor.download
                        if (d.stopReason == WIFI_HOLD_STOP) stuck += d.request.id
                        if (isVideoPart(d.request.id)) parts[d.request.id] = d else map[d.request.id] = d.info()
                    }
                }
            }.onFailure { android.util.Log.e("PrismDownload", "failed to read download index", it) }
            // I296: stop reason 8 is kept in the index; held by a "Download now" before the app died, nothing would let them go.
            if (stuck.isNotEmpty()) mainHandler.post { for (id in stuck) manager.setStopReason(id, Download.STOP_REASON_NONE) }
            // One that changed while the list was read is newer than what was read.
            _media.update { map + it }
            _videoParts.update { parts + it }
            publish()
            publishVideos()
            loaded.complete(Unit)
            refreshSmartIds()
            // Songs downloaded before lyrics came with them (or while offline) get theirs now.
            backfillLyrics()
            // ...and their animated covers, if they waited for Wi-Fi.
            saveCanvases()
            // ...and their covers, so they show offline (#54).
            saveCovers()
            // Downloads that failed (a stream link that ran out, a dropped connection) try again by themselves (#55).
            retryFailedWhenQuiet()
            _waiting.value = manager.notMetRequirements != 0
        }.invokeOnCompletion { loaded.complete(Unit) }
        c.network.onReconnect { retryFailedWhenQuiet(); saveCovers() }
        watchStalls(scope)
        manager.addListener(object : DownloadManager.Listener {
            override fun onDownloadChanged(manager: DownloadManager, download: Download, finalException: Exception?) {
                if (isVideoPart(download.request.id)) {
                    _videoParts.update { it + (download.request.id to download) }
                    publishVideos()
                    applyRequirements()
                    if (download.state == Download.STATE_QUEUED && download.request.id in awaitingPlacement) scheduleReorder()
                    // Kept for the parts too: a refused one waits its turn before it tries again by itself ([retryFailed]).
                    when (download.state) {
                        Download.STATE_FAILED -> noteFailure(download.request.id, DownloadFailures.describe(finalException))
                        Download.STATE_COMPLETED -> noteFailure(download.request.id, null)
                    }
                    return
                }
                if (download.state == Download.STATE_COMPLETED && !completedPrefs.contains(download.request.id)) {
                    completedPrefs.edit().putLong(download.request.id, System.currentTimeMillis()).apply()
                }
                _media.update { it + (download.request.id to download.info()) }
                publish()
                applyRequirements()
                if (download.state == Download.STATE_QUEUED && download.request.id in awaitingPlacement) scheduleReorder()
                when (download.state) {
                    Download.STATE_FAILED -> {
                        c.setDownloadAccount(download.request.id, null)
                        noteFailure(
                            download.request.id,
                            DownloadFailures.describe(finalException),
                            DownloadFailures.isPremium(finalException),
                        )
                        android.util.Log.w("PrismDownload", "failed ${download.request.id}", finalException)
                        soundOfVideoInstead(download, finalException)
                    }
                    Download.STATE_COMPLETED -> {
                        c.setDownloadAccount(download.request.id, null)
                        noteFailure(download.request.id, null)
                    }
                }
                holdInBackground()
                // A pick that arrived takes its space from the song cache.
                if (download.state == Download.STATE_COMPLETED && download.request.id in _smartIds.value) c.trimSongCache()
                if (download.state == Download.STATE_COMPLETED) download.info().song?.let { s ->
                    c.scope.launch(Dispatchers.IO) { ensureLyrics(s) }
                    c.scope.launch(Dispatchers.IO) { saveCover(s) }
                    // Its animated cover is kept with it (on Wi-Fi, unless allowed on mobile data; [saveCanvases] catches up).
                    saveCanvas(s)
                }
            }

            override fun onRequirementsStateChanged(manager: DownloadManager, requirements: Requirements, notMetRequirements: Int) {
                _waiting.value = notMetRequirements != 0
            }

            override fun onDownloadRemoved(manager: DownloadManager, download: Download) {
                // A waiting download taken out to be put in priority order comes straight back: it keeps its format,
                // its cover and its place in the list (only its turn changes).
                if (reorderRemoved(download.request.id)) {
                    if (isVideoPart(download.request.id)) {
                        _videoParts.update { it - download.request.id }
                        publishVideos()
                    } else {
                        _media.update { it - download.request.id }
                        publish()
                        applyRequirements()
                    }
                    return
                }
                if (isVideoPart(download.request.id)) {
                    _videoParts.update { it - download.request.id }
                    priorities.remove(download.request.id)
                    awaitingPlacement.remove(download.request.id)
                    publishVideos()
                    noteFailure(download.request.id, null)
                    return
                }
                _media.update { it - download.request.id }
                completedPrefs.edit().remove(download.request.id).apply()
                priorities.remove(download.request.id)
                awaitingPlacement.remove(download.request.id)
                _cellularOnce = _cellularOnce - download.request.id
                publish()
                applyRequirements()
                c.setDownloadAccount(download.request.id, null)
                noteFailure(download.request.id, null)
                c.forgetDownloadFormat(download.request.id)
                c.setDownloadSound(download.request.id, null)
                c.canvasStore.forgetDownloads(listOf(download.request.id))
                // 1.8.6: its loop from the music video goes back to the recent ones.
                c.canvasAhead.forgetDownloads(listOf(download.request.id))
            }
        })
        scope.launch {
            c.losslessSync.songs.collect { synced ->
                val known = _lossless.value
                _lossless.value = synced.mapValues { (id, v) ->
                    DownloadInfo(
                        v.first, Download.STATE_COMPLETED, 100f, v.second.size,
                        known[id]?.addedAt ?: v.second.modified.takeIf { it > 0 }?.times(1000L) ?: System.currentTimeMillis(), lossless = true,
                        ownFile = v.second.takeIf { it.lossy }?.let(com.prism.music.data.local.OwnFiles::label),
                    )
                }
                publish()
                // Lyrics come with synced songs too, like with any download (same Wi-Fi-only rule).
                if (!c.network.isOfflineMode()) {
                    val metered = c.network.isMeteredNow()
                    if (!metered || !c.settings.current.downloadWifiOnly) {
                        // One song at a time (#621): a launch per song started every synced song's look at its file at
                        // once, at every start (the first list counts them all as new).
                        val fresh = synced.keys.filter { it !in known }.mapNotNull { id -> synced[id]?.first }
                        if (fresh.isNotEmpty()) c.scope.launch(Dispatchers.IO) { inTurn(fresh) { s -> ensureLyrics(s) } }
                    }
                }
            }
        }
        // Back on Wi-Fi: covers that waited for it are saved.
        runCatching {
            context.getSystemService(android.net.ConnectivityManager::class.java)?.registerNetworkCallback(
                android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED).build(),
                object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) { if (!c.network.isOfflineMode()) saveCanvases() }
                },
            )
        }
        scope.launch {
            kotlinx.coroutines.flow.combine(c.settings.flow, c.network.metered) { _, _ -> Unit }.collect { applyRequirements() }
        }
        // Back on Wi-Fi: nothing needs holding for a "Download now" any more (I296).
        scope.launch { c.network.metered.collect { applyRequirements() } }
        scope.launch(Dispatchers.Main) { c.visible.collect { holdInBackground() } }
        // Once the music has loaded, so downloads don't hold it up.
        scope.launch(Dispatchers.Main) { loaded.await(); c.visible.collectLatest { if (it) { c.quietNetwork(); goOn() } } }
        scope.launch(Dispatchers.Main) { c.network.offlineMode.collect { holdOffline(it) } }
    }

    /** Downloads held back while Prism is out of sight ([holdInBackground]); they go on when it's opened. */
    private var heldInBackground = false
    /** Downloads paused while Offline mode is on; resumed when it turns off. */
    private var heldOffline = false

    private fun holdOffline(on: Boolean) {
        if (on) {
            if (!heldOffline) { heldOffline = true; manager.pauseDownloads() }
        } else if (heldOffline) {
            heldOffline = false
            if (!heldInBackground) manager.resumeDownloads()
        }
    }

    /**
     * Downloads left unfinished when Prism was closed go on once it's open again. Media3 starts out paused until its
     * service first comes up, so they stood still until something else was downloaded. Main thread.
     */
    private fun goOn() {
        if (!manager.downloadsPaused || heldOffline || c.network.isOfflineMode()) return
        val done = setOf(Download.STATE_COMPLETED, Download.STATE_FAILED)
        if (_media.value.values.all { it.state in done } && _videoParts.value.values.all { it.state in done }) return
        runCatching { DownloadService.sendResumeDownloads(context, PrismDownloadService::class.java, false) }
            .onFailure { manager.resumeDownloads() }
    }

    /** Media3's service sets the downloads going each time it first comes up, held or not (Offline mode on: an album's songs all failed, one by one). */
    internal fun holdStill() { if (heldOffline || heldInBackground || c.network.isOfflineMode()) manager.pauseDownloads() }

    /**
     * Android 12+ only lets the download service put up its notification (become a foreground service) while Prism is
     * on screen. A download that started or restarted with Prism in the background (Wi-Fi coming back, a stalled one
     * restarted) made Android throw, which closed Prism (GitHub #100's log, 1.7.2). So while Prism isn't showing and
     * nothing is downloading, the downloads wait; ones already running carry on (their notification is already up).
     * Main thread.
     */
    private fun holdInBackground() {
        if (c.visible.value) {
            if (heldInBackground) { heldInBackground = false; if (!heldOffline) manager.resumeDownloads() }
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 31) holdInBackgroundNow()
    }

    /** Hold only when not held yet and nothing is downloading (a running one has its notification up already). */
    internal fun shouldHold(held: Boolean, states: Collection<Int>) = !held && states.none { it == Download.STATE_DOWNLOADING }

    /** Holds downloads while Prism isn't visible so Android 12+ doesn't reject a background foreground-service start (#631). */
    internal fun holdInBackgroundNow() {
        if (c.visible.value) return
        // N3: one that's running carries on ([holdInBackground]'s rule: its notification is up already).
        if (shouldHold(heldInBackground, manager.currentDownloads.map { it.state })) {
            heldInBackground = true
            manager.pauseDownloads()
        }
    }

    /**
     * N3: an add/remove intent sent while Prism was on screen can reach [PrismDownloadService] after it has left. The
     * service doesn't start in the background (#631), so the request goes to the manager directly, as [add] and
     * [remove] do out of sight. True when [intent] was one of those and has been handed over. Main thread.
     */
    internal fun handBackgroundIntent(intent: Intent): Boolean {
        when (intent.action) {
            DownloadService.ACTION_ADD_DOWNLOAD -> {
                val request = androidx.core.content.IntentCompat.getParcelableExtra(
                    intent, DownloadService.KEY_DOWNLOAD_REQUEST, DownloadRequest::class.java,
                ) ?: return false
                manager.addDownload(request)
            }
            DownloadService.ACTION_REMOVE_DOWNLOAD -> manager.removeDownload(intent.getStringExtra(DownloadService.KEY_CONTENT_ID) ?: return false)
            else -> return false
        }
        return true
    }

    /**
     * Starts a download: through the download service while Prism is showing (it puts up the progress notification),
     * else straight into the download manager, since Android doesn't let an app start a service from the background
     * (Smart Downloads' worker ran into that).
     */
    private fun add(request: DownloadRequest, priority: Int = DownloadPriority.REST) {
        if (priority != DownloadPriority.REST) {
            priorities[request.id] = priority
            awaitingPlacement += request.id
        }
        if (c.visible.value) DownloadService.sendAddDownload(context, PrismDownloadService::class.java, request, false)
        else mainHandler.post { manager.addDownload(request) }
        if (priority != DownloadPriority.REST) scheduleReorder()
    }

    /**
     * Ranks of the downloads added for what's playing and the songs after it, by request id. Everything else ranks
     * [DownloadPriority.REST], so a batch added for a playlist keeps its own order after them.
     */
    private val priorities = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * Downloads ranked ahead that the manager hasn't shown as queued yet: as soon as it does (the add is a message
     * away), the waiting queue is put in order, so a slow add isn't left at the end.
     */
    private val awaitingPlacement = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** One reorder is enough for a burst (the playing song, then the songs after it, each added a moment apart). */
    private var reorderScheduled = false

    /** The waiting downloads being taken out before they're added back in order, and the requests to add back. */
    private var reorderRemoveIds: MutableSet<String>? = null
    private var reorderAdds: List<DownloadRequest>? = null
    /** A newer priority arrived while the waiting ones were being taken out: order them once more after this. */
    private var reorderAgain = false

    /** Lets the requests just added reach the download manager, then puts the waiting ones in priority order. */
    private fun scheduleReorder() {
        if (reorderRemoveIds != null) { reorderAgain = true; return }
        if (reorderScheduled) return
        reorderScheduled = true
        mainHandler.postDelayed({
            reorderScheduled = false
            reorderWaiting()
        }, REORDER_AFTER_ADD_MS)
    }

    /**
     * A download started for what's playing now, or one of the songs after it, goes ahead of the rest still waiting:
     * it's put after the ones already coming down (which finish first, as the listener asked) and before a playlist's
     * remaining songs. Waiting downloads are taken out and added back in that order; one already downloading isn't
     * touched, so it keeps its bytes and finishes where it was.
     */
    private fun reorderWaiting() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { mainHandler.post { reorderWaiting() }; return }
        if (reorderRemoveIds != null) { reorderAgain = true; return }
        val all = runCatching { manager.currentDownloads }.getOrDefault(emptyList())
        // These have reached the manager; one still to come triggers another look from onDownloadChanged.
        awaitingPlacement.removeAll(all.map { it.request.id }.toSet())
        // Only ones that haven't started: taking a download out throws away what it has got, and a part-downloaded
        // one (a queue saved from the last run) is left to finish like the ones downloading now.
        val waiting = all.filter { it.state == Download.STATE_QUEUED && it.bytesDownloaded == 0L }
        if (waiting.size < 2) return
        val desired = inDownloadPriorityOrder(waiting, { it.request.id }) { priorities[it] ?: DownloadPriority.REST }
        if (desired.map { it.request.id } == waiting.map { it.request.id }) return
        // Out first. Each removal is a task of its own: adding one back early would only merge with it and keep its
        // old place, so they're added once they've all been taken out (onDownloadRemoved), in the wanted order.
        reorderRemoveIds = waiting.map { it.request.id }.toMutableSet()
        reorderAdds = desired.map { it.request }
        waiting.forEach { manager.removeDownload(it.request.id) }
        // A removal that doesn't answer (a manager quirk) mustn't leave the queue half gone.
        mainHandler.postDelayed({ if (reorderRemoveIds != null) finishReorder(addMissing = true) }, REORDER_REMOVAL_TIMEOUT_MS)
    }

    /** One of the waiting downloads was taken out for a reorder; once all are, they go back in their new order. */
    private fun reorderRemoved(id: String): Boolean {
        val pending = reorderRemoveIds ?: return false
        if (!pending.remove(id)) return false
        if (pending.isEmpty()) finishReorder()
        return true
    }

    /** Adds the waiting downloads back in their new order (all new to the manager, so their order is kept). */
    private fun finishReorder(addMissing: Boolean = false) {
        val ids = reorderRemoveIds ?: return
        val adds = reorderAdds
        reorderRemoveIds = null
        reorderAdds = null
        // On the timeout path a removal may still be on its way: add them all the same rather than leave them out.
        if (adds != null) adds.forEach { manager.addDownload(it) }
        if (addMissing) ids.clear()
        if (reorderAgain) {
            reorderAgain = false
            scheduleReorder()
        }
    }


    /**
     * Starts failed downloads again (#55), with fresh stream links. Before, a download that failed stayed failed for
     * good, still showing how far it had got, and an app restart didn't help.
     */
    /**
     * [retryFailed] at launch and on reconnecting: once Prism is on screen (Android 12+ won't let the download service
     * start from the background: 1.6.8 crashed when Prism was started in the background, by the playback service or a
     * worker, with failed downloads waiting) and once the music has loaded, so the retries don't hold it up.
     */
    private fun retryFailedWhenQuiet() {
        synchronized(retryLock) {
            // One wait at a time: every reconnect used to start another, each looking every 5 seconds for as long as
            // Prism stayed out of sight. The one waiting retries whatever has failed by the time it goes.
            if (retryWait?.isActive == true) return
            retryWait = c.scope.launch {
                while (true) {
                    // Asleep until a screen opens, rather than looking every few seconds.
                    c.visible.first { it }
                    // Started but not yet in front (between onStart and onResume, or behind another app's window): only
                    // then does it look again every few seconds.
                    if (!appOnScreen()) { kotlinx.coroutines.delay(5_000); continue }
                    c.quietNetwork()
                    if (appOnScreen()) { retryFailed(auto = true); break }
                }
            }
        }
    }

    private fun appOnScreen(): Boolean {
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        return info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    /**
     * When each refused download was last tried again by itself. YouTube refusing a link (403) isn't fixed by trying
     * again a minute later: gog-com's log (#185, #188) had 25 such songs re-asked ~170 times each in a day, every launch
     * and reconnect, using data and holding up playback. They go again by themselves at most every [AUTO_RETRY_GAP_MS];
     * "Try again" always works.
     */
    private val autoRetried = context.getSharedPreferences("download_auto_retry", Context.MODE_PRIVATE)

    /** Starts failed downloads again: all of them, or only those in [only] (song ids). [auto]: not asked for by the listener. */
    fun retryFailed(
        only: Set<String>? = null,
        auto: Boolean = false,
        account: com.prism.music.data.model.YtAccount? = null,
    ) {
        if (!c.network.isOnline()) return
        // Automatic retries are background work: Data saver on mobile data leaves them for Wi-Fi. "Try again" still runs.
        if (auto && c.dataSaving()) return
        val now = System.currentTimeMillis()
        val failed = runCatching {
            buildList {
                manager.downloadIndex.getDownloads(Download.STATE_FAILED).use { cursor -> while (cursor.moveToNext()) add(cursor.download) }
            }
        }.getOrDefault(emptyList()).filter { only == null || it.request.id in only }.filter { d ->
            val id = d.request.id
            if (!auto || _failures.value[id]?.contains("403") != true) return@filter true
            val last = autoRetried.getLong(id, 0L)
            (now - last >= AUTO_RETRY_GAP_MS || last > now).also { go -> if (go) autoRetried.edit().putLong(id, now).apply() }
        }
        if (failed.isEmpty()) return
        mainHandler.post {
            for (d in failed) {
                if (account != null) {
                    c.setDownloadAccount(
                        d.request.id,
                        com.prism.music.data.stream.StreamResolver.AccountOverride(account.authUser, account.dataSyncId),
                    )
                    c.setDownloadSound(d.request.id, null)
                } else {
                    c.setDownloadAccount(d.request.id, null)
                    streamOf(d)?.let(c.streams::invalidate)
                }
                // Out of sight, the service would drop the intent (#631), so the manager takes it as [add] does.
                if (c.visible.value) runCatching { DownloadService.sendAddDownload(context, PrismDownloadService::class.java, d.request, false) }
                else manager.addDownload(d.request)
            }
        }
    }

    /**
     * A finished download the player couldn't read (its file is broken: #183, two formats stitched together by a
     * download that resumed in another one): it's thrown away and fetched again, whole. True when it was a download.
     * [unfinished]: one still coming down starts over too (another version was picked: what's come so far is the
     * version before, and finishing it would keep that recording as the song's download).
     */
    fun redownload(id: String, unfinished: Boolean = false): Boolean {
        val d = runCatching { manager.downloadIndex.getDownload(id) }.getOrNull() ?: return false
        if (d.state != Download.STATE_COMPLETED && !(unfinished && d.state in UNFINISHED)) return false
        mainHandler.post {
            streamOf(d)?.let(c.streams::invalidate)
            c.versions.streamedOf(id)?.let(c.streams::invalidate)
            c.setDownloadSound(id, null)
            manager.removeDownload(id)
            c.forgetDownloadFormat(id)
            add(d.request)
        }
        return true
    }

    fun isDownloadedOrQueued(id: String): Boolean {
        val kept = keptAs(id)
        val state = _downloads.value[kept]?.state
        return state == Download.STATE_COMPLETED ||
            state == Download.STATE_DOWNLOADING ||
            state == Download.STATE_QUEUED
    }

    fun redownloadVersion(song: Song, previousPickId: String?): Boolean {
        if (redownload(song.id, unfinished = true)) return true
        val wasDownloaded = isDownloadedOrQueued(song.id) || (previousPickId != null && isDownloadedOrQueued(previousPickId))
        if (!wasDownloaded) return false
        if (song.id in _standIns.value) {
            _standIns.value = _standIns.value - song.id
            standInPrefs.edit().remove(song.id).apply()
            publish()
        }
        download(song, asIs = true)
        return true
    }

    /**
     * Finished song downloads below Premium's 256 kbps (#149): by the format they came in, or, for ones from before
     * Prism kept that (1.7.7.1), by their size against the song's length. Lossless files and videos aren't counted.
     */
    fun belowPremium(): List<String> = _downloads.value.filter { (id, d) ->
        d.state == Download.STATE_COMPLETED && !d.lossless && !isVideoPart(id) && !id.startsWith(Song.LOCAL_PREFIX)
    }.filter { (id, d) ->
        c.downloadedItag(id)?.let { it !in PREMIUM_ITAGS } ?: run {
            val sec = d.song?.durationSec ?: 0
            sec > 30 && d.bytes * 8 / 1000 / sec < PREMIUM_KBPS
        }
    }.keys.toList()

    /** Fetches [ids] again, whole (in Premium quality when it's on and the account has it). */
    fun downloadAgain(ids: Collection<String>) = ids.forEach { redownload(it) }

    /** The notification's Cancel (R14): every download that hasn't finished is taken out; finished ones stay. */
    fun cancelUnfinished() = mainHandler.post {
        manager.currentDownloads.filter { it.state != Download.STATE_COMPLETED }.forEach { manager.removeDownload(it.request.id) }
    }

    /** The YouTube id a download's bytes come from (a video part's is its video's, a stand-in's its video's sound). */
    private fun streamOf(d: Download): String? = if (isVideoPart(d.request.id)) d.part()?.videoId else c.downloadSoundOf(d.request.id) ?: d.request.id

    /**
     * 1.8.7 (#408): a song download YouTube refused every way (its link turned away through all the retries, or no way
     * gave one) comes down as its music video's sound, as playback plays it then (#93, Reddit R2): only a video of the
     * song's length, never for an age-restricted or Premium-only song or a blocked network ([DownloadFallback]). Once per
     * download; what came of the song's own stream goes first, since another recording's bytes can't join it.
     */
    private fun soundOfVideoInstead(d: Download, error: Exception?) {
        val id = d.request.id
        if (isVideoPart(id) || error == null) return
        val song = d.info().song ?: return
        if (!DownloadFallback.mayTry(song, error, already = c.downloadSoundOf(id) != null)) return
        c.scope.launch {
            val video = kotlinx.coroutines.withContext(Dispatchers.IO) {
                c.queue.counterparts[song.id] ?: runCatching { c.ytm.findMusicVideo(song) }.getOrNull()?.also { c.queue.counterparts[song.id] = it }
            }?.takeIf { it != song.id }
            val videoSec = video?.let { v -> kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { c.streams.durationSec(v, video = true) }.getOrDefault(0L) } } ?: 0L
            if (video == null || !DownloadFallback.sameLength(song.durationSec.toLong(), videoSec)) {
                com.prism.music.playback.AudioDiagnostics.log("download", "$id was refused every way; ${if (video == null) "no music video for it" else "its music video $video runs ${videoSec}s, not ${song.durationSec}s"}: not downloaded in its place")
                return@launch
            }
            c.setDownloadSound(id, video)
            com.prism.music.playback.AudioDiagnostics.log("download", "$id was refused every way: downloading its music video $video's sound in its place")
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching { c.downloadCache.removeResource(id) }
                c.forgetDownloadFormat(id)
            }
            mainHandler.post { runCatching { add(d.request) } }
        }
    }


    /**
     * Every minute: a download that hasn't moved for three minutes while online (a connection that hung, a stream link
     * that ran out mid-way) is stopped and started again from where it got to, with a fresh link. Only while something
     * is downloading: with nothing to watch, the look every minute only woke the phone.
     */
    private fun watchStalls(scope: CoroutineScope) = scope.launch(Dispatchers.Main) {
        kotlinx.coroutines.flow.combine(_media, _videoParts) { songs, parts ->
            songs.values.any { it.state == Download.STATE_DOWNLOADING } || parts.values.any { it.state == Download.STATE_DOWNLOADING }
        }.flowOn(Dispatchers.Default).distinctUntilChanged().collectLatest { downloading ->
            if (!downloading) { progressSeen.clear(); return@collectLatest }
            while (true) {
                kotlinx.coroutines.delay(60_000)
                val running = manager.currentDownloads.filter { it.state == Download.STATE_DOWNLOADING }
                progressSeen.keys.retainAll(running.map { it.request.id }.toSet())
                // Not while Prism is out of sight: a restarted download couldn't put its notification back (Android 12+).
                // Data saver on mobile data leaves a stall alone too: it waits for Wi-Fi with the rest.
                if (!c.network.online.value || !c.visible.value || c.dataSaving()) continue
                for (d in running) {
                    val id = d.request.id
                    val (bytes, still) = progressSeen[id] ?: (-1L to 0)
                    val now = if (d.bytesDownloaded == bytes) still + 1 else 0
                    progressSeen[id] = d.bytesDownloaded to now
                    if (now >= 3) {
                        progressSeen.remove(id)
                        streamOf(d)?.let(c.streams::invalidate)
                        manager.setStopReason(id, STALL_STOP)
                        manager.setStopReason(id, Download.STOP_REASON_NONE)
                    }
                }
            }
        }
    }

    /**
     * Keeps a downloaded song's cover on the phone, for offline (#54): the cover in its lossless file when it's one of
     * those (your own artwork), else the one YouTube Music shows, at full size.
     */
    private suspend fun saveCover(song: Song) {
        if (song.isLocal || song.isRss) return
        val art = c.covers.art(song)?.takeIf { it.startsWith("http") } ?: song.thumbnail
        val lossless = isLosslessOnly(song.id)
        // A cover kept small for the library (an album's, 544 px) is fetched again at full size (#86).
        if (if (lossless) c.artwork.has(art) else c.artwork.hasFull(art)) return
        val file = if (lossless) c.localLossless.match(song)?.uri else null
        if (file != null) {
            val embedded = runCatching {
                val r = android.media.MediaMetadataRetriever()
                try { r.setDataSource(context, file); r.embeddedPicture } finally { r.release() }
            }.getOrNull()
            if (embedded != null && c.artwork.saveBytes(art, embedded)) return
        }
        if (c.network.isOnline() && !c.dataSaving()) c.artwork.save(art)
    }

    /** Covers for every download that doesn't have one kept yet; covers nothing uses any more go. */
    fun saveCovers() {
        c.scope.launch(Dispatchers.IO) {
            val songs = completedSongs()
            for (s in songs) runCatching { saveCover(s) }
            val library = (c.library.playlists.value + c.library.albums.value).map { c.covers.art(it) }
            if (songs.isNotEmpty()) runCatching { c.artwork.prune(songs.map { c.covers.art(it) } + songs.map { it.thumbnail } + c.offline.covers() + library) }
        }
    }

    private fun Download.info() = DownloadInfo(
        song = runCatching { InnerTube.json.decodeFromString(Song.serializer(), String(request.data)) }.getOrNull(),
        // Held back for a "Download now" (I296): it is waiting, not paused by the listener.
        state = if (state == Download.STATE_STOPPED && stopReason == WIFI_HOLD_STOP) Download.STATE_QUEUED else state,
        percent = percentDownloaded,
        bytes = bytesDownloaded,
        addedAt = completedPrefs.getLong(request.id, startTimeMs),
    )

    fun isDownloaded(id: String) = _downloads.value[id]?.state == Download.STATE_COMPLETED

    /**
     * A music video whose lists show [songId] ("Update music videos"): its download is that song's, as for one
     * downloaded as its song (#315), so its row's mark and the kept playlists follow the song that plays.
     */
    fun videoPlaysAs(videoId: String, songId: String) = standIn(videoId, songId)

    /** #385: this song plays from a file on the phone, by the same matcher and settings playback uses. */
    fun playsFromPhone(song: Song): Boolean {
        val kinds = com.prism.music.data.local.OwnFiles.kinds(c.settings.current)
        return kinds.any && c.localLossless.match(song, lossless = kinds.lossless, lossy = kinds.lossy, note = false) != null
    }

    /** True when this song is only here as a lossless file on the phone (not downloaded by Prism). */
    fun isLosslessOnly(id: String) = id in _lossless.value && id !in _media.value

    /**
     * [auto]: asked for by "Also download each music video's song", not by anyone choosing this song, so a song deleted
     * before isn't counted as wanted again (every other caller is, as kept playlists have always counted them).
     */
    fun download(song: Song, asIs: Boolean = false, priority: Int = DownloadPriority.REST, auto: Boolean = false) {
        // A file on the phone is already offline. (Episodes from a feed don't download yet.)
        if (song.isLocal || song.isRss) return
        if (!auto) {
            val wanted = setOf(song.id, keptAs(song.id)) + rowsKeptAs().filterValues { it == song.id }.keys
            c.keptPlaylists.forgive(wanted)
            forgetRemoved(wanted)
        }
        // A lossless file that was taken out of Downloads just comes back.
        if (c.losslessSync.unhide(song.id)) return
        // (A music video already downloaded as its song counts as downloaded.)
        val kept = keptAs(song.id)
        val here = _downloads.value[kept]?.state
        if (here == Download.STATE_COMPLETED || here == Download.STATE_DOWNLOADING || here == Download.STATE_QUEUED) {
            // Already waiting: it may now be the song playing (or one ahead), so its place in the queue moves up.
            if (here == Download.STATE_QUEUED && priority != DownloadPriority.REST) {
                priorities[kept] = priority
                scheduleReorder()
            }
            return
        }
        // A music video comes down as its song (#186) when it would play as its song: the audio, without the video's
        // intro and outro. When there's no song for it, the video's own sound, as before.
        if (!asIs && downloadsAsSong(song, c.settings.current)) {
            c.scope.launch {
                val audio = c.player.songFor(song)
                if (audio != null) {
                    com.prism.music.playback.AudioDiagnostics.log("download", "${song.id} is a music video: downloading its song ${audio.id} instead")
                    standIn(song.id, audio.id)
                    c.videoListSongs.put(song.id, audio)
                }
                download(audio ?: song, asIs = true, priority = priority, auto = auto)
            }
            return
        }
        val request = DownloadRequest.Builder(song.id, android.net.Uri.parse("prism://audio/${song.id}"))
            .setCustomCacheKey(song.id)
            .setData(InnerTube.json.encodeToString(Song.serializer(), song).toByteArray())
            .build()
        c.scope.launch(Dispatchers.IO) {
            c.db.songs().put(song)
            // Lyrics come down with the song (karaoke if any source has it), so they're there offline too.
            ensureLyrics(song, force = true)
            // ...and its loudness, so normalization works offline: the recording that downloads (a picked version plays
            // where the song would, and its bytes are its own), not the song's own.
            val form = c.songCacheKey(song.id)
            if (!c.loudnessIndex.hasYoutube(form)) runCatching { c.ytm.playerExtras(form, c.streams.signatureTimestamp()).loudnessDb?.let { c.loudnessIndex.rememberYoutube(form, it.toFloat()) } }
        }
        add(request, priority)
        // Downloads show their progress in a notification: the first one the listener starts asks, if nothing has.
        if (appOnScreen()) c.askNotifications()
        // A music video downloading with its own sound: its song too, once it's found, with the switch on.
        if (song.isVideo && !song.isUpload && !song.isLive && !song.isEpisode && c.settings.current.behavior.downloadVideoSongs) {
            c.scope.launch { c.player.songFor(song)?.let { alsoDownloadSong(song, it, requested = true) } }
        }
    }

    /**
     * "Also download each music video's song": queues [song], the song found for [video], when the video is downloaded as
     * itself ([requested]: it was just asked for, so it is only queued yet) and [alsoGetSong] agrees. Its place in the
     * queue is any download's, behind what's playing. Nothing links the two: deleting the video keeps the song.
     */
    fun alsoDownloadSong(video: Song, song: Song, requested: Boolean = false) {
        if (song.id == video.id || song.isLocal || song.isRss) return
        val asItself = requested || _media.value[video.id]?.state == Download.STATE_COMPLETED
        val go = alsoGetSong(
            on = c.settings.current.behavior.downloadVideoSongs,
            videoKeptAsItself = asItself,
            songState = _downloads.value[keptAs(song.id)]?.state,
            removedByYou = removedPrefs.contains(song.id),
            skipped = song.id in c.downloadSkips.ids.value,
        )
        if (!go) return
        com.prism.music.playback.AudioDiagnostics.log("download", "${video.id} is downloaded as a music video: downloading its song ${song.id} too")
        download(song, asIs = true, auto = true)
    }

    /** A list's download: everything on it, but for the songs marked to skip (#221). */
    fun downloadAll(songs: List<Song>) = PlaylistDownloads.wanted(songs, c.downloadSkips.ids.value, rowsKeptAs()).forEach(::download)

    /**
     * Marks a song to skip in lists' downloads, or takes that back (#221). One still to come or failed stops there, so it
     * leaves Failed downloads and isn't tried again; one already here stays, since nothing asked for it to be deleted.
     */
    fun setSkipped(id: String, skip: Boolean, song: Song? = null) {
        c.downloadSkips.set(id, skip)
        if (skip && song != null) {
            c.scope.launch(Dispatchers.IO) { c.db.songs().upsert(song.toEntity(c.db.songs().get(song.id))) }
        }
        if (!skip) return
        val here = _downloads.value[keptAs(id)] ?: return
        if (here.state != Download.STATE_COMPLETED) removeMany(listOf(id))
    }

    fun unblockAndRetry(ids: Collection<String>, songs: Map<String, Song> = emptyMap()) {
        if (ids.isEmpty()) return
        c.downloadSkips.removeAll(ids)
        for (id in ids) {
            val kept = keptAs(id)
            c.streams.invalidate(id)
            if (kept != id) c.streams.invalidate(kept)
            c.downloadSoundOf(id)?.let(c.streams::invalidate)
            if (kept != id) c.downloadSoundOf(kept)?.let(c.streams::invalidate)
        }
        c.scope.launch(Dispatchers.IO) {
            val resolved = songs.toMutableMap()
            for (id in ids) {
                if (id !in resolved) _downloads.value[id]?.song?.let { resolved[id] = it }
            }
            val missing = ids.filter { it !in resolved }
            if (missing.isNotEmpty()) resolved.putAll(c.songsByIds(missing))
            val stillMissing = ids.filter { it !in resolved }.toSet()
            if (stillMissing.isNotEmpty()) {
                c.prismLibrary.lists.value.asSequence().flatMap { it.songs.asSequence() }
                    .filter { it.id in stillMissing }
                    .forEach { resolved[it.id] = it }
            }
            var anyUnresolved = false
            for (id in ids) {
                val song = resolved[id]
                if (song != null) {
                    download(song)
                } else {
                    anyUnresolved = true
                    val wanted = setOf(id, keptAs(id)) + rowsKeptAs().filterValues { it == id }.keys
                    c.keptPlaylists.forgive(wanted)
                    forgetRemoved(wanted)
                }
            }
            if (anyUnresolved) c.keptPlaylists.checkCached()
        }
    }

    /** Every song with a download of any kind, whatever state it's in, from the download list itself; null if it can't be read. */
    fun knownIds(): Set<String>? = runCatching {
        buildSet {
            manager.downloadIndex.getDownloads().use { cursor -> while (cursor.moveToNext()) add(cursor.download.request.id) }
            addAll(_downloads.value.keys)
        }
    }.getOrNull()

    // ------------------------------------------------------------ Music videos

    /** The video saved for [songId], once all of it is here (what video mode plays offline). */
    fun downloadedVideoId(songId: String): String? = _videos.value[songId]?.takeIf { it.state == Download.STATE_COMPLETED }?.videoId

    /** Whether the video [videoId] is all here, whichever song it was saved for. */
    fun videoSaved(videoId: String): Boolean = _videos.value.values.any { it.videoId == videoId && it.state == Download.STATE_COMPLETED }

    /**
     * Saves the song's music video for offline: the song itself (so it's in Downloads), the video's picture
     * and, when the video isn't the song, the video's own audio, which its picture is timed to. The player's
     * video mode reads them from the download cache under the same keys it streams with.
     */
    fun downloadVideo(song: Song, priority: Int = DownloadPriority.REST) {
        if (song.isLive) return
        download(song, priority = priority)
        val videoState = _videos.value[song.id]?.state
        if (videoState == Download.STATE_COMPLETED || videoState == Download.STATE_DOWNLOADING || videoState == Download.STATE_QUEUED) {
            // Already waiting: saw a video that only now started streaming? Its parts move up with the song.
            if (videoState == Download.STATE_QUEUED && priority != DownloadPriority.REST) {
                (listOf(VIDEO_PICTURE, VIDEO_AUDIO).map { it + song.id }).forEach { id ->
                    if (_videoParts.value[id]?.state == Download.STATE_QUEUED) {
                        priorities[id] = priority
                        awaitingPlacement += id
                    }
                }
                scheduleReorder()
            }
            return
        }
        c.scope.launch {
            val videoId = if (song.isVideo) song.id else c.queue.counterparts[song.id]
                ?: runCatching { kotlinx.coroutines.withContext(Dispatchers.IO) { c.ytm.findMusicVideo(song) } }.getOrNull()?.also { c.queue.counterparts[song.id] = it }
            if (videoId == null) { c.player.reportError(tr(R.string.no_music_video_to_download_for)); return@launch }
            val data = InnerTube.json.encodeToString(VideoPart.serializer(), VideoPart(song, videoId)).toByteArray()
            val picture = DownloadRequest.Builder(VIDEO_PICTURE + song.id, android.net.Uri.parse("prism://video/$videoId"))
                .setCustomCacheKey("video:$videoId").setData(data).build()
            add(picture, priority)
            if (videoId != song.id || comesAsItsSong(song)) {
                val audio = DownloadRequest.Builder(VIDEO_AUDIO + song.id, android.net.Uri.parse("prism://audio/$videoId"))
                    .setCustomCacheKey(videoId).setData(data).build()
                add(audio, priority)
            }
        }
    }

    /**
     * Whether a video being saved comes down as its song in [download]: then its own sound has to come with its picture,
     * or it has none offline. Waits for [download] to find out, so the sound is never fetched twice under one key.
     */
    private suspend fun comesAsItsSong(song: Song): Boolean {
        val kept = keptAs(song.id)
        if (kept != song.id && kept in _downloads.value) return true
        if (song.id in _media.value || !downloadsAsSong(song, c.settings.current)) return false
        return withTimeoutOrNull(10_000) {
            combine(_standIns, _media) { standIns, media -> (song.id in standIns) to (song.id in media) }.first { it.first || it.second }.first
        } == true
    }

    /** The videos saved for [ids], or for a music video that came down as one of them. */
    private fun removeVideos(ids: Set<String>) = (ids + _standIns.value.filterValues { it in ids }.keys).forEach(::removeVideo)

    /** Takes back a saved video (the song stays downloaded). */
    fun removeVideo(songId: String) {
        _videoParts.value.keys.filter { partSongId(it) == songId }.forEach { manager.removeDownload(it) }
    }

    /** [byListener]: their choice, so a kept playlist doesn't fetch it back; Smart Downloads tidying up isn't that. */
    fun remove(asked: String, byListener: Boolean = true) {
        // A video row's download is its song's (#315).
        val id = keptAs(asked)
        // Before a lossless file's hiding: downloading it again would just show it again.
        if (byListener) noteRemovedByYou(setOf(asked, id))
        if (isLosslessOnly(id)) { c.losslessSync.hide(listOf(id)); return }
        if (byListener) c.keptPlaylists.noteDeleted(setOf(asked, id))
        // Out of sight (Smart Downloads tidying up in a worker, Android Auto), PrismDownloadService drops what it's sent
        // so it can't be made to start in the background (#631): the manager removes it directly then.
        if (c.visible.value) DownloadService.sendRemoveDownload(context, PrismDownloadService::class.java, id, false)
        else mainHandler.post { manager.removeDownload(id) }
        removeVideos(setOf(asked, id))
        c.scope.launch(Dispatchers.IO) { c.db.songs().setSmart(id, false); refreshSmartIds() }
    }

    /** Deletes many downloads at once, straight through the manager (no intent per song). */
    fun removeMany(asked: Collection<String>) {
        val ids = asked.map(::keptAs).distinct()
        c.keptPlaylists.noteDeleted(asked.toSet() + ids)
        noteRemovedByYou(asked.toSet() + ids)
        c.losslessSync.hide(ids.filter(::isLosslessOnly))
        ids.forEach { manager.removeDownload(it) }
        removeVideos(asked.toSet() + ids)
        c.scope.launch(Dispatchers.IO) { ids.forEach { c.db.songs().setSmart(it, false) }; refreshSmartIds() }
    }

    fun removeAll() {
        c.keptPlaylists.stopAll()
        val ids = _media.value.keys.toList()
        c.losslessSync.hide(_lossless.value.keys)
        manager.removeAllDownloads()
        c.scope.launch(Dispatchers.IO) { ids.forEach { c.db.songs().setSmart(it, false) }; refreshSmartIds() }
    }

    /** Smart Downloads' picks and the song cache, emptied (the songs you downloaded yourself stay). */
    fun clearSmartDownloads() {
        removeMany(_smartIds.value.filter { id -> _media.value[id] != null })
        c.clearSongCache()
    }

    /** Removes songs and videos downloaded by the user, leaving Smart Downloads' picks and the song cache intact. */
    fun clearManualDownloads() {
        c.keptPlaylists.stopAll()
        val smart = _smartIds.value
        val manualIds = (_media.value.keys + _videos.value.keys).filter { it !in smart }.distinct()
        if (manualIds.isNotEmpty()) removeMany(manualIds)
    }

    // ------------------------------------------------------------ Lyrics for downloads


    private fun online(): Boolean {
        if (c.network.isOfflineMode()) return false
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /**
     * Makes sure a downloaded song has the best lyrics going. Songs without karaoke lyrics are
     * looked at again every few days (sources keep adding them); [force] skips that wait.
     */
    private suspend fun ensureLyrics(song: Song, force: Boolean = false) {
        lyricsDue(song, force)?.let { have -> fetchLyrics(song, have) }
    }

    /**
     * The level of lyrics [song] has saved when it's due a look for better ones, or null when it isn't. The level is shown
     * at once ([lyricLevels]), or noted in [levels] when given, for a pass going through many songs to show them all once.
     */
    private suspend fun lyricsDue(song: Song, force: Boolean, levels: MutableMap<String, Int>? = null, known: Int? = null): Int? {
        val have = known ?: runCatching { c.lyrics.savedLevel(song) }.getOrDefault(0)
        if (levels != null) levels[song.id] = have else _lyricLevels.update { it + (song.id to have) }
        // Data saver on mobile data pauses the background look for better lyrics (an explicit pass still asks).
        if (!force && c.dataSaving()) return null
        if (have >= 3 || !online()) return null
        val last = lyricTries.getLong(song.id, 0L)
        if (!force && System.currentTimeMillis() - last < 3 * 86_400_000L) return null
        return have
    }

    /**
     * What the player would romanize [song]'s lyrics with: the scripts left as they are (the phone's own language, unless
     * every song or this one is romanized), or null when romanizing is off for it ([com.prism.music.ui.player.romanizeMode]).
     */
    private fun romanSkip(song: Song): Set<com.prism.music.data.lyrics.roman.Script>? {
        val s = c.settings.current
        val override = c.romanizer.overrides.value[song.id]
        if (override == false || (override == null && s.romanize == com.prism.music.data.prefs.RomanizeMode.OFF)) return null
        return if (s.romanizeAll || override == true) emptySet()
        else com.prism.music.data.lyrics.roman.Script.native(java.util.Locale.getDefault().language)
    }

    /** [lyrics]' lines as the player draws them: a source's parenthesized readings taken out, to become furigana. */
    private fun shownLines(lyrics: com.prism.music.data.lyrics.Lyrics?): List<com.prism.music.data.lyrics.LyricLine> =
        lyrics?.lines.orEmpty().map { com.prism.music.data.lyrics.SourceFurigana.of(it.text)?.cleanLine(it) ?: it }

    /** Whether [song]'s saved lyrics would be romanized in the player, and their romanization isn't kept yet. */
    private suspend fun readingsMissing(song: Song): Boolean {
        val skip = romanSkip(song) ?: return false
        val lines = shownLines(runCatching { c.lyrics.savedOnly(song) }.getOrNull()).ifEmpty { return false }
        return runCatching { c.romanizer.unsaved(song.id, lines, skip, song.title) }.getOrDefault(false)
    }

    /**
     * Works out [song]'s romanized lines the way opening its lyrics does, with the network while there is one, so they're
     * kept and show offline (Google's pinyin, and the kanji the dictionary doesn't know, need it). Furigana is read from the
     * kanji dictionary on the phone each time it's shown, so it needs nothing kept.
     */
    private suspend fun prepareReadings(song: Song) {
        val skip = romanSkip(song) ?: return
        // The lyrics the player would show: the same lookup, so the romanization is kept under the lines it asks for.
        val lines = shownLines(runCatching { c.lyrics.auto(song) }.getOrNull()).ifEmpty { return }
        if (runCatching { c.romanizer.unsaved(song.id, lines, skip, song.title) }.getOrDefault(false)) {
            runCatching { c.romanizer.romanize(song.id, lines, skip, network = online(), title = song.title) }
        }
        // Still not kept, as [readingsMissing] asks: a line nothing could spell, or saved lyrics other than the ones shown.
        // Looked at again only after the lyrics' own wait ([ROMAN_TRIED]), so a pass over a set doesn't redo it every time.
        if (!readingsMissing(song)) return
        lyricTries.edit().putLong(ROMAN_TRIED + song.id, System.currentTimeMillis()).apply()
    }

    /** Whether [song]'s romanized lines were tried lately and couldn't be kept ([prepareReadings]): they wait as lyrics do. */
    private fun readingsWaiting(id: String): Boolean =
        System.currentTimeMillis() - lyricTries.getLong(ROMAN_TRIED + id, 0L) < 3 * 86_400_000L

    private suspend fun fetchLyrics(song: Song, have: Int) {
        lyricGate.acquire()
        _lyricsWorking.update { it + 1 }
        try {
            val got = runCatching { c.lyrics.download(song) }.getOrNull()
            lyricTries.edit().putLong(song.id, System.currentTimeMillis()).apply()
            _lyricLevels.update { it + (song.id to maxOf(have, c.lyrics.level(got))) }
        } finally {
            _lyricsWorking.update { it - 1 }
            lyricGate.release()
        }
    }

    fun backfillLyrics(
        force: Boolean = false, songs: List<Song>? = null, service: Boolean = true, retryWait: Boolean = false,
        owner: String? = null, runId: String? = null, gentle: Boolean = false,
    ): Unit = synchronized(lyricTries) {
        if (c.network.isOfflineMode()) return
        // The automatic pass is a background sync: Data saver on mobile data leaves it for Wi-Fi. The listener's own
        // "Get missing lyrics" ([force]) still runs.
        if (!force && c.dataSaving()) return
        // The automatic pass leaves the listener's alone, running or stopped part-way.
        if (!force && (_lyricsRunning.value || _lyricsPaused.value)) return
        val previous = lyricsJob
        lyricsStop?.set(true)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        lyricsStop = stop
        if (force) lyricsRunId = runId ?: ScanCheckpointStore.newRunId()
        // A stopped pass of the listener's is carried on, not started over.
        val resume = force && songs == null && _lyricsPaused.value && lyricsLeft.isNotEmpty()
        // A carried-on pass keeps the wait its start had; a new one takes the one asked for.
        val skipWait = if (resume) lyricsSkipWait else force && !retryWait
        if (force && !resume) lyricsSkipWait = skipWait
        if (force && !resume) lyricsGentle = gentle
        if (force) {
            lyricsCheckpointed = true
            lyricsOwner = owner
            if (resume) {
                // Keep the interrupted work restorable while the carried-on pass waits for the previous job to end.
                saveLyricsCheckpoint(stop, ScanState.RUNNING)
            } else {
                // A new forced pass supersedes the old one before its replacement starts looking at songs. Keep a
                // RUNNING marker from this point too: its service may be recreated before the local due-check finishes.
                val initial = songs?.distinctBy { it.id } ?: passSongs()
                lyricsPassSongs = songs
                lyricsTotal = initial.size
                lyricsLeft.clear()
                initial.forEach { lyricsLeft[it.id] = it }
                saveLyricsCheckpoint(stop, ScanState.RUNNING)
            }
        }
        _lyricsPaused.value = false
        if (force) _lyricsRunning.value = true
        lyricsJob = c.scope.launch(Dispatchers.IO) {
            // Not cancelled: the song it's on is saved first, then it stops (its stop flag is set above).
            previous?.join()
            val self = coroutineContext[kotlinx.coroutines.Job]
            try {
                if (!stop.get()) lyricsPassBody(force, resume, stop, songs, skipWait)
            } finally {
                // A pass that another took over from leaves the notification to that one.
                synchronized(lyricTries) { if (lyricsJob === self) _lyricsRunning.value = false }
            }
        }
        if (force && service) LyricsService.start(context)
    }

    /** Takes up a standalone forced pass the process left running; the caller decides whether to start its service. */
    suspend fun restoreInterruptedLyrics(): Boolean = restoreInterruptedLyrics(expectedOwner = null)

    /** FullScan uses its own owner so a child checkpoint is never taken up as a standalone pass. */
    internal suspend fun restoreInterruptedLyrics(expectedOwner: String?, expectedRunId: String? = null): Boolean {
        val candidate = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)
            ?.takeIf {
                it.state == ScanState.RUNNING && it.owner == expectedOwner &&
                    (expectedRunId == null || it.runId == expectedRunId)
            } ?: return false
        synchronized(lyricTries) {
            // A pass already moving is handled by its owner (or by FullScan's running-child check), never hydrated twice.
            if (_lyricsRunning.value) return false
            // Re-read under the pass lock: a replacement may have started or finished since the candidate was read.
            val checkpoint = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS) ?: return false
            if (checkpoint.state != ScanState.RUNNING || checkpoint.owner != expectedOwner ||
                checkpoint.runId != candidate.runId
            ) return false
            val snapshot = runCatching {
                scanJson.decodeFromString(LyricsScanSnapshot.serializer(), checkpoint.data)
            }.getOrNull()?.takeIf { it.left.isNotEmpty() && it.total >= it.left.size }
            if (snapshot == null) {
                c.scanCheckpoints.clearIfRun(ScanCheckpointStore.LYRICS, checkpoint.runId, ScanState.RUNNING)
                return false
            }
            lyricsLeft.clear()
            snapshot.left.distinctBy { it.id }.forEach { lyricsLeft[it.id] = it }
            lyricsTotal = snapshot.total
            lyricsSkipWait = snapshot.skipWait
            lyricsPassSongs = snapshot.songs
            lyricsGentle = snapshot.gentle
            lyricsCheckpointed = true
            lyricsOwner = checkpoint.owner
            _lyricsPass.value = (snapshot.total - lyricsLeft.size) to snapshot.total
            _lyricsPaused.value = true
            // Start while still holding the pass lock, so no replacement can slip between hydration and this resume.
            // Legacy records have no identity yet; the resumed RUNNING save persists the one assigned to them.
            val runId = checkpoint.runId ?: ScanCheckpointStore.newRunId()
            backfillLyrics(force = true, service = false, owner = checkpoint.owner, runId = runId)
            return true
        }
    }

    /** Writes only the current forced pass's record: a replaced job must not pause or clear its successor's checkpoint. */
    private fun saveLyricsCheckpoint(stop: java.util.concurrent.atomic.AtomicBoolean, state: ScanState) {
        if (lyricsStop !== stop || !lyricsCheckpointed) return
        val snapshot = LyricsScanSnapshot(lyricsLeft.values.toList(), lyricsTotal, lyricsSkipWait, lyricsPassSongs, lyricsGentle)
        c.scanCheckpoints.save(
            ScanCheckpointStore.LYRICS, state, scanJson.encodeToString(LyricsScanSnapshot.serializer(), snapshot), lyricsOwner,
            lyricsRunId,
        )
    }

    private fun finishLyricsCheckpoint() {
        if (!lyricsCheckpointed) return
        c.scanCheckpoints.finish(ScanCheckpointStore.LYRICS)
    }

    /**
     * Stops the listener's lyrics pass where it is (the Downloads menu's "Stop getting lyrics", the notification's Stop):
     * the song it's on is still saved, every song it got keeps its lyrics, and its count stays for the next "Get missing
     * lyrics" to carry on from. A delayed [expectedRunId] Stop leaves a replacement pass untouched.
     */
    fun stopLyrics(expectedRunId: String? = null, requireMatch: Boolean = false): Unit = synchronized(lyricTries) {
        if ((requireMatch || expectedRunId != null) && lyricsRunId != expectedRunId) return
        if (!_lyricsRunning.value) return
        val stop = lyricsStop
        // Persist the listener's stop before flags or cancellation: a process death from here on must not auto-resume it.
        if (stop != null) saveLyricsCheckpoint(stop, ScanState.PAUSED)
        stop?.set(true)
        _lyricsRunning.value = false
        _lyricsPaused.value = _lyricsPass.value != null
    }

    /**
     * Forgets a keep-up's pass that [FullScan][com.prism.music.data.FullScan] stopped (Keep sets scanned): unlike the
     * listener's, it isn't left to carry on from, so "Get missing lyrics" doesn't say it stopped part-way. The keep-up
     * itself is tried again later. Only the pass [expectedRunId] names, and only once it has stopped.
     */
    internal fun dropStoppedLyrics(expectedRunId: String): Unit = synchronized(lyricTries) {
        if (lyricsRunId != expectedRunId || _lyricsRunning.value) return
        // The song still in hand saves its lyrics; with no current stop its end leaves no paused count behind.
        lyricsStop?.set(true)
        lyricsStop = null
        _lyricsPaused.value = false
        _lyricsPass.value = null
        lyricsLeft.clear()
        lyricsPassSongs = null
        lyricsGentle = false
        lyricsCheckpointed = false
        lyricsOwner = null
        lyricsRunId = null
        c.scanCheckpoints.clearIfRun(ScanCheckpointStore.LYRICS, expectedRunId)
    }

    /**
     * [song] as a step of a lyrics pass: with the saved lyrics' level when its lyrics are due a look, with null when only
     * its romanized lines are still to be worked out, or null when there's nothing to do.
     */
    private suspend fun passItem(song: Song, force: Boolean, levels: MutableMap<String, Int>, known: Int? = null): Pair<Song, Int?>? {
        lyricsDue(song, force, levels, known)?.let { return song to it }
        // Readings that couldn't be kept lately wait too, unless the wait is skipped (Get missing lyrics itself).
        return if ((force || !readingsWaiting(song.id)) && readingsMissing(song)) song to null else null
    }

    /** The songs a lyrics pass goes through: the downloads and the music files on the phone, so both show offline. */
    private fun passSongs(): List<Song> {
        val downloads = completedSongs()
        val seen = downloads.mapTo(HashSet()) { it.id }
        return downloads + c.localMusic.tracks.value.map { it.song }.filter { seen.add(it.id) }
    }

    /**
     * The ids of [songs] a lyrics pass that waits between looks ("Scan a set of songs"'s) would work on now: lyrics due a
     * look, or romanized lines still to be worked out. None while offline (there's nothing a pass could do).
     */
    suspend fun lyricsLeft(songs: List<Song>): List<String> {
        if (!online()) return emptyList()
        val now = System.currentTimeMillis()
        // Read only: the Downloads screen's own levels aren't rewritten a song at a time for a count.
        return songs.distinctBy { it.id }.filter { s ->
            val have = runCatching { c.lyrics.savedLevel(s) }.getOrDefault(0)
            (have < 3 && now - lyricTries.getLong(s.id, 0L) >= 3 * 86_400_000L) || (!readingsWaiting(s.id) && readingsMissing(s))
        }.map { it.id }
    }

    /** [look] at each of [items], [width] at a time, keeping their order; null answers are left out. */
    private suspend fun <T, R : Any> inOrder(items: List<T>, width: Int, look: suspend (T) -> R?): List<R> {
        if (width <= 1 || items.size < 2) return items.mapNotNull { look(it) }
        val out = arrayOfNulls<Any>(items.size)
        val next = java.util.concurrent.atomic.AtomicInteger()
        kotlinx.coroutines.coroutineScope {
            repeat(width.coerceAtMost(items.size)) {
                launch(Dispatchers.IO) {
                    while (true) {
                        val i = next.getAndIncrement()
                        if (i >= items.size) break
                        out[i] = look(items[i])
                    }
                }
            }
        }
        @Suppress("UNCHECKED_CAST")
        return out.filterNotNull() as List<R>
    }

    private suspend fun lyricsPassBody(
        force: Boolean, resume: Boolean, stop: java.util.concurrent.atomic.AtomicBoolean, songs: List<Song>? = null,
        skipWait: Boolean = force,
    ) {
        // Every song's saved level, shown once the songs are gone through: shown a song at a time, a big set copied the
        // whole map (and redrew the Downloads screen) once per song.
        val levels = java.util.concurrent.ConcurrentHashMap<String, Int>()
        // Going through the set reads each song's saved lyrics (a few times over): the listener's pass looks at several
        // songs at once, so a whole set's check before the first song is fetched takes seconds, not most of a minute.
        val lookWidth = if (force) PRE_PASS_WIDTH else 1
        val (todo, total) = try {
            if (resume) {
                // The songs the stopped pass hadn't got to, less any that have found karaoke (and their readings) since.
                inOrder(synchronized(lyricTries) { lyricsLeft.values.toList() }, lookWidth) { s -> if (stop.get()) null else passItem(s, skipWait, levels) } to lyricsTotal
            } else {
                // Same rule as the downloads themselves: no mobile data when they're set to Wi-Fi only, and none at all
                // while Data saver is on.
                val metered = c.network.isMeteredNow()
                if (metered && (c.settings.current.downloadWifiOnly || c.dataSaving()) && !force) {
                    c.lyrics.savedLevels(completedSongs(), fresh = false) { found -> _lyricLevels.update { it + found } }
                    return
                }
                // At launch the phone's music files may not be read yet (and in a run with no screen they aren't read
                // at all until asked): read now, or waited for a while if a scan is under way (never for good: without
                // the permission no scan ever finishes).
                if (songs == null && !c.localMusic.scanned.value) {
                    kotlinx.coroutines.withTimeoutOrNull(60_000) { c.localMusic.ensureScanned() }
                }
                if (stop.get()) return
                val list = songs?.distinctBy { it.id } ?: passSongs()
                // What's saved already, first (this runs at every start): kept answers, handed over in batches (I122, #679).
                val have = c.lyrics.savedLevels(list, fresh = force) { found -> _lyricLevels.update { it + found } }
                if (stop.get()) return
                // A pass taken over (a Stop, or a newer pass, which waits for this one to end) stops looking at once:
                // the launch's pass going through every download and file held "Scan a set of songs" for a minute.
                inOrder(list, lookWidth) { s -> if (stop.get()) null else passItem(s, skipWait, levels, have[s.id]) }
                    .let { it to it.size }
            }
        } finally {
            if (levels.isNotEmpty()) _lyricLevels.update { it + levels }
        }
        if (stop.get()) return
        if (todo.isEmpty()) {
            synchronized(lyricTries) {
                if (lyricsStop !== stop) return
                _lyricsPass.value = null
                if (force) {
                    finishLyricsCheckpoint()
                    lyricsLeft.clear()
                    lyricsPassSongs = null
                    lyricsCheckpointed = false
                    lyricsOwner = null
                    lyricsRunId = null
                }
            }
            return
        }
        var done = total - todo.size
        synchronized(lyricTries) {
            if (lyricsStop !== stop) return
            if (force) {
                lyricsTotal = total
                lyricsLeft.clear()
                todo.forEach { (s, _) -> lyricsLeft[s.id] = s }
                // The remaining set is known and only local reads have happened so far: persist it before any worker
                // can ask a lyrics service. A restart re-checks these songs against the lyrics saved since this write.
                saveLyricsCheckpoint(stop, ScanState.RUNNING)
            }
            _lyricsPass.value = done to total
        }
        // A few songs at a time for the listener's own pass and a keep-up's (Keep sets scanned); the one at launch
        // takes them one by one, in the background.
        PassWorkers.run(todo, if (force) LISTENER_LYRICS_WIDTH else 1, go = { !stop.get() && online() }) { (song, have) ->
            // Not cancellable from outside: a Stop lands after the songs under way have their lyrics, and their readings,
            // saved; only then is each counted.
            if (have != null) fetchLyrics(song, have)
            prepareReadings(song)
            synchronized(lyricTries) {
                done++
                // A pass another has taken over from doesn't write over the newer one's count or remaining list.
                if (lyricsStop === stop) {
                    if (force) lyricsLeft.remove(song.id)
                    _lyricsPass.value = done to total
                }
            }
        }
        synchronized(lyricTries) {
            if (lyricsStop !== stop) return
            if (done >= total) {
                // Every song got to: nothing to carry on.
                _lyricsPass.value = null
                _lyricsPaused.value = false
                if (force) {
                    finishLyricsCheckpoint()
                    lyricsLeft.clear()
                    lyricsPassSongs = null
                    lyricsCheckpointed = false
                    lyricsOwner = null
                    lyricsRunId = null
                }
            } else if (force) {
                // The listener's pass stopped part-way (Stop, or the network going): its count stays, to carry on from.
                // Save before exposing the paused state, so a process death from here on cannot auto-resume it.
                saveLyricsCheckpoint(stop, ScanState.PAUSED)
                _lyricsPaused.value = true
            } else {
                // An automatic pass cut short leaves no count behind.
                _lyricsPass.value = null
            }
        }
    }

    // ------------------------------------------------------------ Animated covers for downloads

    /**
     * Saves a downloaded song's animated cover, when covers are on and saved with downloads, and the network allows
     * it. True when it was saved or asked for (or nothing's needed); false when it waits for Wi-Fi.
     */
    private fun saveCanvas(song: Song): Boolean {
        if (c.network.isOfflineMode()) return false
        val s = c.settings.current
        if (!s.behavior.canvas.enabled || !s.behavior.canvas.withDownloads || song.isLocal || c.canvas.saved.value.has(song.id, null)) return true
        val metered = c.network.isMeteredNow()
        // Data saver on mobile data stops animated covers, as in the player, whatever the mobile-data chip says.
        if (metered && (c.dataSaving() || !s.behavior.canvas.withDownloadsCellular)) return false
        c.canvasStore.saveWithDownload(song)
        // 1.8.6: and its loop from the music video, where one is wanted for it (the player's rule).
        c.canvasAhead.keepWithDownload(song)
        return true
    }

    /** Saves the covers downloaded songs don't have yet (at launch, after the setting's turned on, back on Wi-Fi). */
    fun saveCanvases() {
        if (c.network.isOfflineMode()) return
        c.scope.launch(Dispatchers.Main) { for (song in completedSongs()) if (!saveCanvas(song)) break }
    }

    private fun completedEntries(): List<Pair<Song, Long>> = _downloads.value.values
        .filter { it.state == Download.STATE_COMPLETED }.sortedByDescending { it.addedAt }
        .mapNotNull { info -> info.song?.let { it to info.addedAt } }

    /** Newest first (#77: they came in the download index's own order, which the "Recently added" sort showed as is). */
    fun completedSongs(): List<Song> = completedEntries().map { it.first }

    private fun manualEntries(): List<Pair<Song, Long>> {
        val smart = _smartIds.value
        return completedEntries().filter { it.first.id !in smart }
    }

    private fun smartEntries(): List<Pair<Song, Long>> {
        val smart = _smartIds.value
        return completedEntries().filter { it.first.id in smart }
    }

    /** Completed songs excluding Smart Downloads' picks (i.e. manual/kept downloads). */
    fun completedManualSongs(): List<Song> = completedManualEntries().map { it.first }

    /** Completed songs picked by Smart Downloads. */
    fun completedSmartSongs(): List<Song> = completedSmartEntries().map { it.first }

    /** Manual/kept downloads with when each was downloaded (completion time; Media3's start time for older ones), newest first. */
    fun completedManualEntries(): List<Pair<Song, Long>> = manualEntries()

    /** Smart Downloads picks with when each was downloaded (completion time; Media3's start time for older ones), newest first. */
    fun completedSmartEntries(): List<Pair<Song, Long>> = smartEntries()

    /** When each manual/kept download was downloaded: song id → time (ms). */
    fun completedManualAddedTimes(): Map<String, Long> = completedManualEntries().associate { it.first.id to it.second }

    /** When each Smart Downloads pick was downloaded: song id → time (ms). */
    fun completedSmartAddedTimes(): Map<String, Long> = completedSmartEntries().associate { it.first.id to it.second }

    /** Bytes used by songs and videos downloaded by the user (excluding Smart Downloads' picks and local lossless files). */
    fun manualBytes(): Long {
        val smart = _smartIds.value
        val audio = _media.value.filterKeys { it !in smart }.values.sumOf { it.bytes }
        val video = _videos.value.filterKeys { it !in smart }.values.sumOf { it.bytes }
        return audio + video
    }

    /** Bytes used by Smart Downloads' picks. */
    fun smartPickBytes(): Long {
        val smart = _smartIds.value
        val audio = _media.value.filterKeys { it in smart }.values.sumOf { it.bytes }
        val video = _videos.value.filterKeys { it in smart }.values.sumOf { it.bytes }
        return audio + video
    }

    val totalBytes: Long get() = _downloads.value.values.sumOf { it.bytes } + _videos.value.values.sumOf { it.bytes }
}

/**
 * The downloads notification's own id (I157). It was 1001, which is also the media notification's (Media3's
 * DefaultMediaNotificationProvider): the two shared one slot, so downloading replaced the playback controls, and when
 * the download service stopped with music loaded, its last "Downloading a song / Getting ready…" stayed, now held up
 * by the playback service.
 */
internal const val DOWNLOAD_NOTIFICATION_ID = 1157

@OptIn(UnstableApi::class)
class PrismDownloadService : DownloadService(
    DOWNLOAD_NOTIFICATION_ID, 3_000L, null, 0, 0,
) {
    override fun onCreate() {
        ensureDownloadChannel(this)
        if (!container.visible.value) container.downloads.holdInBackgroundNow()
        super.onCreate()
        container.downloads.holdStill()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // #631: Android 12+ throws ForegroundServiceStartNotAllowedException if the system restarts or starts the
        // download service while Prism is in the background. Hold downloads until Prism opens and stop cleanly.
        if (intent == null || !container.visible.value) {
            if (!container.visible.value && !(intent != null && container.downloads.handBackgroundIntent(intent))) container.downloads.holdInBackgroundNow()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    override fun getDownloadManager(): DownloadManager = container.downloads.manager

    override fun getScheduler(): Scheduler? = null

    /**
     * How many songs are coming down, the one now and how far they've got, with Cancel (#149, R14: Media3's own said
     * neither how many nor offered a way to stop them). Cancel takes out only what hasn't finished. I157: it says only
     * what is going on. A music video's parts count as their song; with only removals it says so; with neither it
     * doesn't claim a download (Media3 asks once more after the last one has gone).
     */
    override fun getForegroundNotification(downloads: MutableList<Download>, notMetRequirements: Int): Notification {
        // By song: a music video's picture and sound come down as parts of their song.
        fun Download.songId() = if (isVideoPart(request.id)) partSongId(request.id) else request.id
        val active = downloads.filter {
            it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_QUEUED || it.state == Download.STATE_RESTARTING
        }
        val songs = active.groupBy { it.songId() }
        val removing = downloads.filter { it.state == Download.STATE_REMOVING }.map { it.songId() }.distinct().size
        val now = active.firstOrNull { it.state == Download.STATE_DOWNLOADING } ?: active.firstOrNull()
        val title = now?.let { d ->
            runCatching {
                val data = String(d.request.data)
                if (isVideoPart(d.request.id)) InnerTube.json.decodeFromString(VideoPart.serializer(), data).song.title
                else InnerTube.json.decodeFromString(Song.serializer(), data).title
            }.getOrNull()
        }
        // Each song's own progress first (its parts together), then all the songs'.
        val known = songs.values.mapNotNull { parts ->
            parts.map { it.percentDownloaded }.filter { it >= 0f }.takeIf { it.isNotEmpty() }?.average()
        }
        val percent = if (known.isEmpty()) -1 else known.average().roundToInt()
        val waiting = when {
            notMetRequirements == 0 -> null
            notMetRequirements and androidx.media3.exoplayer.scheduler.Requirements.NETWORK_UNMETERED != 0 -> tr(R.string.waiting_for_wi_fi)
            else -> tr(R.string.waiting_for_a_connection)
        }
        val cancel = android.app.PendingIntent.getBroadcast(
            this, 0, Intent(this, CancelDownloadsReceiver::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // A tap goes to the Downloads menu, not just Prism's front page.
        val open = Notifications.openIntent(this, Notifications.OPEN_DOWNLOADS, 1)
        return androidx.core.app.NotificationCompat.Builder(this, DOWNLOAD_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .apply {
                when {
                    songs.isNotEmpty() -> {
                        setContentTitle(com.prism.music.trp(R.plurals.downloading_n_songs, songs.size))
                        setContentText(waiting ?: title ?: tr(R.string.getting_ready))
                        setProgress(100, percent.coerceAtLeast(0), percent < 0 && waiting == null)
                        addAction(0, tr(R.string.cancel), cancel)
                    }
                    removing > 0 -> {
                        setContentTitle(com.prism.music.trp(R.plurals.removing_n_downloads, removing))
                        setProgress(0, 0, true)
                    }
                    else -> setContentTitle(tr(R.string.downloads))
                }
            }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_MIN)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(androidx.core.app.NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .apply { if (open != null) setContentIntent(open) }
            .build()
    }
}

/** The downloads notification's Cancel: every download that hasn't finished goes; finished ones stay. */
class CancelDownloadsReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: Intent) {
        context.container.downloads.cancelUnfinished()
    }
}

private val PREMIUM_ITAGS = com.prism.music.data.stream.StreamResolver.PREMIUM_ITAGS
/** A download on its way (or waiting to be): [Downloads.redownload] can start it over. */
private val UNFINISHED = setOf(Download.STATE_QUEUED, Download.STATE_DOWNLOADING, Download.STATE_STOPPED, Download.STATE_FAILED)
/** Below this a download isn't Premium's 256 kbps (normal quality is 128–160). */
private const val PREMIUM_KBPS = 200

/** The stop reason [DownloadRepository] uses for a moment to restart a stalled download. */
private const val STALL_STOP = 7

/** How long a streamed download has to reach the manager before the waiting ones are put in priority order. */
private const val REORDER_AFTER_ADD_MS = 150L
/** If taking waiting downloads out to reorder them doesn't answer, they're added back anyway (never left out). */
private const val REORDER_REMOVAL_TIMEOUT_MS = 10_000L

/** Sizes offered for Smart Downloads' space (its picks and the songs you've streamed), in GB. */
val SMART_DOWNLOAD_SIZES = listOf(0.25f, 0.5f, 1f, 2f, 3f, 5f, 7.5f, 10f, 15f, 20f, 30f, 50f)

fun formatGb(gb: Float): String = when {
    gb < 1f -> "${(gb * 1024).roundToInt()} MB"
    gb % 1f == 0f -> "${gb.toInt()} GB"
    else -> "$gb GB"
}

private fun kbps(q: AudioQuality) = when (q) { AudioQuality.HIGH -> 150; AudioQuality.NORMAL -> 128; AudioQuality.LOW -> 55 }

/** Rough size of a download at a quality; long mixes and missing durations count as a typical song. */
fun estimatedSongBytes(durationSec: Int, q: AudioQuality): Long = (durationSec.takeIf { it in 30..1200 } ?: 210) * kbps(q) * 125L

fun smartSongEstimate(gb: Float, q: AudioQuality): Long =
    (gb * 1_073_741_824.0 / estimatedSongBytes(210, q)).toLong()


/** The stop reason that holds other downloads back while one song is let download over mobile data (I296). */
internal const val WIFI_HOLD_STOP = 8
