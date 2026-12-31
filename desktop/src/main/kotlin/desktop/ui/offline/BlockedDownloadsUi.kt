package desktop.ui.offline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.theme.PrismIcons
import desktop.offline.DesktopDownloads
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Songs blocked from downloads (#221), each with Unblock and retry, and Unblock all (the phone's BlockedDownloadsSheet).
 * Songs whose details can't be found still show by id.
 */
@Composable
fun BlockedDownloadsDialog(downloads: DesktopDownloads, onDismiss: () -> Unit) {
    val colors = PrismDesktopTheme.colors
    val skipped by downloads.skips.collectAsState()
    val ids = remember(skipped) { skipped.toList() }
    val songs by produceState<Map<String, Song>>(emptyMap(), ids, downloads) {
        value = withContext(Dispatchers.IO) {
            ids.mapNotNull { id -> downloads.lookupSong(id)?.let { id to it } }.toMap()
        }
    }
    val rows = remember(ids, songs) {
        ids.map { it to songs[it] }.sortedWith(
            compareBy<Pair<String, Song?>> { it.second == null }.thenBy { it.second?.title?.lowercase() ?: it.first },
        )
    }
    if (ids.isEmpty()) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_blocked_downloads"),
        title = { Text(trp(R.plurals.n_downloads_blocked, ids.size)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr(R.string.blocked_from_downloads_subtitle), style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(
                        onClick = { downloads.unblockAndRetry(ids, songs); onDismiss() },
                        modifier = Modifier.testTag("blocked_unblock_all"),
                    ) { Text(tr(R.string.unblock_all)) }
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                    items(rows, key = { it.first }) { (id, song) ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("blocked_song_$id"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    song?.title ?: tr(R.string.unknown_song),
                                    style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurface,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                if (song != null) Text(
                                    song.artists.joinToString(", ") { it.name },
                                    style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            IconButton(
                                onClick = { downloads.unblockAndRetry(listOf(id), songs) },
                                modifier = Modifier.testTag("blocked_unblock_$id"),
                            ) { Icon(PrismIcons.Refresh, tr(R.string.unblock_and_retry), tint = colors.material.onSurfaceVariant) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr(R.string.close)) } },
    )
}
