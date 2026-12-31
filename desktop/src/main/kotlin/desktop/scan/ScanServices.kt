package desktop.scan

import android.content.Context
import com.prism.music.data.OfflineMode
import com.prism.music.data.SongVersions
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.scan.ScanCheckpointStore
import desktop.offline.LocalTrack
import desktop.player.SongScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * The desktop scan world wired to the running app: the parts [ScanWorld] lists, gathered from the settings store,
 * Offline (downloads, local music, network), the database (songs), the player (playing/buffering), and the scanner.
 */
internal class DesktopScanWorld(
    override val settings: SettingsRepository,
    override val checkpoints: ScanCheckpointStore,
    override val keptScans: KeptScans,
    override val dedup: DedupWork?,
    override val playing: Flow<Boolean>,
    override val visible: StateFlow<Boolean>,
    override val localTracks: StateFlow<List<LocalTrack>>,
    override val likedIds: StateFlow<Set<String>>,
    override val downloadedIds: Flow<Set<String>>,
    override val recentPlay: Flow<String?>,
    override val onlineFlow: Flow<Boolean>,
    private val onlineNow: () -> Boolean,
    private val ensureLocalIndex: suspend () -> Unit,
    private val librarySongsProvider: suspend () -> List<Song>,
    private val downloadsSongsProvider: () -> List<Song>,
    private val likedSongsProvider: () -> List<Song>,
    private val songsByIdsProvider: suspend (List<String>) -> List<Song>,
    private val beforeAnalyseAction: suspend () -> Unit,
) : ScanWorld {
    private lateinit var fullScanValue: FullScan
    private lateinit var videoWalkValue: VideoWalk
    private lateinit var lyricsValue: LyricsPass
    private lateinit var analyseValue: WalkWork
    private lateinit var measureValue: WalkWork

    override val fullScan: FullScan get() = fullScanValue
    override val videoWalk: VideoWalk get() = videoWalkValue
    override val lyrics: LyricsPass get() = lyricsValue
    override val analyseSongs: WalkWork get() = analyseValue
    override val measureSongs: WalkWork get() = measureValue

    internal fun attach(
        fullScan: FullScan, videoWalk: VideoWalk, lyrics: LyricsPass, analyseSongs: WalkWork, measureSongs: WalkWork,
    ) {
        fullScanValue = fullScan
        videoWalkValue = videoWalk
        lyricsValue = lyrics
        analyseValue = analyseSongs
        measureValue = measureSongs
    }

    override fun online(): Boolean = onlineNow()

    override suspend fun ensureLocal() = ensureLocalIndex()

    override suspend fun songs(set: MeasureScope): List<Song> = when (set) {
        MeasureScope.LIBRARY -> librarySongsProvider()
        MeasureScope.DOWNLOADED -> downloadsSongsProvider()
        MeasureScope.PHONE -> {
            ensureLocalIndex()
            localTracks.value.map { it.song }
        }
        MeasureScope.LIKED -> likedSongsProvider()
    }.distinctBy { it.id }

    override suspend fun ids(set: MeasureScope): List<String> = when (set) {
        MeasureScope.LIBRARY -> librarySongsProvider().map { it.id }.distinct()
        MeasureScope.DOWNLOADED -> downloadsSongsProvider().map { it.id }.distinct()
        MeasureScope.PHONE -> {
            ensureLocalIndex()
            localTracks.value.map { it.song.id }.distinct()
        }
        MeasureScope.LIKED -> likedIds.value.toList()
    }

    override suspend fun songsByIds(ids: List<String>): List<Song> {
        if (ids.isEmpty()) return emptyList()
        val out = LinkedHashMap<String, Song>()
        runCatching { songsByIdsProvider(ids) }.getOrDefault(emptyList()).forEach { out[it.id] = it }
        if (out.size < ids.distinct().size) {
            val want = ids.filter { it !in out }.toSet()
            downloadsSongsProvider().forEach { if (it.id in want) out[it.id] = it }
            localTracks.value.forEach { if (it.song.id in want) out[it.song.id] = it.song }
        }
        return ids.mapNotNull { out[it] }
    }

    override suspend fun beforeAnalyse() = beforeAnalyseAction()
}

/**
 * The desktop scans' services: every walk (FullScan, MeasureSongs for measuring and analysis, LyricsPass, VideoWalk),
 * the kept-sets store and watcher, the checkpoint store and the UI model ([ui], [DesktopScanUi]). Built once in Main
 * with the real app parts (see [create]); tests build the parts themselves or a fake [ScanWorld].
 */
class ScanServices internal constructor(
    val world: ScanWorld,
    val fullScan: FullScan,
    val measureSongs: WalkWork,
    val analyseSongs: WalkWork,
    val lyrics: LyricsPass,
    val videoWalk: VideoWalk,
    val keptScans: KeptScans,
    val keepSetsScanned: KeepSetsScanned,
    val checkpoints: ScanCheckpointStore,
    private val scope: CoroutineScope,
) : AutoCloseable {
    /** The live model the Scans page reads through [LocalScanUi]. */
    val ui: ScanUi = DesktopScanUi(this)

    fun online(): Boolean = world.online()

    suspend fun songsByIds(ids: List<String>): List<Song> = world.songsByIds(ids)

    /** Starts the Keep sets scanned watcher (Main calls it once the services exist). */
    fun start() {
        keepSetsScanned.watch()
    }

    /**
     * Takes up scans a previous process left RUNNING (crash/restart resilience): a FullScan chain first, else a
     * standalone measure/analyse/lyrics/video walk. Main may call this once at start (optional; see shared report).
     */
    suspend fun restoreInterrupted(): Boolean {
        if (fullScan.restoreInterrupted()) return true
        var any = false
        if (world.dedup?.restoreInterrupted(expectedOwner = null, expectedRunId = null) == true) any = true
        if (measureSongs.restoreInterrupted(expectedOwner = null)) any = true
        if (analyseSongs.restoreInterrupted(expectedOwner = null)) any = true
        if (videoWalk.restoreInterrupted(expectedOwner = null)) any = true
        if (lyrics.restoreInterrupted(expectedOwner = null)) any = true
        return any
    }

    /** Stops every walk cleanly (the checkpoints keep their places, as a stop does). */
    override fun close() {
        runCatching { fullScan.stop() }
        runCatching { measureSongs.stop() }
        runCatching { analyseSongs.stop() }
        runCatching { videoWalk.stop() }
        runCatching { lyrics.stopLyrics() }
    }

    companion object {
        /**
         * Wires the scan services on this computer. [scanner] returns the app's SongScanner once the player is built
         * (Its `measure` API is the locked normalization contract); [online]/[onlineFlow] are Offline's network state;
         * [playing] is the player's playing or buffering; [visible] is whether Prism is open on screen; the other
         * lambdas hand in the downloads, local files, liked/library songs, database lookups, lyrics repository and the
         * music-video matching. [dedup] is the dedup agent's scanner wrapper, or null to omit duplicates.
         */
        fun create(
            dataDir: File,
            scope: CoroutineScope,
            settings: SettingsRepository,
            scanner: () -> SongScanner?,
            online: () -> Boolean,
            onlineFlow: Flow<Boolean>,
            playing: Flow<Boolean>,
            visible: StateFlow<Boolean>,
            localTracks: StateFlow<List<LocalTrack>>,
            likedIds: StateFlow<Set<String>>,
            likedSongs: () -> List<Song>,
            downloadedIds: Flow<Set<String>>,
            downloadsSongs: () -> List<Song>,
            recentPlay: Flow<String?>,
            librarySongs: suspend () -> List<Song>,
            songsByIds: suspend (List<String>) -> List<Song>,
            lyrics: LyricsProvider,
            matchVideo: suspend (Song) -> Song? = { null },
            dedup: DedupWork? = null,
            /** The analysis agent's Analyse-now walk when wired (so FullScan and the analysis group share one); null builds one. */
            analyse: WalkWork? = null,
            ensureLocal: suspend () -> Unit = {},
            analysisNeeds: (String) -> Boolean = { true },
            beforeAnalyse: suspend () -> Unit = {},
            formOf: (String) -> String = { id ->
                val scanned = scanner()?.let { sc -> runCatching { sc.formOf(id) }.getOrNull() }?.takeIf { it != id }
                scanned ?: SongVersions.shared?.of(id) ?: id
            },
            checkpoints: ScanCheckpointStore = ScanCheckpointStore(File(dataDir, ScanCheckpointStore.DIR)),
            prefsContext: Context = android.content.FilePrefsContext.shared(File(dataDir, "prefs")),
            now: () -> Long = System::currentTimeMillis,
        ): ScanServices {
            val keptScans = KeptScans(prefsContext.getSharedPreferences(KeptScans.PREFS, Context.MODE_PRIVATE))
            val world = DesktopScanWorld(
                settings = settings, checkpoints = checkpoints, keptScans = keptScans, dedup = dedup,
                playing = playing, visible = visible, localTracks = localTracks, likedIds = likedIds,
                downloadedIds = downloadedIds, recentPlay = recentPlay, onlineFlow = onlineFlow, onlineNow = online,
                ensureLocalIndex = ensureLocal, librarySongsProvider = librarySongs, downloadsSongsProvider = downloadsSongs,
                likedSongsProvider = likedSongs, songsByIdsProvider = songsByIds, beforeAnalyseAction = beforeAnalyse,
            )
            val measure: suspend (form: String, source: String?, network: Boolean, analyse: Boolean) -> Unit =
                { form, source, network, analyse ->
                    val sc = scanner()
                    if (sc != null) {
                        val song = formSong(world, form, source)
                        // The form is what's opened (its local file or picked stream); the source song stays the alias
                        // for analysis and the fallback identity.
                        val src = source ?: form
                        // Throws only for cancellation/interruption (the contract); ordinary failures are handled by the
                        // walk's runCatching around [MeasureSongs.measure].
                        sc.measure(form, song, sourceSongId = src, network = network, analyse = analyse, peak = true)
                    }
                }
            val measureSongs = MeasureSongs(
                scope = scope,
                measure = { form, source, network -> measure(form, source, network, false) },
                measured = { form, _ ->
                    scanner()?.let { sc ->
                        runCatching { sc.normalizationReady(form) }.getOrDefault(false)
                    } ?: false
                },
                formOf = formOf,
                width = { 2 },
                unmetered = { online() },
                skipped = { id -> scanner()?.skipped(id) == true },
                skip = { ids -> scanner()?.let { sc -> ids.forEach(sc::skip) } },
                unskipAll = { scanner()?.unskipAll() },
                forgetFailed = { ids -> scanner()?.forgetFailed(ids) },
                checkpoints = checkpoints,
                checkpointKind = ScanCheckpointStore.MEASURE,
                playing = playing,
            )
            val analyseSongs: WalkWork = analyse ?: MeasureSongs(
                scope = scope,
                measure = { form, source, network -> measure(form, source, network, true) },
                measured = { form, song ->
                    runCatching {
                        val s = settings.current
                        val oneLevel = s.normalize || s.sound.normalizeAlbums
                        !analysisNeeds(form) && !analysisNeeds(song) &&
                            (!oneLevel || scanner()?.normalizationReady(form) == true)
                    }.getOrDefault(false)
                },
                formOf = formOf,
                width = { 2 },
                unmetered = { online() },
                skipped = { id -> scanner()?.skipped(id) == true },
                skip = { ids -> scanner()?.let { sc -> ids.forEach(sc::skip) } },
                unskipAll = { scanner()?.unskipAll() },
                forgetFailed = { ids -> scanner()?.forgetFailed(ids) },
                checkpoints = checkpoints,
                checkpointKind = ScanCheckpointStore.ANALYSE,
                playing = playing,
            )
            val lyricsPass = LyricsPass(
                scope = scope,
                lyrics = lyrics,
                tries = prefsContext.getSharedPreferences("download_lyrics", Context.MODE_PRIVATE),
                checkpoints = checkpoints,
                online = online,
                offlineMode = { OfflineMode.active || settings.current.behavior.offlineMode },
                songs = { (downloadsSongs() + localTracks.value.map { it.song }).distinctBy { it.id } },
                now = now,
            )
            val videoWalk = VideoWalk(
                scope = scope,
                look = { video -> matchVideo(video) },
                checkpoints = checkpoints,
                checkpointKind = ScanCheckpointStore.VIDEOS,
                match = { video -> matchVideo(video) },
            )
            // Attach every walk before anything asks the world for one: FullScan itself only stores the world/scope.
            val fullScan = FullScan(world, scope)
            world.attach(fullScan, videoWalk, lyricsPass, analyseSongs, measureSongs)
            val keepSetsScanned = KeepSetsScanned(world, scope)
            return ScanServices(
                world, fullScan, measureSongs, analyseSongs, lyricsPass, videoWalk, keptScans, keepSetsScanned, checkpoints, scope,
            )
        }

        /**
         * The Song to hand the scanner for [form]/[source]: the form's own row when known, else the pick's song, else the
         * source song under the form's id (so the scanner's opener fetches the picked recording's stream), else a bare id.
         */
        private suspend fun formSong(world: ScanWorld, form: String, source: String?): Song {
            val ids = listOfNotNull(form, source).distinct()
            val found = runCatching { world.songsByIds(ids) }.getOrDefault(emptyList()).associateBy { it.id }
            val sourceSong = source?.let { found[it] }
            found[form]?.let { return it }
            val pick = source?.let { SongVersions.shared?.picks?.value?.get(it)?.song }
            if (pick != null) return if (pick.id == form) pick else pick.copy(id = form)
            return sourceSong?.copy(id = form) ?: Song(form, form)
        }
    }
}
