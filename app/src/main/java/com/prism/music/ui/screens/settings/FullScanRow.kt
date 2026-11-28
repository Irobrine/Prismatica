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
import com.prism.music.ui.theme.LocalContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * "Scan everything" ([com.prism.music.data.FullScan]), with the design of "Measure songs now": a tap opens the sheet of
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
    // How many songs each set holds: empty until the sheet has counted them.
    var sizes by remember(title) { mutableStateOf<Map<MeasureScope, Int>>(emptyMap()) }

    val now = state
    LinkRow(
        title,
        value = when {
            now == null -> null
            running -> FullScanService.fullScanText(now)
            else -> tr(R.string.full_scan_stopped_at, now.index, now.count)
        },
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
            // The sets Prism has to hand first, so the sheet fills as it opens; the Library's needs the database read.
            val sets = MeasureScope.entries.filter { it != MeasureScope.LIBRARY } + MeasureScope.LIBRARY
            for (set in sets) {
                val n = runCatching { set.ids(c).distinct().size }.getOrNull() ?: continue
                sizes = sizes + (set to n)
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
                LinkRow(
                    set.title,
                    value = count?.let { songCount(it) },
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
