package desktop.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.TagStore
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.trp
import desktop.ui.theme.PrismDesktopTheme
import com.prism.music.ui.theme.PrismIcons as PhoneIcons

/**
 * Desktop Select many (the phone's ui/components/Selection.kt): ctrl/shift-click, the row checkboxes and right-click
 * instead of long-press. One selection per screen; a plain click plays a song while nothing is picked.
 */
@Stable
class SongSelection {
    /** The picked songs by id, in the order they were picked; null while not picking. */
    var picked by mutableStateOf<Map<String, Song>?>(null)
        private set

    /** The list the picking started in: its songs ("All") and how songs leave it, if they can. */
    var scope: SelectScope? by mutableStateOf(null)
        private set

    /** The row a Shift-click range starts from (-1 when none). */
    var anchorIndex: Int = -1
        private set

    val selecting: Boolean get() = picked != null
    val count: Int get() = picked?.size ?: 0
    val pickedSongs: List<Song> get() = picked?.values?.toList().orEmpty()

    fun start(song: Song, scope: SelectScope?, index: Int = -1) {
        this.scope = scope
        picked = linkedMapOf(song.id to song)
        anchorIndex = index
    }

    fun toggle(song: Song, index: Int = -1) {
        val p = picked ?: return
        picked = if (song.id in p) p - song.id else p + (song.id to song)
        if (picked.isNullOrEmpty()) clear() else if (index >= 0) anchorIndex = index
    }

    /** Picks every song shown; with all of them picked already, unpicks them. Picks the list doesn't show now stay. */
    fun all() {
        val p = picked ?: return
        val songs = scope?.songs.orEmpty()
        picked = if (songs.isNotEmpty() && songs.all { it.id in p }) {
            p - songs.map { it.id }.toSet()
        } else {
            LinkedHashMap(p).apply { songs.forEach { put(it.id, it) } }
        }
        if (picked.isNullOrEmpty()) clear()
    }

    fun clear() {
        picked = null
        scope = null
        anchorIndex = -1
    }

    /**
     * A row click with keyboard modifiers. Returns true when the selection consumed the click (picking started or a
     * song was toggled); false means the caller should play the song as usual.
     */
    fun handleClick(song: Song, index: Int, songs: List<Song>, ctrl: Boolean, shift: Boolean, scope: SelectScope?): Boolean {
        if (picked == null) {
            if (!ctrl && !shift) return false
            start(song, scope, index)
            if (shift && index > 0) selectRange(0, index, songs)
            return true
        }
        when {
            shift && anchorIndex >= 0 -> selectRange(anchorIndex, index, songs)
            else -> toggle(song, index)
        }
        return true
    }

    /** A checkbox click: starts picking if needed, else toggles the song. */
    fun checkboxClick(song: Song, index: Int, songs: List<Song>, scope: SelectScope?) {
        if (picked == null) start(song, scope, index) else toggle(song, index)
    }

    /** A right-click on a row: starts picking on the row, or toggles it while picking. */
    fun rightClick(song: Song, index: Int, songs: List<Song>, scope: SelectScope?) {
        if (picked == null) start(song, scope, index) else toggle(song, index)
    }

    private fun selectRange(from: Int, to: Int, songs: List<Song>) {
        val a = from.coerceIn(0, (songs.size - 1).coerceAtLeast(0))
        val b = to.coerceIn(0, (songs.size - 1).coerceAtLeast(0))
        val next = LinkedHashMap(picked.orEmpty())
        for (i in minOf(a, b)..maxOf(a, b)) {
            val s = songs.getOrNull(i) ?: continue
            next[s.id] = s
        }
        picked = next
    }
}

/** A list taking part in Select many: what's in it now, and how songs come out of it. */
@Stable
class SelectScope {
    var songs: List<Song> by mutableStateOf(emptyList())
    var remover: SelectionRemover? by mutableStateOf(null)
}

/**
 * Taking songs out of the list they were picked in: a Prism playlist or tag ([asks] false), or an owned YouTube
 * playlist, which writes to the account, so it asks first. [label] names the button when it isn't the default.
 */
class SelectionRemover(val listName: String, val asks: Boolean, val label: String? = null, val remove: (List<Song>) -> Unit)

/** What the bar's buttons do, worked out from the picked songs (no UI: the unit tests' side). */
object SelectionPlan {
    /** Like the ones that aren't yet; with every one liked already, unlike them all. Feed episodes have no likes. */
    fun like(songs: Collection<Song>, liked: Set<String>): Pair<Boolean, List<Song>> {
        val likable = songs.filter { !it.isRss }
        val allLiked = likable.isNotEmpty() && likable.all { it.id in liked }
        return if (allLiked) false to likable else true to likable.filter { it.id !in liked }
    }

    /**
     * Download the ones that aren't yet; with every one on the computer already, take the downloads off (asked first).
     * Files on the computer and feed episodes aren't downloaded.
     */
    fun download(songs: Collection<Song>, downloaded: (Song) -> Boolean): Pair<Boolean, List<Song>> {
        val loadable = songs.filter { !it.isLocal && !it.isRss }
        val allDown = loadable.isNotEmpty() && loadable.all(downloaded)
        return if (allDown) false to loadable else true to loadable.filterNot(downloaded)
    }

    /** What may go into a playlist: not feed episodes (files on the computer only into Prism playlists). */
    fun forPlaylist(songs: Collection<Song>): List<Song> = songs.filter { !it.isRss }

    /** Songs that can carry tags. */
    fun taggable(songs: Collection<Song>): List<Song> = songs.filter(TagStore::taggable)

    /** What may be sent to a Listen Together host. */
    fun maySuggest(song: Song): Boolean = !song.isLocal && !song.isRss

    /** What a snooze would apply to (not episodes, once each). */
    fun snooze(songs: Collection<Song>): List<Song> = songs.filter { !it.isEpisode }.distinctBy { it.id }

    /**
     * Pin to the top of Library → Songs: if all selected eligible songs are already pinned, unpin them; otherwise pin
     * the unpinned eligible ones. Only music songs are eligible (no episodes, RSS feeds, or live streams).
     */
    fun pin(songs: Collection<Song>, pinnedIds: Set<String>): Pair<Boolean, List<Song>> =
        com.prism.music.data.PinnedSongs.selectionPlan(songs, pinnedIds)

    /** The plain-text list copied by the bar's Copy action. */
    fun copyText(songs: Collection<Song>, youtubeLinks: Boolean): String =
        songs.joinToString("\n") { s ->
            val link = SongLinks.of(s.id, youtubeLinks)
            val tail = if (!s.isLocal && !s.isRss) " $link" else ""
            "${s.title} — ${s.artistText}$tail"
        }
}

/** A small desktop checkbox used at the start of collection rows. */
@Composable
fun SelectionCheckbox(
    checked: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tag: String = "",
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Box(
        modifier = modifier
            .size(20.dp)
            .clip(shapes.rounded(5.dp))
            .then(
                if (checked) Modifier.background(colors.material.primary)
                else Modifier.border(1.dp, colors.chipBorder, shapes.rounded(5.dp))
            )
            .clickable(onClick = onClick)
            .then(if (tag.isNotEmpty()) Modifier.testTag(tag) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Icon(
                PhoneIcons.named("Check"),
                contentDescription = null,
                tint = colors.material.onPrimary,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

/** One of the bar's buttons. */
private class BarAction(
    val key: String,
    val icon: ImageVector,
    val label: String,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/**
 * The bar shown while songs are picked: how many, All, Clear, and the batch actions whose callbacks the caller wired.
 * Unsupported actions (snooze, enhance, metadata editing, batch cover) are omitted rather than shown dead.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SelectionBar(
    selection: SongSelection,
    modifier: Modifier = Modifier,
    likedIds: Set<String> = emptySet(),
    pinnedSongIds: Set<String>? = null,
    downloaded: (Song) -> Boolean = { false },
    onPlayNext: ((List<Song>) -> Unit)? = null,
    onAddToQueue: ((List<Song>) -> Unit)? = null,
    onAddToPlaylist: ((List<Song>) -> Unit)? = null,
    onSetPinned: ((List<Song>, Boolean) -> Unit)? = null,
    onAddTag: ((List<Song>) -> Unit)? = null,
    onSetLiked: ((List<Song>, Boolean) -> Unit)? = null,
    onDownload: ((List<Song>, Boolean) -> Unit)? = null,
    onRemove: ((List<Song>) -> Unit)? = null,
    onShare: ((List<Song>) -> Unit)? = null,
    onCopy: ((List<Song>) -> Unit)? = null,
    youtubeLinks: Boolean = false,
    onClear: (() -> Unit)? = null,
) {
    val picked = selection.picked ?: return
    val songs = picked.values.toList()
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val libraryOrder = desktop.ui.shared.LocalLibraryOrder.current
    val fallbackPinned = remember { kotlinx.coroutines.flow.MutableStateFlow<List<Song>>(emptyList()) }
    val orderPinned by (libraryOrder?.pinnedSongs ?: fallbackPinned).collectAsState()
    val effectivePinnedIds = pinnedSongIds ?: remember(orderPinned) { orderPinned.mapTo(HashSet()) { it.id } }
    val effectiveSetPinned: ((List<Song>, Boolean) -> Unit)? = onSetPinned ?: libraryOrder?.let { order ->
        { list, on -> order.setSongsPinned(list, on) }
    }
    var asking by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    val none = songs.isEmpty()

    asking?.let { (text, go) ->
        AlertDialog(
            onDismissRequest = { asking = null },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = { go(); asking = null; selection.clear() }, modifier = Modifier.testTag("selection_confirm")) {
                    Text(tr(R.string.remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { asking = null }, modifier = Modifier.testTag("selection_confirm_cancel")) {
                    Text(tr(R.string.cancel))
                }
            },
        )
    }

    val actions = ArrayList<BarAction>()
    if (onPlayNext != null) actions += BarAction("play_next", PhoneIcons.named("PlaylistPlay"), tr(R.string.play_next), !none) {
        onPlayNext(songs); selection.clear()
    }
    if (onAddToQueue != null) actions += BarAction("add_queue", PhoneIcons.named("QueueMusic"), tr(R.string.add_to_queue), !none) {
        onAddToQueue(songs); selection.clear()
    }
    val forList = SelectionPlan.forPlaylist(songs)
    if (onAddToPlaylist != null) actions += BarAction("add_playlist", PhoneIcons.named("PlaylistAdd"), tr(R.string.add_to_playlist), forList.isNotEmpty()) {
        onAddToPlaylist(forList); selection.clear()
    }
    if (effectiveSetPinned != null) {
        val (pinThem, pinWhich) = SelectionPlan.pin(songs, effectivePinnedIds)
        actions += BarAction(
            "pin",
            PhoneIcons.named("Pin", filled = !pinThem),
            if (pinThem) tr(R.string.pin_to_the_top) else tr(R.string.unpin),
            pinWhich.isNotEmpty(),
        ) {
            effectiveSetPinned(pinWhich, pinThem)
            selection.clear()
        }
    }
    val forTags = SelectionPlan.taggable(songs)
    if (onAddTag != null) actions += BarAction("add_tag", PhoneIcons.named("Tag"), tr(R.string.add_a_tag), forTags.isNotEmpty()) {
        onAddTag(forTags); selection.clear()
    }
    if (onSetLiked != null) {
        val (likeThem, likeWhich) = SelectionPlan.like(songs, likedIds)
        actions += BarAction(
            "like",
            PhoneIcons.named(if (likeThem) "Heart" else "Heart", filled = !likeThem),
            if (likeThem) tr(R.string.like) else tr(R.string.unlike),
            likeWhich.isNotEmpty(),
        ) {
            onSetLiked(likeWhich, likeThem)
            selection.clear()
        }
    }
    if (onDownload != null) {
        val (getThem, loadWhich) = SelectionPlan.download(songs, downloaded)
        actions += BarAction(
            "download",
            PhoneIcons.named(if (getThem) "Download" else "Delete"),
            if (getThem) tr(R.string.download) else tr(R.string.remove_downloads),
            loadWhich.isNotEmpty(),
        ) {
            if (getThem) {
                onDownload(loadWhich, true)
                selection.clear()
            } else {
                asking = trp(R.plurals.remove_n_downloads_q, loadWhich.size, loadWhich.size) to {
                    onDownload(loadWhich, false)
                }
            }
        }
    }
    val remover = selection.scope?.remover
    if (remover != null || onRemove != null) {
        val label = remover?.label ?: tr(R.string.remove_from_this_playlist)
        actions += BarAction("remove", PhoneIcons.named("PlaylistRemove"), label, !none) {
            if (remover != null && remover.asks) {
                asking = trp(R.plurals.remove_n_from_youtube_playlist_q, songs.size, songs.size, remover.listName) to {
                    remover.remove(songs)
                }
            } else {
                (remover?.remove ?: onRemove)?.invoke(songs)
                selection.clear()
            }
        }
    }
    if (onShare != null) actions += BarAction("share", PhoneIcons.named("Share"), tr(R.string.share), !none) {
        onShare(songs)
    }
    if (onCopy != null) actions += BarAction("copy", PhoneIcons.named("Copy"), tr(R.string.copy_link), !none) {
        onCopy(songs)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shapes.rounded(14.dp))
            .background(colors.tileSurface)
            .border(1.dp, colors.chipBorder, shapes.rounded(14.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("selection_bar"),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable { if (onClear != null) onClear() else selection.clear() }
                    .testTag("selection_clear"),
                contentAlignment = Alignment.Center,
            ) {
                Icon(PhoneIcons.named("Close"), tr(R.string.close), Modifier.size(16.dp), tint = colors.material.onSurface)
            }
            Text(
                trp(R.plurals.n_songs_picked, songs.size, songs.size),
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                style = MaterialTheme.typography.titleSmall,
                color = colors.material.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (selection.scope?.songs.orEmpty().size > 1) {
                SelectionBarButton("all", tr(R.string.all), enabled = true, onClick = { selection.all() })
            }
        }
        FlowRow(
            Modifier.fillMaxWidth().padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            actions.forEach { a -> SelectionBarButton(a.key, a.label, a.icon, a.enabled, a.onClick) }
        }
    }
}

@Composable
private fun SelectionBarButton(
    key: String,
    label: String,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Row(
        modifier = Modifier
            .clip(shapes.pill)
            .border(1.dp, colors.chipBorder, shapes.pill)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .alpha(if (enabled) 1f else 0.4f)
            .padding(horizontal = 10.dp, vertical = 5.dp)
            .testTag("selection_$key"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(15.dp), tint = colors.material.onSurface)
        Text(label, style = MaterialTheme.typography.labelMedium, color = colors.material.onSurface, maxLines = 1)
    }
}
