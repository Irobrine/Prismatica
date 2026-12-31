package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.PrismLibrary
import com.prism.music.data.PlaylistFolder
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.trp
import desktop.library.OwnLibrary
import desktop.ui.components.CoverArt
import desktop.ui.components.PrimaryActionButton
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.SecondaryActionButton
import desktop.ui.components.SongActions
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.theme.PrismIcons
import com.prism.music.ui.theme.PrismIcons as PhoneIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * All songs of a folder's playlists in folder order, each song once (I170, #713, the phone's loadFolderSongs).
 * [loadSongs] resolves each playlist id's songs; off the main thread (saved pages may be read from disk), and no
 * more than one playlist's queue takes ([max], 2000 as on the phone).
 */
suspend fun loadFolderSongs(
    playlists: List<BrowseItem>,
    max: Int = 2000,
    loadSongs: suspend (String) -> List<Song>?,
): List<Song> = withContext(Dispatchers.IO) {
    val seen = HashSet<String>()
    val out = ArrayList<Song>()
    for (p in playlists) {
        if (out.size >= max) break
        for (s in loadSongs(p.id).orEmpty()) {
            if (out.size >= max) break
            if (seen.add(s.id)) out += s
        }
    }
    out
}

/**
 * A folder of playlists in Library (1.7.6): its playlists as rows; play, shuffle, queue, rename or take apart. The
 * file-backed actions go through [ownLibrary] when given, else the optional callbacks (which the Library passes in).
 */
@Composable
fun FolderScreen(
    id: String,
    folders: List<PlaylistFolder>,
    playlists: List<BrowseItem>,
    onBack: () -> Unit = {},
    onOpenPlaylist: (BrowseItem) -> Unit = {},
    onPlaySongs: (List<Song>, Int) -> Unit = { _, _ -> },
    onPlayTapped: ((List<Song>, Int) -> Unit)? = null,
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    onAddToQueue: ((List<Song>) -> Unit)? = null,
    ownLibrary: OwnLibrary? = null,
    loadSongs: (suspend (String) -> List<Song>?)? = null,
    onRenameFolder: ((String, String) -> Unit)? = null,
    onDeleteFolder: ((String) -> Unit)? = null,
    onMoveOut: ((String) -> Unit)? = null,
    songActions: SongActions = SongActions.None,
    modifier: Modifier = Modifier,
) {
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing
    val scope = rememberCoroutineScope()
    val folder = folders.firstOrNull { it.id == id }
    val inside = remember(folder, playlists) {
        folder?.playlists?.mapNotNull { pid -> playlists.firstOrNull { PrismLibrary.samePlaylist(it.id, pid) } }.orEmpty()
    }
    var renaming by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val loader: suspend (String) -> List<Song>? = loadSongs ?: { pid -> ownLibrary?.songsOf(pid) }

    if (folder == null) {
        Column(modifier.fillMaxSize().padding(horizontal = spacing.xl, vertical = spacing.md).testTag("screen_folder")) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("folder_back")) {
                    Icon(PhoneIcons.ArrowBack, null, tint = colors.material.onSurface)
                }
                Text(tr(R.string.folder), style = MaterialTheme.typography.titleLarge, color = colors.material.onSurface)
            }
            ScreenEmptyState(
                title = tr(R.string.this_folder_is_gone),
                subtitle = tr(R.string.its_playlists_are_back_in_library),
                tag = "folder_gone",
                modifier = Modifier.weight(1f),
            )
        }
        return
    }

    fun runFolder(action: (List<Song>) -> Unit) {
        if (loading || inside.isEmpty()) return
        loading = true
        notice = null
        scope.launch {
            try {
                val songs = runCatching { loadFolderSongs(inside, loadSongs = loader) }.getOrDefault(emptyList())
                if (songs.isEmpty()) notice = tr(R.string.nothing_to_play_in, folder.name)
                else action(songs)
            } finally {
                loading = false
            }
        }
    }

    Column(modifier.fillMaxSize().padding(horizontal = spacing.xl, vertical = spacing.md).testTag("screen_folder")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("folder_back")) {
                Icon(PhoneIcons.ArrowBack, null, tint = colors.material.onSurface)
            }
            Column(Modifier.weight(1f)) {
                Text(folder.name, style = MaterialTheme.typography.headlineSmall, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(trp(R.plurals.n_playlists, inside.size), style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { renaming = true }, modifier = Modifier.testTag("folder_rename")) {
                    Icon(PhoneIcons.named("Edit"), tr(R.string.rename_folder), tint = colors.material.onSurfaceVariant)
                }
                IconButton(
                    onClick = {
                        onDeleteFolder?.invoke(id) ?: ownLibrary?.playlists?.deleteFolder(id)
                        onBack()
                    },
                    modifier = Modifier.testTag("folder_delete"),
                ) {
                    Icon(PhoneIcons.named("Delete"), tr(R.string.take_the_folder_apart), tint = colors.material.onSurfaceVariant)
                }
                if (inside.isNotEmpty()) IconButton(onClick = { menuOpen = true }, modifier = Modifier.testTag("folderMore")) {
                    Icon(PrismIcons.MoreVert, tr(R.string.more), tint = colors.material.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(spacing.sm))
        if (inside.isEmpty()) {
            ScreenEmptyState(
                title = tr(R.string.nothing_in_here_yet),
                subtitle = tr(R.string.hold_a_playlist_in_library_playlists),
                tag = "folder_empty",
                modifier = Modifier.weight(1f),
            )
        } else {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PrimaryActionButton(
                    label = tr(R.string.widget_play),
                    icon = PrismIcons.Play,
                    onClick = { runFolder { songs -> onPlaySongs(songs, 0) } },
                    tag = "folderPlay",
                    enabled = !loading,
                    outlined = PrismDesktopTheme.settings.shapes.playOutlined,
                )
                SecondaryActionButton(
                    label = tr(R.string.shuffle),
                    icon = PrismIcons.Shuffle,
                    onClick = { runFolder { songs -> onShuffleSongs?.invoke(songs) ?: onPlaySongs(songs.shuffled(), 0) } },
                    tag = "folderShuffle",
                    enabled = !loading,
                )
                if (loading) CircularProgressIndicator(Modifier.size(20.dp).testTag("folder_loading"), strokeWidth = 2.dp, color = colors.material.primary)
                notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.material.error, modifier = Modifier.testTag("folder_notice")) }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("folder_playlists"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                itemsIndexed(inside, key = { _, p -> p.id }) { i, p ->
                    Row(
                        Modifier.fillMaxWidth().clip(PrismDesktopTheme.shapes.rounded(12.dp))
                            .clickable { onOpenPlaylist(p) }.padding(horizontal = 6.dp, vertical = 4.dp)
                            .testTag("folder_playlist_${p.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CoverArt(p.thumbnail, p.id.ifBlank { p.title }, shape = PrismDesktopTheme.shapes.smallArt, modifier = Modifier.size(48.dp), contentDescription = p.title)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(p.title, style = MaterialTheme.typography.titleSmall, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (PrismDesktopTheme.settings.library.subtitles && p.subtitle.isNotBlank()) Text(
                                p.subtitle, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = { onMoveOut?.invoke(p.id) ?: ownLibrary?.playlists?.moveToFolder(p.id, null) },
                            modifier = Modifier.testTag("folder_take_out_${p.id}"),
                        ) {
                            Icon(PhoneIcons.named("Remove"), tr(R.string.take_out_of, folder.name), tint = colors.material.onSurfaceVariant)
                        }
                    }
                }
                item { Spacer(Modifier.height(spacing.lg)) }
            }
        }
    }

    if (renaming) FolderNameDialog(tr(R.string.rename_folder), folder.name, { renaming = false }) { name ->
        onRenameFolder?.invoke(id, name) ?: ownLibrary?.playlists?.renameFolder(id, name)
        renaming = false
    }
    if (menuOpen) AlertDialog(
        onDismissRequest = { menuOpen = false },
        modifier = Modifier.testTag("folder_more_dialog"),
        title = { Text(folder.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                LibraryDialogAction(tr(R.string.add_folder_to_queue), "folder_action_queue", {
                    menuOpen = false
                    onAddToQueue?.let { queue -> runFolder { queue(it) } }
                }, PhoneIcons.named("QueueMusic"))
                LibraryDialogAction(tr(R.string.rename_folder), "folder_action_rename", { menuOpen = false; renaming = true }, PhoneIcons.named("Edit"))
                LibraryDialogAction(tr(R.string.take_the_folder_apart), "folder_action_delete", {
                    menuOpen = false
                    onDeleteFolder?.invoke(id) ?: ownLibrary?.playlists?.deleteFolder(id)
                    onBack()
                }, PhoneIcons.named("Delete"), danger = true)
            }
        },
        confirmButton = { TextButton(onClick = { menuOpen = false }) { Text(tr(R.string.cancel)) } },
    )
}

/**
 * A folder as a tile on Library's Playlists tab: its first playlist's cover (or a folder mark), its name and how many
 * playlists are in it, and a menu button for the folder's actions. The whole tile opens the folder.
 */
@Composable
fun FolderTile(
    folder: PlaylistFolder,
    first: BrowseItem?,
    asList: Boolean,
    onOpen: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val count = trp(R.plurals.folder_n_playlists, folder.playlists.size)
    if (asList) {
        Row(
            modifier = modifier.fillMaxWidth().clip(shapes.rounded(12.dp)).clickable(onClick = onOpen)
                .padding(horizontal = 6.dp, vertical = 4.dp).testTag("folder:${folder.id}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FolderCover(first, Modifier.size(52.dp), shapes.smallArt)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(folder.name, style = MaterialTheme.typography.titleSmall, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (PrismDesktopTheme.settings.library.subtitles) Text(count, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = onMenu, modifier = Modifier.testTag("folder_menu_${folder.id}")) {
                Icon(PrismIcons.MoreVert, tr(R.string.more), tint = colors.material.onSurfaceVariant, modifier = Modifier.size(18.dp))
            }
        }
        return
    }
    Column(modifier.fillMaxWidth().testTag("folder:${folder.id}")) {
        Box {
            Column(Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
                FolderCover(first, Modifier.fillMaxWidth().aspectRatio(1f), shapes.tile)
                Spacer(Modifier.height(8.dp))
                Text(folder.name, style = MaterialTheme.typography.titleSmall, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (PrismDesktopTheme.settings.library.subtitles) Text(count, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = onMenu, modifier = Modifier.align(Alignment.TopEnd).testTag("folder_menu_${folder.id}")) {
                Icon(PrismIcons.MoreVert, tr(R.string.more), tint = colors.material.onSurface, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun FolderCover(first: BrowseItem?, modifier: Modifier, shape: androidx.compose.ui.graphics.Shape) {
    val colors = PrismDesktopTheme.colors
    if (first != null) {
        CoverArt(first.thumbnail, first.id.ifBlank { first.title }, shape = shape, modifier = modifier, contentDescription = first.title)
    } else {
        Box(modifier.clip(shape).background(colors.tileSurface), contentAlignment = Alignment.Center) {
            Icon(PhoneIcons.named("Folder"), null, Modifier.size(34.dp), tint = colors.material.primary)
        }
    }
}
