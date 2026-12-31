package desktop.ui.offline

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.PlaylistItem
import com.prism.music.download.PlaylistDownloads
import com.prism.music.tr
import com.prism.music.ui.components.PrismSheet
import com.prism.music.ui.components.PrismSwitch
import com.prism.music.ui.components.SearchField
import desktop.offline.Offline
import desktop.ui.components.CoverArt
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.flowOf

/**
 * Which playlists stay downloaded as they grow (the phone's DdKeptPlaylistsSheet, #298): Prism's own playlists, the
 * saved ones, and the signed-in account's lists; searchable when there are many. Toggling calls [onToggle] so the
 * caller can go through Offline.keepPlaylist (which clears deleted records and syncs the list now).
 */
@Composable
fun KeptPlaylistsSheet(
    offline: Offline?,
    accountPlaylists: suspend () -> List<PlaylistItem>,
    kept: Set<String>,
    onToggle: (PlaylistItem, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val own = offline?.ownLibrary
    val prismLists by (own?.lists ?: flowOf(emptyList<com.prism.music.data.PrismList>())).collectAsState(emptyList())
    val savedLists by (own?.playlists?.playlists ?: flowOf(emptyList<com.prism.music.data.SavedPlaylist>())).collectAsState(emptyList())
    val account by produceState<List<PlaylistItem>?>(null) {
        value = runCatching { accountPlaylists() }.getOrNull() ?: emptyList()
    }
    val mine = remember(prismLists, savedLists, account) {
        (prismLists.map { it.item() } + savedLists.map { it.item() } + account.orEmpty())
            .filter { PlaylistDownloads.canKeep(it.id) && !it.isMix }
            .distinctBy { PlaylistDownloads.keepKey(it.id) }
    }
    var query by remember { mutableStateOf("") }
    val shown = remember(mine, query) {
        if (query.isBlank()) mine else mine.filter { it.title.contains(query.trim(), ignoreCase = true) }
    }
    PrismSheet(onDismiss) { _ ->
        Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp)) {
            Text(
                text = tr(R.string.keep_playlists_downloaded),
                style = MaterialTheme.typography.titleLarge,
                color = colors.material.onSurface,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            if (mine.size > 8) SearchField(
                query = query,
                hint = tr(R.string.find_a_playlist),
                onChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("kept_playlists_search"),
            )
            when {
                account == null -> Text(
                    text = tr(R.string.d_loading),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.material.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp).testTag("kept_playlists_loading"),
                )
                mine.isEmpty() -> Text(
                    text = tr(R.string.no_playlists_yet),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.material.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp).testTag("kept_playlists_empty"),
                )
                shown.isEmpty() -> Text(
                    text = tr(R.string.nothing_found),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.material.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp),
                )
                else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp).padding(top = 4.dp)) {
                    items(shown, key = { it.id }) { p ->
                        val on = PlaylistDownloads.keepKey(p.id) in kept
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { onToggle(p, !on) }
                                .padding(horizontal = 20.dp, vertical = 6.dp)
                                .testTag("kept_playlist_${p.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CoverArt(
                                thumbnail = p.thumbnail,
                                seedKey = p.id.ifBlank { p.title },
                                shape = PrismDesktopTheme.shapes.smallArt,
                                modifier = Modifier.size(46.dp),
                                contentDescription = p.title,
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = p.title,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = colors.material.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (p.subtitle.isNotBlank()) Text(
                                    text = p.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.material.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(4.dp))
                            PrismSwitch(on, { onToggle(p, it) }, Modifier.testTag("kept_playlist_toggle_${p.id}"))
                        }
                    }
                }
            }
        }
    }
}
