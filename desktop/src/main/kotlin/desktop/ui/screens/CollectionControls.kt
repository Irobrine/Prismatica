@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.ExplicitFilter
import com.prism.music.data.prefs.ExplicitContent
import com.prism.music.data.LibrarySearch
import com.prism.music.data.listShown
import com.prism.music.data.meta.Genres
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.model.formatDuration
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.theme.PrismIcons as PhoneIcons
import desktop.data.LibraryOrder
import desktop.data.libraryHaystack
import desktop.data.libraryWords
import desktop.ui.offline.DownloadKind
import desktop.ui.components.CoverArt
import desktop.ui.components.FilterPill
import desktop.ui.components.RowLook
import desktop.ui.components.rowLook
import desktop.ui.components.rowLookKey
import desktop.ui.components.SongActions
import desktop.ui.components.SongMenuButton
import desktop.ui.components.SongMenuExtra
import desktop.ui.components.onSecondaryClick
import desktop.ui.components.SelectScope
import desktop.ui.components.SelectionCheckbox
import desktop.ui.components.SongSelection
import desktop.ui.shared.LocalLibraryOrder
import desktop.ui.theme.PrismDesktopTheme

/** Sort orders for collection songs, the phone's CollectionScreen.SortMode labels and persisted names. */
enum class CollectionSort(val labelId: Int) {
    DEFAULT(R.string.original_order),
    TITLE(R.string.title),
    ARTIST(R.string.artist),
    GENRE(R.string.genre),
    DURATION(R.string.duration),
    ALBUM(R.string.album),
    /** Downloads only: the original order (newest first) the other way round. */
    OLDEST(R.string.oldest_first),
}

val CollectionSort.label: String get() = tr(labelId)

/**
 * Where a collection page's sort/group choices are kept. The default is in memory; the app adapter writes through the
 * same keys as the phone (`sort:<list>` and `sort:<list>:genre` in [LibraryOrder]).
 */
interface CollectionPrefs {
    fun sortOf(list: String): String?
    fun setSort(list: String, name: String?)
}

/** In-memory [CollectionPrefs] for tests and a run without a data folder. */
class InMemoryCollectionPrefs : CollectionPrefs {
    private val values = HashMap<String, String>()
    override fun sortOf(list: String): String? = values[list]
    override fun setSort(list: String, name: String?) {
        if (name == null) values.remove(list) else values[list] = name
    }
}

/** Adapter to the Library's order/preferences store ([LibraryOrder.sortOf] / [LibraryOrder.setSort]). */
class LibraryOrderCollectionPrefs(private val order: LibraryOrder) : CollectionPrefs {
    override fun sortOf(list: String): String? = order.sortOf(list)
    override fun setSort(list: String, name: String?) = order.setSort(list, name)
}

@Composable
fun rememberCollectionPrefs(prefs: CollectionPrefs?): CollectionPrefs {
    val order = LocalLibraryOrder.current
    return prefs ?: remember(order) { order?.let(::LibraryOrderCollectionPrefs) ?: InMemoryCollectionPrefs() }
}

fun readCollectionSort(prefs: CollectionPrefs, sortKey: String?): CollectionSort =
    sortKey?.let(prefs::sortOf)?.let { name -> CollectionSort.entries.firstOrNull { it.name == name } } ?: CollectionSort.DEFAULT

fun collectionSortKeyForPlaylist(id: String): String = "playlist:$id"

fun collectionSortKeyForTag(tag: String): String = "playlist:tag:$tag"

/** The sorts a collection offers: OLDEST for Downloads only, GENRE only while genres are shown. */
fun availableCollectionSorts(isDownloads: Boolean, showGenres: Boolean): List<CollectionSort> =
    CollectionSort.entries.filter {
        (it != CollectionSort.OLDEST || isDownloads) && (it != CollectionSort.GENRE || showGenres)
    }

@Stable
class CollectionControlsState(
    val sortKey: String?,
    private val prefs: CollectionPrefs,
    initialGenre: String? = null,
    initialShowGenres: Boolean = true,
    initialSongsOnly: Boolean = false,
    initialShowAlbums: Boolean = true,
) {
    var query by mutableStateOf("")
    var genreFilter by mutableStateOf(initialGenre)
    var sort by mutableStateOf(readCollectionSort(prefs, sortKey))
    var groupByGenre by mutableStateOf(sortKey?.let { prefs.sortOf("$it:genre") != null } ?: false)
    var showGenres by mutableStateOf(initialShowGenres)
    var songsOnly by mutableStateOf(initialSongsOnly)
    var showAlbums by mutableStateOf(initialShowAlbums)
    var downloadKind by mutableStateOf(DownloadKind.ALL)
    var genres by mutableStateOf<Map<String, String>>(emptyMap())

    fun pickSort(mode: CollectionSort) {
        sort = mode
        sortKey?.let { prefs.setSort(it, mode.name.takeIf { _ -> mode != CollectionSort.DEFAULT }) }
    }

    fun toggleGroupByGenre() {
        groupByGenre = !groupByGenre
        sortKey?.let { prefs.setSort("$it:genre", if (groupByGenre) "on" else null) }
    }

    fun genresOf(id: String): List<String> = listOfNotNull(genres[id])

    /** Clears the transient filters and resets the order for rearranging (the phone's startRearranging). */
    fun resetForRearrange() {
        if (sort != CollectionSort.DEFAULT) pickSort(CollectionSort.DEFAULT)
        if (groupByGenre) toggleGroupByGenre()
        genreFilter = null
        query = ""
    }
}

/** Filtering pipeline shared by albums, playlists, Prism playlists and tags (phone CollectionScreen rules). */
fun filterCollectionSongs(
    songs: List<Song>,
    explicit: ExplicitContent = ExplicitContent.SHOW,
    songsOnly: Boolean = false,
    downloadKind: DownloadKind = DownloadKind.ALL,
    videoSaved: (Song) -> Boolean = { false },
    genreFilter: String? = null,
    genresOf: (String) -> List<String> = { emptyList() },
    query: String = "",
    spellings: Map<String, String> = emptyMap(),
    haystacks: Map<String, String>? = null,
): List<Song> {
    val base = if (songsOnly) songs.filter { !it.isVideo } else songs
    val words = if (query.isBlank()) emptyList() else libraryWords(query)
    return base.filter { s ->
        ExplicitFilter.shows(explicit, s) &&
            downloadKind.shows(s, videoSaved(s)) &&
            (genreFilter == null || genreFilter in genresOf(s.id)) &&
            (words.isEmpty() || words.all { w ->
                val hay = haystacks?.get(s.id) ?: libraryHaystack(
                    listOf(s.title, s.artistText, s.album?.title.orEmpty()), spellings,
                )
                w in hay
            })
    }
}

/** Phone sorting rules, using each song's shown metadata (`listShown`). */
fun sortCollectionSongs(
    songs: List<Song>,
    sort: CollectionSort,
    genres: Map<String, String> = emptyMap(),
): List<Song> = when (sort) {
    CollectionSort.DEFAULT -> songs
    CollectionSort.TITLE -> songs.sortedBy { it.listShown.title.lowercase() }
    CollectionSort.ARTIST -> songs.sortedBy { it.listShown.artistText.lowercase() }
    CollectionSort.GENRE -> songs.sortedWith(
        compareBy<Song>({ genres[it.id] ?: "\uFFFF" }, { it.listShown.artistText.lowercase() }),
    )
    CollectionSort.DURATION -> songs.sortedBy { it.listShown.durationSec }
    CollectionSort.ALBUM -> songs.sortedBy { it.listShown.album?.title?.lowercase() ?: "" }
    CollectionSort.OLDEST -> songs.asReversed()
}

fun visibleCollectionSongs(
    songs: List<Song>,
    state: CollectionControlsState,
    explicit: ExplicitContent = ExplicitContent.SHOW,
    videoSaved: (Song) -> Boolean = { false },
    spellings: Map<String, String> = emptyMap(),
): List<Song> = sortCollectionSongs(
    filterCollectionSongs(
        songs = songs,
        explicit = explicit,
        songsOnly = state.songsOnly,
        downloadKind = state.downloadKind,
        videoSaved = videoSaved,
        genreFilter = state.genreFilter,
        genresOf = state::genresOf,
        query = state.query,
        spellings = spellings,
    ),
    state.sort,
    state.genres,
)

/** The phone's genre chip counts: what "Songs only" shows, each song under its genres, most first. */
fun collectionGenreCounts(
    songs: List<Song>,
    songsOnly: Boolean,
    genresOf: (String) -> List<String>,
): List<Pair<String, Int>> =
    (if (songsOnly) songs.filter { !it.isVideo } else songs)
        .flatMap { genresOf(it.id) }
        .groupingBy { it }.eachCount().toList()
        .sortedByDescending { it.second }

/** Why rearranging a collection can't start (or NONE when it can); phone parity. */
enum class RearrangeBlock { NONE, SMART, NOT_EDITABLE, TOO_SHORT, SONGS_ONLY, LOADING_MORE, DUPLICATES }

fun rearrangeBlock(
    canEdit: Boolean,
    smart: Boolean,
    songs: List<Song>,
    songsOnly: Boolean,
    loadingMore: Boolean,
    youtubePlaylist: Boolean,
): RearrangeBlock = when {
    smart -> RearrangeBlock.SMART
    !canEdit -> RearrangeBlock.NOT_EDITABLE
    songs.size <= 1 -> RearrangeBlock.TOO_SHORT
    songsOnly -> RearrangeBlock.SONGS_ONLY
    loadingMore -> RearrangeBlock.LOADING_MORE
    youtubePlaylist && songs.distinctBy { it.id }.size != songs.size -> RearrangeBlock.DUPLICATES
    else -> RearrangeBlock.NONE
}

/** [list] with [id] moved to index [to] (null when it isn't there, [to] is out of range, or it's already there). */
fun moveSongTo(list: List<Song>, id: String, to: Int): List<Song>? {
    val from = list.indexOfFirst { it.id == id }
    if (from < 0 || to !in list.indices || from == to) return null
    return list.toMutableList().apply { add(to, removeAt(from)) }
}

/**
 * The one song a reorder moved, [before] → [after]: the lists first differ at i and last at j, and either the song at
 * i went down to j or the one at j came up to i.
 */
fun movedSong(before: List<Song>, after: List<Song>): Song? {
    if (before.size != after.size) return null
    val i = before.indices.firstOrNull { before[it].id != after[it].id } ?: return null
    val j = before.indices.last { before[it].id != after[it].id }
    return if (after[j].id == before[i].id) before[i] else after[j]
}

fun plannedMove(songs: List<Song>, songId: String, to: Int): List<Song>? = moveSongTo(songs, songId, to)

/** Search field + sort button row shared by collection screens. */
@Composable
fun CollectionControlsBar(
    query: String,
    onQueryChange: (String) -> Unit,
    searchHint: String,
    showSearch: Boolean,
    showSortButton: Boolean,
    sortActive: Boolean,
    sortMenuExpanded: Boolean,
    onOpenSort: () -> Unit,
    onDismissSort: () -> Unit,
    sortMenu: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    showSearchField: Boolean = showSearch,
) {
    val colors = PrismDesktopTheme.colors
    val shown = showSearchField || showSortButton
    if (!shown) return
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (showSearchField) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(CircleShape)
                    .background(colors.tileSurface)
                    .border(1.dp, colors.chipBorder, CircleShape)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = searchHint,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.material.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.material.onSurface),
                    cursorBrush = SolidColor(colors.material.primary),
                    modifier = Modifier.fillMaxWidth().testTag("collectionSearch"),
                )
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (showSortButton) {
            Box {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onOpenSort)
                        .testTag("collectionSortButton"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        PhoneIcons.named("Sort"),
                        contentDescription = tr(R.string.sort),
                        tint = if (sortActive) colors.material.primary else colors.material.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                DropdownMenu(
                    expanded = sortMenuExpanded,
                    onDismissRequest = onDismissSort,
                    modifier = Modifier.testTag("collectionSortMenu"),
                    content = { sortMenu() },
                )
            }
        }
    }
}

/** The sort menu shared by collection screens: sorts, group by genre, show genres, songs only, dedup, album names. */
@Composable
fun CollectionSortMenuContent(
    sortable: Boolean,
    isDownloads: Boolean,
    showGenres: Boolean,
    currentSort: CollectionSort,
    onPickSort: (CollectionSort) -> Unit,
    groupByGenre: Boolean,
    onToggleGroupByGenre: () -> Unit,
    onToggleShowGenres: () -> Unit,
    canFilterSongsOnly: Boolean,
    songsOnly: Boolean,
    onToggleSongsOnly: () -> Unit,
    showAlbums: Boolean,
    onToggleShowAlbums: () -> Unit,
    dedupEnabled: Boolean,
    hasDedupOverride: Boolean,
    onToggleDedup: () -> Unit,
    onInheritDedup: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    if (sortable) {
        availableCollectionSorts(isDownloads, showGenres).forEach { m ->
            DropdownMenuItem(
                text = { Text(m.label) },
                onClick = { onPickSort(m); onClose() },
                trailingIcon = { if (m == currentSort) Icon(PhoneIcons.named("Check"), null, Modifier.size(16.dp)) },
                modifier = Modifier.testTag("collection_sort_${m.name.lowercase()}"),
            )
        }
        androidx.compose.material3.HorizontalDivider()
        if (showGenres) DropdownMenuItem(
            text = { Text(tr(R.string.group_by_genre)) },
            onClick = { onToggleGroupByGenre(); onClose() },
            trailingIcon = { if (groupByGenre) Icon(PhoneIcons.named("Check"), null, Modifier.size(16.dp)) },
            modifier = Modifier.testTag("collection_group_by_genre"),
        )
        DropdownMenuItem(
            text = { Text(tr(R.string.show_genres)) },
            onClick = { onToggleShowGenres(); onClose() },
            trailingIcon = { if (showGenres) Icon(PhoneIcons.named("Check"), null, Modifier.size(16.dp)) },
            modifier = Modifier.testTag("collection_show_genres"),
        )
    }
    if (canFilterSongsOnly) {
        DropdownMenuItem(
            text = { Text(tr(R.string.songs_only)) },
            onClick = { onToggleSongsOnly(); onClose() },
            trailingIcon = { if (songsOnly) Icon(PhoneIcons.named("Check"), null, Modifier.size(16.dp)) },
            modifier = Modifier.testTag("songsOnlyMenu"),
        )
    }
    DropdownMenuItem(
        text = { Text(tr(R.string.show_album_names)) },
        onClick = { onToggleShowAlbums(); onClose() },
        trailingIcon = { if (showAlbums) Icon(PhoneIcons.named("Check"), null, Modifier.size(16.dp)) },
        modifier = Modifier.testTag("collection_show_albums"),
    )
    androidx.compose.material3.HorizontalDivider()
    DropdownMenuItem(
        text = { Text(tr(if (dedupEnabled) R.string.dedup_on else R.string.dedup_off)) },
        onClick = { onToggleDedup(); onClose() },
        trailingIcon = { if (dedupEnabled) Icon(PhoneIcons.named("Check"), null, Modifier.size(16.dp)) },
        modifier = Modifier.testTag("collection_dedup_toggle"),
    )
    if (hasDedupOverride) DropdownMenuItem(
        text = { Text(tr(R.string.dedup_inherit)) },
        onClick = { onInheritDedup(); onClose() },
        modifier = Modifier.testTag("collection_dedup_inherit"),
    )
}

/** Genre chips over a collection's songs: All, then each genre with its count, most first. */
@Composable
fun CollectionGenreChips(
    counts: List<Pair<String, Int>>,
    picked: String?,
    tagPrefix: String,
    forced: Boolean = false,
    onPick: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (counts.size < 2 && !(forced && picked != null)) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(bottom = 8.dp)
            .testTag("${tagPrefix}_genres"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterPill(
            label = tr(R.string.all),
            active = picked == null,
            onClick = { onPick(null) },
            tag = "${tagPrefix}_genre_all",
        )
        counts.forEach { (g, n) ->
            FilterPill(
                label = "${Genres.shown(g)} · $n",
                active = picked == g,
                onClick = { onPick(if (picked == g) null else g) },
                tag = "${tagPrefix}_genre_$g",
            )
        }
    }
}

/** Downloads' (and mixed collections') All / Songs / Videos chips. */
@Composable
fun DownloadKindChips(
    selected: DownloadKind,
    onPick: (DownloadKind) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(horizontal = 4.dp, vertical = 4.dp).testTag("downloadKindChips"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for ((kind, labelId) in listOf(
            DownloadKind.ALL to R.string.all,
            DownloadKind.SONGS to R.string.songs,
            DownloadKind.VIDEOS to R.string.videos,
        )) {
            FilterPill(
                label = tr(labelId),
                active = selected == kind,
                onClick = { onPick(kind) },
                tag = "downloadKind:${kind.name}",
            )
        }
    }
}

/** The 8-second undo bar shown after a rearrange move. */
@Composable
fun RearrangeUndoBar(
    message: String,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Row(
        modifier = modifier
            .clip(shapes.rounded(12.dp))
            .background(colors.tileSurface)
            .border(1.dp, colors.chipBorder, shapes.rounded(12.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("rearrange_undo_bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(message, style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.weight(1f))
        Box(
            modifier = Modifier
                .clip(shapes.pill)
                .border(1.dp, colors.chipBorder, shapes.pill)
                .clickable(onClick = onUndo)
                .padding(horizontal = 12.dp, vertical = 5.dp)
                .testTag("rearrange_undo"),
        ) {
            Text(tr(R.string.undo), style = MaterialTheme.typography.labelMedium, color = colors.material.primary)
        }
        if (onDismiss != null) Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .clickable(onClick = onDismiss)
                .testTag("rearrange_undo_dismiss"),
            contentAlignment = Alignment.Center,
        ) {
            Icon(PhoneIcons.named("Close"), tr(R.string.close), Modifier.size(14.dp), tint = colors.material.onSurfaceVariant)
        }
    }
}

/** Whether the dedup index is outdated, without a controller (null) ever making a composable call crash. */
@Composable
fun rememberDedupOutdated(controller: desktop.scan.dedup.DedupController?): Boolean {
    if (controller == null) return false
    return controller.indexOutdated.collectAsState().value
}

/** The bar at the top of a list while rearranging, with Done. */
@Composable
fun RearrangeTopBar(
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("rearrange_bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            tr(R.string.rearrange_songs),
            style = MaterialTheme.typography.titleSmall,
            color = colors.material.onSurface,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .clip(shapes.pill)
                .background(colors.chipActiveBg)
                .clickable(onClick = onDone)
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .testTag("rearrange_done"),
        ) {
            Text(tr(R.string.done), style = MaterialTheme.typography.labelMedium, color = colors.chipActiveText)
        }
    }
}

private class ClickModifiers {
    var ctrl: Boolean = false
    var shift: Boolean = false
}

/**
 * The desktop collection row (album/playlist/Prism/tag): keeps the desktop look and test tags of the shared TrackRow,
 * and adds Select many (checkbox, Ctrl/Shift-click, right-click), rearrange controls, dedup badges and the row menu.
 */
@Composable
fun CollectionTrackRow(
    index: Int,
    song: Song,
    showIndex: Boolean,
    showCover: Boolean,
    onClick: () -> Unit,
    onArtistClick: ((ArtistRef) -> Unit)? = null,
    songActions: SongActions = SongActions.None,
    onRemoveFromPlaylist: (() -> Unit)? = null,
    onTransition: (() -> Unit)? = null,
    extraActions: List<SongMenuExtra> = emptyList(),
    playingMark: Color? = null,
    listPosition: Int? = index,
    listSize: Int = 0,
    trailingInfo: String? = null,
    showAlbum: Boolean = false,
    representative: Boolean = false,
    dimmed: Boolean = false,
    badgeText: String? = null,
    onBadgeClick: (() -> Unit)? = null,
    badgeTag: String = "",
    selection: SongSelection? = null,
    selectIndex: Int = index,
    selectableSongs: List<Song> = emptyList(),
    selectScope: SelectScope? = null,
    reordering: Boolean = false,
    canMoveUp: Boolean = false,
    canMoveDown: Boolean = false,
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
    /** Library → Songs: when non-null (pinned row), shows a filled pin button left of ⋮ (hidden while selecting). */
    onUnpin: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val look = rowLook(PrismDesktopTheme.settings.view.listRows, listPosition)
    val ink = colors.material.onSurface
    var menuExpanded by remember(song.id) { mutableStateOf(false) }
    val showMenu = (songActions.enabled || extraActions.isNotEmpty() || onRemoveFromPlaylist != null) && !song.unavailable
    val picked = selection?.picked?.containsKey(song.id) == true
    val mods = remember(song.id) { ClickModifiers() }
    val clickableRow = !song.unavailable

    Row(
        modifier = modifier
            .fillMaxWidth()
            .semantics { rowLookKey = look }
            .then(
                if (look == RowLook.LINE) Modifier.drawBehind {
                    val stroke = maxOf(1f, 0.6.dp.toPx())
                    val y = size.height - stroke / 2f
                    drawLine(ink.copy(alpha = 0.14f), Offset(0f, y), Offset(size.width, y), stroke)
                } else Modifier,
            )
            .clip(shapes.rounded(if (look == RowLook.LINE) 0.dp else 12.dp))
            .background(
                when {
                    picked || representative -> colors.material.primary.copy(alpha = 0.08f)
                    look == RowLook.CARD -> colors.tileSurface
                    look == RowLook.STRIPE -> ink.copy(alpha = 0.06f)
                    else -> Color.Transparent
                },
            )
            .then(
                if (clickableRow) {
                    Modifier
                        .onPointerEvent(PointerEventType.Press) { e ->
                            mods.ctrl = e.keyboardModifiers.isCtrlPressed || e.keyboardModifiers.isMetaPressed
                            mods.shift = e.keyboardModifiers.isShiftPressed
                        }
                        .clickable {
                            if (selection != null && selection.handleClick(song, selectIndex, selectableSongs, mods.ctrl, mods.shift, selectScope)) {
                                // selection consumed the click
                            } else {
                                onClick()
                            }
                        }
                        .onSecondaryClick {
                            if (selection != null) {
                                selection.rightClick(song, selectIndex, selectableSongs, selectScope)
                            } else if (showMenu) {
                                menuExpanded = true
                            }
                        }
                } else Modifier,
            )
            .then(
                if (reordering) {
                    Modifier.focusable().onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (e.key) {
                            Key.DirectionUp -> if (canMoveUp && onMoveUp != null) { onMoveUp(); true } else false
                            Key.DirectionDown -> if (canMoveDown && onMoveDown != null) { onMoveDown(); true } else false
                            else -> false
                        }
                    }
                } else Modifier,
            )
            .alpha(if (song.unavailable || dimmed) 0.45f else 1f)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (selection != null) {
            SelectionCheckbox(
                checked = picked,
                onClick = { selection.checkboxClick(song, selectIndex, selectableSongs, selectScope) },
                tag = "selection_check_${song.id}",
            )
        }
        if (showIndex) {
            val numberStyle = MaterialTheme.typography.labelMedium
            Text(
                text = "${index + 1}",
                style = numberStyle,
                color = colors.material.onSurfaceVariant,
                textAlign = TextAlign.End,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.width(24.dp).testTag("track_row_number"),
            )
        }
        if (showCover) {
            CoverArt(
                thumbnail = desktop.data.extras.OwnCovers.artOf(song),
                seedKey = song.id,
                shape = shapes.smallArt,
                modifier = Modifier.size(44.dp),
                contentDescription = song.title,
            )
        }
        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = song.title,
                    style = if (playingMark != null) MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold) else MaterialTheme.typography.titleSmall,
                    color = playingMark ?: colors.material.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).then(if (playingMark != null) Modifier.testTag("page_color_title") else Modifier),
                )
                if (song.explicit) {
                    Box(
                        modifier = Modifier
                            .clip(shapes.keycap)
                            .border(1.dp, colors.keycapBorder, shapes.keycap)
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = "E",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.material.onSurfaceVariant,
                        )
                    }
                }
            }
            val firstLinkedArtist = song.artists.firstOrNull { !it.id.isNullOrBlank() }
            val artistLine = song.artistText +
                if (showAlbum && !song.album?.title.isNullOrBlank()) " · ${song.album!!.title}" else ""
            Text(
                text = artistLine,
                style = MaterialTheme.typography.bodySmall,
                color = colors.material.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (onArtistClick != null && firstLinkedArtist != null && !song.unavailable) {
                    Modifier.clickable { onArtistClick(firstLinkedArtist) }
                } else Modifier,
            )
        }
        if (badgeText != null) {
            Box(
                modifier = Modifier
                    .clip(shapes.pill)
                    .background(colors.material.primary.copy(alpha = 0.12f))
                    .then(if (onBadgeClick != null) Modifier.clickable(onClickLabel = badgeText, onClick = onBadgeClick) else Modifier)
                    .padding(horizontal = 8.dp, vertical = 3.dp)
                    .then(if (badgeTag.isNotEmpty()) Modifier.testTag(badgeTag) else Modifier),
            ) {
                Text(badgeText, style = MaterialTheme.typography.labelSmall, color = colors.material.primary, maxLines = 1)
            }
        }
        if (trailingInfo != null) {
            Text(
                text = trailingInfo,
                style = MaterialTheme.typography.labelMedium,
                color = colors.material.onSurfaceVariant,
                modifier = Modifier.testTag("track_row_trailing"),
            )
        }
        val dur = formatDuration(song.durationSec)
        if (dur.isNotEmpty()) {
            Text(dur, style = MaterialTheme.typography.labelMedium, color = colors.material.onSurfaceVariant)
        }
        if (reordering) {
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                ReorderArrow("ChevronUp", "rearrange_up_${song.id}", canMoveUp) { onMoveUp?.invoke() }
                ReorderArrow("ChevronDown", "rearrange_down_${song.id}", canMoveDown) { onMoveDown?.invoke() }
            }
        }
        if (onUnpin != null && selection?.selecting != true) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(shapes.pill)
                    .clickable(onClick = onUnpin)
                    .testTag("song_unpin_${song.id}"),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PhoneIcons.named("Pin", filled = true),
                    contentDescription = tr(R.string.unpin),
                    tint = colors.material.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        if (showMenu) {
            SongMenuButton(
                song = song,
                actions = songActions,
                expanded = menuExpanded,
                onExpandedChange = { menuExpanded = it },
                onRemoveFromPlaylist = onRemoveFromPlaylist,
                onTransition = onTransition,
                extraActions = extraActions,
            )
        }
    }
}

@Composable
private fun ReorderArrow(iconName: String, tag: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = PrismDesktopTheme.colors
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(CircleShape)
            .then(if (enabled) Modifier.border(1.dp, colors.chipBorder, CircleShape).clickable(onClick = onClick) else Modifier)
            .alpha(if (enabled) 1f else 0.35f)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Icon(PhoneIcons.named(iconName), null, Modifier.size(15.dp), tint = colors.material.onSurface)
    }
}
