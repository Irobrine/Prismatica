package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.LibraryDownloaded
import com.prism.music.data.PrismLibrary
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.db.HistoryRow
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.songCount
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LibraryTile
import com.prism.music.data.prefs.LibraryView
import com.prism.music.download.PlaylistDownloads
import com.prism.music.tr
import com.prism.music.trp
import desktop.data.AlbumFirstSeen
import desktop.data.HistoryData
import desktop.data.LIBRARY_SEARCH_FROM
import desktop.data.LibraryData
import desktop.data.LibraryOrder
import desktop.data.ListeningData
import desktop.data.ListeningHistory
import desktop.data.MusicSource
import desktop.data.SongHaystackCache
import desktop.data.SongsFrom
import desktop.data.albumNames
import desktop.data.historyByDay
import desktop.data.libraryMatches
import desktop.data.libraryWords
import desktop.data.mergeLikedVideos
import desktop.data.sortArtistsByName
import desktop.library.OwnLibrary
import desktop.offline.DownloadInfo
import desktop.offline.DownloadState
import desktop.offline.LocalOffline
import desktop.offline.LocalTrack
import desktop.scan.dedup.LocalDedup
import desktop.ui.components.CoverArt
import desktop.ui.components.FilterPill
import desktop.ui.components.PrimaryActionButton
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.ScreenErrorState
import desktop.ui.components.ScreenLoadingState
import desktop.ui.components.SecondaryActionButton
import desktop.ui.components.SongActions
import desktop.ui.components.SongMenuExtra
import desktop.ui.components.TrackRow
import desktop.ui.components.loadResult
import desktop.ui.components.onSecondaryClick
import desktop.ui.components.openBrowseItem
import desktop.ui.library.DedupManagerDialog
import desktop.ui.library.DedupOutdatedLine
import desktop.ui.library.DedupToggle
import desktop.ui.library.LibraryChip
import desktop.ui.library.LibraryMoreButton
import desktop.ui.library.LibrarySearchField
import desktop.ui.library.LibrarySortBar
import desktop.ui.library.badgeText
import desktop.ui.library.groupActionLabel
import desktop.ui.library.rememberDedupList
import desktop.ui.library.toggleDedupGroup
import desktop.ui.shared.LocalHistory
import desktop.ui.shared.LocalLibraryOrder
import desktop.ui.shared.LocalSettingsRepository
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.theme.PrismIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import com.prism.music.ui.theme.PrismIcons as PhoneIcons

/**
 * Library's tabs, as the phone's (its LibTab): Playlists always; the rest can be hidden (Settings â†’ Home & library â†’
 * Library tabs), Tags only once there is a tag, Downloads among the others.
 */
internal enum class LibraryTab(private val labelId: Int) {
    PLAYLISTS(R.string.playlists),
    SONGS(R.string.songs),
    ALBUMS(R.string.albums),
    ARTISTS(R.string.artists),
    HISTORY(R.string.history),
    DOWNLOADS(R.string.downloads),
    TAGS(R.string.tags);

    val label: String get() = tr(labelId)
}

/** The tabs shown: Playlists always, Tags when the listener has tags, the others unless hidden (phone parity #711). */
internal fun visibleLibraryTabs(hidden: Set<String>, hasTags: Boolean = false): List<LibraryTab> =
    LibraryTab.entries.filter { tab ->
        when (tab) {
            LibraryTab.PLAYLISTS -> true
            LibraryTab.TAGS -> hasTags
            else -> tab.name !in hidden
        }
    }

internal const val LIBRARY_START_LAST = com.prism.music.data.prefs.SettingLimits.LIBRARY_START_LAST

/**
 * The tab Library opens on ("Open Library on", phone parity #711/#799): [start] or, when "LAST", [last]; a hidden or
 * unknown tab falls back to Playlists, and Tags is never opened on (it is a list of tags, not a start page).
 */
internal fun libraryStartTab(tabs: List<LibraryTab>, start: String, last: String = "PLAYLISTS"): LibraryTab {
    val wanted = if (start == LIBRARY_START_LAST) last else start
    return tabs.firstOrNull { it.name == wanted && it != LibraryTab.TAGS } ?: LibraryTab.PLAYLISTS
}

/** [libraryStartTab]'s page in [tabs], as the phone's libraryStartPage. */
internal fun libraryStartPage(tabs: List<LibraryTab>, startTab: String, last: String = "PLAYLISTS"): Int {
    val wanted = libraryStartTab(tabs, startTab, last)
    return tabs.indexOfFirst { it == wanted }.coerceAtLeast(0)
}

/** Whether [tab] shows as a list (else a grid): its own view, else the one for every tab. */
internal fun libraryAsList(s: AppSettings, tab: LibraryTab): Boolean = (s.library.views[tab.name] ?: s.library.view) == LibraryView.LIST

/** Library's Playlists views (Hidden, Folders, Downloaded): the rules the screen follows, kept apart to be tested. */
internal object LibraryViews {
    /**
     * Playlists can be rearranged only in the full list: the Hidden, Folders and Downloaded views show a part of it, so
     * an order saved there would drop the rest. Filtered by search or kind, it isn't the whole list either.
     */
    fun mayRearrange(
        playlists: Int,
        onlyHidden: Boolean,
        onlyFolders: Boolean,
        onlyDownloaded: Boolean,
        filtered: Boolean = false,
    ): Boolean = playlists > 1 && !onlyHidden && !onlyFolders && !onlyDownloaded && !filtered

    /** A view's chip ends when what it shows runs out (the phone's LibraryViews.emptied). */
    fun emptied(before: Int, now: Int): Boolean = before > 0 && now == 0
}

private enum class SongSort(val labelId: Int) {
    RECENT(R.string.recently_liked),
    ADDED(R.string.date_added),
    TITLE(R.string.title),
    ARTIST(R.string.artist),
    ALBUM(R.string.album);

    val label: String get() = tr(labelId)
}

/** Library â†’ Albums' filter (Reddit, 1.7.9.1): by the kind YouTube gives first in a release's subtitle ("Single â€¢ â€¦"). */
internal enum class AlbumKind {
    ALL, ALBUMS, SINGLES;

    fun shows(a: BrowseItem): Boolean {
        val single = a.subtitle.split(" • ").firstOrNull()?.trim().let { it == "Single" || it == "EP" || it == tr(R.string.single) }
        return when (this) {
            ALL -> true
            ALBUMS -> !single
            SINGLES -> single
        }
    }
}

/** The filter in force: with only one kind of album there are no chips to change a stored one, so it shows everything. */
@Suppress("FunctionName")
internal fun albumKindInForce(stored: AlbumKind, kinds: Set<Boolean>): AlbumKind = if (kinds.size > 1) stored else AlbumKind.ALL

/**
 * Saved by name ("library:albums" in [LibraryOrder.sortOf]): new ones are added at the end and none is renamed. ADDED:
 * newest in the library first, by [AlbumFirstSeen].
 */
internal enum class AlbumSort(val labelId: Int) {
    LIBRARY(R.string.library_order),
    DOWNLOADED(R.string.downloaded_first),
    MOST(R.string.most_songs),
    TITLE(R.string.title),
    ARTIST(R.string.artist),
    ADDED(R.string.recently_added);

    val label: String get() = tr(labelId)

    companion object {
        /** The sort a saved name stands for; Library order for none, or for one this version doesn't know. */
        fun of(stored: String?): AlbumSort = entries.firstOrNull { it.name == stored } ?: LIBRARY
    }
}

/**
 * Library â†’ Albums by "Recently added": albums saved on this computer by when they were saved ([saved]), the account's
 * by when Prism first saw them ([seen]), newest first; the rest (and ties) in library order.
 */
internal fun <T : BrowseItem> albumsRecentlyAdded(albums: List<T>, saved: Map<String, Long>, seen: Map<String, Long>): List<T> =
    AlbumFirstSeen.newestFirst(albums) { saved[it.id] ?: seen[it.id] }

internal enum class ArtistSort(val labelId: Int) {
    LIBRARY(R.string.library_order),
    MOST(R.string.most_songs),
    NAME(R.string.name);

    val label: String get() = tr(labelId)
}

/** Saved by name ([LibraryOrder.playlistSort]); CUSTOM is the listener's own order. */
internal enum class PlaylistSort(val labelId: Int) {
    CUSTOM(R.string.your_order),
    LIBRARY(R.string.recent_activity),
    TITLE(R.string.title);

    val label: String get() = tr(labelId)
}

/** Library â†’ Playlists' source filter. Saved by name under [KEY] like [AlbumKind]. */
internal enum class PlaylistKind {
    ALL, YOURS, SAVED, SPOTIFY;

    companion object {
        const val KEY = "library:playlists:kind"
        fun of(stored: String?): PlaylistKind = entries.firstOrNull { it.name == stored } ?: ALL
    }
}

/** Which source filter a playlist belongs to. */
internal fun playlistKindOf(item: BrowseItem, spotifyIds: Set<String>): PlaylistKind = when {
    item.id in spotifyIds || item.id.startsWith("spotify:") -> PlaylistKind.SPOTIFY
    (item as? PlaylistItem)?.owned == true -> PlaylistKind.YOURS
    else -> PlaylistKind.SAVED
}

/** The Library tiles the desktop has something behind (Downloads, local files, Listen together and others wait). */
private val desktopTiles = setOf(
    LibraryTile.LIKED, LibraryTile.REPLAY, LibraryTile.HISTORY, LibraryTile.PODCASTS, LibraryTile.BLEND, LibraryTile.NEW_PLAYLIST,
    LibraryTile.ARTISTS, LibraryTile.UPLOADS,
    // desktop/offline (B22, B25): Downloads and your music folders, where this run has them.
    LibraryTile.DOWNLOADS, LibraryTile.LOCAL,
)

private sealed interface LibraryUiState {
    data object Loading : LibraryUiState
    data class Ready(val data: LibraryData) : LibraryUiState
    data class Error(val message: String) : LibraryUiState
}

/**
 * Library: signed out, what Prism keeps here without an account (playlists from a paired phone among it), else a prompt;
 * signed in, the account's playlists, liked songs, albums and artists and this computer's history, in the phone's tabs,
 * each laid out by Settings â†’ Home & library (grid or list, covers across, details, the tiles above the playlists and
 * where the playlists go). Per-tab search, sort, pins, folders, the Songs "From" picker and History's removal with
 * Undo follow the phone.
 *
 * The order/sort/pin/folder choices live in [libraryOrder] (or [LocalLibraryOrder], else memory only), the plays in
 * [historyData] (or [LocalHistory], else [listening] read-only). All the new wiring is optional so the shell can wire
 * it in later without changing any existing caller.
 */
@Composable
fun LibraryScreen(
    isLoggedIn: Boolean,
    musicSource: MusicSource,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onNavigate: (Route) -> Unit,
    onSignIn: () -> Unit = {},
    songActions: SongActions = SongActions.None,
    playlistsVersion: Int = 0,
    onNewPlaylist: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** This computer's plays (the History tab), used when no [historyData]/[LocalHistory] is given. */
    listening: ListeningData = ListeningData.None,
    /** A song clicked (Settings â†’ Playback, "Clicking a song"); null: [onPlaySongs]. */
    onPlayTapped: ((List<Song>, Int) -> Unit)? = null,
    /** Liked songs' Shuffle button; null: [onPlaySongs] with the songs shuffled. */
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    /** Spotify's playlists (listed after the account's) and the Uploads tile; none by default. */
    extras: LibraryExtras = LibraryExtras.None,
    /** Local smart playlists and tags on the desktop database (B11); null hides them. */
    ownLibrary: OwnLibrary? = null,
    /** Opens the smart playlist editor; null hides the button. */
    onNewSmartPlaylist: (() -> Unit)? = null,
    /** Opens the Podcasts hub; null hides the button. */
    onOpenPodcasts: (() -> Unit)? = null,
    /** Opens Blend (B42); null hides the button. */
    onOpenBlend: (() -> Unit)? = null,
    /** Library's order/sort/pin choices; null uses [LocalLibraryOrder], else memory only. */
    libraryOrder: LibraryOrder? = null,
    /** History's plays from the database; null uses [LocalHistory], else [listening] read-only. */
    historyData: HistoryData? = null,
    /** Opens a folder; null opens [FolderScreen] inside this page. */
    onOpenFolder: ((String) -> Unit)? = null,
    /** Adds a folder's songs to the queue; null hides "Add folder to queue". */
    onAddToQueue: ((List<Song>) -> Unit)? = null,
    /** Opens Downloads from the Downloads tab's card; null navigates to [Route.Downloads]. */
    onOpenDownloads: (() -> Unit)? = null,
    /** Artists starred on their pages (favorite-first), beyond ones whose subtitle says Favorite. */
    favoriteArtists: Set<String> = emptySet(),
    /** Deletes an account playlist; null hides Delete for one that isn't Prism's own. */
    onDeletePlaylist: ((PlaylistItem) -> Unit)? = null,
    /** Called after a history removal/Undo (Home's Replay card can refresh); none by default. */
    onHistoryChanged: (() -> Unit)? = null,
    /** Dedup pipeline seam (not owned here): transforms the Songs tab's shown songs before display and queueing. */
    songsTransform: (List<Song>) -> List<Song> = { it },
    /** Dedup pipeline seam (not owned here): transforms History's songs before playing/shuffling them. */
    historySongsTransform: (List<Song>) -> List<Song> = { it },
) {
    val tap = onPlayTapped ?: onPlaySongs
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing
    val settings = PrismDesktopTheme.settings
    val settingsRepo = LocalSettingsRepository.current
    val order = libraryOrder ?: LocalLibraryOrder.current ?: remember { LibraryOrder.inMemory() }
    val historyStore = historyData ?: LocalHistory.current ?: remember(listening) { ListeningHistory(listening) }
    val scope = rememberCoroutineScope()

    val smartLists by remember(ownLibrary) { ownLibrary?.smartLists ?: flowOf(emptyList()) }.collectAsState(emptyList())
    val tagSummaries by remember(ownLibrary) { ownLibrary?.tags ?: flowOf(emptyList()) }.collectAsState(emptyList())

    // Prism's own playlists and saved albums, from this computer or a paired phone; signed out, its liked songs too.
    val own by remember(ownLibrary, isLoggedIn) { ownLibrary?.kept(liked = !isLoggedIn) ?: flowOf(LibraryData()) }.collectAsState(LibraryData())
    val showsOwn = !isLoggedIn && !own.isEmpty

    val prismLibrary = ownLibrary?.playlists
    val folders by remember(ownLibrary) { prismLibrary?.folders ?: flowOf(emptyList<com.prism.music.data.PlaylistFolder>()) }.collectAsState(emptyList())
    val savedAlbumsList by remember(ownLibrary) {
        prismLibrary?.albums ?: flowOf(emptyList<com.prism.music.data.SavedAlbum>())
    }.collectAsState(emptyList())

    val tabs = visibleLibraryTabs(settings.library.hiddenTabs, hasTags = tagSummaries.isNotEmpty())
    var picked by remember { mutableStateOf<LibraryTab?>(null) }
    // Opens on the chosen tab (or the last used one for "LAST"); a tab hidden while it was open goes back to it.
    val selectedTab = picked?.takeIf { it in tabs } ?: libraryStartTab(tabs, settings.library.startTab, settings.library.lastTab)
    LaunchedEffect(selectedTab) {
        if (selectedTab != LibraryTab.TAGS) runCatching { settingsRepo?.setLibraryLastTab(selectedTab.name) }
    }
    var retryTick by remember { mutableIntStateOf(0) }
    var uiState by remember(isLoggedIn, musicSource) { mutableStateOf<LibraryUiState>(LibraryUiState.Loading) }
    var openFolderId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(isLoggedIn, musicSource, retryTick, playlistsVersion) {
        if (!isLoggedIn) return@LaunchedEffect
        if (uiState !is LibraryUiState.Ready) uiState = LibraryUiState.Loading
        uiState = loadResult { musicSource.library() }
            .fold(
                onSuccess = { LibraryUiState.Ready(it) },
                onFailure = { LibraryUiState.Error(desktop.offline.offlineErrorMessage(it, tr(R.string.d_library_error))) },
            )
    }

    // The persisted Library choices.
    val pinned by order.pinned.collectAsState()
    val pinnedSongs by order.pinnedSongs.collectAsState()
    val pinnedSongIds = remember(pinnedSongs) { pinnedSongs.mapTo(HashSet()) { it.id } }
    val pinnedSongOrder = remember(pinnedSongs) { pinnedSongs.map { it.id } }
    val hidden by order.hiddenPlaylists.collectAsState()
    val playlistOrder by order.playlistOrder.collectAsState()
    val playlistSortName by order.playlistSort.collectAsState()
    val albumsSeen by order.albumFirstSeen.collectAsState()

    // Spotify's playlists while "Your playlists" is on (B6), and whether this account has uploads (B9: the tile).
    val spotifyShown by (extras.spotify?.shown ?: remember { MutableStateFlow(emptyList<desktop.spotify.DesktopSpotify.Shown>()) }).collectAsState()
    val spotifyItems = remember(spotifyShown) { spotifyShown.map { it.item } }
    val hasUploads by (extras.uploads?.has ?: remember { MutableStateFlow(false) }).collectAsState()
    LaunchedEffect(isLoggedIn, extras.uploads) { if (isLoggedIn) extras.uploads?.check() }

    val offlineObj = LocalOffline.current
    val offline = offlineObj != null
    val dls: Map<String, DownloadInfo> by (offlineObj?.downloads?.downloads?.collectAsState()
        ?: remember { mutableStateOf(emptyMap<String, DownloadInfo>()) })
    val completedDownloads = remember(dls) { dls.values.filter { it.state == DownloadState.DONE }.sortedByDescending { it.addedAt } }
    val completedSongs = remember(completedDownloads) { completedDownloads.map { it.song } }
    val doneIds = remember(completedSongs) { completedSongs.mapTo(HashSet()) { it.id } }
    val songDone: (String) -> Boolean = remember(doneIds) { { it in doneIds } }
    val anyDownloads = doneIds.isNotEmpty()
    val downloadedPerAlbum = remember(completedSongs) {
        completedSongs.mapNotNull { it.album?.id }.groupingBy { it }.eachCount() to
            completedSongs.mapNotNull { it.album?.title?.lowercase() }.groupingBy { it }.eachCount()
    }
    // Songs from: manual downloads and Smart Downloads' picks, and your own files, each with the time it came.
    val downloadedSongs = remember(completedDownloads) { completedDownloads.filter { !it.smart }.map { it.song } }
    val smartDownloadedSongs = remember(completedDownloads) { completedDownloads.filter { it.smart }.map { it.song } }
    val downloadedTimes = remember(completedDownloads) { completedDownloads.filter { !it.smart }.associate { it.song.id to it.addedAt } }
    val smartDownloadedTimes = remember(completedDownloads) { completedDownloads.filter { it.smart }.associate { it.song.id to it.addedAt } }
    val localTracks by (offlineObj?.local?.tracks ?: remember { MutableStateFlow(emptyList<LocalTrack>()) }).collectAsState()
    val localByTime = remember(localTracks) { localTracks.associate { it.song.id to it.modified } }

    var songsDownloadedOnly by remember { mutableStateOf(false) }
    var albumsDownloadedOnly by remember { mutableStateOf(false) }
    var playlistsDownloadedOnly by remember { mutableStateOf(false) }
    val keptPages by produceState(emptyMap<String, List<Song>>(), playlistsDownloadedOnly, offlineObj) {
        value = if (playlistsDownloadedOnly && offlineObj != null) {
            withContext(Dispatchers.IO) {
                runCatching { offlineObj.pages.pages().associate { (pid, page) -> PlaylistDownloads.keepKey(pid) to page.songs } }.getOrDefault(emptyMap())
            }
        } else emptyMap()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = spacing.xl, vertical = spacing.md)
            .testTag("screen_library"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = tr(R.string.library), style = MaterialTheme.typography.displaySmall, color = colors.material.onSurface, maxLines = 1, softWrap = false)
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            androidx.compose.foundation.layout.FlowRow(
                modifier = Modifier.weight(1f, fill = false).padding(start = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (onOpenPodcasts != null) {
                    SecondaryActionButton(label = tr(R.string.podcasts), icon = PhoneIcons.named("Podcasts"), onClick = onOpenPodcasts, tag = "library_podcasts")
                }
                if (onOpenBlend != null) {
                    SecondaryActionButton(label = tr(R.string.blend), icon = PhoneIcons.named("Blend"), onClick = onOpenBlend, tag = "library_blend")
                }
                if (onNewSmartPlaylist != null) {
                    SecondaryActionButton(label = tr(R.string.new_smart_playlist), icon = PrismIcons.Plus, onClick = onNewSmartPlaylist, tag = "library_new_smart")
                }
                if (showsOwn) {
                    SecondaryActionButton(label = tr(R.string.sign_in), icon = PhoneIcons.named("Person"), onClick = onSignIn, tag = "library_sign_in")
                }
                if (isLoggedIn && onNewPlaylist != null) {
                    SecondaryActionButton(label = tr(R.string.new_playlist), icon = PrismIcons.Plus, onClick = onNewPlaylist, tag = "library_new_playlist")
                }
            }
        }

        if (!isLoggedIn && !showsOwn) {
            if (smartLists.isNotEmpty() || tagSummaries.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    smartLists.forEach { smart ->
                        FilterPill(
                            label = smart.title, active = false,
                            onClick = { onNavigate(Route.SmartPlaylist(smart.id, smart.title)) },
                            tag = "library_smart_${smart.id}",
                        )
                    }
                    tagSummaries.forEach { t ->
                        FilterPill(
                            label = "${t.tag} (${t.songs})", active = false,
                            onClick = { onNavigate(Route.TagPage(t.tag)) },
                            tag = "library_tag_${t.tag}",
                        )
                    }
                }
            }
            ScreenEmptyState(
                title = tr(R.string.d_library_sign_in_title),
                subtitle = tr(R.string.d_library_sign_in_subtitle),
                tag = "library_signed_out",
                actionLabel = tr(R.string.sign_in),
                onAction = onSignIn,
                actionTag = "library_sign_in",
                modifier = Modifier.weight(1f),
            )
            return@Column
        }

        // A folder opened inside Library (the shell may route it itself with onOpenFolder).
        if (openFolderId != null && onOpenFolder == null) {
            val folderId = openFolderId!!
            val allForFolder = remember(uiState, spotifyItems, isLoggedIn) {
                val data = (uiState as? LibraryUiState.Ready)?.data ?: LibraryData()
                val merged = if (isLoggedIn) data.withOwn(own) else own
                merged.playlists.filter { it.id != "LM" } + spotifyItems
            }
            val folderLoader: suspend (String) -> List<Song>? = { pid ->
                runCatching { ownLibrary?.songsOf(pid) ?: musicSource.playlist(pid).songs }.getOrNull()
            }
            FolderScreen(
                id = folderId,
                folders = folders,
                playlists = allForFolder,
                onBack = { openFolderId = null },
                onOpenPlaylist = { item -> openBrowseItem(item, emptyList(), tap, onNavigate) },
                onPlaySongs = onPlaySongs,
                onPlayTapped = onPlayTapped,
                onShuffleSongs = onShuffleSongs,
                onAddToQueue = onAddToQueue,
                ownLibrary = ownLibrary,
                loadSongs = folderLoader,
                songActions = songActions,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            return@Column
        }

        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
            tabs.forEach { tab ->
                FilterPill(label = tab.label, active = selectedTab == tab, onClick = { picked = tab }, tag = "library_tab_${tab.name.lowercase()}")
            }
        }
        Spacer(Modifier.height(spacing.md))

        when (val state = if (isLoggedIn) uiState else LibraryUiState.Ready(LibraryData())) {
            LibraryUiState.Loading -> ScreenLoadingState(label = tr(R.string.d_library_loading), tag = "library_loading", modifier = Modifier.weight(1f))
            is LibraryUiState.Error -> ScreenErrorState(
                title = tr(R.string.d_library_error), message = state.message, onRetry = { retryTick++ },
                tag = "library_error", retryTag = "library_retry", modifier = Modifier.weight(1f),
            )
            is LibraryUiState.Ready -> {
                val data = remember(state.data, own, isLoggedIn) { if (isLoggedIn) state.data.withOwn(own) else own }
                // The list is read once; an unlike here shows at once: a song seen liked here and no longer is left out.
                val likedIds = songActions.likedIds
                val seenLiked = remember(state.data, isLoggedIn) { HashSet<String>() }
                seenLiked += likedIds
                val likedSongs = remember(data, likedIds, settings.mergeLikedVideos) {
                    val shown = if (!songActions.enabled) data.likedSongs else data.likedSongs.filter { it.id in likedIds || it.id !in seenLiked }
                    mergeLikedVideos(shown, settings.mergeLikedVideos)
                }
                val albumSongs = remember(likedSongs, completedSongs, localTracks) {
                    (likedSongs + completedSongs + localTracks.map { it.song }).distinctBy { it.id }
                }

                LaunchedEffect(data.albums) {
                    if (data.albums.isNotEmpty()) order.noteAlbumsSeen(data.albums.map { it.id })
                }

                // ---- Playlists data
                val myPlaylists: List<PlaylistItem> = remember(data.playlists, spotifyItems) {
                    data.playlists.filter { it.id != "LM" } + spotifyItems
                }
                val spotifyIds = remember(spotifyItems) { spotifyItems.mapTo(HashSet()) { it.id } }
                val listed = remember(myPlaylists, hidden, hidden.size) { LibraryOrder.shownOf(myPlaylists, hidden, onlyHidden = false) }
                val hiddenCount = remember(myPlaylists, hidden) { LibraryOrder.shownOf(myPlaylists, hidden, onlyHidden = true).size }
                var showingHidden by remember { mutableStateOf(false) }
                var showingDownloaded by remember { mutableStateOf(false) }
                var showingFolders by remember { mutableStateOf(false) }
                val onlyHidden = showingHidden && hiddenCount > 0
                val onlyDownloadedLists = showingDownloaded && anyDownloads && !onlyHidden
                val onlyFolders = showingFolders && folders.isNotEmpty() && !onlyHidden && !onlyDownloadedLists
                val inFolders = remember(folders) { folders.flatMap { f -> f.playlists.map { it.removePrefix("VL") } }.toSet() }
                var playlistKind by remember { mutableStateOf(PlaylistKind.of(order.sortOf(PlaylistKind.KEY))) }
                val availableKinds = remember(myPlaylists, hidden, spotifyIds, spotifyItems) {
                    val visible = LibraryOrder.shownOf(myPlaylists, hidden, onlyHidden = false)
                    buildSet {
                        for (p in visible) add(playlistKindOf(p, spotifyIds))
                        if (spotifyItems.isNotEmpty()) add(PlaylistKind.SPOTIFY)
                    }
                }
                val showingKindFilter = !onlyHidden && !onlyFolders && !onlyDownloadedLists
                val activePlaylistKind = if (showingKindFilter && availableKinds.size > 1 && playlistKind in availableKinds) playlistKind else PlaylistKind.ALL
                EndWhenEmptied(hiddenCount) { showingHidden = false }
                EndWhenEmptied(folders.size) { showingFolders = false }
                EndWhenEmptied(doneIds.size) { showingDownloaded = false }
                val playlistSort = PlaylistSort.entries.firstOrNull { it.name == playlistSortName }
                    ?: if (playlistOrder.isEmpty()) PlaylistSort.LIBRARY else PlaylistSort.CUSTOM
                val (topFolders, otherFolders) = remember(folders, pinned) { LibraryOrder.pinnedFolders(folders, pinned) }
                val orderedPlaylists = remember(
                    listed, playlistOrder, playlistSort, pinned, onlyHidden, onlyDownloadedLists, activePlaylistKind, spotifyIds,
                    inFolders, keptPages, prismLibrary, doneIds, songDone, settings.behavior.keptPlaylists,
                ) {
                    val ordered = LibraryOrder.pinnedFirst(
                        when (playlistSort) {
                            PlaylistSort.CUSTOM -> LibraryOrder.inOrder(listed, playlistOrder)
                            PlaylistSort.LIBRARY -> listed
                            PlaylistSort.TITLE -> listed.sortedBy { it.title.lowercase() }
                        },
                        pinned,
                    )
                    when {
                        onlyDownloadedLists -> LibraryDownloaded.playlists(
                            ordered, settings.behavior.keptPlaylists,
                            { id -> prismLibrary?.list(id)?.songs ?: keptPages[PlaylistDownloads.keepKey(id)] },
                            songDone,
                        )
                        activePlaylistKind != PlaylistKind.ALL -> ordered.filter { playlistKindOf(it, spotifyIds) == activePlaylistKind }
                        else -> ordered.filterNot { !onlyHidden && it.id.removePrefix("VL") in inFolders }
                    }
                }

                // ---- Songs data
                var songsFrom by remember { mutableStateOf(SongsFrom.decode(order.sortOf(SongsFrom.KEY))) }
                val knownPlaylistIds = remember(myPlaylists) { myPlaylists.mapTo(HashSet()) { it.id } }
                val activeSongsFrom = remember(songsFrom, knownPlaylistIds) {
                    if (knownPlaylistIds.isNotEmpty()) songsFrom.onlyIn(knownPlaylistIds) else songsFrom
                }
                val selectedPlaylistSongs by produceState<Map<String, List<Song>>>(emptyMap(), activeSongsFrom.playlists, ownLibrary, musicSource, playlistsVersion) {
                    val out = HashMap<String, List<Song>>()
                    withContext(Dispatchers.IO) {
                        for (id in activeSongsFrom.playlists) {
                            val songs = runCatching { ownLibrary?.songsOf(id) ?: musicSource.playlist(id).songs }.getOrNull()
                            out[id] = songs.orEmpty()
                        }
                    }
                    value = out
                }
                val localSongs = remember(localTracks, activeSongsFrom.local) {
                    if (activeSongsFrom.local) localTracks.map { it.song } else emptyList()
                }
                val localTimes = remember(localByTime, activeSongsFrom.local) {
                    if (activeSongsFrom.local) localByTime else emptyMap()
                }
                val playlistTimes = remember(activeSongsFrom.playlists, prismLibrary) {
                    activeSongsFrom.playlists.associateWith { id -> prismLibrary?.list(id)?.addedAt ?: emptyMap() }
                }
                val mergedSongs = remember(
                    likedSongs, activeSongsFrom, selectedPlaylistSongs, downloadedSongs, smartDownloadedSongs, localSongs,
                    playlistTimes, downloadedTimes, smartDownloadedTimes, localTimes,
                ) {
                    SongsFrom.mergeTimed(
                        likedSongs,
                        activeSongsFrom.playlists.map { selectedPlaylistSongs[it].orEmpty() },
                        activeSongsFrom,
                        downloads = downloadedSongs,
                        smartDownloads = smartDownloadedSongs,
                        local = localSongs,
                        playlistAt = playlistTimes,
                        downloadAt = downloadedTimes,
                        smartDownloadAt = smartDownloadedTimes,
                        localAt = localTimes,
                    )
                }
                val songsBase = mergedSongs.songs
                val songsAddedAt = mergedSongs.addedAt
                val hasAnySongs = songsBase.isNotEmpty() || pinnedSongs.isNotEmpty()
                val onlyDownloadedSongs = songsDownloadedOnly && anyDownloads
                var songSort by remember {
                    mutableStateOf(SongSort.entries.firstOrNull { it.name == order.sortOf(LibraryOrder.KEY_SONGS) } ?: SongSort.RECENT)
                }
                var songQuery by remember { mutableStateOf("") }
                var choosingFrom by remember { mutableStateOf(false) }
                // Pinned songs lead under every sort (newest pin first), using live Song data when in the selected
                // sources; the current sort applies only to the non-pinned remainder.
                val sortedSongs = remember(songsBase, pinnedSongs, songsAddedAt, songSort) {
                    val (pinnedBlock, unpinned) = com.prism.music.data.PinnedSongs.splitForLibrary(songsBase, pinnedSongs)
                    val sortedUnpinned = when (songSort) {
                        SongSort.RECENT -> unpinned
                        SongSort.ADDED -> unpinned.sortedByDescending { songsAddedAt[it.id] ?: 0L }
                        SongSort.TITLE -> unpinned.sortedBy { it.title.lowercase() }
                        SongSort.ARTIST -> unpinned.sortedWith(compareBy<Song> { it.primaryArtist.lowercase() }.thenBy { it.album?.title?.lowercase() ?: "" })
                        SongSort.ALBUM -> unpinned.sortedWith(compareBy<Song> { it.album?.title?.lowercase() ?: "\uFFFF" }.thenBy { it.title.lowercase() })
                    }
                    if (pinnedBlock.isEmpty()) sortedUnpinned else pinnedBlock + sortedUnpinned
                }
                val downloadedFilteredSongs = remember(sortedSongs, onlyDownloadedSongs, doneIds, activeSongsFrom.local) {
                    if (onlyDownloadedSongs) LibraryDownloaded.songs(sortedSongs, songDone, includeLocal = activeSongsFrom.local) else sortedSongs
                }
                val songHayCache = remember { SongHaystackCache() }
                val songHay = remember(downloadedFilteredSongs, songQuery) {
                    if (songQuery.isBlank()) emptyMap() else songHayCache.update(downloadedFilteredSongs, emptyMap())
                }
                val songsByName = remember(downloadedFilteredSongs, songQuery, songHay) {
                    val words = libraryWords(songQuery)
                    when {
                        songQuery.isBlank() -> downloadedFilteredSongs
                        words.isEmpty() -> downloadedFilteredSongs.filter { s -> libraryMatches(songQuery, s.title, s.artistText, s.album?.title.orEmpty()) }
                        else -> downloadedFilteredSongs.filter { s -> words.all { it in songHay[s.id].orEmpty() } }
                    }
                }
                val shownSongs = remember(songsByName) { songsTransform(songsByName) }
                // Songs has its own dedup scope; hiding collapses duplicate groups to one row and keeps the rest in the
                // queue. With hiding off nothing is allocated and the list renders exactly as before.
                var expandedDedup by remember(selectedTab, shownSongs) { mutableStateOf(emptySet<String>()) }
                val dedup = rememberDedupList(shownSongs, DedupScope.SONGS, expanded = expandedDedup, buildLines = false, preferredIds = pinnedSongOrder)
                val dedupController = LocalDedup.current
                val dedupOutdated = rememberDedupOutdated(dedupController)
                var dedupSheet by remember { mutableStateOf(false) }
                val playableSongs = remember(shownSongs, dedup) { dedup.queue(shownSongs.filter { !it.unavailable }) }

                // ---- Albums data
                var albumSort by remember { mutableStateOf(AlbumSort.of(order.sortOf(LibraryOrder.KEY_ALBUMS))) }
                var albumKind by remember { mutableStateOf(AlbumKind.entries.firstOrNull { it.name == order.sortOf(LibraryOrder.KEY_ALBUMS_KIND) } ?: AlbumKind.ALL) }
                var albumQuery by remember { mutableStateOf("") }
                val albumKinds = remember(data.albums) { data.albums.map { AlbumKind.ALBUMS.shows(it) }.toSet() }
                val kindInForce = albumKindInForce(albumKind, albumKinds)
                val albumCounts = remember(albumSongs) {
                    val byId = HashMap<String, Int>()
                    val byTitle = HashMap<String, Int>()
                    for (s in albumSongs) {
                        s.album?.id?.takeIf { it.isNotBlank() }?.let { id -> byId[id] = (byId[id] ?: 0) + 1 }
                        s.album?.title?.lowercase()?.let { t -> byTitle[t] = (byTitle[t] ?: 0) + 1 }
                    }
                    byId to byTitle
                }
                val albumArtists = remember(albumSongs) {
                    albumSongs.mapNotNull { s -> s.album?.id?.let { it to s.primaryArtist } }.toMap()
                }
                fun artistOf(a: BrowseItem): String =
                    albumArtists[a.id] ?: a.subtitle.split(" • ").firstOrNull { it != "Album" && it != "Single" && it != "EP" }?.takeIf { it.isNotBlank() } ?: ""
                val savedAlbumTimes = remember(savedAlbumsList) { savedAlbumsList.associate { it.id to it.savedAt } }
                val sortedAlbums = remember(data.albums, albumSort, albumCounts, downloadedPerAlbum, albumsSeen, savedAlbumTimes) {
                    fun downloaded(a: BrowseItem) = downloadedPerAlbum.first[a.id] ?: downloadedPerAlbum.second[a.title.lowercase()] ?: 0
                    when (albumSort) {
                        AlbumSort.LIBRARY -> data.albums
                        AlbumSort.DOWNLOADED -> data.albums.sortedByDescending { downloaded(it) }
                        AlbumSort.MOST -> data.albums.sortedByDescending { albumCounts.first[it.id] ?: 0 }
                        AlbumSort.TITLE -> data.albums.sortedBy { it.title.lowercase() }
                        AlbumSort.ARTIST -> data.albums.sortedWith(compareBy<AlbumItem> { artistOf(it).lowercase() }.thenBy { it.title.lowercase() })
                        AlbumSort.ADDED -> albumsRecentlyAdded(data.albums, savedAlbumTimes, albumsSeen)
                    }
                }
                val single = tr(R.string.single)
                val onlyDownloadedAlbums = albumsDownloadedOnly && anyDownloads
                val shownAlbums = remember(sortedAlbums, kindInForce, albumQuery, pinned, onlyDownloadedAlbums, downloadedPerAlbum) {
                    val base = if (onlyDownloadedAlbums) LibraryDownloaded.albums(sortedAlbums, downloadedPerAlbum.first, downloadedPerAlbum.second) else sortedAlbums
                    LibraryOrder.pinnedFirst(
                        base.filter { a ->
                            kindInForce.shows(a) && (albumQuery.isBlank() ||
                                libraryMatches(albumQuery, *arrayOf(a.title, *albumNames(a.subtitle, single).toTypedArray())))
                        },
                        pinned,
                    )
                }

                // ---- Artists data
                var artistSort by remember {
                    mutableStateOf(ArtistSort.entries.firstOrNull { it.name == order.sortOf(LibraryOrder.KEY_ARTISTS) } ?: ArtistSort.LIBRARY)
                }
                var artistQuery by remember { mutableStateOf("") }
                val favoriteIds = remember(favoriteArtists, data.artists) {
                    favoriteArtists + data.artists.filter { it.subtitle.equals(tr(R.string.favorite), ignoreCase = true) }.map { it.id }
                }
                val artistCounts = remember(albumSongs) {
                    val byId = HashMap<String, Int>()
                    val byName = HashMap<String, Int>()
                    for (s in albumSongs) for (a in s.artists) {
                        a.id?.takeIf { it.isNotBlank() }?.let { id -> byId[id] = (byId[id] ?: 0) + 1 }
                        byName[a.name.lowercase()] = (byName[a.name.lowercase()] ?: 0) + 1
                    }
                    byId to byName
                }
                fun artistCount(a: ArtistItem): Int = artistCounts.first[a.id] ?: artistCounts.second[a.title.lowercase()] ?: 0
                val sortedArtists = remember(data.artists, artistSort, artistCounts, favoriteIds) {
                    when (artistSort) {
                        ArtistSort.LIBRARY -> data.artists
                        ArtistSort.MOST -> data.artists.sortedWith(
                            compareByDescending<ArtistItem> { it.id in favoriteIds }.thenByDescending { artistCount(it) },
                        )
                        ArtistSort.NAME -> sortArtistsByName(data.artists, { it.id in favoriteIds }, { it.title })
                    }
                }
                val shownArtists = remember(sortedArtists, artistQuery, pinned) {
                    LibraryOrder.pinnedFirst(
                        if (artistQuery.isBlank()) sortedArtists else sortedArtists.filter { libraryMatches(artistQuery, it.title) },
                        pinned,
                    )
                }

                // ---- History data
                var historyQuery by remember { mutableStateOf("") }
                var historyLimit by remember { mutableIntStateOf(HISTORY_PAGE_SIZE) }
                var historyUndo by remember { mutableStateOf<HistoryData.Removed?>(null) }
                val historyRows by produceState(emptyList<HistoryRow>(), historyStore, historyLimit, selectedTab) {
                    value = emptyList()
                    if (selectedTab == LibraryTab.HISTORY) {
                        runCatching { historyStore.rows(historyLimit).collect { value = it } }
                    }
                }
                val historySearchRows by produceState<List<HistoryRow>?>(null, historyQuery, historyLimit, historyRows, historyStore, selectedTab) {
                    if (selectedTab != LibraryTab.HISTORY || historyQuery.isBlank()) {
                        value = null
                    } else {
                        value = runCatching { historyStore.search(historyQuery.trim(), historyLimit) }.getOrNull()
                    }
                }
                val historyShownRows = when {
                    selectedTab != LibraryTab.HISTORY -> emptyList()
                    historyQuery.isBlank() -> historyRows
                    else -> historySearchRows ?: historyRows
                }
                val historyDays = remember(selectedTab, historyShownRows) {
                    if (selectedTab == LibraryTab.HISTORY) historyByDay(historyShownRows) else emptyList()
                }
                val historyTimeFormat = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }

                // ---- Playlists states & derived lists
                var playlistQuery by remember { mutableStateOf("") }
                var rearranging by remember { mutableStateOf(false) }
                val searchingPlaylists = playlistQuery.isNotBlank() && !rearranging
                val foundFolders = remember(folders, playlistQuery, onlyHidden, onlyFolders, topFolders, otherFolders, onlyDownloadedLists, activePlaylistKind) {
                    when {
                        onlyHidden || onlyDownloadedLists || activePlaylistKind != PlaylistKind.ALL -> emptyList()
                        playlistQuery.isNotBlank() -> folders.filter { libraryMatches(playlistQuery, it.name) }
                        onlyFolders -> topFolders + otherFolders
                        else -> otherFolders
                    }
                }
                val foundPlaylists = remember(listed, orderedPlaylists, playlistQuery, pinned, onlyFolders, onlyDownloadedLists, activePlaylistKind) {
                    if (onlyFolders) emptyList()
                    else if (playlistQuery.isBlank()) orderedPlaylists
                    else if (onlyDownloadedLists || activePlaylistKind != PlaylistKind.ALL) orderedPlaylists.filter { libraryMatches(playlistQuery, it.title) }
                    else {
                        val inList = orderedPlaylists.mapTo(HashSet()) { it.id }
                        LibraryOrder.pinnedFirst(orderedPlaylists + listed.filter { it.id !in inList }, pinned)
                            .filter { libraryMatches(playlistQuery, it.title) }
                    }
                }
                var foldersLastOverride by remember { mutableStateOf<Boolean?>(null) }
                val foldersLast = foldersLastOverride ?: settings.library.foldersLast
                fun setFoldersLast(last: Boolean) {
                    foldersLastOverride = last
                    runCatching { settingsRepo?.setLibraryFoldersLast(last) }
                }
                var openingLink by remember { mutableStateOf(false) }
                var newFolder by remember { mutableStateOf(false) }
                var foldering by remember { mutableStateOf<PlaylistItem?>(null) }
                var playlistMenu by remember { mutableStateOf<PlaylistItem?>(null) }
                var folderMenu by remember { mutableStateOf<com.prism.music.data.PlaylistFolder?>(null) }
                var deleting by remember { mutableStateOf<PlaylistItem?>(null) }
                var albumMenu by remember { mutableStateOf<AlbumItem?>(null) }
                var artistMenu by remember { mutableStateOf<ArtistItem?>(null) }
                var folderNotice by remember { mutableStateOf<String?>(null) }

                fun saveOrder(list: List<BrowseItem>) {
                    order.setPlaylistOrder(list.map { it.id })
                    order.setPlaylistSort(PlaylistSort.CUSTOM.name)
                }
                fun runFolderPlay(folder: com.prism.music.data.PlaylistFolder, shuffle: Boolean, queue: Boolean) {
                    val inside = folder.playlists.mapNotNull { pid -> myPlaylists.firstOrNull { PrismLibrary.samePlaylist(it.id, pid) } }
                    scope.launch {
                        val songs = loadFolderSongs(inside) { pid ->
                            runCatching { ownLibrary?.songsOf(pid) ?: musicSource.playlist(pid).songs }.getOrNull()
                        }
                        if (songs.isEmpty()) folderNotice = tr(R.string.nothing_to_play_in, folder.name)
                        else when {
                            queue -> onAddToQueue?.invoke(songs)
                            shuffle -> onShuffleSongs?.invoke(songs) ?: onPlaySongs(songs.shuffled(), 0)
                            else -> onPlaySongs(songs, 0)
                        }
                    }
                }
                fun isPinned(item: BrowseItem): Boolean =
                    pinned.any { it.removePrefix("VL") == item.id.removePrefix("VL") || it == LibraryOrder.folderPin(item.id) }
                fun togglePin(item: BrowseItem) {
                    val on = isPinned(item)
                    val existing = pinned.firstOrNull { it.removePrefix("VL") == item.id.removePrefix("VL") } ?: item.id
                    order.setPinned(existing, !on)
                }
                fun removePlays(ids: List<Long>) {
                    if (ids.isEmpty()) return
                    scope.launch {
                        val removed = historyStore.remove(ids) ?: return@launch
                        historyUndo = removed
                        onHistoryChanged?.invoke()
                    }
                }
                fun removeAllPlaysOf(songId: String) {
                    scope.launch {
                        val removed = historyStore.removeAllOfSong(songId) ?: return@launch
                        historyUndo = removed
                        onHistoryChanged?.invoke()
                    }
                }

                val tabsEmpty = when (selectedTab) {
                    LibraryTab.PLAYLISTS -> data.isEmpty && spotifyItems.isEmpty() && !(isLoggedIn && hasUploads) && smartLists.isEmpty() && folders.isEmpty()
                    LibraryTab.SONGS -> !hasAnySongs && activeSongsFrom.isDefault
                    LibraryTab.ALBUMS -> data.albums.isEmpty()
                    LibraryTab.ARTISTS -> data.artists.isEmpty()
                    LibraryTab.TAGS -> tagSummaries.isEmpty()
                    LibraryTab.HISTORY, LibraryTab.DOWNLOADS -> false
                }
                if (tabsEmpty) {
                    if (selectedTab == LibraryTab.PLAYLISTS) ScreenEmptyState(
                        title = tr(R.string.d_library_empty_title), subtitle = tr(R.string.d_library_empty_subtitle),
                        tag = "library_empty", modifier = Modifier.weight(1f),
                    ) else ScreenEmptyState(
                        title = tr(R.string.d_library_tab_empty, selectedTab.label.lowercase()), tag = "library_empty", modifier = Modifier.weight(1f),
                    )
                } else {

                val places = LibraryTab.entries.associateWith { key(it) { rememberLazyListState() } }
                val gap = spacing.md

                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (selectedTab == LibraryTab.SONGS) {
                        LazyColumn(
                            Modifier.fillMaxSize().testTag("library_songs"),
                            state = places.getValue(LibraryTab.SONGS),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            item(key = "songsHeader") {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        tr(if (activeSongsFrom.isDefault) R.string.liked_songs else R.string.songs),
                                        style = MaterialTheme.typography.headlineSmall, color = colors.material.onSurface,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        if (playableSongs.isNotEmpty()) {
                                            PrimaryActionButton(
                                                label = tr(R.string.widget_play), icon = PrismIcons.Play,
                                                onClick = { onPlaySongs(playableSongs, 0) }, tag = "library_liked_play",
                                                outlined = PrismDesktopTheme.settings.shapes.playOutlined,
                                            )
                                            SecondaryActionButton(
                                                label = tr(R.string.shuffle), icon = PrismIcons.Shuffle,
                                                onClick = { onShuffleSongs?.invoke(playableSongs) ?: onPlaySongs(playableSongs.shuffled(), 0) },
                                                tag = "library_liked_shuffle",
                                            )
                                        }
                                        if (shownSongs.isNotEmpty() || dedup.enabled) {
                                            DedupToggle(DedupScope.SONGS, dedup.enabled, onOpenManager = { dedupSheet = true })
                                        }
                                    }
                                }
                            }
                            if (dedup.enabled && dedupOutdated) item(key = "dedupOutdated") {
                                DedupOutdatedLine(modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
                            }
                            item(key = "songsChips") {
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    LibraryChip(
                                        label = tr(R.string.songs_from_button), active = !activeSongsFrom.isDefault,
                                        onClick = { choosingFrom = true }, tag = "songsFrom",
                                        icon = PhoneIcons.named("QueueMusic"),
                                    )
                                    if (anyDownloads) {
                                        Box(
                                            Modifier.clickable { songsDownloadedOnly = !songsDownloadedOnly }.testTag("downloadedSongs"),
                                        ) {
                                            LibraryChip(
                                                label = tr(R.string.downloaded), active = onlyDownloadedSongs,
                                                onClick = { songsDownloadedOnly = !songsDownloadedOnly }, tag = "library_downloaded_songs",
                                                icon = PhoneIcons.named("DownloadDone"),
                                            )
                                        }
                                    }
                                }
                            }
                            if (hasAnySongs) item(key = "songsSearch") {
                                LibrarySearchField(
                                    query = songQuery,
                                    hint = if (activeSongsFrom.isDefault) tr(R.string.search_liked_songs) else tr(R.string.search_these_songs),
                                    onQueryChange = { songQuery = it },
                                    tag = "library_search_songs",
                                    modifier = Modifier.padding(vertical = 2.dp),
                                )
                            }
                            if (hasAnySongs) item(key = "songsSort") {
                                val visibleCount = if (dedup.enabled) dedup.lines.count { !it.alternative } else shownSongs.size
                                LibrarySortBar(
                                    countText = songCount(visibleCount),
                                    options = SongSort.entries,
                                    selected = songSort,
                                    label = { if (it == SongSort.RECENT && !activeSongsFrom.isDefault) tr(R.string.original_order) else it.label },
                                    onSelect = { songSort = it; order.setSort(LibraryOrder.KEY_SONGS, it.name) },
                                    tag = "library_song_sort",
                                    optionTag = { it.name.lowercase() },
                                )
                            }
                            if (hasAnySongs && shownSongs.isEmpty() && songQuery.isNotBlank()) item(key = "songsNone") {
                                Column(Modifier.fillMaxWidth().padding(vertical = 24.dp).testTag("library_songs_none"), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(tr(R.string.no_matches), style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface)
                                    Text(tr(R.string.nothing_in_matches, tr(R.string.songs), songQuery.trim()) + ".", style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
                                }
                            }
                            if (dedup.enabled) {
                                itemsIndexed(dedup.lines, key = { i, line -> "${line.song.id}:$i" }) { idx, line ->
                                    val song = line.song
                                    val groupId = line.groupId
                                    val extra = buildList {
                                        if (line.isGroup && groupId != null) add(
                                            SongMenuExtra(
                                                label = line.groupActionLabel(expandedDedup) ?: tr(R.string.dedup_off),
                                                onClick = { expandedDedup = toggleDedupGroup(expandedDedup, groupId) },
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
                                        { expandedDedup = toggleDedupGroup(expandedDedup, groupId) }
                                    } else null
                                    CollectionTrackRow(
                                        index = idx,
                                        song = song,
                                        showIndex = true,
                                        showCover = true,
                                        listSize = dedup.lines.size,
                                        onClick = {
                                            // An opened alternative plays that exact version; normal rows play the deduped queue.
                                            val list = if (line.alternative) shownSongs.filter { !it.unavailable } else playableSongs
                                            val playIdx = list.indexOfFirst { it.id == song.id }
                                            if (playIdx >= 0) tap(list, playIdx)
                                        },
                                        onArtistClick = { ref -> ref.id?.takeIf { it.isNotBlank() }?.let { aid -> onNavigate(Route.Artist(aid, ref.name)) } },
                                        songActions = songActions,
                                        extraActions = extra,
                                        representative = line.representative,
                                        badgeText = badge,
                                        onBadgeClick = badgeClick,
                                        badgeTag = badgeTag,
                                        onUnpin = if (!line.alternative && song.id in pinnedSongIds) ({ order.setSongPinned(song, false) }) else null,
                                        modifier = Modifier.testTag("library_song_${song.id}"),
                                    )
                                }
                            } else {
                                itemsIndexed(shownSongs, key = { _, s -> s.id }) { idx, song ->
                                    TrackRow(
                                        index = idx, song = song, showIndex = true, showCover = true,
                                        onClick = {
                                            val playIdx = playableSongs.indexOfFirst { it.id == song.id }
                                            if (playIdx >= 0) tap(playableSongs, playIdx)
                                        },
                                        onArtistClick = { ref -> ref.id?.takeIf { it.isNotBlank() }?.let { aid -> onNavigate(Route.Artist(aid, ref.name)) } },
                                        songActions = songActions,
                                        listSize = shownSongs.size,
                                        onUnpin = if (song.id in pinnedSongIds) ({ order.setSongPinned(song, false) }) else null,
                                        modifier = Modifier.testTag("library_song_${song.id}"),
                                    )
                                }
                            }
                            item { Spacer(Modifier.height(spacing.lg)) }
                        }
                    } else {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            val across = rememberAcross(maxWidth.value)
                            LazyColumn(
                                Modifier.fillMaxSize().testTag("library_${selectedTab.name.lowercase()}"),
                                state = places.getValue(selectedTab),
                            ) {
                                when (selectedTab) {
                                    LibraryTab.PLAYLISTS -> {
                                        val asList = libraryAsList(settings, LibraryTab.PLAYLISTS)
                                        val tiles = libraryTiles(
                                            settings, tabs, data, likedSongs.size, onNavigate, onNewPlaylist.takeIf { isLoggedIn },
                                            isLoggedIn && hasUploads, offline,
                                        ) { picked = it }
                                        val folderTile: @Composable (com.prism.music.data.PlaylistFolder) -> Unit = { f ->
                                            val first = f.playlists.firstNotNullOfOrNull { id -> myPlaylists.firstOrNull { PrismLibrary.samePlaylist(it.id, id) } }
                                            FolderTile(f, first, asList, onOpen = { onOpenFolder?.invoke(f.id) ?: run { openFolderId = f.id } }, onMenu = { folderMenu = f })
                                        }
                                        val folderSection: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
                                            if (foundFolders.isNotEmpty()) {
                                                item(key = "folders") {
                                                    if (asList) Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(bottom = gap)) {
                                                        foundFolders.forEach { f -> folderTile(f) }
                                                    } else {
                                                        Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(bottom = gap)) {
                                                            foundFolders.chunked(across).forEach { row ->
                                                                GridRow(row, across) { f -> FolderTile(f, f.playlists.firstNotNullOfOrNull { id -> myPlaylists.firstOrNull { PrismLibrary.samePlaylist(it.id, id) } }, asList = false, onOpen = { onOpenFolder?.invoke(f.id) ?: run { openFolderId = f.id } }, onMenu = { folderMenu = f }) }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        val searchCount = myPlaylists.size + folders.size
                                        if (!rearranging && (playlistQuery.isNotBlank() || searchCount >= LIBRARY_SEARCH_FROM)) item(key = "playlistsSearch") {
                                            LibrarySearchField(
                                                query = playlistQuery,
                                                hint = tr(R.string.search_playlists),
                                                onQueryChange = { playlistQuery = it },
                                                tag = "library_search_playlists",
                                                modifier = Modifier.padding(vertical = 2.dp),
                                            )
                                        }
                                        if (searchingPlaylists) {
                                            // Only what matches: tiles, sort and buttons return when the search is cleared.
                                            if (foundFolders.isEmpty() && foundPlaylists.isEmpty()) item(key = "playlistsNone") {
                                                Column(Modifier.fillMaxWidth().padding(vertical = 24.dp).testTag("library_playlists_none"), horizontalAlignment = Alignment.CenterHorizontally) {
                                                    Text(tr(R.string.no_matches), style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface)
                                                    Text(tr(R.string.nothing_in_matches, tr(R.string.playlists), playlistQuery.trim()) + ".", style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
                                                }
                                            }
                                            folderSection.invoke(this)
                                            if (foundPlaylists.isNotEmpty()) browseItems(foundPlaylists, asList, across, gap, "library_playlists", tap, onNavigate) { item ->
                                                (item as? PlaylistItem)?.let { playlistMenu = it }
                                            }
                                        } else if (rearranging) {
                                            item(key = "rearrange") {
                                                Column(Modifier.fillMaxWidth().padding(bottom = gap).testTag("library_rearrange_list")) {
                                                    Row(
                                                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    ) {
                                                        Text(
                                                            tr(R.string.hold_and_drag_or_the_grip),
                                                            style = MaterialTheme.typography.labelLarge,
                                                            color = colors.material.onSurfaceVariant,
                                                            modifier = Modifier.weight(1f),
                                                        )
                                                        LibraryChip(tr(R.string.done), true, { rearranging = false }, "library_rearrange", icon = PhoneIcons.named("Check"))
                                                    }
                                                    orderedPlaylists.forEachIndexed { i, p ->
                                                        Row(
                                                            Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("rearrange_${p.id}"),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                        ) {
                                                            CoverArt(p.thumbnail, p.id.ifBlank { p.title }, shape = PrismDesktopTheme.shapes.smallArt, modifier = Modifier.size(44.dp), contentDescription = p.title)
                                                            Text(p.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                            TextButton(
                                                                onClick = {
                                                                    if (i > 0) {
                                                                        val next = orderedPlaylists.toMutableList()
                                                                        val moved = next.removeAt(i)
                                                                        next.add(i - 1, moved)
                                                                        saveOrder(next)
                                                                    }
                                                                },
                                                                enabled = i > 0,
                                                                modifier = Modifier.testTag("rearrange_up_${p.id}"),
                                                            ) { Text("â†‘") }
                                                            TextButton(
                                                                onClick = {
                                                                    if (i < orderedPlaylists.lastIndex) {
                                                                        val next = orderedPlaylists.toMutableList()
                                                                        val moved = next.removeAt(i)
                                                                        next.add(i + 1, moved)
                                                                        saveOrder(next)
                                                                    }
                                                                },
                                                                enabled = i < orderedPlaylists.lastIndex,
                                                                modifier = Modifier.testTag("rearrange_down_${p.id}"),
                                                            ) { Text("â†“") }
                                                        }
                                                    }
                                                }
                                            }
                                        } else {
                                            // Pinned folders lead, above the tiles, however the playlists are sorted.
                                            if (topFolders.isNotEmpty() && !onlyHidden && !onlyFolders && !onlyDownloadedLists && activePlaylistKind == PlaylistKind.ALL) {
                                                item(key = "pinnedFolders") {
                                                    if (asList) Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(bottom = gap)) {
                                                        topFolders.forEach { f -> folderTile(f) }
                                                    } else {
                                                        Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(bottom = gap)) {
                                                            topFolders.chunked(across).forEach { row ->
                                                                GridRow(row, across) { f -> FolderTile(f, f.playlists.firstNotNullOfOrNull { id -> myPlaylists.firstOrNull { PrismLibrary.samePlaylist(it.id, id) } }, asList = false, onOpen = { onOpenFolder?.invoke(f.id) ?: run { openFolderId = f.id } }, onMenu = { folderMenu = f }) }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                            val playlistsPart: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
                                                val showSort = myPlaylists.size > 1 || (folders.isNotEmpty() && myPlaylists.isNotEmpty())
                                                if (playlistQuery.isBlank() && showSort) item(key = "playlistSort") {
                                                    LibrarySortBar(
                                                        countText = trp(R.plurals.n_playlists, if (activePlaylistKind == PlaylistKind.ALL) myPlaylists.size else foundPlaylists.size),
                                                        options = PlaylistSort.entries,
                                                        selected = playlistSort,
                                                        label = { it.label },
                                                        onSelect = { order.setPlaylistSort(it.name) },
                                                        tag = "playlistSortBar",
                                                        optionTag = { it.name.lowercase() },
                                                        modifier = Modifier.padding(vertical = 2.dp),
                                                    )
                                                }
                                                item(key = "playlistChips") {
                                                    Row(
                                                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp)
                                                            .testTag("playlistChipRow"),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    ) {
                                                        if ("LINK" !in settings.library.hideButtons) LibraryChip(tr(R.string.open_a_link), false, { openingLink = true }, "library_open_link", icon = PhoneIcons.named("Link"))
                                                        if ("FOLDER" !in settings.library.hideButtons) LibraryChip(tr(R.string.new_folder), false, { newFolder = true }, "library_new_folder", icon = PhoneIcons.named("Folder"))
                                                        if (LibraryViews.mayRearrange(myPlaylists.size, onlyHidden, onlyFolders, onlyDownloadedLists, activePlaylistKind != PlaylistKind.ALL)) {
                                                            LibraryChip(
                                                                label = if (rearranging) tr(R.string.done) else tr(R.string.rearrange),
                                                                active = rearranging,
                                                                onClick = {
                                                                    if (!rearranging) saveOrder(orderedPlaylists)
                                                                    rearranging = !rearranging
                                                                },
                                                                tag = "library_rearrange",
                                                                icon = if (rearranging) PhoneIcons.named("Check") else PhoneIcons.named("SwapVertical"),
                                                            )
                                                        }
                                                        if (availableKinds.size > 1) {
                                                            val kindChips = listOf(
                                                                PlaylistKind.ALL to tr(R.string.all),
                                                                PlaylistKind.YOURS to tr(R.string.yours),
                                                                PlaylistKind.SAVED to tr(R.string.saved_2),
                                                                PlaylistKind.SPOTIFY to tr(R.string.from_spotify),
                                                            ).filter { (k, _) -> k == PlaylistKind.ALL || k in availableKinds }
                                                            for ((kind, label) in kindChips) {
                                                                LibraryChip(
                                                                    label = label,
                                                                    active = showingKindFilter && activePlaylistKind == kind,
                                                                    onClick = {
                                                                        playlistKind = kind
                                                                        order.setSort(PlaylistKind.KEY, kind.name)
                                                                        showingHidden = false
                                                                        showingFolders = false
                                                                        showingDownloaded = false
                                                                    },
                                                                    tag = "playlistKind:${kind.name}",
                                                                )
                                                            }
                                                        }
                                                        if (folders.isNotEmpty()) LibraryChip(
                                                            label = tr(if (foldersLast) R.string.folders_last else R.string.folders_first),
                                                            active = false,
                                                            onClick = { setFoldersLast(!foldersLast) },
                                                            tag = "library_folders_order",
                                                            icon = PhoneIcons.named("Folder"),
                                                        )
                                                        if (folders.isNotEmpty()) LibraryChip(
                                                            label = tr(R.string.folders),
                                                            active = onlyFolders,
                                                            onClick = { showingFolders = !onlyFolders; showingHidden = false; showingDownloaded = false },
                                                            tag = "onlyFolders",
                                                            icon = PhoneIcons.named("Folder"),
                                                        )
                                                        if (anyDownloads) {
                                                            val toggleDownloaded = { showingDownloaded = !onlyDownloadedLists; showingHidden = false; showingFolders = false }
                                                            Box(Modifier.clickable(onClick = toggleDownloaded).testTag("downloadedPlaylists")) {
                                                                LibraryChip(
                                                                    label = tr(R.string.downloaded),
                                                                    active = onlyDownloadedLists,
                                                                    onClick = toggleDownloaded,
                                                                    tag = "library_downloaded_playlists",
                                                                    icon = PhoneIcons.named("DownloadDone"),
                                                                )
                                                            }
                                                        }
                                                        if (hiddenCount > 0) LibraryChip(
                                                            label = tr(R.string.hidden_n, hiddenCount),
                                                            active = onlyHidden,
                                                            onClick = { showingHidden = !onlyHidden; showingFolders = false; showingDownloaded = false },
                                                            tag = "hiddenPlaylists",
                                                            icon = PhoneIcons.named("Hidden"),
                                                        )
                                                    }
                                                }
                                                if (foldersLast) {
                                                    if (foundPlaylists.isNotEmpty()) browseItems(foundPlaylists, asList, across, gap, "library_playlists", tap, onNavigate) { item ->
                                                        (item as? PlaylistItem)?.let { playlistMenu = it }
                                                    }
                                                    folderSection.invoke(this)
                                                } else {
                                                    folderSection.invoke(this)
                                                    if (foundPlaylists.isNotEmpty()) browseItems(foundPlaylists, asList, across, gap, "library_playlists", tap, onNavigate) { item ->
                                                        (item as? PlaylistItem)?.let { playlistMenu = it }
                                                    }
                                                }
                                            }
                                            val tilesPart: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
                                                if (tiles.isNotEmpty()) item(key = "tiles") { Box(Modifier.padding(bottom = gap)) { TilesView(tiles, asList, across) } }
                                            }
                                            if (settings.library.playlistsFirst && myPlaylists.isNotEmpty()) {
                                                playlistsPart.invoke(this)
                                                item(key = "tilesGap") { Spacer(Modifier.height(8.dp)) }
                                                tilesPart.invoke(this)
                                            } else {
                                                tilesPart.invoke(this)
                                                playlistsPart.invoke(this)
                                            }
                                            folderNotice?.let { n -> item(key = "folderNotice") { Text(n, style = MaterialTheme.typography.bodySmall, color = colors.material.error, modifier = Modifier.padding(4.dp)) } }
                                        }
                                    }
                                    LibraryTab.ALBUMS -> {
                                        val asList = libraryAsList(settings, LibraryTab.ALBUMS)
                                        if (albumQuery.isNotBlank() || data.albums.size >= LIBRARY_SEARCH_FROM) item(key = "albumSearch") {
                                            LibrarySearchField(
                                                query = albumQuery, hint = tr(R.string.search_albums),
                                                onQueryChange = { albumQuery = it }, tag = "library_search_albums",
                                                modifier = Modifier.padding(vertical = 2.dp),
                                            )
                                        }
                                        item(key = "albumSort") {
                                            if (data.albums.isNotEmpty()) LibrarySortBar(
                                                countText = trp(R.plurals.n_albums, if (albumQuery.isBlank() && !onlyDownloadedAlbums) data.albums.size else shownAlbums.size),
                                                options = AlbumSort.entries,
                                                selected = albumSort,
                                                label = { it.label },
                                                onSelect = { albumSort = it; order.setSort(LibraryOrder.KEY_ALBUMS, it.name) },
                                                tag = "library_album_sort",
                                                optionTag = { it.name.lowercase() },
                                                modifier = Modifier.padding(vertical = 2.dp),
                                            )
                                        }
                                        if (data.albums.isNotEmpty() && (albumKinds.size > 1 || anyDownloads)) item(key = "albumChips") {
                                            Row(
                                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                if (albumKinds.size > 1) for ((kind, label) in listOf(AlbumKind.ALL to tr(R.string.all), AlbumKind.ALBUMS to tr(R.string.albums), AlbumKind.SINGLES to tr(R.string.singles_eps))) {
                                                    LibraryChip(
                                                        label = label,
                                                        active = albumKind == kind,
                                                        onClick = { albumKind = kind; order.setSort(LibraryOrder.KEY_ALBUMS_KIND, kind.name) },
                                                        tag = "albumKind:${kind.name}",
                                                    )
                                                }
                                                if (anyDownloads) {
                                                    val toggle = { albumsDownloadedOnly = !albumsDownloadedOnly }
                                                    Box(Modifier.clickable(onClick = toggle).testTag("downloadedAlbums")) {
                                                        LibraryChip(
                                                            label = tr(R.string.downloaded),
                                                            active = onlyDownloadedAlbums,
                                                            onClick = toggle,
                                                            tag = "library_downloaded_albums",
                                                            icon = PhoneIcons.named("DownloadDone"),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        if (data.albums.isNotEmpty() && shownAlbums.isEmpty() && albumQuery.isNotBlank()) item(key = "albumsNone") {
                                            Column(Modifier.fillMaxWidth().padding(vertical = 24.dp).testTag("library_albums_none"), horizontalAlignment = Alignment.CenterHorizontally) {
                                                Text(tr(R.string.no_matches), style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface)
                                                Text(tr(R.string.nothing_in_matches, tr(R.string.albums), albumQuery.trim()) + ".", style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
                                            }
                                        }
                                        browseItems(shownAlbums, asList, across, gap, "library_albums", tap, onNavigate) { item ->
                                            (item as? AlbumItem)?.let { albumMenu = it }
                                        }
                                        item { Spacer(Modifier.height(spacing.lg)) }
                                    }
                                    LibraryTab.ARTISTS -> {
                                        val asList = libraryAsList(settings, LibraryTab.ARTISTS)
                                        if (artistQuery.isNotBlank() || data.artists.size >= LIBRARY_SEARCH_FROM) item(key = "artistSearch") {
                                            LibrarySearchField(
                                                query = artistQuery, hint = tr(R.string.search_artists),
                                                onQueryChange = { artistQuery = it }, tag = "library_search_artists",
                                                modifier = Modifier.padding(vertical = 2.dp),
                                            )
                                        }
                                        if (data.artists.isNotEmpty()) item(key = "artistSort") {
                                            LibrarySortBar(
                                                countText = trp(R.plurals.n_artists, if (artistQuery.isBlank()) data.artists.size else shownArtists.size),
                                                options = ArtistSort.entries,
                                                selected = artistSort,
                                                label = { it.label },
                                                onSelect = { artistSort = it; order.setSort(LibraryOrder.KEY_ARTISTS, it.name) },
                                                tag = "library_artist_sort",
                                                optionTag = { it.name.lowercase() },
                                                modifier = Modifier.padding(vertical = 2.dp),
                                            )
                                        }
                                        if (data.artists.isNotEmpty() && shownArtists.isEmpty() && artistQuery.isNotBlank()) item(key = "artistsNone") {
                                            Column(Modifier.fillMaxWidth().padding(vertical = 24.dp).testTag("library_artists_none"), horizontalAlignment = Alignment.CenterHorizontally) {
                                                Text(tr(R.string.no_matches), style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface)
                                                Text(tr(R.string.nothing_in_matches, tr(R.string.artists), artistQuery.trim()) + ".", style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
                                            }
                                        }
                                        browseItems(shownArtists, asList, across, gap, "library_artists", tap, onNavigate) { item ->
                                            (item as? ArtistItem)?.let { artistMenu = it }
                                        }
                                        item { Spacer(Modifier.height(spacing.lg)) }
                                    }
                                    LibraryTab.HISTORY -> {
                                        val historyTotal = historyRows.size
                                        if (historyTotal > 0 || historyQuery.isNotBlank()) item(key = "historyTools") {
                                            Row(
                                                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                if (historyQuery.isNotBlank() || historyTotal >= LIBRARY_SEARCH_FROM) {
                                                    LibrarySearchField(
                                                        query = historyQuery, hint = tr(R.string.search_history),
                                                        onQueryChange = { historyQuery = it }, tag = "library_search_history",
                                                        modifier = Modifier.weight(1f),
                                                    )
                                                } else Spacer(Modifier.weight(1f))
                                                SecondaryActionButton(
                                                    label = tr(R.string.shuffle), icon = PrismIcons.Shuffle,
                                                    onClick = {
                                                        scope.launch {
                                                            val q = historyQuery.trim()
                                                            val songs = runCatching { historyStore.allSongs(q) }.getOrDefault(emptyList())
                                                            val out = historySongsTransform(songs.distinctBy { it.id })
                                                            if (out.isNotEmpty()) onShuffleSongs?.invoke(out) ?: onPlaySongs(out.shuffled(), 0)
                                                        }
                                                    },
                                                    tag = "historyShuffle",
                                                )
                                            }
                                        }
                                        if (historyDays.isEmpty()) {
                                            if (historyQuery.isNotBlank()) item(key = "historyNone") {
                                                Column(Modifier.fillMaxWidth().padding(vertical = 24.dp).testTag("library_history_none"), horizontalAlignment = Alignment.CenterHorizontally) {
                                                    Text(tr(R.string.no_matches), style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface)
                                                    Text(tr(R.string.nothing_in_matches, tr(R.string.history), historyQuery.trim()) + ".", style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
                                                }
                                            } else item(key = "historyEmpty") {
                                                Column(
                                                    Modifier.fillMaxWidth().padding(vertical = 32.dp).testTag("library_history_empty"),
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    Icon(PhoneIcons.named("History"), null, Modifier.size(36.dp), tint = colors.material.onSurfaceVariant)
                                                    Text(tr(R.string.nothing_played_yet), style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface)
                                                    Text(tr(R.string.songs_you_play_in_prism_show), style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
                                                }
                                            }
                                        }
                                        val time = historyTimeFormat
                                        var rowIndex = 0
                                        historyDays.forEachIndexed { di, (title, entries) ->
                                            item(key = "ph$di") { HistoryHeading(title, Modifier.testTag("library_history_heading_$di")) }
                                            val start = rowIndex
                                            itemsIndexed(entries, key = { i, e -> "p$di-${e.at}-$i" }) { i, e ->
                                                val idx = start + i
                                                val at = remember(e.at) { time.format(Date(e.at)) }
                                                val trailing = if (e.times > 1) "$at · ${e.times}×" else at
                                                val extras = buildList {
                                                    if (historyStore.canRemove) {
                                                        add(SongMenuExtra(tr(R.string.remove_from_history), { removePlays(e.ids) }, tag = "history_remove_$idx", icon = PhoneIcons.named("Delete")))
                                                        add(SongMenuExtra(tr(R.string.remove_all_plays_of_song), { removeAllPlaysOf(e.song.id) }, tag = "history_remove_all_${e.song.id}", icon = PhoneIcons.named("Delete")))
                                                    }
                                                }
                                                TrackRow(
                                                    index = idx, song = e.song, showIndex = false, showCover = true,
                                                    onClick = {
                                                        val one = historySongsTransform(listOf(e.song))
                                                        if (one.isNotEmpty()) tap(one, 0)
                                                    },
                                                    songActions = songActions,
                                                    extraActions = extras,
                                                    trailingInfo = trailing,
                                                    modifier = Modifier.padding(bottom = 4.dp).testTag("library_history_$idx"),
                                                )
                                            }
                                            rowIndex += entries.size
                                        }
                                        if (historyRows.size >= historyLimit) item(key = "historyMore") {
                                            Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                                                TextButton(onClick = { historyLimit += HISTORY_PAGE_SIZE }, modifier = Modifier.testTag("library_history_show_more")) {
                                                    Text(tr(R.string.show_more))
                                                }
                                            }
                                        }
                                        item { Spacer(Modifier.height(spacing.lg)) }
                                    }
                                    LibraryTab.DOWNLOADS -> item(key = "downloads") {
                                        LibraryDownloadsTab(
                                            offline = offlineObj,
                                            onOpenDownloads = onOpenDownloads ?: { onNavigate(Route.Downloads) },
                                            modifier = Modifier.padding(vertical = 4.dp),
                                        )
                                    }
                                    LibraryTab.TAGS -> {
                                        item(key = "tagsCount") {
                                            Text(
                                                trp(R.plurals.n_tags, tagSummaries.size),
                                                style = MaterialTheme.typography.labelLarge,
                                                color = colors.material.onSurfaceVariant,
                                                modifier = Modifier.padding(vertical = 6.dp),
                                            )
                                        }
                                        items(tagSummaries, key = { "t_${it.tag}" }) { summary ->
                                            ListRow(
                                                title = summary.tag,
                                                subtitle = trp(R.plurals.n_songs, summary.songs),
                                                tag = "library_tag_${summary.tag}",
                                                onClick = { onNavigate(Route.TagPage(summary.tag)) },
                                            ) {
                                                Box(Modifier.size(52.dp).clip(PrismDesktopTheme.shapes.smallArt).background(colors.tileSurface), contentAlignment = Alignment.Center) {
                                                    Icon(PhoneIcons.named("Tag"), null, Modifier.size(22.dp), tint = colors.material.primary)
                                                }
                                            }
                                        }
                                        item { Spacer(Modifier.height(spacing.lg)) }
                                    }
                                    LibraryTab.SONGS -> Unit
                                }
                            }
                        }
                    }

                    if (selectedTab == LibraryTab.HISTORY) {
                        HistoryUndoBar(
                            removed = historyUndo,
                            modifier = Modifier.align(Alignment.BottomCenter),
                            onGone = { historyUndo = null },
                        ) { removed ->
                            historyUndo = null
                            scope.launch {
                                runCatching { historyStore.restore(removed) }
                                onHistoryChanged?.invoke()
                            }
                        }
                    }
                }

                // ---- Dialogs
                if (choosingFrom) {
                    SongsFromSheet(
                        current = activeSongsFrom,
                        playlists = myPlaylists,
                        onDismiss = { choosingFrom = false },
                        onRepopulate = {},
                    ) { chosen ->
                        songsFrom = chosen
                        order.setSort(SongsFrom.KEY, if (chosen.isDefault) null else chosen.encode())
                    }
                }
                if (openingLink) OpenPlaylistLinkDialog({ openingLink = false }) { id ->
                    openingLink = false
                    onNavigate(Route.PlaylistPage(id, ""))
                }
                if (newFolder) FolderNameDialog(tr(R.string.new_folder), "", { newFolder = false }) { name ->
                    prismLibrary?.createFolder(name)
                    newFolder = false
                }
                foldering?.let { p ->
                    MoveToFolderDialog(
                        playlist = p,
                        folders = folders,
                        onDismiss = { foldering = null },
                        onMove = { pid, fid -> prismLibrary?.moveToFolder(pid, fid) },
                        onCreateFolder = { name, pid -> prismLibrary?.createFolder(name, pid) },
                    )
                }
                folderMenu?.let { f ->
                    val key = LibraryOrder.folderPin(f.id)
                    val on = key in pinned
                    FolderMenuDialog(
                        folder = f,
                        isPinned = on,
                        hasSongs = f.playlists.isNotEmpty(),
                        onOpen = { folderMenu = null; onOpenFolder?.invoke(f.id) ?: run { openFolderId = f.id } },
                        onPlay = { folderMenu = null; runFolderPlay(f, shuffle = false, queue = false) },
                        onShuffle = { folderMenu = null; runFolderPlay(f, shuffle = true, queue = false) },
                        onQueue = { folderMenu = null; runFolderPlay(f, shuffle = false, queue = true) },
                        onTogglePin = { folderMenu = null; order.setPinned(key, !on) },
                        onDismiss = { folderMenu = null },
                    )
                }
                playlistMenu?.let { p ->
                    val pinnedNow = pinned.any { it.removePrefix("VL") == p.id.removePrefix("VL") }
                    val hiddenNow = p.id.removePrefix("VL") in hidden
                    val canRearrange = LibraryViews.mayRearrange(myPlaylists.size, onlyHidden, onlyFolders, onlyDownloadedLists, activePlaylistKind != PlaylistKind.ALL)
                    val canDelete = PrismLibrary.isPrismList(p.id) || (isLoggedIn && onDeletePlaylist != null)
                    PlaylistActionsDialog(
                        playlist = p,
                        isPinned = pinnedNow,
                        isHidden = hiddenNow,
                        canRearrange = canRearrange,
                        canDelete = canDelete,
                        onPin = { playlistMenu = null; togglePin(p) },
                        onMoveToFolder = { playlistMenu = null; foldering = p },
                        onRearrange = { playlistMenu = null; saveOrder(orderedPlaylists); rearranging = true },
                        onHide = { playlistMenu = null; order.setHidden(p.id, !hiddenNow) },
                        onDelete = { playlistMenu = null; deleting = p },
                        onDismiss = { playlistMenu = null },
                    )
                }
                deleting?.let { p ->
                    AlertDialog(
                        onDismissRequest = { deleting = null },
                        title = { Text(tr(R.string.delete_playlist)) },
                        text = {
                            Text(
                                if (PrismLibrary.isPrismList(p.id)) tr(R.string.will_be_deleted_from_this_phone, p.title)
                                else tr(R.string.will_be_deleted_from_your_youtube_2, p.title),
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                deleting = null
                                if (PrismLibrary.isPrismList(p.id)) ownLibrary?.delete(p.id) else onDeletePlaylist?.invoke(p)
                            }, modifier = Modifier.testTag("library_delete_playlist_confirm")) {
                                Text(tr(R.string.delete), color = colors.material.error)
                            }
                        },
                        dismissButton = { TextButton(onClick = { deleting = null }) { Text(tr(R.string.cancel)) } },
                    )
                }
                albumMenu?.let { a ->
                    PinActionsDialog(a.title, isPinned(a), { togglePin(a); albumMenu = null }) { albumMenu = null }
                }
                artistMenu?.let { a ->
                    PinActionsDialog(a.title, isPinned(a), { togglePin(a); artistMenu = null }) { artistMenu = null }
                }
                if (dedupSheet && dedupController != null) {
                    DedupManagerDialog(dedupController, onDismiss = { dedupSheet = false })
                }
                }
            }
        }
    }
}

/** Calls [end] when [count] drops to none ([LibraryViews.emptied]). */
@Composable
private fun EndWhenEmptied(count: Int, end: () -> Unit) {
    val before = remember { intArrayOf(count) }
    LaunchedEffect(count) {
        if (LibraryViews.emptied(before[0], count)) end()
        before[0] = count
    }
}

/** A tile at the top of Playlists: its name, a line under it (when details are on) and where it goes. */
private class LibraryTileItem(val key: String, val title: String, val subtitle: String, val icon: ImageVector, val onClick: () -> Unit)

/** Library tiles (Settings â†’ Home & library â†’ Library tiles), in their order, as far as the desktop has them. */
private fun libraryTiles(
    s: AppSettings, tabs: List<LibraryTab>, data: LibraryData, likedCount: Int,
    onNavigate: (Route) -> Unit, onNewPlaylist: (() -> Unit)?, hasUploads: Boolean, offline: Boolean, openTab: (LibraryTab) -> Unit,
): List<LibraryTileItem> {
    val details = s.library.subtitles
    fun sub(text: String) = if (details) text else ""
    return s.library.tiles.filter { it in desktopTiles }.mapNotNull { t ->
        when (t) {
            LibraryTile.LIKED -> LibraryTileItem("library_tile_liked", tr(R.string.liked_songs), sub(trp(R.plurals.n_songs, likedCount)), PhoneIcons.named("Heart")) {
                if (LibraryTab.SONGS in tabs) openTab(LibraryTab.SONGS)
                else onNavigate(Route.PlaylistPage(desktop.ui.chrome.LIKED_PLAYLIST_ID, tr(R.string.liked_songs)))
            }
            LibraryTile.REPLAY -> LibraryTileItem("library_tile_replay", tr(R.string.replay_2), sub(tr(R.string.your_listening_recap)), PhoneIcons.named("Replay")) { onNavigate(Route.Replay) }
            LibraryTile.HISTORY -> if (LibraryTab.HISTORY !in tabs) null else
                LibraryTileItem("library_tile_history", tr(R.string.history), sub(tr(R.string.everything_you_ve_played)), PhoneIcons.named("History")) { openTab(LibraryTab.HISTORY) }
            LibraryTile.PODCASTS -> LibraryTileItem("library_tile_podcasts", tr(R.string.podcasts), sub(tr(R.string.shows_and_episodes)), PhoneIcons.named("Podcasts")) { onNavigate(Route.Podcasts) }
            LibraryTile.BLEND -> LibraryTileItem("library_tile_blend", tr(R.string.blend), sub(tr(R.string.a_playlist_of_two_tastes)), PhoneIcons.named("Blend")) { onNavigate(Route.Blend) }
            LibraryTile.NEW_PLAYLIST -> onNewPlaylist?.let {
                LibraryTileItem("library_tile_new_playlist", tr(R.string.new_playlist), sub(tr(R.string.make_one_on_youtube_music)), PhoneIcons.named("Add"), it)
            }
            LibraryTile.UPLOADS -> if (!hasUploads) null else
                LibraryTileItem("library_tile_uploads", tr(R.string.uploads), sub(tr(R.string.uploads_tile_subtitle)), PhoneIcons.named("Upload")) { onNavigate(Route.Uploads) }
            LibraryTile.ARTISTS -> if (data.artists.isEmpty() || LibraryTab.ARTISTS !in tabs) null else
                LibraryTileItem("library_tile_artists", tr(R.string.your_artists), sub(trp(R.plurals.n_artists, data.artists.size)), PhoneIcons.named("Person")) { openTab(LibraryTab.ARTISTS) }
            LibraryTile.DOWNLOADS -> if (!offline) null else
                LibraryTileItem("library_tile_downloads", tr(R.string.downloads), sub(tr(R.string.d_offline_tile_downloads)), PhoneIcons.named("Download")) { onNavigate(Route.Downloads) }
            LibraryTile.LOCAL -> if (!offline) null else
                LibraryTileItem("library_tile_local", tr(R.string.local_files), sub(tr(R.string.d_offline_tile_local)), PhoneIcons.named("Folder")) { onNavigate(Route.LocalFiles) }
            else -> null
        }
    }
}

/** How many covers across: the chosen number, or as many as fit (Auto). */
@Composable
private fun rememberAcross(maxWidthDp: Float): Int {
    val columns = PrismDesktopTheme.settings.library.columns.count
    return if (columns > 0) columns else (maxWidthDp / 176f).toInt().coerceAtLeast(2)
}

@Composable
private fun TilesView(tiles: List<LibraryTileItem>, asList: Boolean, across: Int) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    if (asList) {
        Column(Modifier.testTag("library_tiles"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            tiles.forEach { t ->
                ListRow(t.title, t.subtitle, t.key, onClick = t.onClick) {
                    Box(Modifier.size(52.dp).clip(shapes.smallArt).background(colors.tileSurface), contentAlignment = Alignment.Center) {
                        Icon(t.icon, null, Modifier.size(22.dp), tint = colors.material.primary)
                    }
                }
            }
        }
        return
    }
    Column(Modifier.fillMaxWidth().testTag("library_tiles"), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        tiles.chunked(across).forEach { row -> GridRow(row, across) { t ->
            Column(Modifier.fillMaxWidth().clickable(onClick = t.onClick).testTag(t.key)) {
                Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(shapes.tile).background(colors.tileSurface), contentAlignment = Alignment.Center) {
                    Icon(t.icon, null, Modifier.size(40.dp), tint = colors.material.primary)
                }
                Spacer(Modifier.height(8.dp))
                Text(t.title, style = MaterialTheme.typography.titleSmall, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (t.subtitle.isNotBlank()) Text(t.subtitle, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        } }
    }
}

/** Playlists, albums or artists as a grid of covers (Covers across) or a list of rows, with details under each or not. */
private fun LazyListScope.browseItems(
    items: List<BrowseItem>, asList: Boolean, across: Int, after: Dp, tagPrefix: String,
    onPlaySongs: (List<Song>, Int) -> Unit, onNavigate: (Route) -> Unit,
    onMenu: ((BrowseItem) -> Unit)? = null,
) {
    val open: (BrowseItem) -> Unit = { openBrowseItem(it, emptyList(), onPlaySongs, onNavigate) }
    if (asList) {
        rows(items.size, 6.dp, after, "${tagPrefix}_list") { i ->
            val item = items[i]
            val shapes = PrismDesktopTheme.shapes
            ListRow(item.title, if (PrismDesktopTheme.settings.library.subtitles) item.subtitle else "", "${tagPrefix}_item_${item.id}", onClick = { open(item) }, onMenu = onMenu?.let { fn -> { fn(item) } }) {
                CoverArt(item.thumbnail, item.id.ifBlank { item.title }, shape = if (item is ArtistItem) shapes.pill else shapes.smallArt, modifier = Modifier.size(52.dp), contentDescription = item.title)
            }
        }
        return
    }
    val lines = items.chunked(across)
    rows(lines.size, 18.dp, after, "${tagPrefix}_grid") { i ->
        val colors = PrismDesktopTheme.colors
        val shapes = PrismDesktopTheme.shapes
        GridRow(lines[i], across) { item ->
            val artist = item is ArtistItem
            Column(
                Modifier.fillMaxWidth().testTag("${tagPrefix}_item_${item.id}"),
                horizontalAlignment = if (artist) Alignment.CenterHorizontally else Alignment.Start,
            ) {
                Box(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().clickable { open(item) }.then(if (onMenu != null) Modifier.onSecondaryClick { onMenu(item) } else Modifier)) {
                        CoverArt(item.thumbnail, item.id.ifBlank { item.title }, shape = if (artist) shapes.pill else shapes.tile, modifier = Modifier.fillMaxWidth().aspectRatio(1f), contentDescription = item.title)
                    }
                    if (onMenu != null) LibraryMoreButton(
                        contentDescription = tr(R.string.more),
                        onClick = { onMenu(item) },
                        tag = "${tagPrefix}_menu_${item.id}",
                        modifier = Modifier.align(Alignment.TopEnd),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(item.title, style = MaterialTheme.typography.titleSmall, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (PrismDesktopTheme.settings.library.subtitles && item.subtitle.isNotBlank()) Text(
                    item.subtitle, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("${tagPrefix}_subtitle_${item.id}"),
                )
            }
        }
    }
}

@Composable
private fun <T> GridRow(row: List<T>, across: Int, cell: @Composable (T) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        row.forEach { Box(Modifier.weight(1f)) { cell(it) } }
        repeat(across - row.size) { Spacer(Modifier.weight(1f)) }
    }
}

@Composable
private fun ListRow(
    title: String,
    subtitle: String,
    tag: String,
    onClick: () -> Unit,
    onMenu: (() -> Unit)? = null,
    art: @Composable () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Row(
        Modifier.fillMaxWidth().clip(shapes.rounded(12.dp)).clickable(onClick = onClick)
            .then(if (onMenu != null) Modifier.onSecondaryClick(onMenu) else Modifier)
            .padding(horizontal = 6.dp, vertical = 4.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        art()
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onMenu != null) LibraryMoreButton(
            contentDescription = tr(R.string.more),
            onClick = onMenu,
            tag = "${tag}_menu",
        )
    }
}

/** [count] rows, [gap] apart and [after] below the last one; [tag] on the first. */
private fun LazyListScope.rows(count: Int, gap: Dp, after: Dp, tag: String, row: @Composable (Int) -> Unit) = items(count, contentType = { tag }) { i ->
    Box(Modifier.fillMaxWidth().padding(bottom = if (i < count - 1) gap else after).then(if (i == 0) Modifier.testTag(tag) else Modifier)) { row(i) }
}
