package desktop.ui.screens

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.PrismLibrary
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.data.model.formatDuration
import com.prism.music.download.PlaylistDownloads
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.theme.PrismIcons as PhoneIcons
import desktop.data.ListeningData
import desktop.data.MusicSource
import desktop.offline.DownloadState
import desktop.offline.LocalOffline
import desktop.scan.dedup.DedupController
import desktop.scan.dedup.LocalDedup
import desktop.ui.components.CoverArt
import desktop.ui.components.FilterPill
import desktop.ui.components.PlayActionsMenu
import desktop.ui.components.PlayPinAction
import desktop.ui.components.PrimaryActionButton
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.ScreenErrorState
import desktop.ui.components.ScreenLoadingState
import desktop.ui.components.SecondaryActionButton
import desktop.ui.components.SelectScope
import desktop.ui.components.SelectionBar
import desktop.ui.components.SelectionPlan
import desktop.ui.components.SelectionRemover
import desktop.ui.components.ShareCollectionType
import desktop.ui.components.ShareDialog
import desktop.ui.components.ShareTarget
import desktop.ui.components.ShelfSection
import desktop.ui.components.SongActions
import desktop.ui.components.SongLinks
import desktop.ui.components.SongMenuExtra
import desktop.ui.components.SongSelection
import desktop.ui.components.collectionShareTarget
import desktop.ui.components.loadResult
import desktop.ui.library.DedupManagerDialog
import desktop.ui.library.DedupOutdatedLine
import desktop.ui.library.badgeText
import desktop.ui.library.groupActionLabel
import desktop.ui.library.rememberDedupList
import desktop.ui.library.toggleDedupGroup
import desktop.ui.shared.LocalSettingsRepository
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.theme.PrismIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private sealed interface CollectionUiState {
    data object Loading : CollectionUiState
    data class Ready(val page: CollectionPage) : CollectionUiState
    data class Error(val message: String) : CollectionUiState
}

@Composable
fun AlbumScreen(
    albumId: String,
    initialTitle: String = "",
    musicSource: MusicSource,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onNavigate: (Route) -> Unit,
    songActions: SongActions = SongActions.None,
    /** The song playing (the button to find it in the list). */
    playingId: String? = null,
    /** This computer's music: the songs' genres for the genre chips. */
    listening: ListeningData = ListeningData.None,
    modifier: Modifier = Modifier,
    /** A song clicked in the list (Settings → Playback, "Clicking a song"); null: [onPlaySongs]. */
    onPlayTapped: ((List<Song>, Int) -> Unit)? = null,
    /** The Shuffle button; null: [onPlaySongs] with the songs shuffled. */
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    /** Saves Home's sections (Pin to Home); null hides the button. */
    onSetHomeLayout: ((List<com.prism.music.data.prefs.HomeSectionConfig>) -> Unit)? = null,
    prefs: CollectionPrefs? = null,
    videoSaved: (Song) -> Boolean = { false },
    spellings: Map<String, String> = emptyMap(),
    onPlayNextSongs: ((List<Song>) -> Unit)? = null,
    onAddToQueueSongs: ((List<Song>) -> Unit)? = null,
    onAddToPlaylistSongs: ((List<Song>) -> Unit)? = null,
    onAddTagSongs: ((List<Song>) -> Unit)? = null,
    onCopyAsPrism: ((String, List<Song>) -> Unit)? = null,
    onToggleLibrary: (() -> Unit)? = null,
    inLibrary: Boolean = false,
    onChangeCover: (() -> Unit)? = null,
    shareTarget: ShareTarget? = null,
    shareCopyText: (String) -> Unit = SongLinks::toClipboard,
    onSetShowGenres: ((Boolean) -> Unit)? = null,
    onSetSongsOnly: ((Boolean) -> Unit)? = null,
    onSetShowAlbums: ((Boolean) -> Unit)? = null,
    onToggleLibraryPin: (() -> Unit)? = null,
    libraryPinned: Boolean = false,
    onHideFromLibrary: (() -> Unit)? = null,
    onMoveToFolder: (() -> Unit)? = null,
    onToggleExclusion: (() -> Unit)? = null,
    excluded: Boolean = false,
    onEditDetails: (() -> Unit)? = null,
    onAddSongs: (() -> Unit)? = null,
) {
    CollectionDetailScreen(
        kind = CollectionKind.ALBUM,
        id = albumId,
        initialTitle = initialTitle,
        tagPrefix = "album",
        load = { musicSource.album(albumId) },
        musicSource = musicSource,
        onPlaySongs = onPlaySongs,
        onPlayTapped = onPlayTapped,
        onShuffleSongs = onShuffleSongs,
        onNavigate = onNavigate,
        songActions = songActions,
        playingId = playingId,
        listening = listening,
        modifier = modifier,
        onSetHomeLayout = onSetHomeLayout,
        prefs = prefs,
        videoSaved = videoSaved,
        spellings = spellings,
        onPlayNextSongs = onPlayNextSongs,
        onAddToQueueSongs = onAddToQueueSongs,
        onAddToPlaylistSongs = onAddToPlaylistSongs,
        onAddTagSongs = onAddTagSongs,
        onCopyAsPrism = onCopyAsPrism,
        onToggleLibrary = onToggleLibrary,
        inLibrary = inLibrary,
        onChangeCover = onChangeCover,
        shareTargetOverride = shareTarget,
        shareCopyText = shareCopyText,
        onSetShowGenres = onSetShowGenres,
        onSetSongsOnly = onSetSongsOnly,
        onSetShowAlbums = onSetShowAlbums,
        onToggleLibraryPin = onToggleLibraryPin,
        libraryPinned = libraryPinned,
        onHideFromLibrary = onHideFromLibrary,
        onMoveToFolder = onMoveToFolder,
        onToggleExclusion = onToggleExclusion,
        excluded = excluded,
        onEditDetails = onEditDetails,
        onAddSongs = onAddSongs,
    )
}

@Composable
fun PlaylistScreen(
    playlistId: String,
    initialTitle: String = "",
    musicSource: MusicSource,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onNavigate: (Route) -> Unit,
    songActions: SongActions = SongActions.None,
    playlistsVersion: Int = 0,
    onRemoveFromPlaylist: ((playlistId: String, song: Song, setVideoId: String?, onRemoved: () -> Unit) -> Unit)? = null,
    onRenamePlaylist: ((playlistId: String, currentTitle: String) -> Unit)? = null,
    onDeletePlaylist: ((playlistId: String, currentTitle: String) -> Unit)? = null,
    /** The song playing (the button to find it in the list). */
    playingId: String? = null,
    /** This computer's music: the songs' genres for the genre chips. */
    listening: ListeningData = ListeningData.None,
    modifier: Modifier = Modifier,
    onPlayTapped: ((List<Song>, Int) -> Unit)? = null,
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    /** Opened on one genre's songs (a genre card on Home); the chips can show them all again. */
    initialGenre: String? = null,
    /** Saves Home's sections (Pin to Home); null hides the button. */
    onSetHomeLayout: ((List<com.prism.music.data.prefs.HomeSectionConfig>) -> Unit)? = null,
    prefs: CollectionPrefs? = null,
    videoSaved: (Song) -> Boolean = { false },
    spellings: Map<String, String> = emptyMap(),
    onPlayNextSongs: ((List<Song>) -> Unit)? = null,
    onAddToQueueSongs: ((List<Song>) -> Unit)? = null,
    onAddToPlaylistSongs: ((List<Song>) -> Unit)? = null,
    onAddTagSongs: ((List<Song>) -> Unit)? = null,
    onCopyAsPrism: ((String, List<Song>) -> Unit)? = null,
    onToggleLibrary: (() -> Unit)? = null,
    inLibrary: Boolean = false,
    onChangeCover: (() -> Unit)? = null,
    shareTarget: ShareTarget? = null,
    shareCopyText: (String) -> Unit = SongLinks::toClipboard,
    onSetShowGenres: ((Boolean) -> Unit)? = null,
    onSetSongsOnly: ((Boolean) -> Unit)? = null,
    onSetShowAlbums: ((Boolean) -> Unit)? = null,
    onToggleLibraryPin: (() -> Unit)? = null,
    libraryPinned: Boolean = false,
    onHideFromLibrary: (() -> Unit)? = null,
    onMoveToFolder: (() -> Unit)? = null,
    onToggleExclusion: (() -> Unit)? = null,
    excluded: Boolean = false,
    onEditDetails: (() -> Unit)? = null,
    onAddSongs: (() -> Unit)? = null,
    onMovePlaylistItem: ((playlistId: String, videoId: String, setVideoId: String, nextSetVideoId: String?, onDone: (Boolean, String?) -> Unit) -> Unit)? = null,
) {
    CollectionDetailScreen(
        kind = CollectionKind.PLAYLIST,
        id = playlistId,
        initialTitle = initialTitle,
        tagPrefix = "playlist",
        load = { musicSource.playlist(playlistId) },
        musicSource = musicSource,
        onPlaySongs = onPlaySongs,
        onPlayTapped = onPlayTapped,
        onShuffleSongs = onShuffleSongs,
        onNavigate = onNavigate,
        songActions = songActions,
        playlistsVersion = playlistsVersion,
        onRemoveFromPlaylist = onRemoveFromPlaylist,
        onRenamePlaylist = onRenamePlaylist,
        onDeletePlaylist = onDeletePlaylist,
        playingId = playingId,
        listening = listening,
        modifier = modifier,
        initialGenre = initialGenre,
        onSetHomeLayout = onSetHomeLayout,
        allowKeep = true,
        prefs = prefs,
        videoSaved = videoSaved,
        spellings = spellings,
        onPlayNextSongs = onPlayNextSongs,
        onAddToQueueSongs = onAddToQueueSongs,
        onAddToPlaylistSongs = onAddToPlaylistSongs,
        onAddTagSongs = onAddTagSongs,
        onCopyAsPrism = onCopyAsPrism,
        onToggleLibrary = onToggleLibrary,
        inLibrary = inLibrary,
        onChangeCover = onChangeCover,
        shareTargetOverride = shareTarget,
        shareCopyText = shareCopyText,
        onSetShowGenres = onSetShowGenres,
        onSetSongsOnly = onSetSongsOnly,
        onSetShowAlbums = onSetShowAlbums,
        onToggleLibraryPin = onToggleLibraryPin,
        libraryPinned = libraryPinned,
        onHideFromLibrary = onHideFromLibrary,
        onMoveToFolder = onMoveToFolder,
        onToggleExclusion = onToggleExclusion,
        excluded = excluded,
        onEditDetails = onEditDetails,
        onAddSongs = onAddSongs,
        onMovePlaylistItem = onMovePlaylistItem,
    )
}

/**
 * A playlist kept on this computer (Spotify's, B6, on its shelf): the playlist page as any other, its songs from [load]
 * and read again when [version] changes; nothing to rename, delete or remove (Spotify's own copy rules it).
 */
@Composable
fun LocalPlaylistScreen(
    playlistId: String,
    initialTitle: String = "",
    load: suspend () -> CollectionPage,
    version: Int,
    musicSource: MusicSource,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onNavigate: (Route) -> Unit,
    songActions: SongActions = SongActions.None,
    playingId: String? = null,
    listening: ListeningData = ListeningData.None,
    modifier: Modifier = Modifier,
    onPlayTapped: ((List<Song>, Int) -> Unit)? = null,
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    prefs: CollectionPrefs? = null,
    videoSaved: (Song) -> Boolean = { false },
    spellings: Map<String, String> = emptyMap(),
    onPlayNextSongs: ((List<Song>) -> Unit)? = null,
    onAddToQueueSongs: ((List<Song>) -> Unit)? = null,
    onAddToPlaylistSongs: ((List<Song>) -> Unit)? = null,
    onAddTagSongs: ((List<Song>) -> Unit)? = null,
    onCopyAsPrism: ((String, List<Song>) -> Unit)? = null,
    shareTarget: ShareTarget? = null,
    shareCopyText: (String) -> Unit = SongLinks::toClipboard,
    onSetShowGenres: ((Boolean) -> Unit)? = null,
    onSetSongsOnly: ((Boolean) -> Unit)? = null,
    onSetShowAlbums: ((Boolean) -> Unit)? = null,
) {
    CollectionDetailScreen(
        kind = CollectionKind.PLAYLIST, id = playlistId, initialTitle = initialTitle, tagPrefix = "playlist", load = load,
        musicSource = musicSource, onPlaySongs = onPlaySongs, onPlayTapped = onPlayTapped, onShuffleSongs = onShuffleSongs,
        onNavigate = onNavigate, songActions = songActions, playlistsVersion = version, playingId = playingId, listening = listening,
        modifier = modifier,
        prefs = prefs, videoSaved = videoSaved, spellings = spellings,
        onPlayNextSongs = onPlayNextSongs, onAddToQueueSongs = onAddToQueueSongs, onAddToPlaylistSongs = onAddToPlaylistSongs,
        onAddTagSongs = onAddTagSongs, onCopyAsPrism = onCopyAsPrism, shareTargetOverride = shareTarget, shareCopyText = shareCopyText,
        onSetShowGenres = onSetShowGenres, onSetSongsOnly = onSetSongsOnly, onSetShowAlbums = onSetShowAlbums,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CollectionDetailScreen(
    kind: CollectionKind,
    id: String,
    initialTitle: String,
    tagPrefix: String,
    load: suspend () -> CollectionPage,
    musicSource: MusicSource,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onNavigate: (Route) -> Unit,
    songActions: SongActions = SongActions.None,
    playlistsVersion: Int = 0,
    onRemoveFromPlaylist: ((playlistId: String, song: Song, setVideoId: String?, onRemoved: () -> Unit) -> Unit)? = null,
    onRenamePlaylist: ((playlistId: String, currentTitle: String) -> Unit)? = null,
    onDeletePlaylist: ((playlistId: String, currentTitle: String) -> Unit)? = null,
    playingId: String? = null,
    listening: ListeningData = ListeningData.None,
    modifier: Modifier = Modifier,
    onPlayTapped: ((List<Song>, Int) -> Unit)? = null,
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    initialGenre: String? = null,
    onSetHomeLayout: ((List<com.prism.music.data.prefs.HomeSectionConfig>) -> Unit)? = null,
    /** A YouTube playlist page can be kept downloaded (Keep downloaded); Spotify's shelf and albums can't. */
    allowKeep: Boolean = false,
    prefs: CollectionPrefs? = null,
    videoSaved: (Song) -> Boolean = { false },
    spellings: Map<String, String> = emptyMap(),
    onPlayNextSongs: ((List<Song>) -> Unit)? = null,
    onAddToQueueSongs: ((List<Song>) -> Unit)? = null,
    onAddToPlaylistSongs: ((List<Song>) -> Unit)? = null,
    onAddTagSongs: ((List<Song>) -> Unit)? = null,
    onCopyAsPrism: ((String, List<Song>) -> Unit)? = null,
    onToggleLibrary: (() -> Unit)? = null,
    inLibrary: Boolean = false,
    onChangeCover: (() -> Unit)? = null,
    shareTargetOverride: ShareTarget? = null,
    shareCopyText: (String) -> Unit = SongLinks::toClipboard,
    onSetShowGenres: ((Boolean) -> Unit)? = null,
    onSetSongsOnly: ((Boolean) -> Unit)? = null,
    onSetShowAlbums: ((Boolean) -> Unit)? = null,
    onToggleLibraryPin: (() -> Unit)? = null,
    libraryPinned: Boolean = false,
    onHideFromLibrary: (() -> Unit)? = null,
    onMoveToFolder: (() -> Unit)? = null,
    onToggleExclusion: (() -> Unit)? = null,
    excluded: Boolean = false,
    onEditDetails: (() -> Unit)? = null,
    onAddSongs: (() -> Unit)? = null,
    onMovePlaylistItem: ((playlistId: String, videoId: String, setVideoId: String, nextSetVideoId: String?, onDone: (Boolean, String?) -> Unit) -> Unit)? = null,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val spacing = PrismDesktopTheme.spacing
    val settings = PrismDesktopTheme.settings
    val settingsRepo = LocalSettingsRepository.current
    val offline = LocalOffline.current
    val skips: Set<String> by (offline?.downloads?.skips?.collectAsState() ?: remember { mutableStateOf(emptySet<String>()) })
    val downloadsMap: Map<String, desktop.offline.DownloadInfo> by (
        offline?.downloads?.downloads?.collectAsState()
            ?: remember { mutableStateOf(emptyMap<String, desktop.offline.DownloadInfo>()) }
        )
    val dedupController = LocalDedup.current

    var retryTick by remember { mutableIntStateOf(0) }
    var uiState by remember(id, kind, musicSource) { mutableStateOf<CollectionUiState>(CollectionUiState.Loading) }

    LaunchedEffect(id, kind, musicSource, retryTick, playlistsVersion) {
        // Read again (a song removed, a rename) with the list left where it is.
        if (uiState !is CollectionUiState.Ready) uiState = CollectionUiState.Loading
        uiState = loadResult { load() }
            .fold(
                onSuccess = { CollectionUiState.Ready(it) },
                onFailure = { CollectionUiState.Error(desktop.offline.offlineErrorMessage(it, "Could not load ${kind.name.lowercase()}")) },
            )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = spacing.xl, vertical = spacing.md)
            .testTag("screen_$tagPrefix"),
    ) {
        when (val state = uiState) {
            CollectionUiState.Loading -> {
                ScreenLoadingState(
                    label = if (initialTitle.isNotBlank()) tr(R.string.d_loading_named, initialTitle) else tr(R.string.d_loading),
                    tag = "${tagPrefix}_loading",
                    modifier = Modifier.weight(1f),
                )
            }

            is CollectionUiState.Error -> {
                ScreenErrorState(
                    title = if (kind == CollectionKind.ALBUM) tr(R.string.d_collection_album_error) else tr(R.string.d_collection_playlist_error),
                    message = state.message,
                    onRetry = { retryTick++ },
                    tag = "${tagPrefix}_error",
                    retryTag = "${tagPrefix}_retry",
                    modifier = Modifier.weight(1f),
                )
            }

            is CollectionUiState.Ready -> {
                val page = state.page
                if (page.songs.isEmpty() && page.title.isBlank()) {
                    ScreenEmptyState(
                        title = if (kind == CollectionKind.ALBUM) tr(R.string.d_collection_album_not_found) else tr(R.string.d_collection_playlist_empty),
                        tag = "${tagPrefix}_empty",
                        modifier = Modifier.weight(1f),
                    )
                    return@Column
                }

                val pageId = page.id.ifBlank { id }
                val pageTitle = page.title.ifBlank { initialTitle }
                val isAlbum = kind == CollectionKind.ALBUM
                val sortKey = if (isAlbum) null else collectionSortKeyForPlaylist(pageId)
                val resolvedPrefs = rememberCollectionPrefs(prefs)
                val controls = remember(pageId, sortKey, resolvedPrefs) {
                    CollectionControlsState(
                        sortKey = sortKey,
                        prefs = resolvedPrefs,
                        initialGenre = initialGenre,
                        initialShowGenres = settings.behavior.playlistGenres,
                        initialSongsOnly = settings.behavior.playlistSongsOnly,
                        initialShowAlbums = settings.view.downloadsAlbums,
                    )
                }
                // The settings' switches stay live (Library's Settings pages and tests can change them).
                LaunchedEffect(settings.behavior.playlistGenres) {
                    if (controls.showGenres != settings.behavior.playlistGenres) {
                        controls.showGenres = settings.behavior.playlistGenres
                        if (!controls.showGenres) {
                            controls.genreFilter = null
                            if (controls.groupByGenre) controls.toggleGroupByGenre()
                        }
                    }
                }
                LaunchedEffect(settings.behavior.playlistSongsOnly) {
                    if (controls.songsOnly != settings.behavior.playlistSongsOnly) controls.songsOnly = settings.behavior.playlistSongsOnly
                }
                LaunchedEffect(settings.view.downloadsAlbums) {
                    if (controls.showAlbums != settings.view.downloadsAlbums) controls.showAlbums = settings.view.downloadsAlbums
                }
                fun setShowGenres(on: Boolean) {
                    controls.showGenres = on
                    if (!on) {
                        controls.genreFilter = null
                        if (controls.groupByGenre) controls.toggleGroupByGenre()
                    }
                    settingsRepo?.setPlaylistGenres(on)
                    onSetShowGenres?.invoke(on)
                }
                fun setSongsOnly(on: Boolean) {
                    controls.songsOnly = on
                    settingsRepo?.setPlaylistSongsOnly(on)
                    onSetSongsOnly?.invoke(on)
                }
                fun setShowAlbums(on: Boolean) {
                    controls.showAlbums = on
                    settingsRepo?.setDownloadsAlbums(on)
                    onSetShowAlbums?.invoke(on)
                }

                // A reorder made here lives optimistically in the page until a reload replaces the page.
                var reordered by remember(pageId, page.songs) { mutableStateOf<List<Song>?>(null) }
                val songs = reordered ?: page.songs
                val genresOn = kind == CollectionKind.PLAYLIST && (initialGenre != null || songs.size > 1 && controls.showGenres)
                val canKeepPlaylist = kind == CollectionKind.PLAYLIST && allowKeep && PlaylistDownloads.canKeep(pageId) && offline?.kept != null
                val keptNow = canKeepPlaylist && PlaylistDownloads.keepKey(pageId) in settings.behavior.keptPlaylists
                LaunchedEffect(pageId, page.songs, keptNow) {
                    if (kind == CollectionKind.PLAYLIST) offline?.kept?.fromPage(pageId, page.songs)
                }
                val skippedCount = remember(page.songs, skips) { page.songs.count { PlaylistDownloads.isSkipped(it.id, skips, emptyMap()) } }
                LaunchedEffect(songs, genresOn) {
                    if (!genresOn) {
                        controls.genreFilter = null
                        controls.genres = emptyMap()
                        return@LaunchedEffect
                    }
                    var found = emptyMap<String, String>()
                    listening.genres(songs) { batch ->
                        found = found + batch
                        controls.genres = found
                    }
                }
                LaunchedEffect(songs.size == 1) { if (songs.size == 1) controls.genreFilter = null }

                val explicit = settings.behavior.explicitContent
                val pageMark = if (settings.view.playingInPageColor) desktop.ui.theme.rememberPageColor(page.thumbnail) else null
                val kindChips = remember(songs, videoSaved) { desktop.ui.offline.DownloadKind.worthShowing(songs, videoSaved) }
                LaunchedEffect(kindChips) {
                    if (!kindChips && controls.downloadKind != desktop.ui.offline.DownloadKind.ALL) {
                        controls.downloadKind = desktop.ui.offline.DownloadKind.ALL
                    }
                }
                val sortable = !isAlbum && songs.size > 1
                val canFilterSongsOnly = !isAlbum
                val showGenres = kind == CollectionKind.PLAYLIST && controls.showGenres
                val genreCounts = remember(songs, controls.genres, controls.songsOnly) {
                    collectionGenreCounts(songs, controls.songsOnly, controls::genresOf)
                }
                val shownSongs = remember(
                    songs, controls.query, controls.sort, controls.genreFilter, controls.songsOnly,
                    controls.downloadKind, controls.genres, explicit, spellings, videoSaved,
                ) {
                    visibleCollectionSongs(songs, controls, explicit, videoSaved, spellings)
                }
                val dedupScope = if (kind == CollectionKind.ALBUM) DedupScope.ALBUMS else DedupScope.PLAYLISTS
                var expandedDedup by remember(pageId) { mutableStateOf(emptySet<String>()) }
                val dedup = rememberDedupList(shownSongs, dedupScope, expanded = expandedDedup)
                val dedupOutdated = rememberDedupOutdated(dedupController)
                var dedupSheet by remember { mutableStateOf(false) }
                val dedupQueueForPlay = remember(shownSongs, dedup) { dedup.queue(shownSongs.filter { !it.unavailable }) }

                val hasDedupOverride = settings.behavior.dedup.overrides.split(',').any { it.startsWith("${dedupScope.setting}:") }

                // Mix it yourself (B21): transitions between a playlist's songs in its own order, when configured.
                val mixItYourself = desktop.ui.mix.LocalMixItYourself.current
                var transitionOpen by remember { mutableStateOf<desktop.ui.mix.TransitionPair?>(null) }
                if (mixItYourself != null) transitionOpen?.let { p -> desktop.ui.mix.TransitionEditorDialog(p, mixItYourself) { transitionOpen = null } }
                val transitionList = id.takeIf { it.isNotBlank() && kind == CollectionKind.PLAYLIST && mixItYourself != null }
                fun transitionAction(song: Song): (() -> Unit)? = transitionList?.let { pid ->
                    page.songs.getOrNull(page.songs.indexOf(song) + 1)
                        ?.takeIf { !it.isLive && !it.isEpisode && !song.isLive && !song.isEpisode }
                        ?.let { next -> { transitionOpen = desktop.ui.mix.TransitionPair(pid, song, next) } }
                }

                // Select many.
                val selection = remember(pageId) { SongSelection() }
                val selectScope = remember(pageId) { SelectScope() }
                val removeCallback = onRemoveFromPlaylist
                val selectionRemover: SelectionRemover? =
                    if (kind == CollectionKind.PLAYLIST && page.owned && removeCallback != null) {
                        SelectionRemover(pageTitle, asks = true) { picked ->
                            val targetPlaylistId = page.playlistId?.ifBlank { null } ?: page.id.ifBlank { id }
                            picked.forEach { song ->
                                removeCallback(targetPlaylistId, song, page.setVideoIds[song.id]) { retryTick++ }
                            }
                        }
                    } else null

                // Rearranging an owned YouTube playlist (#140 phone parity).
                var rearranging by remember(pageId) { mutableStateOf(false) }
                var rearrangeUndo by remember(pageId) { mutableStateOf<Pair<String, () -> Unit>?>(null) }
                LaunchedEffect(rearrangeUndo) {
                    if (rearrangeUndo != null) {
                        delay(8_000)
                        rearrangeUndo = null
                    }
                }
                LaunchedEffect(controls.songsOnly) { if (controls.songsOnly && rearranging) rearranging = false }
                val rearrangeBase = kind == CollectionKind.PLAYLIST && page.owned && songs.size > 1 && !controls.songsOnly

                fun reorderTo(order: List<Song>): Boolean {
                    val before = reordered ?: page.songs
                    val moved = movedSong(before, order) ?: return false
                    reordered = order
                    val move = onMovePlaylistItem
                    if (move == null) return true
                    val at = order.indexOfFirst { it.id == moved.id }
                    val successor = order.getOrNull(at + 1)
                    val slot = page.setVideoIds[moved.id]
                    val next = successor?.let { page.setVideoIds[it.id] }
                    if (slot == null || successor != null && next == null) {
                        reordered = before
                        songActions.onMessage(tr(R.string.couldn_t_move_it_here_open))
                        return false
                    }
                    var syncDone = false
                    var syncFailed = false
                    move(pageId, moved.id, slot, next) { ok, why ->
                        syncDone = true
                        if (!ok) {
                            syncFailed = true
                            val now = reordered ?: page.songs
                            val k = now.indexOfFirst { it.id == moved.id }
                            if (k >= 0) {
                                val fixed = now.toMutableList().apply {
                                    removeAt(k)
                                    add(before.indexOfFirst { it.id == moved.id }.coerceIn(0, size), moved)
                                }
                                reordered = fixed
                                songActions.onMessage(
                                    if (why != null) tr(R.string.couldn_t_move_it, why) else tr(R.string.try_again_in_a_moment),
                                )
                            }
                        }
                    }
                    return !(syncDone && syncFailed)
                }
                fun moveSong(songId: String, to: Int) {
                    val current = reordered ?: page.songs
                    val from = current.indexOfFirst { it.id == songId }
                    if (from < 0) return
                    val after = moveSongTo(current, songId, to) ?: return
                    if (!reorderTo(after)) return
                    rearrangeUndo = tr(R.string.moved, current[from].title) to {
                        moveSongTo(reordered ?: page.songs, songId, from)?.let { reorderTo(it) }
                    }
                }
                fun startRearranging() {
                    when (rearrangeBlock(
                        canEdit = kind == CollectionKind.PLAYLIST && page.owned,
                        smart = false,
                        songs = songs,
                        songsOnly = controls.songsOnly,
                        loadingMore = false,
                        youtubePlaylist = true,
                    )) {
                        RearrangeBlock.DUPLICATES -> songActions.onMessage(tr(R.string.this_playlist_has_a_song_in))
                        RearrangeBlock.LOADING_MORE -> songActions.onMessage(tr(R.string.wait_a_moment_the_rest_of))
                        RearrangeBlock.NONE -> {
                            controls.resetForRearrange()
                            selection.clear()
                            rearranging = true
                        }
                        else -> Unit
                    }
                }

                // Share target.
                val ownPageArt = desktop.data.extras.OwnCovers.shared?.let { c ->
                    if (kind == CollectionKind.ALBUM) c.albumArt(pageId, page.thumbnail) else c.playlistArt(pageId, page.thumbnail)
                } ?: page.thumbnail
                val shareTarget = shareTargetOverride ?: collectionShareTarget(
                    type = if (isAlbum) ShareCollectionType.ALBUM else ShareCollectionType.PLAYLIST,
                    id = pageId,
                    title = pageTitle,
                    subtitle = page.subtitle,
                    artists = page.artists.map { it.name },
                    releaseKind = page.releaseKind,
                    art = ownPageArt,
                    owned = page.owned,
                    privacy = page.privacy,
                    songs = songs,
                )
                var sharing by remember { mutableStateOf(false) }
                var selectionShareTarget by remember { mutableStateOf<ShareTarget?>(null) }

                // Downloads state for the menu's Download/Remove downloads.
                val downloadable = remember(songs) { songs.filter { !it.unavailable } }
                val allDownloaded = remember(downloadable, downloadsMap, skips) {
                    downloadable.isNotEmpty() && PlaylistDownloads.allDownloaded(downloadable, skips, emptyMap()) {
                        downloadsMap[it]?.state == DownloadState.DONE
                    }
                }

                // Genre grouping and item positions for "Go to the playing song".
                val grouped = controls.groupByGenre && showGenres
                val genreSections = remember(shownSongs, controls.genres, grouped) {
                    if (!grouped) emptyList()
                    else shownSongs
                        .flatMap { s -> controls.genresOf(s.id).ifEmpty { listOf(tr(R.string.sorting)) }.map { it to s } }
                        .groupBy({ it.first }, { it.second })
                        .toList()
                        .sortedByDescending { it.second.size }
                }
                val sortMenuOpen = remember { mutableStateOf(false) }
                var playlistMenuOpen by remember { mutableStateOf(false) }

                // Layout: compute the exact LazyColumn index of each song row.
                val dedupLines = if (rearranging) emptyList() else dedup.lines
                val rowSongs = if (rearranging) songs else if (grouped) shownSongs else dedupLines.map { it.song }
                val selectableSongs = rowSongs
                SideEffect {
                    selectScope.songs = selectableSongs
                    selectScope.remover = if (rearranging) null else selectionRemover
                }
                LaunchedEffect(pageId, controls.query, controls.sort, controls.genreFilter, controls.groupByGenre,
                    controls.songsOnly, controls.downloadKind, rearranging) {
                    selection.clear()
                }
                val selectIndexById = remember(selectableSongs) {
                    buildMap { selectableSongs.forEachIndexed { i, s -> if (s.id !in this) put(s.id, i) } }
                }
                val showSearch = songs.isNotEmpty() && !rearranging
                val showSortButton = !rearranging && (sortable || (canFilterSongsOnly && songs.isNotEmpty()))
                val showControls = showSearch || showSortButton
                var prelude = 1 // header
                if (!rearranging) {
                    if (dedup.enabled && dedupOutdated) prelude++
                    if (showControls) prelude++
                    if (kindChips) prelude++
                    prelude++ // genres item is always present
                } else {
                    prelude++ // rearrange top bar
                }
                val songPositions: Map<String, Int> = remember(
                    rowSongs, grouped, genreSections, prelude, rearranging,
                ) {
                    buildMap {
                        if (rearranging || !grouped) {
                            rowSongs.forEachIndexed { i, s -> if (s.id !in this) put(s.id, prelude + i) }
                        } else {
                            var at = prelude
                            genreSections.forEach { (_, secSongs) ->
                                at++ // genre header item
                                secSongs.forEach { s ->
                                    if (s.id !in this) put(s.id, at)
                                    at++
                                }
                            }
                        }
                    }
                }
                // Selection bar callbacks.
                val selectionBar: @Composable () -> Unit = {
                    if (selection.selecting) {
                        SelectionBar(
                            selection = selection,
                            modifier = Modifier.padding(vertical = 4.dp),
                            likedIds = songActions.likedIds,
                            downloaded = { s -> downloadsMap[s.id]?.state == DownloadState.DONE },
                            onPlayNext = onPlayNextSongs,
                            onAddToQueue = onAddToQueueSongs,
                            onAddToPlaylist = onAddToPlaylistSongs,
                            onAddTag = onAddTagSongs,
                            onSetLiked = if (songActions.enabled) {
                                { list, like ->
                                    list.forEach { s ->
                                        if ((s.id in songActions.likedIds) != like) songActions.onToggleLike(s)
                                    }
                                }
                            } else null,
                            onDownload = if (offline != null) {
                                { list, get ->
                                    if (get) offline.downloads.downloadAll(list)
                                    else offline.downloads.removeMany(list.map { it.id })
                                }
                            } else null,
                            onShare = { list ->
                                selectionShareTarget = shareTarget.copy(
                                    title = pageTitle,
                                    subtitle = trp(R.plurals.n_songs, list.size, list.size),
                                    url = null,
                                    songs = list,
                                    playlistId = null,
                                    privacy = null,
                                )
                            },
                            onCopy = { list ->
                                shareCopyText(SelectionPlan.copyText(list, settings.shareYoutubeLinks))
                            },
                            youtubeLinks = settings.shareYoutubeLinks,
                        )
                    }
                }

                val list = rememberLazyListState()
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(Modifier.fillMaxSize().testTag("${tagPrefix}_list"), list) {
                        item(contentType = "header") {
                            Column {
                                val hero = when (kind) {
                                    CollectionKind.ALBUM -> settings.fullWidthPictures == com.prism.music.data.prefs.FullWidthPictures.ALBUMS_AND_PLAYLISTS
                                    CollectionKind.PLAYLIST -> settings.fullWidthPictures != com.prism.music.data.prefs.FullWidthPictures.OFF
                                }
                                val details: @Composable (Modifier) -> Unit = { m ->
                                    Column(modifier = m, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        val eyebrow = when (kind) {
                                            CollectionKind.ALBUM -> (page.releaseKind ?: tr(R.string.album)).uppercase()
                                            CollectionKind.PLAYLIST -> tr(R.string.playlist).uppercase()
                                        }
                                        Text(eyebrow, style = MaterialTheme.typography.labelSmall, color = colors.sectionEyebrow)
                                        Text(
                                            text = pageTitle,
                                            style = MaterialTheme.typography.displaySmall,
                                            color = colors.material.onSurface,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.testTag("${tagPrefix}_title"),
                                        )

                                        if (kind == CollectionKind.ALBUM && page.artists.isNotEmpty()) {
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                page.artists.forEachIndexed { idx, artist ->
                                                    val label = if (idx < page.artists.lastIndex) "${artist.name}," else artist.name
                                                    val artistId = artist.id
                                                    Text(
                                                        text = label,
                                                        style = MaterialTheme.typography.titleMedium,
                                                        color = if (!artistId.isNullOrBlank()) colors.material.primary else colors.material.onSurfaceVariant,
                                                        modifier = if (!artistId.isNullOrBlank()) {
                                                            Modifier
                                                                .clickable { onNavigate(Route.Artist(artistId, artist.name)) }
                                                                .testTag("${tagPrefix}_artist_$artistId")
                                                        } else Modifier,
                                                    )
                                                }
                                            }
                                        } else if (page.subtitle.isNotBlank()) {
                                            Text(
                                                text = page.subtitle,
                                                style = MaterialTheme.typography.titleMedium,
                                                color = colors.material.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }

                                        val metaParts = buildList {
                                            if (page.secondSubtitle.isNotBlank()) add(page.secondSubtitle)
                                            if (page.songs.isNotEmpty() && !page.secondSubtitle.contains("song", ignoreCase = true)) {
                                                add(trp(R.plurals.n_songs, page.songs.size))
                                            }
                                        }
                                        if (metaParts.isNotEmpty()) {
                                            Text(
                                                text = metaParts.joinToString(" · "),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.material.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }

                                        val description = page.description
                                        if (!description.isNullOrBlank()) {
                                            Text(
                                                text = description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.material.onSurfaceVariant,
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }

                                        Spacer(Modifier.height(6.dp))

                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            PrimaryActionButton(
                                                label = tr(R.string.widget_play),
                                                icon = PrismIcons.Play,
                                                enabled = dedupQueueForPlay.isNotEmpty(),
                                                onClick = { onPlaySongs(dedupQueueForPlay, 0) },
                                                tag = "${tagPrefix}_play",
                                                outlined = settings.shapes.playOutlined,
                                            )
                                            SecondaryActionButton(
                                                label = tr(R.string.shuffle),
                                                icon = PrismIcons.Shuffle,
                                                enabled = dedupQueueForPlay.isNotEmpty(),
                                                onClick = { onShuffleSongs?.invoke(dedupQueueForPlay) ?: onPlaySongs(dedupQueueForPlay.shuffled(), 0) },
                                                tag = "${tagPrefix}_shuffle",
                                            )
                                            desktop.ui.extras.ChangePictureButton(
                                                if (kind == CollectionKind.ALBUM) desktop.ui.extras.CoverTarget.album(pageId, pageTitle, page.thumbnail)
                                                else desktop.ui.extras.CoverTarget.playlist(pageId, pageTitle, page.thumbnail),
                                                songActions.onMessage,
                                            )
                                            desktop.ui.offline.DownloadListButton(downloadable, if (canKeepPlaylist) pageId else null, "${tagPrefix}_download")
                                            if (onSetHomeLayout != null && pageTitle.isNotBlank()) {
                                                val pin = OwnSections.pinFor(kind == CollectionKind.ALBUM, id, pageTitle, page.thumbnail)
                                                val pinned = settings.home.layout.any { it.key == pin.key }
                                                SecondaryActionButton(
                                                    label = tr(if (pinned) R.string.unpin_from_home else R.string.pin_to_home),
                                                    icon = PhoneIcons.named("Pin", filled = pinned),
                                                    onClick = { onSetHomeLayout(OwnSections.togglePin(settings.home.layout, pin)) },
                                                    tag = "${tagPrefix}_pin",
                                                )
                                            }
                                            SecondaryActionButton(
                                                label = tr(R.string.share),
                                                icon = PhoneIcons.named("Share"),
                                                onClick = { sharing = true },
                                                tag = "${tagPrefix}_share",
                                            )
                                            val hasMenu = true
                                            if (hasMenu) {
                                                val menuTag = if (kind == CollectionKind.PLAYLIST) "playlist_menu" else "${tagPrefix}_menu"
                                                Box {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(38.dp)
                                                            .clip(shapes.pill)
                                                            .border(1.dp, colors.chipBorder, shapes.pill)
                                                            .background(colors.tileSurface)
                                                            .clickable { playlistMenuOpen = true }
                                                            .testTag(menuTag),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        Icon(
                                                            imageVector = PrismIcons.MoreVert,
                                                            contentDescription = tr(R.string.d_playlist_options),
                                                            tint = colors.material.onSurface,
                                                            modifier = Modifier.size(18.dp),
                                                        )
                                                    }
                                                    val pinConfig = OwnSections.pinFor(kind == CollectionKind.ALBUM, id, pageTitle, ownPageArt)
                                                    PlayActionsMenu(
                                                        expanded = playlistMenuOpen,
                                                        onDismiss = { playlistMenuOpen = false },
                                                        onPlay = if (dedupQueueForPlay.isNotEmpty()) ({ onPlaySongs(dedupQueueForPlay, 0) }) else null,
                                                        onShuffle = if (dedupQueueForPlay.isNotEmpty()) ({ onShuffleSongs?.invoke(dedupQueueForPlay) ?: onPlaySongs(dedupQueueForPlay.shuffled(), 0) }) else null,
                                                        onPlayNext = onPlayNextSongs?.let { f -> { f(dedupQueueForPlay) } },
                                                        onAddToQueue = onAddToQueueSongs?.let { f -> { f(dedupQueueForPlay) } },
                                                        onAddToPlaylist = onAddToPlaylistSongs?.let { f -> { f(dedupQueueForPlay) } },
                                                        onCopyAsPrism = onCopyAsPrism?.let { f -> { f(pageTitle, songs) } },
                                                        pinToHome = onSetHomeLayout?.let { set ->
                                                            PlayPinAction(
                                                                layout = settings.home.layout,
                                                                config = pinConfig,
                                                                onSetLayout = set,
                                                                canTile = OwnSections.canTile(pinConfig.key),
                                                            )
                                                        },
                                                        onChangeCover = onChangeCover,
                                                        onDownload = if (offline != null && downloadable.isNotEmpty()) {
                                                            {
                                                                if (allDownloaded) {
                                                                    offline.downloads.removeMany(downloadable.map { it.id })
                                                                    if (keptNow) offline.keepPlaylist(pageId, false)
                                                                } else {
                                                                    offline.downloads.downloadAll(downloadable)
                                                                }
                                                            }
                                                        } else null,
                                                        allDownloaded = allDownloaded,
                                                        onToggleKeepDownloaded = if (canKeepPlaylist) {
                                                            { offline?.keepPlaylist(pageId, !keptNow) }
                                                        } else null,
                                                        keptDownloaded = keptNow,
                                                        share = shareTarget,
                                                        onShareDialog = { sharing = true },
                                                        copyText = shareCopyText,
                                                        onToggleLibrary = onToggleLibrary,
                                                        inLibrary = inLibrary,
                                                        onRearrange = if (rearrangeBase) ({ startRearranging() }) else null,
                                                        onAddSongs = onAddSongs,
                                                        onEditDetails = when {
                                                            onEditDetails != null -> onEditDetails
                                                            kind == CollectionKind.PLAYLIST && page.owned && onRenamePlaylist != null -> {
                                                                { if (songActions.signedIn) onRenamePlaylist(pageId, pageTitle) else songActions.onSignIn() }
                                                            }
                                                            else -> null
                                                        },
                                                        editDetailsLabel = when {
                                                            kind == CollectionKind.PLAYLIST && page.owned && onEditDetails == null && onRenamePlaylist != null -> {
                                                                if (songActions.signedIn) tr(R.string.rename) else tr(R.string.d_playlist_sign_in_to_rename)
                                                            }
                                                            else -> null
                                                        },
                                                        editDetailsTag = if (kind == CollectionKind.PLAYLIST && onEditDetails == null) "playlist_menu_rename" else "collection_menu_edit_details",
                                                        onDelete = if (kind == CollectionKind.PLAYLIST && page.owned && onDeletePlaylist != null) {
                                                            { if (songActions.signedIn) onDeletePlaylist(pageId, pageTitle) else songActions.onSignIn() }
                                                        } else null,
                                                        deleteLabel = if (kind == CollectionKind.PLAYLIST && page.owned && onDeletePlaylist != null && !songActions.signedIn) {
                                                            tr(R.string.d_playlist_sign_in_to_delete)
                                                        } else null,
                                                        deleteTag = if (kind == CollectionKind.PLAYLIST) "playlist_menu_delete" else "collection_menu_delete",
                                                        keepTag = if (kind == CollectionKind.PLAYLIST) "playlist_menu_keep" else "collection_menu_keep",
                                                        onExclusions = onToggleExclusion,
                                                        excluded = excluded,
                                                        onToggleLibraryPin = onToggleLibraryPin,
                                                        libraryPinned = libraryPinned,
                                                        onHideFromLibrary = onHideFromLibrary,
                                                        onMoveToFolder = onMoveToFolder,
                                                        onDedupManager = dedupController?.let { { dedupSheet = true } },
                                                        menuTag = if (kind == CollectionKind.PLAYLIST) "playlist_menu_popup" else "${tagPrefix}_menu_popup",
                                                    )
                                                }
                                            }
                                        }
                                        if (keptNow || skippedCount > 0) Row(
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            if (keptNow) Text(
                                                text = tr(R.string.new_songs_here_will_download),
                                                style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
                                                modifier = Modifier.testTag("${tagPrefix}_kept_state"),
                                            )
                                            if (skippedCount > 0) Text(
                                                text = tr(R.string.n_skipped, skippedCount),
                                                style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
                                                modifier = Modifier.testTag("${tagPrefix}_skipped_count"),
                                            )
                                        }
                                    }
                                }
                                if (hero) {
                                    Box(Modifier.fillMaxWidth().height(300.dp).clip(shapes.card).testTag("${tagPrefix}_hero")) {
                                        CoverArt(
                                            thumbnail = ownPageArt,
                                            seedKey = page.id.ifBlank { page.title },
                                            shape = RectangleShape,
                                            modifier = Modifier.fillMaxSize()
                                                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                                                .drawWithContent {
                                                    drawContent()
                                                    drawRect(Brush.verticalGradient(0.55f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
                                                },
                                            contentDescription = page.title,
                                        )
                                    }
                                    Spacer(Modifier.height(12.dp))
                                    details(Modifier.fillMaxWidth())
                                } else {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                                        verticalAlignment = Alignment.Bottom,
                                    ) {
                                        CoverArt(
                                            thumbnail = ownPageArt,
                                            seedKey = page.id.ifBlank { page.title },
                                            shape = shapes.card,
                                            modifier = Modifier.size(188.dp).testTag("${tagPrefix}_cover"),
                                            contentDescription = page.title,
                                        )
                                        details(Modifier.weight(1f))
                                    }
                                }
                                Spacer(Modifier.height(spacing.lg))
                            }
                        }

                        if (rearranging) {
                            item(key = "rearrange_bar") {
                                RearrangeTopBar(onDone = {
                                    rearranging = false
                                    rearrangeUndo = null
                                    selection.clear()
                                })
                            }
                            itemsIndexed(songs, key = { i, s -> "r:${s.id}:$i" }) { idx, song ->
                                CollectionTrackRow(
                                    index = idx,
                                    song = song,
                                    showIndex = true,
                                    showCover = kind == CollectionKind.PLAYLIST,
                                    listSize = songs.size,
                                    onClick = {
                                        val playIdx = dedupQueueForPlay.indexOfFirst { it.id == song.id }
                                        if (playIdx >= 0) (onPlayTapped ?: onPlaySongs)(dedupQueueForPlay, playIdx)
                                    },
                                    onArtistClick = { ref ->
                                        ref.id?.takeIf { it.isNotBlank() }?.let { aid -> onNavigate(Route.Artist(aid, ref.name)) }
                                    },
                                    songActions = songActions,
                                    onRemoveFromPlaylist = removeActionFor(song, kind, page, id, removeCallback) { retryTick++ },
                                    onTransition = transitionAction(song),
                                    playingMark = pageMark?.takeIf { song.id == playingId },
                                    showAlbum = controls.showAlbums,
                                    selection = selection,
                                    selectIndex = selectIndexById[song.id] ?: idx,
                                    selectableSongs = selectableSongs,
                                    selectScope = selectScope,
                                    reordering = true,
                                    canMoveUp = idx > 0,
                                    canMoveDown = idx < songs.lastIndex,
                                    onMoveUp = { moveSong(song.id, idx - 1) },
                                    onMoveDown = { moveSong(song.id, idx + 1) },
                                    extraActions = buildList {
                                        val current = reordered ?: page.songs
                                        val at = current.indexOfFirst { it.id == song.id }
                                        if (at > 0) add(SongMenuExtra(tr(R.string.move_to_top), { moveSong(song.id, 0) }, tag = "song_menu_move_top"))
                                        if (at in 0 until current.lastIndex) add(SongMenuExtra(tr(R.string.move_to_bottom), { moveSong(song.id, current.lastIndex) }, tag = "song_menu_move_bottom"))
                                    },
                                    modifier = Modifier.padding(bottom = if (idx < songs.lastIndex) 6.dp else 0.dp).testTag("${tagPrefix}_track_${song.id}"),
                                )
                            }
                        } else {
                            if (dedup.enabled && dedupOutdated) {
                                item(key = "dedup_outdated") {
                                    DedupOutdatedLine(enabled = true, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
                                }
                            }
                            if (showControls) {
                                item(key = "controls") {
                                    CollectionControlsBar(
                                        query = controls.query,
                                        onQueryChange = { controls.query = it },
                                        searchHint = if (isAlbum) tr(R.string.search_in_album) else tr(R.string.search_in, pageTitle),
                                        showSearch = showSearch,
                                        showSearchField = showSearch,
                                        showSortButton = showSortButton,
                                        sortActive = controls.sort != CollectionSort.DEFAULT || controls.groupByGenre || controls.songsOnly,
                                        sortMenuExpanded = sortMenuOpen.value,
                                        onOpenSort = { sortMenuOpen.value = true },
                                        onDismissSort = { sortMenuOpen.value = false },
                                        sortMenu = {
                                            CollectionSortMenuContent(
                                                sortable = sortable,
                                                isDownloads = false,
                                                showGenres = showGenres,
                                                currentSort = controls.sort,
                                                onPickSort = controls::pickSort,
                                                groupByGenre = controls.groupByGenre,
                                                onToggleGroupByGenre = { controls.toggleGroupByGenre() },
                                                onToggleShowGenres = { setShowGenres(!controls.showGenres) },
                                                canFilterSongsOnly = canFilterSongsOnly,
                                                songsOnly = controls.songsOnly,
                                                onToggleSongsOnly = { setSongsOnly(!controls.songsOnly) },
                                                showAlbums = controls.showAlbums,
                                                onToggleShowAlbums = { setShowAlbums(!controls.showAlbums) },
                                                dedupEnabled = dedup.enabled,
                                                hasDedupOverride = hasDedupOverride,
                                                onToggleDedup = { dedupController?.setOverride(dedupScope, !dedup.enabled) },
                                                onInheritDedup = { dedupController?.setOverride(dedupScope, null) },
                                                onClose = { sortMenuOpen.value = false },
                                            )
                                        },
                                    )
                                }
                            }
                            if (kindChips) {
                                item(key = "download_kinds") {
                                    DownloadKindChips(controls.downloadKind, { controls.downloadKind = it })
                                }
                            }
                            // Always there (even empty) so the list layout below stays stable.
                            item(contentType = "genres") {
                                if (genresOn) {
                                    CollectionGenreChips(
                                        counts = genreCounts,
                                        picked = controls.genreFilter,
                                        tagPrefix = tagPrefix,
                                        forced = initialGenre != null,
                                        onPick = { controls.genreFilter = it },
                                    )
                                }
                            }

                            if (songs.isEmpty()) {
                                item {
                                    ScreenEmptyState(
                                        title = if (isAlbum) tr(R.string.d_collection_album_no_tracks) else tr(R.string.d_collection_playlist_no_tracks),
                                        tag = "${tagPrefix}_empty",
                                        modifier = Modifier.fillMaxWidth().height(180.dp),
                                    )
                                }
                            } else if (shownSongs.isEmpty()) {
                                item {
                                    val songsOnlyEmpty = controls.songsOnly && songs.filter { !it.isVideo }.isEmpty()
                                    ScreenEmptyState(
                                        title = if (controls.query.isNotBlank()) tr(R.string.no_matches) else if (songsOnlyEmpty) tr(R.string.playlist_no_songs_only) else tr(R.string.nothing_here_yet),
                                        subtitle = if (controls.query.isNotBlank()) tr(R.string.nothing_in_matches, pageTitle, controls.query.trim()) else if (songsOnlyEmpty) tr(R.string.playlist_only_videos_hidden) else "",
                                        tag = "${tagPrefix}_no_matches",
                                        actionLabel = if (songsOnlyEmpty) tr(R.string.show_everything) else null,
                                        onAction = if (songsOnlyEmpty) ({ setSongsOnly(false); controls.genreFilter = null }) else null,
                                        actionTag = "songsOnlyShowAll",
                                        modifier = Modifier.fillMaxWidth().height(180.dp),
                                    )
                                }
                            } else if (grouped) {
                                val firstRows = HashMap<String, Int>()
                                var at = prelude
                                genreSections.forEach { (g, sectionSongs) ->
                                    item(key = "h:$g") {
                                        Text(
                                            text = com.prism.music.data.meta.Genres.shown(g),
                                            style = MaterialTheme.typography.titleMedium,
                                            color = colors.material.primary,
                                            modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 4.dp).testTag("${tagPrefix}_genre_header_$g"),
                                        )
                                    }
                                    at++
                                    sectionSongs.forEachIndexed { gi, song ->
                                        if (song.id !in firstRows) firstRows[song.id] = at + gi
                                        val playIdx = dedupQueueForPlay.indexOfFirst { it.id == song.id }
                                        val rowPreludeAt = at // captured offset for fallback
                                        item(key = "genre_track_${g}_${song.id}_$gi") {
                                            CollectionTrackRow(
                                                index = gi,
                                                song = song,
                                                showIndex = true,
                                                showCover = kind == CollectionKind.PLAYLIST,
                                                listSize = sectionSongs.size,
                                                onClick = {
                                                    if (playIdx >= 0) (onPlayTapped ?: onPlaySongs)(dedupQueueForPlay, playIdx)
                                                },
                                                onArtistClick = { ref ->
                                                    ref.id?.takeIf { it.isNotBlank() }?.let { aid -> onNavigate(Route.Artist(aid, ref.name)) }
                                                },
                                                songActions = songActions,
                                                onRemoveFromPlaylist = removeActionFor(song, kind, page, id, removeCallback) { retryTick++ },
                                                onTransition = transitionAction(song),
                                                playingMark = pageMark?.takeIf { song.id == playingId },
                                                showAlbum = controls.showAlbums,
                                                selection = selection,
                                                selectIndex = selectIndexById[song.id] ?: gi,
                                                selectableSongs = selectableSongs,
                                                selectScope = selectScope,
                                                modifier = Modifier.padding(bottom = if (gi < sectionSongs.lastIndex) 6.dp else 0.dp).testTag("${tagPrefix}_track_${song.id}"),
                                            )
                                        }
                                    }
                                    at += sectionSongs.size
                                }
                            } else {
                                itemsIndexed(dedupLines, key = { i, line -> "${line.song.id}:$i" }) { idx, line ->
                                    val song = line.song
                                    val removeAction = removeActionFor(song, kind, page, id, removeCallback) { retryTick++ }
                                    val extra = buildList {
                                        if (line.isGroup && line.groupId != null) {
                                            add(
                                                SongMenuExtra(
                                                    label = line.groupActionLabel(expandedDedup) ?: tr(R.string.dedup_off),
                                                    onClick = { expandedDedup = toggleDedupGroup(expandedDedup, line.groupId) },
                                                    tag = "dedup_group_action_${song.id}",
                                                ),
                                            )
                                        }
                                    }
                                    val badge = line.badgeText()
                                    val badgeTag = when {
                                        line.representative && line.groupId != null -> "dedup_expand_${line.groupId}"
                                        line.alternative -> "dedup_alternative_${song.id}"
                                        else -> ""
                                    }
                                    val badgeClick: (() -> Unit)? =
                                        if (line.isGroup && line.groupId != null) {
                                            { expandedDedup = toggleDedupGroup(expandedDedup, line.groupId) }
                                        } else null
                                    val trailing = when {
                                        line.representative || line.alternative -> null
                                        kind == CollectionKind.ALBUM -> formatDuration(song.durationSec).ifEmpty { null }
                                        else -> null
                                    }
                                    CollectionTrackRow(
                                        index = idx,
                                        song = song,
                                        showIndex = true,
                                        showCover = kind == CollectionKind.PLAYLIST,
                                        listSize = dedupLines.size,
                                        onClick = {
                                            // A tap on an opened alternative plays that exact version; the collection's Play
                                            // button uses the deduplicated queue so a normal play never repeats a recording.
                                            val list = if (line.alternative) shownSongs.filter { !it.unavailable } else dedupQueueForPlay
                                            val playIdx = list.indexOfFirst { it.id == song.id }
                                            if (playIdx >= 0) (onPlayTapped ?: onPlaySongs)(list, playIdx)
                                        },
                                        onArtistClick = { ref ->
                                            ref.id?.takeIf { it.isNotBlank() }?.let { aid -> onNavigate(Route.Artist(aid, ref.name)) }
                                        },
                                        songActions = songActions,
                                        onRemoveFromPlaylist = removeAction,
                                        onTransition = transitionAction(song),
                                        extraActions = extra,
                                        playingMark = pageMark?.takeIf { song.id == playingId },
                                        trailingInfo = trailing,
                                        showAlbum = controls.showAlbums && !line.alternative && !line.representative,
                                        representative = line.representative,
                                        badgeText = badge,
                                        onBadgeClick = badgeClick,
                                        badgeTag = badgeTag,
                                        selection = selection,
                                        selectIndex = selectIndexById[song.id] ?: idx,
                                        selectableSongs = selectableSongs,
                                        selectScope = selectScope,
                                        modifier = Modifier.padding(bottom = if (idx < dedupLines.lastIndex) 6.dp else 0.dp).testTag("${tagPrefix}_track_${song.id}"),
                                    )
                                }
                            }

                            if (page.otherVersions.isNotEmpty()) {
                                item {
                                    Spacer(Modifier.height(spacing.lg))
                                    ShelfSection(
                                        shelf = Shelf(title = tr(R.string.other_versions), items = page.otherVersions),
                                        tagPrefix = "${tagPrefix}_other",
                                        onPlaySongs = onPlaySongs,
                                        onNavigate = onNavigate,
                                    )
                                }
                            }
                            item { Spacer(Modifier.height(spacing.lg)) }
                        }
                    }

                    // Selection bar floats above the list; doesn't shift the LazyColumn indices.
                    if (selection.selecting) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                        ) {
                            selectionBar()
                        }
                    }
                    if (rearrangeUndo != null) {
                        RearrangeUndoBar(
                            message = rearrangeUndo!!.first,
                            onUndo = {
                                rearrangeUndo?.second?.invoke()
                                rearrangeUndo = null
                            },
                            onDismiss = { rearrangeUndo = null },
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (selection.selecting) 72.dp else 12.dp),
                        )
                    }
                    if (settings.behavior.locatePlaying && playingId != null && songPositions.containsKey(playingId)) {
                        LocateButton(
                            songPositions = songPositions,
                            playingId = playingId,
                            list = list,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                            tagPrefix = tagPrefix,
                        )
                    }
                }

                if (sharing) ShareDialog(shareTarget, onDismiss = { sharing = false }, copyText = shareCopyText)
                selectionShareTarget?.let { target ->
                    ShareDialog(target, onDismiss = { selectionShareTarget = null }, copyText = shareCopyText)
                }
                if (dedupSheet && dedupController != null) {
                    DedupManagerDialog(dedupController, onDismiss = { dedupSheet = false })
                }
            }
        }
    }
}

private fun removeActionFor(
    song: Song,
    kind: CollectionKind,
    page: CollectionPage,
    routeId: String,
    onRemoveFromPlaylist: ((playlistId: String, song: Song, setVideoId: String?, onRemoved: () -> Unit) -> Unit)?,
    onRemoved: () -> Unit,
): (() -> Unit)? {
    if (kind != CollectionKind.PLAYLIST || !page.owned) return null
    val cb = onRemoveFromPlaylist ?: return null
    return {
        val targetPlaylistId = page.playlistId?.ifBlank { null } ?: page.id.ifBlank { routeId }
        cb(targetPlaylistId, song, page.setVideoIds[song.id], onRemoved)
    }
}

/** The button that finds the playing song, while it's in the list and out of view. */
@Composable
private fun LocateButton(
    songPositions: Map<String, Int>,
    playingId: String,
    list: LazyListState,
    modifier: Modifier,
    tagPrefix: String,
) {
    val itemIndex = songPositions[playingId] ?: return
    // Above the view (-1), below it (1), or in it (0).
    val side by remember(playingId, itemIndex) {
        derivedStateOf {
            val seen = list.layoutInfo.visibleItemsInfo
            when {
                seen.isEmpty() || seen.any { it.index == itemIndex } -> 0
                itemIndex < seen.first().index -> -1
                else -> 1
            }
        }
    }
    if (side == 0) return
    val colors = PrismDesktopTheme.colors
    val scope = rememberCoroutineScope()
    val label = tr(R.string.go_to_the_playing_song)
    Row(
        modifier = modifier.height(36.dp).clip(CircleShape).background(colors.tileSurface).border(1.dp, colors.chipBorder, CircleShape)
            .clickable(onClickLabel = label) {
                // A third of the way down the view, as on the phone.
                scope.launch { list.animateScrollToItem(itemIndex, -list.layoutInfo.viewportSize.height / 3) }
            }
            .padding(start = 12.dp, end = 8.dp)
            .testTag("${tagPrefix}_locate"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(PhoneIcons.Song, label, Modifier.size(18.dp), tint = colors.material.primary)
        Spacer(Modifier.width(2.dp))
        Icon(PhoneIcons.named(if (side < 0) "ChevronUp" else "ChevronDown"), null, Modifier.size(18.dp), tint = colors.material.onSurface)
    }
}
