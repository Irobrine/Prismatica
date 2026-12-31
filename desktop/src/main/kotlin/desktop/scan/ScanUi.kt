package desktop.scan

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.staticCompositionLocalOf
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.data.model.songCount
import com.prism.music.tr
import kotlinx.coroutines.flow.StateFlow

/**
 * What the Settings -> Scans page (and the links to it from other settings pages) reads and does on the desktop: the
 * live status of the walks, their start/stop/resume actions and the set counts. The real implementation
 * ([DesktopScanUi]) wraps [ScanServices]; tests provide a fake through [LocalScanUi]. A null LocalScanUi leaves the page
 * readable with its actions disabled (never a dead link: rows say so), which is what previews and page-level tests see.
 */
interface ScanUi {
    val fullRunning: StateFlow<Boolean>
    val fullState: StateFlow<FullScan.State?>
    val keptMarked: StateFlow<Set<MeasureScope>>

    val measureRunning: StateFlow<Boolean>
    val measureProgress: StateFlow<Pair<Int, Int>?>
    val measureCouldnt: StateFlow<List<Pair<String, String>>?>
    val analyseRunning: StateFlow<Boolean>
    val analyseProgress: StateFlow<Pair<Int, Int>?>
    val analyseCouldnt: StateFlow<List<Pair<String, String>>?>

    val lyricsRunning: StateFlow<Boolean>
    val lyricsPaused: StateFlow<Boolean>
    val lyricsPass: StateFlow<Pair<Int, Int>?>

    val videoRunning: StateFlow<Boolean>
    val videoProgress: StateFlow<Pair<Int, Int>?>

    /** Online and not in Offline mode: network steps can run; measure/analyse may fetch streams. */
    fun online(): Boolean

    fun startFull(set: MeasureScope)
    fun stopFull()
    fun resumeFull()
    fun stepsFor(set: MeasureScope): List<FullScan.Step>
    suspend fun ids(set: MeasureScope): List<String>
    suspend fun left(set: MeasureScope, lyricsDue: MutableMap<Song, Boolean>): Int
    fun markScanned(set: MeasureScope, ids: List<String>)

    suspend fun pendingMeasure(ids: List<String>): List<Pair<String, String>>
    suspend fun pendingAnalyse(ids: List<String>): List<Pair<String, String>>
    fun keptMeasure(ids: List<String>): Int
    fun keptAnalyse(ids: List<String>): Int
    fun startMeasure(pairs: List<Pair<String, String>>, network: Boolean)
    fun stopMeasure()
    fun resumeMeasure()
    fun skipFailedMeasure(form: String, song: String)
    fun scanAgainMeasure()
    fun startAnalyse(pairs: List<Pair<String, String>>, network: Boolean)
    fun stopAnalyse()
    fun resumeAnalyse()
    fun skipFailedAnalyse(form: String, song: String)
    fun scanAgainAnalyse()
    suspend fun songsByIds(ids: List<String>): List<Song>

    /** "Get missing lyrics": a tap while it runs stops it, otherwise it starts (or carries on) a forced pass. */
    fun toggleLyrics()
    fun stopLyrics()

    suspend fun videos(scope: VideoScope): List<Song>
    fun startVideos(videos: List<Song>)
    fun stopVideos()
    fun resumeVideos()
}

/** The scans' UI model for the composition (provided by Main around the shell; tests wrap SettingsScreen). */
val LocalScanUi = staticCompositionLocalOf<ScanUi?> { null }

/** What "Scan a set of songs" is doing, in words (its step and how far), or null while no scan is under way or stopped. */
fun fullScanText(running: Boolean, now: FullScan.State?): String? = when {
    now == null -> null
    running -> {
        val step = tr(R.string.full_scan_step, now.index, now.count, now.step.title)
        val count = now.progress?.let { step + " · " + tr(R.string.full_scan_n_of_n, it.first, it.second) } ?: step
        val text = if (now.underWay > 0) count + ", " + tr(R.string.full_scan_under_way, now.underWay) else count
        // A keep-up (Keep sets scanned) says whose set, as the listener didn't start it.
        if (now.keepUp) tr(R.string.keep_sets_scanned_running, now.set.title, text) else text
    }
    else -> tr(R.string.full_scan_stopped_at, now.index, now.count)
}

/** What the lyrics pass is doing, in words; null while there's nothing to say. */
fun lyricsPassText(running: Boolean, paused: Boolean, pass: Pair<Int, Int>?): String? = when {
    running && pass != null -> tr(R.string.scans_lyrics_running, pass.first, pass.second)
    running -> tr(R.string.scans_lyrics_starting)
    paused && pass != null -> tr(R.string.scans_lyrics_stopped, pass.first, pass.second)
    else -> null
}

/** The live "Scan a set of songs" line for links to Scans from other settings pages (null at rest). */
@Composable
fun fullScanStatus(): String? {
    val ui = LocalScanUi.current ?: return null
    val running = ui.fullRunning.collectAsState().value
    val state = ui.fullState.collectAsState().value
    return fullScanText(running, state)
}

/** The live "Measure songs now" line for Sound & quality's link to Scans (null at rest). */
@Composable
fun measureStatus(): String? {
    val ui = LocalScanUi.current ?: return null
    val running = ui.measureRunning.collectAsState().value
    val done = ui.measureProgress.collectAsState().value
    val couldnt = ui.measureCouldnt.collectAsState().value
    return when {
        done != null -> tr(if (running) R.string.measuring_n_of_n else R.string.measure_songs_stopped_at, done.first, done.second)
        couldnt != null -> tr(R.string.measure_songs_couldnt_measure, songCount(couldnt.size))
        else -> null
    }
}

/** The live [ScanUi] over the app's scan services. */
class DesktopScanUi(private val services: ScanServices) : ScanUi {
    override val fullRunning: StateFlow<Boolean> get() = services.fullScan.running
    override val fullState: StateFlow<FullScan.State?> get() = services.fullScan.state
    override val keptMarked: StateFlow<Set<MeasureScope>> get() = services.keptScans.marked

    override val measureRunning: StateFlow<Boolean> get() = services.measureSongs.running
    override val measureProgress: StateFlow<Pair<Int, Int>?> get() = services.measureSongs.progress
    override val measureCouldnt: StateFlow<List<Pair<String, String>>?> get() = services.measureSongs.couldnt
    override val analyseRunning: StateFlow<Boolean> get() = services.analyseSongs.running
    override val analyseProgress: StateFlow<Pair<Int, Int>?> get() = services.analyseSongs.progress
    override val analyseCouldnt: StateFlow<List<Pair<String, String>>?> get() = services.analyseSongs.couldnt

    override val lyricsRunning: StateFlow<Boolean> get() = services.lyrics.lyricsRunning
    override val lyricsPaused: StateFlow<Boolean> get() = services.lyrics.lyricsPaused
    override val lyricsPass: StateFlow<Pair<Int, Int>?> get() = services.lyrics.lyricsPass

    override val videoRunning: StateFlow<Boolean> get() = services.videoWalk.running
    override val videoProgress: StateFlow<Pair<Int, Int>?> get() = services.videoWalk.progress

    override fun online(): Boolean = services.online()

    override fun startFull(set: MeasureScope) = services.fullScan.start(set)
    override fun stopFull() = services.fullScan.stop()
    override fun resumeFull() = services.fullScan.resume()
    override fun stepsFor(set: MeasureScope): List<FullScan.Step> = services.fullScan.stepsFor(set)
    override suspend fun ids(set: MeasureScope): List<String> = services.world.ids(set)
    override suspend fun left(set: MeasureScope, lyricsDue: MutableMap<Song, Boolean>): Int = services.fullScan.left(set, lyricsDue)
    override fun markScanned(set: MeasureScope, ids: List<String>) {
        if (ids.isNotEmpty()) services.keptScans.mark(set, ids)
    }

    override suspend fun pendingMeasure(ids: List<String>): List<Pair<String, String>> = services.measureSongs.pending(ids)
    override suspend fun pendingAnalyse(ids: List<String>): List<Pair<String, String>> = services.analyseSongs.pending(ids)
    override fun keptMeasure(ids: List<String>): Int = services.measureSongs.kept(ids)
    override fun keptAnalyse(ids: List<String>): Int = services.analyseSongs.kept(ids)
    override fun startMeasure(pairs: List<Pair<String, String>>, network: Boolean) = services.measureSongs.start(pairs, network)
    override fun stopMeasure() = services.measureSongs.stop()
    override fun resumeMeasure() = services.measureSongs.resume()
    override fun skipFailedMeasure(form: String, song: String) = services.measureSongs.skipFailed(form, song)
    override fun scanAgainMeasure() = services.measureSongs.scanAgain()
    override fun startAnalyse(pairs: List<Pair<String, String>>, network: Boolean) = services.analyseSongs.start(pairs, network)
    override fun stopAnalyse() = services.analyseSongs.stop()
    override fun resumeAnalyse() = services.analyseSongs.resume()
    override fun skipFailedAnalyse(form: String, song: String) = services.analyseSongs.skipFailed(form, song)
    override fun scanAgainAnalyse() = services.analyseSongs.scanAgain()
    override suspend fun songsByIds(ids: List<String>): List<Song> = services.songsByIds(ids)

    override fun toggleLyrics() {
        if (services.lyrics.lyricsRunning.value) services.lyrics.stopLyrics() else services.lyrics.backfillLyrics(force = true)
    }

    override fun stopLyrics() = services.lyrics.stopLyrics()

    override suspend fun videos(scope: VideoScope): List<Song> = scope.videos(services.world)
    override fun startVideos(videos: List<Song>) = services.videoWalk.start(videos, VideoWalk.LISTENER_WIDTH)
    override fun stopVideos() = services.videoWalk.stop()
    override fun resumeVideos() = services.videoWalk.resume()
}
