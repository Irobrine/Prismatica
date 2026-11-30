package com.prism.music.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.prism.music.R
import com.prism.music.data.model.songCount
import com.prism.music.playback.FullScanService
import com.prism.music.tr
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What "Scan a set of songs" is doing, in words (its step and how far), or null while no scan is under way or stopped. */
private fun fullScanText(running: Boolean, now: com.prism.music.data.FullScan.State?): String? = when {
    now == null -> null
    running -> FullScanService.fullScanText(now)
    else -> tr(R.string.full_scan_stopped_at, now.index, now.count)
}

/** [FullScanRow]'s line, live, for a link to it from elsewhere (Downloads & data's link to Scans). */
@Composable
internal fun fullScanStatus(): String? {
    val scan = LocalContainer.current.fullScan
    val running by scan.running.collectAsState()
    val state by scan.state.collectAsState()
    return fullScanText(running, state)
}

/**
 * "Scan a set of songs" ([com.prism.music.data.FullScan]), with the design of "Measure songs now": a tap opens the sheet of
 * the four sets, each with how many songs it holds and the scans it would run; a pick starts the scan and the sheet goes.
 * While it runs the row says the step and how far that step is, and a tap stops it, keeping its place; the tap after
 * that carries on from the step it stopped on rather than opening the sheet again.
 */
@Composable
fun FullScanRow() {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scan = c.fullScan
    val running by scan.running.collectAsState()
    val state by scan.state.collectAsState()
    val title = tr(R.string.full_scan)
    var open by rememberSaveable(title, "full-scan") { mutableStateOf(false) }
    // How many songs each set holds, and how many of them a scan would still work on: empty until counted.
    var sizes by remember(title) { mutableStateOf<Map<MeasureScope, Int>>(emptyMap()) }
    var left by remember(title) { mutableStateOf<Map<MeasureScope, Int>>(emptyMap()) }
    val marked by c.keptScans.marked.collectAsState()
    val keepOn = LocalAppSettings.current.behavior.keepSetsScanned

    val now = state
    LinkRow(
        title,
        value = fullScanText(running, now),
        info = tr(R.string.full_scan_info), action = true,
    ) {
        when {
            running -> scan.stop()
            now != null -> {
                scan.resume()
                FullScanService.start(context)
            }
            else -> open = true
        }
    }
    if (open) {
        LaunchedEffect(open) {
            sizes = emptyMap()
            left = emptyMap()
            // The sets Prism has to hand first, so the sheet fills as it opens; the Library's needs the database read.
            val sets = MeasureScope.entries.filter { it != MeasureScope.LIBRARY } + MeasureScope.LIBRARY
            // Each set's songs as counted: what a set with nothing left is marked as scanned with (Keep sets scanned).
            val counted = HashMap<MeasureScope, List<String>>()
            for (set in sets) {
                val ids = withContext(Dispatchers.IO) { runCatching { set.ids(c).distinct() }.getOrNull() } ?: continue
                counted[set] = ids
                sizes = sizes + (set to ids.size)
            }
            // What's left takes longer (each song's lyrics are looked at): said once it's known, set by set, each song's
            // lyrics looked at once for all four (the sets overlap).
            val lyricsDue = java.util.concurrent.ConcurrentHashMap<com.prism.music.data.model.Song, Boolean>()
            for (set in sets) {
                val n = withContext(Dispatchers.IO) { runCatching { scan.left(set, lyricsDue) }.getOrNull() } ?: continue
                left = left + (set to n)
                // "Nothing left to scan": the set is scanned through, with the switch on or not (turned on later, it
                // knows). An empty set isn't: there's nothing it was scanned with. Nor one counted offline, where no
                // song's lyrics are counted as left.
                val ids = counted[set]
                if (n == 0 && !ids.isNullOrEmpty() && c.network.isOnline()) c.keptScans.mark(set, ids)
            }
        }
        // The steps each set would run with the settings as they are now.
        val steps by androidx.compose.runtime.produceState(emptyMap<MeasureScope, String>()) {
            value = withContext(Dispatchers.IO) {
                MeasureScope.entries.associateWith { set -> scan.stepsFor(set).joinToString(" → ") { it.title } }
            }
        }
        RowsSheet(title, { open = false }, info = tr(R.string.full_scan_info)) {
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
                    enabled = count != 0,
                    action = true,
                ) {
                    open = false
                    scan.start(set)
                    FullScanService.start(context)
                }
            }
        }
    }
}
