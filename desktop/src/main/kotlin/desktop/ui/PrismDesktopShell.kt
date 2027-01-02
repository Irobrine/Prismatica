package desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.data.SongMetadata
import com.prism.music.data.looks.Look
import com.prism.music.data.looks.LookStore
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.PipMode
import kotlinx.coroutines.flow.MutableStateFlow
import desktop.data.EmptyMusicSource
import desktop.app.DesktopFirstRun
import desktop.data.FavoriteArtist
import desktop.search.LyricsSearchService
import desktop.search.OfflineOnThisPhone
import desktop.search.OnThisPhoneSource
import desktop.ui.player.DesktopMoreFrom
import desktop.ui.player.NotForMeHook
import desktop.ui.player.PlayerExtras
import desktop.ui.player.PlayerMenuHooks
import desktop.ui.player.PlayerSpeedActions
import desktop.ui.shared.LocalHistory
import desktop.ui.shared.LocalLibraryOrder
import desktop.ui.shared.LocalSettingsRepository
import desktop.ui.screens.AccountStats
import desktop.ui.screens.ExclusionsPage
import desktop.ui.screens.FeedScreen
import desktop.ui.screens.FolderScreen
import desktop.ui.screens.MoodsScreen
import desktop.ui.screens.NewReleasesScreen
import desktop.ui.screens.GenrePlaylistsScreen
import desktop.ui.screens.ReleaseCard
import desktop.ui.screens.PickArtistsScreen
import desktop.ui.screens.PrismAccountScreen
import desktop.ui.screens.SetupScreen
import desktop.ui.screens.SoundProofPage
import desktop.ui.screens.WelcomeScreen
import desktop.ui.offline.SavedWhilePlayingScreen
import desktop.ui.state.MultiAddToPlaylistDialog
import desktop.ui.state.ShellFeedCallbacks
import desktop.ui.state.ShellFeedFactory
import desktop.ui.state.pickArtistsForGenres
import desktop.ui.state.pickGenresFrom
import desktop.ui.state.searchPickArtists
import desktop.data.FakeLibraryActions
import desktop.data.LibraryActionResult
import desktop.data.LibraryActions
import desktop.data.MusicSource
import desktop.player.PlayerController
import desktop.player.RepeatMode
import desktop.player.problems
import desktop.signin.SignInController
import desktop.signin.SignInStrings
import desktop.ui.about.AboutScreen
import desktop.ui.chrome.BottomPlayerBar
import desktop.ui.chrome.UpdateBanner
import desktop.app.DesktopUpdates
import desktop.ui.chrome.DesktopSidebar
import desktop.ui.chrome.joinedPageCorner
import desktop.ui.chrome.DesktopTitleBar
import desktop.ui.components.AddToPlaylistDialog
import desktop.ui.components.DeletePlaylistDialog
import desktop.ui.components.PlaylistNameDialog
import desktop.ui.components.SongActions
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import desktop.ui.input.ShortcutActions
import desktop.data.queuePanelHidden
import desktop.data.setQueuePanelHidden
import desktop.ui.input.handleDesktopKeyEvent
import desktop.ui.state.WithPlayhead
import desktop.ui.state.seenState
import desktop.ui.state.steadyState
import desktop.ui.live.AwayView
import desktop.ui.live.LiveAlsoLine
import desktop.ui.live.LiveFullPlayer
import desktop.ui.live.LiveScreens
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.screens.AlbumScreen
import desktop.ui.screens.ArtistScreen
import desktop.ui.screens.ExploreScreen
import desktop.ui.screens.FullPlayerView
import desktop.ui.shared.DesktopScreenBackdrop
import desktop.ui.shared.SharedDrawing
import desktop.ui.shared.backdropScreenOf
import desktop.ui.screens.HomeScreen
import desktop.ui.screens.MixScreen
import desktop.ui.screens.LibraryScreen
import desktop.ui.screens.MoodScreen
import desktop.ui.screens.PlaceholderSectionScreen
import desktop.ui.screens.PlaylistScreen
import desktop.ui.screens.SearchScreen
import desktop.ui.signin.SignInScreen
import desktop.ui.signin.BringLibraryCard
import desktop.ui.signin.StartupNotice
import desktop.data.backup.LibraryImporter
import desktop.ui.state.DesktopNavigator
import desktop.ui.state.FullPlayerTab
import desktop.ui.state.Route
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.tour.desktopTourAnchor
import desktop.foryou.withHolidays

/**
 * Root desktop shell combining the custom title bar, sidebar, page router, bottom player bar,
 * full-player overlay, and keyboard shortcuts.
 */
@Composable
fun PrismDesktopShell(
    player: PlayerController,
    searchSource: SearchSource,
    lyricsLoader: LyricsLoader = LyricsLoader.None,
    musicSource: MusicSource = EmptyMusicSource,
    isLoggedIn: Boolean = false,
    onSignIn: () -> Unit = {},
    navigator: DesktopNavigator = remember { DesktopNavigator() },
    darkTheme: Boolean = false,
    onToggleTheme: () -> Unit = {},
    onToggleMiniPlayer: () -> Unit = {},
    onMinimize: () -> Unit = {},
    onToggleMaximize: () -> Unit = {},
    onClose: () -> Unit = {},
    initialFullPlayerOpen: Boolean = false,
    /** Counts asks from outside (the mini player's lyric line) to open the full player; each new value opens it. */
    fullPlayerRequests: Int = 0,
    titleBarWrapper: @Composable (@Composable () -> Unit) -> Unit = { it() },
    modifier: Modifier = Modifier,
    /** The sign-in (from the phone or a backup); null shows the sign-in page as a placeholder. */
    signIn: SignInController? = null,
    /** Brings a phone backup's library into this computer's database; null when there is no database this run. */
    libraryImporter: LibraryImporter? = null,
    /** A line across the top at start: the library couldn't be opened (from a newer Prism, or unreadable). */
    startupNotice: String? = null,
    /** GitHub's latest release, offered across the top when it is newer; null in tests and checks. */
    updates: DesktopUpdates? = null,
    /** Quits Prism (the update's installer is open and needs Prism's files). */
    onQuit: () -> Unit = {},
    /** Library write actions (likes, playlists); defaults to an in-memory fake for tests without a DB. */
    libraryActions: LibraryActions? = null,
    /** Made for you on Home and its mix pages (desktop.foryou). */
    forYou: desktop.foryou.ForYouHome = desktop.foryou.ForYouHome.None,
    /** "Start radio" for the song playing (in the full player's Up next); null hides it. */
    onStartRadio: ((com.prism.music.data.model.Song) -> Unit)? = null,
    /** YouTube Music's Related for a song (the full player's Related tab); null hides the tab. */
    relatedSource: (suspend (com.prism.music.data.model.Song) -> com.prism.music.data.model.Related)? = null,
    /** The title bar's theme menu (theme mode, Look code, reset); null keeps the plain toggle. */
    themeMenu: desktop.ui.chrome.ThemeMenuActions? = null,
    /** Settings (desktop.ui.settings): draws the page with this key (null: the first) and opens another; null shows a placeholder. */
    settingsContent: (@Composable (page: String?, onPage: (String) -> Unit) -> Unit)? = null,
    /** This computer's plays, likes, genres and bios, for Home, Library, Search and the album, artist and playlist pages. */
    listening: desktop.data.ListeningData = desktop.data.ListeningData.None,
    /** The settings, for what the full player changes itself (right-hand time, edge to edge, full window view). */
    playerPrefs: com.prism.music.data.prefs.SettingsRepository? = null,
    /** The sound device's name under the full player's controls (desktop.os.OutputDeviceName); null shows none. */
    outputDevice: (() -> String?)? = null,
    /** Search's recent searches (kept in the data folder by Main; in memory by default). */
    recentSearches: desktop.data.RecentSearches = remember { desktop.data.RecentSearches.inMemory() },
    /** Home's holiday mixes and New from your artists (none by default). */
    homeExtras: desktop.foryou.HomeExtras = desktop.foryou.HomeExtras.None,
    /** Replay: this computer's plays, Rewind, milestones (desktop.replay); none shows its empty page. */
    replay: desktop.replay.Replay = desktop.replay.Replay.None,
    /** Library's Spotify playlists and Uploads (B6, B9); none by default. */
    libraryExtras: desktop.ui.screens.LibraryExtras = desktop.ui.screens.LibraryExtras.None,
    /** Podcasts (YouTube + RSS, episode progress, speed); null hides Podcasts entry points. */
    podcasts: desktop.podcasts.DesktopPodcasts? = null,
    /** Smart playlists and tags on the desktop database; null hides Smart playlists and tag editing. */
    ownLibrary: desktop.library.OwnLibrary? = null,
    /**
     * Sync 1b: Prism's playlists kept in the YouTube account, read again after each account read. Its mirrors stay in the
     * sidebar: the desktop has no list of Prism's own (non-smart) playlists yet, so the mirror is how they show here.
     */
    playlistMirror: com.prism.music.data.PrismPlaylistMirror? = null,
    // desktop/finish-m9 (B49): links and files handed in from CLI, single-instance handoff, or drag-and-drop.
    incomingArgs: kotlinx.coroutines.flow.Flow<List<String>>? = null,
    /** Resolves a single YouTube video id to a [Song] when a watch/youtu.be link is opened. */
    resolveVideo: (suspend (String) -> Song?)? = null,
    /** One page of a watch queue, for links that name a list; null plays such a link's song alone. */
    watchNext: (suspend (videoId: String?, listId: String?, continuation: String?) -> com.prism.music.data.model.NextResult)? = null,
    /** The songs of a `watch_videos` link's ids. */
    watchVideos: (suspend (List<String>) -> List<Song>)? = null,
    // desktop/finish-m9 (B42): Blend controller; null hides Blend entry points.
    blends: desktop.blend.DesktopBlends? = null,
    // desktop/finish-m9 (B46): First steps / What's new store; null disables auto-start in tests.
    tourStore: desktop.ui.tour.DesktopTourStore? = null,
    /** Counts external requests to open What's new (e.g. from Settings → Backup & about). */
    whatsNewRequests: Int = 0,
    /** What the paired phone plays (desktop.ui.live); null with the switch off. */
    live: LiveScreens? = null,
    /** Opens a `.prismlook`/zip file dropped on the window or passed via Open with; null just notes it. */
    openLookFile: ((java.nio.file.Path) -> Unit)? = null,
    // ---------------------------------------------------------------- Wave 5 services/stores (all optional)
    /** Library order, pins, sorts and hidden lists (`prefs/library_order.json`). */
    libraryOrder: desktop.data.LibraryOrder? = null,
    /** Database-backed plays for Library → History (null falls back to ListeningData). */
    historyData: desktop.data.HistoryData? = null,
    /** Starred artists and their chosen signature styles (`prefs/artist_prefs.json`). */
    artistPrefs: desktop.data.ArtistPrefs? = null,
    /** The Prism Account (name + picture kept on this computer). */
    prismAccount: desktop.data.PrismAccount? = null,
    /** The listener's shared exclusions (artists, playlists and songs left out of recommendations). */
    exclusions: com.prism.music.data.foryou.Exclusions? = null,
    /** SoundProof repository for its settings page and badges. */
    soundProof: desktop.soundproof.SoundProofRepository? = null,
    /** Custom genre playlists (Made for you's configured genre mixes). */
    customGenrePlaylists: desktop.foryou.CustomGenrePlaylists? = null,
    /** Release Radar store for the New releases page (preferred over the legacy [newReleases] store). */
    releaseRadar: desktop.foryou.ReleaseRadar? = null,
    /** Legacy release store fallback for the New releases page. */
    newReleases: desktop.foryou.NewReleases? = null,
    /** Made for you service for custom genre playlists (builds/refreshes/deletes mixes). */
    forYouService: desktop.foryou.ForYouService? = null,
    /** MusicBrainz genre catalog for Genre playlists. */
    genreCatalog: desktop.foryou.GenreCatalog? = null,
    /** Most played artist ids (Release Radar's artist chips order). */
    mostPlayedArtistIds: List<String> = emptyList(),
    /** Creates the Explore feed's controller (songs/audio supplied by Main). */
    feedFactory: ShellFeedFactory? = null,
    /** Lyric-line and saved-lyric search for SearchScreen; null leaves lyrics mode inert. */
    lyricsSearch: LyricsSearchService? = null,
    /** "On this phone" search source; null builds one from LocalOffline. */
    onThisPhoneSource: OnThisPhoneSource? = null,
    /** Batch "Save lyrics into your music files" action for Local files. */
    lyricsToFiles: desktop.offline.LyricsToFiles? = null,
    /** Recently played local file ids (newest first) for Local files → Recently played. */
    recentLocalIds: List<String> = emptyList(),
    /** Shared SongMetadata store for the player's Edit metadata dialog. */
    songMetadata: SongMetadata? = null,
    /** "More from this artist/album" service (Main builds it with YouTubeMusic). */
    moreFrom: DesktopMoreFrom? = null,
    /** Community playlists made around a song for the player menu. */
    relatedPlaylists: (suspend (Song) -> List<PlaylistItem>)? = null,
    /** Sound analysis' sleep score for Stats for nerds; null uses LocalAnalysis when present. */
    sleepScore: ((String) -> Int?)? = null,
    /** Extra player ⋯ menu hooks (lyrics tools, etc.); tags is filled by the shell when ownLibrary is present. */
    playerHooks: PlayerMenuHooks? = null,
    /** Looks up an artist's genre for ArtistScreen's automatic signature. */
    artistGenre: (suspend (String) -> String?)? = null,
    /** Look store for the set-up's look step. */
    looks: LookStore? = null,
    /** Restore a backup from Welcome/Set-up. */
    onRestore: (() -> Unit)? = null,
    /** Saves the picked language in Set-up (defaults to DesktopLanguage.save). */
    onPickLanguage: ((String) -> Unit)? = null,
    /** Applies the picked look in Set-up. */
    onPickLook: ((Look) -> Unit)? = null,
    /** Set-up's music step callbacks; null falls back to navigating to Settings/SignIn/Account. */
    onSetupImport: (() -> Unit)? = null,
    onSetupSignIn: (() -> Unit)? = null,
    onSetupAccount: (() -> Unit)? = null,
    // ---------------------------------------------------------------- Ambient / auto-PiP / shell commands
    /** Controlled ambient screen state; null keeps the shell's local fallback state. */
    ambientOpen: Boolean? = null,
    /** Called when the ambient screen opens or closes (hoisted state; Main can use ambientRequest too). */
    onAmbientOpenChange: ((Boolean) -> Unit)? = null,
    /** Each new value opens the ambient screen (tray, hotkey, screensaver, idle). */
    ambientRequest: Int = 0,
    /** Pointer/key activity exits the ambient screen (idle/ambient screens). */
    ambientExitOnActivity: Boolean = true,
    /** Optional idle controller; the shell starts it and resets it when the ambient screen closes. */
    ambientIdle: desktop.shell.AmbientIdleController? = null,
    /** Window focus override for tests/Main; null reads LocalWindowInfo. */
    windowFocused: Boolean? = null,
    /** Whether the main window is minimized (auto-PiP/feed quiet). */
    windowMinimized: Boolean = false,
    /** Auto-PiP switch override; null follows Settings' PiP mode (AUTO). */
    autoPipEnabled: Boolean? = null,
    /** Shell commands from Main (tray/Jump List/hotkeys/screensaver/--ambient). */
    shellCommands: kotlinx.coroutines.flow.Flow<desktop.app.ShellLaunch>? = null,
    /** Where screensaver `/c` goes; null opens Settings root. */
    onScreensaverConfig: (() -> Unit)? = null,
    /** Speed-dial tiles removed from Home (persisted by LibraryOrder in Main). */
    speedDialRemoved: Set<String> = emptySet(),
    /** Removes a speed-dial tile; null hides the tile context menu. */
    onRemoveFromSpeedDial: ((com.prism.music.data.model.BrowseItem) -> Unit)? = null,
    /** Called after Library history removes/undoes a play (Home's Replay card can refresh). */
    onHistoryChanged: (() -> Unit)? = null,
) {
    // Everything here but the playhead; the player bar, the full player and the Ambient screen, which draw it, take [ticking] by themselves.
    val playerState by player.steadyState()
    val ticking = player.seenState()
    val sleepActions = remember(player) { desktop.ui.player.SleepTimerActions.of(player) }
    val account = signIn?.account?.collectAsState()?.value
    // The Prism Account's own name (when set) comes before the Google account's wherever the listener is shown.
    val fallbackPrismProfile = remember { MutableStateFlow<desktop.data.PrismAccount.Profile?>(null) }
    val prismProfile by (prismAccount?.profile ?: fallbackPrismProfile).collectAsState()
    val prismProfileName = prismProfile?.name?.takeIf { it.isNotBlank() }
    // With a sign-in controller the account decides: Library, the sidebar's playlists and every "Sign in" follow it.
    val signedIn = if (signIn != null) account != null else isLoggedIn
    val openSignIn: () -> Unit = if (signIn != null) ({ navigator.navigate(Route.SignIn) }) else onSignIn
    val colors = PrismDesktopTheme.colors
    val scope = rememberCoroutineScope()

    val fallbackActions = remember { FakeLibraryActions(signedIn = signedIn) }
    fallbackActions.signedIn = signedIn
    val actions = libraryActions ?: fallbackActions

    var searchQuery by remember { mutableStateOf("") }
    var isSearchFocused by remember { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }

    var fullPlayerOpen by remember { mutableStateOf(initialFullPlayerOpen) }
    var fullPlayerTab by remember { mutableStateOf(FullPlayerTab.UP_NEXT) }
    // The full player open is the phone's (desktop.ui.live), not this computer's own.
    var fullPlayerTheirs by remember { mutableStateOf(false) }
    // "Play here" done with the phone's player open: this computer's own takes its place, without flying in.
    var handedOver by remember { mutableStateOf(false) }
    val liveNow by rememberUpdatedState(live)
    /** Opens the full player of what the player bar shows ([theirs]: the phone's). */
    fun openFullPlayer(tab: FullPlayerTab, theirs: Boolean = liveNow?.bar == true) {
        fullPlayerTab = tab
        fullPlayerTheirs = theirs
        fullPlayerOpen = true
    }
    // The phone's song is gone: its player closes.
    val liveThere = live?.there == true
    LaunchedEffect(liveThere) { if (!liveThere && fullPlayerTheirs) fullPlayerOpen = false }
    // The song's video filling the window (the full player's "Full screen"): Esc and closing the player take it back into the player.
    val musicVideos = desktop.video.LocalMusicVideos.current
    fun leaveFullVideo(): Boolean {
        if (musicVideos == null || !musicVideos.mode.value || musicVideos.where.value != desktop.video.MusicVideos.Where.FULL_WINDOW) return false
        musicVideos.show(desktop.video.MusicVideos.Where.PLAYER)
        return true
    }
    LaunchedEffect(fullPlayerOpen) { if (!fullPlayerOpen) { handedOver = false; leaveFullVideo() } }
    // desktop/finish-m9: Ambient / desk screen (B50), hoisted when Main provides ambientOpen/onAmbientOpenChange.
    var ambientLocalOpen by remember { mutableStateOf(false) }
    // Ambient opened by hand from the player menu / shortcut stays until its Exit or Esc; idle/screensaver/tray ones
    // wake on pointer/key activity.
    var ambientManual by remember { mutableStateOf(false) }
    val ambientControlled = ambientOpen != null && onAmbientOpenChange != null
    val ambientShown: Boolean = if (ambientControlled) ambientOpen == true else ambientLocalOpen
    fun setAmbientOpen(open: Boolean, manual: Boolean = false) {
        ambientManual = if (open) manual else false
        if (!ambientControlled) ambientLocalOpen = open
        onAmbientOpenChange?.invoke(open)
    }
    // desktop/finish-m9 (B46): First steps closing card and What's new dialog.
    var tourClosingOpen by remember { mutableStateOf(false) }
    var whatsNewOpen by remember { mutableStateOf(false) }
    LaunchedEffect(whatsNewRequests) { if (whatsNewRequests > 0) whatsNewOpen = true }
    LaunchedEffect(tourStore) {
        if (tourStore != null) {
            when {
                tourStore.shouldShowFirstSteps() -> {
                    desktop.ui.tour.DesktopFirstSteps.start { end ->
                        tourStore.markFirstStepsDone()
                        if (end == desktop.ui.tour.DesktopCoachEnd.FINISHED) tourClosingOpen = true
                    }
                }
                tourStore.shouldShowWhatsNew() -> {
                    whatsNewOpen = true
                }
            }
        }
    }
    // Player → Cover animation, opening and closing: the full player stays a moment as its cover flies back into the bar.
    val shellSettings = PrismDesktopTheme.settings
    var playerShownOpen by remember { mutableStateOf(initialFullPlayerOpen) }
    var playerLeaving by remember { mutableStateOf(false) }
    LaunchedEffect(fullPlayerOpen) {
        val back = shellSettings.view.coverFlight && shellSettings.view.coverFlightBack && !shellSettings.reduceMotion
        try {
            if (playerShownOpen && !fullPlayerOpen && back) { playerLeaving = true; delay(desktop.ui.screens.COVER_FLIGHT_MS.toLong()) }
        } finally { playerLeaving = false; playerShownOpen = fullPlayerOpen }
    }
    val likedIds by actions.likedIds.collectAsState()
    val dislikedIds by actions.dislikedIds.collectAsState()
    val playlistsVersion by actions.playlistsVersion.collectAsState()
    val fallbackSignatures = remember { MutableStateFlow<Map<String, String>>(emptyMap()) }
    val artistSignatures by (artistPrefs?.signatures ?: fallbackSignatures).collectAsState()
    val fallbackFavorites = remember { MutableStateFlow<List<FavoriteArtist>>(emptyList()) }
    val favoriteArtistList by (artistPrefs?.favorites ?: fallbackFavorites).collectAsState()
    val favoriteArtistIds = remember(favoriteArtistList) { favoriteArtistList.map { it.id }.toSet() }
    val fallbackPinned = remember { MutableStateFlow<List<String>>(emptyList()) }
    val pinnedIds by (libraryOrder?.pinned ?: fallbackPinned).collectAsState()
    val fallbackPinnedSongs = remember { MutableStateFlow<List<Song>>(emptyList()) }
    val pinnedSongs by (libraryOrder?.pinnedSongs ?: fallbackPinnedSongs).collectAsState()
    val pinnedSongIds = remember(pinnedSongs) { pinnedSongs.mapTo(HashSet()) { it.id } }
    val fallbackExcludedPlaylists = remember { MutableStateFlow<List<com.prism.music.data.foryou.Excluded>>(emptyList()) }
    val excludedPlaylists by (exclusions?.playlists ?: fallbackExcludedPlaylists).collectAsState()
    val fallbackSavedAlbums = remember { MutableStateFlow<List<com.prism.music.data.SavedAlbum>>(emptyList()) }
    val savedAlbums by (ownLibrary?.playlists?.albums ?: fallbackSavedAlbums).collectAsState()
    val fallbackSavedPlaylists = remember { MutableStateFlow<List<com.prism.music.data.SavedPlaylist>>(emptyList()) }
    val savedPlaylists by (ownLibrary?.playlists?.playlists ?: fallbackSavedPlaylists).collectAsState()
    val savedReleaseIds = remember(savedAlbums, savedPlaylists) {
        (savedAlbums.map { it.id } + savedAlbums.mapNotNull { it.playlistId } + savedPlaylists.map { it.id }).toSet()
    }
    val fallbackOnline = remember { MutableStateFlow(true) }
    val offlineRoot = desktop.offline.LocalOffline.current
    val onlineNow by (offlineRoot?.network?.online ?: fallbackOnline).collectAsState()
    val fallbackVideoMode = remember { MutableStateFlow(false) }
    val fallbackVideoWhere = remember { MutableStateFlow(desktop.video.MusicVideos.Where.PLAYER) }
    val videoModeState by (musicVideos?.mode ?: fallbackVideoMode).collectAsState()
    val videoWhereState by (musicVideos?.where ?: fallbackVideoWhere).collectAsState()
    val collectionPrefs = remember(libraryOrder) { libraryOrder?.let { desktop.ui.screens.LibraryOrderCollectionPrefs(it) } }
    var volumeBeforeMute by remember { mutableFloatStateOf(0.65f) }
    var sidebarPlaylists by remember { mutableStateOf<List<PlaylistItem>>(emptyList()) }

    var statusMessage by remember { mutableStateOf<String?>(null) }
    var addToPlaylistSong by remember { mutableStateOf<Song?>(null) }
    var newPlaylistOpen by remember { mutableStateOf(false) }
    var newPlaylistFirstSong by remember { mutableStateOf<Song?>(null) }
    var newPlaylistSongs by remember { mutableStateOf<List<Song>?>(null) }
    var renameTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var deleteTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var tagTargets by remember { mutableStateOf<List<Song>?>(null) }
    var addSongsToPlaylist by remember { mutableStateOf<List<Song>?>(null) }
    var moveToFolderTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var newSmartOpen by remember { mutableStateOf(false) }

    // desktop/offline: its notices (a lyrics save, files that won't open) show in the status line.
    val offlineNotices = desktop.offline.LocalOffline.current
    LaunchedEffect(offlineNotices) { offlineNotices?.notices?.collect { statusMessage = it } }
    // What the player has to say (a song that won't play, explicit songs left out), as the phone's messages.
    LaunchedEffect(player) { player.state.problems().collect { statusMessage = it } }

    LaunchedEffect(statusMessage) {
        if (statusMessage != null) {
            delay(3_500)
            statusMessage = null
        }
    }

    // desktop/finish-m9 (B49): route openFiles() notices to the window's status toast and dispatch links/files.
    androidx.compose.runtime.DisposableEffect(Unit) {
        desktop.app.openFilesNoticeSink = { msg -> statusMessage = msg }
        android.widget.ToastSink.show = { msg -> javax.swing.SwingUtilities.invokeLater { statusMessage = msg } }
        onDispose {
            desktop.app.openFilesNoticeSink = null
            android.widget.ToastSink.show = null
        }
    }

    val connect = desktop.connect.LocalConnect.current
    val analysisController = desktop.scan.analysis.LocalAnalysis.current
    val idleTogether = remember { MutableStateFlow<desktop.connect.TogetherState>(desktop.connect.TogetherState.Idle) }
    val togetherState by (connect?.together?.state ?: idleTogether).collectAsState()
    val fallbackMoreFrom = remember(offlineRoot) {
        DesktopMoreFrom.create(
            ytm = null,
            device = {
                val downloads = offlineRoot?.downloads?.completedSongs().orEmpty()
                val local = offlineRoot?.local?.tracks?.value.orEmpty().map { it.song }
                (downloads + local).distinctBy { it.id }
            },
            isOnline = { offlineRoot?.network?.isOnline() == true },
        )
    }
    val handedFiles = remember(scope) { desktop.app.FileGather(scope, open = { desktop.app.openFiles(it) }) }
    var externalRecognize by remember { mutableStateOf<Boolean?>(null) }
    fun openLaunchTarget(target: desktop.app.LaunchTarget) {
        when (target) {
            is desktop.app.LaunchTarget.Song -> {
                statusMessage = com.prism.music.tr(com.prism.music.R.string.d_link_opening)
                scope.launch {
                    val list = target.listId
                    val watch = if (list != null && watchNext != null) desktop.app.loadWatchList(target.videoId, list, watchNext) else null
                    if (watch != null) {
                        player.playList(watch.songs, watch.start, playlistSource(list!!.removePrefix("VL")))
                    } else {
                        val song = runCatching { resolveVideo?.invoke(target.videoId) }.getOrNull()
                            ?: Song(id = target.videoId, title = target.videoId)
                        player.playQueue(listOf(song), 0)
                    }
                    openFullPlayer(fullPlayerTab, theirs = false)
                    val more = watch?.rest?.invoke().orEmpty()
                    // Only while the link's list is still what plays.
                    val queued = player.state.value.queue.map { it.id }.toSet()
                    if (more.isNotEmpty() && watch != null && watch.songs.all { it.id in queued }) player.addToQueue(more)
                }
            }
            is desktop.app.LaunchTarget.Videos -> scope.launch {
                val songs = runCatching { watchVideos?.invoke(target.videoIds) }.getOrNull().orEmpty()
                if (songs.isNotEmpty()) {
                    player.playQueue(songs, 0)
                    openFullPlayer(fullPlayerTab, theirs = false)
                }
            }
            is desktop.app.LaunchTarget.Playlist -> {
                fullPlayerOpen = false
                navigator.navigate(Route.PlaylistPage(target.listId))
                // prism://play?list= starts it too (W4, 1.9.0 check: it only opened the page).
                if (target.autoPlay) scope.launch {
                    val songs = runCatching { musicSource.playlist(target.listId).songs }.getOrNull().orEmpty()
                    if (songs.isNotEmpty()) player.playList(songs, 0, playlistSource(target.listId))
                }
            }
            is desktop.app.LaunchTarget.Album -> {
                fullPlayerOpen = false
                navigator.navigate(Route.Album(target.browseId))
            }
            is desktop.app.LaunchTarget.Podcast -> {
                fullPlayerOpen = false
                navigator.navigate(Route.Podcast(target.browseId))
            }
            is desktop.app.LaunchTarget.Artist -> {
                fullPlayerOpen = false
                navigator.navigate(Route.Artist(target.channelId))
            }
            is desktop.app.LaunchTarget.PrismRoute -> {
                target.replayLink?.let { replay.open(it) }
                target.notice?.let { statusMessage = it }
                if (target.recognize || target.recognizeHistory) {
                    externalRecognize = target.recognize
                }
                if (target.openPlayer) {
                    openFullPlayer(fullPlayerTab)
                } else if (target.route != null) {
                    fullPlayerOpen = false
                    navigator.navigate(target.route)
                }
            }
            // (Explorer starts one Prism per selected file, each handing over its own: gathered into one queue.)
            is desktop.app.LaunchTarget.Files -> handedFiles.add(target.paths)
            is desktop.app.LaunchTarget.LookFile -> {
                val opener = openLookFile
                if (opener != null) opener(target.path) else statusMessage = com.prism.music.tr(com.prism.music.R.string.d_look_file_failed)
            }
            // (Asked about first, over any screen: desktop.ui.connect.ConnectOverlays.)
            is desktop.app.LaunchTarget.Party -> connect?.together?.open(target.text)
        }
    }

    LaunchedEffect(incomingArgs) {
        incomingArgs?.collect { argList ->
            desktop.app.LaunchLinks.parseArgs(argList).forEach(::openLaunchTarget)
        }
    }

    // The account read again by itself (desktop.data.AccountPull): when the window comes back to the front, and every
    // 15 minutes, so what the phone changed shows up here without a restart.
    val accountPull = remember { desktop.data.AccountPull() }
    var pullTick by remember { mutableIntStateOf(0) }
    val windowFocusedNow = windowFocused ?: androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    // The window's width in dp (0 until it is known): a narrow window gets the sidebar as its icon rail.
    val windowWidthDp = with(androidx.compose.ui.platform.LocalDensity.current) { androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width.toDp() }
    LaunchedEffect(windowFocusedNow, signedIn) { if (signedIn && windowFocusedNow && accountPull.onFocus()) pullTick++ }

    // Hoisted ambient requests (tray/hotkey/screensaver/idle from Main).
    LaunchedEffect(ambientOpen) { if (ambientOpen != null && onAmbientOpenChange == null) ambientLocalOpen = ambientOpen }
    LaunchedEffect(ambientRequest) { if (ambientRequest > 0) setAmbientOpen(true) }
    LaunchedEffect(ambientIdle) {
        val job = ambientIdle?.start(scope, 5_000L)
        try { job?.join() } finally { job?.cancel() }
    }
    LaunchedEffect(ambientShown) { if (!ambientShown) ambientIdle?.reset() }

    // Auto-PiP ("When you leave Prism", Settings → Playback): full-window video moves to the small window when the app
    // loses focus or is minimized, and comes back when the window is focused again.
    var autoPipPrevious by remember { mutableStateOf<desktop.video.MusicVideos.Where?>(null) }
    var autoPipActive by remember { mutableStateOf(false) }
    LaunchedEffect(musicVideos, autoPipEnabled, shellSettings.behavior.pip, videoModeState, videoWhereState, playerState.playing, windowFocusedNow, windowMinimized) {
        val mv = musicVideos ?: return@LaunchedEffect
        val auto = autoPipEnabled ?: (shellSettings.behavior.pip == PipMode.AUTO)
        val due = desktop.video.autoPipDue(auto, videoModeState, playerState.playing, videoWhereState, windowFocusedNow, windowMinimized)
        if (due) {
            if (!autoPipActive) {
                autoPipPrevious = desktop.video.previousWhere(videoWhereState, true)
                autoPipActive = true
                mv.show(desktop.video.MusicVideos.Where.SMALL_WINDOW)
            }
        } else if (autoPipActive) {
            if (!videoModeState || videoWhereState != desktop.video.MusicVideos.Where.SMALL_WINDOW) {
                autoPipActive = false
                autoPipPrevious = null
            } else if (windowFocusedNow && !windowMinimized) {
                autoPipActive = false
                val previous = autoPipPrevious
                autoPipPrevious = null
                mv.show(desktop.video.restoreWhere(previous))
            }
        }
    }
    LaunchedEffect(signedIn) {
        while (signedIn) { delay(60_000); if (accountPull.onTimer()) pullTick++ }
    }
    LaunchedEffect(signedIn, account, musicSource, playlistsVersion, pullTick) {
        if (signedIn) {
            accountPull.pulled()
            // A read that fails keeps the last list (as on the phone), rather than emptying the sidebar.
            runCatching { musicSource.library() }.getOrNull()?.let { sidebarPlaylists = it.playlists }
            // Likes in line with the account, the phone's way (likes made here and not landed yet stay).
            runCatching { actions.syncLiked() }.getOrNull()?.let { statusMessage = it }
            // Sync 1b: mirrors of Prism's playlists changed on another device come in (switch on only).
            playlistMirror?.accountRead()
        } else {
            sidebarPlaylists = emptyList()
        }
    }

    val currentId = playerState.current?.id
    val isCurrentLiked = currentId != null && currentId in likedIds

    fun handleResult(res: LibraryActionResult, onSuccess: () -> Unit = {}) {
        when (res) {
            LibraryActionResult.SignInRequired -> openSignIn()
            is LibraryActionResult.Failed -> statusMessage = res.message
            is LibraryActionResult.Done -> {
                res.message?.let { statusMessage = it }
                onSuccess()
            }
            is LibraryActionResult.Created -> {
                res.message?.let { statusMessage = it }
                onSuccess()
            }
        }
    }

    // As on the phone, a like works signed out too: it is kept here and reaches the account after signing in.
    fun toggleLikeFor(song: Song) {
        scope.launch { handleResult(actions.toggleLike(song)) }
    }

    fun toggleLike() {
        val song = playerState.current ?: return
        toggleLikeFor(song)
    }

    val songActions = SongActions(
        enabled = true,
        signedIn = signedIn,
        likedIds = likedIds,
        dislikedIds = dislikedIds,
        pinnedSongIds = pinnedSongIds,
        onPlayNext = { player.playNext(listOf(it)) },
        onAddToQueue = { player.addToQueue(listOf(it)) },
        onToggleLike = ::toggleLikeFor,
        onTogglePin = libraryOrder?.let { order -> { song -> order.toggleSongPinned(song) } },
        // "Not for me" works signed out too (kept locally in Dislikes and sent to the account after signing in).
        onToggleDislike = { song ->
            scope.launch { handleResult(actions.setDisliked(song, song.id !in dislikedIds)) }
        },
        onAddToPlaylist = { song ->
            if (signedIn) addToPlaylistSong = song else openSignIn()
        },
        onEditTags = ownLibrary?.let { { song -> tagTargets = listOf(song) } },
        onSignIn = openSignIn,
        onMessage = { statusMessage = it },
        onOpenSoundProofSettings = { navigator.navigate(Route.SoundProof) },
    )
    val defaultPhoneSource = remember(offlineRoot, scope) { offlineRoot?.let { OfflineOnThisPhone(it, scope) } }
    val collectionVideoSaved: (Song) -> Boolean = { song -> offlineRoot?.videoSaved(song.id) == true }
    val collectionPlayNext: (List<Song>) -> Unit = { songs -> player.playNext(songs) }
    val collectionAddQueue: (List<Song>) -> Unit = { songs -> player.addToQueue(songs) }
    val collectionAddPlaylist: (List<Song>) -> Unit = { songs ->
        if (signedIn) addSongsToPlaylist = songs else openSignIn()
    }
    val collectionAddTag: ((List<Song>) -> Unit)? = ownLibrary?.let { { songs -> tagTargets = songs } }
    val collectionCopyAsPrism: ((String, List<Song>) -> Unit)? = ownLibrary?.let { lib ->
        { title, songs -> lib.playlists.create(title, songs) }
    }
    val collectionShareCopyText: (String) -> Unit = songActions.copyText

    fun cycleRepeat() {
        val next = when (playerState.repeat) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        player.setRepeat(next)
    }

    fun toggleMute() {
        // The player's own, not the composed state: the key's actions are remembered.
        val volume = player.state.value.volume
        if (volume > 0.001f) {
            volumeBeforeMute = volume
            player.setVolume(0f)
        } else {
            // Back to the very volume it was muted at (the start's 0.65 if it was turned to nothing some other way).
            player.setVolume(volumeBeforeMute.takeIf { it > 0.001f } ?: 0.65f)
        }
    }

    // Any page asked for (the sidebar, a link, the tray's "About Prism") shows that page, not the full player over it.
    val navigations = navigator.navigations
    LaunchedEffect(navigations) { if (navigations > 0) fullPlayerOpen = false }
    // The mini player's lyric line: open the player as the bar's Lyrics button does.
    LaunchedEffect(fullPlayerRequests) {
        if (fullPlayerRequests > 0) openFullPlayer(FullPlayerTab.UP_NEXT)
    }

    fun focusSearch() {
        fullPlayerOpen = false
        if (navigator.current !is Route.Search) {
            navigator.navigate(Route.Search(searchQuery))
        }
        runCatching { searchFocusRequester.requestFocus() }
    }

    val shortcutActions = remember(player, navigator, onToggleMiniPlayer) {
        // This computer's player, unless it has nothing at all to play and the bar shows the phone's (LiveScreens.takesKeys).
        fun theirs() = liveNow?.takeIf { it.takesKeys }?.away
        ShortcutActions(
            onTogglePlay = { theirs()?.togglePlay() ?: player.togglePlay() },
            onNext = { theirs()?.next() ?: player.next() },
            onPrevious = { theirs()?.previous() ?: player.previous() },
            onVolumeDelta = { delta ->
                theirs()?.let { it.setVolume(it.volume + delta) } ?: player.setVolume((player.state.value.volume + delta).coerceIn(0f, 1f))
            },
            onToggleLyrics = { if (fullPlayerOpen) fullPlayerOpen = false else openFullPlayer(FullPlayerTab.UP_NEXT) },
            onToggleMiniPlayer = onToggleMiniPlayer,
            onFocusSearch = ::focusSearch,
            onBack = {
                if (fullPlayerOpen) fullPlayerOpen = false else navigator.back()
            },
            onForward = {
                if (!fullPlayerOpen) navigator.forward()
            },
            onOpenSettings = {
                fullPlayerOpen = false
                if (navigator.current !is Route.Settings) navigator.navigate(Route.Settings())
            },
            onEscape = {
                when {
                    desktop.ui.tour.DesktopCoach.run != null -> { desktop.ui.tour.DesktopCoach.skip(); true }
                    ambientShown -> { setAmbientOpen(false); true }
                    // Only while the video is really there to leave (the phone's player and a song without one draw none).
                    fullPlayerOpen && !fullPlayerTheirs && musicVideos?.video?.value != null && leaveFullVideo() -> true
                    fullPlayerOpen -> { fullPlayerOpen = false; true }
                    else -> false
                }
            },
            onToggleAmbient = { setAmbientOpen(!ambientShown, manual = true) },
            onSeekBy = { delta ->
                theirs()?.let { if (it.lengthKnown) it.seekBy(delta) } ?: run {
                    val length = player.state.value.durationMs
                    if (length > 0) player.seekTo((player.positionNow() + delta).coerceIn(0L, length))
                }
            },
            onToggleMute = { theirs()?.toggleMute() ?: toggleMute() },
        )
    }

    // Any text field with the keyboard, not the sidebar's search alone. (The page below isn't indented for this.)
    var typing by remember { mutableStateOf(false) }
    // Keys only come while something inside has the focus: as Prism opens, and after what had it is gone (the full player
    // closed), the shell takes it, so the shortcuts work without a click first.
    val shellFocus = remember { FocusRequester() }
    var focusInside by remember { mutableStateOf(false) }
    var focusOnAPart by remember { mutableStateOf(false) }
    LaunchedEffect(focusInside, windowFocusedNow) {
        if (focusInside || !windowFocusedNow) return@LaunchedEffect
        // A window coming back gives the focus to what had it before; only what is still without one a moment later is for the shell.
        delay(100)
        runCatching { shellFocus.requestFocus() }
    }
    // Shell commands handed in by Main (tray/Jump List/hotkeys/screensaver/--ambient).
    LaunchedEffect(shellCommands, player) {
        shellCommands?.collect { launch ->
            when (launch.command) {
                desktop.app.ShellCommand.AMBIENT, desktop.app.ShellCommand.SCREENSAVER_START,
                desktop.app.ShellCommand.SCREENSAVER_PREVIEW -> setAmbientOpen(true)
                desktop.app.ShellCommand.PLAY_PAUSE -> player.togglePlay()
                desktop.app.ShellCommand.NEXT -> player.next()
                desktop.app.ShellCommand.PREVIOUS -> player.previous()
                desktop.app.ShellCommand.TOGGLE_LIKE -> toggleLike()
                desktop.app.ShellCommand.SCREENSAVER_CONFIG -> {
                    setAmbientOpen(false)
                    val open = onScreensaverConfig
                    if (open != null) open() else navigator.navigate(Route.Settings())
                }
            }
        }
    }
    CompositionLocalProvider(
        LocalSettingsRepository provides playerPrefs,
        LocalLibraryOrder provides libraryOrder,
        LocalHistory provides historyData,
        desktop.ui.components.LocalSoundProofRepository provides soundProof,
        desktop.ui.components.LocalSoundProofPrefs provides shellSettings.soundProof,
    ) {
    desktop.ui.input.WatchTyping({ typing = it }) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .onFocusChanged { focusInside = it.hasFocus; focusOnAPart = it.hasFocus && !it.isFocused }
            .focusRequester(shellFocus)
            .background(colors.windowGradientEnd)
            .drawBehind {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(colors.windowGradientStart, colors.windowGradientMid, colors.windowGradientEnd),
                        center = Offset(size.width * 0.75f, -size.height * 0.1f),
                        radius = size.maxDimension * 1.1f,
                    )
                )
            }
            .onPreviewKeyEvent { event ->
                handleDesktopKeyEvent(event, isSearchFocused || typing, shortcutActions)
            }
            // Never a stop of its own for Tab: it can't take the focus from something inside.
            .focusProperties { canFocus = !focusOnAPart }
            .focusable(),
    ) {
        if (ambientShown) {
            WithPlayhead(ticking) { now -> desktop.ui.player.AmbientScreen(
                state = now,
                lyricsLoader = lyricsLoader,
                positionNow = { player.positionNow() },
                onExit = { setAmbientOpen(false) },
                modifier = Modifier.fillMaxSize(),
                exitOnActivity = ambientExitOnActivity && !ambientManual,
            ) }
            return@Column
        }
        titleBarWrapper {
            DesktopTitleBar(
                canGoBack = fullPlayerOpen || navigator.canGoBack,
                canGoForward = !fullPlayerOpen && navigator.canGoForward,
                onBack = {
                    if (fullPlayerOpen) fullPlayerOpen = false else navigator.back()
                },
                onForward = { navigator.forward() },
                isDark = darkTheme,
                onToggleTheme = onToggleTheme,
                onToggleMiniPlayer = onToggleMiniPlayer,
                onMinimize = onMinimize,
                onToggleMaximize = onToggleMaximize,
                onClose = onClose,
                onDarkSurface = fullPlayerOpen,
                modifier = if (fullPlayerOpen) Modifier.background(colors.fullPlayerBg) else Modifier,
                themeMenu = themeMenu,
            )
        }

        if (updates != null && !fullPlayerOpen) {
            val update by updates.available.collectAsState()
            val progress by updates.progress.collectAsState()
            update?.let { u ->
                UpdateBanner(
                    u, progress,
                    onUpdate = { updates.install(u, onHandedOver = onQuit) },
                    onWhatsNew = { updates.openPage(u) },
                    onNotNow = { updates.dismiss() },
                )
            }
        }

        var noticeShown by remember(startupNotice) { mutableStateOf(startupNotice != null) }
        if (startupNotice != null && noticeShown && !fullPlayerOpen) {
            StartupNotice(startupNotice, onDismiss = { noticeShown = false })
        }

        // The page's background (Screen backgrounds) behind the sidebar, the page and the player bar, as the phone's reaches
        // under its rail and bars; they frost it (DesktopScreenBackdrop). The full player draws its own, so none behind it.
        val theirs = live?.away
        val playerShown = (fullPlayerOpen || playerLeaving) && !(fullPlayerTheirs && theirs == null)
        val theirView = theirs?.let {
            AwayView(it, live.moving, {
                // Their player open as the music comes over: this computer's own takes its place.
                live.playHere { if (fullPlayerTheirs && fullPlayerOpen) { handedOver = true; fullPlayerTheirs = false } }
            }, showPlayHere = live.canPlayHere)
        }
        val theirLiked = theirs?.liked ?: (theirs?.song?.id?.let { it in likedIds } == true)
        val toggleTheirLike: (desktop.ui.live.AwayPlayer) -> Unit = { p ->
            p.liked?.let { p.setLiked(!it) } ?: toggleLikeFor(p.song)
        }
        // The song played last (this week), for the Ambient frost when nothing plays yet.
        val lastPlayed by produceState<com.prism.music.data.model.Song?>(null, listening) {
            value = runCatching { listening.plays(System.currentTimeMillis() - 7 * 24 * 3_600_000L).maxByOrNull { it.at }?.song }.getOrNull()
        }
        Box(Modifier.weight(1f)) { SharedDrawing(playerState, { player.positionNow() }, { player.seekTo(it) }, lastPlayed) {
        DesktopScreenBackdrop(if (playerShown) null else backdropScreenOf(navigator.current)) {
        Column(Modifier.fillMaxSize()) {
        if (playerShown && fullPlayerTheirs && theirView != null) {
            LiveFullPlayer(
                theirView, theirLiked, onToggleLike = { toggleTheirLike(theirView.player) }, onClose = { fullPlayerOpen = false },
                lyricsLoader = lyricsLoader, prefs = playerPrefs, leaving = playerLeaving && !fullPlayerOpen, modifier = Modifier.weight(1f),
            )
        } else if (playerShown) {
            WithPlayhead(ticking) { now -> FullPlayerView(
                state = now,
                liked = isCurrentLiked,
                activeTab = fullPlayerTab,
                onSelectTab = { fullPlayerTab = it },
                onClose = { fullPlayerOpen = false },
                onToggleLike = ::toggleLike,
                onToggleShuffle = { player.toggleShuffle() },
                onPrevious = { player.previous() },
                onTogglePlay = { player.togglePlay() },
                onNext = { player.next() },
                onSeek = { player.seekTo(it) },
                onSkipTo = { player.skipTo(it) },
                onRemoveAt = { player.removeAt(it) },
                onMove = { from, to -> player.moveShown(from, to) },
                lyricsLoader = lyricsLoader,
                positionNow = { player.positionNow() },
                modifier = Modifier.weight(1f),
                onStartRadio = onStartRadio?.let { start -> { playerState.current?.let(start) } },
                relatedLoader = relatedSource,
                onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                onOpenArtist = { artist ->
                    fullPlayerOpen = false
                    navigator.navigate(Route.Artist(artist.id, artist.title))
                },
                onCycleRepeat = ::cycleRepeat,
                onVolumeChange = { player.setVolume(it) },
                onOpenAlbum = { id, title ->
                    fullPlayerOpen = false
                    navigator.navigate(Route.Album(id, title))
                },
                onAddToPlaylist = playerState.current?.let { song -> { if (signedIn) addToPlaylistSong = song else openSignIn() } },
                prefs = playerPrefs,
                outputDevice = outputDevice,
                leaving = playerLeaving && !fullPlayerOpen,
                sleep = sleepActions,
                onMessage = { statusMessage = it },
                onDjMode = { player.setDjMode(it) },
                onOpenAmbient = { setAmbientOpen(true, manual = true) },
                flyIn = !handedOver,
                playerExtras = run {
                    val defaultTags: (() -> Unit)? = ownLibrary?.let { { playerState.current?.let { song -> tagTargets = listOf(song) } } }
                    val defaultVocabMining: (() -> Unit)? = playerPrefs?.let { p ->
                        { p.setLyricsVocabMining(!p.current.behavior.lyricsVocabMining) }
                    }
                    val supplied = playerHooks
                    val hooks = if (supplied == null) {
                        PlayerMenuHooks(tags = defaultTags, vocabMining = defaultVocabMining)
                    } else {
                        PlayerMenuHooks(
                            tags = supplied.tags ?: defaultTags,
                            lyricsSource = supplied.lyricsSource,
                            lyricsTiming = supplied.lyricsTiming,
                            translate = supplied.translate,
                            romanize = supplied.romanize,
                            enhance = supplied.enhance,
                            lyricsAgain = supplied.lyricsAgain,
                            lyricsIntoFile = supplied.lyricsIntoFile,
                            lyricsOnVideos = supplied.lyricsOnVideos,
                            vocabMining = supplied.vocabMining ?: defaultVocabMining,
                            soundProfile = supplied.soundProfile,
                            videoDownload = supplied.videoDownload,
                            extra = supplied.extra,
                            entries = supplied.entries,
                        )
                    }
                    PlayerExtras(
                        hooks = hooks,
                        speed = playerPrefs?.let { p ->
                            PlayerSpeedActions(
                                setMusicSpeed = { player.setMusicSpeed(it) },
                                setMusicPitch = { player.setMusicPitch(it) },
                                setEpisodeSpeed = { player.setEpisodeSpeed(it) },
                                setMusicDefaults = { speed, pitch -> p.setMusicDefaults(speed, pitch) },
                                defaults = { p.current.sound.musicSpeed to p.current.sound.musicPitch },
                            )
                        },
                        metadata = songMetadata,
                        genres = { songs, onBatch -> listening.genres(songs, onBatch) },
                        moreFrom = moreFrom ?: fallbackMoreFrom,
                        moreFromCount = playerPrefs?.current?.view?.parts?.moreFromCount ?: com.prism.music.data.MoreFrom.DEFAULT_COUNT,
                        onMoreFromCountChange = playerPrefs?.let { p -> { v -> p.setMoreFromCount(v) } },
                        playNext = { songs -> player.playNext(songs) },
                        relatedPlaylists = relatedPlaylists,
                        onOpenPlaylist = { playlist ->
                            fullPlayerOpen = false
                            navigator.navigate(Route.PlaylistPage(playlist.id, playlist.title))
                        },
                        notForMe = NotForMeHook(
                            isDisliked = { it.id in dislikedIds },
                            setDisliked = { song, disliked -> scope.launch { handleResult(actions.setDisliked(song, disliked)) } },
                        ),
                        onEqualizer = {
                            fullPlayerOpen = false
                            navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.SOUND_QUALITY.key, com.prism.music.tr(com.prism.music.R.string.equalizer)))
                        },
                        onListenTogether = {
                            fullPlayerOpen = false
                            navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.SPEAKERS_TVS_BROWSER.key, com.prism.music.tr(com.prism.music.R.string.listen_together)))
                        },
                        listenTogetherOn = { togetherState != desktop.connect.TogetherState.Idle },
                        onVideoMode = musicVideos?.let { mv -> { on: Boolean -> mv.setMode(on) } },
                        videoMode = videoModeState,
                        videoAvailable = musicVideos?.mayHaveVideo(now.current) == true,
                        nerdStats = { player.nerdStats() },
                        sleepScore = sleepScore ?: analysisController?.let { c -> { id -> runCatching { c.store.sleepScore(id) }.getOrNull() } },
                    )
                },
            ) }
        } else {
            Row(Modifier.weight(1f).fillMaxWidth()) {
                DesktopSidebar(
                    currentRoute = navigator.current,
                    searchQuery = searchQuery,
                    searchFocusRequester = searchFocusRequester,
                    onSearchQueryChange = { q ->
                        searchQuery = q
                        if (navigator.current is Route.Search) {
                            navigator.replace(Route.Search(q))
                        }
                    },
                    onSearchSubmit = { q ->
                        val link = desktop.app.LaunchLinks.parseLink(q)
                        if (link != null) {
                            searchQuery = ""
                            openLaunchTarget(link)
                        } else {
                            recentSearches.add(q, com.prism.music.data.HistoryPause.paused(shellSettings.behavior))
                            navigator.navigate(Route.Search(q))
                        }
                    },
                    onSearchFocusChanged = { isSearchFocused = it },
                    onNavigate = { route ->
                        navigator.navigate(route)
                    },
                    playlists = sidebarPlaylists,
                    accountName = prismProfileName ?: account?.let { it.name.ifBlank { SignInStrings.SIGNED_IN } },
                    forceRail = desktop.ui.chrome.sidebarForcedRail(windowWidthDp),
                )

                Box(Modifier.weight(1f).fillMaxHeight().joinedPageCorner()) {
                    when (val route = navigator.current) {
                        Route.Home -> HomeScreen(
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                            onNavigate = { navigator.navigate(it) },
                            forYou = forYou,
                            listening = listening,
                            accountName = prismProfileName ?: account?.name,
                            ownerName = account?.name,
                            nowPlaying = playerState.current,
                            onStartRadio = onStartRadio,
                            extras = homeExtras,
                            replay = replay,
                            ownSongs = remember(ownLibrary) { { id: String -> ownLibrary?.songsOf(id) } },
                            prefs = playerPrefs,
                            offersWait = tourStore?.shouldShowFirstSteps() == true,
                            speedDialRemoved = speedDialRemoved,
                            onRemoveFromSpeedDial = onRemoveFromSpeedDial,
                            onOpenDownloads = { navigator.navigate(Route.Downloads) },
                            onOpenLocalFiles = { navigator.navigate(Route.LocalFiles) },
                            onOpenMoods = { navigator.navigate(Route.Moods) },
                            onOpenNewReleases = { navigator.navigate(Route.NewReleases) },
                            dislikedIds = dislikedIds,
                        )
                        Route.Moods -> MoodsScreen(
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                            onNavigate = { navigator.navigate(it) },
                        )
                        is Route.Mix -> MixScreen(
                            mixId = route.id,
                            initialTitle = route.title,
                            forYou = remember(forYou, homeExtras) { forYou.withHolidays(homeExtras.holidays) },
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, playlistSource(route.id, route.title)) },
                            onNavigate = { navigator.navigate(it) },
                            onPlayTapped = { songs, i -> player.playTapped(songs, i, playlistSource(route.id, route.title)) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, playlistSource(route.id, route.title), shuffle = true) },
                        )
                        Route.Explore -> ExploreScreen(
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                            onNavigate = { navigator.navigate(it) },
                            onOpenMoods = { navigator.navigate(Route.Moods) },
                            feedEntry = shellSettings.behavior.swipeFeed,
                            onOpenFeed = { navigator.navigate(Route.Feed) },
                        )
                        Route.Library -> LibraryScreen(
                            isLoggedIn = signedIn,
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, librarySource()) },
                            onPlayTapped = { songs, i -> player.playTapped(songs, i, librarySource()) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, librarySource(), shuffle = true) },
                            onNavigate = { navigator.navigate(it) },
                            onSignIn = openSignIn,
                            songActions = songActions,
                            playlistsVersion = playlistsVersion,
                            listening = listening,
                            extras = libraryExtras,
                            ownLibrary = ownLibrary,
                            onNewSmartPlaylist = ownLibrary?.let { { newSmartOpen = true } },
                            onOpenPodcasts = podcasts?.let { { navigator.navigate(Route.Podcasts) } },
                            onOpenBlend = blends?.let { { navigator.navigate(Route.Blend) } },
                            onNewPlaylist = {
                                if (signedIn) {
                                    newPlaylistFirstSong = null
                                    newPlaylistSongs = null
                                    newPlaylistOpen = true
                                } else {
                                    openSignIn()
                                }
                            },
                            libraryOrder = libraryOrder,
                            historyData = historyData,
                            onOpenFolder = { id ->
                                val name = ownLibrary?.playlists?.folders?.value?.firstOrNull { it.id == id }?.name.orEmpty()
                                navigator.navigate(Route.Folder(id, name))
                            },
                            onAddToQueue = { songs -> player.addToQueue(songs) },
                            onOpenDownloads = { navigator.navigate(Route.Downloads) },
                            favoriteArtists = favoriteArtistIds,
                            onDeletePlaylist = { playlist ->
                                if (signedIn) scope.launch { handleResult(actions.deletePlaylist(playlist.id)) } else openSignIn()
                            },
                            onHistoryChanged = onHistoryChanged,
                        )
                        Route.Uploads -> libraryExtras.uploads?.let { uploads ->
                            desktop.ui.screens.UploadsScreen(
                                uploads = uploads,
                                isLoggedIn = signedIn,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, librarySource()) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, librarySource()) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, librarySource(), shuffle = true) },
                                onNavigate = { navigator.navigate(it) },
                                pickFile = libraryExtras.pickUpload,
                                onSignIn = openSignIn,
                                songActions = songActions,
                            )
                        }
                        // desktop/offline: Downloads (B22) and your music folders (B25).
                        Route.Downloads -> desktop.offline.LocalOffline.current?.let { off ->
                            desktop.ui.offline.DownloadsScreen(
                                downloads = off.downloads,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, librarySource()) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, librarySource()) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, librarySource(), shuffle = true) },
                                onNavigate = { navigator.navigate(it) },
                                songActions = songActions,
                                onSavedWhilePlaying = { navigator.navigate(Route.SavedWhilePlaying) },
                                onPlayNextSongs = collectionPlayNext,
                                onAddToQueueSongs = collectionAddQueue,
                                onAddToPlaylistSongs = collectionAddPlaylist,
                                onAddTagSongs = collectionAddTag,
                                prefs = collectionPrefs,
                                videoSaved = { song -> off.videoSaved(song.id) },
                                shareCopyText = collectionShareCopyText,
                            )
                        } ?: PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.downloads), subtitle = "", tag = "screen_downloads")
                        Route.SavedWhilePlaying -> SavedWhilePlayingScreen(
                            offline = offlineRoot,
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, librarySource()) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, librarySource(), shuffle = true) },
                            onNavigate = { navigator.navigate(it) },
                            onBack = { if (!navigator.back()) navigator.navigate(Route.Downloads) },
                            songActions = songActions,
                        )
                        Route.LocalFiles -> desktop.offline.LocalOffline.current?.takeIf { it.local != null }?.let { off ->
                            desktop.ui.offline.LocalFilesScreen(
                                library = off.local!!,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, librarySource()) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, librarySource()) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, librarySource(), shuffle = true) },
                                songActions = songActions,
                                rescan = off::rescanLocal,
                                prefs = playerPrefs,
                                currentSongId = playerState.current?.id,
                                likedIds = likedIds,
                                recentIds = recentLocalIds,
                                downloads = off.downloads.completedSongs(),
                                lyricsToFiles = lyricsToFiles,
                                onNotice = off::notice,
                            )
                        } ?: PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.local_files), subtitle = "", tag = "screen_local_files")
                        Route.Replay -> desktop.replay.ui.ReplayPage(
                            onPlaySongs = { songs, startIndex -> player.playQueue(songs, startIndex) },
                            onNavigate = { navigator.navigate(it) },
                            replay = replay,
                            signedIn = signedIn,
                            savePlaylist = { title, songs, description ->
                                when (val result = actions.createPlaylistFrom(title, songs, description)) {
                                    is LibraryActionResult.Created -> result.playlistId
                                    else -> null
                                }
                            },
                            storyAudioFactory = replay.storyAudio,
                        )
                        is Route.Search -> SearchScreen(
                            query = route.query.ifEmpty { searchQuery },
                            searchSource = searchSource,
                            onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                            onNavigate = { navigator.navigate(it) },
                            songActions = songActions,
                            musicSource = musicSource,
                            listening = listening,
                            signedIn = signedIn,
                            recentSearches = recentSearches,
                            onSearchFor = { q -> searchQuery = q; navigator.navigate(Route.Search(q)) },
                            online = onlineNow,
                            onThisPhone = onThisPhoneSource ?: defaultPhoneSource,
                            lyricsSearch = lyricsSearch,
                        )
                        is Route.Album -> AlbumScreen(
                            albumId = route.id,
                            initialTitle = route.title,
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, albumSource(route.id, route.title)) },
                            onNavigate = { navigator.navigate(it) },
                            songActions = songActions,
                            playingId = playerState.current?.id,
                            listening = listening,
                            onPlayTapped = { songs, i -> player.playTapped(songs, i, albumSource(route.id, route.title)) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, albumSource(route.id, route.title), shuffle = true) },
                            onSetHomeLayout = playerPrefs?.let { p -> { layout -> p.setHomeLayout(layout) } },
                            prefs = collectionPrefs,
                            videoSaved = collectionVideoSaved,
                            onPlayNextSongs = collectionPlayNext,
                            onAddToQueueSongs = collectionAddQueue,
                            onAddToPlaylistSongs = collectionAddPlaylist,
                            onAddTagSongs = collectionAddTag,
                            onCopyAsPrism = collectionCopyAsPrism,
                            shareCopyText = collectionShareCopyText,
                            onToggleLibraryPin = libraryOrder?.let { order -> { order.setPinned(route.id, route.id !in order.pinned.value) } },
                            libraryPinned = route.id in pinnedIds,
                            onHideFromLibrary = libraryOrder?.let { order -> { order.setHidden(route.id, true) } },
                            onMoveToFolder = ownLibrary?.let { { moveToFolderTarget = route.id to route.title } },
                            onToggleExclusion = exclusions?.let { ex ->
                                { ex.setPlaylist(com.prism.music.data.foryou.Excluded(route.id, route.title), route.id !in excludedPlaylists.map { it.id }) }
                            },
                            excluded = excludedPlaylists.any { it.id == route.id },
                        )
                        is Route.Artist -> ArtistScreen(
                            artistId = route.id,
                            initialTitle = route.title,
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, artistSource(route.id, route.title)) },
                            onNavigate = { navigator.navigate(it) },
                            songActions = songActions,
                            listening = listening,
                            onPlayTapped = { songs, i -> player.playTapped(songs, i, tapSource(songs, artistSource(route.id, route.title))) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, artistSource(route.id, route.title), shuffle = true) },
                            signatures = artistSignatures,
                            onSetSignature = artistPrefs?.let { p -> { id, key -> p.setSignature(id, key) } },
                            artistGenre = artistGenre,
                        )
                        is Route.PlaylistPage -> if (desktop.spotify.SpotifyShelf.isShelf(route.id) && libraryExtras.spotify != null) {
                            // A Spotify playlist (B6): its songs from the shelf; opening it keeps it in step with Spotify.
                            val spotify = libraryExtras.spotify
                            val shelfLists by spotify.pageLists.collectAsState()
                            LaunchedEffect(route.id) { spotify.opened(route.id) }
                            desktop.ui.screens.LocalPlaylistScreen(
                                playlistId = route.id,
                                initialTitle = route.title,
                                load = { spotify.page(route.id) ?: error(com.prism.music.tr(com.prism.music.R.string.d_collection_playlist_error)) },
                                version = shelfLists.firstOrNull { it.id == route.id }.hashCode(),
                                musicSource = musicSource,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, playlistSource(route.id, route.title)) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, playlistSource(route.id, route.title)) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, playlistSource(route.id, route.title), shuffle = true) },
                                onNavigate = { navigator.navigate(it) },
                                songActions = songActions,
                                playingId = playerState.current?.id,
                                listening = listening,
                                prefs = collectionPrefs,
                                videoSaved = collectionVideoSaved,
                                onPlayNextSongs = collectionPlayNext,
                                onAddToQueueSongs = collectionAddQueue,
                                onAddToPlaylistSongs = collectionAddPlaylist,
                                onAddTagSongs = collectionAddTag,
                                onCopyAsPrism = collectionCopyAsPrism,
                                shareCopyText = collectionShareCopyText,
                            )
                        } else PlaylistScreen(
                            playlistId = route.id,
                            initialTitle = route.title,
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, playlistSource(route.id, route.title)) },
                            onPlayTapped = { songs, i -> player.playTapped(songs, i, playlistSource(route.id, route.title)) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, playlistSource(route.id, route.title), shuffle = true) },
                            initialGenre = route.genre,
                            onSetHomeLayout = playerPrefs?.let { p -> { layout -> p.setHomeLayout(layout) } },
                            onNavigate = { navigator.navigate(it) },
                            songActions = songActions,
                            playlistsVersion = playlistsVersion,
                            playingId = playerState.current?.id,
                            listening = listening,
                            onRemoveFromPlaylist = { playlistId, song, setVideoId, onRemoved ->
                                scope.launch {
                                    handleResult(actions.removeFromPlaylist(playlistId, song, setVideoId)) {
                                        onRemoved()
                                    }
                                }
                            },
                            onRenamePlaylist = { playlistId, currentTitle ->
                                if (signedIn) renameTarget = playlistId to currentTitle else openSignIn()
                            },
                            onDeletePlaylist = { playlistId, currentTitle ->
                                if (signedIn) deleteTarget = playlistId to currentTitle else openSignIn()
                            },
                            prefs = collectionPrefs,
                            videoSaved = collectionVideoSaved,
                            onPlayNextSongs = collectionPlayNext,
                            onAddToQueueSongs = collectionAddQueue,
                            onAddToPlaylistSongs = collectionAddPlaylist,
                            onAddTagSongs = collectionAddTag,
                            onCopyAsPrism = collectionCopyAsPrism,
                            shareCopyText = collectionShareCopyText,
                            onToggleLibraryPin = libraryOrder?.let { order -> { order.setPinned(route.id, route.id !in order.pinned.value) } },
                            libraryPinned = route.id in pinnedIds,
                            onHideFromLibrary = libraryOrder?.let { order -> { order.setHidden(route.id, true) } },
                            onMoveToFolder = ownLibrary?.let { { moveToFolderTarget = route.id to route.title } },
                            onToggleExclusion = exclusions?.let { ex ->
                                { ex.setPlaylist(com.prism.music.data.foryou.Excluded(route.id, route.title), route.id !in excludedPlaylists.map { it.id }) }
                            },
                            excluded = excludedPlaylists.any { it.id == route.id },
                            onMovePlaylistItem = { playlistId, videoId, setVideoId, nextSetVideoId, onDone ->
                                scope.launch {
                                    val result = actions.movePlaylistItem(playlistId, videoId, setVideoId, nextSetVideoId)
                                    val ok = result is LibraryActionResult.Done || result is LibraryActionResult.Created
                                    val why = (result as? LibraryActionResult.Failed)?.message
                                    onDone(ok, why)
                                }
                            },
                        )
                        is Route.Mood -> MoodScreen(
                            browseId = route.browseId,
                            params = route.params,
                            title = route.title,
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                            onNavigate = { navigator.navigate(it) },
                        )
                        Route.About -> AboutScreen()
                        Route.Podcasts -> if (podcasts != null) {
                            desktop.ui.podcasts.PodcastsScreen(
                                podcasts = podcasts,
                                signedIn = signedIn,
                                currentSongId = playerState.current?.id,
                                onPlayEpisode = { ep ->
                                    player.playList(
                                        listOf(ep), 0,
                                        desktop.player.QueueSource(
                                            desktop.player.QueueSource.Kind.OTHER, ep.podcastId ?: ep.id,
                                            title = ep.title, originId = ep.podcastId ?: ep.id,
                                        ),
                                    )
                                },
                                onNavigate = { navigator.navigate(it) },
                            )
                        } else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.podcasts), subtitle = "", tag = "screen_podcasts")
                        is Route.Podcast -> if (podcasts != null) {
                            desktop.ui.podcasts.PodcastShowScreen(
                                showId = route.id,
                                initialTitle = route.title,
                                podcasts = podcasts,
                                currentSongId = playerState.current?.id,
                                onPlayEpisode = { ep ->
                                    player.playList(
                                        listOf(ep), 0,
                                        desktop.player.QueueSource(
                                            desktop.player.QueueSource.Kind.OTHER, route.id,
                                            title = route.title.ifBlank { ep.title }, originId = route.id,
                                        ),
                                    )
                                },
                                onNavigate = { navigator.navigate(it) },
                                onBack = { if (!navigator.back()) navigator.navigate(Route.Podcasts) },
                            )
                        } else PlaceholderSectionScreen(title = route.title.ifBlank { com.prism.music.tr(com.prism.music.R.string.podcast) }, subtitle = "", tag = "screen_podcast_show")
                        is Route.SmartPlaylist -> if (ownLibrary != null) {
                            desktop.ui.library.SmartPlaylistScreen(
                                listId = route.id,
                                initialTitle = route.title,
                                own = ownLibrary,
                                currentSongId = playerState.current?.id,
                                songActions = songActions,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, playlistSource(route.id, route.title)) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, playlistSource(route.id, route.title)) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, playlistSource(route.id, route.title), shuffle = true) },
                                onNavigate = { navigator.navigate(it) },
                                onBack = { if (!navigator.back()) navigator.navigate(Route.Library) },
                                listening = listening,
                                prefs = collectionPrefs,
                                videoSaved = collectionVideoSaved,
                                onPlayNextSongs = collectionPlayNext,
                                onAddToQueueSongs = collectionAddQueue,
                                onAddToPlaylistSongs = collectionAddPlaylist,
                                onAddTagSongs = collectionAddTag,
                                onCopyAsPrism = collectionCopyAsPrism,
                                onSetHomeLayout = playerPrefs?.let { p -> { layout -> p.setHomeLayout(layout) } },
                                onToggleLibraryPin = libraryOrder?.let { order -> { order.setPinned(route.id, route.id !in order.pinned.value) } },
                                libraryPinned = route.id in pinnedIds,
                                onHideFromLibrary = libraryOrder?.let { order -> { order.setHidden(route.id, true) } },
                                onMoveToFolder = ownLibrary?.let { { moveToFolderTarget = route.id to route.title } },
                                onToggleExclusion = exclusions?.let { ex ->
                                    { ex.setPlaylist(com.prism.music.data.foryou.Excluded(route.id, route.title), route.id !in excludedPlaylists.map { it.id }) }
                                },
                                excluded = excludedPlaylists.any { it.id == route.id },
                            )
                        } else PlaceholderSectionScreen(title = route.title.ifBlank { com.prism.music.tr(com.prism.music.R.string.smart_playlist) }, subtitle = "", tag = "screen_smart_playlist")
                        is Route.TagPage -> if (ownLibrary != null) {
                            desktop.ui.library.TagScreen(
                                tag = route.tag,
                                own = ownLibrary,
                                onRenamed = { name -> if (navigator.current == route) navigator.replace(Route.TagPage(name)) },
                                songActions = songActions,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, librarySource()) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, librarySource()) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, librarySource(), shuffle = true) },
                                onNavigate = { navigator.navigate(it) },
                                onBack = { if (!navigator.back()) navigator.navigate(Route.Library) },
                                listening = listening,
                                prefs = collectionPrefs,
                                videoSaved = collectionVideoSaved,
                                onPlayNextSongs = collectionPlayNext,
                                onAddToQueueSongs = collectionAddQueue,
                                onAddToPlaylistSongs = collectionAddPlaylist,
                                onAddTagSongs = collectionAddTag,
                                onCopyAsPrism = collectionCopyAsPrism,
                            )
                        } else PlaceholderSectionScreen(title = route.tag, subtitle = "", tag = "screen_tag")
                        is Route.Folder -> {
                            val foldersFlow = remember(ownLibrary) {
                                ownLibrary?.playlists?.folders ?: kotlinx.coroutines.flow.flowOf(emptyList<com.prism.music.data.PlaylistFolder>())
                            }
                            val folders by foldersFlow.collectAsState(initial = emptyList<com.prism.music.data.PlaylistFolder>())
                            val prismFlow = remember(ownLibrary) {
                                ownLibrary?.playlists?.lists ?: kotlinx.coroutines.flow.flowOf(emptyList<com.prism.music.data.PrismList>())
                            }
                            val prismLists by prismFlow.collectAsState(initial = emptyList<com.prism.music.data.PrismList>())
                            val savedFlow = remember(ownLibrary) {
                                ownLibrary?.playlists?.playlists ?: kotlinx.coroutines.flow.flowOf(emptyList<com.prism.music.data.SavedPlaylist>())
                            }
                            val savedLists by savedFlow.collectAsState(initial = emptyList<com.prism.music.data.SavedPlaylist>())
                            val folderPlaylists = remember(prismLists, savedLists) {
                                prismLists.map { it.item() } + savedLists.map { it.item() }
                            }
                            val loader: suspend (String) -> List<Song>? = { pid ->
                                runCatching { ownLibrary?.songsOf(pid) ?: musicSource.playlist(pid).songs }.getOrNull()
                            }
                            FolderScreen(
                                id = route.id,
                                folders = folders,
                                playlists = folderPlaylists,
                                onBack = { if (!navigator.back()) navigator.navigate(Route.Library) },
                                onOpenPlaylist = { item -> navigator.navigate(Route.PlaylistPage(item.id, item.title)) },
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, playlistSource(route.id, route.name)) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, playlistSource(route.id, route.name)) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, playlistSource(route.id, route.name), shuffle = true) },
                                onAddToQueue = { songs -> player.addToQueue(songs) },
                                ownLibrary = ownLibrary,
                                loadSongs = loader,
                                songActions = songActions,
                            )
                        }
                        is Route.Settings -> if (settingsContent != null) {
                            val target = desktop.ui.settings.SettingsRoutes.resolve(route.page, route.find)
                            if (!target.known && route.page != null) {
                                // An unknown page shows its notice and settles on the settings root, never on Looks.
                                LaunchedEffect(route.page, route.find) {
                                    statusMessage = com.prism.music.tr(com.prism.music.R.string.d_settings_page_not_found)
                                    navigator.replace(Route.Settings(page = null, find = route.find))
                                }
                            }
                            val resolvedPage = if (target.known) target.page?.key else null
                            settingsContent(resolvedPage) { navigator.navigate(Route.Settings(it)) }
                        } else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.settings), subtitle = "", tag = "screen_settings")
                        Route.SignIn -> if (signIn != null) SignInScreen(signIn, extra = {
                            if (libraryImporter != null || startupNotice != null) BringLibraryCard(libraryImporter, signIn.pickBackup)
                        }) else PlaceholderSectionScreen(
                            title = SignInStrings.SIGN_IN,
                            subtitle = SignInStrings.TITLE,
                            tag = "screen_signin",
                        )
                        // desktop/finish-m9 (B42): Blend hub and saved Blend detail.
                        Route.Blend -> if (blends != null) {
                            desktop.ui.blend.BlendScreen(
                                blends = blends,
                                onNavigate = { navigator.navigate(it) },
                            )
                        } else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.blend), subtitle = "", tag = "screen_blend")
                        is Route.BlendDetail -> if (blends != null) {
                            desktop.ui.blend.BlendDetailScreen(
                                who = route.who,
                                blends = blends,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, playlistSource("blend:${route.who}", com.prism.music.tr(com.prism.music.R.string.blend))) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, playlistSource("blend:${route.who}", com.prism.music.tr(com.prism.music.R.string.blend)), shuffle = true) },
                                onBack = { if (!navigator.back()) navigator.navigate(Route.Blend) },
                            )
                        } else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.blend), subtitle = "", tag = "screen_blend_detail")
                        // desktop/finish-m9 (B46): Desktop Guide.
                        Route.Guide -> desktop.ui.tour.DesktopGuideScreen(
                            onTakeFirstSteps = {
                                navigator.navigate(Route.Home)
                                desktop.ui.tour.DesktopFirstSteps.start { end ->
                                    tourStore?.markFirstStepsDone()
                                    if (end == desktop.ui.tour.DesktopCoachEnd.FINISHED) tourClosingOpen = true
                                }
                            },
                            onOpenWhatsNew = { whatsNewOpen = true },
                            onShowMe = { topic ->
                                topic.showMeStep?.invoke()?.let { step ->
                                    desktop.ui.tour.DesktopCoach.start(listOf(step), label = topic.title)
                                }
                            },
                        )
                        // ---------------------------------------------------- Wave 5 routes
                        Route.NewReleases -> {
                            val radar = releaseRadar
                            val radarFlow = remember(radar) {
                                radar?.freshReleases ?: MutableStateFlow(emptyList<com.prism.music.data.db.ReleaseEntity>())
                            }
                            val radarReleases by radarFlow.collectAsState()
                            val legacyFlow = remember(newReleases) {
                                newReleases?.fresh ?: MutableStateFlow(emptyList<desktop.foryou.NewReleases.Release>())
                            }
                            val legacyReleases by legacyFlow.collectAsState()
                            val runningFlow = remember(radar) { radar?.running ?: MutableStateFlow(false) }
                            val running by runningFlow.collectAsState()
                            LaunchedEffect(radar) {
                                if (radar != null) {
                                    radar.pageSeen()
                                    runCatching { radar.reload() }
                                }
                            }
                            val cards = remember(radar, radarReleases, legacyReleases) {
                                if (radar != null) {
                                    radarReleases.map { r ->
                                        ReleaseCard(
                                            id = r.id, artistId = r.artistId, artistName = r.artistName, title = r.title,
                                            kind = r.kind, releaseDate = r.releaseDate, thumbnail = r.thumbnail,
                                            playlistId = r.playlistId, firstSeenAt = r.firstSeenAt,
                                        )
                                    }
                                } else {
                                    legacyReleases.map { r ->
                                        ReleaseCard(
                                            id = r.id, artistId = r.artistId, artistName = r.artistName, title = r.title,
                                            kind = r.kind, releaseDate = null, thumbnail = r.thumbnail,
                                            playlistId = r.playlistId, firstSeenAt = r.firstSeenAt,
                                        )
                                    }
                                }
                            }
                            NewReleasesScreen(
                                releases = cards,
                                running = running,
                                starredIds = favoriteArtistIds,
                                savedIds = savedReleaseIds,
                                mostPlayedArtistIds = mostPlayedArtistIds,
                                onRefresh = {
                                    radar?.let { r ->
                                        scope.launch {
                                            runCatching { r.refresh() }
                                            runCatching { r.reload() }
                                        }
                                    }
                                },
                                onOpenAlbum = { card -> navigator.navigate(Route.Album(card.id, card.title)) },
                                onBack = { if (!navigator.back()) navigator.navigate(Route.Home) },
                            )
                        }
                        is Route.GenrePlaylists -> GenrePlaylistsScreen(
                            prefs = customGenrePlaylists ?: forYouService?.customGenrePlaylists,
                            forYou = forYouService,
                            genreCatalog = genreCatalog,
                            onOpenMix = { mix -> navigator.navigate(Route.Mix(mix.id, mix.title)) },
                            onBack = { if (!navigator.back()) navigator.navigate(Route.Home) },
                            onMessage = { statusMessage = it },
                            initialEditId = route.editId,
                        )
                        Route.Setup -> if (playerPrefs != null) SetupScreen(
                            prefs = playerPrefs,
                            looks = looks,
                            onAccount = {
                                val callback = onSetupAccount
                                if (callback != null) callback() else navigator.navigate(Route.PrismAccount(onboarding = true))
                            },
                            onSignIn = {
                                val callback = onSetupSignIn
                                if (callback != null) callback() else navigator.navigate(Route.SignIn)
                            },
                            onImport = {
                                val callback = onSetupImport
                                if (callback != null) callback() else navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.ACCOUNTS_SHARING.key))
                            },
                            onDone = { navigator.navigate(Route.PickArtists(onboarding = true)) },
                            onRestore = { onRestore?.invoke() },
                            onPickLanguage = onPickLanguage ?: { desktop.data.DesktopLanguage.save(it) },
                            onPickLook = onPickLook,
                        ) else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.app_name), subtitle = "", tag = "screen_setup")
                        Route.Welcome -> WelcomeScreen(
                            onSignIn = {
                                val callback = onSetupSignIn
                                if (callback != null) callback() else navigator.navigate(Route.SignIn)
                            },
                            onAccount = {
                                val callback = onSetupAccount
                                if (callback != null) callback() else navigator.navigate(Route.PrismAccount(onboarding = true))
                            },
                            onSkip = { navigator.navigate(Route.PickArtists(onboarding = true)) },
                            onRestore = onRestore,
                        )
                        is Route.PrismAccount -> if (prismAccount != null) {
                            val profile by prismAccount.profile.collectAsState()
                            val ownListsFlow = remember(ownLibrary) {
                                ownLibrary?.lists ?: MutableStateFlow(emptyList<com.prism.music.data.PrismList>())
                            }
                            val ownLists by ownListsFlow.collectAsState()
                            val stats = remember(likedIds, ownLists, savedAlbums, favoriteArtistList) {
                                AccountStats(
                                    likedSongs = likedIds.size,
                                    playlists = ownLists.size,
                                    savedAlbums = savedAlbums.size,
                                    starredArtists = favoriteArtistList.size,
                                )
                            }
                            val keptCopies = remember(profile, ownLists) {
                                profile?.brought?.values?.count { id -> ownLists.any { it.id == id } } ?: 0
                            }
                            PrismAccountScreen(
                                account = prismAccount,
                                onboarding = route.onboarding,
                                onDone = {
                                    if (route.onboarding) {
                                        navigator.navigate(Route.PickArtists(onboarding = true))
                                    } else if (!navigator.back()) {
                                        navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.ACCOUNTS_SHARING.key))
                                    }
                                },
                                loggedIn = account != null || signedIn,
                                accountName = profile?.name?.takeIf { it.isNotBlank() } ?: account?.name.orEmpty(),
                                accountAvatar = account?.avatar.orEmpty(),
                                stats = stats,
                                keptCopies = keptCopies,
                                onBringOver = if (account != null || signedIn) ({ progress -> prismAccount.bringOver(progress) }) else null,
                                onClearKeptCopies = ownLibrary?.let { lib ->
                                    {
                                        val ids = lib.lists.value.map { it.id }.toSet()
                                        prismAccount.clearBroughtCopies(ids) { id -> lib.playlists.delete(id) }
                                    }
                                },
                                onDelete = { prismAccount.delete() },
                                onMessage = { statusMessage = it },
                            )
                        } else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.prism_account), subtitle = "", tag = "screen_account")
                        is Route.PickArtists -> if (artistPrefs != null) PickArtistsScreen(
                            artistPrefs = artistPrefs,
                            onboarding = route.onboarding,
                            onDone = {
                                if (route.onboarding) {
                                    val prefs = playerPrefs
                                    if (prefs != null) {
                                        DesktopFirstRun.finishOnboarding(prefs) { navigator.replace(Route.Home) }
                                    } else {
                                        navigator.replace(Route.Home)
                                    }
                                } else if (!navigator.back()) {
                                    navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.RECOMMENDATIONS_HISTORY.key))
                                }
                            },
                            online = onlineNow,
                            loadGenres = { pickGenresFrom(musicSource) },
                            loadArtists = { chosen -> pickArtistsForGenres(musicSource, searchSource, chosen) },
                            searchArtists = { q -> searchPickArtists(searchSource, q) },
                            onChanged = {
                                forYou.onHomeShown()
                                releaseRadar?.let { radar ->
                                    scope.launch {
                                        runCatching { radar.refresh(minHours = 0) }
                                        runCatching { radar.reload() }
                                    }
                                }
                            },
                        ) else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.your_artists), subtitle = "", tag = "screen_pick_artists")
                        Route.Exclusions -> if (exclusions != null) ExclusionsPage(
                            exclusions = exclusions,
                            onBack = {
                                if (!navigator.back()) navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.RECOMMENDATIONS_HISTORY.key))
                            },
                        ) else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.exclusions), subtitle = "", tag = "screen_exclusions")
                        Route.Feed -> {
                            val factory = feedFactory
                            if (factory == null) {
                                PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.feed_title), subtitle = "", tag = "screen_feed")
                            } else {
                                val controller = remember(factory) {
                                    factory.create(
                                        ShellFeedCallbacks(
                                            onLike = { song -> toggleLikeFor(song) },
                                            onDislike = { song -> scope.launch { handleResult(actions.setDisliked(song, true)) } },
                                            onPlayWhole = { song ->
                                                player.playQueue(listOf(song), 0)
                                                if (!navigator.back()) navigator.navigate(Route.Explore)
                                            },
                                            onPauseMain = { if (playerState.playing) player.pause() },
                                        ),
                                    )
                                }
                                LaunchedEffect(windowMinimized) { runCatching { controller.away(windowMinimized) } }
                                FeedScreen(
                                    controller = controller,
                                    onBack = { if (!navigator.back()) navigator.navigate(Route.Explore) },
                                    onAddToPlaylist = { song -> if (signedIn) addToPlaylistSong = song else openSignIn() },
                                    likedIds = likedIds,
                                    keyboardEnabled = addToPlaylistSong == null,
                                )
                            }
                        }
                        Route.SoundProof -> if (soundProof != null && playerPrefs != null) SoundProofPage(
                            repository = soundProof,
                            prefs = playerPrefs,
                            onBack = {
                                if (!navigator.back()) navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.RECOMMENDATIONS_HISTORY.key))
                            },
                            onMessage = { statusMessage = it },
                        ) else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.soundproof_title), subtitle = "", tag = "screen_soundproof")
                    }

                    (statusMessage ?: live?.message)?.let { StatusToast(it, Modifier.align(Alignment.BottomCenter)) }
                }
            }
        }

            // The phone's song has the bar: so do its buttons.
            val inBar = theirView?.takeIf { live.bar }
            val bar = inBar?.player
            if (!playerShown) WithPlayhead(ticking) { now -> BottomPlayerBar(
                state = bar?.state ?: now,
                liked = if (bar != null) theirLiked else isCurrentLiked,
                lyricsActive = fullPlayerOpen,
                queueActive = fullPlayerOpen && fullPlayerTab == FullPlayerTab.UP_NEXT,
                onToggleLike = { if (bar != null) toggleTheirLike(bar) else toggleLike() },
                onToggleShuffle = { player.toggleShuffle() },
                onPrevious = { bar?.previous() ?: player.previous() },
                onTogglePlay = { bar?.togglePlay() ?: player.togglePlay() },
                onNext = { bar?.next() ?: player.next() },
                onCycleRepeat = ::cycleRepeat,
                onSeek = { bar?.seekTo(it) ?: player.seekTo(it) },
                onVolumeChange = { bar?.setVolume(it) ?: player.setVolume(it) },
                onToggleMute = { bar?.toggleMute() ?: toggleMute() },
                onOpenLyrics = { openFullPlayer(FullPlayerTab.UP_NEXT) },
                // Asked for by name: the side panel comes back if it was put away.
                onOpenQueue = {
                    if (playerPrefs?.queuePanelHidden == true) playerPrefs.setQueuePanelHidden(false)
                    openFullPlayer(FullPlayerTab.UP_NEXT)
                },
                // Player → Reopen on the last page: the side panel's last tab, else Up next.
                onOpenFullPlayer = { openFullPlayer(desktop.ui.screens.PlayerPageMemory.tabFor(shellSettings)) },
                modifier = Modifier.desktopTourAnchor(desktop.ui.tour.DesktopTourAnchor.PLAYER_BAR),
                sleep = sleepActions.takeIf { bar == null },
                away = inBar,
                above = theirs?.takeIf { live.also }?.let { t -> { LiveAlsoLine(t.device) { openFullPlayer(FullPlayerTab.UP_NEXT, theirs = true) } } },
            ) }
        } // Column
        } // DesktopScreenBackdrop
        // Over the full player, what its buttons (or a like) say.
        if (playerShown) (live?.message ?: statusMessage)?.let { StatusToast(it, Modifier.align(Alignment.BottomCenter)) }
        // desktop/finish-m9 (B46): Coach tour spotlight overlay.
        desktop.ui.tour.DesktopCoach.run?.let { activeRun ->
            desktop.ui.tour.DesktopCoachLayer(
                run = activeRun,
                state = desktop.ui.tour.DesktopTourState(
                    route = navigator.current,
                    fullPlayerOpen = fullPlayerOpen,
                    playing = playerState.playing,
                ),
                actions = desktop.ui.tour.DesktopCoachActions(
                    navigate = { navigator.navigate(it) },
                    setFullPlayerOpen = { fullPlayerTheirs = false; fullPlayerOpen = it },
                ),
            )
        }
        } } // SharedDrawing, Box
    }
    } // WatchTyping

    if (tourClosingOpen) {
        desktop.ui.tour.DesktopFirstStepsClosingDialog(
            onOpenGuide = {
                tourClosingOpen = false
                navigator.navigate(Route.Guide)
            },
            onDone = { tourClosingOpen = false },
        )
    }

    if (whatsNewOpen) {
        desktop.ui.tour.DesktopWhatsNewDialog(
            onDismiss = {
                whatsNewOpen = false
                tourStore?.markWhatsNewSeen()
            },
        )
    }

    // prism://recognize and prism://recognized: the Recognize dialog, listening or on its history.
    val recognizeParts = desktop.recognize.LocalRecognize.current
    externalRecognize?.let { listen ->
        if (recognizeParts != null) {
            desktop.recognize.RecognizeDialog(
                parts = recognizeParts,
                onSearch = { q ->
                    externalRecognize = null
                    navigator.navigate(Route.Search(q))
                },
                onDismiss = {
                    recognizeParts.recognizer.cancel()
                    externalRecognize = null
                },
                startListening = listen,
            )
        }
    }

    addToPlaylistSong?.let { song ->
        AddToPlaylistDialog(
            song = song,
            playlists = sidebarPlaylists,
            onSelectPlaylist = { playlist ->
                addToPlaylistSong = null
                scope.launch { handleResult(actions.addToPlaylist(playlist.id, song)) }
            },
            onNewPlaylist = {
                addToPlaylistSong = null
                newPlaylistFirstSong = song
                newPlaylistSongs = null
                newPlaylistOpen = true
            },
            onDismiss = { addToPlaylistSong = null },
        )
    }

    if (newPlaylistOpen) {
        val firstSong = newPlaylistFirstSong
        val manySongs = newPlaylistSongs
        PlaylistNameDialog(
            title = com.prism.music.tr(com.prism.music.R.string.new_playlist),
            confirmLabel = com.prism.music.tr(com.prism.music.R.string.create),
            subtitle = firstSong?.let { com.prism.music.tr(com.prism.music.R.string.d_playlist_adds_song, it.title) },
            onConfirm = { name ->
                newPlaylistOpen = false
                newPlaylistFirstSong = null
                newPlaylistSongs = null
                scope.launch {
                    if (manySongs != null && manySongs.size > 1) {
                        handleResult(actions.createPlaylistFrom(name, manySongs))
                    } else {
                        handleResult(actions.createPlaylist(name, firstSong))
                    }
                }
            },
            onDismiss = {
                newPlaylistOpen = false
                newPlaylistFirstSong = null
                newPlaylistSongs = null
            },
        )
    }

    renameTarget?.let { (playlistId, currentTitle) ->
        PlaylistNameDialog(
            title = com.prism.music.tr(com.prism.music.R.string.d_playlist_rename_title),
            confirmLabel = com.prism.music.tr(com.prism.music.R.string.save),
            initialName = currentTitle,
            onConfirm = { newTitle ->
                renameTarget = null
                scope.launch { handleResult(actions.renamePlaylist(playlistId, newTitle)) }
            },
            onDismiss = { renameTarget = null },
        )
    }

    deleteTarget?.let { (playlistId, currentTitle) ->
        DeletePlaylistDialog(
            playlistTitle = currentTitle,
            onConfirm = {
                deleteTarget = null
                scope.launch {
                    handleResult(actions.deletePlaylist(playlistId)) {
                        if (navigator.current is Route.PlaylistPage) {
                            if (!navigator.back()) navigator.navigate(Route.Library)
                        }
                    }
                }
            },
            onDismiss = { deleteTarget = null },
        )
    }

    if (ownLibrary != null) {
        tagTargets?.let { songs ->
            desktop.ui.library.TagPickerDialog(
                own = ownLibrary,
                songs = songs,
                title = songs.singleOrNull()?.title,
                onDismiss = { tagTargets = null },
            )
        }
        if (newSmartOpen) {
            desktop.ui.library.SmartEditorDialog(
                own = ownLibrary,
                listId = null,
                currentSongId = playerState.current?.id,
                onSaved = { id ->
                    newSmartOpen = false
                    navigator.navigate(Route.SmartPlaylist(id, ownLibrary.playlists.list(id)?.title.orEmpty()))
                },
                onDismiss = { newSmartOpen = false },
            )
        }
    }

    addSongsToPlaylist?.let { songs ->
        MultiAddToPlaylistDialog(
            songs = songs,
            playlists = sidebarPlaylists,
            onSelectPlaylist = { playlist ->
                val target = playlist
                addSongsToPlaylist = null
                scope.launch {
                    var result: LibraryActionResult? = null
                    for (song in songs) result = actions.addToPlaylist(target.id, song)
                    result?.let { handleResult(it) }
                }
            },
            onNewPlaylist = {
                addSongsToPlaylist = null
                newPlaylistFirstSong = songs.firstOrNull()
                newPlaylistSongs = songs
                newPlaylistOpen = true
            },
            onDismiss = { addSongsToPlaylist = null },
        )
    }

    moveToFolderTarget?.let { (playlistId, title) ->
        val foldersFlow = remember(ownLibrary) {
            ownLibrary?.playlists?.folders ?: kotlinx.coroutines.flow.flowOf(emptyList<com.prism.music.data.PlaylistFolder>())
        }
        val folders by foldersFlow.collectAsState(initial = emptyList<com.prism.music.data.PlaylistFolder>())
        desktop.ui.screens.MoveToFolderDialog(
            playlist = PlaylistItem(playlistId, title, "", null),
            folders = folders,
            onDismiss = { moveToFolderTarget = null },
            onMove = { id, folderId ->
                ownLibrary?.playlists?.moveToFolder(id, folderId)
                moveToFolderTarget = null
            },
            onCreateFolder = { name, id ->
                ownLibrary?.playlists?.createFolder(name, id)
                moveToFolderTarget = null
            },
        )
    }
    }
}

/** The queue's source for an album page (Keep shuffle on, Played songs, Albums as they are). */
internal fun albumSource(id: String, title: String = "") =
    desktop.player.QueueSource(desktop.player.QueueSource.Kind.ALBUM, id, title = title, originId = id)
internal fun playlistSource(id: String, title: String = "") =
    desktop.player.QueueSource(desktop.player.QueueSource.Kind.PLAYLIST, id, title = title, originId = id)
internal fun artistSource(id: String, title: String = "") =
    desktop.player.QueueSource(desktop.player.QueueSource.Kind.OTHER, id, title = title, originId = id)
/** Liked songs, History and the rest of Library (the phone's QueueKind.LIBRARY: Smart Shuffle can add to them). */
internal fun librarySource() = desktop.player.QueueSource(
    desktop.player.QueueSource.Kind.LIBRARY,
    title = com.prism.music.tr(com.prism.music.R.string.library),
)

/**
 * A song clicked in a list that isn't an album's or a playlist's page (Home, Search, Explore...), as the phone's
 * playTapped and playTappedSingle: one song on its own plays as a single (Autoplay follows it), more as [list].
 */
internal fun tapSource(songs: List<com.prism.music.data.model.Song>, list: desktop.player.QueueSource = desktop.player.QueueSource.NONE) =
    if (songs.size == 1) desktop.player.QueueSource(
        desktop.player.QueueSource.Kind.SINGLE, songs[0].id,
        title = com.prism.music.tr(com.prism.music.R.string.autoplay), seedId = songs[0].id,
    ) else list

/** One line for a moment at the foot of the page: what was done, or why it wasn't. */
@Composable
private fun StatusToast(text: String, modifier: Modifier) {
    val colors = PrismDesktopTheme.colors
    Surface(
        shape = PrismDesktopTheme.shapes.pill,
        color = colors.chipActiveBg,
        contentColor = colors.chipActiveText,
        shadowElevation = 6.dp,
        modifier = modifier.padding(bottom = 16.dp).testTag("library_status_message"),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
    }
}
