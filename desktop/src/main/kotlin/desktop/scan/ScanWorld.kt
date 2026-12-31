package desktop.scan

import com.prism.music.data.model.Song
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.scan.ScanCheckpointStore
import desktop.offline.LocalTrack
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The desktop's dedup scan as the full scan's DUPLICATES step drives it: the same start/stop/restore contract as the
 * phone's `DedupScanner` (owned by the dedup agent's `desktop.scan.dedup` code). Kept as a tiny interface here so the
 * scan core doesn't depend on the dedup engine's own classes and tests can plug in a fake.
 */
interface DedupWork {
    val running: StateFlow<Boolean>
    val progress: StateFlow<Pair<Int, Int>?>
    fun start(owner: String? = null, runId: String? = null)
    fun stop(expectedRunId: String? = null, requireMatch: Boolean = false)
    fun restoreInterrupted(expectedOwner: String? = null, expectedRunId: String? = null): Boolean
}

/**
 * A walk over a set of songs: the desktop's MeasureSongs and the analysis agent's AnalysisScanService share this shape
 * (pending/kept/skipFailed/scanAgain, progress/running/underWay/couldnt, start/resume/stop and checkpoints), so FullScan's
 * ANALYSE and MEASURE steps can drive either one.
 */
interface WalkWork {
    val running: StateFlow<Boolean>
    val progress: StateFlow<Pair<Int, Int>?>
    val underWay: StateFlow<Int>
    val couldnt: StateFlow<List<Pair<String, String>>?>
    fun pending(songIds: List<String>): List<Pair<String, String>>
    fun kept(songIds: List<String>): Int
    fun skipFailed(form: String, song: String)
    fun scanAgain()
    fun network(cellular: Boolean): Boolean
    fun start(
        pairs: List<Pair<String, String>>,
        network: Boolean,
        cellular: Boolean = false,
        owner: String? = null,
        runId: String? = null,
        gentle: Boolean = false,
    )
    fun resume(owner: String? = null, runId: String? = null)
    fun stop(expectedRunId: String? = null, requireMatch: Boolean = false)
    fun restoreInterrupted(expectedOwner: String? = null, expectedRunId: String? = null): Boolean
}

/**
 * Everything the desktop scans read and drive, gathered in one interface so the orchestration (FullScan, Keep sets
 * scanned) can run against the real app in Main/ScanServices or against fakes in tests. This replaces the phone's direct
 * reach into `AppContainer` (local music, downloads, database, network, player, settings, analysis and dedup services).
 *
 * Desktop adaptations:
 * - the network is online or offline (`online()`/`onlineFlow`), never metered: cellular choices are gone and snapshots
 *   keep `cellular = false`;
 * - the app is visible while its window/tray process runs (`visible`), no Android foreground service is needed;
 * - local files come from `LocalLibrary` ([localTracks]);
 * - the library set is the desktop's songs table (liked/played/tagged) ([songs]);
 * - a keep-up's gentle walks use [playing] (playing or buffering).
 */
interface ScanWorld {
    val settings: SettingsRepository
    val fullScan: FullScan
    val keptScans: KeptScans
    val checkpoints: ScanCheckpointStore
    val videoWalk: VideoWalk
    val lyrics: LyricsPass
    val analyseSongs: WalkWork
    val measureSongs: WalkWork
    /** The desktop dedup scanner, when the dedup feature is wired; null omits the DUPLICATES step. */
    val dedup: DedupWork?

    /** Whether music is playing or buffering now (a keep-up's gentle walks throttle while true). */
    val playing: Flow<Boolean>

    /** Whether Prism is on screen (desktop: window/tray open); a keep-up waits for it. */
    val visible: StateFlow<Boolean>

    /** The computer's own music files (desktop/offline LocalLibrary). */
    val localTracks: StateFlow<List<LocalTrack>>

    /** Liked song ids (the songs table's liked rows). */
    val likedIds: StateFlow<Set<String>>

    /** Completed download ids, changing as downloads finish or are removed. */
    val downloadedIds: Flow<Set<String>>

    /** The most recently played song's id, changing as songs are played (a play brings a song into the Library). */
    val recentPlay: Flow<String?>

    /** Online/offline changes (desktop Offline mode included). */
    val onlineFlow: Flow<Boolean>

    fun online(): Boolean

    /** Makes sure the local music folder index is read (a scan restored with no screen up may not have read it yet). */
    suspend fun ensureLocal() {}

    /** The set's songs' ids now. */
    suspend fun ids(set: MeasureScope): List<String> = songs(set).map { it.id }.distinct()

    /** The set's songs themselves (the lyrics pass and the video walk need more than ids). */
    suspend fun songs(set: MeasureScope): List<Song>

    /** Songs by id (names of songs a walk couldn't scan, and the song of a picked form). */
    suspend fun songsByIds(ids: List<String>): List<Song>

    /** The music videos of [set]'s catalogue (the VIDEOS step). */
    suspend fun videos(set: MeasureScope): List<Song> = VideoScope.entries.firstOrNull { it.name == set.name }?.videos(this).orEmpty()

    /** Called before the ANALYSE step (the analysis index reads restored rows first, as on the phone). */
    suspend fun beforeAnalyse() {}
}
