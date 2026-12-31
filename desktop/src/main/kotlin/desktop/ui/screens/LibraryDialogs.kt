package desktop.ui.screens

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.PrismLibrary
import com.prism.music.data.PlaylistFolder
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.PlaylistItem
import com.prism.music.tr
import com.prism.music.trp
import desktop.data.SongsFrom
import desktop.ui.components.FilterPill
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.theme.PrismIcons
import com.prism.music.ui.theme.PrismIcons as PhoneIcons

/** A playlist id in a pasted YouTube or YouTube Music link ("â€¦?list=PLâ€¦"), or null. */
fun playlistIdIn(text: String): String? =
    Regex("""https?://\S*(?:youtube\.com|youtu\.be)\S*[?&]list=([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)

/** Library â†’ Playlists â†’ Open a link (H7): paste a playlist's link, and it opens (to play, keep or copy). */
@Composable
fun OpenPlaylistLinkDialog(onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    val clipboardText = remember {
        runCatching {
            java.awt.Toolkit.getDefaultToolkit().systemClipboard
                .getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
        }.getOrNull()
    }
    var text by remember { mutableStateOf(clipboardText?.takeIf { playlistIdIn(it) != null } ?: "") }
    val id = playlistIdIn(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_playlist_link"),
        title = { Text(tr(R.string.open_a_playlist_link)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth().testTag("playlist_link_input"),
                    singleLine = true,
                    isError = text.isNotBlank() && id == null,
                    placeholder = { Text(tr(R.string.youtube_com_playlist_list)) },
                )
                if (text.isNotBlank() && id == null) Text(
                    tr(R.string.that_isn_t_a_playlist_s),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("playlist_link_error"),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { id?.let(onOpen) }, enabled = id != null, modifier = Modifier.testTag("playlist_link_open")) {
                Text(tr(R.string.open))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("playlist_link_cancel")) { Text(tr(R.string.cancel)) }
        },
    )
}

/** Songs' picker summary: "Liked songs", "Liked songs + Downloads + 2 playlists", "3 playlists", or "None chosen". */
fun songsFromLabel(from: SongsFrom): String = listOfNotNull(
    tr(R.string.liked_songs).takeIf { from.liked },
    tr(R.string.downloads).takeIf { from.downloads },
    tr(R.string.smart_downloads).takeIf { from.smartDownloads },
    tr(R.string.local_songs).takeIf { from.local },
    from.playlists.size.takeIf { it > 0 }?.let { trp(R.plurals.n_playlists, it) },
).joinToString(" + ").ifEmpty { tr(R.string.none_chosen) }

/** Library â†’ Songs â†’ From (1.8.3, #382): choose sources and their order. Only a view. */
@Composable
fun SongsFromSheet(
    current: SongsFrom,
    playlists: List<BrowseItem>,
    onDismiss: () -> Unit,
    onRepopulate: (String) -> Unit = {},
    onDone: (SongsFrom) -> Unit,
) {
    val validIds = remember(playlists) { playlists.mapTo(HashSet()) { it.id } }
    val selected = remember(current.sources, validIds) {
        mutableStateListOf<SongsFrom.Source>().apply { addAll(current.onlyIn(validIds).sources) }
    }
    var repopulating by remember { mutableStateOf<Pair<String, String>?>(null) }
    val offered = remember(playlists) {
        buildList {
            add(SongsFrom.Source.Liked)
            add(SongsFrom.Source.Downloads)
            add(SongsFrom.Source.SmartDownloads)
            add(SongsFrom.Source.Local)
            playlists.forEach { add(SongsFrom.Source.Playlist(it.id)) }
        }.distinct()
    }
    val colors = PrismDesktopTheme.colors

    @Composable
    fun Tick(source: SongsFrom.Source, on: Boolean, modifier: Modifier, controls: @Composable () -> Unit = {}) {
        val playlist = (source as? SongsFrom.Source.Playlist)?.let { picked -> playlists.firstOrNull { it.id == picked.id } }
        val label = when (source) {
            SongsFrom.Source.Liked -> tr(R.string.liked_songs)
            SongsFrom.Source.Downloads -> tr(R.string.downloads)
            SongsFrom.Source.SmartDownloads -> tr(R.string.smart_downloads)
            SongsFrom.Source.Local -> tr(R.string.local_songs)
            is SongsFrom.Source.Playlist -> playlist?.title ?: source.id
        }
        val tag = when (source) {
            SongsFrom.Source.Liked -> "from:liked"
            SongsFrom.Source.Downloads -> "from:downloads"
            SongsFrom.Source.SmartDownloads -> "from:smart_downloads"
            SongsFrom.Source.Local -> "from:local"
            is SongsFrom.Source.Playlist -> "from:${if (source.id in setOf("liked", "downloads", "smart_downloads", "local")) "p:${source.id}" else source.id}"
        }
        val toggle: () -> Unit = { if (on) selected.remove(source) else selected.add(source) }
        Row(
            modifier = modifier.fillMaxWidth().clickable(onClick = toggle).padding(horizontal = 6.dp, vertical = 4.dp).testTag(tag),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = on, onCheckedChange = { toggle() })
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(label, style = MaterialTheme.typography.bodyLarge, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                playlist?.subtitle?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (playlist != null && !PrismLibrary.isPrismList(source.id)) {
                IconButton(onClick = { repopulating = source.id to label }, modifier = Modifier.testTag("fromRepopulate:${source.id}")) {
                    Icon(PhoneIcons.Refresh, tr(R.string.repopulate_times), Modifier.size(18.dp), tint = colors.material.onSurfaceVariant)
                }
            }
            controls()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("songsFromSheet"),
        title = { Text(tr(R.string.songs_from)) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                Text(
                    tr(R.string.your_likes_stay_as_they_are),
                    style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                if (selected.isNotEmpty()) Text(
                    tr(R.string.hold_and_drag_or_the_grip),
                    style = MaterialTheme.typography.labelLarge, color = colors.material.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
                selected.toList().forEachIndexed { i, source ->
                    Tick(source, true, Modifier) {
                        TextButton(
                            onClick = { if (i > 0) { val s = selected.removeAt(i); selected.add(i - 1, s) } },
                            enabled = i > 0,
                            modifier = Modifier.testTag("from_up_$i"),
                        ) { Text("â†‘") }
                        TextButton(
                            onClick = { if (i < selected.lastIndex) { val s = selected.removeAt(i); selected.add(i + 1, s) } },
                            enabled = i < selected.lastIndex,
                            modifier = Modifier.testTag("from_down_$i"),
                        ) { Text("â†“") }
                    }
                }
                offered.filter { it !in selected }.forEach { source -> Tick(source, false, Modifier) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onDone(SongsFrom(selected.toList())); onDismiss() },
                enabled = selected.isNotEmpty(),
                modifier = Modifier.testTag("fromDone"),
            ) { Text(tr(R.string.done)) }
        },
        dismissButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    songsFromLabel(SongsFrom(selected.toList())),
                    style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.width(160.dp).testTag("fromSummary"),
                )
                TextButton(onClick = onDismiss) { Text(tr(R.string.cancel)) }
            }
        },
    )
    repopulating?.let { (id, title) ->
        AlertDialog(
            onDismissRequest = { repopulating = null },
            title = { Text(tr(R.string.repopulate_times)) },
            text = { Text(tr(R.string.repopulate_times_detail, title)) },
            confirmButton = {
                TextButton(
                    onClick = { repopulating = null; onRepopulate(id) },
                    modifier = Modifier.testTag("confirmRepopulateTimes"),
                ) { Text(tr(R.string.repopulate_times)) }
            },
            dismissButton = { TextButton(onClick = { repopulating = null }) { Text(tr(R.string.cancel)) } },
        )
    }
}

/** [SongsFromSheet] by the desktop's dialog name (same picker). */
@Composable
fun SongsFromDialog(
    current: SongsFrom,
    playlists: List<BrowseItem>,
    onDismiss: () -> Unit,
    onRepopulate: (String) -> Unit = {},
    onDone: (SongsFrom) -> Unit,
) = SongsFromSheet(current, playlists, onDismiss, onRepopulate, onDone)

/** A menu row in the Library's dialogs (playlist and folder actions). */
@Composable
internal fun LibraryDialogAction(label: String, tag: String, onClick: () -> Unit, icon: androidx.compose.ui.graphics.vector.ImageVector? = null, danger: Boolean = false) {
    val colors = PrismDesktopTheme.colors
    val ink = if (danger) colors.material.error else colors.material.onSurface
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 10.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = ink)
        Text(label, style = MaterialTheme.typography.bodyLarge, color = ink, fontWeight = FontWeight.Medium)
    }
}

/** A playlist's actions: pin/unpin, move to a folder, rearrange, hide/show, delete. */
@Composable
fun PlaylistActionsDialog(
    playlist: PlaylistItem,
    isPinned: Boolean,
    isHidden: Boolean,
    canRearrange: Boolean,
    canDelete: Boolean,
    onPin: () -> Unit,
    onMoveToFolder: () -> Unit,
    onRearrange: () -> Unit,
    onHide: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("playlist_actions"),
        title = { Text(playlist.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                LibraryDialogAction(if (isPinned) tr(R.string.unpin) else tr(R.string.pin_to_the_top), "playlist_action_pin", onPin, PhoneIcons.named("Pin", filled = isPinned))
                LibraryDialogAction(tr(R.string.move_to_a_folder), "playlist_action_move", onMoveToFolder, PhoneIcons.named("Folder"))
                if (canRearrange) LibraryDialogAction(tr(R.string.rearrange_playlists), "playlist_action_rearrange", onRearrange, PhoneIcons.named("SwapVertical"))
                LibraryDialogAction(if (isHidden) tr(R.string.show_in_library) else tr(R.string.hide_from_library), "playlist_action_hide", onHide, PhoneIcons.named("Hidden"))
                if (canDelete) LibraryDialogAction(tr(R.string.delete_playlist_2), "playlist_action_delete", onDelete, PhoneIcons.named("Delete"), danger = true)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr(R.string.cancel)) } },
    )
}

/** Pin/unpin for an album or an artist (the phone's PlayActionsSheet keeps only this for one). */
@Composable
fun PinActionsDialog(
    title: String,
    isPinned: Boolean,
    onToggle: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("pin_actions"),
        title = { Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                LibraryDialogAction(
                    if (isPinned) tr(R.string.unpin) else tr(R.string.pin_to_the_top),
                    "pin_action",
                    onToggle,
                    PhoneIcons.named("Pin", filled = isPinned),
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr(R.string.cancel)) } },
    )
}

/** A folder's actions: open, play, shuffle, queue, pin/unpin. */
@Composable
fun FolderMenuDialog(
    folder: PlaylistFolder,
    isPinned: Boolean,
    hasSongs: Boolean,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onQueue: () -> Unit,
    onTogglePin: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("folder_menu"),
        title = { Text(folder.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                LibraryDialogAction(tr(R.string.open), "folder_action_open", onOpen, PhoneIcons.named("Folder"))
                if (hasSongs) {
                    LibraryDialogAction(tr(R.string.widget_play), "folder_action_play", onPlay, PhoneIcons.named("Play"))
                    LibraryDialogAction(tr(R.string.shuffle), "folder_action_shuffle", onShuffle, PhoneIcons.named("Shuffle"))
                    LibraryDialogAction(tr(R.string.add_folder_to_queue), "folder_action_queue", onQueue, PhoneIcons.named("QueueMusic"))
                }
                LibraryDialogAction(
                    if (isPinned) tr(R.string.unpin) else tr(R.string.pin_to_the_top), "folder_action_pin", onTogglePin,
                    PhoneIcons.named("Pin", filled = isPinned),
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr(R.string.cancel)) } },
    )
}

/** Where a playlist goes: one of the folders, a new one, or out of its folder. */
@Composable
fun MoveToFolderDialog(
    playlist: BrowseItem,
    folders: List<PlaylistFolder>,
    onDismiss: () -> Unit,
    onMove: (playlistId: String, folderId: String?) -> Unit,
    onCreateFolder: (name: String, playlistId: String?) -> Unit,
) {
    val current = folders.firstOrNull { f -> f.playlists.any { PrismLibrary.samePlaylist(it, playlist.id) } }
    var naming by remember { mutableStateOf(false) }
    if (naming) {
        FolderNameDialog(tr(R.string.new_folder), "", { naming = false }) { name ->
            onCreateFolder(name, playlist.id)
            naming = false
            onDismiss()
        }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("move_to_folder"),
        title = { Text(playlist.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(
                    current?.let { tr(R.string.in_text, it.name) } ?: tr(R.string.move_to_a_folder),
                    style = MaterialTheme.typography.bodySmall, color = PrismDesktopTheme.colors.material.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                folders.filter { it.id != current?.id }.forEach { f ->
                    LibraryDialogAction(f.name, "move_folder_${f.id}", {
                        onMove(playlist.id, f.id); onDismiss()
                    }, PhoneIcons.named("Folder"))
                }
                LibraryDialogAction(tr(R.string.new_folder), "move_folder_new", { naming = true }, PrismIcons.Plus)
                if (current != null) LibraryDialogAction(tr(R.string.take_out_of, current.name), "move_folder_out", {
                    onMove(playlist.id, null); onDismiss()
                }, PhoneIcons.named("Remove"))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr(R.string.cancel)) } },
    )
}

/** A folder's name (new folder or rename): at most 60 characters, not blank. */
@Composable
fun FolderNameDialog(title: String, current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember(current) { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_folder_name"),
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(60) },
                modifier = Modifier.fillMaxWidth().testTag("folder_name_input"),
                singleLine = true,
                placeholder = { Text(tr(R.string.folder_name)) },
            )
        },
        confirmButton = {
            TextButton(onClick = { onSave(text.trim()) }, enabled = text.isNotBlank(), modifier = Modifier.testTag("folder_name_save")) {
                Text(tr(R.string.save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr(R.string.cancel)) } },
    )
}
