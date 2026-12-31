package desktop.ui.offline

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.SongMetadata
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LocalSection
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.components.PrismChip
import com.prism.music.ui.components.SearchField
import com.prism.music.ui.theme.PrismIcons
import desktop.data.extras.LocalSongExtras
import desktop.data.extras.OwnCovers
import desktop.offline.LocalLibrary
import desktop.offline.LocalTrack
import desktop.offline.LyricsToFiles
import desktop.scan.dedup.LocalDedup
import desktop.ui.components.CoverArt
import desktop.ui.components.PrimaryActionButton
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.SecondaryActionButton
import desktop.ui.components.SongActions
import desktop.ui.components.SongMenuExtra
import desktop.ui.components.TrackRow
import desktop.ui.components.onSecondaryClick
import desktop.ui.extras.ChangeCoverDialog
import desktop.ui.extras.CoverTarget
import desktop.ui.library.DedupLine
import desktop.ui.library.DedupListState
import desktop.ui.library.DedupManagerDialog
import desktop.ui.library.DedupOutdatedLine
import desktop.ui.library.DedupToggle
import desktop.ui.library.badgeText
import desktop.ui.library.groupActionLabel
import desktop.ui.library.rememberDedupList
import desktop.ui.library.toggleDedupGroup
import desktop.ui.screens.CollectionTrackRow
import desktop.ui.screens.rememberDedupOutdated
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Tags for tests. */
object LocalFilesTags {
    const val SCREEN = "screen_local_files"
    const val ADD = "local_add_folder"
    const val RESCAN = "local_rescan"
    const val PLAY = "local_play"
    const val SHUFFLE = "local_shuffle"
    const val EMPTY = "local_empty"
    const val LIST = "local_list"
    const val GRID = "local_grid"
    const val SEARCH = "local_search"
    const val SEARCH_EMPTY = "local_search_empty"
    const val SORT = "local_sort"
    const val SORT_SHEET = "local_sort_sheet"
    const val SECTIONS_EDIT = "local_sections_edit"
    const val SECTIONS_SHEET = "local_sections_sheet"
    const val SECTIONS_FOLDERS = "local_sections_folders"
    const val FOLDERS_SHEET = "local_folders_sheet"
    const val FOLDERS_OPEN = "local_folders_open"
    const val OVERFLOW = "local_overflow"
    const val MENU_FOLDERS = "local_menu_folders"
    const val MENU_SECTIONS = "local_menu_sections"
    const val LYRICS_BATCH = "local_lyrics_batch"
    const val RECENT = "local_recent"
    const val RECENT_EMPTY = "local_recent_empty"
    const val FAVOURITES_EMPTY = "local_favorites_empty"
    const val DOWNLOADS_EMPTY = "local_downloads_empty"
    const val BACK = "local_back"
    const val LOCATE = "local_locate"
    const val NOTICE = "local_notice"
    fun folder(path: String) = "local_folder_$path"
    fun removeFolder(path: String) = "local_remove_folder_$path"
    fun song(id: String) = "local_song_$id"
    fun sectionChip(section: LocalSection) = "local_section_chip_${section.name}"
    fun sectionRow(section: LocalSection) = "local_section_row_${section.name}"
    fun sectionMove(section: LocalSection, up: Boolean) = "local_section_${if (up) "up" else "down"}_${section.name}"
    fun folderRow(path: String) = "local_folder_row_$path"
    fun album(id: String) = "local_album_$id"
    fun artist(key: String) = "local_artist_$key"
    fun artistAlbum(id: String) = "local_artist_album_$id"
}

/**
 * Library → Local files (the phone's LocalFilesScreen for a window): the music folders you picked, the songs in them
 * by Songs / Favourites / Artists / Albums / Recently added / Added albums / Downloads (arrangeable and each with its
 * own sort), album and artist pages in place, search over tags and metadata, skipped folders, folder counts and saving
 * lyrics into the files. The folders are watched, so new files show by themselves.
 *
 * Existing callers keep working: settings are read from [PrismDesktopTheme.settings] (or [settings]), and saving sort,
 * sections and skipped folders only needs [prefs] when the caller has the settings repository (see the report for the
 * shell wiring). [currentSongId], [likedIds], [recentIds], [downloads] and [lyricsToFiles] are optional and cleanly
 * default to no playing row/no likes/no recents/no downloads/no batch lyrics action; per-song "Save lyrics into the
 * file" still comes through [songActions]' DownloadMenuItem.
 */
@Composable
fun LocalFilesScreen(
    library: LocalLibrary,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onPlayTapped: ((List<Song>, Int) -> Unit)? = null,
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    songActions: SongActions = SongActions.None,
    pickFolder: () -> File? = { pickFolder(tr(R.string.d_offline_pick_music_folder)) },
    /** Reads the folders again (off the UI thread). */
    rescan: () -> Unit,
    modifier: Modifier = Modifier,
    /** Persists sort, sections and skipped folders through setLocalSort / setLocalSections / setLocalSkipFolders. */
    prefs: SettingsRepository? = null,
    /** Settings to show (defaults to the theme's live settings). */
    settings: AppSettings? = null,
    /** The playing song, for its row highlight and "Go to the playing song". */
    currentSongId: String? = null,
    /** Liked ids for the Favourites section; when not given, [songActions]' liked ids are used. */
    likedIds: Set<String> = emptySet(),
    /** Recently played local ids, newest first (Recently played). */
    recentIds: List<String> = emptyList(),
    /** Downloaded songs (the Downloads section). */
    downloads: List<Song> = emptyList(),
    /** Batch "Save lyrics into your music files" action; null hides it. Built with LyricsToFiles.create in Main. */
    lyricsToFiles: LyricsToFiles? = null,
    /** Where notices go (the window's status line); they are also shown in the page quietly. */
    onNotice: ((String) -> Unit)? = null,
    /** Dedup seam: the shell's Local files dedup toggle/button when it owns the dedup UI; null draws nothing. */
    dedupAction: (@Composable () -> Unit)? = null,
) {
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing
    val scope = rememberCoroutineScope()
    val effectiveSettings = settings ?: PrismDesktopTheme.settings
    val folders by library.folders.collectAsState()
    val allTracks by library.allTracks.collectAsState()
    val visibleTracks by library.tracks.collectAsState()
    val folderCounts by library.folderCounts.collectAsState()
    val scanning by library.scanning.collectAsState()
    val tap = onPlayTapped ?: onPlaySongs
    val effectiveLiked = if (likedIds.isNotEmpty()) likedIds else songActions.likedIds
    val metadataRevision = SongMetadata.shared?.revision ?: 0

    var sortText by remember(effectiveSettings.localSort) { mutableStateOf(effectiveSettings.localSort) }
    val orders = remember(sortText) { LocalOrders.parse(sortText) }
    var sectionsState by remember(effectiveSettings.localSections) { mutableStateOf(effectiveSettings.localSections) }
    val sections = remember(sectionsState) { sectionsState.ifEmpty { LocalSection.entries.toList() } }
    var skips by remember(effectiveSettings.behavior.localSkipFolders) { mutableStateOf(effectiveSettings.behavior.localSkipFolders) }

    val tracks = remember(allTracks, visibleTracks, skips) {
        val base = allTracks.ifEmpty { visibleTracks }
        if (skips.isEmpty()) base else base.filterNot { LocalLibrary.isSkipped(LocalLibrary.folderOf(it.path), skips) }
    }

    fun saveOrders(next: LocalOrders) {
        val encoded = next.encode()
        sortText = encoded
        prefs?.setLocalSort(encoded)
    }

    fun saveSections(next: List<LocalSection>) {
        val clean = next.distinct()
        if (clean.isEmpty()) return
        sectionsState = clean
        prefs?.setLocalSections(clean)
    }

    fun saveSkips(next: Set<String>) {
        if (next == skips) return
        skips = next
        prefs?.setLocalSkipFolders(next)
        rescan()
    }

    val albums = remember(tracks, metadataRevision) { albumsOf(tracks) }
    val artists = remember(tracks, albums, metadataRevision) { artistsOf(tracks, albums) }
    val albumsSorted = remember(albums, orders.albums) { sortedAlbums(albums, orders.albums) }
    val artistsSorted = remember(artists, orders.artists) { sortedArtists(artists, orders.artists) }
    val addedAlbumsList = remember(albums) { addedAlbumsOf(albums) }
    val addedAlbumSongs = remember(addedAlbumsList, metadataRevision) {
        addedAlbumsList.flatMap { a -> a.tracks.map(::shownSong) }
    }

    val songsSorted = remember(tracks, orders.songs, metadataRevision) { sortedTracks(tracks, orders.songs).map(::shownSong) }
    val favouritesSongs = remember(tracks, effectiveLiked, orders.songs, metadataRevision) {
        favouriteTracks(tracks, effectiveLiked, orders.songs).map(::shownSong)
    }
    val addedSongs = remember(tracks, metadataRevision) { addedSongTracks(tracks).map(::shownSong) }
    val recentSongs = remember(tracks, recentIds, metadataRevision) { recentTracks(tracks, recentIds).map(::shownSong) }

    var query by rememberSaveable { mutableStateOf("") }
    val foundTracks = remember(tracks, query, orders.songs, metadataRevision) {
        if (query.isBlank()) emptyList() else searchTracks(tracks, query, orders.songs)
    }
    val foundSongs = remember(foundTracks, metadataRevision) { foundTracks.map(::shownSong) }

    var selectedSectionName by rememberSaveable { mutableStateOf(LocalSection.SONGS.name) }
    val activeSection: LocalSection? = sections.firstOrNull { it.name == selectedSectionName } ?: sections.firstOrNull()

    var openAlbumId by rememberSaveable { mutableStateOf<String?>(null) }
    var openArtistKey by rememberSaveable { mutableStateOf<String?>(null) }
    var openRecent by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var foldersOpen by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var coverAlbum by remember { mutableStateOf<LocalAlbum?>(null) }
    var actionNotice by remember { mutableStateOf<String?>(null) }
    var locateRequest by remember { mutableIntStateOf(0) }

    val album = openAlbumId?.let { id -> albums.firstOrNull { it.id == id } }
    val artist = openArtistKey?.let { key -> artists.firstOrNull { it.key == key } }
    LaunchedEffect(openAlbumId, album) { if (openAlbumId != null && album == null) openAlbumId = null }
    LaunchedEffect(openArtistKey, artist) { if (openArtistKey != null && artist == null) openArtistKey = null }

    fun back() {
        when {
            openAlbumId != null -> openAlbumId = null
            openArtistKey != null -> openArtistKey = null
            openRecent -> openRecent = false
            else -> {}
        }
    }

    val inside = album != null || artist != null || openRecent
    val title = album?.title ?: artist?.name ?: if (openRecent) tr(R.string.recently_played) else tr(R.string.local_files)
    val sub = when {
        album != null -> listOfNotNull(
            album.artist.ifBlank { null },
            album.year.takeIf { it > 0 }?.toString(),
            trp(R.plurals.n_songs, album.tracks.size),
        ).joinToString(" · ")
        artist != null -> listOf(trp(R.plurals.n_songs, artist.tracks.size), trp(R.plurals.n_albums, artist.albums.size)).joinToString(" · ")
        openRecent -> trp(R.plurals.n_songs, recentSongs.size)
        tracks.isNotEmpty() -> listOf(trp(R.plurals.n_songs, tracks.size), trp(R.plurals.n_albums, albums.size)).joinToString(" · ")
        else -> null
    }

    val artistPageAlbums = remember(artist) { artist?.let(::artistAlbumTracks).orEmpty() }
    val albumSongs = remember(album, metadataRevision) { album?.tracks?.map(::shownSong).orEmpty() }
    val artistSongs = remember(artistPageAlbums, metadataRevision) {
        artistPageAlbums.flatMap { (_, ts) -> ts.map(::shownSong) }
    }
    // The list the page is showing, for play/shuffle and for the local files dedup scope. Album/artist pages and
    // search each have their own list; the root sections share the ones above.
    val viewSongs: List<Song> = when {
        album != null -> albumSongs
        artist != null -> artistSongs
        openRecent -> recentSongs
        query.isNotBlank() -> foundSongs
        else -> when (activeSection) {
            LocalSection.FAVOURITES -> favouritesSongs
            LocalSection.ADDED_SONGS -> addedSongs
            LocalSection.ADDED_ALBUMS -> addedAlbumSongs
            LocalSection.DOWNLOADS -> downloads
            else -> songsSorted
        }
    }
    var expandedDedup by remember(album?.id, artist?.key, openRecent, query, activeSection, viewSongs) {
        mutableStateOf(emptySet<String>())
    }
    val dedup = rememberDedupList(viewSongs, DedupScope.LOCAL_FILES, expanded = expandedDedup, buildLines = false)
    val dedupController = LocalDedup.current
    val dedupOutdated = rememberDedupOutdated(dedupController)
    var dedupSheet by remember { mutableStateOf(false) }
    val queueSongs = remember(viewSongs, dedup) { dedup.queue(viewSongs) }
    fun onToggleDedupGroup(groupId: String) {
        expandedDedup = toggleDedupGroup(expandedDedup, groupId)
    }

    val locatableSongs: List<Song>? = when {
        album != null -> albumSongs
        artist != null -> artistSongs
        openRecent -> recentSongs
        query.isNotBlank() -> foundSongs
        else -> when (activeSection) {
            LocalSection.SONGS -> songsSorted
            LocalSection.FAVOURITES -> favouritesSongs
            LocalSection.ADDED_SONGS -> addedSongs
            LocalSection.ADDED_ALBUMS -> addedAlbumSongs
            LocalSection.DOWNLOADS -> downloads
            else -> null
        }
    }
    val locateIds: Set<String> = remember(dedup, locatableSongs) {
        val base = locatableSongs ?: return@remember emptySet()
        if (!dedup.enabled) base.mapTo(HashSet()) { it.id }
        else buildSet {
            dedup.lines.forEach { line ->
                add(line.song.id)
                if (line.representative) line.alternatives.forEach { add(it.id) }
            }
        }
    }
    val locateAvailable = currentSongId != null && currentSongId in locateIds

    fun startPlay() {
        if (queueSongs.isNotEmpty()) onPlaySongs(queueSongs, 0)
    }

    fun startShuffle() {
        if (queueSongs.isEmpty()) return
        onShuffleSongs?.invoke(queueSongs) ?: onPlaySongs(queueSongs.shuffled(), 0)
    }

    fun startLyricsBatch() {
        val action = lyricsToFiles ?: return
        scope.launch {
            val targets = LyricsToFiles.targetsForTracks(tracks)
            if (targets.isEmpty()) {
                val msg = LyricsToFiles.noFiles()
                actionNotice = msg
                onNotice?.invoke(msg)
                return@launch
            }
            LyricsToFiles.preparing(targets.size)?.let { msg ->
                actionNotice = msg
                onNotice?.invoke(msg)
            }
            val result = withContext(Dispatchers.IO) { action.save(targets) }
            val msg = LyricsToFiles.notice(result)
            actionNotice = msg
            onNotice?.invoke(msg)
            if (result.written > 0) rescan()
        }
    }

    Column(modifier.fillMaxSize().padding(horizontal = spacing.xl, vertical = spacing.md).testTag(LocalFilesTags.SCREEN)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (inside) {
                IconButton(onClick = ::back, modifier = Modifier.testTag(LocalFilesTags.BACK)) {
                    Icon(PrismIcons.ArrowBack, tr(R.string.back), tint = colors.material.onSurface)
                }
                Spacer(Modifier.width(4.dp))
            }
            Text(
                text = title,
                style = MaterialTheme.typography.displaySmall,
                color = colors.material.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (sub != null) Text(
            text = sub,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.material.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // The folders read (their paths and take-out buttons).
        folders.forEach { path ->
            Row(Modifier.fillMaxWidth().testTag(LocalFilesTags.folder(path)), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (File(path).isDirectory) path else "$path · ${tr(R.string.this_folder_is_gone)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.material.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                IconButton(onClick = { library.removeFolder(path) }, modifier = Modifier.testTag(LocalFilesTags.removeFolder(path))) {
                    Icon(PrismIcons.Close, tr(R.string.d_offline_remove_folder), tint = colors.material.onSurfaceVariant)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            TextButton(onClick = { pickFolder()?.let(library::addFolder) }, modifier = Modifier.testTag(LocalFilesTags.ADD)) {
                Text(tr(R.string.d_offline_add_folder))
            }
            if (folders.isNotEmpty()) TextButton(onClick = rescan, enabled = !scanning, modifier = Modifier.testTag(LocalFilesTags.RESCAN)) {
                Text(tr(R.string.scan_your_song_files_again))
            }
            TextButton(onClick = { foldersOpen = true }, modifier = Modifier.testTag(LocalFilesTags.FOLDERS_OPEN)) {
                Text(tr(R.string.choose_folders))
            }
            TextButton(onClick = { editing = true }, modifier = Modifier.testTag(LocalFilesTags.SECTIONS_EDIT)) {
                Icon(PrismIcons.Customize, null, Modifier.size(16.dp), tint = colors.material.onSurfaceVariant)
                Spacer(Modifier.width(4.dp))
                Text(tr(R.string.edit))
            }
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.testTag(LocalFilesTags.OVERFLOW)) {
                    Icon(PrismIcons.named("MoreVertical"), tr(R.string.more), tint = colors.material.onSurfaceVariant)
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (lyricsToFiles != null && tracks.isNotEmpty()) DropdownMenuItem(
                        text = { Text(tr(R.string.save_lyrics_into_your_music_files)) },
                        onClick = { menuOpen = false; startLyricsBatch() },
                        modifier = Modifier.testTag(LocalFilesTags.LYRICS_BATCH),
                    )
                    DropdownMenuItem(
                        text = { Text(tr(R.string.choose_folders)) },
                        onClick = { menuOpen = false; foldersOpen = true },
                        modifier = Modifier.testTag(LocalFilesTags.MENU_FOLDERS),
                    )
                    DropdownMenuItem(
                        text = { Text(tr(R.string.edit)) },
                        onClick = { menuOpen = false; editing = true },
                        modifier = Modifier.testTag(LocalFilesTags.MENU_SECTIONS),
                    )
                }
            }
        }
        if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
        actionNotice?.let { notice ->
            Text(
                text = notice,
                style = MaterialTheme.typography.bodySmall,
                color = colors.material.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 2.dp).testTag(LocalFilesTags.NOTICE),
            )
        }
        if (tracks.isEmpty()) {
            if (!scanning) {
                if (skips.isNotEmpty() || folders.isNotEmpty()) ScreenEmptyState(
                    title = if (folders.isEmpty()) tr(R.string.local_files) else tr(R.string.no_music_files_found),
                    subtitle = if (folders.isEmpty()) tr(R.string.d_offline_local_empty) else tr(R.string.untick_a_folder_to_leave_it_out),
                    tag = LocalFilesTags.EMPTY,
                    actionLabel = tr(R.string.choose_folders),
                    onAction = { foldersOpen = true },
                    actionTag = LocalFilesTags.FOLDERS_OPEN,
                    modifier = Modifier.weight(1f),
                ) else ScreenEmptyState(
                    title = tr(R.string.local_files),
                    subtitle = tr(R.string.d_offline_local_empty),
                    tag = LocalFilesTags.EMPTY,
                    modifier = Modifier.weight(1f),
                )
            }
            return@Column
        }
        Spacer(Modifier.height(spacing.xs))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryActionButton(
                label = tr(R.string.widget_play), icon = PrismIcons.Play, onClick = ::startPlay, tag = LocalFilesTags.PLAY,
                outlined = PrismDesktopTheme.settings.shapes.playOutlined,
            )
            SecondaryActionButton(
                label = tr(R.string.shuffle), icon = PrismIcons.Shuffle, onClick = ::startShuffle, tag = LocalFilesTags.SHUFFLE,
            )
            DedupToggle(DedupScope.LOCAL_FILES, dedup.enabled, onOpenManager = { dedupSheet = true })
            dedupAction?.invoke()
            if (!inside && query.isBlank()) TextButton(
                onClick = { openAlbumId = null; openArtistKey = null; openRecent = true; query = "" },
                modifier = Modifier.testTag(LocalFilesTags.RECENT),
            ) {
                Icon(PrismIcons.History, null, Modifier.size(17.dp), tint = colors.material.onSurfaceVariant)
                Spacer(Modifier.width(4.dp))
                Text(tr(R.string.recently_played))
            }
            if (locateAvailable) TextButton(onClick = { locateRequest++ }, modifier = Modifier.testTag(LocalFilesTags.LOCATE)) {
                Icon(PrismIcons.Song, null, Modifier.size(17.dp), tint = colors.material.onSurfaceVariant)
                Spacer(Modifier.width(4.dp))
                Text(tr(R.string.go_to_the_playing_song))
            }
        }
        if (dedup.enabled && dedupOutdated) {
            DedupOutdatedLine(enabled = true, modifier = Modifier.padding(top = 4.dp))
        }
        Spacer(Modifier.height(spacing.xs))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                album != null -> TrackList(
                    songs = albumSongs, title = album.title, numbered = true, playingId = currentSongId,
                    locateRequest = locateRequest, onTap = tap, songActions = songActions,
                    dedup = dedup, expanded = expandedDedup, onToggleGroup = ::onToggleDedupGroup,
                )
                artist != null -> ArtistPage(
                    artist = artist, byAlbum = artistPageAlbums, playingId = currentSongId, onTap = tap,
                    songActions = songActions, onOpenAlbum = { openAlbumId = it.id },
                    dedup = dedup, expanded = expandedDedup, onToggleGroup = ::onToggleDedupGroup,
                )
                openRecent -> if (recentSongs.isEmpty()) ScreenEmptyState(
                    title = tr(R.string.nothing_played_yet),
                    subtitle = tr(R.string.songs_from_your_phone_that_you),
                    tag = LocalFilesTags.RECENT_EMPTY,
                    modifier = Modifier.fillMaxSize(),
                ) else TrackList(
                    songs = recentSongs, title = tr(R.string.recently_played), playingId = currentSongId,
                    locateRequest = locateRequest, onTap = tap, songActions = songActions,
                    dedup = dedup, expanded = expandedDedup, onToggleGroup = ::onToggleDedupGroup,
                )
                else -> Column(Modifier.fillMaxSize()) {
                    SearchField(
                        query = query,
                        hint = tr(R.string.search_in_local_files),
                        onChange = { query = it },
                        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp).testTag(LocalFilesTags.SEARCH),
                    )
                    if (query.isNotBlank()) {
                        if (foundSongs.isEmpty()) ScreenEmptyState(
                            title = tr(R.string.no_matches),
                            subtitle = tr(R.string.nothing_in_matches, tr(R.string.local_files), query.trim()) + ".",
                            tag = LocalFilesTags.SEARCH_EMPTY,
                            modifier = Modifier.fillMaxSize(),
                        ) else TrackList(
                            songs = foundSongs, title = tr(R.string.local_files), playingId = currentSongId,
                            locateRequest = locateRequest, onTap = tap, songActions = songActions,
                            dedup = dedup, expanded = expandedDedup, onToggleGroup = ::onToggleDedupGroup,
                        )
                    } else {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            sections.forEach { s ->
                                PrismChip(
                                    selected = s == activeSection,
                                    onClick = { selectedSectionName = s.name },
                                    label = s.label,
                                    modifier = Modifier.testTag(LocalFilesTags.sectionChip(s)),
                                )
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when (activeSection) {
                                LocalSection.SONGS -> SongsPage(
                                    songs = songsSorted, sort = orders.songs,
                                    onSort = { saveOrders(orders.copy(songs = it)) },
                                    title = tr(R.string.local_files), playingId = currentSongId,
                                    locateRequest = locateRequest, onTap = tap, songActions = songActions,
                                    dedup = dedup, expanded = expandedDedup, onToggleGroup = ::onToggleDedupGroup,
                                )
                                LocalSection.FAVOURITES -> if (favouritesSongs.isEmpty()) ScreenEmptyState(
                                    title = tr(R.string.no_favorites_yet),
                                    subtitle = tr(R.string.like_songs_from_your_phone_on),
                                    tag = LocalFilesTags.FAVOURITES_EMPTY,
                                    modifier = Modifier.fillMaxSize(),
                                ) else SongsPage(
                                    songs = favouritesSongs, sort = orders.songs,
                                    onSort = { saveOrders(orders.copy(songs = it)) },
                                    title = tr(R.string.favorites), playingId = currentSongId,
                                    locateRequest = locateRequest, onTap = tap, songActions = songActions,
                                    dedup = dedup, expanded = expandedDedup, onToggleGroup = ::onToggleDedupGroup,
                                )
                                LocalSection.ARTISTS -> ArtistsPage(
                                    artists = artistsSorted, sort = orders.artists,
                                    onSort = { saveOrders(orders.copy(artists = it)) },
                                    onOpen = { openAlbumId = null; openArtistKey = it.key; openRecent = false },
                                )
                                LocalSection.ALBUMS -> AlbumsPage(
                                    albums = albumsSorted, sort = orders.albums,
                                    onSort = { saveOrders(orders.copy(albums = it)) },
                                    onOpen = { openAlbumId = it.id },
                                    onCover = { coverAlbum = it },
                                )
                                LocalSection.ADDED_SONGS -> TrackList(
                                    songs = addedSongs, title = tr(R.string.recently_added), playingId = currentSongId,
                                    locateRequest = locateRequest, onTap = tap, songActions = songActions,
                                    dedup = dedup, expanded = expandedDedup, onToggleGroup = ::onToggleDedupGroup,
                                )
                                LocalSection.ADDED_ALBUMS -> AlbumsPage(
                                    albums = addedAlbumsList, sort = null, onOpen = { openAlbumId = it.id },
                                    onCover = { coverAlbum = it },
                                )
                                LocalSection.DOWNLOADS -> if (downloads.isEmpty()) ScreenEmptyState(
                                    title = tr(R.string.no_downloads_yet),
                                    subtitle = tr(R.string.songs_you_download_in_prism_show),
                                    tag = LocalFilesTags.DOWNLOADS_EMPTY,
                                    modifier = Modifier.fillMaxSize(),
                                ) else TrackList(
                                    songs = downloads, title = tr(R.string.downloads), playingId = currentSongId,
                                    locateRequest = locateRequest, onTap = tap, songActions = songActions,
                                    dedup = dedup, expanded = expandedDedup, onToggleGroup = ::onToggleDedupGroup,
                                )
                                null -> {}
                            }
                        }
                    }
                }
            }
        }
    }
    if (editing) LocalSectionsSheet(
        sections = sections,
        onSectionsChange = ::saveSections,
        onFolders = { foldersOpen = true },
        onDismiss = { editing = false },
    )
    if (foldersOpen) LocalFoldersSheet(
        counts = folderCounts,
        skips = skips,
        onToggle = { path, show ->
            val next = if (show) skips.filterNot { LocalLibrary.sameFolder(it, path) }.toSet() else skips + path
            saveSkips(next)
        },
        onDismiss = { foldersOpen = false },
    )
    coverAlbum?.let { a ->
        val extras = LocalSongExtras.current
        if (extras != null) ChangeCoverDialog(
            target = CoverTarget(
                key = OwnCovers.albumKey(localAlbumCoverKey(a)),
                title = a.title,
                original = a.art,
            ),
            extras = extras,
            onMessage = { msg ->
                actionNotice = msg
                onNotice?.invoke(msg)
            },
            onDismiss = { coverAlbum = null },
        )
    }
    if (dedupSheet && dedupController != null) {
        DedupManagerDialog(dedupController, onDismiss = { dedupSheet = false })
    }
}

@Composable
private fun TrackList(
    songs: List<Song>,
    title: String,
    listTag: String = LocalFilesTags.LIST,
    playingId: String? = null,
    locateRequest: Int = 0,
    numbered: Boolean = false,
    header: (@Composable () -> Unit)? = null,
    onTap: (List<Song>, Int) -> Unit,
    songActions: SongActions,
    dedup: DedupListState? = null,
    expanded: Set<String> = emptySet(),
    onToggleGroup: (String) -> Unit = {},
) {
    val colors = PrismDesktopTheme.colors
    val list = rememberLazyListState()
    val dedupEnabled = dedup?.enabled == true
    val lines = dedup?.lines.orEmpty()
    val queue = remember(songs, dedup, dedupEnabled) {
        if (dedupEnabled) dedup?.queue(songs) ?: songs else songs
    }
    LaunchedEffect(locateRequest, songs, dedupEnabled, lines, playingId) {
        if (locateRequest > 0 && playingId != null) {
            val idx = if (dedupEnabled) {
                val direct = lines.indexOfFirst { it.song.id == playingId }
                if (direct >= 0) direct else lines.indexOfFirst { l -> l.alternatives.any { it.id == playingId } }
            } else songs.indexOfFirst { it.id == playingId }
            if (idx >= 0) list.animateScrollToItem(idx)
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (header != null) header()
        LazyColumn(
            state = list,
            modifier = Modifier.weight(1f).fillMaxWidth().testTag(listTag),
            contentPadding = PaddingValues(top = 2.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (dedupEnabled) {
                itemsIndexed(lines, key = { i, line -> "t" + line.song.id + ":" + i }) { i, line ->
                    val song = line.song
                    val groupId = line.groupId
                    val extra = buildList {
                        if (line.isGroup && groupId != null) add(
                            SongMenuExtra(
                                label = line.groupActionLabel(expanded) ?: tr(R.string.dedup_off),
                                onClick = { onToggleGroup(groupId) },
                                tag = "dedup_group_action_${song.id}",
                            ),
                        )
                    }
                    val badge = line.badgeText()
                    val badgeTag = when {
                        line.representative && groupId != null -> "dedup_expand_$groupId"
                        line.alternative -> "dedup_alternative_${song.id}"
                        else -> ""
                    }
                    val badgeClick: (() -> Unit)? = if (line.isGroup && groupId != null) {
                        { onToggleGroup(groupId) }
                    } else null
                    CollectionTrackRow(
                        index = i,
                        song = song,
                        showIndex = numbered,
                        showCover = true,
                        listPosition = i,
                        listSize = lines.size,
                        playingMark = if (playingId == song.id) colors.material.primary else null,
                        onClick = {
                            // An opened alternative plays that exact version; normal rows use the deduped queue.
                            val playList = if (line.alternative) songs else queue
                            val at = playList.indexOfFirst { it.id == song.id }
                            if (at >= 0) onTap(playList, at)
                        },
                        songActions = songActions,
                        extraActions = extra,
                        representative = line.representative,
                        badgeText = badge,
                        onBadgeClick = badgeClick,
                        badgeTag = badgeTag,
                        modifier = Modifier.fillMaxWidth().testTag(LocalFilesTags.song(song.id)),
                    )
                }
            } else {
                itemsIndexed(songs, key = { i, s -> "t" + s.id + ":" + i }) { i, song ->
                    TrackRow(
                        index = i,
                        song = song,
                        showIndex = numbered,
                        showCover = true,
                        listPosition = i,
                        listSize = songs.size,
                        playingMark = if (playingId == song.id) colors.material.primary else null,
                        onClick = { onTap(songs, i) },
                        songActions = songActions,
                        modifier = Modifier.fillMaxWidth().testTag(LocalFilesTags.song(song.id)),
                    )
                }
            }
        }
    }
}

@Composable
private fun SongsPage(
    songs: List<Song>,
    sort: LocalOrder<SongKey>,
    onSort: (LocalOrder<SongKey>) -> Unit,
    title: String,
    playingId: String?,
    locateRequest: Int,
    onTap: (List<Song>, Int) -> Unit,
    songActions: SongActions,
    dedup: DedupListState? = null,
    expanded: Set<String> = emptySet(),
    onToggleGroup: (String) -> Unit = {},
) {
    Column(Modifier.fillMaxSize()) {
        LocalSortRow(
            count = trp(R.plurals.n_songs, songs.size),
            title = tr(R.string.sort_songs),
            keys = SongKey.entries,
            order = sort,
            label = { it.label },
            dirs = { it.dirs },
            onSort = onSort,
            keyName = { it.name },
        )
        TrackList(
            songs = songs, title = title, playingId = playingId, locateRequest = locateRequest,
            onTap = onTap, songActions = songActions,
            dedup = dedup, expanded = expanded, onToggleGroup = onToggleGroup,
        )
    }
}

@Composable
private fun ArtistsPage(
    artists: List<LocalArtist>,
    sort: LocalOrder<ArtistKey>,
    onSort: (LocalOrder<ArtistKey>) -> Unit,
    onOpen: (LocalArtist) -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Column(Modifier.fillMaxSize()) {
        LocalSortRow(
            count = trp(R.plurals.n_artists, artists.size),
            title = tr(R.string.sort_artists),
            keys = ArtistKey.entries,
            order = sort,
            label = { it.label },
            dirs = { it.dirs },
            onSort = onSort,
            keyName = { it.name },
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth().testTag(LocalFilesTags.GRID),
            contentPadding = PaddingValues(top = 2.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(artists, key = { "a" + it.key }) { a ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onOpen(a) }
                        .padding(horizontal = 8.dp, vertical = 8.dp)
                        .testTag(LocalFilesTags.artist(a.key)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoverArt(
                        thumbnail = a.art,
                        seedKey = a.key,
                        shape = shapes.artistArt,
                        modifier = Modifier.size(52.dp),
                        contentDescription = a.name,
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = a.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = colors.material.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = listOf(trp(R.plurals.n_songs, a.tracks.size), trp(R.plurals.n_albums, a.albums.size)).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.material.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AlbumsPage(
    albums: List<LocalAlbum>,
    sort: LocalOrder<AlbumKey>?,
    onSort: (LocalOrder<AlbumKey>) -> Unit = {},
    onOpen: (LocalAlbum) -> Unit,
    onCover: (LocalAlbum) -> Unit = {},
) {
    val extras = LocalSongExtras.current
    Column(Modifier.fillMaxSize()) {
        if (sort != null) LocalSortRow(
            count = trp(R.plurals.n_albums, albums.size),
            title = tr(R.string.sort_albums),
            keys = AlbumKey.entries,
            order = sort,
            label = { it.label },
            dirs = { it.dirs },
            onSort = onSort,
            keyName = { it.name },
        )
        if (albums.isEmpty()) {
            ScreenEmptyState(
                title = tr(R.string.no_music_files_found),
                subtitle = tr(R.string.d_offline_local_empty),
                tag = LocalFilesTags.GRID,
                modifier = Modifier.weight(1f),
            )
            return@Column
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(150.dp),
            modifier = Modifier.weight(1f).fillMaxWidth().testTag(LocalFilesTags.GRID),
            contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            gridItems(albums, key = { "b" + it.id }) { a ->
                AlbumTile(
                    album = a,
                    onClick = { onOpen(a) },
                    onLongClick = { if (extras != null) onCover(a) },
                )
            }
        }
    }
}

@Composable
private fun AlbumTile(album: LocalAlbum, onClick: () -> Unit, onLongClick: () -> Unit) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val extras = LocalSongExtras.current
    val coverKey = localAlbumCoverKey(album)
    val art = extras?.covers?.albumArt(coverKey, album.art) ?: OwnCovers.shared?.albumArt(coverKey, album.art) ?: album.art
    Column(
        Modifier
            .padding(2.dp)
            .clip(shapes.tile)
            .clickable(onClickLabel = tr(R.string.open_album), onClick = onClick)
            .then(if (extras != null) Modifier.onSecondaryClick(onLongClick) else Modifier)
            .padding(4.dp)
            .testTag(LocalFilesTags.album(album.id)),
    ) {
        CoverArt(
            thumbnail = art,
            seedKey = album.id,
            shape = shapes.art,
            modifier = Modifier.fillMaxWidth().aspectRatio(1f),
            contentDescription = album.title,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = album.title,
            style = MaterialTheme.typography.titleSmall,
            color = colors.material.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = listOfNotNull(
                album.artist.ifBlank { null },
                album.year.takeIf { it > 0 }?.toString(),
            ).joinToString(" · ").ifBlank { trp(R.plurals.n_songs, album.tracks.size) },
            style = MaterialTheme.typography.bodySmall,
            color = colors.material.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** An artist's songs, album by album, each album opening on its own (the phone's ArtistPage). */
@Composable
private fun ArtistPage(
    artist: LocalArtist,
    byAlbum: List<Pair<LocalAlbum, List<LocalTrack>>>,
    playingId: String?,
    onTap: (List<Song>, Int) -> Unit,
    songActions: SongActions,
    onOpenAlbum: (LocalAlbum) -> Unit,
    dedup: DedupListState? = null,
    expanded: Set<String> = emptySet(),
    onToggleGroup: (String) -> Unit = {},
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val metadataRevision = SongMetadata.shared?.revision ?: 0
    val shownByAlbum = remember(byAlbum, metadataRevision) {
        byAlbum.map { (album, tracks) -> album to tracks.map(::shownSong) }
    }
    val all = remember(shownByAlbum) { shownByAlbum.flatMap { (_, songs) -> songs } }
    val dedupEnabled = dedup?.enabled == true
    val linesByAlbum: Map<String, List<DedupLine>> = remember(shownByAlbum, dedup, dedupEnabled) {
        if (!dedupEnabled) emptyMap() else {
            val lines = dedup?.lines.orEmpty()
            shownByAlbum.associate { (album, songs) ->
                val ids = songs.mapTo(HashSet()) { it.id }
                album.id to lines.filter { it.song.id in ids }
            }
        }
    }
    val queue = remember(all, dedup, dedupEnabled) {
        if (dedupEnabled) dedup?.queue(all) ?: all else all
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag(LocalFilesTags.artist(artist.key)),
        contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        shownByAlbum.forEach { (album, songs) ->
            item(key = "h" + album.id) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onOpenAlbum(album) }
                        .padding(start = 8.dp, end = 8.dp, top = 16.dp, bottom = 6.dp)
                        .testTag(LocalFilesTags.artistAlbum(album.id)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoverArt(
                        thumbnail = album.art,
                        seedKey = album.id,
                        shape = shapes.art,
                        modifier = Modifier.size(44.dp),
                        contentDescription = album.title,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = album.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            color = colors.material.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        album.year.takeIf { it > 0 }?.let {
                            Text(
                                text = "$it",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.material.onSurfaceVariant,
                            )
                        }
                    }
                    Icon(PrismIcons.ChevronRight, tr(R.string.open_album), tint = colors.material.onSurfaceVariant, modifier = Modifier.size(20.dp))
                }
            }
            if (dedupEnabled) {
                val lines = linesByAlbum[album.id].orEmpty()
                itemsIndexed(lines, key = { i, line -> "s" + album.id + ":" + line.song.id + ":" + i }) { i, line ->
                    val song = line.song
                    val groupId = line.groupId
                    val extra = buildList {
                        if (line.isGroup && groupId != null) add(
                            SongMenuExtra(
                                label = line.groupActionLabel(expanded) ?: tr(R.string.dedup_off),
                                onClick = { onToggleGroup(groupId) },
                                tag = "dedup_group_action_${song.id}",
                            ),
                        )
                    }
                    val badge = line.badgeText()
                    val badgeTag = when {
                        line.representative && groupId != null -> "dedup_expand_$groupId"
                        line.alternative -> "dedup_alternative_${song.id}"
                        else -> ""
                    }
                    val badgeClick: (() -> Unit)? = if (line.isGroup && groupId != null) {
                        { onToggleGroup(groupId) }
                    } else null
                    CollectionTrackRow(
                        index = i,
                        song = song,
                        showIndex = false,
                        showCover = true,
                        listPosition = i,
                        listSize = lines.size,
                        playingMark = if (playingId == song.id) colors.material.primary else null,
                        onClick = {
                            val playList = if (line.alternative) all else queue
                            val at = playList.indexOfFirst { it.id == song.id }
                            if (at >= 0) onTap(playList, at)
                        },
                        songActions = songActions,
                        extraActions = extra,
                        representative = line.representative,
                        badgeText = badge,
                        onBadgeClick = badgeClick,
                        badgeTag = badgeTag,
                        modifier = Modifier.fillMaxWidth().testTag(LocalFilesTags.song(song.id)),
                    )
                }
            } else {
                itemsIndexed(songs, key = { i, s -> "s" + album.id + ":" + s.id + ":" + i }) { i, song ->
                    val at = all.indexOfFirst { it.id == song.id }
                    TrackRow(
                        index = i,
                        song = song,
                        showIndex = false,
                        showCover = true,
                        listPosition = i,
                        listSize = songs.size,
                        playingMark = if (playingId == song.id) colors.material.primary else null,
                        onClick = { onTap(all, at.coerceAtLeast(0)) },
                        songActions = songActions,
                        modifier = Modifier.fillMaxWidth().testTag(LocalFilesTags.song(song.id)),
                    )
                }
            }
        }
    }
}
