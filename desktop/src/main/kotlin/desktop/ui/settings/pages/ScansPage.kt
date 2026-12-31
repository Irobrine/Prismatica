package desktop.ui.settings.pages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.data.model.songCount
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.screens.settings.LinkRow
import com.prism.music.ui.screens.settings.RowsSheet
import com.prism.music.ui.screens.settings.SwitchRow
import desktop.scan.FullScan
import desktop.scan.LocalScanUi
import desktop.scan.MeasureScope
import desktop.scan.ScanUi
import desktop.scan.VideoScope
import desktop.scan.fullScanText
import desktop.scan.lyricsPassText
import desktop.scan.analysis.AnalysisScansGroup
import desktop.scan.dedup.DedupScansGroup
import desktop.ui.settings.Group
import desktop.ui.settings.PageContext
import desktop.ui.settings.PageSpec
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.SettingsPageFrame
import desktop.ui.settings.StateLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings -> Scans on this computer: the scans Prism makes over a set of songs, in the phone's six groups and order:
 * "One after another" (Scan a set of songs, Keep sets scanned), the sound analysis (owned by desktop/scan/analysis),
 * Loudness (Measure songs now when Normalize is on; otherwise a link to Sound & quality), Lyrics (Get missing lyrics),
 * Music videos (Update music videos) and Duplicate songs (owned by desktop/scan/dedup).
 *
 * Desktop adaptations: Android-only rows are left out honestly (there is no cellular/mobile-data choice on a computer
 * and no charging-only rule), and scans run in the app's own coroutine scope with their progress, Stop and carry-on in
 * the rows here (no foreground service). Offline or in Offline mode the network steps are skipped and the group says
 * so. The page's own rows write `keep_sets_scanned` and `download_video_songs`; the analysis and duplicate groups own
 * their settings keys and state.
 */
object ScansPage : PageSpec {
    // Own rows write keep_sets_scanned and download_video_songs; AnalysisScansGroup writes the analysis keys and
    // DedupScansGroup the duplicate keys (both drawn inside this page's frame), so Reset this page lists every stored
    // setting the page shows.
    override val keys: List<String> = listOf(
        "keep_sets_scanned", "download_video_songs",
        "analysis_background", "analysis_tagger", "sleep_vocals_count",
        "dedup_enabled", "dedup_overrides",
    )

    override fun value(s: AppSettings): String = scansValue(s)

    @Composable
    override fun Content(ctx: PageContext) {
        val s = ctx.s
        val d = ctx.d
        val prefs = ctx.prefs
        val ui = LocalScanUi.current
        SettingsPageFrame(SettingsPage.SCANS, ctx, keys) {
            // Every scan in turn over the catalogue picked from the sheet ([FullScan]).
            Group(tr(R.string.scans_everything_at_once)) {
                FullScanRow(ui, s.behavior.keepSetsScanned)
                // A set scanned through stays so: its new songs are scanned soon after they join ([KeptScans]).
                SwitchRow(
                    tr(R.string.keep_sets_scanned), s.behavior.keepSetsScanned,
                    info = tr(R.string.keep_sets_scanned_info),
                    changed = s.behavior.keepSetsScanned != d.behavior.keepSetsScanned,
                ) { prefs.setKeepSetsScanned(it) }
                if (ui != null && !ui.online()) StateLine(
                    if (s.behavior.offlineMode) tr(R.string.offline_mode_on_hint) else tr(R.string.you_re_offline_check_your_connection),
                )
            }
            // Sound analysis: the lambda-owned group renders its own settings card and Analyse now row.
            AnalysisScansGroup(ctx)
            // Always here (the owner's choice): with Normalize off the row says so and leads to where it is turned on,
            // rather than vanishing. "Scan a set of songs" still only measures while Normalize is on.
            Group(tr(R.string.loudness)) {
                if (s.normalize) SongsWalkRow(ui, SongsWalk.MEASURE)
                else LinkRow(
                    tr(R.string.measure_songs_now),
                    value = tr(R.string.scans_measure_normalize_off),
                    info = tr(R.string.measure_songs_now_info),
                ) { ctx.actions.openPage(SettingsPage.SOUND_QUALITY) }
            }
            Group(tr(R.string.lyrics)) {
                LyricsRow(ui)
            }
            // The library's music videos: the song that replaces them in lists, found ahead of a tap, and the phone's
            // "Also download each music video's song" alongside a saved video.
            Group(tr(R.string.music_videos_label)) {
                VideoWalkRow(ui)
                SwitchRow(
                    tr(R.string.download_video_songs), s.behavior.downloadVideoSongs,
                    info = tr(R.string.download_video_songs_info),
                    changed = s.behavior.downloadVideoSongs != d.behavior.downloadVideoSongs,
                ) { prefs.setDownloadVideoSongs(it) }
            }
            // Duplicate songs: the lambda-owned group renders its scan row and hide/override settings.
            DedupScansGroup(ctx)
        }
    }
}

/**
 * The root's line for Scans: whether the analysis runs by itself, and "Duplicates hidden" while they are. Only stored
 * settings (the root draws it without the scans' live state); each scan says how it's getting on on the page itself.
 */
fun scansValue(s: AppSettings): String = listOfNotNull(
    tr(if (s.behavior.analysis.background) R.string.scans_root_background else R.string.scans_root_by_hand),
    if (s.behavior.dedup.enabled) tr(R.string.scans_root_dedup) else null,
).joinToString(" · ")

/** A flow value from the live [ScanUi], or [fallback] when no scan services are provided (previews, page tests). */
@Composable
private fun <T> scanValue(ui: ScanUi?, fallback: T, flow: (ScanUi) -> StateFlow<T>): T {
    val f: StateFlow<T> = if (ui != null) flow(ui) else remember { MutableStateFlow(fallback) }
    return f.collectAsState().value
}

/**
 * "Scan a set of songs" ([FullScan]): a tap opens the sheet of the four sets, each with how many songs it holds and the
 * scans it would run; a pick starts the scan and the sheet goes. While it runs the row says the step and how far that
 * step is, and a tap stops it, keeping its place; the tap after that carries on from the step it stopped on rather than
 * opening the sheet again.
 */
@Composable
private fun FullScanRow(ui: ScanUi?, keepOn: Boolean) {
    val running = scanValue(ui, false) { it.fullRunning }
    val state = scanValue(ui, null as FullScan.State?) { it.fullState }
    val marked = scanValue(ui, emptySet<MeasureScope>()) { it.keptMarked }
    var open by rememberSaveable("full-scan") { mutableStateOf(false) }
    var sizes by remember { mutableStateOf<Map<MeasureScope, Int>>(emptyMap()) }
    var left by remember { mutableStateOf<Map<MeasureScope, Int>>(emptyMap()) }

    val now = state
    LinkRow(
        tr(R.string.full_scan),
        value = fullScanText(running, now),
        info = tr(R.string.full_scan_info), action = true, enabled = ui != null,
    ) {
        when {
            running -> ui?.stopFull()
            now != null -> ui?.resumeFull()
            else -> open = true
        }
    }
    if (open) {
        LaunchedEffect(open) {
            if (ui == null) return@LaunchedEffect
            sizes = emptyMap()
            left = emptyMap()
            // The sets Prism has to hand first, so the sheet fills as it opens; the Library's needs the database read.
            val sets = MeasureScope.entries.filter { it != MeasureScope.LIBRARY } + MeasureScope.LIBRARY
            // Each set's songs as counted: what a set with nothing left is marked as scanned with (Keep sets scanned).
            val counted = HashMap<MeasureScope, List<String>>()
            for (set in sets) {
                val ids = withContext(Dispatchers.IO) { runCatching { ui.ids(set) }.getOrNull() } ?: continue
                counted[set] = ids
                sizes = sizes + (set to ids.size)
            }
            // What's left takes longer (each song's lyrics are looked at): said once it's known, set by set, each song's
            // lyrics looked at once for all four (the sets overlap).
            val lyricsDue = java.util.concurrent.ConcurrentHashMap<Song, Boolean>()
            for (set in sets) {
                val n = withContext(Dispatchers.IO) { runCatching { ui.left(set, lyricsDue) }.getOrNull() } ?: continue
                left = left + (set to n)
                // "Nothing left to scan": the set is scanned through, with the switch on or not (turned on later, it
                // knows). An empty set isn't: there's nothing it was scanned with. Nor one counted offline, where no
                // song's lyrics are counted as left.
                val ids = counted[set]
                if (n == 0 && !ids.isNullOrEmpty() && ui.online()) ui.markScanned(set, ids)
            }
        }
        // The steps each set would run with the settings as they are now.
        val steps by produceState(emptyMap<MeasureScope, String>()) {
            value = withContext(Dispatchers.IO) {
                MeasureScope.entries.associateWith { set ->
                    ui?.stepsFor(set).orEmpty().joinToString(" → ") { it.title }
                }
            }
        }
        RowsSheet(tr(R.string.full_scan), { open = false }, info = tr(R.string.full_scan_info)) {
            MeasureScope.entries.forEach { set ->
                val count = sizes[set]
                val todo = left[set]
                // Keep sets scanned: a set scanned through says it's kept so (with the switch on).
                val kept = if (keepOn && set in marked) " · " + tr(R.string.keep_sets_scanned_kept) else ""
                LinkRow(
                    set.title,
                    // "12 songs left of 300", "Nothing left to scan", or the set's size while what's left is counted.
                    value = when {
                        count == null -> null
                        todo == null -> songCount(count) + " · " + tr(R.string.full_scan_counting)
                        todo == 0 -> tr(R.string.full_scan_nothing_left, count) + kept
                        else -> tr(R.string.full_scan_left, songCount(todo), count) + kept
                    },
                    info = steps[set],
                    // A set with no songs says so (0 songs) and does nothing.
                    enabled = count != null && count != 0 && ui != null,
                    action = true,
                ) {
                    open = false
                    ui?.startFull(set)
                }
            }
        }
    }
}

/**
 * "Measure songs now" and "Analyse now": the walk at the listener's own word, on a set of songs of their choosing, one
 * song at a time ([desktop.scan.MeasureSongs]): songs already done are left out, so a walk is only the work left.
 *
 * A tap opens the sheet of the four sets, each with how many of its songs are left. A pick starts the walk and the
 * sheet goes; while it runs the row says how far it is, and a tap stops it - the count is kept, and the next tap carries
 * on from it rather than starting the set over. A song a walk walked but couldn't do is said rather than finishing as
 * though it had been: the sheet lists it with "Try again" and "Don't scan". A kept song leaves the count until the
 * sheet's "Scan again" row puts it back.
 */
@Composable
private fun SongsWalkRow(ui: ScanUi?, walk: SongsWalk, infoExtra: String? = null) {
    val scope = rememberCoroutineScope()
    val running = scanValue(ui, false) { if (walk == SongsWalk.MEASURE) it.measureRunning else it.analyseRunning }
    val done = scanValue(ui, null as Pair<Int, Int>?) { if (walk == SongsWalk.MEASURE) it.measureProgress else it.analyseProgress }
    val couldnt = scanValue(ui, null as List<Pair<String, String>>?) { if (walk == SongsWalk.MEASURE) it.measureCouldnt else it.analyseCouldnt }
    var open by rememberSaveable(walk.name, "songs-walk") { mutableStateOf(false) }
    // How many of each set's songs are left: empty until the sheet has counted them.
    var left by remember(walk) { mutableStateOf<Map<MeasureScope, Int>>(emptyMap()) }
    // How many of them the listener has kept from being scanned (the sheet's last row puts them back).
    var kept by remember(walk) { mutableIntStateOf(0) }
    // The counts are taken again after a skip or a let-back, with the sheet open through both.
    var countedAt by remember(walk) { mutableIntStateOf(0) }
    // The songs the last walk couldn't do, as the library names them.
    val failed by produceState(emptyMap<String, Song>(), couldnt, ui) {
        val ids = couldnt.orEmpty().map { it.second }.distinct()
        value = if (ids.isEmpty() || ui == null) emptyMap() else runCatching {
            withContext(Dispatchers.IO) { ui.songsByIds(ids) }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList()).associateBy { it.id }
    }
    fun start(pairs: List<Pair<String, String>>) {
        if (pairs.isEmpty() || ui == null) return
        val network = ui.online()
        if (walk == SongsWalk.MEASURE) ui.startMeasure(pairs, network) else ui.startAnalyse(pairs, network)
    }
    val onClick: () -> Unit = {
        when {
            running -> if (walk == SongsWalk.MEASURE) ui?.stopMeasure() else ui?.stopAnalyse()
            // A stopped walk carries on where it stopped: its count is kept, and what it counted isn't walked again.
            done != null -> if (walk == SongsWalk.MEASURE) ui?.resumeMeasure() else ui?.resumeAnalyse()
            else -> open = true
        }
    }
    val value = walkText(walk, running, done, couldnt)
    val info = listOfNotNull(tr(walk.info), infoExtra).joinToString("\n")
    // Literal titles so Settings search indexes the rows from this page's code.
    if (walk == SongsWalk.MEASURE) {
        LinkRow(tr(R.string.measure_songs_now), value = value, info = info, action = true, enabled = ui != null, onClick = onClick)
    } else {
        LinkRow(tr(R.string.analysis_now), value = value, info = info, action = true, enabled = ui != null, onClick = onClick)
    }
    if (open) {
        LaunchedEffect(open, countedAt) {
            if (ui == null) return@LaunchedEffect
            left = emptyMap()
            kept = 0
            // The sets Prism has to hand first, so the sheet fills as it opens; the Library's needs the database read.
            val sets = MeasureScope.entries.filter { it != MeasureScope.LIBRARY } + MeasureScope.LIBRARY
            val all = LinkedHashSet<String>()
            val counts = HashMap<MeasureScope, Int>()
            withContext(Dispatchers.IO) {
                for (set in sets) {
                    val ids = runCatching { ui.ids(set) }.getOrDefault(emptyList())
                    all += ids
                    val pending = runCatching {
                        if (walk == SongsWalk.MEASURE) ui.pendingMeasure(ids) else ui.pendingAnalyse(ids)
                    }.getOrDefault(emptyList())
                    counts[set] = pending.size
                }
            }
            left = counts
            kept = runCatching {
                if (walk == SongsWalk.MEASURE) ui.keptMeasure(all.toList()) else ui.keptAnalyse(all.toList())
            }.getOrDefault(0)
        }
        RowsSheet(tr(walk.title), { open = false }) {
            // The last walk's songs it couldn't do: said, with a try at each again and a way to keep one from being
            // scanned at all.
            couldnt?.takeIf { it.isNotEmpty() }?.let { missed ->
                Text(
                    tr(walk.couldnt, songCount(missed.size)),
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 20.dp, end = 16.dp, top = 2.dp, bottom = 2.dp),
                )
                missed.forEach { (form, id) ->
                    val song = failed[id]
                    Row(
                        Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(song?.title ?: id, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                song?.artistText.orEmpty(), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(onClick = { open = false; start(listOf(form to id)) }) { Text(tr(R.string.try_again)) }
                        TextButton(onClick = {
                            if (walk == SongsWalk.MEASURE) ui?.skipFailedMeasure(form, id) else ui?.skipFailedAnalyse(form, id)
                            countedAt++
                        }) { Text(tr(walk.dont)) }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            MeasureScope.entries.forEach { set ->
                val count = left[set]
                LinkRow(
                    set.title,
                    value = count?.let { songCount(it) },
                    // A set with nothing left says so (0 songs) and does nothing.
                    enabled = count != null && count != 0 && ui != null,
                    action = true,
                ) {
                    open = false
                    scope.launch {
                        val ids = withContext(Dispatchers.IO) { runCatching { ui?.ids(set) }.getOrNull() }.orEmpty()
                        val pairs = withContext(Dispatchers.IO) {
                            if (ui == null) emptyList() else runCatching {
                                if (walk == SongsWalk.MEASURE) ui.pendingMeasure(ids) else ui.pendingAnalyse(ids)
                            }.getOrDefault(emptyList())
                        }
                        start(pairs)
                    }
                }
            }
            // Songs kept from being scanned aren't work, so the sets count them out; this puts them back.
            if (kept > 0) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 2.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        tr(walk.notDone, songCount(kept)),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = {
                        if (walk == SongsWalk.MEASURE) ui?.scanAgainMeasure() else ui?.scanAgainAnalyse()
                        countedAt++
                    }) { Text(tr(walk.again)) }
                }
            }
        }
    }
}

/**
 * "Get missing lyrics", the backfill pass as a row: it says how far the pass is, a tap while it runs stops it, and the
 * next tap carries on from where it stopped (the pass keeps its count).
 */
@Composable
private fun LyricsRow(ui: ScanUi?) {
    val running = scanValue(ui, false) { it.lyricsRunning }
    val paused = scanValue(ui, false) { it.lyricsPaused }
    val pass = scanValue(ui, null as Pair<Int, Int>?) { it.lyricsPass }
    LinkRow(
        tr(R.string.get_missing_lyrics),
        value = lyricsPassText(running, paused, pass),
        info = tr(R.string.scans_lyrics_info), action = true, enabled = ui != null,
    ) {
        // A forced pass starts itself, and carries on a stopped one rather than starting over.
        ui?.toggleLyrics()
    }
}

/**
 * "Update music videos", with the design of "Measure songs now": a tap asks the catalogues ([VideoScope]) how many music
 * videos each has, then opens the sheet with them; a pick starts the walk over that set and the sheet goes. While it
 * runs the row says how far it is and a tap stops it, keeping its count; the tap after that carries on rather than
 * opening the sheet again.
 */
@Composable
private fun VideoWalkRow(ui: ScanUi?) {
    val scope = rememberCoroutineScope()
    val running = scanValue(ui, false) { it.videoRunning }
    val progress = scanValue(ui, null as Pair<Int, Int>?) { it.videoProgress }
    var open by rememberSaveable("video-walk") { mutableStateOf(false) }
    // Each catalogue's music videos, counted before the sheet opens (the set a pick then runs over).
    var sets by remember { mutableStateOf<Map<VideoScope, List<Song>>>(emptyMap()) }
    var counting by remember { mutableStateOf(false) }

    fun choose(videos: List<Song>) {
        open = false
        // The listener asked for it and is waiting on it: a few videos at a time.
        ui?.startVideos(videos)
    }

    LinkRow(
        tr(R.string.update_music_videos),
        value = when {
            running -> progress?.let { tr(R.string.matching_videos_n_of_n, it.first, it.second) }
            progress != null -> progress?.let { tr(R.string.videos_stopped_at, it.first, it.second) }
            counting -> tr(R.string.counting_videos)
            else -> null
        },
        info = tr(R.string.update_music_videos_info), action = true, enabled = ui != null,
    ) {
        when {
            running -> ui?.stopVideos()
            // A stopped walk carries on where it stopped: its count is kept, and what it looked at isn't looked at again.
            progress != null -> ui?.resumeVideos()
            !counting && ui != null -> scope.launch {
                counting = true
                try {
                    sets = withContext(Dispatchers.IO) {
                        val out = LinkedHashMap<VideoScope, List<Song>>()
                        for (set in VideoScope.entries) out[set] = runCatching { ui.videos(set) }.getOrDefault(emptyList())
                        out
                    }
                    open = true
                } finally {
                    counting = false
                }
            }
        }
    }
    if (open) {
        // The sheet's own `open` outlives a recomposition, its counts don't: counted again rather than shown empty.
        LaunchedEffect(Unit) {
            if (sets.isEmpty() && ui != null) {
                sets = withContext(Dispatchers.IO) {
                    val out = LinkedHashMap<VideoScope, List<Song>>()
                    for (set in VideoScope.entries) out[set] = runCatching { ui.videos(set) }.getOrDefault(emptyList())
                    out
                }
            }
        }
        RowsSheet(tr(R.string.update_music_videos), { open = false }) {
            VideoScope.entries.forEach { set ->
                val videos = sets[set]
                LinkRow(
                    set.title,
                    value = videos?.let { trp(R.plurals.n_videos_short, it.size, it.size) },
                    // A set with nothing in it says so (0 music videos) and does nothing.
                    enabled = videos != null && videos.isNotEmpty() && ui != null,
                    action = true,
                ) {
                    if (videos != null && videos.isNotEmpty()) choose(videos)
                }
            }
        }
    }
}
