package desktop.scan

import android.content.FilePrefsContext
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.scan.ScanCheckpointStore
import desktop.offline.LocalTrack
import desktop.test.TestSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap

/** Test song: a plain music track (a video when [video]). */
fun testSong(id: String, title: String = id, video: Boolean = false): Song =
    Song(id = id, title = title, artists = listOf(ArtistRef("Artist")), isVideo = video)

/** A fake lyrics provider for LyricsPass/FullScan tests: records calls and returns configurable levels. */
class FakeLyricsProvider(
    private val events: MutableList<String> = CopyOnWriteArrayList(),
    var levelFor: (Song) -> Int = { 3 },
    var onDownload: (Song) -> Unit = {},
) : LyricsProvider {
    val downloads = CopyOnWriteArrayList<String>()
    val levelCalls = CopyOnWriteArrayList<String>()

    override suspend fun savedLevel(song: Song): Int {
        levelCalls += song.id
        return levelFor(song)
    }

    override suspend fun savedLevels(songs: List<Song>, fresh: Boolean, found: (Map<String, Int>) -> Unit): Map<String, Int> {
        events += "lyrics"
        return songs.associate { it.id to levelFor(it) }
    }

    override suspend fun download(song: Song): Lyrics? {
        downloads += song.id
        events += "lyrics-download:${song.id}"
        onDownload(song)
        return null
    }

    override fun level(l: Lyrics?): Int = 0
}

/** A fake dedup scanner: records its start and finishes at once (or stays running when [hold] is set). */
class FakeDedup(
    private val events: MutableList<String> = CopyOnWriteArrayList(),
    var hold: Boolean = false,
) : DedupWork {
    override val running = MutableStateFlow(false)
    override val progress = MutableStateFlow<Pair<Int, Int>?>(null)
    var restoreReturns = false
    var stops = 0
    var restores = 0; private set
    var lastRestoreOwner: String? = null; private set
    override fun start(owner: String?, runId: String?) {
        events += "dedup"
        if (hold) {
            running.value = true
            progress.value = 0 to 1
        }
    }
    override fun stop(expectedRunId: String?, requireMatch: Boolean) {
        stops++
        running.value = false
    }
    override fun restoreInterrupted(expectedOwner: String?, expectedRunId: String?): Boolean {
        restores++
        lastRestoreOwner = expectedOwner
        return restoreReturns
    }
}

/**
 * A fake scan world for orchestration tests (FullScan, KeepSetsScanned): real MeasureSongs/LyricsPass/VideoWalk over
 * recording lambdas, with in-memory sets and flows. Events record the order the scans work in.
 */
class TestScanWorld(
    val scope: CoroutineScope,
    val dir: File = Files.createTempDirectory("scan-world-").toFile(),
    settleMs: Long = 20,
    retryMs: Long = 20,
    val onlineFlowState: MutableStateFlow<Boolean> = MutableStateFlow(true),
) : ScanWorld {
    override val settings: SettingsRepository = TestSettings.fresh()
    override val checkpoints = ScanCheckpointStore(File(dir, ScanCheckpointStore.DIR))
    private val prefsContext = FilePrefsContext.shared(File(dir, "prefs"))
    override val keptScans = KeptScans(prefsContext.getSharedPreferences(KeptScans.PREFS, 0))
    val events = CopyOnWriteArrayList<String>()
    val sets = ConcurrentHashMap<MeasureScope, List<Song>>()
    val extraSongs = ConcurrentHashMap<String, Song>()
    val videoLists = ConcurrentHashMap<MeasureScope, List<Song>>()
    val measureDone = ConcurrentHashMap.newKeySet<String>()
    val analyseDone = ConcurrentHashMap.newKeySet<String>()
    @Volatile var onMeasure: (suspend (String) -> Unit)? = null
    @Volatile var onAnalyse: (suspend (String) -> Unit)? = null

    override val playing = MutableStateFlow(false)
    override val visible = MutableStateFlow(true)
    override val localTracks: StateFlow<List<LocalTrack>> = MutableStateFlow(emptyList())
    val likedIdsState = MutableStateFlow<Set<String>>(emptySet())
    override val likedIds: StateFlow<Set<String>> get() = likedIdsState
    override val downloadedIds: Flow<Set<String>> = MutableStateFlow(emptySet())
    override val recentPlay: Flow<String?> = MutableStateFlow(null)
    override val onlineFlow: Flow<Boolean> = onlineFlowState
    override val dedup: DedupWork = FakeDedup(events)

    val lyricsProvider = FakeLyricsProvider(events)
    override val videoWalk = VideoWalk(
        scope,
        look = { video ->
            events += "video:${video.id}"
            if (video.id == "block-video") kotlinx.coroutines.awaitCancellation()
        },
        checkpoints = checkpoints,
        checkpointKind = ScanCheckpointStore.VIDEOS,
    )
    override val lyrics = LyricsPass(
        scope = scope,
        lyrics = lyricsProvider,
        tries = prefsContext.getSharedPreferences("download_lyrics", 0),
        checkpoints = checkpoints,
        online = { onlineFlowState.value },
        offlineMode = { false },
        songs = { sets[MeasureScope.DOWNLOADED].orEmpty() + sets[MeasureScope.PHONE].orEmpty() },
    )
    override val measureSongs = MeasureSongs(
        scope = scope,
        measure = { form, _, _ ->
            events += "measure:$form"
            onMeasure?.invoke(form)
            measureDone += form
        },
        measured = { form, _ -> form in measureDone },
        formOf = { it },
        width = { 2 },
        unmetered = { onlineFlowState.value },
        checkpoints = checkpoints,
        checkpointKind = ScanCheckpointStore.MEASURE,
        playing = playing,
    )
    override val analyseSongs = MeasureSongs(
        scope = scope,
        measure = { form, _, _ ->
            events += "analyse:$form"
            onAnalyse?.invoke(form)
            analyseDone += form
        },
        measured = { form, _ -> form in analyseDone },
        formOf = { it },
        width = { 2 },
        unmetered = { onlineFlowState.value },
        checkpoints = checkpoints,
        checkpointKind = ScanCheckpointStore.ANALYSE,
        playing = playing,
    )

    private lateinit var scan: FullScan
    override val fullScan: FullScan get() = scan
    val keepSetsScanned: KeepSetsScanned

    init {
        scan = FullScan(this, scope)
        keepSetsScanned = KeepSetsScanned(this, scope, settleMs = settleMs, retryMs = retryMs, phoneWaitMs = 100)
    }

    override fun online(): Boolean = onlineFlowState.value

    override suspend fun songs(set: MeasureScope): List<Song> = sets[set].orEmpty()

    override suspend fun ids(set: MeasureScope): List<String> =
        if (set == MeasureScope.LIKED && likedIdsState.value.isNotEmpty()) likedIdsState.value.toList()
        else songs(set).map { it.id }.distinct()

    override suspend fun songsByIds(ids: List<String>): List<Song> {
        val all = sets.values.flatten() + extraSongs.values
        val byId = all.associateBy { it.id }
        return ids.mapNotNull { byId[it] ?: extraSongs[it] }
    }

    override suspend fun videos(set: MeasureScope): List<Song> = videoLists[set] ?: songs(set).filter { it.isVideo }
}

/** Waits for [check] to hold, failing with [what] instead of hanging. */
fun until(what: String, timeoutMs: Long = 5_000, check: () -> Boolean) = runBlocking {
    try {
        withTimeout(timeoutMs) { while (!check()) delay(5) }
    } catch (e: Throwable) {
        throw AssertionError("$what: it didn't happen", e)
    }
}
