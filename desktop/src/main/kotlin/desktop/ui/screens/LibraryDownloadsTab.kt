package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.songCount
import com.prism.music.tr
import com.prism.music.trp
import desktop.offline.DownloadInfo
import desktop.offline.DownloadState
import desktop.offline.LocalOffline
import desktop.offline.Offline
import desktop.ui.theme.PrismDesktopTheme
import java.util.Locale

/** Counts under the Downloads tab's card. */
data class DownloadCounts(
    val completed: Int = 0,
    val bytes: Long = 0,
    val active: Int = 0,
    val running: Int = 0,
    val failed: Int = 0,
    val waiting: Int = 0,
)

/** The downloads a summary shows: done ones counted, the rest active ([failed] and [waiting] marked). */
fun downloadCounts(all: Collection<DownloadInfo>, waitingForNetwork: Boolean = false): DownloadCounts {
    val done = all.filter { it.state == DownloadState.DONE }
    val active = all.filter { it.state != DownloadState.DONE }
    val queued = active.count { it.state == DownloadState.QUEUED }
    val downloading = active.count { it.state == DownloadState.DOWNLOADING }
    // Only what's actually moving: ones waiting for a network, paused or failed count under the card.
    val running = downloading + if (waitingForNetwork) 0 else queued
    return DownloadCounts(
        completed = done.size,
        bytes = done.sumOf { it.bytes },
        active = active.size,
        running = running,
        failed = active.count { it.state == DownloadState.FAILED },
        waiting = if (waitingForNetwork) queued else 0,
    )
}

/**
 * The rows under the Downloads card: the ones moving first, and no more than a screenful (the phone's shownQueue; the
 * page has them all).
 */
fun shownQueue(active: List<DownloadInfo>): List<DownloadInfo> =
    active.sortedByDescending { it.state == DownloadState.DOWNLOADING }.take(20)

/**
 * Library → Downloads (the phone's DownloadsSummary): a card with the offline songs' count, space used, what is in
 * progress and what failed or waits, opening Downloads; and the first rows of what is still active (top 20).
 */
@Composable
fun LibraryDownloadsTab(
    offline: Offline? = LocalOffline.current,
    onOpenDownloads: () -> Unit = {},
    modifier: Modifier = Modifier,
    waitingForNetwork: Boolean = false,
    /** Direct rows for tests (and callers that already collect them); null reads [offline]'s downloads. */
    downloads: Map<String, DownloadInfo>? = null,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val fallback = remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, DownloadInfo>()) }
    val live by (offline?.downloads?.downloads ?: fallback).collectAsState()
    val dls = downloads ?: live
    val all = remember(dls) { dls.values.toList() }
    val counts = remember(all, waitingForNetwork) { downloadCounts(all, waitingForNetwork) }
    val active = remember(all) { all.filter { it.state != DownloadState.DONE } }
    val rows = remember(active) { shownQueue(active) }
    val mb = counts.bytes / 1_048_576.0
    val used = runCatching { java.lang.String.format(Locale.getDefault(), tr(R.string.t_1f_mb_used), mb) }.getOrDefault("%.1f MB used".format(Locale.getDefault(), mb))
    val progress = if (counts.running > 0) runCatching { java.lang.String.format(Locale.getDefault(), tr(R.string.in_progress), counts.running) }.getOrDefault(" · ${counts.running} in progress") else ""
    val activeText = runCatching { java.lang.String.format(Locale.getDefault(), tr(R.string.in_progress), counts.active).trim().trim('·').trim() }.getOrDefault("${counts.active} in progress")

    Column(modifier.fillMaxWidth().testTag("library_downloads_tab")) {
        Box(
            Modifier.fillMaxWidth().clip(shapes.card).background(colors.tileSurface)
                .border(1.dp, colors.chipBorder, shapes.card)
                .clickable(onClick = onOpenDownloads)
                .padding(20.dp).testTag("library_downloads_summary"),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr(R.string.offline, songCount(counts.completed)), style = MaterialTheme.typography.titleLarge, color = colors.material.onSurface)
                Text(used + progress, style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurfaceVariant)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SummaryStat("library_downloads_completed", "${tr(R.string.downloaded)} ${counts.completed}")
                    SummaryStat("library_downloads_active", activeText)
                    SummaryStat("library_downloads_failed", trp(R.plurals.n_downloads_failed, counts.failed))
                    SummaryStat("library_downloads_waiting", "${tr(R.string.queued)} ${counts.waiting}")
                }
                Text(
                    tr(R.string.open_downloads),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.material.primary,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 4.dp).clickable(onClick = onOpenDownloads).testTag("library_downloads_open"),
                )
            }
        }
        if (rows.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            rows.forEach { d ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("library_downloads_row_${d.song.id}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        d.song.title,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.material.onSurface,
                    )
                    Text(
                        when (d.state) {
                            DownloadState.DOWNLOADING -> "${d.percent.toInt().coerceIn(0, 100)}%"
                            DownloadState.QUEUED -> tr(R.string.queued)
                            DownloadState.FAILED -> d.failure ?: tr(R.string.download_failed)
                            DownloadState.DONE -> ""
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (d.state == DownloadState.FAILED) colors.material.error else colors.material.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SummaryStat(tag: String, text: String) {
    val colors = PrismDesktopTheme.colors
    Box(
        Modifier.clip(PrismDesktopTheme.shapes.pill).background(colors.material.surfaceContainerHigh).padding(horizontal = 10.dp, vertical = 4.dp).testTag(tag),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = colors.material.onSurfaceVariant, maxLines = 1)
    }
}
