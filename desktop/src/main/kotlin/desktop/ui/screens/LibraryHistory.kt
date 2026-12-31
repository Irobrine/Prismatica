package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import desktop.data.HistoryData
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.delay

/** The undo bar's tag, as on the phone (LibraryScreen.kt: HISTORY_UNDO_TAG). */
const val HISTORY_UNDO_TAG = "library.history.undo"

/** How long "Removed from history · Undo" stays before it goes (5 seconds, as on the phone). */
const val HISTORY_UNDO_MS = 5_000L

/** How many more plays "Show more" loads each time (300, as on the phone). */
const val HISTORY_PAGE_SIZE = 300

/** A day's heading in Library → History (Today, Yesterday, the weekday, then the date). */
@Composable
fun HistoryHeading(title: String, modifier: Modifier = Modifier) {
    val colors = PrismDesktopTheme.colors
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Medium,
        color = colors.material.onSurface,
        modifier = modifier.padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
    )
}

/**
 * "Removed from history" with Undo (#469, the phone's HistoryUndoBar): shown for five seconds ([HISTORY_UNDO_MS]); Undo
 * puts the same plays back. The last removed plays stay in the bar while it fades out after Undo.
 */
@Composable
fun HistoryUndoBar(
    removed: HistoryData.Removed?,
    modifier: Modifier = Modifier,
    onGone: () -> Unit,
    onUndo: (HistoryData.Removed) -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    var kept by remember { mutableStateOf<HistoryData.Removed?>(null) }
    if (removed != null) kept = removed
    LaunchedEffect(removed) {
        if (removed != null) {
            delay(HISTORY_UNDO_MS)
            onGone()
        }
    }
    if (removed == null) return
    val shown = kept ?: removed
    Box(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(PrismDesktopTheme.shapes.rounded(12.dp))
            .background(colors.hintPillBg)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag(HISTORY_UNDO_TAG),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                tr(R.string.removed_from_history),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.hintPillText,
            )
            TextButton(onClick = { onUndo(shown) }, modifier = Modifier.testTag("library_history_undo")) {
                Text(tr(R.string.undo), color = colors.material.primary, fontWeight = FontWeight.Medium)
            }
        }
    }
}
