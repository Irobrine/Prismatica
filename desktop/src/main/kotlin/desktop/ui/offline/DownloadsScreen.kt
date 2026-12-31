package desktop.ui.offline

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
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
import com.prism.music.data.prefs.ExplicitContent
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.theme.PrismIcons
import desktop.offline.DesktopDownloads
import desktop.offline.DownloadInfo
import desktop.offline.DownloadState
import desktop.offline.LocalOffline
import desktop.offline.SyncedLossless
import desktop.offline.VideoDownloadInfo
import desktop.scan.dedup.LocalDedup
import desktop.ui.components.PlayActionsMenu
import desktop.ui.components.PrimaryActionButton
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.SecondaryActionButton
import desktop.ui.components.SelectScope
import desktop.ui.components.SelectionBar
import desktop.ui.components.SelectionPlan
import desktop.ui.components.ShareCollectionType
import desktop.ui.components.ShareDialog
import desktop.ui.components.ShareTarget
import desktop.ui.components.SongActions
import desktop.ui.components.SongLinks
import desktop.ui.components.SongMenuExtra
import desktop.ui.components.SongSelection
import desktop.ui.components.collectionShareTarget
import desktop.ui.library.DedupManagerDialog
import desktop.ui.library.DedupOutdatedLine
import desktop.ui.library.DedupToggle
import desktop.ui.library.badgeText
import desktop.ui.library.groupActionLabel
import desktop.ui.library.rememberDedupList
import desktop.ui.library.toggleDedupGroup
import desktop.ui.screens.CollectionControlsBar
import desktop.ui.screens.CollectionPrefs
import desktop.ui.screens.CollectionSort
import desktop.ui.screens.CollectionSortMenuContent
import desktop.ui.screens.CollectionTrackRow
import desktop.ui.screens.CollectionControlsState
import desktop.ui.screens.DownloadKindChips
import desktop.ui.screens.filterCollectionSongs
import desktop.ui.screens.rememberCollectionPrefs
import desktop.ui.screens.sortCollectionSongs
import desktop.ui.shared.LocalSettingsRepository
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import java.io.File

/** Tags for tests. */
object DownloadsTags {
    const val SCREEN = "screen_downloads"
    const val LIST = "downloads_list"
    const val PLAY = "downloads_play"
    const val SHUFFLE = "downloads_shuffle"
    const val RETRY = "downloads_retry"
    const val DELETE_ALL = "downloads_delete_all"
    const val DELETE_ALL_YES = "downloads_delete_all_yes"
    const val CLEAR_MANUAL = "downloads_clear_manual"
    const val CLEAR_MANUAL_YES = "downloads_clear_manual_yes"
    const val DELETE_SMART = "downloads_delete_smart"
    const val BLOCKED = "downloads_blocked"
    const val LYRICS = "downloads_get_missing_lyrics"
    const val FOLDER = "downloads_folder"
    const val CHANGE_FOLDER = "downloads_change_folder"
    const val EMPTY = "downloads_empty"
    const val SAVED_WHILE_PLAYING = "downloads_saved_while_playing"
    const val SAVED_COUNT = "downloads_saved_count"
    const val ACTIONS = "downloads_actions"
    const val ACTIONS_MENU = "downloads_actions_menu"
    const val SHARE = "downloads_share"
    const val DONE_COUNT = "downloads_done_count"
    const val WAITING_COUNT = "downloads_waiting_count"
    const val FAILED_COUNT = "downloads_failed_count"
    const val LOSSLESS_COUNT = "downloads_lossless_count"
    const val OWN_FILES_COUNT = "downloads_own_files_count"
    const val VIDEOS_HEADER = "downloads_videos_header"
    const val VIDEOS_COUNT = "downloads_videos_count"
    const val DELETE_VIDEOS = "downloads_delete_videos"
    const val DELETE_VIDEOS_YES = "downloads_delete_videos_yes"
    const val NO_MATCHES = "downloads_no_matches"
    const val COLLECTIONS = "downloads_collections"
    const val SEARCH = "collectionSearch"
    const val SORT = "collectionSortButton"
    const val KINDS = "downloadKindChips"
    fun song(id: String) = "downloads_song_$id"
    fun remove(id: String) = "downloads_remove_$id"
    fun waiting(id: String) = "downloads_waiting_$id"
    fun failed(id: String) = "downloads_failed_$id"
    fun video(id: String) = "downloads_video_$id"
    fun removeVideo(id: String) = "downloads_remove_video_$id"
}

/** The done list after search, the All / Songs / Videos chips, explicit songs and sort (the phone's Downloads rules). */
fun downloadsVisibleSongs(
    songs: List<Song>,
    query: String = "",
    sort: CollectionSort = CollectionSort.DEFAULT,
    kind: DownloadKind = DownloadKind.ALL,
    videoSaved: (Song) -> Boolean = { false },
    spellings: Map<String, String> = emptyMap(),
    explicit: ExplicitContent = ExplicitContent.SHOW,
): List<Song> = sortCollectionSongs(
    filterCollectionSongs(
        songs = songs,
        explicit = explicit,
        downloadKind = kind,
        videoSaved = videoSaved,
        query = query,
        spellings = spellings,
    ),
    sort,
)

/** Delete all downloads' confirmation: its count and size, plus a word that your own/lossless files stay. */
fun deleteAllDownloadsMessage(count: Int, bytes: Long, losslessCount: Int, ownFileCount: Int): String =
    trp(R.plurals.delete_all_n_downloads, count, count, sizeText(bytes)) +
        (if (losslessCount > 0) tr(R.string.your_lossless_files_stay_on_the, losslessCount) else "") +
        (if (ownFileCount > 0) tr(R.string.your_own_song_files_stay, ownFileCount) else "")

/** "Saved while playing" with its count when there are songs in the cache. */
fun savedWhilePlayingLabel(count: Int): String =
    tr(R.string.saved_while_playing) + if (count > 0) " ($count)" else ""

/**
 * Library → Downloads (B22 + Wave 5 parity): the songs on this computer, newest first, to play or shuffle; downloaded
 * albums/playlists as cards; search, sort, All / Songs / Videos chips and duplicate hiding; what is still coming down
 * with its progress; failed downloads with why and Try again; saved music videos; synced lossless/own files (Remove only
 * hides them, never deletes your files); where the files go (Change picks another folder for new downloads); Saved while
 * playing; Select many / Play actions / Share; and Delete all downloads, after a yes.
 */
@Composable
fun DownloadsScreen(
    downloads: DesktopDownloads,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onNavigate: (Route) -> Unit,
    onPlayTapped: ((List<Song>, Int) -> Unit)? = null,
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    songActions: SongActions = SongActions.None,
    /** Asks for a folder (Windows' folder dialog); null when none was picked. */
    pickFolder: () -> File? = ::pickDownloadFolder,
    modifier: Modifier = Modifier,
    /** Opens Saved while playing; null shows it in-page here. */
    onSavedWhilePlaying: (() -> Unit)? = null,
    onPlayNextSongs: ((List<Song>) -> Unit)? = null,
    onAddToQueueSongs: ((List<Song>) -> Unit)? = null,
    onAddToPlaylistSongs: ((List<Song>) -> Unit)? = null,
    onAddTagSongs: ((List<Song>) -> Unit)? = null,
    prefs: CollectionPrefs? = null,
    spellings: Map<String, String> = emptyMap(),
    /** Whether a song's music video is saved; null asks Offline's video store. */
    videoSaved: ((Song) -> Boolean)? = null,
    /** Where Share copies text (the clipboard, or a test's sink). */
    shareCopyText: (String) -> Unit = SongLinks::toClipboard,
) {
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing
    val settings = PrismDesktopTheme.settings
    val settingsRepo = LocalSettingsRepository.current
    val offline = LocalOffline.current

    var showSaved by remember { mutableStateOf(false) }
    if (showSaved && offline != null) {
        SavedWhilePlayingScreen(
            offline = offline,
            onPlaySongs = onPlaySongs,
            onShuffleSongs = onShuffleSongs,
            onNavigate = onNavigate,
            onBack = { showSaved = false },
            songActions = songActions,
            modifier = modifier.fillMaxSize(),
        )
        return
    }

    val all by downloads.downloads.collectAsState()
    val folder by downloads.folderPath.collectAsState()
    val skipped by downloads.skips.collectAsState()
    val cached by downloads.cached.collectAsState()
    val standIns by downloads.standIns.collectAsState()
    val syncedFlow: Flow<Map<String, SyncedLossless>> = offline?.losslessSync?.songs ?: flowOf(emptyMap())
    val synced by syncedFlow.collectAsState(initial = emptyMap())
    val videoStore = offline?.videoDownloads ?: downloads.videoDownloads
    val videoFlow: Flow<Map<String, VideoDownloadInfo>> = videoStore?.videos ?: flowOf(emptyMap())
    val videos by videoFlow.collectAsState(initial = emptyMap())

    // Synced lossless/own files not already published by DesktopDownloads are merged into Done too.
    val merged = remember(all, synced) {
        val out = LinkedHashMap<String, DownloadInfo>()
        synced.forEach { (id, s) ->
            if (id !in all) out[id] = DownloadInfo(
                s.song, DownloadState.DONE, 100f, s.bytes, s.addedAt, lossless = true, ownFile = s.path,
            )
        }
        out.putAll(all)
        out
    }
    val done = remember(merged) { merged.values.filter { it.state == DownloadState.DONE }.sortedByDescending { it.addedAt } }
    val waiting = remember(merged) {
        merged.values.filter { it.state == DownloadState.QUEUED || it.state == DownloadState.DOWNLOADING }.sortedBy { it.addedAt }
    }
    val failed = remember(merged) { merged.values.filter { it.state == DownloadState.FAILED }.sortedBy { it.addedAt } }
    val songs = remember(done) { done.map { it.song } }
    val infoById = remember(done) { done.associateBy { it.song.id } }
    val smartCount = remember(all) { all.values.count { it.smart } }
    val manualCount = remember(all) { all.values.count { !it.smart && !it.lossless } }
    val losslessCount = remember(merged) { merged.values.count { it.lossless && it.ownFile == null } }
    val ownFileCount = remember(merged) { merged.values.count { it.ownFile != null } }
    val savedWhileCount = remember(cached, offline) { offline?.savedWhilePlaying()?.size ?: 0 }
    val savedVideoInfos = remember(videos) { videos.values.filter { it.state == DownloadState.DONE } }
    val videosLoading = remember(videos) { videos.values.count { it.state == DownloadState.QUEUED || it.state == DownloadState.DOWNLOADING } }
    val videoBytes = remember(videos) { videos.values.sumOf { it.bytes } }
    val tap = onPlayTapped ?: onPlaySongs

    val resolvedPrefs = rememberCollectionPrefs(prefs)
    val controls = remember(resolvedPrefs) {
        CollectionControlsState(
            sortKey = "downloads",
            prefs = resolvedPrefs,
            initialShowGenres = false,
            initialShowAlbums = settings.view.downloadsAlbums,
        )
    }
    LaunchedEffect(settings.view.downloadsAlbums) {
        if (controls.showAlbums != settings.view.downloadsAlbums) controls.showAlbums = settings.view.downloadsAlbums
    }
    val videoSavedFn: (Song) -> Boolean = remember(videoSaved, offline, videos) {
        videoSaved ?: { s: Song -> videos[s.id]?.state == DownloadState.DONE || offline?.videoSaved(s.id) == true }
    }
    val kindChips = remember(songs, videos, videoSaved) { DownloadKind.worthShowing(songs, videoSavedFn) }
    LaunchedEffect(kindChips) {
        if (!kindChips && controls.downloadKind != DownloadKind.ALL) controls.downloadKind = DownloadKind.ALL
    }
    val explicit = settings.behavior.explicitContent
    val visible = remember(songs, controls.query, controls.sort, controls.downloadKind, videoSavedFn, spellings, explicit, videos) {
        downloadsVisibleSongs(
            songs = songs,
            query = controls.query,
            sort = controls.sort,
            kind = controls.downloadKind,
            videoSaved = videoSavedFn,
            spellings = spellings,
            explicit = explicit,
        )
    }

    val dedupController = LocalDedup.current
    var expandedDedup by remember { mutableStateOf(emptySet<String>()) }
    var dedupSheet by remember { mutableStateOf(false) }
    val dedup = rememberDedupList(visible, DedupScope.DOWNLOADS, expanded = expandedDedup)
    val dedupLines = dedup.lines
    val playable = remember(visible, dedup) { dedup.queue(visible.filter { !it.unavailable }) }
    val hasDedupOverride = settings.behavior.dedup.overrides.split(',').any { it.startsWith("${DedupScope.DOWNLOADS.setting}:") }

    // Select many.
    val selection = remember { SongSelection() }
    val selectScope = remember { SelectScope() }
    val selectableSongs = remember(dedupLines) { dedupLines.map { it.song } }
    SideEffect { selectScope.songs = selectableSongs }

    var confirmDeleteAll by remember { mutableStateOf(false) }
    var confirmClearManual by remember { mutableStateOf(false) }
    var confirmDeleteVideos by remember { mutableStateOf(false) }
    var showBlocked by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var selectionShareTarget by remember { mutableStateOf<ShareTarget?>(null) }
    var actionsOpen by remember { mutableStateOf(false) }
    var sortMenuOpen by remember { mutableStateOf(false) }

    LaunchedEffect(controls.query, controls.sort, controls.downloadKind) { selection.clear() }

    fun removeEntry(id: String, lossless: Boolean) {
        if (lossless) {
            val sync = offline?.losslessSync ?: downloads.losslessSync
            if (sync != null) sync.hide(listOf(id)) else downloads.remove(id)
        } else downloads.remove(id)
    }
    fun removeSongs(list: List<Song>) {
        list.forEach { s -> removeEntry(s.id, infoById[s.id]?.lossless == true || merged[s.id]?.lossless == true) }
    }

    val shareTarget = remember(songs) {
        collectionShareTarget(
            type = ShareCollectionType.DOWNLOADS,
            id = "downloads",
            title = tr(R.string.downloads),
            subtitle = trp(R.plurals.n_songs, songs.size, songs.size),
            songs = songs,
        )
    }

    if (confirmDeleteAll) AlertDialog(
        onDismissRequest = { confirmDeleteAll = false },
        title = { Text(tr(R.string.delete_all_downloads)) },
        text = { Text(deleteAllDownloadsMessage(merged.size, downloads.totalBytes, losslessCount, ownFileCount)) },
        confirmButton = {
            TextButton(onClick = { confirmDeleteAll = false; downloads.removeAll() }, modifier = Modifier.testTag(DownloadsTags.DELETE_ALL_YES)) {
                Text(tr(R.string.delete))
            }
        },
        dismissButton = { TextButton(onClick = { confirmDeleteAll = false }) { Text(tr(R.string.cancel)) } },
    )

    if (confirmClearManual) AlertDialog(
        onDismissRequest = { confirmClearManual = false },
        title = { Text(tr(R.string.remove_downloads)) },
        text = { Text(tr(R.string.d_offline_clear_manual_what)) },
        confirmButton = {
            TextButton(onClick = { confirmClearManual = false; downloads.clearManual() }, modifier = Modifier.testTag(DownloadsTags.CLEAR_MANUAL_YES)) {
                Text(tr(R.string.remove_downloads))
            }
        },
        dismissButton = { TextButton(onClick = { confirmClearManual = false }) { Text(tr(R.string.cancel)) } },
    )

    if (confirmDeleteVideos) AlertDialog(
        onDismissRequest = { confirmDeleteVideos = false },
        title = { Text(tr(R.string.delete_music_videos, sizeText(videoBytes))) },
        text = { Text(tr(R.string.delete_the_saved_music_videos_the, videos.size)) },
        confirmButton = {
            TextButton(onClick = { confirmDeleteVideos = false; videoStore?.clearAll() }, modifier = Modifier.testTag(DownloadsTags.DELETE_VIDEOS_YES)) {
                Text(tr(R.string.delete))
            }
        },
        dismissButton = { TextButton(onClick = { confirmDeleteVideos = false }) { Text(tr(R.string.cancel)) } },
    )

    if (showBlocked) BlockedDownloadsDialog(downloads) { showBlocked = false }

    Column(modifier.fillMaxSize().padding(horizontal = spacing.xl, vertical = spacing.md).testTag(DownloadsTags.SCREEN)) {
        Text(tr(R.string.downloads), style = MaterialTheme.typography.displaySmall, color = colors.material.onSurface)
        if (done.isNotEmpty()) Text(
            trp(R.plurals.n_songs, done.size, done.size) + " · " + sizeText(done.sumOf { it.bytes }),
            style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurfaceVariant,
            modifier = Modifier.testTag(DownloadsTags.DONE_COUNT),
        )
        if (videos.isNotEmpty()) Text(
            trp(R.plurals.n_music_videos, savedVideoInfos.size, savedVideoInfos.size, sizeText(videoBytes)) +
                if (videosLoading > 0) tr(R.string.downloading_3, videosLoading) else "",
            style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
            modifier = Modifier.testTag(DownloadsTags.VIDEOS_COUNT),
        )
        if (losslessCount > 0) Text(
            tr(R.string.lossless_from_your_phone_s_music, losslessCount),
            style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
            modifier = Modifier.testTag(DownloadsTags.LOSSLESS_COUNT),
        )
        if (ownFileCount > 0) Text(
            tr(R.string.n_from_your_own_song_files, ownFileCount),
            style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
            modifier = Modifier.testTag(DownloadsTags.OWN_FILES_COUNT),
        )
        // Where downloads go.
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                tr(R.string.d_offline_saved_in, folder), style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).testTag(DownloadsTags.FOLDER),
            )
            TextButton(onClick = { pickFolder()?.let(downloads::setFolder) }, modifier = Modifier.testTag(DownloadsTags.CHANGE_FOLDER)) {
                Text(tr(R.string.change))
            }
        }
        Spacer(Modifier.height(spacing.sm))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            if (playable.isNotEmpty()) {
                PrimaryActionButton(
                    label = tr(R.string.widget_play), icon = PrismIcons.Play, onClick = { tap(playable, 0) }, tag = DownloadsTags.PLAY,
                    outlined = PrismDesktopTheme.settings.shapes.playOutlined,
                )
                SecondaryActionButton(
                    label = tr(R.string.shuffle), icon = PrismIcons.Shuffle,
                    onClick = { onShuffleSongs?.invoke(playable) ?: onPlaySongs(playable.shuffled(), 0) }, tag = DownloadsTags.SHUFFLE,
                )
                Box {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .border(1.dp, colors.chipBorder, CircleShape)
                            .background(colors.tileSurface)
                            .clickable { actionsOpen = true }
                            .testTag(DownloadsTags.ACTIONS),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(PrismIcons.named("MoreVertical"), tr(R.string.d_playlist_options), tint = colors.material.onSurface, modifier = Modifier.size(18.dp))
                    }
                    PlayActionsMenu(
                        expanded = actionsOpen,
                        onDismiss = { actionsOpen = false },
                        onPlay = { tap(playable, 0) },
                        onShuffle = { onShuffleSongs?.invoke(playable) ?: onPlaySongs(playable.shuffled(), 0) },
                        onPlayNext = onPlayNextSongs?.let { f -> { f(playable) } },
                        onAddToQueue = onAddToQueueSongs?.let { f -> { f(playable) } },
                        share = shareTarget,
                        onShareDialog = { sharing = true },
                        copyText = shareCopyText,
                        onDedupManager = dedupController?.let { { dedupSheet = true } },
                        menuTag = DownloadsTags.ACTIONS_MENU,
                    )
                }
                TextButton(onClick = { sharing = true }, modifier = Modifier.testTag(DownloadsTags.SHARE)) { Text(tr(R.string.share)) }
            }
            if (offline != null) {
                TextButton(
                    onClick = { onSavedWhilePlaying?.invoke() ?: run { showSaved = true } },
                    modifier = Modifier.testTag(DownloadsTags.SAVED_WHILE_PLAYING),
                ) { Text(savedWhilePlayingLabel(savedWhileCount)) }
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            if (merged.isNotEmpty() || videos.isNotEmpty()) {
                if (merged.isNotEmpty()) TextButton(onClick = { confirmDeleteAll = true }, modifier = Modifier.testTag(DownloadsTags.DELETE_ALL)) { Text(tr(R.string.delete_all_downloads)) }
                if (manualCount > 0) TextButton(onClick = { confirmClearManual = true }, modifier = Modifier.testTag(DownloadsTags.CLEAR_MANUAL)) {
                    Text(tr(R.string.remove_downloads))
                }
                if (smartCount > 0) TextButton(onClick = { downloads.clearSmart() }, modifier = Modifier.testTag(DownloadsTags.DELETE_SMART)) {
                    Text(tr(R.string.delete_smart_downloads, smartCount))
                }
                if (videos.isNotEmpty()) TextButton(onClick = { confirmDeleteVideos = true }, modifier = Modifier.testTag(DownloadsTags.DELETE_VIDEOS)) {
                    Text(tr(R.string.delete_music_videos, sizeText(videoBytes)))
                }
            }
            if (skipped.isNotEmpty()) TextButton(onClick = { showBlocked = true }, modifier = Modifier.testTag(DownloadsTags.BLOCKED)) {
                Text(tr(R.string.blocked_from_downloads_menu, skipped.size))
            }
            if (offline != null) TextButton(onClick = { offline.retryMissingLyrics(force = true) }, modifier = Modifier.testTag(DownloadsTags.LYRICS)) {
                Text(tr(R.string.get_missing_lyrics))
            }
        }
        Spacer(Modifier.height(spacing.sm))
        if (merged.isEmpty() && videos.isEmpty()) {
            ScreenEmptyState(title = tr(R.string.no_downloads_yet), subtitle = tr(R.string.d_offline_downloads_empty), tag = DownloadsTags.EMPTY, modifier = Modifier.weight(1f))
            return@Column
        }
        val showSearch = done.isNotEmpty() || controls.query.isNotBlank()
        val sortable = songs.size > 1
        if (showSearch || sortable) {
            CollectionControlsBar(
                query = controls.query,
                onQueryChange = { controls.query = it },
                searchHint = tr(R.string.search_in, tr(R.string.downloads)),
                showSearch = showSearch,
                showSortButton = sortable,
                sortActive = controls.sort != CollectionSort.DEFAULT,
                sortMenuExpanded = sortMenuOpen,
                onOpenSort = { sortMenuOpen = true },
                onDismissSort = { sortMenuOpen = false },
                sortMenu = {
                    CollectionSortMenuContent(
                        sortable = sortable,
                        isDownloads = true,
                        showGenres = false,
                        currentSort = controls.sort,
                        onPickSort = controls::pickSort,
                        groupByGenre = false,
                        onToggleGroupByGenre = {},
                        onToggleShowGenres = {},
                        canFilterSongsOnly = false,
                        songsOnly = false,
                        onToggleSongsOnly = {},
                        showAlbums = controls.showAlbums,
                        onToggleShowAlbums = {
                            val on = !controls.showAlbums
                            controls.showAlbums = on
                            settingsRepo?.setDownloadsAlbums(on)
                        },
                        dedupEnabled = dedup.enabled,
                        hasDedupOverride = hasDedupOverride,
                        onToggleDedup = { dedupController?.setOverride(DedupScope.DOWNLOADS, !dedup.enabled) },
                        onInheritDedup = { dedupController?.setOverride(DedupScope.DOWNLOADS, null) },
                        onClose = { sortMenuOpen = false },
                    )
                },
            )
        }
        if (dedup.enabled) DedupOutdatedLine(enabled = true, modifier = Modifier.padding(top = 4.dp))
        if (kindChips) DownloadKindChips(controls.downloadKind, { controls.downloadKind = it })
        DownloadedCollections(
            visible = visible,
            sort = controls.sort,
            query = controls.query,
            filtered = controls.query.isNotBlank() || controls.downloadKind != DownloadKind.ALL,
            onNavigate = onNavigate,
            spellings = spellings,
            onPlay = { list -> tap(list, 0) },
            onShuffle = { list -> onShuffleSongs?.invoke(list) ?: onPlaySongs(list.shuffled(), 0) },
            onPlayNext = onPlayNextSongs,
            onAddToQueue = onAddToQueueSongs,
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val selectIndexById = remember(selectableSongs) {
                buildMap { selectableSongs.forEachIndexed { i, s -> if (s.id !in this) put(s.id, i) } }
            }
            // Lazy: only the rows on screen are made, so thousands of downloads scroll as easily as ten.
            LazyColumn(Modifier.fillMaxSize().testTag(DownloadsTags.LIST), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (waiting.isNotEmpty()) {
                    item(key = "waiting") {
                        Text(
                            trp(R.plurals.downloading_n_songs, waiting.size, waiting.size.toString()),
                            style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface,
                            modifier = Modifier.testTag(DownloadsTags.WAITING_COUNT),
                        )
                    }
                    items(waiting, key = { "w_" + it.song.id }) { d -> Waiting(d, onCancel = { downloads.remove(d.song.id) }) }
                    item { Spacer(Modifier.height(spacing.sm)) }
                }
                if (failed.isNotEmpty()) {
                    item(key = "failed") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                trp(R.plurals.n_downloads_failed, failed.size, failed.size),
                                style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface,
                                modifier = Modifier.weight(1f).testTag(DownloadsTags.FAILED_COUNT),
                            )
                            TextButton(onClick = { downloads.retryFailed() }, modifier = Modifier.testTag(DownloadsTags.RETRY)) { Text(tr(R.string.try_again)) }
                        }
                    }
                    items(failed, key = { "f_" + it.song.id }) { d -> Failed(d, onRemove = { downloads.remove(d.song.id) }) }
                    item { Spacer(Modifier.height(spacing.sm)) }
                }
                if (videos.isNotEmpty()) {
                    item(key = "videos_header") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                tr(R.string.music_videos),
                                style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface,
                                modifier = Modifier.weight(1f).testTag(DownloadsTags.VIDEOS_HEADER),
                            )
                        }
                    }
                    val videoRows = videos.entries.sortedByDescending { it.value.addedAt }
                    items(videoRows, key = { "v_" + it.key }) { (songId, info) ->
                        val title = infoBySongTitle(songId, merged)
                        VideoRow(
                            songId = songId,
                            info = info,
                            title = title,
                            onRemove = { videoStore?.removeVideo(songId) },
                        )
                    }
                    item { Spacer(Modifier.height(spacing.sm)) }
                }
                if (visible.isEmpty() && songs.isNotEmpty()) {
                    item(key = "no_matches") {
                        ScreenEmptyState(
                            title = if (controls.query.isNotBlank()) tr(R.string.no_matches) else tr(R.string.nothing_here_yet),
                            subtitle = if (controls.query.isNotBlank()) tr(R.string.nothing_in_matches, tr(R.string.downloads), controls.query.trim()) else "",
                            tag = DownloadsTags.NO_MATCHES,
                            modifier = Modifier.fillMaxWidth().height(180.dp),
                        )
                    }
                } else {
                    itemsIndexed(dedupLines, key = { i, line -> "d_" + line.song.id + ":" + i }) { i, line ->
                        val song = line.song
                        val info = infoById[song.id] ?: merged[song.id]
                        val gid = line.groupId
                        val extra = buildList {
                            if (line.isGroup && gid != null) add(
                                SongMenuExtra(
                                    label = line.groupActionLabel(expandedDedup) ?: tr(R.string.dedup_off),
                                    onClick = { expandedDedup = toggleDedupGroup(expandedDedup, gid) },
                                    tag = "dedup_group_action_${song.id}",
                                ),
                            )
                        }
                        val badge = line.badgeText()
                        val badgeTag = when {
                            line.representative && gid != null -> "dedup_expand_$gid"
                            line.alternative -> "dedup_alternative_${song.id}"
                            else -> ""
                        }
                        val badgeClick: (() -> Unit)? =
                            if (line.isGroup && gid != null) {
                                { expandedDedup = toggleDedupGroup(expandedDedup, gid) }
                            } else null
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CollectionTrackRow(
                                index = i,
                                song = song,
                                showIndex = false,
                                showCover = true,
                                listSize = dedupLines.size,
                                onClick = {
                                    val list = if (line.alternative) visible else playable
                                    val at = list.indexOfFirst { it.id == song.id }
                                    if (at >= 0) tap(list, at)
                                },
                                onArtistClick = { ref -> ref.id?.takeIf { it.isNotBlank() }?.let { onNavigate(Route.Artist(it, ref.name)) } },
                                songActions = songActions,
                                extraActions = extra,
                                trailingInfo = info?.ownFile?.let { tr(R.string.x_from_your_file, it) },
                                showAlbum = controls.showAlbums && !line.alternative && !line.representative,
                                representative = line.representative,
                                badgeText = badge,
                                onBadgeClick = badgeClick,
                                badgeTag = badgeTag,
                                selection = selection,
                                selectIndex = selectIndexById[song.id] ?: i,
                                selectableSongs = selectableSongs,
                                selectScope = selectScope,
                                modifier = Modifier.weight(1f).testTag(DownloadsTags.song(song.id)),
                            )
                            IconButton(
                                onClick = { removeEntry(song.id, info?.lossless == true || song.id in synced) },
                                modifier = Modifier.testTag(DownloadsTags.remove(song.id)),
                            ) {
                                Icon(PrismIcons.Delete, contentDescription = tr(R.string.remove_download), tint = colors.material.onSurfaceVariant)
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(spacing.lg)) }
            }
            if (selection.selecting) {
                SelectionBar(
                    selection = selection,
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp),
                    likedIds = songActions.likedIds,
                    downloaded = { s -> downloads.rowDownloaded(s.id) || downloads.hasFile(s.id) || standIns[s.id]?.let { downloads.hasFile(it) } == true },
                    onPlayNext = onPlayNextSongs,
                    onAddToQueue = onAddToQueueSongs,
                    onAddToPlaylist = onAddToPlaylistSongs,
                    onAddTag = onAddTagSongs,
                    onSetLiked = if (songActions.enabled) {
                        { list, like -> list.forEach { s -> if ((s.id in songActions.likedIds) != like) songActions.onToggleLike(s) } }
                    } else null,
                    onDownload = { list, get ->
                        if (get) downloads.downloadAll(list) else removeSongs(list)
                    },
                    onShare = { list ->
                        selectionShareTarget = collectionShareTarget(
                            type = ShareCollectionType.DOWNLOADS,
                            id = "downloads",
                            title = tr(R.string.downloads),
                            subtitle = trp(R.plurals.n_songs, list.size, list.size),
                            songs = list,
                        )
                    },
                    onCopy = { list -> shareCopyText(SelectionPlan.copyText(list, settings.shareYoutubeLinks)) },
                    youtubeLinks = settings.shareYoutubeLinks,
                )
            }
        }
    }

    if (sharing) ShareDialog(shareTarget, onDismiss = { sharing = false }, copyText = shareCopyText)
    selectionShareTarget?.let { target -> ShareDialog(target, onDismiss = { selectionShareTarget = null }, copyText = shareCopyText) }
    if (dedupSheet && dedupController != null) DedupManagerDialog(dedupController, onDismiss = { dedupSheet = false })
}

private fun infoBySongTitle(songId: String, merged: Map<String, DownloadInfo>): String =
    merged[songId]?.song?.title ?: songId

@Composable
private fun VideoRow(songId: String, info: VideoDownloadInfo, title: String, onRemove: () -> Unit) {
    val colors = PrismDesktopTheme.colors
    Row(
        Modifier.fillMaxWidth().testTag(DownloadsTags.video(songId)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val stateText = when (info.state) {
                DownloadState.DONE -> tr(R.string.saved_2) + if (info.bytes > 0) " · " + sizeText(info.bytes) else ""
                DownloadState.FAILED -> info.failure ?: tr(R.string.download_failed)
                DownloadState.QUEUED -> tr(R.string.queued)
                DownloadState.DOWNLOADING -> "${info.percent.toInt().coerceAtLeast(0)}%"
            }
            Text(
                stateText,
                style = MaterialTheme.typography.bodySmall,
                color = if (info.state == DownloadState.FAILED) colors.material.error else colors.material.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (info.state == DownloadState.DOWNLOADING) LinearProgressIndicator(
                progress = { info.percent / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            )
        }
        IconButton(onClick = onRemove, modifier = Modifier.testTag(DownloadsTags.removeVideo(songId))) {
            Icon(PrismIcons.Delete, contentDescription = tr(R.string.remove_download), tint = colors.material.onSurfaceVariant)
        }
    }
}

@Composable
private fun Waiting(d: DownloadInfo, onCancel: () -> Unit) {
    val colors = PrismDesktopTheme.colors
    Row(Modifier.fillMaxWidth().testTag(DownloadsTags.waiting(d.song.id)), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(d.song.title, style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (d.state == DownloadState.DOWNLOADING) LinearProgressIndicator(progress = { d.percent / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            else Text(tr(R.string.queued), style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
        }
        IconButton(onClick = onCancel) { Icon(PrismIcons.Delete, contentDescription = tr(R.string.remove_download), tint = colors.material.onSurfaceVariant) }
    }
}

@Composable
private fun Failed(d: DownloadInfo, onRemove: () -> Unit) {
    val colors = PrismDesktopTheme.colors
    Row(Modifier.fillMaxWidth().testTag(DownloadsTags.failed(d.song.id)), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(d.song.title, style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(d.failure ?: tr(R.string.download_failed), style = MaterialTheme.typography.bodySmall, color = colors.material.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = onRemove) { Icon(PrismIcons.Delete, contentDescription = tr(R.string.remove_download), tint = colors.material.onSurfaceVariant) }
    }
}

/** "48 MB", "1.2 GB" (the number in the language's own way, the unit through the strings). */
fun sizeText(bytes: Long): String = when {
    bytes >= 1L shl 30 -> tr(R.string.d_offline_size_gb, java.text.NumberFormat.getNumberInstance(com.prism.music.Strings.activeLocale()).apply {
        minimumFractionDigits = 1; maximumFractionDigits = 1
    }.format(bytes / 1073741824.0))
    else -> tr(R.string.d_offline_size_mb, java.text.NumberFormat.getIntegerInstance(com.prism.music.Strings.activeLocale()).format((bytes + (1 shl 19)) shr 20))
}

/** Windows' folder dialog (Swing's, folders only) for where downloads go; null when cancelled. */
fun pickDownloadFolder(): File? = pickFolder(tr(R.string.d_offline_pick_folder))

/** Windows' folder dialog (Swing's, folders only) titled [title]; null when cancelled. */
fun pickFolder(title: String): File? = runCatching {
    val chooser = javax.swing.JFileChooser().apply {
        fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
        dialogTitle = title
    }
    if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}.getOrNull()
