package desktop.app

import desktop.data.keepPlayingInTray
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.prism.music.data.db.LyricsDao
import com.prism.music.data.db.MemoryLyricsDao
import com.prism.music.data.MoodsCache
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.lyrics.LyricsRepository
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.prefs.ThemeMode
import desktop.data.YouTubeLibraryActions
import desktop.signin.followLikes
import desktop.signin.onAccountLeft
import desktop.data.YouTubeLibraryRemote
import desktop.data.YouTubeMusicSource
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.drop
import desktop.net.StreamHttp
import desktop.os.WindowsMedia
import desktop.signin.Account
import desktop.signin.SignInController
import desktop.signin.SignInStore
import desktop.signin.connect.PairingStore
import desktop.player.PlayerController
import desktop.ui.PrismDesktopShell
import desktop.ui.components.DesktopImageLoader
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.debug.FakePlayer
import desktop.ui.lyrics.RepositoryLyricsLoader
import desktop.ui.mini.MiniPlayerWindow
import desktop.ui.state.DesktopNavigator
import desktop.ui.state.Route
import desktop.ui.state.steadyState
import desktop.ui.state.YouTubeMusicSearchSource
import desktop.ui.theme.PrismDesktopTheme
import java.awt.AWTEvent
import java.awt.Frame
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.SwingUtilities
import kotlin.system.exitProcess
import kotlinx.coroutines.launch
import com.prism.music.data.stream.StreamResolver

/**
 * The player: Prism's own [StreamResolver] picks each song's stream and [DesktopPlayer] plays it. `-Dprism.fakePlayer`
 * runs the screens on the silent [FakePlayer] instead; `-Dprism.volume=0` starts the real one silent (checks, tests).
 */
internal fun createPlayerController(
    net: StreamHttp, settings: SettingsRepository, inner: InnerTube,
    ytm: YouTubeMusic? = null,
    loudness: desktop.player.LoudnessStore = desktop.player.LoudnessStore(null),
    heard: com.prism.music.playback.SessionHeard? = null,
    corrections: desktop.data.HeadphoneCorrections? = null,
    eqPresets: com.prism.music.data.prefs.EqPresetStore? = null,
    podcasts: desktop.podcasts.DesktopPodcasts? = null,
    // desktop/sound: where the song scan keeps what it finds (the prefs folder and the song_traits table).
    dataDir: File? = null,
    database: desktop.data.DesktopDatabase? = null,
    /** desktop/sing: while Sing is on, songs play in its key. */
    sing: desktop.sing.DesktopSing? = null,
    // desktop/offline: downloaded songs (and later your own files) play from this computer before the stream.
    offline: desktop.offline.Offline? = null,
): PlayerController {
    if (System.getProperty("prism.fakePlayer") != null) return FakePlayer.withDemoQueue()
    val resolver = StreamResolver(android.content.Context(), net.http, settings, inner).also { net.resolver = it }
    val volume = System.getProperty("prism.volume")?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
    // Volume leveling's stand-in figure until a song is measured: YouTube's loudnessDb (the phone's loadExtras).
    val youtubeLoudness: (com.prism.music.data.model.Song) -> Float? = { song ->
        ytm?.let { y -> kotlinx.coroutines.runBlocking { y.playerExtras(song.id, resolver.signatureTimestamp()).loudnessDb?.toFloat() } }
    }
    // YouTube's figure for the form actually heard (picked version/video/local file), filed under the form id.
    val youtubeLoudnessForForm: (String, com.prism.music.data.model.Song) -> Float? = { form, _ ->
        ytm?.let { y -> kotlinx.coroutines.runBlocking { y.playerExtras(form, resolver.signatureTimestamp()).loudnessDb?.toFloat() } }
    }
    // desktop/picture (B43): live stations open their HLS playlist through FFmpeg; everything else as before (and your
    // own files stand in for streams first: desktop/offline).
    val songOpener = desktop.player.StreamTrackOpener(resolver, net.streamHttp).let { offline?.opener(it) ?: it }
    val baseOpener = desktop.player.LiveTrackOpener(
        songOpener,
        resolver::liveManifest, { desktop.player.LiveHls.soundUrl(net.http, it) },
    )
    // Wave 5 (#93, #408): a song that won't play here falls back to its music video's sound; the routing opener wraps
    // the whole chain so episodes/RSS/live/offline wrappers all see the video id while the queue keeps the song.
    val soundFromMap: () -> Map<String, String> = { offline?.soundFrom?.playbackMap() ?: emptyMap() }
    val finalOpener = desktop.player.SoundFromOpener(podcasts?.opener(baseOpener) ?: baseOpener, soundFromMap)
    val videoSoundFor: (com.prism.music.data.model.Song) -> desktop.player.SoundVideo? = { song ->
        val y = ytm
        if (y == null || song.id.isBlank() || !desktop.player.SoundFromRules.eligible(song)) null else {
            val videoId = runCatching {
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(8_000) { y.findMusicVideo(song) }
                }
            }.getOrNull()?.takeIf { it.isNotBlank() && it != song.id }
            val sec = videoId?.let { v -> runCatching { resolver.durationSec(v, video = true) }.getOrDefault(0L) } ?: 0L
            if (videoId != null && desktop.player.SoundFromRules.fits(song.durationSec.toLong(), sec)) {
                desktop.player.SoundVideo(videoId, sec)
            } else null
        }
    }
    // desktop/sound (B19): the song scan, for Crossfade, Automix and DJ mode; it waits while the player is busy. It reads
    // songs only (a live station has no end to read to).
    var scanFor: desktop.player.DesktopPlayer? = null
    val scanner = dataDir?.let { dir ->
        desktop.player.SongScanner.create(
            dir, database, { s -> finalOpener.open(s, 0, -1) }, { scanFor?.busy == true },
            formOf = { id -> scanFor?.formIdOf(id) ?: id },
            onDevice = { song, form ->
                form.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX) || offline?.playFile(song) != null
            },
        )
    }
    return desktop.player.DesktopPlayer(
        finalOpener,
        output = desktop.player.defaultAudioOutput(),
        initialVolume = volume,
        watch = true,
        // The equalizer as set, or the preset picked for the sound device playing now (read off the player's thread).
        prefs = {
            desktop.player.PlayerPrefs.of(settings.current).let {
                it.copy(
                    eq = desktop.data.EqPresetsOnDesktop.effective(it.eq, corrections?.outputNow(), eqPresets),
                    episodeSpeed = podcasts?.speed?.value ?: 1f,
                )
            }.let { desktop.sing.SingSetup.withSing(it, sing) }
        },
        loudness = loudness, youtubeLoudness = youtubeLoudness, youtubeLoudnessForForm = youtubeLoudnessForForm, heard = heard,
        pickedOf = { id -> com.prism.music.data.SongVersions.shared?.of(id) },
        fileMatchedOf = { song -> offline?.matchedFileId(song) },
        songOf = { id ->
            if (id.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX)) null
            else runCatching { database?.read { db -> db.songs().get(id)?.toSong() } }.getOrNull()
                ?: offline?.songsHere()?.firstOrNull { it.id == id }
        },
        songForVideo = { v -> ytm?.let { y -> kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(8_000) { y.songForVideo(v) } } } },
        correction = { corrections?.activeNow()?.let { it.profile to it.strength } ?: (null to 1f) },
        resumeAt = podcasts?.let { it::resumeAt } ?: { 0L },
        scans = scanner, transitions = database?.let { desktop.player.TransitionBook.forDatabase(it) },
        // desktop/sound: no crossfade while singing along (each song whole, as on the phone).
        singing = { sing?.onNow == true },
        // desktop/offline: a Wi-Fi drop is waited out, as on the phone.
        network = offline?.playerNetwork(),
        // Wave 5 (#93/#408): sound-from fallback map + hook, video lookup, episode speed back to DesktopPodcasts.
        soundFrom = soundFromMap,
        onSoundFrom = { songId, videoId -> offline?.soundFrom?.setPlayback(songId, videoId) },
        videoSoundFor = videoSoundFor,
        onEpisodeSpeedChanged = { v -> podcasts?.setSpeed(v) },
        outputDevice = { runCatching { desktop.os.OutputDeviceName.read() }.getOrNull() },
    ).also { p ->
        desktop.player.VisualizerFeed.attach(p.engine)
        scanFor = p
        // A song's scan came in: DJ mode may put it in order now.
        scanner?.onScanned = { _, _ -> p.scanLanded() }
        // A sound-from link recorded elsewhere (or a version pick clearing one) rebuilds the player's form index.
        offline?.soundFrom?.changed = { p.refreshSoundFrom() }
    }
}

/** The sign-in: loaded from disk at start; after a fresh one, what the phone fills in after its own sign-in. */
internal fun createSignIn(
    settings: SettingsRepository, inner: InnerTube, ytm: YouTubeMusic,
    restoredAccounts: Map<String, String>? = null,
): SignInController {
    val store = SignInStore(settings).apply { load() }
    // A restored backup's Accounts: its sign-in (sealed like any other), or none when it was made signed out.
    restoredAccounts?.let { desktop.data.backup.restoreSignIn(store, it) }
    return SignInController(store, PairingStore(), fillIn = { s ->
        s.fillIn(
            sessionInfo = { cookie -> inner.sessionInfo(cookie) },
            accountInfo = { ytm.accountInfo()?.let { Account(it.name, it.email.orEmpty(), it.avatar.orEmpty()) } },
        )
    })
}

/**
 * First run gets the phone's new-install defaults and the desktop's own ([DesktopDefaults]); once onboarded is stored,
 * nothing is overwritten. [markOnboarded] false keeps a fresh install's onboarding open (Main's first-run gate decides
 * when it is due), while still normalizing the desktop-only defaults such as the volume control.
 */
internal fun applyFirstRunDefaults(settings: SettingsRepository, markOnboarded: Boolean = true) {
    if (!settings.current.onboarded && markOnboarded) settings.setOnboarded(true)
    kotlinx.coroutines.runBlocking { desktop.app.DesktopDefaults.normalizeVolumeControl(settings) }
}

/** What closing the main window does: quit the app, or keep playing in the tray. */
internal enum class WindowCloseAction { QUIT, HIDE_TO_TRAY }

/**
 * Decides what closing the main window does from the real `stop_on_swipe_away` setting (`AppSettings.stopOnSwipeAway`).
 * On the desktop, close-to-tray is off by default (`stopOnSwipeAway == false` -> [WindowCloseAction.QUIT]); turning on
 * "Keep playing in the tray" sets it to `true` -> [WindowCloseAction.HIDE_TO_TRAY].
 */
internal fun windowCloseAction(keepPlayingInTray: Boolean): WindowCloseAction =
    if (keepPlayingInTray) WindowCloseAction.HIDE_TO_TRAY else WindowCloseAction.QUIT

fun main(args: Array<String>) {
    // Before any window: RivaTuner's frame counter in Prism's process made its memory grow without end (OverlayHooks).
    val hooksOut = Beside("prism-hooks") { desktop.os.OverlayHooks.keepOut() }
    val dataDir = SingleInstance.defaultDataDir()
    // Wave 5: the language picked in set-up/Settings must be in place before any string (tr) is read.
    runCatching { desktop.data.DesktopLanguage.applyAtStart(dataDir) }
    // An error nothing catches is written to <data>\crashes first thing (Backup & about → Diagnostics shows the last),
    // and the diagnostics log (off until its switch is on) is kept in <data>\diagnostics.
    val crashLog = desktop.diagnostics.CrashLog(File(dataDir, "crashes"), BuildInfo.VERSION).also { it.install() }
    com.prism.music.playback.AudioDiagnostics.init(File(dataDir, "diagnostics"))
    // :core's words and logs (desktop.core): set before anything resolves a stream or reads a label.
    desktop.core.DesktopCore.install()
    // Windows' proxy for every connection (#867), before the first client is built.
    desktop.net.WindowsProxy.install()
    var bringToFront: (() -> Unit)? = null
    // desktop/finish-m9 (B49): launch arguments and single-instance handoff arguments.
    val incomingArgs = LaunchInbox()
    val initialArgs = args.toList()
    val startMinimized = initialArgs.any { it.equals(WindowsRegistration.MINIMIZED_ARG, ignoreCase = true) }
    val launchArgs = initialArgs.filterNot { it.equals(WindowsRegistration.MINIMIZED_ARG, ignoreCase = true) }
    // Wave 5: tray/Jump List/hotkeys/screensaver/--ambient commands (both this launch and a second Prism's handoff).
    val shellCommands = kotlinx.coroutines.channels.Channel<ShellLaunch>(16)
    val initialShellLaunch = LaunchLinks.parseShell(initialArgs)

    val instance = SingleInstance.acquire(
        dataDir = dataDir,
        args = launchArgs,
        onActivate = { SwingUtilities.invokeLater { bringToFront?.invoke() } },
        onArgs = { handedOff ->
            incomingArgs.offer(handedOff)
            LaunchLinks.parseShell(handedOff)?.let { shellCommands.trySend(it) }
        },
    )
    if (instance is SingleInstance.AcquireResult.Secondary) {
        return
    }
    if (launchArgs.isNotEmpty()) {
        incomingArgs.offer(launchArgs)
    }
    initialShellLaunch?.let { shellCommands.trySend(it) }
    val primaryHandle = instance as SingleInstance.AcquireResult.Primary
    // Wave 5 / Choice 9: Prism's own AppUserModelID before any window (installed app only; no-op in dev/tests).
    runCatching { desktop.os.ShellIdentity.apply() }
    // The start archive (StartArchive): marks this start until its window shows, so one that never does is started without it.
    val startArchive = StartArchive.here(dataDir)?.also { it.begin() }
    // prism:// links and "Open with" for music files, from the installed app only (never takes over a file type).
    WindowsRegistration.registerIfInstalled()
    // A restore picked last time (Settings → Backup & about) goes in place first, before anything opens its files.
    val restored = desktop.data.backup.PendingRestore.apply(dataDir)
    // Read Offline mode synchronously before any HTTP client, database, or background worker is constructed.
    desktop.data.DesktopSettings.initOfflineMode(dataDir)
    // Wave 5: whether this install existed before this start decides the first-run set-up vs the old welcome screen.
    val settingsExisted = runCatching { desktop.data.DesktopSettings.file(dataDir).isFile }.getOrDefault(false)
    // Beside the database, what the first page waits for next: the HTTP clients, the settings and Prism's words (1.9.1, PC1).
    val netBeside = Beside("prism-net") { StreamHttp() }
    val settingsBeside = Beside("prism-settings") {
        desktop.data.DesktopSettings.open().also { s ->
            // The desktop's own volume default is normalized on every start/restore; onboarding is decided below once
            // the first-run policy knows whether this install is new (so a fresh install is not marked onboarded here).
            runCatching { kotlinx.coroutines.runBlocking { desktop.app.DesktopDefaults.normalizeVolumeControl(s) } }
        }
    }
    Beside("prism-words") { com.prism.music.tr(com.prism.music.R.string.app_name) }
    // The database (`<data>\prism.db`): opened once here, closed at exit. Without it (a file from a newer
    // Prism, a broken file) Prism still plays, keeping nothing.
    val opened = runCatching { desktop.data.DesktopDatabase.open() }
        .onFailure { System.err.println("database not opened: ${it.message}") }
    val database = opened.getOrNull()
    // Said on screen too (desktop.ui.signin.StartupNotice): Prism plays, but keeps nothing until the library opens.
    val startupNotice = opened.exceptionOrNull()?.let { e ->
        if (e is desktop.data.DatabaseTooNewException) desktop.data.backup.BringLibraryStrings.TOO_NEW
        else desktop.data.backup.BringLibraryStrings.UNREADABLE
    } ?: (restored as? desktop.data.backup.PendingRestore.Result.Failed)?.let { desktop.ui.settings.pages.BackupWords.RESTORE_UNDONE }
    // Quitting in order (desktop.app.AppShutdown): player, history, database, then the lock.
    val shutdown = AppShutdown(database, primaryHandle).apply { runAtJvmExit() }

    // Asked for first thing in main; done before there can be a window.
    hooksOut.get()
    try {
        // Not exitProcessOnExit: that would end the process before the history and the database are closed below.
        application(exitProcessOnExit = false) {
            val net = remember { netBeside.get() }
            val settingsRepo = remember { settingsBeside.get() }
            // Wave 5 first-run gate: due only for a fresh install (or a set-up left half way); an install that existed
            // before starts on the welcome screen unless already onboarded/signed in. A fresh install is NOT marked
            // onboarded here: Setup/Welcome/Pick artists' finish does that (and writes the new-install defaults then).
            val firstRunRoute = remember(settingsRepo) {
                val s = settingsRepo.current
                val returning = s.onboarded || s.isLoggedIn
                val setUpDue = desktop.app.DesktopFirstRun.due(returning, s.behavior.setupStep, neverOpened = !settingsExisted, updated = false)
                if (setUpDue) {
                    val initial = desktop.app.DesktopFirstRun.initialSetupStep(setUpDue, s.onboarded, s.behavior.setupStep)
                    if (s.behavior.setupStep <= 0 && !s.onboarded) {
                        runCatching { kotlinx.coroutines.runBlocking { settingsRepo.keepSetupStep(initial) } }
                    }
                }
                val root = desktop.ui.chrome.startRoute(s)
                when (desktop.app.DesktopFirstRun.start(s, setUpDue, "root")) {
                    desktop.app.DesktopFirstRun.SETUP_ROUTE -> Route.Setup
                    desktop.app.DesktopFirstRun.WELCOME_ROUTE -> Route.Welcome
                    else -> root
                }
            }
            val inner = remember { InnerTube(net.http, { settingsRepo.current }) }
            // "Songs instead of videos everywhere": an album's tracks listed as videos are its songs (the phone's AppContainer).
            val ytm = remember { YouTubeMusic(inner, songsEverywhere = { settingsRepo.current.let { it.radioSongsOnly && it.songsEverywhere } }) }
            val moodsCache = remember(dataDir) { MoodsCache(dataDir) }
            val musicSource = remember(ytm, moodsCache) { YouTubeMusicSource(ytm, moodsCache) }
            // The kept sign-in (sealed for this Windows user) goes into the settings before anything asks YouTube.
            val signIn = remember { createSignIn(settingsRepo, inner, ytm, (restored as? desktop.data.backup.PendingRestore.Result.Done)?.accounts).also { c -> shutdown.signIn.set(AutoCloseable { c.close() }) } }
            // Home and Library follow the account: a sign-in or sign-out drops the feed kept for this session.
            val signedInAccount by signIn.account.collectAsState()
            LaunchedEffect(signedInAccount) { musicSource.clearHomeCache() }
            // Prism's background work for this run (likes, mixes, radio, library import, updates), off the UI thread.
            val appScope = remember {
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
                    .also { shutdown.background.set(AppShutdown.stopScope(it)) }
            }
            // A returning, signed-in install not yet marked onboarded gets the new-install defaults (off the UI thread;
            // the desktop volume default is already normalized when settings are opened/restored).
            LaunchedEffect(settingsRepo) {
                val s = settingsRepo.current
                if (s.isLoggedIn && !s.onboarded) {
                    withContext(Dispatchers.IO) { runCatching { applyFirstRunDefaults(settingsRepo) } }
                }
            }
            // The downloads are made further down (they read the likes): a like reaches them once they're there.
            val likeDownloads = remember { java.util.concurrent.atomic.AtomicReference<desktop.offline.DesktopDownloads?>() }
            val offlineRef = remember { java.util.concurrent.atomic.AtomicReference<desktop.offline.Offline?>() }
            // Sync with the phone (desktop.sync), made further down once its stores are: plays reach it once it's there.
            val sync = remember { java.util.concurrent.atomic.AtomicReference<desktop.sync.DesktopSync?>() }
            // Wave 5: one shared preferences context and the shared stores built on it (dislikes, exclusions, artist
            // prefs, song metadata, SoundProof). One instance each keeps live flows and UI consistent with ForYou/radio.
            val prefsContext = remember(dataDir) { android.content.FilePrefsContext.shared(File(dataDir, "prefs")) }
            val dislikes = remember(dataDir) { desktop.data.Dislikes(prefsContext) }
            val exclusions = remember(dataDir) { com.prism.music.data.foryou.Exclusions(prefsContext) }
            val artistPrefs = remember(dataDir) { desktop.data.ArtistPrefs(dataDir) }
            val songMetadata = remember(prefsContext) { com.prism.music.data.SongMetadata(prefsContext) }
            val videoListSongs = remember(prefsContext) { com.prism.music.data.VideoListSongs(prefsContext) }
            val soundProof = remember(dataDir, net) {
                desktop.soundproof.SoundProofRepository(
                    net.http, dataDir,
                    settings = { settingsRepo.current.soundProof },
                    online = { !com.prism.music.data.OfflineMode.active && (offlineRef.get()?.network?.isOnline() ?: true) },
                )
            }
            // Desktops hotkeys: the action handler is filled in later once the window/player actions exist.
            val hotkeysHandler = remember { java.util.concurrent.atomic.AtomicReference<(desktop.os.HotkeyAction) -> Unit>({}) }
            val hotkeys = remember {
                desktop.os.GlobalHotkeys(onHotkey = { action ->
                    SwingUtilities.invokeLater { runCatching { hotkeysHandler.get()(action) } }
                })
            }
            // Windows taskbar progress: one model fed by downloads/scans/analysis/imports/backups; window set by Main's window.
            val taskbarModel = remember { desktop.os.TaskbarProgressModel() }
            val taskbarWindow = remember { java.util.concurrent.atomic.AtomicReference<java.awt.Window?>(null) }
            val updateTaskbar: (String, desktop.os.TaskbarState, Long, Long) -> Unit = remember(settingsRepo, taskbarModel) {
                { id, state, value, total ->
                    if (settingsRepo.prefsNow.value[desktop.ui.settings.pages.DesktopShellSettings.taskbarProgress] != false) {
                        taskbarModel.update(id, state, value, total)
                        val win = taskbarWindow.get()
                        if (win != null) SwingUtilities.invokeLater {
                            desktop.os.TaskbarProgress.update(win, taskbarModel.snapshot())
                        }
                    }
                }
            }
            val libraryActions = remember(ytm, database, signIn, dislikes) {
                YouTubeLibraryActions(
                    remote = YouTubeLibraryRemote(ytm),
                    database = database,
                    isSignedIn = { signIn.account.value != null },
                    scope = appScope,
                    downloadLikes = { settingsRepo.current.downloadLikes },
                    download = { song -> likeDownloads.get()?.download(song) },
                    // Before the account's likes come in: home sync stops carrying likes (signed in, they're the account's).
                    likesOff = { desktop.sync.DesktopSync.likesOff(dataDir, sync.get()) },
                    onPlaylistAdded = { id, song -> offlineRef.get()?.addedToPlaylist(id, listOf(song)) },
                    dislikes = dislikes,
                    // "Not for me" pulls a Smart Downloads pick out, never a download the listener asked for.
                    removeSmartDownload = { song ->
                        offlineRef.get()?.downloads?.let { d ->
                            if (song.id in d.smartIds()) runCatching { d.removeQuietly(listOf(song.id)) }
                        }
                    },
                ).also { signIn.followLikes(it) }
            }
            // Notifications, background jobs, Last.fm and the Discord status (desktop.services); likes also reach Last.fm.
            val services = remember { desktop.services.DesktopServices.create(dataDir, net.http, appScope, { settingsRepo.current }) }
            DisposableEffect(services) {
                services.notifier.dispatch = { SwingUtilities.invokeLater(it) }
                onDispose { services.close() }
            }
            // SoundProof: warm the cached statuses/dump at start and sync the dump once a day while enabled (24h job,
            // Offline mode skips it too). Switching it on in Settings also triggers an immediate sync when empty.
            remember(services, soundProof) {
                services.jobs.every("soundproof", 24 * 60 * 60_000L) {
                    if (settingsRepo.current.soundProof.enabled) {
                        runCatching { soundProof.syncDump(forceFull = false) }
                    }
                    Unit
                }
                Unit
            }
            LaunchedEffect(soundProof) {
                appScope.launch(Dispatchers.IO) { runCatching { soundProof.warm() } }
                settingsRepo.flow.map { it.soundProof.enabled }.distinctUntilChanged().collect { on ->
                    if (on) appScope.launch(Dispatchers.IO) {
                        runCatching { soundProof.warm() }
                        val st = soundProof.syncState.value
                        if (st.artistCount == 0 && !st.syncing) runCatching { soundProof.syncDump(forceFull = true) }
                    }
                }
            }
            DisposableEffect(hotkeys) { onDispose { runCatching { hotkeys.close() } } }
            val likeActions = remember(libraryActions, services) { desktop.services.LikeObservingActions(libraryActions, services::liked) }
            val likedIds by libraryActions.likedIds.collectAsState()
            val searchSource = remember { YouTubeMusicSearchSource(ytm) }
            // The lyrics cache lives in the database; without one (a newer file, a broken disk) it is kept in memory.
            val lyricsDao: LyricsDao = remember { database?.lyrics ?: MemoryLyricsDao() }
            // The lyric tools (B32, B33): your own synced lyrics (kept in <data>\user_lyrics, read first as on the phone),
            // LRCLIB's publishing, and the covers on share cards.
            val lyricTools = remember { desktop.lyrics.LyricTools.create(net.http, dataDir).also { t -> com.prism.music.ui.player.LyricShare.cover = t.cover } }
            val lyricsRepo = remember { LyricsRepository(net.http, lyricsDao, ytm, { settingsRepo.current }).also { it.userLyrics = lyricTools.userLyrics } }
            val lyricsLoader = remember { RepositoryLyricsLoader(lyricsRepo) }
            // The phone's lyrics and backgrounds, shared (desktop.ui.shared): its lyric services and translation, on this connection.
            val translator = remember { com.prism.music.data.lyrics.LyricsTranslator(net.http, File(dataDir, "translations")) }
            val vocabStore = remember(database) {
                database?.let { desktop.anki.VocabBookmarksStore(it) } ?: desktop.anki.MemoryVocabBookmarksStore()
            }
            val sharedParts = remember {
                desktop.ui.shared.SharedParts(
                    lyrics = { lyricsRepo },
                    translator = { translator },
                    lyricTools = lyricTools,
                    vocabBookmarks = { vocabStore },
                )
            }
            // Wave 5 L3: batch "Save lyrics into your music files" (Local files / matched lossless), used by Local files & Settings.
            val localLyricsToFiles = remember(lyricsRepo, translator) {
                desktop.offline.LyricsToFiles.create(
                    repo = lyricsRepo,
                    settings = { settingsRepo.current },
                    online = { offlineRef.get()?.network?.isOnline() ?: !com.prism.music.data.OfflineMode.active },
                    translator = translator,
                )
            }
            // Wave 5 Search lyric hits and saved-lyrics mode: DesktopLyricsSearchService over the database DAO.
            val lyricsSearch = remember(database, lyricsRepo, ytm) {
                val dao = object : desktop.search.LyricsSearchDao {
                    override suspend fun containing(word: String, limit: Int): List<desktop.search.LyricsText> =
                        runCatching {
                            database?.read { db -> db.lyricsSearch().containing(word, limit) }
                        }.getOrNull().orEmpty()
                            .map { desktop.search.LyricsText(it.songId, it.content) }
                    override suspend fun savedAfter(after: Long, limit: Int): List<desktop.search.LyricsRow> =
                        runCatching {
                            database?.read { db -> db.lyricsSearch().savedAfter(after, limit) }
                        }.getOrNull().orEmpty()
                            .map { desktop.search.LyricsRow(it.row, it.songId, it.source, it.content, it.fetchedAt) }
                }
                desktop.search.DesktopLyricsSearchService(
                    http = net.http,
                    ytm = ytm,
                    dao = dao,
                    lines = { stored -> lyricsRepo.textLines(stored) },
                    songsByIdLookup = { ids ->
                        runCatching { database?.read { db -> db.songs().getAll(ids).map { it.toSong() } } }.getOrNull().orEmpty()
                    },
                    online = { offlineRef.get()?.network?.isOnline() ?: !com.prism.music.data.OfflineMode.active },
                    scope = appScope,
                )
            }
            val imageLoader = remember { DesktopImageLoader(net.http, cacheDir = File(dataDir, "cache/covers")) }
            // SongScanner scans ahead for Normalize: same canonical loudness prefs as the player/flight/UI test.
            val loudnessPrefs = remember(dataDir) { prefsContext }
            val loudness = remember {
                desktop.player.LoudnessStore(
                    { name -> loudnessPrefs.getSharedPreferences(name, 0) },
                    legacyFile = File(dataDir, "loudness.properties"),
                )
            }
            val heard = remember { com.prism.music.playback.SessionHeard() }
            // Headphone correction (AutoEq), kept for each sound device Windows plays to.
            val corrections = remember {
                desktop.data.HeadphoneCorrections(File(dataDir, "headphone_eq.json"), net.http, File(dataDir, "cache"), desktop.os.OutputDeviceName::read)
            }
            // Your own equalizer presets, and one per sound device (the phone's "eq_presets").
            val eqPresets = remember { com.prism.music.data.prefs.EqPresetStore(android.content.FilePrefsContext(File(dataDir, "prefs"))) }
            // Podcasts (YouTube + RSS, episode progress and speed) and Smart playlists / tags on the desktop database.
            val podcasts = remember(dataDir, ytm) { desktop.podcasts.DesktopPodcasts(dataDir, desktop.podcasts.YouTubePodcasts(ytm)) }
            // Genre lookups, kept in the database: one for everything here that asks.
            val meta = remember(database) { database?.let { com.prism.music.data.meta.MetaRepository(net.http, desktop.foryou.CurrentMetaDao(it)) } }
            val ownLibrary = remember(dataDir, database) {
                desktop.library.OwnLibrary(dataDir, database, genres = { songs -> meta?.cachedGenres(songs) ?: emptyMap() })
            }
            // Wave 5: the Prism Account (who the listener is in Prism, kept on this computer) with its "Bring over"
            // hook: copies the signed-in YouTube Music library into Prism's own playlists/albums.
            val prismAccountRef = remember { java.util.concurrent.atomic.AtomicReference<desktop.data.PrismAccount?>(null) }
            val playlistMirrorRef = remember { java.util.concurrent.atomic.AtomicReference<com.prism.music.data.PrismPlaylistMirror?>(null) }
            val prismAccount = remember(dataDir, ownLibrary, ytm) {
                desktop.data.PrismAccount(
                    dataDir,
                    bringOverHook = { progress ->
                        bringYouTubeLibraryOver(
                            ytm = ytm,
                            own = ownLibrary,
                            account = prismAccountRef.get(),
                            settings = settingsRepo,
                            mirrorIds = { playlistMirrorRef.get()?.engine?.mirrorIds().orEmpty() },
                            progress = progress,
                            artistPrefs = artistPrefs,
                        )
                    },
                ).also { prismAccountRef.set(it) }
            }
            // Sync 1b: Prism's playlists kept in the YouTube account (the phone's class; off as Prism comes).
            val playlistMirror = remember(ownLibrary, ytm) {
                com.prism.music.data.PrismPlaylistMirror(
                    File(dataDir, "library"), ownLibrary.playlists, com.prism.music.data.mirror.YouTubeMirrorAccount(ytm), settingsRepo, appScope,
                    leaveOut = { id ->
                        id in (prismAccountRef.get()?.profile?.value?.brought?.values.orEmpty())
                    },
                ).also { playlistMirrorRef.set(it); it.start() }
            }
            // desktop/finish-m9 (B42): Blend taste codes and saved Blends.
            val blends = remember(dataDir, database, signIn, exclusions, prismAccount) {
                desktop.blend.DesktopBlends.create(
                    database = database,
                    prefs = android.content.FilePrefs(File(File(dataDir, "prefs"), "${desktop.blend.DesktopBlends.PREFS}.json")),
                    defaultDisplayName = {
                        prismAccount.profile.value?.name?.takeIf { it.isNotBlank() } ?: signIn.account.value?.name.orEmpty()
                    },
                    exclusions = exclusions,
                    cachedGenres = { songs -> meta?.cachedGenres(songs) ?: emptyMap() },
                    genreFor = { song -> meta?.genreFor(song) },
                )
            }
            // desktop/finish-m9 (B46): First steps / What's new store.
            val tourStore = remember(dataDir) {
                desktop.ui.tour.DesktopTourStore(
                    android.content.FilePrefs(File(File(dataDir, "prefs"), "${desktop.ui.tour.DesktopTourStore.PREFS}.json")),
                )
            }
            var whatsNewRequests by remember { mutableStateOf(0) }
            // desktop/sing (B44): Sing, made before the player (its key rides on the player's pitch).
            val enhanceParts = remember {
                desktop.enhance.EnhanceParts.create(dataDir, net.http).also { desktop.enhance.EnhanceParts.shared = it }
            }
            val enhanceOffload = remember(enhanceParts) { desktop.sync.EnhanceOffloadServer(enhanceParts.engine) }
            // Phone → PC playback streaming: the phone's finished sound plays on this computer's default output.
            val playbackStream = remember { desktop.sync.PlaybackStreamServer() }
            // The old Bridge's Bluetooth mode: a paired phone can stream over Bluetooth Classic RFCOMM too.
            val bluetoothStream = remember(playbackStream) { desktop.sync.BluetoothAudioServer(playbackStream) }
            DisposableEffect(playbackStream, bluetoothStream) {
                shutdown.background.set(AutoCloseable { bluetoothStream.close(); playbackStream.close() })
                onDispose { bluetoothStream.close() }
            }
            val singPlayer = remember { java.util.concurrent.atomic.AtomicReference<PlayerController?>() }
            val singParts = remember {
                desktop.sing.SingSetup.sing(dataDir, net.http, net.streamHttp, { net.resolver }, { settingsRepo.current }, { singPlayer.get()?.state?.value?.current?.id }, gpu = enhanceParts.separator)
            }
            // desktop/picture (B29, B30): Canvas and its loops, made before Offline so saved animated covers with
            // downloads (DesktopCanvasStore) are attached before a download can finish.
            val canvas = remember {
                desktop.canvas.DesktopCanvas(net.http, File(dataDir, "canvas"), { settingsRepo.current.effective() }, appScope).also { c ->
                    if (database != null) c.clips = desktop.canvas.DesktopClips(net.http, net.streamHttp, inner, ytm, database, File(dataDir, "canvas"), { settingsRepo.current.effective() })
                }
            }
            val canvasStore = remember(dataDir, canvas) {
                desktop.canvas.DesktopCanvasStore(
                    dataDir, net.http, canvas.repo, canvas.clips, { settingsRepo.current }, appScope,
                    mayFetch = { (offlineRef.get()?.network?.isOnline() ?: true) && !com.prism.music.data.OfflineMode.active },
                ).also { store -> store.attach(canvas) }
            }
            // Filled once the analysis store is made below; the storage clear hook reaches it through this reference.
            val analysisStoreRef = remember { java.util.concurrent.atomic.AtomicReference<desktop.scan.analysis.AnalysisStore?>() }
            // desktop/offline: downloads, their covers and lyrics, kept playlists and the online check (B22-B24).
            val offline = remember {
                desktop.offline.Offline.create(
                    dataDir, net.streamHttp, net.http, { net.resolver }, database, { lyricsRepo }, appScope, settingsRepo,
                    readPlaylist = { id -> var all = true; ytm.playlistAll(id) { all = false }.songs to all },
                    radio = { song -> ytm.next(song.id, "RDAMVM${song.id}").songs },
                    likedIds = { libraryActions.likedIds.value },
                    disliked = { id -> id in dislikes.dislikedIds.value },
                    soundProofBlocked = { song ->
                        soundProof.blocks(song, com.prism.music.data.soundproof.SoundProofSurface.SMART_DOWNLOADS)
                    },
                    onOfflineOn = { podcasts.cancelInternetCalls() },
                    ownLibrary = ownLibrary,
                    canvasStore = canvasStore,
                    youTubeMusic = ytm,
                    // "Songs, not videos: Everywhere" resolves a video download to its song; a failed song download can
                    // come down as its music video's sound when the video runs about as long (#408).
                    songForVideo = { v ->
                        kotlinx.coroutines.withTimeoutOrNull(8_000) { ytm.songForVideo(v) }
                    },
                    videoSoundFor = { song, error ->
                        if (!desktop.offline.DownloadFallback.mayTry(song, error, false)) null else {
                            val videoId = runCatching {
                                kotlinx.coroutines.withTimeoutOrNull(8_000) { ytm.findMusicVideo(song) }
                            }.getOrNull()?.takeIf { it.isNotBlank() && it != song.id }
                            val sec = videoId?.let { v ->
                                runCatching { net.resolver?.durationSec(v, video = true) ?: 0L }.getOrDefault(0L)
                            } ?: 0L
                            if (videoId != null && desktop.offline.DownloadFallback.sameLength(song.durationSec.toLong(), sec)) videoId else null
                        }
                    },
                    onDownloaded = { song ->
                        // Download-time YouTube loudness for the form that will play (the phone's Downloads.kt).
                        val form = com.prism.music.data.SongVersions.shared?.of(song.id) ?: song.id
                        if (!form.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX) &&
                            !loudness.hasYoutube(form) && loudness.measured(form) == null
                        ) {
                            appScope.launch(Dispatchers.IO) {
                                val db = runCatching {
                                    ytm.playerExtras(form, net.resolver?.signatureTimestamp()).loudnessDb?.toFloat()
                                }.getOrNull() ?: return@launch
                                if (db.isFinite()) loudness.putYouTube(form, db)
                            }
                        }
                    },
                ).also { o ->
                    offlineRef.set(o)
                    o.likedSongs = { database?.read { db -> db.songs().liked() }?.map { it.toSong() }.orEmpty() }
                    likeDownloads.set(o.downloads)
                    // Saved while playing leaves disliked songs out; a video row resolved to its song updates the list cache.
                    o.dislikedIds = { dislikes.dislikedIds.value }
                    o.downloads.onVideoSong = { video, song ->
                        runCatching { videoListSongs.put(video.id, song) }
                        Unit
                    }
                    // Skipped Local files folders: rescan when the list changes (Local files render filters immediately).
                    // The library and pages kept for offline are the account's: they go with it, as on the phone.
                    signIn.onAccountLeft { appScope.launch(kotlinx.coroutines.Dispatchers.IO) { o.pages.clear() } }
                    // Storage resources: clear hooks that also let go of Sing/Enhance/Analysis state before removing files
                    // (called from the Settings clear coroutine after the 5 s confirm; no long suspend waited on UI).
                    o.clearStems = {
                        runCatching { singParts.sing.clearStore() }
                        runCatching { enhancementClearStems(enhanceParts, dataDir) }
                    }
                    o.clearModels = {
                        runCatching { analysisStoreRef.get()?.closeTagger() }
                        runCatching { singParts.sing.setOn(false) }
                        runCatching { singParts.model.delete() }
                        runCatching { enhanceParts.engine.close() }
                        runCatching { clearDataFolders(dataDir, listOf("models", "enhance-models", "enhance/models", "dictionaries", "dict")) }
                        appScope.launch(Dispatchers.IO) {
                            runCatching { enhanceParts.setup.remove(enhanceParts.engine) }
                            Unit
                        }
                    }
                    o.clearImageCache = {
                        runCatching { imageLoader.trim() }
                        runCatching { clearDataFolders(dataDir, listOf("cache/covers")) }
                    }
                }
            }
            DisposableEffect(offline) { openFilesTarget = offline; onDispose { openFilesTarget = null; offline.close() } }
            // Local files skip-folder changes rescan the local library so Offline consumers see the new set.
            LaunchedEffect(offline, settingsRepo) {
                settingsRepo.flow.map { it.behavior.localSkipFolders }.distinctUntilChanged().drop(1).collect {
                    runCatching { offline.rescanLocal() }
                }
            }
            // Offline mode (B24): Home, Library and pages from kept copies and downloads when there's no network.
            val browseSource = remember(musicSource, offline) {
                offline.musicSource(musicSource, signedIn = { signIn.account.value != null }) { database?.read { db -> db.songs().liked() }?.map { it.toSong() }.orEmpty() }
            }
            val player = remember { createPlayerController(net, settingsRepo, inner, ytm, loudness, heard, corrections, eqPresets, podcasts, dataDir, database, offline = offline, sing = singParts.sing).also { shutdown.player.set(it as? AutoCloseable) } }

            // Play on a PC: the desktop's volume slider is the PC's own volume for the phone's stream too, and a phone
            // starting to play here takes over (the local player pauses, its queue kept) as the old bridge did.
            LaunchedEffect(playbackStream, player) {
                playbackStream.masterVolume = { player.state.value.volume }
                playbackStream.playing.collect { p ->
                    if (p != null && p.state == com.prism.music.sync.link.PcStreamWire.STATE_PLAYING && player.state.value.playing) {
                        player.pause()
                    }
                }
            }
            // The recording actually heard for a song (pick, matched local file, soundFrom): one resolver shared by the
            // scans, the analysis walk/job and the background scanner.
            val formIdOf: (String) -> String = { id -> (player as? desktop.player.DesktopPlayer)?.formIdOf(id) ?: id }
            val playingOrBuffering = remember(player) {
                player.state.map { it.playing || it.buffering }.distinctUntilChanged()
            }
            val playsAtOneLevel: () -> Boolean = {
                val s = settingsRepo.current
                s.normalize || s.sound.normalizeAlbums
            }

            // desktop/analysis: sound analysis store, tagger, "Analyse now" walk and the daily job.
            val analysisModel = remember(database) {
                if (database != null) desktop.scan.analysis.YamnetAnalysisTagger(dataDir, net.http)
                else desktop.scan.analysis.NoTaggerModel
            }
            val analysisDao = remember(database) { database?.let { desktop.scan.analysis.DesktopAnalysisDao(it) } }
            val analysisStore = remember(analysisDao) {
                analysisDao?.let { dao ->
                    desktop.scan.analysis.AnalysisStore(
                        dao, analysisModel, { settingsRepo.current.behavior.analysis }, appScope,
                        normalizeTarget = {
                            if (settingsRepo.current.normalize || settingsRepo.current.sound.normalizeAlbums)
                                settingsRepo.current.sound.normalizeTarget.toFloat()
                            else null
                        },
                    )
                }
            }
            LaunchedEffect(analysisStore) { analysisStoreRef.set(analysisStore) }
            val analyzerScanner = remember(player) {
                (player as? desktop.player.DesktopPlayer)?.songScans as? desktop.player.SongScanner
            }
            LaunchedEffect(analysisStore, analyzerScanner) {
                analyzerScanner?.analyzer = analysisStore
                analysisStore?.let { s -> withContext(Dispatchers.IO) { runCatching { s.load() } } }
            }
            DisposableEffect(analysisStore) { onDispose { analysisStore?.closeTagger() } }
            val analysisCheckpoints = remember(dataDir) {
                com.prism.music.data.scan.ScanCheckpointStore(File(dataDir, com.prism.music.data.scan.ScanCheckpointStore.DIR))
            }
            val analysisService = remember(analysisStore, analyzerScanner, database) {
                if (analysisStore == null || analyzerScanner == null) null else {
                    desktop.scan.analysis.AnalysisScanService(
                        scope = appScope,
                        store = analysisStore,
                        measure = { form, songId, sourceSongId, network, analyse ->
                            val song = withContext(Dispatchers.IO) {
                                database?.read { db -> db.songs().get(songId)?.toSong() }
                            } ?: com.prism.music.data.model.Song(id = songId, title = songId)
                            analyzerScanner.measure(
                                form, song, sourceSongId = sourceSongId ?: songId,
                                network = network, analyse = analyse, peak = true,
                            )
                        },
                        formOf = formIdOf,
                        playsAtOneLevel = playsAtOneLevel,
                        normalizationReady = { form -> analyzerScanner.normalizationReady(form) },
                        width = { 2 },
                        online = { !com.prism.music.data.OfflineMode.active && runCatching { offline.network.isOnline() }.getOrDefault(true) },
                        skipped = { analyzerScanner.skipped(it) },
                        skip = { ids -> ids.forEach { analyzerScanner.skip(it) } },
                        unskipAll = { analyzerScanner.unskipAll() },
                        forgetFailed = { ids -> analyzerScanner.forgetFailed(ids) },
                        checkpoints = analysisCheckpoints,
                        playing = playingOrBuffering,
                        reviewCountFlow = database?.live { it.analysis().reviewCount() } ?: kotlinx.coroutines.flow.flowOf(0),
                    )
                }
            }
            val analysisScopes = remember(database, offline) {
                desktop.scan.analysis.AnalysisScopes(
                    library = {
                        withContext(Dispatchers.IO) {
                            database?.read { db ->
                                (db.songs().liked().map { it.id } + db.plays().mostPlayedIds(0, 5_000)).distinct()
                            }.orEmpty()
                        }
                    },
                    downloaded = { withContext(Dispatchers.IO) { offline.downloads.completedSongs().map { it.id } } },
                    local = { withContext(Dispatchers.IO) { offline.local?.tracks?.value?.map { it.song.id }.orEmpty() } },
                    liked = { withContext(Dispatchers.IO) { database?.read { db -> db.songs().liked().map { it.id } }.orEmpty() } },
                    ensureLocal = { withContext(Dispatchers.IO) { offline.local?.scan() } },
                )
            }
            val analysisController = remember(analysisStore, analysisService, analysisModel, analysisScopes) {
                if (analysisStore == null || analysisService == null) null else {
                    desktop.scan.analysis.AnalysisController(
                        store = analysisStore, service = analysisService, tagger = analysisModel, scopes = analysisScopes,
                        titleOf = { id -> withContext(Dispatchers.IO) { database?.read { db -> db.songs().get(id)?.title } } ?: id },
                    )
                }
            }
            val analysisJob = remember(analysisStore, analysisService, offline) {
                if (analysisStore != null && analysisService != null) {
                    desktop.scan.analysis.AnalysisJob(
                        service = analysisService, analysis = analysisStore, settings = { settingsRepo.current },
                        candidateIds = {
                            desktop.scan.analysis.AnalysisJob.candidates(
                                database = database,
                                downloadedIds = { offline.downloads.completedSongs().map { it.id } },
                                localIds = { offline.local?.tracks?.value?.map { it.song.id }.orEmpty() },
                                availableOffline = { offline.downloads.hasFile(it) },
                                ensureLocal = { withContext(Dispatchers.IO) { offline.local?.scan() } },
                            )
                        },
                        formOf = formIdOf,
                        playsAtOneLevel = playsAtOneLevel,
                        normalizationReady = { form -> analyzerScanner?.normalizationReady(form) == true },
                        skipped = { analyzerScanner?.skipped(it) == true },
                        playing = { player.state.value.playing || player.state.value.buffering },
                        offline = { com.prism.music.data.OfflineMode.active },
                    ).also { it.register(services.jobs) }
                } else null
            }
            val connectRef = remember { java.util.concurrent.atomic.AtomicReference<desktop.connect.DesktopConnect?>(null) }
            // I433: keep the queue across restarts (paused at start; not a Listen Together host's or a party by link's songs, or a live station).
            val queueStore = remember(player) {
                desktop.player.QueueStore(
                    File(dataDir, desktop.player.QueueStore.FILE_NAME),
                    isGuest = { connectRef.get()?.together?.holdsQueue == true },
                ).also { shutdown.queue.set(it) }
            }
            LaunchedEffect(player, queueStore) {
                if (player is desktop.player.DesktopPlayer && player.state.value.queue.isEmpty()) {
                    val saved = withContext(Dispatchers.IO) { queueStore.load() }
                    // (A run started at a set volume, silent for the checks, stays at it.)
                    val volume = System.getProperty("prism.volume")?.toFloatOrNull()?.coerceIn(0f, 1f)
                    if (saved != null && player.state.value.queue.isEmpty()) player.restore(saved.copy(volume = volume ?: saved.volume))
                }
                queueStore.watch(player, this)
                // The party by link Prism was at when it was closed, once the queue above is really there (it is kept from then on).
                withContext(Dispatchers.IO) {
                    runCatching { (player as? desktop.player.DesktopPlayer)?.callOnPlayer {} }
                    connectRef.get()?.together?.resumeParty()
                }
            }
            LaunchedEffect(player, offline) { offline.watch(player, this) }
            // desktop/sing (B44, B45): Sing on the player's decks, and song recognition by the search box (the microphone
            // is opened only when the listener asks; fingerprints kept offline are looked up a little after start).
            DisposableEffect(player) {
                singPlayer.set(player)
                val attached = desktop.sing.SingSetup.attach(singParts, player, settingsRepo.flow, appScope)
                onDispose { attached.close() }
            }
            val recognize = remember(player) {
                desktop.sing.SingSetup.recognize(
                    net.http, ytm, { database?.recognitions }, player, appScope,
                    // Wave 5: a fingerprint kept offline that matched later posts a Windows notification.
                    onPendingFound = { row ->
                        desktop.services.notifyRecognition(services.notifier, row.title.orEmpty(), row.artist.orEmpty(), row.videoId)
                    },
                ) { desktop.services.DesktopServices.browse(it) }
            }
            LaunchedEffect(recognize) { kotlinx.coroutines.delay(10_000); runCatching { recognize.recognizer.lookUpPending() } }
            LaunchedEffect(player, podcasts) {
                val tracker = desktop.podcasts.EpisodeTracker(podcasts.progress)
                try {
                    withContext(Dispatchers.IO) {
                        player.state.collect { tracker.onState(it) }
                    }
                } finally {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { tracker.flush() }
                }
            }
            // desktop/picture (B28): music videos, a picture on the player's clock (the sound stays the player's).
            val musicVideos = remember {
                desktop.video.MusicVideos(
                    ytm, { net.resolver }, net.streamHttp, net.http, File(dataDir, "video"), appScope, { settingsRepo.current },
                    videoSyncFile = File(File(dataDir, "prefs"), "video_sync.json"),
                )
            }
            // Saved offline videos: a saved video plays from its file with no network, and video downloads use ytm.
            remember(offline, musicVideos) { musicVideos.offline = offline.videoDownloads; Unit }
            LaunchedEffect(player, musicVideos) { musicVideos.followPlayer(player) }
            LaunchedEffect(player, services) { services.start(player, { settingsRepo.current }, settingsRepo.flow, appScope) }
            // Plays kept the phone's way (desktop.data.PlayHistory), from the player's state.
            LaunchedEffect(player) {
                if (database != null) desktop.data.PlayHistory(
                    database, { settingsRepo.current.behavior },
                    onPlay = { e, song -> sync.get()?.recordPlay(e, song) },
                    excluded = { song, source -> exclusions.outOfTaste(song, source.originId) },
                )
                    .also { shutdown.history.set(it); it.watch(player, this) }
            }
            // Made for you and radio (desktop.foryou): mixes from this computer's plays, radio when the queue ends.
            val forYou = remember(player) {
                database?.let {
                    desktop.foryou.ForYouService.create(
                        it, ytm, net.http, { settingsRepo.current }, player, appScope,
                        dataDir = dataDir,
                        heard = heard, loudness = loudness, network = offline.network,
                        dislikes = dislikes, soundProof = soundProof, exclusions = exclusions,
                    )
                }
            }
            // Home & library's own music: plays, likes, the songs' genres (the phone's lookups, kept in the database) and
            // artist pages' Wikipedia bios (kept in <data>\bios; asked for only while that switch is on).
            val listening = remember {
                database?.let { db ->
                    desktop.data.DatabaseListening(
                        db,
                        meta!!,
                        com.prism.music.data.ArtistBios(File(dataDir, "bios"), com.prism.music.data.WikipediaBios(net.http, "Prism (https://github.com/Yigder/Prism)")::find),
                    )
                } ?: desktop.data.ListeningData.None
            }
            // Wave 5 Release Radar (DB-backed, phone parity): starred/played/followed/library artists, Deezer dates,
            // notifications for starred artists' new releases, and the weekly radar mix.
            val releaseRadar = remember(database, dataDir, forYou, services, artistPrefs, exclusions, dislikes, offline, listening) {
                desktop.foryou.ReleaseRadar(
                    database = database,
                    dataDir = dataDir,
                    forYou = forYou?.forYou,
                    http = net.http,
                    artistPage = { id -> runCatching { musicSource.artist(id) }.getOrNull() },
                    album = { id -> runCatching { musicSource.album(id) }.getOrNull() },
                    notify = { title, text, link ->
                        services.notifier.notify(desktop.services.NoticeKind.NEW_RELEASES, title, text, link)
                    },
                    starred = {
                        artistPrefs.favorites.value.map { desktop.foryou.ReleaseRadar.FavoriteRef(it.id, it.name) }
                    },
                    played = {
                        desktop.data.playCounts(listening.plays(System.currentTimeMillis() - 90L * 86_400_000L))
                            .mapNotNull { (song, _) ->
                                song.artists.firstOrNull { !it.id.isNullOrBlank() }?.let {
                                    desktop.foryou.ReleaseRadar.FavoriteRef(it.id!!, it.name)
                                }
                            }.distinctBy { it.id }
                    },
                    followed = {
                        if (!settingsRepo.current.isLoggedIn || com.prism.music.data.OfflineMode.active || !offline.network.isOnline()) {
                            emptyList()
                        } else {
                            runCatching {
                                ytm.librarySubscriptions().map { desktop.foryou.ReleaseRadar.FavoriteRef(it.id, it.title) }
                            }.getOrDefault(emptyList())
                        }
                    },
                    library = {
                        runCatching {
                            musicSource.library().artists.map { desktop.foryou.ReleaseRadar.FavoriteRef(it.id, it.title) }
                        }.getOrDefault(emptyList())
                    },
                    excluded = { ref -> exclusions.isArtistExcluded(ref.id, ref.name) },
                    disliked = { id -> id in dislikes.dislikedIds.value },
                    longMixes = { settingsRepo.current.behavior.longMixes },
                    online = { !com.prism.music.data.OfflineMode.active && offline.network.isOnline() },
                )
            }
            remember(services, releaseRadar) {
                services.jobs.every("release_radar", 3 * 86_400_000L) {
                    releaseRadar.refresh(minHours = 12, stopWhenDataSaving = true)
                    Unit
                }
                Unit
            }
            LaunchedEffect(releaseRadar) {
                appScope.launch(Dispatchers.IO) { runCatching { releaseRadar.reload() } }
            }
            // Bring your history (Settings → Accounts & sharing): Spotify's data download and Google Takeout on this
            // computer's database, matched in the background; songs still waiting are matched from the start.
            val searchSongs: suspend (String) -> List<com.prism.music.data.model.Song> = { q ->
                ytm.search(q, com.prism.music.data.innertube.SearchFilter.SONGS).items
                    .filterIsInstance<com.prism.music.data.model.SongItem>().map { it.song }
            }
            val imports = remember {
                database?.let { db ->
                    desktop.data.imports.DesktopImports(
                        db, android.content.FilePrefs(File(dataDir, "prefs/${desktop.data.imports.DesktopImports.PREFS}.json")),
                        search = searchSongs,
                        scope = appScope,
                        // Last.fm's scrobbles, through the account connected in Accounts & sharing.
                        lastFm = services.lastFm?.let { lf ->
                            desktop.data.imports.DesktopImports.LastFmAccount({ lf.client.user.value }) { page, per, from -> lf.client.recentTracksPage(page, per, from) }
                        },
                        // desktop/spotify-web: a Spotify download's Liked Songs and playlists, into Library as they're matched.
                        library = desktop.data.imports.DownloadLibrary(
                            db, File(dataDir, "imports/library.json"), desktop.spotify.SpotifyShelf(File(dataDir, "imports/spotify-library.json")),
                        ) { com.prism.music.tr(com.prism.music.R.string.spot_session_likes) },
                    ).also { it.startMatching() }
                }
            }
            // Wave 5: daily "time for a fresh download?" reminders for Spotify/Takeout history imports.
            remember(services, imports) {
                val imp = imports
                if (imp != null) {
                    services.jobs.daily("import_reminders") {
                        imp.remindDue { r ->
                            services.notifier.notify(desktop.services.NoticeKind.IMPORT_REMINDERS, r.title, r.text, r.link)
                        }
                    }
                }
                Unit
            }
            // Backup & about → Diagnostics: the log follows its switch; the self-test asks the player's own pieces.
            val diagnosticsHeader = remember {
                { desktop.diagnostics.DiagnosticsActions.about(settingsRepo.current, BuildInfo.VERSION, desktop.os.OutputDeviceName.read()) }
            }
            LaunchedEffect(settingsRepo) {
                settingsRepo.flow.map { it.audioDiagnostics }.distinctUntilChanged().collect { on ->
                    withContext(Dispatchers.IO) { com.prism.music.playback.AudioDiagnostics.setEnabled(on, diagnosticsHeader) }
                }
            }
            val diagnostics = remember(player) {
                desktop.diagnostics.DiagnosticsActions(
                    crashes = crashLog, folder = File(dataDir, "diagnostics"), header = diagnosticsHeader,
                    probe = {
                        desktop.diagnostics.DesktopProbe(
                            settings = { settingsRepo.current }, inner = inner, resolver = { net.resolver }, http = net.http,
                            streamHttp = net.streamHttp, lyricsRepo = { lyricsRepo },
                            output = {
                                com.prism.music.data.SelfTestChecks.Output(desktop.os.OutputDeviceName.read() ?: "?", player.state.value.volume <= 0f)
                            },
                        )
                    },
                )
            }
            // Song extras (milestone 4, B12): own covers and artist photos, versions, credits, details, own best parts.
            // Made before Replay so the story's own sound can start each slide at the listener's best part/chorus.
            val songExtras = remember(player) {
                val plays = database?.let { desktop.replay.DatabaseReplay(it) }
                desktop.data.extras.SongExtrasSetup.create(dataDir, ytm, player, net.resolver) { id -> plays?.playsOf(id, System.currentTimeMillis()) ?: 0 }
            }
            // A picked/cleared version changes the recording heard: drop any SoundFrom playback fallback for that song.
            LaunchedEffect(songExtras, offline) {
                var prev = songExtras.versions.picks.value
                songExtras.versions.picks.collect { next ->
                    for ((id, pick) in next) {
                        if (prev[id]?.id != pick.id) offline.soundFrom.removePlayback(id)
                    }
                    for (id in prev.keys - next.keys) offline.soundFrom.removePlayback(id)
                    prev = next
                }
            }
            // Replay (desktop.replay): what it counts, kept Rewinds, milestones, and Replay's notices, shown as Windows
            // notifications under their own switches (desktop.services.replayNotices).
            val replay = remember(player) {
                database?.let { db ->
                    val storyOpener = net.resolver?.let { r ->
                        desktop.player.StreamTrackOpener(r, net.streamHttp).let { offline.opener(it) }
                    }
                    val storyAudio = storyOpener?.let { opener ->
                        desktop.replay.ui.DesktopStoryAudioFactory(
                            opener = opener,
                            output = { desktop.player.defaultAudioOutput() },
                            bestStart = { song ->
                                desktop.replay.ui.storyBestPartStart(song, songExtras.bestParts) { s -> lyricsRepo.savedOnly(s)?.lines }
                            },
                            isMainPlaying = { player.state.value.playing },
                            pauseMainPlayer = { player.pause() },
                            resumeMainPlayer = { player.play() },
                        )
                    }
                    desktop.replay.ReplaySetup.create(
                        db, dataDir, { settingsRepo.current }, { lyricsRepo }, { songs -> meta!!.cachedGenres(songs) },
                        play = { songs, i, shuffle -> player.playQueue(if (shuffle) songs.shuffled() else songs, i) },
                        notices = desktop.services.replayNotices(services.notifier), scope = appScope,
                        // "Count history from": imported plays Replay counts too (Bring your history's switches).
                        counted = { imports?.counted?.value.orEmpty() },
                        storyAudio = storyAudio,
                    )
                } ?: desktop.replay.Replay.None
            }
            // desktop/devices (F3, B35-B40): Prism Connect beyond the sign-in: the web remote, casting to speakers and TVs,
            // moving music to and from other Prisms. Off until switched on; only on the home network card.
            val connect = remember(player) {
                net.resolver?.let { r ->
                    desktop.connect.DesktopConnect.create(
                        player, settingsRepo, signIn.pairings, dataDir, net.http, desktop.player.StreamTrackOpener(r, net.streamHttp),
                        ytm, { lyricsRepo }, appScope, output = { corrections.outputNow()?.let { it.key to it.name } }, partyClock = net.networkTime::now,
                        playback = playbackStream,
                    )
                }
            }.also { connectRef.set(it); it?.together?.saveOwn = { own -> queueStore.saveNow(own) } }
            DisposableEffect(connect) { onDispose { connect?.close() } }
            // Wave 5: a pairing code another device is waiting for also posts a Windows notification.
            LaunchedEffect(connect, services) {
                val handoff = connect?.handoff ?: return@LaunchedEffect
                handoff.shownCode.collect { shown ->
                    if (shown != null) {
                        desktop.services.notifyPairingCode(services.notifier, shown.code, shown.from)
                    }
                }
            }
            // Wave 5 feed (Explore): songs from ForYou/radio/own playlists, clip audio on the player's own opener.
            val feedSongs = remember(database, forYou, ownLibrary, browseSource, settingsRepo, dislikes, exclusions, offline) {
                desktop.feed.FeedServiceFactory.songs(
                    database = database,
                    forYou = forYou,
                    radio = { song -> withContext(Dispatchers.IO) { ytm.next(song.id, "RDAMVM${song.id}").songs } },
                    recFeedback = forYou?.forYou?.recFeedback,
                    exclusions = exclusions,
                    likedIds = { libraryActions.likedIds.value },
                    dislikedIds = { dislikes.dislikedIds.value },
                    musicSource = browseSource,
                    ownPlaylists = { ownLibrary.lists.value.filter { it.smart == null }.map { it.songs } },
                    extraHeard = {
                        offline.downloads.completedSongs() + offline.local?.tracks?.value.orEmpty().map { it.song }
                    },
                    explicit = { settingsRepo.current.behavior.explicitContent },
                )
            }
            val feedAudio = remember(player) {
                val p = player as? desktop.player.DesktopPlayer
                if (p == null) desktop.feed.FeedAudio.None else desktop.feed.FeedServiceFactory.audio(
                    opener = p.trackOpener,
                    volume = { player.state.value.volume },
                )
            }
            val feedFactory = remember(feedSongs, feedAudio, songExtras, lyricsRepo, offline) {
                desktop.ui.state.ShellFeedFactory { callbacks ->
                    desktop.feed.DesktopFeed(
                        songs = feedSongs,
                        audio = feedAudio,
                        scope = appScope,
                        callbacks = desktop.feed.DesktopFeed.Callbacks(
                            onLike = callbacks.onLike,
                            onDislike = callbacks.onDislike,
                            onPlayWhole = callbacks.onPlayWhole,
                            onPauseMain = callbacks.onPauseMain,
                        ),
                        bestPart = { null },
                        ownBestParts = songExtras.bestParts,
                        chorus = desktop.feed.FeedServiceFactory.chorusFrom { song ->
                            lyricsRepo.best(song, fetch = offline.network.isOnline() && !com.prism.music.data.OfflineMode.active)
                        },
                        dataSaving = { false },
                        online = { offline.network.isOnline() && !com.prism.music.data.OfflineMode.active },
                    )
                }
            }
            // "More from this artist/album" and related playlists for the player menu (Main supplies the YouTube side).
            val moreFrom = remember(ytm, offline) {
                desktop.ui.player.DesktopMoreFrom.create(
                    ytm = ytm,
                    device = {
                        (offline.downloads.completedSongs() + offline.local?.tracks?.value.orEmpty().map { it.song }).distinctBy { it.id }
                    },
                    isOnline = { offline.network.isOnline() && !com.prism.music.data.OfflineMode.active },
                )
            }
            val relatedPlaylists: suspend (com.prism.music.data.model.Song) -> List<com.prism.music.data.model.PlaylistItem> = { song ->
                runCatching { ytm.relatedPlaylists(song) }.getOrDefault(emptyList())
            }
            // Extra player menu hooks: video download (offline videos), lyrics on videos and word mining toggles;
            // tags are added by the shell when ownLibrary is present.
            val playerHooks = desktop.ui.player.PlayerMenuHooks(
                videoDownload = {
                    val song = player.state.value.current
                    if (song != null) offline.downloadVideo(song)
                },
                lyricsOnVideos = { settingsRepo.setLyricsOnVideos(!settingsRepo.current.lyrics.onVideos) },
                vocabMining = { settingsRepo.setLyricsVocabMining(!settingsRepo.current.lyricsVocabMining) },
                lyricsIntoFile = {
                    val song = player.state.value.current
                    if (song != null) {
                        val file = if (song.isLocal) {
                            offline.lyricsFileOf(song)
                        } else {
                            offline.downloads.downloads.value[song.id]?.takeIf { it.lossless }?.ownFile?.let(::File)
                                ?: offline.syncedFileOf(song)
                                ?: offline.lyricsFileOf(song)
                        }
                        if (file != null && file.isFile && desktop.offline.FileLyrics.canWrite(file)) {
                            offline.saveLyricsIntoFile(song, file)
                        }
                    }
                },
            )
            // Duplicate songs (dedup): the separate prism_dedup.db, LocalLibrary + DesktopDownloads files, likes/playlists,
            // SongVersions picks; refreshes on folder/download changes and drives the manual scan walk.
            // Bringing a phone's library replaces prism_dedup.db, so the manager is closed before the import and a fresh
            // one opened after it (dedupGeneration counts those imports).
            val dedupRef = remember { java.util.concurrent.atomic.AtomicReference<desktop.scan.dedup.DedupManager?>() }
            val dedupEpoch = remember { MutableStateFlow(0) }
            val dedupGeneration by dedupEpoch.collectAsState()
            val dedup = remember(dataDir, offline, player, songExtras, database, settingsRepo, dedupGeneration) {
                desktop.scan.dedup.DedupManager(
                    dataDir = dataDir,
                    settings = settingsRepo,
                    scope = appScope,
                    sources = desktop.scan.dedup.DesktopDedupSources(
                        database = database,
                        local = offline.local,
                        downloads = offline.downloads,
                        queueSongs = { player.state.value.queue },
                        likedSongs = { database?.read { db -> db.songs().liked() }?.map { it.toSong() }.orEmpty() },
                        playlistSongs = { ownLibrary.lists.value.flatMap { it.songs } },
                        pickIds = { songExtras.versions.picks.value.mapValues { it.value.id } },
                        play = { songs -> player.playQueue(songs, 0) },
                        // Wave 5 dedup auto-swap: when the playing version becomes hidden, swap to the representative.
                        playing = player.state.map { it.current }.distinctUntilChanged(),
                        swapCurrent = { song -> player.swapCurrentWith(song); true },
                    ),
                ).also { dedupRef.set(it) }
            }
            DisposableEffect(dedup) {
                shutdown.background.set(AutoCloseable {
                    runCatching { desktop.app.AppShutdown.stopScope(appScope).close() }
                    runCatching { hotkeys.close() }
                    runCatching { desktop.os.TaskbarProgress.close() }
                    runCatching { dedup.close() }
                })
                onDispose { dedup.close() }
            }
            // The page Prism opens on: first-run set-up/welcome when due, else the chosen start page.
            val navigator = remember { DesktopNavigator(firstRunRoute) }
            // A phone backup's library brought into this computer's database (the account page).
            // Home's holiday mixes (made from YouTube Music signed out) and New from your artists, kept in the data folder.
            val homeExtras = remember(ytm, musicSource, services, artistPrefs, releaseRadar) {
                desktop.foryou.HomeExtras(
                    holidays = desktop.foryou.HolidayMixesStore(File(dataDir, "seasonal"), appScope, { mix, week ->
                        com.prism.music.data.seasonal.HolidayMixMaker(com.prism.music.data.seasonal.YouTubeHolidaySources(ytm)).build(mix, week)
                    }),
                    newReleases = desktop.foryou.NewReleases(
                        File(dataDir, "release_radar.json"),
                        musicSource::artist,
                        // Home's "New from your artists" now prefers ReleaseRadar; this legacy store stays as fallback
                        // and silent (ReleaseRadar is the single NEW_RELEASES notification producer).
                        favorites = { artistPrefs.favorites.value.mapTo(HashSet()) { it.id } },
                    ),
                    scope = appScope,
                    radar = releaseRadar,
                )
            }
            val libraryImporter = remember {
                database?.let {
                    desktop.data.backup.LibraryImporter(
                        it, appScope,
                        io = AroundImportDispatcher(
                            Dispatchers.IO,
                            before = {
                                // Let go of prism_dedup.db before the phone's library (and its dedup database) is put
                                // in its place: Windows won't move a file that is still open.
                                dedupRef.getAndSet(null)?.let { d ->
                                    runCatching { d.checkpoint() }
                                    runCatching { d.close() }
                                }
                            },
                            after = { dedupEpoch.value = dedupEpoch.value + 1 },
                        ),
                    )
                }
            }
            // Backing up and restoring (Settings → Backup & about): the phone's format both ways; a restore goes in place
            // at the next start (desktop.data.backup.PendingRestore), so Prism quits (and starts again) after one is staged.
            val phoneTransfer = remember(dataDir) { desktop.data.backup.PhoneUsbTransfer(dataDir) }
            val backups = remember(updateTaskbar) {
                val writer = desktop.data.backup.DesktopBackup(dataDir, database, settingsRepo, versionName = BuildInfo.VERSION)
                fun work(block: () -> Unit) {
                    updateTaskbar("backup", desktop.os.TaskbarState.INDETERMINATE, 0L, 0L)
                    try { block() } finally { updateTaskbar("backup", desktop.os.TaskbarState.NONE, 0L, 0L) }
                }
                desktop.ui.settings.pages.BackupActions(
                    export = { f, parts -> work { writer.export(f, parts) } },
                    estimate = writer::estimate,
                    partsOf = { f -> var out: Set<desktop.data.backup.BackupPart> = emptySet(); work { out = desktop.data.backup.BackupRestore.partsOf(f) }; out },
                    stage = { f -> work { desktop.data.backup.BackupRestore.stage(f, dataDir) } },
                    restart = { Relaunch.ask(); exitApplication() },
                    canRelaunch = Relaunch.canRelaunch,
                    isEncrypted = desktop.data.backup.BackupRestore::isEncrypted,
                    partsOfPassword = { f, p ->
                        var out: Set<desktop.data.backup.BackupPart> = emptySet()
                        work { out = desktop.data.backup.BackupRestore.partsOf(f, p) }
                        out
                    },
                    stagePassword = { f, p ->
                        work { desktop.data.backup.BackupRestore.stage(f, dataDir, p) }
                    },
                    transferFromPhone = { onProgress ->
                        try {
                            phoneTransfer.sync { p ->
                                val total = maxOf(p.bytesTotal, p.bytesDone)
                                updateTaskbar("backup", desktop.os.TaskbarState.NORMAL, p.bytesDone, total)
                                onProgress(p)
                            }
                        } finally {
                            updateTaskbar("backup", desktop.os.TaskbarState.NONE, 0L, 0L)
                        }
                    },
                )
            }
            // Spotify with the listener's own developer app (B6): sealed tokens in accounts\spotify_auth.bin (DPAPI),
            // playlists mirrored on a shelf, daily refresh via BackgroundJobs, and matched songs placed as imports finish.
            val spotify = remember(services, imports) {
                database?.let { db ->
                    val store = com.prism.music.data.spotify.SpotifyStore(
                        auth = desktop.services.SealedPrefs(
                            File(File(dataDir, "accounts"), "${com.prism.music.data.spotify.SpotifyStore.AUTH_PREFS}.bin"),
                            desktop.signin.Dpapi(com.prism.music.data.spotify.SpotifyStore.AUTH_PREFS),
                        ),
                        prefs = android.content.FilePrefs(File(File(dataDir, "prefs"), "${com.prism.music.data.spotify.SpotifyStore.PREFS}.json")),
                        box = desktop.spotify.DesktopSpotify.PlainBox,
                    )
                    desktop.spotify.DesktopSpotify(
                        store = store,
                        http = net.http,
                        dir = File(dataDir, "spotify"),
                        database = { db.db },
                        importer = imports?.importer ?: com.prism.music.data.imports.HistoryImporter(db),
                        search = searchSongs,
                        scope = appScope,
                        openBrowser = desktop.services.DesktopServices::browse,
                        startMatching = { imports?.startMatching() },
                        // desktop/spotify-web (B7): "Sign in to Spotify" through Edge or Chrome, its cookies sealed (DPAPI).
                        web = desktop.spotify.SpotifyWebSession(
                            desktop.spotify.SpotifyCookieJar(
                                File(File(dataDir, "accounts"), desktop.spotify.SpotifyCookieJar.FILE), desktop.signin.Dpapi("spotify_web"),
                            ),
                            // Profiles a crash left are deleted before its first start (EdgeBrowser.open), never while one is open.
                            desktop.web.EdgeBrowser(File(dataDir, "web")),
                            net.http,
                        ),
                        downloads = imports?.library?.shelf,
                    ).also { s ->
                        services.jobs.every(desktop.spotify.DesktopSpotify.JOB_NAME, desktop.spotify.DesktopSpotify.JOB_EVERY_MS) { s.runScheduled() }
                        imports?.let { imp -> s.watchMatches(imp.statuses) }
                    }
                }
            }
            DisposableEffect(spotify) { onDispose { spotify?.cancelConnect() } }
            // desktop/picture (B31): Spotify's canvas through the connection's finder, first while "Spotify's canvas first"
            // (Canvas's sheet, the phone's canvas_spotify_first) is on and the web-player session is signed in. The
            // connection's own switch follows Canvas's (off forgets what it found).
            LaunchedEffect(spotify, canvas) {
                val s = spotify ?: return@LaunchedEffect
                val finder = s.canvas ?: return@LaunchedEffect
                canvas.connectSpotify(finder) { desktop.canvas.SpotifyCanvasSession.on.value }
                launch {
                    s.connection.collect { c ->
                        desktop.canvas.SpotifyCanvasSession.on.value = s.bySession && c is desktop.spotify.DesktopSpotify.Connection.Connected
                    }
                }
                settingsRepo.flow.map { it.behavior.canvas.spotifyFirst }.distinctUntilChanged().collect { on ->
                    if (s.options.value.canvas != on) s.setCanvas(on)
                    canvas.refresh()
                }
            }
            // Uploads (B9): the listener's own songs on YouTube Music, kept between starts in uploads.json.
            val uploads = remember(ytm, signIn) {
                desktop.data.DesktopUploads(
                    remote = desktop.data.YouTubeUploads(ytm),
                    prefs = android.content.FilePrefs(File(File(dataDir, "prefs"), "${desktop.data.DesktopUploads.PREFS}.json")),
                    keptFile = File(dataDir, "uploads.json"),
                    account = { settingsRepo.current.takeIf { it.isLoggedIn }?.let { "${it.authUser}|${it.dataSyncId}" } },
                    onFirstFound = {
                        val cur = settingsRepo.current.library.tiles
                        if (com.prism.music.data.prefs.LibraryTile.UPLOADS !in cur) {
                            settingsRepo.setLibraryTiles(cur + com.prism.music.data.prefs.LibraryTile.UPLOADS)
                        }
                    },
                ).also { u ->
                    signIn.onAccountChange { previous, now ->
                        when (desktop.signin.AccountChange.of(previous, now)) {
                            desktop.signin.AccountChange.SIGNED_OUT, desktop.signin.AccountChange.SWITCHED -> u.forget()
                            desktop.signin.AccountChange.SIGNED_IN, desktop.signin.AccountChange.NONE -> Unit
                        }
                    }
                }
            }
            // GitHub's latest release, checked at start and once a day (never in checks: -Dprism.updates=false).
            val updates = remember {
                if (System.getProperty("prism.updates") == "false") null
                else DesktopUpdates(DesktopUpdates.GitHub(net.http), appScope).also { it.start() }
            }

            // Prism's settings, live: the theme follows them (the theme menu, a Look code, later the settings pages).
            val appSettings by settingsRepo.flow.collectAsState()
            val rawPrefs by settingsRepo.prefsNow.collectAsState()
            // Wave 5 shared Library order/history (also provided through AppLocals by the shell) and speed-dial removals.
            val libraryOrder = remember(dataDir) { desktop.data.LibraryOrder.open(dataDir) }
            val historyData = remember(database) {
                database?.let { db ->
                    desktop.data.DatabaseHistory(
                        db,
                        onRemoved = { events -> sync.get()?.playsRemoved(events) },
                        onRestored = { events, songs -> sync.get()?.playsRestored(events, songs) },
                    )
                }
            }
            val libraryPrefs = remember(dataDir) {
                prefsContext.getSharedPreferences(desktop.data.LibraryOrder.PREFS, android.content.Context.MODE_PRIVATE)
            }
            var speedDialRemoved by remember {
                mutableStateOf(
                    runCatching {
                        libraryPrefs.getString("speed_dial_removed", "").orEmpty()
                            .split('\n').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                    }.getOrDefault(emptySet()),
                )
            }
            // Wave 5 desktop-only shell settings (Keys & mouse → Windows & shell).
            // Hotkeys: applied only while switched on (media/quick chords; per-action desktop_hotkey_<id> overrides).
            LaunchedEffect(hotkeys, settingsRepo) {
                settingsRepo.prefsNow.map { prefs ->
                    val on = prefs[desktop.ui.settings.pages.DesktopShellSettings.hotkeys]
                        ?: desktop.ui.settings.pages.DesktopShellSettings.DEFAULT_HOTKEYS
                    if (!on) desktop.os.HotkeyPlan() else {
                        val chords = HashMap<String, String?>()
                        for (action in desktop.os.HotkeyAction.entries) {
                            val key = androidx.datastore.preferences.core.stringPreferencesKey("desktop_hotkey_${action.id}")
                            chords[action.id] = prefs[key] ?: desktop.app.DEFAULT_HOTKEY_CHORDS[action.id]
                        }
                        desktop.os.parseHotkeyBindingsById(chords)
                    }
                }.distinctUntilChanged().collect { plan -> hotkeys.apply(plan) }
            }
            // Jump List (default on) and screensaver repair (when switched on) at startup, installed app only.
            LaunchedEffect(settingsRepo) {
                runCatching { settingsRepo.flow.first() }
                val prefs = settingsRepo.prefsNow.value
                if (prefs[desktop.ui.settings.pages.DesktopShellSettings.jumplist] != false) {
                    withContext(Dispatchers.IO) { runCatching { desktop.os.JumpList.applyIfInstalled() } }
                }
                if (prefs[desktop.ui.settings.pages.DesktopShellSettings.screensaver] == true) {
                    withContext(Dispatchers.IO) { runCatching { desktop.app.ScreensaverRegistration.register() } }
                }
            }
            // Taskbar progress switch: clear when turned off.
            LaunchedEffect(settingsRepo, taskbarModel) {
                settingsRepo.prefsNow.map {
                    it[desktop.ui.settings.pages.DesktopShellSettings.taskbarProgress] != false
                }.distinctUntilChanged().collect { on ->
                    if (!on) {
                        taskbarModel.clear()
                        val win = taskbarWindow.get()
                        if (win != null) desktop.os.TaskbarProgress.update(win, desktop.os.TaskbarSnapshot(desktop.os.TaskbarState.NONE))
                    }
                }
            }
            val looks = remember(settingsRepo) { desktop.ui.theme.DesktopLooks(settingsRepo) }
            // Saved Looks, history and day/night (the phone's LookStore), kept in <data>\looks, and the shared AppFonts/
            // LookStore assets under <data> (so imported fonts resolve from <data>\fonts and Looks' photos/fonts live in
            // <data>\looks\assets). The prefs files stay in <data>\looks (looks.json, icon_style.json).
            val dataContext = remember(dataDir) { android.content.Context(dataDir) }
            val looksPrefs = remember { android.content.FilePrefsContext(File(dataDir, "looks")) }
            val looksContext = remember(dataDir) {
                object : android.content.Context(dataDir) {
                    override val filesDir: File get() = dataDir
                    override fun getSharedPreferences(name: String, mode: Int) = looksPrefs.getSharedPreferences(name, mode)
                }
            }
            remember(dataContext) {
                com.prism.music.ui.theme.AppFonts.init(dataContext)
                Unit
            }
            val lookStore = remember(settingsRepo) {
                // The icon pack a Look brought (kept beside the Looks, as the phone keeps it): drawn from this start on.
                com.prism.music.ui.theme.IconStyle.load(looksContext)
                com.prism.music.data.looks.LookStore(looksContext, settingsRepo, appScope)
            }
            // The community Looks gallery (B15): its index is downloaded from GitHub only when it's opened, kept in <data>\gallery (a
            // cache, apart from the Looks folder, whose .json files are all preference files).
            val lookGallery = remember { com.prism.music.data.looks.LookGallery(net.http, File(dataDir, "gallery"), { settingsRepo.lookKinds }) }
            // What a paired phone hands over once, on the listener's yes there: Last.fm, Spotify's sign-in, the rest of the settings.
            val once = remember(services, spotify) { desktop.sync.OnceHere(services.lastFm, spotify, settingsRepo) }
            // Sync with the phone on the home network (plan-sync.md, Part 2): the shared kinds on this computer's stores,
            // whenever Prism runs. Nothing goes anywhere until a phone is paired (the QR sign-in) and the transport is in.
            remember(ownLibrary, songExtras, lookStore, signIn, connect, once, artistPrefs) {
                desktop.sync.DesktopSync(
                    dataDir,
                    desktop.sync.DesktopSync.Parts.of(
                        dataDir, ownLibrary.playlists, settingsRepo, database, { songExtras.bestParts }, { lookStore }, { lyricTools.userLyrics },
                        artistPrefs = { artistPrefs },
                    ),
                    appScope,
                    signIn.syncPairings,
                    signedIn = { signIn.account.value != null },
                ).also { s ->
                    sync.set(s)
                    // Settings → Sync and the QR pairing's first sync use the runner; the home-network link carries it.
                    signIn.sync = s.control
                    // Signed in or out: likes stop or start again over home sync.
                    appScope.launch {
                        signIn.account.map { it != null }.distinctUntilChanged().drop(1).collect { s.signedInChanged(it) }
                    }
                    connect?.sync?.let { node ->
                        // "Playing on your other device" shares sync's link: before the link answers anyone.
                        val live = desktop.sync.DesktopSyncLink.live(node, signIn, player, connect.handoff, settingsRepo, connect.shown, appScope)
                        connect.live.value = live
                        desktop.sync.DesktopSyncLink.plug(s, node, signIn, appScope, live, once)
                        node.handler = playbackStream.wrap(enhanceOffload.wrap(node.handler))
                    }
                    s.start()
                }
            }
            var mainVisible by remember { mutableStateOf(!startMinimized) }
            var mainWindowFocused by remember { mutableStateOf(false) }
            var ambientOpen by remember { mutableStateOf(false) }
            var ambientRequests by remember { mutableStateOf(0) }
            // Auto-PiP when the window goes to the tray (the shell handles minimize): remember the full-window view to
            // put back when Prism opens again.
            var pipRestoreWhere by remember { mutableStateOf<desktop.video.MusicVideos.Where?>(null) }
            val windowBringToFront = remember { java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null) }
            DisposableEffect(Unit) {
                bringToFront = {
                    mainVisible = true
                    mainWindowFocused = true
                    pipRestoreWhere?.let { where ->
                        pipRestoreWhere = null
                        runCatching { musicVideos.show(where) }
                    }
                    windowBringToFront.get()?.invoke()
                }
                onDispose { bringToFront = null }
            }
            // Shell commands from the Jump List, tray/hotkeys/screensaver launch arguments and single-instance handoff:
            // consumed here in the always-composed Main so they work while the window is hidden in the tray too.
            LaunchedEffect(player, navigator) {
                for (launch in shellCommands) {
                    when (launch.command) {
                        ShellCommand.AMBIENT, ShellCommand.SCREENSAVER_START, ShellCommand.SCREENSAVER_PREVIEW -> {
                            mainVisible = true
                            ambientOpen = true
                            ambientRequests++
                            bringToFront?.invoke()
                        }
                        ShellCommand.PLAY_PAUSE -> player.togglePlay()
                        ShellCommand.NEXT -> player.next()
                        ShellCommand.PREVIOUS -> player.previous()
                        ShellCommand.TOGGLE_LIKE -> {
                            player.state.value.current?.let { song -> appScope.launch { likeActions.toggleLike(song) } }
                        }
                        ShellCommand.SCREENSAVER_CONFIG -> {
                            ambientOpen = false
                            navigator.navigate(
                                Route.Settings(desktop.ui.settings.SettingsPage.KEYS_MOUSE.key, "Windows & shell"),
                            )
                            mainVisible = true
                            bringToFront?.invoke()
                        }
                    }
                }
            }
            // The first page is drawn: the tray icon and the rest that can wait until then.
            var pageDrawn by remember { mutableStateOf(false) }
            // The mini player's lyric line asks the main window to open the full player (each ask counts up).
            var fullPlayerRequests by remember { mutableStateOf(0) }
            var miniPlayerOpen by remember { mutableStateOf(false) }

            // 1200 × 760 dp, or the work area of the screen it opens on if that is smaller.
            val opening = remember { openingSize(mainScreen(screens())) }
            val windowState = rememberWindowState(
                size = DpSize(opening.width.dp, opening.height.dp),
                position = WindowPosition(Alignment.Center),
            )
            // Maximize keeps to the work area (#875); it outlives the window, which the tray closes and reopens.
            val maximizer = remember { WindowMaximizer() }
            desktop.ui.components.TrimCoversWhenHidden(imageLoader) { !mainVisible || windowState.isMinimized }
            LaunchedEffect(player, canvas) {
                val hides = settingsRepo.prefsNow.map { it[desktop.data.DesktopSettings.pauseCanvasHidden] == true }
                // The mini player draws no Canvas: only the main window counts.
                desktop.canvas.followPlayer(canvas, player, settingsRepo.flow, looks = snapshotFlow { mainVisible && !windowState.isMinimized }.combine(hides) { seen, pauses -> seen || !pauses })
            }
            // The live view looks at the phone only while the window (or the mini player) shows.
            val seen by remember { derivedStateOf { (mainVisible && !windowState.isMinimized) || miniPlayerOpen } }
            LaunchedEffect(connect) {
                snapshotFlow { seen }.collect { connect?.shown?.value = it }
            }

            // desktop/scan: the app's Scans services (FullScan, Measure songs, Lyrics pass, Video walk, Keep sets scanned).
            val scanVisible = remember { MutableStateFlow(mainVisible) }
            LaunchedEffect(seen) { scanVisible.value = seen }
            val noLocalTracks = remember { MutableStateFlow<List<desktop.offline.LocalTrack>>(emptyList()) }
            // Shared primitives for video matching/song versions: "Songs, not videos → Everywhere" follows the settings.
            LaunchedEffect(songExtras, settingsRepo) {
                settingsRepo.flow.map { it.radioSongsOnly && it.songsEverywhere }.distinctUntilChanged()
                    .collect { songExtras.versions.setVideosAsSongs(it) }
            }
            val analysisWork = remember(analysisService) {
                analysisService?.let { s ->
                    object : desktop.scan.WalkWork {
                        override val running get() = s.running
                        override val progress get() = s.progress
                        override val underWay get() = s.underWay
                        override val couldnt get() = s.couldnt
                        override fun pending(songIds: List<String>) = s.pending(songIds)
                        override fun kept(songIds: List<String>) = s.kept(songIds)
                        override fun skipFailed(form: String, song: String) = s.skipFailed(form, song)
                        override fun scanAgain() = s.scanAgain()
                        override fun network(cellular: Boolean) = s.network(cellular)
                        override fun start(
                            pairs: List<Pair<String, String>>, network: Boolean, cellular: Boolean,
                            owner: String?, runId: String?, gentle: Boolean,
                        ) = s.start(pairs, network, cellular, owner, runId, gentle)
                        override fun resume(owner: String?, runId: String?) = s.resume(owner, runId)
                        override fun stop(expectedRunId: String?, requireMatch: Boolean) = s.stop(expectedRunId, requireMatch)
                        override fun restoreInterrupted(expectedOwner: String?, expectedRunId: String?) =
                            s.restoreInterrupted(expectedOwner, expectedRunId)
                    }
                }
            }
            val dedupWork = remember {
                val idleRunning = MutableStateFlow(false)
                val idleProgress = MutableStateFlow<Pair<Int, Int>?>(null)
                object : desktop.scan.DedupWork {
                    override val running get() = dedupRef.get()?.running ?: idleRunning
                    override val progress get() = dedupRef.get()?.progress ?: idleProgress
                    override fun start(owner: String?, runId: String?) { dedupRef.get()?.start(owner, runId) }
                    override fun stop(expectedRunId: String?, requireMatch: Boolean) {
                        dedupRef.get()?.stop(expectedRunId, requireMatch)
                    }
                    override fun restoreInterrupted(expectedOwner: String?, expectedRunId: String?): Boolean =
                        dedupRef.get()?.restoreInterrupted(expectedOwner, expectedRunId) ?: false
                }
            }
            val scanServices = remember(
                dataDir, player, offline, database, settingsRepo, lyricsRepo, ytm, videoListSongs, analysisService,
            ) {
                desktop.scan.ScanServices.create(
                    dataDir = dataDir,
                    scope = appScope,
                    settings = settingsRepo,
                    scanner = { (player as? desktop.player.DesktopPlayer)?.songScans as? desktop.player.SongScanner },
                    online = { offline.network.isOnline() },
                    onlineFlow = offline.network.online,
                    playing = playingOrBuffering,
                    visible = scanVisible,
                    localTracks = offline.local?.tracks ?: noLocalTracks,
                    likedIds = libraryActions.likedIds,
                    likedSongs = { offline.likedSongs() },
                    downloadedIds = offline.downloads.downloads
                        .map { m -> m.values.filter { it.state == desktop.offline.DownloadState.DONE }.map { it.song.id }.toSet() }
                        .distinctUntilChanged(),
                    downloadsSongs = { offline.downloads.completedSongs() },
                    recentPlay = database?.live { db -> db.songs().recentFlow(1).map { rows -> rows.firstOrNull()?.id } } ?: kotlinx.coroutines.flow.flowOf(null),
                    librarySongs = { desktop.scan.DesktopScanSources.librarySongs(database) },
                    songsByIds = { ids -> desktop.scan.DesktopScanSources.songsByIds(database, ids) },
                    lyrics = desktop.scan.RepoLyricsProvider(lyricsRepo),
                    matchVideo = { video ->
                        val song = runCatching { ytm.songForVideo(video, anyLength = true) }.getOrNull()
                        if (song != null) videoListSongs.put(video.id, song)
                        song
                    },
                    dedup = dedupWork,
                    analyse = analysisWork,
                    ensureLocal = { kotlinx.coroutines.withContext(Dispatchers.IO) { offline.local?.scan() } },
                    analysisNeeds = { id -> analysisStore?.needs(id) ?: true },
                    beforeAnalyse = { analysisStore?.load() },
                    formOf = formIdOf,
                )
            }
            LaunchedEffect(scanServices) {
                scanServices.start()
                runCatching { scanServices.restoreInterrupted() }
            }
            DisposableEffect(scanServices) { onDispose { scanServices.close() } }
            // Windows taskbar progress (Settings → Keys & mouse → Progress on the taskbar button): downloads, imports
            // matching, duplicate scan and the Scans services' running steps. Backups update it around their work.
            LaunchedEffect(offline, updateTaskbar) {
                offline.downloads.downloads.collect { map ->
                    val active = map.values.filter {
                        it.state == desktop.offline.DownloadState.QUEUED || it.state == desktop.offline.DownloadState.DOWNLOADING
                    }
                    when {
                        active.any { it.state == desktop.offline.DownloadState.DOWNLOADING } ->
                            updateTaskbar("downloads", desktop.os.TaskbarState.NORMAL, active.sumOf { it.percent.toLong() }, active.size * 100L)
                        active.isNotEmpty() -> updateTaskbar("downloads", desktop.os.TaskbarState.INDETERMINATE, 0L, 0L)
                        else -> updateTaskbar("downloads", desktop.os.TaskbarState.NONE, 0L, 0L)
                    }
                }
            }
            LaunchedEffect(imports, updateTaskbar) {
                imports?.matching?.collect { p ->
                    if (p != null) updateTaskbar("imports", desktop.os.TaskbarState.NORMAL, p.first.toLong(), p.second.toLong())
                    else updateTaskbar("imports", desktop.os.TaskbarState.NONE, 0L, 0L)
                }
            }
            LaunchedEffect(dedupWork, updateTaskbar) {
                combine(dedupWork.running, dedupWork.progress) { r, p -> r to p }.collect { (r, p) ->
                    when {
                        r && p != null -> updateTaskbar("dedup", desktop.os.TaskbarState.NORMAL, p.first.toLong(), p.second.toLong())
                        r -> updateTaskbar("dedup", desktop.os.TaskbarState.INDETERMINATE, 0L, 0L)
                        else -> updateTaskbar("dedup", desktop.os.TaskbarState.NONE, 0L, 0L)
                    }
                }
            }
            LaunchedEffect(scanServices, updateTaskbar) {
                val ui = scanServices.ui
                suspend fun feed(
                    id: String,
                    running: kotlinx.coroutines.flow.Flow<Boolean>,
                    progress: kotlinx.coroutines.flow.Flow<Pair<Int, Int>?>,
                ) {
                    combine(running, progress) { r, p -> r to p }.collect { (r, p) ->
                        when {
                            r && p != null -> updateTaskbar(id, desktop.os.TaskbarState.NORMAL, p.first.toLong(), p.second.toLong())
                            r -> updateTaskbar(id, desktop.os.TaskbarState.INDETERMINATE, 0L, 0L)
                            else -> updateTaskbar(id, desktop.os.TaskbarState.NONE, 0L, 0L)
                        }
                    }
                }
                launch { feed("scan_full", ui.fullRunning, ui.fullState.map { it?.progress }) }
                launch { feed("scan_measure", ui.measureRunning, ui.measureProgress) }
                launch { feed("scan_analyse", ui.analyseRunning, ui.analyseProgress) }
                launch { feed("scan_lyrics", ui.lyricsRunning, ui.lyricsPass) }
                launch { feed("scan_video", ui.videoRunning, ui.videoProgress) }
            }
            // Not the playhead: here, above the windows, five states a second had everything below composed again, in the tray too.
            val playerState by player.steadyState()
            // "Playing on your other device" (desktop.ui.live): null with its switch off, when nothing follows the phone.
            val liveRemote by remember(connect) { connect?.live ?: MutableStateFlow(null) }.collectAsState()
            // Play on a PC: the streaming phone's song, queue and buttons use the desktop's own player UI (no switch needed).
            val phoneStreamLive = remember(playbackStream, player) { desktop.ui.live.PhoneStreamLive(playbackStream, player, appScope) }
            val phoneStreamState by phoneStreamLive.state.collectAsState()
            val liveSource = if (phoneStreamState.now != null) phoneStreamLive else liveRemote?.takeIf { appSettings.behavior.liveView }
            val songShifts = remember(dataDir) { android.content.FilePrefsContext.shared(File(dataDir, "prefs")).getSharedPreferences(desktop.sync.DesktopSync.LYRIC_OFFSETS, 0) }
            val live = desktop.ui.live.rememberLiveScreens(
                liveSource, player.state, remember(connect) { connect?.shown ?: MutableStateFlow(false) },
            ) { id -> runCatching { songShifts.getLong(id, 0L) }.getOrDefault(0L) }
            val liveKeys by rememberUpdatedState(live)
            // The phone's player while its song has the bar: the mini player and the accent go by it too.
            val away = live?.takeIf { it.bar }?.away
            // The playing cover's color, for an accent that follows the artwork (and the light "From the cover").
            val artworkColor = desktop.ui.theme.rememberArtworkColor(away?.song ?: playerState.current, appSettings, imageLoader, seen)
            val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
            val dark = desktop.ui.theme.isDesktopDark(appSettings, systemDark)
            val miniPositionFile = remember(dataDir) { File(dataDir, "window-state.properties") }

            // Windows' media flyout, lock screen and media keys (no-op elsewhere or if Windows says no).
            DisposableEffect(player) {
                val media = WindowsMedia.start(player) { liveKeys?.mediaButton(it) == true }
                onDispose { media?.close() }
            }
            // Checks: `-Dprism.autoplay="query"` plays the first song search finds, as a click on it would.
            LaunchedEffect(Unit) {
                val query = System.getProperty("prism.autoplay")?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
                val songs = runCatching { searchSource.search(query).songs }.getOrDefault(emptyList())
                if (songs.isNotEmpty()) player.playQueue(songs, 0) else System.err.println("prism.autoplay: nothing for \"$query\"")
            }

            // The lock is let go by the shutdown, after the database is closed.
            fun quitApp() = exitApplication()

            fun closeMainWindow() {
                when (windowCloseAction(settingsRepo.keepPlayingInTray)) {
                    // The window is made anew when it comes back: asks already answered must not be answered again.
                    WindowCloseAction.HIDE_TO_TRAY -> {
                        // Auto-PiP: a full-window video moves to the small window when Prism hides to the tray.
                        if (appSettings.behavior.pip == com.prism.music.data.prefs.PipMode.AUTO &&
                            musicVideos.mode.value && player.state.value.playing &&
                            musicVideos.where.value == desktop.video.MusicVideos.Where.FULL_WINDOW
                        ) {
                            pipRestoreWhere = musicVideos.where.value
                            runCatching { musicVideos.show(desktop.video.MusicVideos.Where.SMALL_WINDOW) }
                        }
                        mainVisible = false
                        mainWindowFocused = false
                        whatsNewRequests = 0
                        fullPlayerRequests = 0
                    }
                    WindowCloseAction.QUIT -> quitApp()
                }
            }

            val currentLiked = playerState.current?.id?.let { it in likedIds } ?: false
            fun toggleCurrentLikeFromChrome() {
                val song = playerState.current ?: return
                appScope.launch { likeActions.toggleLike(song) }
            }
            // Idle Ambient controller: desktop key (0 off), paused over a video or Sing; runs inside the shell.
            val ambientIdleController = remember(player, offline, musicVideos, singParts) {
                val minutesNow = {
                    settingsRepo.prefsNow.value[desktop.ui.settings.pages.DesktopShellSettings.ambientIdleMinutes]
                        ?: desktop.ui.settings.pages.DesktopShellSettings.DEFAULT_AMBIENT_IDLE_MINUTES
                }
                desktop.shell.AmbientIdleController(
                    playing = { player.state.value.playing },
                    allowed = {
                        desktop.shell.ambientIdleAllowed(
                            minutesNow(),
                            video = musicVideos.mode.value,
                            singing = singParts.sing.onNow,
                        )
                    },
                    minutes = minutesNow,
                    idleMs = { desktop.os.IdleTime.idleMs() },
                    onDue = {
                        mainVisible = true
                        ambientOpen = true
                        ambientRequests++
                    },
                )
            }
            // Global hotkeys (when switched on in Settings): player, like, ambient, window show/hide and mini player.
            hotkeysHandler.set { action ->
                when (action) {
                    desktop.os.HotkeyAction.TOGGLE_PLAY -> player.togglePlay()
                    desktop.os.HotkeyAction.NEXT -> player.next()
                    desktop.os.HotkeyAction.PREVIOUS -> player.previous()
                    desktop.os.HotkeyAction.TOGGLE_LIKE -> toggleCurrentLikeFromChrome()
                    desktop.os.HotkeyAction.TOGGLE_AMBIENT -> {
                        mainVisible = true
                        ambientOpen = true
                        ambientRequests++
                    }
                    desktop.os.HotkeyAction.SHOW_HIDE -> {
                        if (mainVisible && !windowState.isMinimized) {
                            mainVisible = false
                        } else {
                            mainVisible = true
                            bringToFront?.invoke()
                        }
                    }
                    desktop.os.HotkeyAction.TOGGLE_MINI -> miniPlayerOpen = !miniPlayerOpen
                }
            }
            if (pageDrawn || !mainVisible) DesktopTray(
                state = playerState,
                notifier = services.notifier,
                liked = currentLiked,
                singleClickAction = TrayClickPrefs.singleClick(rawPrefs),
                doubleClickAction = TrayClickPrefs.doubleClick(rawPrefs),
                onTogglePlay = { player.togglePlay() },
                onNext = { player.next() },
                onToggleLike = ::toggleCurrentLikeFromChrome,
                onPrevious = { player.previous() },
                onAmbient = {
                    mainVisible = true
                    ambientOpen = true
                    ambientRequests++
                    bringToFront?.invoke()
                },
                onRecognize = {
                    incomingArgs.offer(listOf("prism://recognize"))
                    mainVisible = true
                    bringToFront?.invoke()
                },
                onReplay = {
                    navigator.navigate(Route.Replay)
                    mainVisible = true
                    bringToFront?.invoke()
                },
                onSavedWhilePlaying = {
                    navigator.navigate(Route.SavedWhilePlaying)
                    mainVisible = true
                    bringToFront?.invoke()
                },
                onNotificationLink = { link ->
                    // Media links and Recognize/Recognized links need the shell's own link handling; routes open here.
                    if (desktop.app.LaunchLinks.notificationLinkHandledByWindow(link)) {
                        incomingArgs.offer(listOf(link))
                    } else {
                        desktop.services.routeOf(link)?.let { navigator.navigate(it) }
                    }
                    // A Rewind or recap notice opens its story on Replay.
                    replay.open(link)
                    mainVisible = true
                    bringToFront?.invoke()
                },
                onOpenMain = {
                    mainVisible = true
                    bringToFront?.invoke()
                },
                onToggleMain = {
                    if (mainVisible && !windowState.isMinimized) {
                        if (appSettings.behavior.pip == com.prism.music.data.prefs.PipMode.AUTO &&
                            musicVideos.mode.value && player.state.value.playing &&
                            musicVideos.where.value == desktop.video.MusicVideos.Where.FULL_WINDOW
                        ) {
                            pipRestoreWhere = musicVideos.where.value
                            runCatching { musicVideos.show(desktop.video.MusicVideos.Where.SMALL_WINDOW) }
                        }
                        mainVisible = false
                        mainWindowFocused = false
                        whatsNewRequests = 0
                        fullPlayerRequests = 0
                    } else {
                        bringToFront?.invoke()
                    }
                },
                onToggleMiniPlayer = { miniPlayerOpen = !miniPlayerOpen },
                onOpenAbout = {
                    navigator.navigate(Route.About)
                    mainVisible = true
                    bringToFront?.invoke()
                },
                onQuit = ::quitApp,
            )

            CompositionLocalProvider(
                LocalDesktopImageLoader provides imageLoader,
                desktop.ui.shared.LocalSharedParts provides sharedParts,
                desktop.connect.LocalConnect provides connect,
                desktop.offline.LocalOffline provides offline,
                desktop.enhance.LocalEnhance provides enhanceParts,
                desktop.scan.dedup.LocalDedup provides dedup,
                desktop.scan.LocalScanUi provides scanServices.ui,
                desktop.scan.analysis.LocalAnalysis provides analysisController,
                // Wave 5 app locals (also provided by the shell around its content).
                desktop.ui.shared.LocalSettingsRepository provides settingsRepo,
                desktop.ui.shared.LocalLibraryOrder provides libraryOrder,
                desktop.ui.shared.LocalHistory provides historyData,
                desktop.ui.components.LocalSoundProofRepository provides soundProof,
                desktop.ui.components.LocalSoundProofPrefs provides appSettings.soundProof,
            ) {
                PrismDesktopTheme(
                    settings = appSettings, artworkColor = artworkColor, systemDark = systemDark,
                    inWindow = false, seen = seen, fontContext = dataContext,
                ) {
                    if (mainVisible) {
                        Window(
                            onCloseRequest = ::closeMainWindow,
                            title = "Prism",
                            icon = AppIcon.painter,
                            state = windowState,
                            undecorated = true,
                            resizable = true,
                        ) { desktop.ui.theme.PrismWindowLocals {
                          // A moving page background holds still while the window is minimized (the phone's "hidden").
                          androidx.compose.runtime.CompositionLocalProvider(com.prism.music.ui.components.LocalHiddenByPlayer provides { windowState.isMinimized }) {
                            // Wave 5: taskbar progress window handle, and the window's focus for auto-PiP.
                            DisposableEffect(window) {
                                taskbarWindow.set(window)
                                mainWindowFocused = runCatching { window.isFocused }.getOrDefault(false)
                                val focusListener = object : java.awt.event.WindowFocusListener {
                                    override fun windowGainedFocus(e: java.awt.event.WindowEvent) {
                                        SwingUtilities.invokeLater { mainWindowFocused = true }
                                    }
                                    override fun windowLostFocus(e: java.awt.event.WindowEvent) {
                                        SwingUtilities.invokeLater { mainWindowFocused = false }
                                    }
                                }
                                window.addWindowFocusListener(focusListener)
                                desktop.os.TaskbarProgress.update(window, taskbarModel.snapshot())
                                onDispose {
                                    window.removeWindowFocusListener(focusListener)
                                    if (taskbarWindow.get() === window) taskbarWindow.set(null)
                                    desktop.os.TaskbarProgress.update(window, desktop.os.TaskbarSnapshot(desktop.os.TaskbarState.NONE))
                                }
                            }
                            DisposableEffect(window) {
                                windowBringToFront.set {
                                    window.isMinimized = false
                                    window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
                                    window.toFront()
                                    window.requestFocus()
                                }
                                onDispose { windowBringToFront.set(null) }
                            }

                            // The first page is drawn: a good start. Once things are quiet, the next one is made quicker (StartArchive).
                            LaunchedEffect(Unit) {
                                repeat(2) { androidx.compose.runtime.withFrameNanos { } }
                                // Once a run, not each time the tray opens the window again.
                                if (pageDrawn) return@LaunchedEffect
                                pageDrawn = true
                                if (startArchive == null) return@LaunchedEffect
                                appScope.launch {
                                    withContext(Dispatchers.IO) { startArchive.shown() }
                                    kotlinx.coroutines.delay(StartArchive.quietMs())
                                    startArchive.keep(calm = { !player.state.value.buffering && StartArchive.computerCalm() })
                                }
                            }

                            // A maximize Windows does itself would cover the taskbar: Prism's own takes its place.
                            DisposableEffect(window) {
                                val listener = java.awt.event.WindowStateListener { event ->
                                    // (Not while it's minimized; coming back, Windows says so again.)
                                    if (event.newState and Frame.ICONIFIED == 0 && event.newState and Frame.MAXIMIZED_BOTH == Frame.MAXIMIZED_BOTH) SwingUtilities.invokeLater {
                                        window.extendedState = window.extendedState and Frame.MAXIMIZED_BOTH.inv()
                                        SwingUtilities.invokeLater { window.bounds = maximizer.maximize(window.bounds, screens(), hiddenTaskbar()) }
                                    }
                                }
                                window.addWindowStateListener(listener)
                                // Compose's own 8 dp strips give way to ResizeGrips.
                                window.undecoratedResizerThickness = 0.dp
                                onDispose { window.removeWindowStateListener(listener) }
                            }

                            // No smaller than 640 × 500 dp (never more than the screen's work area), on whichever screen it is: the
                            // window's own minimum, so dragging an edge, coming out of maximized and Windows' snapping all keep to it.
                            // Windows is asked about the screens once, and again only if the window is found on another screen.
                            val screenWatch = remember { ScreenWatch() }
                            DisposableEffect(window) {
                                fun apply() {
                                    screenWatch.seen(placeOf(window))
                                    val least = minimumWindowSize(window.bounds, screenWatch.current())
                                    if (window.minimumSize != least) window.minimumSize = least
                                }
                                apply()
                                val listener = object : java.awt.event.ComponentAdapter() {
                                    override fun componentMoved(e: java.awt.event.ComponentEvent) = apply()
                                    override fun componentResized(e: java.awt.event.ComponentEvent) = apply()
                                }
                                window.addComponentListener(listener)
                                onDispose { window.removeComponentListener(listener) }
                            }

                            // desktop/finish-m9 (B49): accept dropped music files and YouTube Music / prism:// links on the window.
                            DisposableEffect(window) {
                                val prev = window.dropTarget
                                window.dropTarget = java.awt.dnd.DropTarget(
                                    window,
                                    java.awt.dnd.DnDConstants.ACTION_COPY_OR_MOVE,
                                    object : java.awt.dnd.DropTargetAdapter() {
                                        override fun drop(dtde: java.awt.dnd.DropTargetDropEvent) {
                                            runCatching {
                                                dtde.acceptDrop(java.awt.dnd.DnDConstants.ACTION_COPY)
                                                val t = dtde.transferable
                                                when {
                                                    t.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor) -> {
                                                        @Suppress("UNCHECKED_CAST")
                                                        val dropped = (t.getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor) as? List<File>).orEmpty()
                                                        val paths = dropped.map { it.toPath() }
                                                        val looks = desktop.app.LaunchLinks.filterLookPaths(paths)
                                                        if (looks.isNotEmpty()) incomingArgs.offer(looks.map { it.toString() })
                                                        val audio = desktop.app.LaunchLinks.filterAudioPaths(paths)
                                                        if (audio.isNotEmpty()) {
                                                            desktop.app.openFiles(audio)
                                                        }
                                                    }
                                                    t.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.stringFlavor) -> {
                                                        val text = t.getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
                                                        if (!text.isNullOrBlank()) {
                                                            incomingArgs.offer(listOf(text.trim()))
                                                        }
                                                    }
                                                }
                                                dtde.dropComplete(true)
                                            }.onFailure { dtde.dropComplete(false) }
                                        }
                                    },
                                    true,
                                )
                                onDispose { window.dropTarget = prev }
                            }

                            // Support hardware mouse Back (button 4) and Forward (button 5)
                            DisposableEffect(window, navigator) {
                                val listener = AWTEventListener { evt ->
                                    // Only presses in this window: not the mini player's or another window's.
                                    if (evt is MouseEvent && evt.id == MouseEvent.MOUSE_PRESSED && isInWindow(evt.component, window)) {
                                        when (evt.button) {
                                            4 -> SwingUtilities.invokeLater { navigator.back() }
                                            5 -> SwingUtilities.invokeLater { navigator.forward() }
                                        }
                                    }
                                }
                                Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.MOUSE_EVENT_MASK)
                                onDispose {
                                    Toolkit.getDefaultToolkit().removeAWTEventListener(listener)
                                }
                            }

                            // Holiday Mode (B13): asked once a season, the first time Prism opens in its month.
                            desktop.ui.settings.pages.HolidayModeQuestion(lookStore, looksContext, appSettings.onboarded || signedInAccount != null)
                            // Prism Connect's pairing codes and notices, over any screen (desktop/devices).
                            desktop.ui.connect.ConnectOverlays(connect)
                            // Phone/desktop sync: "Bringing your Prism…" after a phone paired, never in the way.
                            desktop.ui.sync.SyncStatusOverlay(signIn.sync)
                            desktop.ui.sync.OnceOverlay(once) { navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.ACCOUNTS_SHARING.key)) }
                            // desktop/sound (B21): Mix it yourself's editor, where the player keeps transitions.
                            val mixItYourself = remember(player) { desktop.ui.mix.MixItYourself.of(player, settingsRepo) }
                            // Wave 5 shared sources/states for the shell (computed once per relevant change; not per frame).
                            val onThisPhoneSource = remember(offline, appScope) { desktop.search.OfflineOnThisPhone(offline, appScope) }
                            var mostPlayedArtistIds by remember { mutableStateOf(emptyList<String>()) }
                            LaunchedEffect(listening) {
                                mostPlayedArtistIds = withContext(Dispatchers.IO) {
                                    runCatching {
                                        desktop.data.playCounts(listening.plays(System.currentTimeMillis() - 90L * 86_400_000L))
                                            .mapNotNull { (song, _) -> song.artists.firstOrNull { !it.id.isNullOrBlank() }?.id }
                                            .distinct().take(20)
                                    }.getOrDefault(emptyList())
                                }
                            }
                            var recentLocalIds by remember { mutableStateOf(emptyList<String>()) }
                            LaunchedEffect(database, offline, playerState.current?.id) {
                                recentLocalIds = withContext(Dispatchers.IO) {
                                    runCatching {
                                        database?.read { db ->
                                            db.plays().historyFlow(200, 0).first()
                                                .map { it.song.id }
                                                .filter { it.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX) }
                                                .distinct().take(50)
                                        }
                                    }.getOrNull().orEmpty()
                                }
                            }
                            val genreCatalogFallback = remember(dataDir, net) {
                                desktop.foryou.GenreCatalog.open(dataDir, net.http)
                            }
                            CompositionLocalProvider(
                                desktop.data.extras.LocalSongExtras provides songExtras, desktop.sing.LocalSing provides singParts, desktop.recognize.LocalRecognize provides recognize,
                                desktop.canvas.LocalDesktopCanvas provides canvas, desktop.video.LocalMusicVideos provides musicVideos,
                                desktop.ui.mix.LocalMixItYourself provides mixItYourself,
                            ) {
                            PrismDesktopShell(
                                fullPlayerRequests = fullPlayerRequests,
                                player = player,
                                playerPrefs = settingsRepo,
                                outputDevice = desktop.os.OutputDeviceName::read,
                                // Kept as the phone keeps them: prefs file "search", key "q" (in the data folder's prefs).
                                recentSearches = remember(dataDir) {
                                    desktop.data.RecentSearches(android.content.FilePrefs(File(File(dataDir, "prefs"), desktop.data.RecentSearches.PREFS + ".json")))
                                },
                                searchSource = searchSource,
                                lyricsLoader = lyricsLoader,
                                musicSource = browseSource,
                                navigator = navigator,
                                darkTheme = dark,
                                onToggleTheme = { settingsRepo.setThemeMode(if (dark) ThemeMode.LIGHT else ThemeMode.DARK) },
                                themeMenu = desktop.ui.chrome.ThemeMenuActions(appSettings.themeMode, settingsRepo::setThemeMode, looks),
                                onToggleMiniPlayer = { miniPlayerOpen = !miniPlayerOpen },
                                onMinimize = { windowState.isMinimized = true },
                                onToggleMaximize = { window.bounds = maximizer.toggle(window.bounds, screens(), hiddenTaskbar()) },
                                onClose = ::closeMainWindow,
                                titleBarWrapper = { content -> Box(Modifier.titleBarDrag(window, maximizer)) { content() } },
                                signIn = signIn,
                                libraryImporter = libraryImporter,
                                startupNotice = startupNotice,
                                updates = updates,
                                onQuit = { quitApp() },
                                libraryActions = likeActions,
                                forYou = forYou ?: desktop.foryou.ForYouHome.None,
                                homeExtras = homeExtras,
                                onStartRadio = forYou?.let { f -> { song -> appScope.launch { f.startRadio(song) } } },
                                relatedSource = { song -> withContext(Dispatchers.IO) { ytm.related(song.id, song.title) } },
                                listening = listening,
                                replay = replay,
                                libraryExtras = remember(spotify, uploads) {
                                    desktop.ui.screens.LibraryExtras(
                                        spotify = spotify,
                                        uploads = uploads,
                                        pickUpload = { desktop.ui.screens.openUploadFile() },
                                    )
                                },
                                podcasts = podcasts,
                                ownLibrary = ownLibrary,
                                playlistMirror = playlistMirror,
                                incomingArgs = incomingArgs.args,
                                watchNext = { v, list, token ->
                                    withContext(Dispatchers.IO) { ytm.next(v, list, continuation = token) }
                                },
                                watchVideos = { ids -> withContext(Dispatchers.IO) { ytm.queue(ids) } },
                                resolveVideo = { id ->
                                    withContext(Dispatchers.IO) {
                                        runCatching { ytm.next(id).songs.firstOrNull { it.id == id } }.getOrNull()
                                    }
                                },
                                blends = blends,
                                tourStore = tourStore,
                                whatsNewRequests = whatsNewRequests,
                                live = live,
                                openLookFile = { path ->
                                    appScope.launch(Dispatchers.IO) {
                                        val result = runCatching {
                                            path.toFile().inputStream().use { lookStore.readFile(it) }
                                        }
                                        val words = if (result.isSuccess) {
                                            val applied = runCatching { lookStore.apply(result.getOrThrow()) }
                                            if (applied.isSuccess) {
                                                com.prism.music.tr(com.prism.music.R.string.d_look_file_imported)
                                            } else {
                                                applied.exceptionOrNull()?.message
                                                    ?: com.prism.music.tr(com.prism.music.R.string.d_look_file_failed)
                                            }
                                        } else {
                                            result.exceptionOrNull()?.message
                                                ?: com.prism.music.tr(com.prism.music.R.string.d_look_file_failed)
                                        }
                                        android.widget.Toast.makeText(android.content.Context(), words, 0).show()
                                    }
                                },
                                // Wave 5 stores/services for the library, first run, account, search, player and feed.
                                libraryOrder = libraryOrder,
                                historyData = historyData,
                                artistPrefs = artistPrefs,
                                prismAccount = prismAccount,
                                exclusions = exclusions,
                                soundProof = soundProof,
                                customGenrePlaylists = forYou?.customGenrePlaylists,
                                releaseRadar = releaseRadar,
                                newReleases = homeExtras.newReleases,
                                forYouService = forYou,
                                genreCatalog = forYou?.genreCatalog ?: genreCatalogFallback,
                                mostPlayedArtistIds = mostPlayedArtistIds,
                                feedFactory = feedFactory,
                                lyricsSearch = lyricsSearch,
                                onThisPhoneSource = onThisPhoneSource,
                                lyricsToFiles = localLyricsToFiles,
                                recentLocalIds = recentLocalIds,
                                songMetadata = songMetadata,
                                moreFrom = moreFrom,
                                relatedPlaylists = relatedPlaylists,
                                sleepScore = { id -> analysisStore?.sleepScore(id) },
                                playerHooks = playerHooks,
                                artistGenre = { name -> meta?.artistGenre(name) },
                                looks = lookStore,
                                onRestore = {
                                    desktop.app.restoreBackupFromSetup(
                                        dataDir,
                                        onStaged = { Relaunch.ask(); exitApplication() },
                                        onMessage = { android.widget.ToastSink.post(it) },
                                    )
                                },
                                onPickLanguage = { tag ->
                                    desktop.data.DesktopLanguage.save(tag, dataDir)
                                    // Takes effect at the next start; the installed app restarts into it (Setup keeps the step).
                                    if (Relaunch.canRelaunch) SwingUtilities.invokeLater { Relaunch.ask(); exitApplication() }
                                },
                                onPickLook = { look ->
                                    appScope.launch { runCatching { lookStore.apply(look, quiet = true) } }
                                    Unit
                                },
                                onSetupImport = { navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.ACCOUNTS_SHARING.key)) },
                                onSetupSignIn = { navigator.navigate(Route.SignIn) },
                                onSetupAccount = { navigator.navigate(Route.PrismAccount(onboarding = true)) },
                                onHistoryChanged = {},
                                ambientOpen = ambientOpen,
                                onAmbientOpenChange = { ambientOpen = it },
                                ambientRequest = ambientRequests,
                                ambientIdle = ambientIdleController,
                                windowFocused = mainWindowFocused,
                                windowMinimized = windowState.isMinimized,
                                onScreensaverConfig = {
                                    navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.KEYS_MOUSE.key, "Windows & shell"))
                                },
                                speedDialRemoved = speedDialRemoved,
                                onRemoveFromSpeedDial = { item ->
                                    val next = speedDialRemoved + item.id
                                    speedDialRemoved = next
                                    runCatching {
                                        libraryPrefs.edit().putString("speed_dial_removed", next.joinToString("\n")).apply()
                                    }
                                    Unit
                                },
                                settingsContent = { page, onPage ->
                                    val currentSettings = navigator.current as? Route.Settings
                                    val resolved = desktop.ui.settings.SettingsRoutes.resolve(currentSettings?.page ?: page, currentSettings?.find)
                                    val emptyGenreFlow = remember { MutableStateFlow(emptyList<desktop.foryou.CustomGenrePlaylist>()) }
                                    val genreFlow = forYou?.customGenrePlaylists?.playlists ?: emptyGenreFlow
                                    val genreCount by genreFlow.collectAsState()
                                    CompositionLocalProvider(
                                        desktop.ui.settings.pages.LocalPlaybackLiveDefaults provides desktop.ui.settings.pages.PlaybackLiveDefaults { s, p ->
                                            player.setMusicSpeed(s)
                                            player.setMusicPitch(p)
                                        },
                                    ) {
                                        desktop.ui.settings.SettingsScreen(
                                            prefs = settingsRepo,
                                            // Unknown pages land on the settings root with no page selected (never Looks).
                                            page = if (resolved.known) resolved.page else null,
                                            onPage = { onPage(it.key) },
                                            looks = lookStore,
                                            initialFind = resolved.find,
                                            actions = desktop.ui.settings.SettingsActions(
                                                openAbout = { navigator.navigate(desktop.ui.state.Route.About) },
                                                openLink = { url ->
                                                    runCatching { desktop.services.DesktopServices.browse(url) }
                                                    Unit
                                                },
                                                openSignIn = { navigator.navigate(desktop.ui.state.Route.SignIn) },
                                                signedIn = signedInAccount != null,
                                                accountName = signedInAccount?.name,
                                                sync = signIn.syncPanel,
                                                copy = desktop.ui.settings.DesktopClipboard::copy,
                                                paste = desktop.ui.settings.DesktopClipboard::paste,
                                                corrections = corrections,
                                                eqPresets = eqPresets,
                                                iconPrefs = looksContext,
                                                services = services,
                                                backups = backups,
                                                imports = imports?.let { desktop.ui.settings.pages.ImportActions(it) },
                                                gallery = lookGallery,
                                                diagnostics = diagnostics,
                                                playedYears = { withContext(Dispatchers.IO) { database?.read { it.plays().yearsPlayed() }.orEmpty() } },
                                                spotify = spotify,
                                                hasUploads = uploads.has.collectAsState().value,
                                                openGuide = { navigator.navigate(Route.Guide) },
                                                openWhatsNew = { whatsNewRequests++ },
                                                checkUpdates = updates?.let { u -> suspend { u.checkNow()?.version } },
                                                openPage = { p -> navigator.navigate(Route.Settings(p.key)) },
                                                openScans = { group ->
                                                    navigator.navigate(Route.Settings(desktop.ui.settings.SettingsPage.SCANS.key, group))
                                                },
                                                openDownloads = { navigator.navigate(Route.Downloads) },
                                                accountPlaylists = {
                                                    runCatching { browseSource.library().playlists }.getOrDefault(emptyList())
                                                },
                                                // Wave 5 Settings actions/navigation.
                                                openSavedWhilePlaying = { navigator.navigate(Route.SavedWhilePlaying) },
                                                soundProof = soundProof,
                                                onSoundProofEnabled = { on ->
                                                    appScope.launch(Dispatchers.IO) {
                                                        if (on) {
                                                            runCatching { soundProof.warm() }
                                                            val st = soundProof.syncState.value
                                                            if (st.artistCount == 0 && !st.syncing) runCatching { soundProof.syncDump(forceFull = true) }
                                                        }
                                                    }
                                                    Unit
                                                },
                                                openSoundProof = { navigator.navigate(Route.SoundProof) },
                                                prismAccount = prismAccount,
                                                openAccount = { navigator.navigate(Route.PrismAccount()) },
                                                openPickArtists = { navigator.navigate(Route.PickArtists()) },
                                                openExclusions = { navigator.navigate(Route.Exclusions) },
                                                openGenrePlaylists = { navigator.navigate(Route.GenrePlaylists()) },
                                                genrePlaylistCount = genreCount.size,
                                                openNewReleases = { navigator.navigate(Route.NewReleases) },
                                                openSetup = { navigator.navigate(Route.Setup) },
                                                onMusicSpeedChanged = { player.setMusicSpeed(it) },
                                                onMusicPitchChanged = { player.setMusicPitch(it) },
                                                lyricsToFiles = localLyricsToFiles,
                                            ),
                                        )
                                    }
                                },
                            )
                            }
                            // Read the window's place and size so the strips come and go as it's maximized and restored.
                            windowState.position; windowState.size
                            ResizeGrips(window, maximizer.isMaximized(window.bounds), screenWatch)
                        } } }
                    }

                    // desktop/picture (B28): the music video in a small window kept on top (it outlives the full player).
                    desktop.video.SmallVideoWindow(
                        musicVideos, { player.positionNow() }, playerState.playing,
                        lyrics = desktop.video.rememberVideoLyrics(musicVideos, playerState.current, appSettings.lyrics.onVideos, lyricsLoader),
                        reduceMotion = appSettings.reduceMotion, lyricShiftMs = appSettings.behavior.lyricsOffsetMs.toLong(),
                    )

                    if (miniPlayerOpen) {
                        MiniPlayerWindow(
                            state = away?.state ?: playerState,
                            liked = if (away != null) away.song.id in likedIds else currentLiked,
                            positionFile = miniPositionFile,
                            onPrevious = { away?.previous() ?: player.previous() },
                            onTogglePlay = { away?.togglePlay() ?: player.togglePlay() },
                            onNext = { away?.next() ?: player.next() },
                            onToggleLike = { if (away != null) appScope.launch { likeActions.toggleLike(away.song) } else toggleCurrentLikeFromChrome() },
                            onClose = { miniPlayerOpen = false },
                            lyricsLoader = remember(away, lyricsLoader) { away?.lyrics(lyricsLoader) ?: lyricsLoader },
                            positionNow = { away?.position() ?: player.positionNow() },
                            away = away,
                            message = live?.message,
                            onOpenPlayer = {
                                mainVisible = true
                                bringToFront?.invoke()
                                fullPlayerRequests++
                            },
                        )
                    }
                }
            }
        }
    } finally {
        shutdown.run()
    }
    // After a restore was staged: the new Prism starts once this one let go of its lock.
    Relaunch.runIfAsked()
    // Nothing may keep the process alive with no window (a non-daemon thread of AWT's or a library's).
    exitProcess(0)
}

/**
 * Runs a phone backup's library import on [base] with [before] just before the import starts and [after] once it has
 * ended (whether it worked or not): Main closes the duplicate-songs manager before the library and its dedup database
 * are swapped in, and opens a fresh one after, so no file handle blocks the swap on Windows.
 */
private class AroundImportDispatcher(
    private val base: CoroutineDispatcher,
    private val before: () -> Unit,
    private val after: () -> Unit,
) : CoroutineDispatcher() {
    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        base.dispatch(context, Runnable {
            before()
            try {
                block.run()
            } finally {
                after()
            }
        })
    }
}
