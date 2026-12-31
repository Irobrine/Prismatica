package desktop.ui.offline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.trp
import desktop.offline.LocalOffline
import desktop.offline.Offline
import desktop.ui.components.PrimaryActionButton
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.SecondaryActionButton
import desktop.ui.components.SongActions
import desktop.ui.components.TrackRow
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

/** Tags for tests. */
object SavedWhilePlayingTags {
    const val SCREEN = "screen_saved_while_playing"
    const val TITLE = "saved_while_playing_title"
    const val BACK = "saved_while_playing_back"
    const val INFO_TOGGLE = "saved_while_playing_info_toggle"
    const val INFO_TEXT = "saved_while_playing_info"
    const val PLAY = "saved_while_playing_play"
    const val SHUFFLE = "saved_while_playing_shuffle"
    const val EMPTY = "saved_while_playing_empty"
    const val LOADING = "saved_while_playing_loading"
    const val LIST = "saved_while_playing_list"
    const val COUNT = "saved_while_playing_count"
    fun song(id: String) = "saved_while_playing_song_$id"
    fun remove(id: String) = "saved_while_playing_remove_$id"
}

/**
 * Library → Saved while playing (#159), desktop-native: the songs that reached this computer whole as they played
 * (Offline.savedWhilePlaying / SavedWhilePlaying.list), newest played first. Playing or shuffling uses the given list;
 * Remove lets go of the cache entry only (SavedWhilePlaying.remove → DownloadRepository's cache eviction) and never
 * deletes a downloaded file. Uses [LocalOffline] unless [offline] is passed.
 */
@Composable
fun SavedWhilePlayingScreen(
    offline: Offline? = LocalOffline.current,
    onPlaySongs: (List<Song>, Int) -> Unit = { _, _ -> },
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    onNavigate: (Route) -> Unit = {},
    onBack: (() -> Unit)? = null,
    songActions: SongActions = SongActions.None,
    modifier: Modifier = Modifier,
) {
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing
    val off = offline
    val cachedFlow: Flow<Set<String>> = off?.downloads?.cached ?: flowOf(emptySet())
    val cached by cachedFlow.collectAsState(initial = emptySet())
    var looks by remember { mutableIntStateOf(0) }
    val songs by produceState<List<Song>?>(if (off == null) emptyList() else null, off, cached, looks) {
        value = if (off == null) emptyList() else withContext(Dispatchers.IO) {
            runCatching { off.savedWhilePlaying() }.getOrNull() ?: emptyList()
        }
    }
    var info by remember { mutableStateOf(false) }

    Column(modifier.fillMaxSize().padding(horizontal = spacing.xl, vertical = spacing.md).testTag(SavedWhilePlayingTags.SCREEN)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val back = onBack
            if (back != null) IconButton(onClick = back, modifier = Modifier.testTag(SavedWhilePlayingTags.BACK)) {
                Icon(PrismIcons.ArrowBack, contentDescription = tr(R.string.back), tint = colors.material.onSurface)
            }
            Text(
                tr(R.string.saved_while_playing),
                style = MaterialTheme.typography.headlineSmall,
                color = colors.material.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).testTag(SavedWhilePlayingTags.TITLE),
            )
            IconButton(onClick = { info = !info }, modifier = Modifier.testTag(SavedWhilePlayingTags.INFO_TOGGLE)) {
                Icon(PrismIcons.Info, contentDescription = tr(R.string.saved_while_playing), tint = colors.material.onSurfaceVariant)
            }
        }
        val list = songs.orEmpty()
        if (songs != null && list.isNotEmpty()) Text(
            trp(R.plurals.n_songs, list.size, list.size),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.material.onSurfaceVariant,
            modifier = Modifier.testTag(SavedWhilePlayingTags.COUNT),
        )
        if (info) Text(
            tr(R.string.saved_while_playing_info),
            style = MaterialTheme.typography.bodySmall,
            color = colors.material.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 6.dp).testTag(SavedWhilePlayingTags.INFO_TEXT),
        )
        if (list.isNotEmpty()) {
            Spacer(Modifier.height(spacing.sm))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                PrimaryActionButton(
                    label = tr(R.string.widget_play),
                    icon = PrismIcons.Play,
                    onClick = { onPlaySongs(list, 0) },
                    tag = SavedWhilePlayingTags.PLAY,
                    outlined = PrismDesktopTheme.settings.shapes.playOutlined,
                )
                SecondaryActionButton(
                    label = tr(R.string.shuffle),
                    icon = PrismIcons.Shuffle,
                    onClick = { onShuffleSongs?.invoke(list) ?: onPlaySongs(list.shuffled(), 0) },
                    tag = SavedWhilePlayingTags.SHUFFLE,
                )
            }
        }
        Spacer(Modifier.height(spacing.sm))
        when {
            songs == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    tr(R.string.d_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.material.onSurfaceVariant,
                    modifier = Modifier.testTag(SavedWhilePlayingTags.LOADING),
                )
            }
            list.isEmpty() -> ScreenEmptyState(
                title = tr(R.string.saved_while_playing_none_title),
                subtitle = tr(R.string.saved_while_playing_none_body),
                tag = SavedWhilePlayingTags.EMPTY,
                modifier = Modifier.weight(1f),
            )
            else -> LazyColumn(
                Modifier.weight(1f).fillMaxWidth().testTag(SavedWhilePlayingTags.LIST),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(list, key = { _, s -> s.id }) { i, song ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TrackRow(
                            index = i,
                            song = song,
                            showIndex = false,
                            showCover = true,
                            listSize = list.size,
                            onClick = { onPlaySongs(list, i) },
                            onArtistClick = { ref -> ref.id?.takeIf { it.isNotBlank() }?.let { onNavigate(Route.Artist(it, ref.name)) } },
                            songActions = songActions,
                            modifier = Modifier.weight(1f).testTag(SavedWhilePlayingTags.song(song.id)),
                        )
                        IconButton(
                            onClick = {
                                if (off != null) off.removeSavedWhilePlaying(song.id) else offline?.downloads?.removeCached(song.id)
                                looks++
                            },
                            modifier = Modifier.testTag(SavedWhilePlayingTags.remove(song.id)),
                        ) {
                            Icon(PrismIcons.Delete, contentDescription = tr(R.string.remove), tint = colors.material.onSurfaceVariant)
                        }
                    }
                }
                item { Spacer(Modifier.height(spacing.lg)) }
            }
        }
    }
}
