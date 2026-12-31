package desktop.ui.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.ui.components.CoverArt

/** Tags for tests. */
object RelatedPlaylistsTags {
    const val DIALOG = "related_playlists_dialog"
    const val LOADING = "related_playlists_loading"
    const val EMPTY = "related_playlists_empty"
    const val ERROR = "related_playlists_error"
    fun row(id: String) = "related_playlist_$id"
}

/**
 * Playlists people made around [song] (the phone's RelatedPlaylistsSheet, for a window): the caller's [load] asks
 * YouTube Music for them (null: not available). A playlist clicked calls [onOpen] (the shell closes the player and
 * opens its page) and closes the dialog.
 */
@Composable
fun RelatedPlaylistsDialog(
    song: Song,
    load: (suspend (Song) -> List<PlaylistItem>)?,
    onDismiss: () -> Unit,
    onOpen: (PlaylistItem) -> Unit = {},
) {
    var items by remember(song.id) { mutableStateOf<List<PlaylistItem>?>(null) }
    var error by remember(song.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(song.id) {
        if (load == null) { error = tr(R.string.you_re_offline); return@LaunchedEffect }
        val result = runCatching { load(song) }
        result.onSuccess { items = it }
        result.onFailure { error = it.message?.takeIf { m -> m.isNotBlank() } ?: tr(R.string.you_re_offline) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(min = 420.dp, max = 560.dp).testTag(RelatedPlaylistsTags.DIALOG),
        title = {
            Column {
                Text(tr(R.string.playlists_with_this_song), style = MaterialTheme.typography.titleLarge)
                Text(
                    listOf(song.title, song.artistText).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            val list = items
            when {
                error != null -> Text(
                    error!!, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag(RelatedPlaylistsTags.ERROR).padding(vertical = 12.dp),
                )
                list == null -> Box(Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.testTag(RelatedPlaylistsTags.LOADING).width(24.dp), strokeWidth = 2.dp)
                }
                list.isEmpty() -> Text(
                    tr(R.string.no_playlists_found), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag(RelatedPlaylistsTags.EMPTY).padding(vertical = 12.dp),
                )
                else -> Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    list.forEach { p ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .clickable { onOpen(p); onDismiss() }
                                .padding(horizontal = 6.dp, vertical = 6.dp).testTag(RelatedPlaylistsTags.row(p.id)),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CoverArt(p.thumbnail, p.id, RoundedCornerShape(8.dp), Modifier.width(48.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(p.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (p.subtitle.isNotBlank()) Text(
                                    p.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr(R.string.close)) } },
    )
}
