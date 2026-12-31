package desktop.scan.dedup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.prism.music.R
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupSettingsLogic
import com.prism.music.tr
import com.prism.music.ui.screens.settings.ChoiceRow
import com.prism.music.ui.screens.settings.LinkRow
import com.prism.music.ui.screens.settings.RowsSheet
import com.prism.music.ui.screens.settings.SwitchRow
import desktop.ui.library.DedupManagerDialog
import desktop.ui.settings.Group
import desktop.ui.settings.PageContext
import desktop.ui.settings.StateLine

/**
 * Settings → Scans → Duplicate songs, the phone's ScansDuplicates group on the desktop: the manual scan row with live
 * state (start from the link, a second tap stops it), Hide duplicates, each section's own override (inherit/on/off,
 * whose choices are stored in the shared `dedup_overrides` string), and the link to the duplicate-songs manager.
 * Mobile data is intentionally omitted: a computer is never metered.
 *
 * The manager is provided by Main through [LocalDedup]. When it is absent (tests, or a run without one) the group says
 * so instead of drawing a dead scan link; the stored switches still work and travel in settings/backups.
 */
@Composable
fun DedupScansGroup(ctx: PageContext) {
    val prefs = ctx.prefs
    val dedup = ctx.s.behavior.dedup
    val defaults = ctx.d.behavior.dedup
    val overrides = DedupSettingsLogic.parse(dedup.overrides)
    val controller = LocalDedup.current
    var openSection by remember { mutableStateOf(false) }
    var showManager by remember { mutableStateOf(false) }

    Group(tr(R.string.dedup_settings)) {
        if (controller == null) {
            StateLine(tr(R.string.d_dedup_unavailable))
        } else {
            val running by controller.running.collectAsState()
            val progress by controller.progress.collectAsState()
            val outdated by controller.indexOutdated.collectAsState()
            val failed by controller.failedCount.collectAsState()
            LinkRow(
                tr(R.string.dedup_scan_now),
                value = when {
                    running -> progress?.let { tr(R.string.dedup_scan_progress, it.first, it.second) } ?: tr(R.string.dedup_scan_running)
                    outdated -> tr(R.string.dedup_index_outdated)
                    else -> null
                },
                info = tr(R.string.d_dedup_scan_info), action = true,
            ) {
                if (running) controller.stop()
                else controller.start()
            }
            if (failed > 0 && !running) StateLine(tr(R.string.d_dedup_failed_files, failed))
        }
        SwitchRow(
            tr(R.string.dedup_hide), dedup.enabled,
            info = tr(R.string.scans_dedup_hide_info),
            changed = dedup.enabled != defaults.enabled,
        ) { prefs.setDedupEnabled(it) }
        val perSection = tr(R.string.scans_dedup_per_section)
        LinkRow(
            perSection,
            value = perSectionText(overrides.size),
            info = tr(R.string.scans_dedup_per_section_info),
            changed = dedup.overrides != defaults.overrides,
        ) { openSection = true }
        if (openSection) RowsSheet(perSection, { openSection = false }) {
            // Each section: follow Hide duplicates (no stored choice), or hide or show here whatever it says.
            val choices = listOf<Boolean?>(null, true, false)
            DedupScope.entries.forEach { scope ->
                ChoiceRow(
                    scopeLabel(scope), choices, DedupSettingsLogic.override(scope, overrides), ::overrideLabel,
                ) { prefs.setDedupOverride(scope, it) }
            }
        }
        if (controller != null) {
            LinkRow(tr(R.string.scans_dedup_see)) { showManager = true }
        }
    }

    if (controller != null && showManager) {
        DedupManagerDialog(controller, onDismiss = { showManager = false })
    }
}

/** "N of 5 sections set on their own", or that every section follows Hide duplicates. */
private fun perSectionText(own: Int): String =
    if (own == 0) tr(R.string.scans_dedup_per_section_none)
    else tr(R.string.scans_dedup_per_section_some, own, DedupScope.entries.size)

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
