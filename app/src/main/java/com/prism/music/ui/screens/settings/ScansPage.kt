package com.prism.music.ui.screens.settings

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.data.ModelStore
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupSettingsLogic
import com.prism.music.data.prefs.AppSettings
import com.prism.music.playback.DedupScanService
import com.prism.music.tr
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Routes
import com.prism.music.ui.components.TagReviewSheet
import com.prism.music.ui.screens.SettingEntry
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val page = SettingsPageId.SCANS

/** The page's six groups, by the names they're drawn, found and linked to under. */
internal object ScansGroups {
    val everything get() = tr(R.string.scans_everything_at_once)
    val analysis get() = tr(R.string.analysis_group)
    val loudness get() = tr(R.string.loudness)
    val lyrics get() = tr(R.string.lyrics)
    val videos get() = tr(R.string.music_videos_label)
    val duplicates get() = tr(R.string.dedup_settings)
}

/** Where a link elsewhere in Settings opens this page: at [group], or at its top. */
internal fun scansRoute(group: String? = null): String = Routes.settings(SettingsPageId.SCANS.key, group)

/**
 * Settings → Scans: every walk Prism makes over a set of songs, in one place. "Scan a set of songs" first (it runs the others
 * one after another), then each on its own: the sound analysis with its switches, loudness for Normalize, missing lyrics,
 * music videos and duplicate songs with how they are hidden. This file is the only place for the page: its composable,
 * its lines in Settings' search ([scansIndex]), its "Reset this page" keys ([scansLookKeys]), its line on the root
 * ([scansValue]) and the old group names it answers to ([scansOldGroups]).
 *
 * The scans used to sit where their results are used (Sound & quality, Recommendations & history, Downloads & data, the
 * Library's duplicate sheet); each of those places keeps a link here that says how the scan is getting on. Nothing here
 * is part of a Look, so "Reset this page" puts each row back through its own setter ([ListeningResets]).
 */
@Composable
fun ScansPage(bottomPadding: Dp, find: String? = null, showBack: Boolean = true, onSearch: (() -> Unit)? = null) {
    val c = LocalContainer.current
    val s = LocalAppSettings.current
    val prefs = c.settings
    val nav = LocalNavigator.current
    val context = LocalContext.current
    val d = remember { AppSettings() }
    val reset = ListeningResets()
    val onOff: (Boolean) -> String = { ListeningResets.onOff(it) }
    val an = s.behavior.analysis
    val dAn = d.behavior.analysis
    val dedup = s.behavior.dedup
    val overrides = DedupSettingsLogic.parse(dedup.overrides)

    // What differs from how Prism comes, for the rows' dots and for Reset this page (top to bottom, as the page).
    // One after another: sets scanned through aren't kept up.
    val keepSetsChanged = reset.add(tr(R.string.keep_sets_scanned), s.behavior.keepSetsScanned, d.behavior.keepSetsScanned, onOff) { prefs.setKeepSetsScanned(it) }
    // The sound analysis: on in the background while charging, no tagger, vocals count.
    val backgroundChanged = reset.add(tr(R.string.analysis_background), an.background, dAn.background, onOff) { prefs.setAnalysisBackground(it); AnalysisSchedule.later(c, context) }
    val chargingChanged = reset.add(tr(R.string.analysis_charging), an.charging, dAn.charging, onOff) { prefs.setAnalysisCharging(it); AnalysisSchedule.later(c, context) }
    val taggerChanged = reset.add(tr(R.string.analysis_tagger), an.tagger, dAn.tagger, onOff) { prefs.setAnalysisTagger(it) }
    val vocalsChanged = reset.add(tr(R.string.analysis_vocals_count), an.vocalsCount, dAn.vocalsCount, onOff) { prefs.setSleepVocalsCount(it) }
    // Music videos: their songs don't come down with them.
    val videoSongsChanged = reset.add(tr(R.string.download_video_songs), s.behavior.downloadVideoSongs, d.behavior.downloadVideoSongs, onOff) { prefs.setDownloadVideoSongs(it) }
    // Duplicates: hidden nowhere as Prism comes, every section following that, and the scan on Wi-Fi only.
    val hideChanged = reset.add(tr(R.string.dedup_hide), dedup.enabled, d.behavior.dedup.enabled, onOff) { prefs.setDedupEnabled(it) }
    val perSectionChanged = reset.add(tr(R.string.scans_dedup_per_section), overrides.size, 0, ::perSectionText) {
        DedupScope.entries.forEach { scope -> if (DedupSettingsLogic.override(scope, overrides) != null) prefs.setDedupOverride(scope, null) }
    }
    val cellularChanged = reset.add(tr(R.string.dedup_scan_cellular), dedup.cellular, d.behavior.dedup.cellular, onOff) { prefs.setDedupScanCellular(it) }

    SettingsPageScaffold(page.title, bottomPadding, showBack = showBack, onSearch = onSearch, find = find, reset = reset.pageReset()) {
        // Every scan in turn over the catalogue picked from the sheet ([com.prism.music.data.FullScan]).
        group(ScansGroups.everything) {
            FullScanRow()
            // A set scanned through stays so: its new songs are scanned soon after they join ([com.prism.music.data.KeptScans]).
            SwitchRow(tr(R.string.keep_sets_scanned), s.behavior.keepSetsScanned, info = tr(R.string.keep_sets_scanned_info), changed = keepSetsChanged) {
                prefs.setKeepSetsScanned(it)
            }
        }
        // The sound analysis (docs/audio-analysis.md): on the phone, from the scan Normalize already makes.
        group(ScansGroups.analysis, info = tr(R.string.analysis_group_info)) {
            ScansSoundAnalysis(backgroundChanged, chargingChanged, taggerChanged, vocalsChanged)
        }
        // Always here (the owner's choice): with Normalize off the row says so and leads to where it is turned on,
        // rather than vanishing. "Scan a set of songs" still only measures while Normalize is on.
        group(ScansGroups.loudness) {
            if (s.normalize) SongsWalkRow(SongsWalk.MEASURE)
            else LinkRow(tr(R.string.measure_songs_now), value = tr(R.string.scans_measure_normalize_off), info = tr(R.string.measure_songs_now_info)) {
                nav.go(Routes.settings(SettingsPageId.SOUND_QUALITY.key, tr(R.string.sound)))
            }
        }
        group(ScansGroups.lyrics) {
            ScansMissingLyrics()
        }
        // The library's music videos: the song that replaces them in lists, its sound got ready ahead of a tap — the
        // whole set at once, over the catalogue picked from the sheet. Lists also update by themselves as songs are found.
        group(ScansGroups.videos) {
            VideoWalkRow()
            // Downloads, but here: "Update music videos" is what fetches the songs of the videos already downloaded.
            SwitchRow(tr(R.string.download_video_songs), s.behavior.downloadVideoSongs, info = tr(R.string.download_video_songs_info), changed = videoSongsChanged) {
                prefs.setDownloadVideoSongs(it)
            }
        }
        group(ScansGroups.duplicates) {
            ScansDuplicates(hideChanged, perSectionChanged, cellularChanged)
        }
    }
}

/** The daily analysis job, set again after its switches change (the write lands first). */
private object AnalysisSchedule {
    fun later(c: AppContainer, context: Context) {
        c.scope.launch {
            delay(500)
            runCatching { com.prism.music.analysis.AnalysisWorker.schedule(context, c.settings.current.behavior.analysis) }
        }
    }
}

/**
 * Sound analysis' rows: the background job and its charging rule, the tagging model (a download, switched on and off
 * here), whether vocals lower the sleep score, "Analyse now" (the walk over a library of the listener's choosing), and
 * the suggested tags to review.
 */
@Composable
private fun ScansSoundAnalysis(backgroundChanged: Boolean, chargingChanged: Boolean, taggerChanged: Boolean, vocalsChanged: Boolean) {
    val c = LocalContainer.current
    val prefs = c.settings
    val s = LocalAppSettings.current
    val an = s.behavior.analysis
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val nav = LocalNavigator.current
    val states by c.models.states.collectAsState()
    val count by c.analysis.count.collectAsState()
    val toReview by c.db.analysis().reviewCount().collectAsState(0)
    var reviewing by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { c.analysis.load() }
    SwitchRow(tr(R.string.analysis_background), an.background, info = tr(R.string.analysis_background_info), changed = backgroundChanged) {
        prefs.setAnalysisBackground(it); AnalysisSchedule.later(c, context)
    }
    SwitchRow(tr(R.string.analysis_charging), an.charging, changed = chargingChanged, enabled = an.background) {
        prefs.setAnalysisCharging(it); AnalysisSchedule.later(c, context)
    }
    val runtime = ModelStore.Model.singRuntime()
    val needed = listOfNotNull(ModelStore.Model.YAMNET, runtime)
    val downloading = needed.mapNotNull { states[it] as? ModelStore.State.Downloading }.firstOrNull()
    val missing = needed.filter { states[it] !is ModelStore.State.Ready }
    SwitchRow(
        tr(R.string.analysis_tagger), an.tagger && runtime != null,
        value = downloading?.let { tr(R.string.tv_percent, (it.fraction * 100).toInt()) },
        info = tr(R.string.analysis_tagger_info, ModelStore.Model.sizeText(*missing.ifEmpty { listOf(ModelStore.Model.YAMNET) }.toTypedArray())),
        changed = taggerChanged, enabled = runtime != null,
    ) { on ->
        prefs.setAnalysisTagger(on)
        if (on) scope.launch {
            val ok = needed.all { c.models.download(it) }
            if (!ok) {
                prefs.setAnalysisTagger(false)
                Toast.makeText(context, tr(R.string.download_failed), Toast.LENGTH_SHORT).show()
            }
        } else {
            // Its 16 MB go with it; the engine stays (Sing's too).
            c.analysis.closeTagger()
            c.models.delete(ModelStore.Model.YAMNET)
        }
    }
    SwitchRow(tr(R.string.analysis_vocals_count), an.vocalsCount, info = tr(R.string.analysis_vocals_count_info), changed = vocalsChanged) { prefs.setSleepVocalsCount(it) }
    // The same walk (and sheet of sets) as "Measure songs now": progress, Stop and carry-on in the row itself.
    SongsWalkRow(SongsWalk.ANALYSE, infoExtra = tr(R.string.analysis_count, count))
    LinkRow(tr(R.string.sleep_scores), value = if (count > 0) tr(R.string.analysis_count, count) else null, info = tr(R.string.sleep_scores_info)) {
        nav.go(Routes.SLEEP_SCORES)
    }
    LinkRow(tr(R.string.analysis_review_tags), value = if (toReview > 0) toReview.toString() else null, action = true) { reviewing = true }
    if (reviewing) TagReviewSheet { reviewing = false }
}

/**
 * "Get missing lyrics", the Downloads menu's pass as a row (the menu keeps its item): it says how far the pass is, a tap
 * while it runs stops it, and the next tap carries on from where it stopped (the pass keeps its count).
 */
@Composable
private fun ScansMissingLyrics() {
    val c = LocalContainer.current
    val pass by c.downloads.lyricsPass.collectAsState()
    val running by c.downloads.lyricsRunning.collectAsState()
    val paused by c.downloads.lyricsPaused.collectAsState()
    LinkRow(
        tr(R.string.get_missing_lyrics),
        value = lyricsPassText(running, paused, pass),
        info = tr(R.string.scans_lyrics_info), action = true,
    ) {
        // A forced pass starts LyricsService itself, and carries on a stopped one rather than starting over.
        if (running) c.downloads.stopLyrics() else c.downloads.backfillLyrics(force = true)
    }
}

/** What the lyrics pass is doing, in words; null while there's nothing to say. */
internal fun lyricsPassText(running: Boolean, paused: Boolean, pass: Pair<Int, Int>?): String? = when {
    running && pass != null -> tr(R.string.scans_lyrics_running, pass.first, pass.second)
    running -> tr(R.string.scans_lyrics_starting)
    paused && pass != null -> tr(R.string.scans_lyrics_stopped, pass.first, pass.second)
    else -> null
}

/** "N of 5 sections set on their own", or that every section follows Hide duplicates. */
private fun perSectionText(own: Int): String =
    if (own == 0) tr(R.string.scans_dedup_per_section_none) else tr(R.string.scans_dedup_per_section_some, own, DedupScope.entries.size)

/**
 * Duplicate songs: the scan that finds them (the Duplicates sheet keeps its own button too), whether they are hidden,
 * each section's own choice (On, Off or following Hide duplicates, in a sheet), the scan's mobile data, and the sheet of
 * what was found.
 */
@Composable
private fun ScansDuplicates(hideChanged: Boolean, perSectionChanged: Boolean, cellularChanged: Boolean) {
    val c = LocalContainer.current
    val prefs = c.settings
    val s = LocalAppSettings.current
    val nav = LocalNavigator.current
    val scanner = c.dedup.scanner
    val running by scanner.running.collectAsState()
    val progress by scanner.progress.collectAsState()
    val outdated by scanner.indexOutdated.collectAsState()
    val dedup = s.behavior.dedup
    val overrides = DedupSettingsLogic.parse(dedup.overrides)
    LinkRow(
        tr(R.string.dedup_scan_now),
        value = when {
            running -> progress?.let { tr(R.string.dedup_scan_progress, it.first, it.second) } ?: tr(R.string.dedup_scan_running)
            outdated -> tr(R.string.dedup_index_outdated)
            else -> null
        },
        info = tr(R.string.scans_dedup_scan_info), action = true,
    ) {
        if (running) scanner.stop()
        else {
            scanner.start()
            DedupScanService.start(c.app)
        }
    }
    SwitchRow(tr(R.string.dedup_hide), dedup.enabled, info = tr(R.string.scans_dedup_hide_info), changed = hideChanged) { prefs.setDedupEnabled(it) }
    val perSection = tr(R.string.scans_dedup_per_section)
    var open by rememberSaveable(perSection, "dedup-per-section") { mutableStateOf(false) }
    LinkRow(perSection, value = perSectionText(overrides.size), info = tr(R.string.scans_dedup_per_section_info), changed = perSectionChanged) { open = true }
    if (open) RowsSheet(perSection, { open = false }) {
        // Each section: follow Hide duplicates (no stored choice), or hide or show here whatever it says.
        val choices = listOf<Boolean?>(null, true, false)
        DedupScope.entries.forEach { scope ->
            ChoiceRow(scopeLabel(scope), choices, DedupSettingsLogic.override(scope, overrides), ::overrideLabel) { prefs.setDedupOverride(scope, it) }
        }
    }
    SwitchRow(tr(R.string.dedup_scan_cellular), dedup.cellular, changed = cellularChanged) { prefs.setDedupScanCellular(it) }
    LinkRow(tr(R.string.scans_dedup_see)) { nav.go(Routes.DEDUP) }
}

private fun overrideLabel(v: Boolean?): String = when (v) {
    null -> tr(R.string.dedup_inherit)
    true -> tr(R.string.dedup_on)
    false -> tr(R.string.dedup_off)
}

private fun scopeLabel(scope: DedupScope): String = when (scope) {
    DedupScope.SONGS -> tr(R.string.dedup_scope_songs)
    DedupScope.ALBUMS -> tr(R.string.dedup_scope_albums)
    DedupScope.PLAYLISTS -> tr(R.string.dedup_scope_playlists)
    DedupScope.LOCAL_FILES -> tr(R.string.dedup_scope_local_files)
    DedupScope.DOWNLOADS -> tr(R.string.dedup_scope_downloads)
}

/**
 * The root's line for Scans: whether the analysis runs by itself, and "Duplicates hidden" while they are. Only stored
 * settings (the root draws it without the scans' live state); each scan says how it's getting on on the page itself.
 */
fun scansValue(s: AppSettings, dark: Boolean): String = listOfNotNull(
    tr(if (s.behavior.analysis.background) R.string.scans_root_background else R.string.scans_root_by_hand),
    if (s.behavior.dedup.enabled) tr(R.string.scans_root_dedup) else null,
).joinToString(" · ")

/** The look settings "Reset this page" puts back: none (scans aren't part of a look; the page resets its rows itself). */
val scansLookKeys: List<String> = emptyList()

/**
 * Old group titles → this page's groups: Downloads & data's "Scans" group held Scan a set of songs (One after another now)
 * and, before that, "Music Videos" held Update music videos.
 */
val scansOldGroups: Map<String, String> by lazy {
    mapOf(
        tr(R.string.full_scan_group) to ScansGroups.everything,
        tr(R.string.music_videos) to ScansGroups.videos,
    )
}

/** The page's lines in Settings' search (each names the group it is drawn in). */
val scansIndex: List<SettingEntry> by lazy {
    val g = ScansGroups
    val analysis = tr(R.string.analysis_keywords)
    val dedupWords = tr(R.string.scans_dedup_keywords)
    listOf(
        SettingEntry(page, g.everything, tr(R.string.full_scan), tr(R.string.full_scan_keywords)),
        SettingEntry(page, g.everything, tr(R.string.keep_sets_scanned), tr(R.string.keep_sets_scanned_keywords)),
        // The sound analysis.
        SettingEntry(page, g.analysis, tr(R.string.analysis_background), analysis),
        SettingEntry(page, g.analysis, tr(R.string.analysis_charging), analysis),
        SettingEntry(page, g.analysis, tr(R.string.analysis_tagger), analysis),
        SettingEntry(page, g.analysis, tr(R.string.analysis_vocals_count), analysis),
        SettingEntry(page, g.analysis, tr(R.string.analysis_now), analysis),
        SettingEntry(page, g.analysis, tr(R.string.sleep_scores), analysis + " " + tr(R.string.sleep_score)),
        SettingEntry(page, g.analysis, tr(R.string.analysis_review_tags), analysis),
        // An action, not a stored setting (found by the scan's own name too). Drawn with Normalize off as well: it says so.
        SettingEntry(page, g.loudness, tr(R.string.measure_songs_now), tr(R.string.measure_now) + " " + tr(R.string.normalize_volume)),
        SettingEntry(page, g.lyrics, tr(R.string.get_missing_lyrics), tr(R.string.scans_lyrics_keywords)),
        SettingEntry(page, g.videos, tr(R.string.update_music_videos), tr(R.string.update_music_videos_keywords)),
        SettingEntry(page, g.videos, tr(R.string.download_video_songs), tr(R.string.download_video_songs_keywords)),
        SettingEntry(page, g.duplicates, tr(R.string.dedup_scan_now), dedupWords),
        SettingEntry(page, g.duplicates, tr(R.string.dedup_hide), dedupWords + " " + tr(R.string.dedup_global_default)),
        SettingEntry(page, g.duplicates, tr(R.string.scans_dedup_per_section), dedupWords + " " + tr(R.string.dedup_inherit)),
        SettingEntry(page, g.duplicates, tr(R.string.dedup_scan_cellular), dedupWords + " " + tr(R.string.cellular_mobile_data)),
        SettingEntry(page, g.duplicates, tr(R.string.scans_dedup_see), dedupWords),
    )
}
