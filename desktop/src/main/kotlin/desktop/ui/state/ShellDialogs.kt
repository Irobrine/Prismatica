package desktop.ui.state

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.theme.PrismIcons

/**
 * Shell dialog for adding several songs at once to a playlist (Cloud selection / Downloads / collection pages).
 * Mirrors the single-song AddToPlaylistDialog; new playlist creation is offered through [onNewPlaylist].
 */
@Composable
fun MultiAddToPlaylistDialog(
    songs: List<Song>,
    playlists: List<PlaylistItem>,
    onSelectPlaylist: (PlaylistItem) -> Unit,
    onNewPlaylist: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val editable = remember(playlists) { playlists.filter { it.id != "LM" && !it.isMix } }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_add_songs_to_playlist"),
        title = { Text(tr(R.string.add_to_playlist), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = songs.firstOrNull()?.title.orEmpty() + if (songs.size > 1) " +${songs.size - 1}" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.material.onSurfaceVariant,
                    maxLines = 1,
                )
                Spacer(Modifier.height(6.dp))
                if (onNewPlaylist != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(shapes.rounded(10.dp))
                            .clickable(onClick = onNewPlaylist)
                            .padding(horizontal = 10.dp, vertical = 10.dp)
                            .testTag("dialog_add_new_playlist"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(PrismIcons.Plus, null, tint = colors.material.primary)
                        Text(tr(R.string.new_playlist), style = MaterialTheme.typography.titleSmall, color = colors.material.primary)
                    }
                }
                if (editable.isEmpty()) {
                    Text(
                        tr(R.string.d_playlist_no_playlists_yet),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.material.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                } else {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    editable.forEach { playlist ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clip(shapes.rounded(10.dp))
                                .clickable { onSelectPlaylist(playlist) }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                                .testTag("dialog_playlist_${playlist.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(playlist.title, style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurface, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            Text(
                tr(R.string.cancel),
                style = MaterialTheme.typography.labelLarge,
                color = colors.material.primary,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onDismiss).padding(10.dp),
            )
        },
    )
}
