package com.prism.music

import android.app.Application
import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.prism.music.core.DataKind
import com.prism.music.core.DataUse
import com.prism.music.core.countedAs
import com.prism.music.data.LibraryRepository
import com.prism.music.data.db.PrismDatabase
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.lyrics.LyricsRepository
import com.prism.music.data.meta.MetaRepository
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.stream.CachedFormat
import com.prism.music.data.stream.ResolvedStream
import com.prism.music.data.stream.StreamResolver
import com.prism.music.data.stream.YouTubeStreamInterceptor
import com.prism.music.data.stream.ForgetOnForbidden
import com.prism.music.download.DownloadRepository
import com.prism.music.playback.NerdStats
import com.prism.music.playback.PlayerConnection
import com.prism.music.playback.QueueState
import com.prism.music.playback.toMediaItem
import com.prism.music.playback.fileFormatName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.serializer
import okhttp3.OkHttpClient
import okio.Path.Companion.toPath
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** About 10 seconds of a song's stream (Opus ~160 kbps, AAC up to 256 kbps), saved ahead by [AppContainer.warmUp]. */
private const val PREBUFFER_BYTES = 320L * 1024
private const val YIELD_MS = 8_000L
/** How long startup work waits for the first screen before going ahead anyway. */
private const val FIRST_FRAME_WAIT_MS = 5_000L
/** A moment after the screen is up, so its first frame has been drawn before the work starts. */
private const val FIRST_FRAME_SETTLE_MS = 500L
/** Online starts on which the one-off genre refresh is tried before it's left as done (see "genres_refreshed_1"). */
private const val GENRE_REFRESH_TRIES = 3
/** C23: cap Coil's in-memory cover cache at 12% of the app's memory class (Coil's default is 20%, ~51 MB on a 256 MB phone). */
internal const val IMAGE_MEMORY_CACHE_PERCENT = 0.12
/**
 * C23 (1.9.1): the most of it on a phone with little memory ([com.prism.music.data.DevicePower.smallPhone]). Those report the
 * same 256 MB memory class as phones with three times the memory, so 12% let a Galaxy A16 keep 30 MB of covers, most of
 * them from album pages already closed. 16 MB holds a screen's covers, the player's and two or three full-width ones, so
 * going back still shows them at once.
 */
internal const val IMAGE_MEMORY_CACHE_SMALL_PHONE = 16L * 1024 * 1024

/** How much of the memory the covers may take on this device ([IMAGE_MEMORY_CACHE_PERCENT], [IMAGE_MEMORY_CACHE_SMALL_PHONE]). */
internal fun imageMemoryCache(context: Context): coil3.memory.MemoryCache {
    val share = coil3.memory.MemoryCache.Builder().maxSizePercent(context, IMAGE_MEMORY_CACHE_PERCENT).build()
    if (!com.prism.music.data.DevicePower.smallPhone(context) || share.maxSize <= IMAGE_MEMORY_CACHE_SMALL_PHONE) return share
    return coil3.memory.MemoryCache.Builder().maxSizeBytes(IMAGE_MEMORY_CACHE_SMALL_PHONE).build()
}

class PrismApp : Application(), coil3.SingletonImageLoader.Factory {
    lateinit var container: AppContainer
        private set

    /** [container], or null while Prism is still starting: a content provider is asked before [onCreate] is done. */
    val containerOrNull: AppContainer? get() = if (::container.isInitialized) container else null

    /**
     * Every image in Prism goes through here: covers saved on the phone are shown from their files (offline too, #54),
     * and data saver asks for smaller pictures on mobile data (#40). The memory cache is capped (C23,
     * [imageMemoryCache]) so cover-heavy album browsing stays bounded; the rest is Coil's usual disk caching.
     */
    override fun newImageLoader(context: coil3.PlatformContext): coil3.ImageLoader {
        val imageDiskCache = lazy {
            coil3.disk.DiskCache.Builder()
                .directory(File(context.cacheDir, "image_cache").absolutePath.toPath())
                .maxSizePercent(0.02)
                // #535: a TV box has 8 GB in all; pictures keep to less there.
                .apply { if (com.prism.music.ui.tv.TvDevice.isTv(context)) maximumMaxSizeBytes(com.prism.music.data.TvCacheRoom.IMAGES) }
                .build()
        }
        return coil3.ImageLoader.Builder(context)
            .components {
                // Coil's own client as it comes, refused in Offline mode and with its bytes counted (#845). The only
                // network fetcher: Coil takes the first one that fits, so a second is never used.
                add(coil3.network.okhttp.OkHttpNetworkFetcherFactory(callFactory = {
                    OkHttpClient.Builder().addInterceptor(com.prism.music.data.OfflineMode.Interceptor())
                        .apply { if (::container.isInitialized) addNetworkInterceptor(container.dataUse) }.build().countedAs(DataKind.COVERS)
                }))
                // First, so a cover kept on the phone is trimmed the same as one from the network (#92).
                add(com.prism.music.data.VideoCoverInterceptor { ::container.isInitialized && container.settings.current.squareVideoCovers })
                add(
                    com.prism.music.data.OfflineArtInterceptor(
                        store = { if (::container.isInitialized) container.artwork else null },
                        diskCache = { imageDiskCache.value },
                    ),
                )
                // #520: local albums' covers sharp on the player and album page (lists keep the small one).
                add(com.prism.music.data.local.LocalFullArtInterceptor { if (::container.isInitialized) container.localMusic else null })
                add(com.prism.music.data.DataSaverInterceptor { ::container.isInitialized && container.dataSaving() })
                add(coil3.network.okhttp.OkHttpNetworkFetcherFactory(callFactory = { if (::container.isInitialized) container.artworkHttp else OkHttpClient() }))
            }
            .memoryCache { imageMemoryCache(context) }
            .diskCache { imageDiskCache.value }
            .build()
    }

    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(AppLanguage.wrap(base))

    /** The language Prism started in: a change of it from outside Prism restarts Prism ([onConfigurationChanged]). */
    private var language = ""

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Menus' labels and other text read once would stay in the old language (seen after a change in the phone's
        // Settings → Apps → Prism → Language): Prism starts again in the new one, as its own Language page does.
        // Only for a real change of language, and once (I205: the Fold6's restart loop).
        language = AppLanguage.afterChange(this, language, newConfig)
    }

    /**
     * Never called on a phone (Android just ends the process); Robolectric calls it after each test. The app's work stops
     * and its database closes then: the library's lists kept reading a database Robolectric had already let go of, and
     * the test JVM crashed in SQLite's native code (2026-11-07, two full runs in a row).
     */
    override fun onTerminate() {
        if (::container.isInitialized) {
            // Cancelled and waited for (briefly): a read already inside SQLite finishes before the database closes. Work
            // waiting for the main thread can't finish while this holds it, hence the short wait (2 s made the unit tests
            // four times as long).
            runCatching {
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(300) { container.scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin() }
                }
            }
            container.scope.cancel()
            runCatching { container.db.close() }
        }
        super.onTerminate()
    }

    override fun onCreate() {
        super.onCreate()
        // Before anything shows a word: Prism's text in the listener's language (Strings.kt).
        Strings.resources = resources
        // :core's text, logs and diagnostics through the phone's own (CoreWiring.kt).
        CoreWiring.install()
        language = AppLanguage.shown(this)
        // A crash's details kept on the phone (Settings → About → Diagnostics), from the very start.
        CrashLog.install(this)
        // The debug build says where a file, stream or cursor left for the garbage collector to close was opened (a
        // release build only counts them: "A resource failed to call close").
        if (BuildConfig.DEBUG) {
            android.os.StrictMode.setVmPolicy(
                android.os.StrictMode.VmPolicy.Builder().detectLeakedClosableObjects().penaltyLog().build(),
            )
        }
        // A restore from a backup goes in before anything opens the files it replaces.
        com.prism.music.data.Backup.applyPending(this)
        // AppContainer's constructor reads the stored settings synchronously (the first screen needs the real values,
        // not defaults). Open the store on IO first, after any restore has put its file in place, so that read finds
        // DataStore's in-memory copy instead of waiting for the file here on the main thread.
        com.prism.music.data.prefs.SettingsRepository.warm(this)
        // Before any icon is built: they're drawn in the style picked in Settings → Appearance → Icons.
        com.prism.music.ui.theme.IconStyle.load(this)
        com.prism.music.ui.theme.AppFonts.init(this)
        container = AppContainer(this)
        // How much of the processor heavy work may take: see BackgroundBudget.
        com.prism.music.playback.BackgroundBudget.where = {
            val manualScan = !container.fullScan.keepingUp && (
                container.measureSongs.running.value || container.analyseSongs.running.value ||
                    container.smartMeasure.running.value || container.dedup.scanner.running.value
            )
            com.prism.music.playback.BackgroundBudget.whereOf(
                onScreen = container.visible.value,
                // A measuring or analysing walk ([AnalysisService]), a duplicate-finding walk or an enhancement batch
                // its own foreground service (MeasureService, DedupScanService, EnhanceService): kept to a core's worth,
                // as music playing is, rather than rested to nothing out of sight (1.1.3). Automatic keep-ups
                // ([FullScan.keepingUp]) are excluded so they don't burn full-core WORKING budget off-screen.
                measuring = manualScan,
                enhancing = container.enhancing,
                playing = container.player.isPlaying.value || container.player.buffering.value,
            )
        }
        com.prism.music.playback.BackgroundBudget.slowPhone = { com.prism.music.playback.MixTempo.slowPhone() }
        com.prism.music.playback.BackgroundBudget.charging = {
            runCatching {
                val battery = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
                (battery?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
            }.getOrDefault(false)
        }
        // Android's own backup restored onto another install: its sign-ins aren't this phone's (RestoredInstall).
        runCatching {
            com.prism.music.data.RestoredInstall.check(this) {
                // Signed out as Settings does: the account's library and Home kept for offline, and the sign-in page's
                // cookies (Android's backup leaves those out now, but an older backup may have brought them).
                container.settings.logout()
                runCatching { container.library.forgetAccount() }
                runCatching { android.webkit.CookieManager.getInstance().removeAllCookies(null) }
                runCatching { container.lastFm.signOut() }
                runCatching { container.discord.signOut() }
            }
        }
        // Whether any of Prism's screens is showing: what Android 12+ allows depends on it (DownloadRepository).
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: android.app.Activity) { started++; container.visible.value = true; if (activity is MainActivity) container.prismOpened.tryEmit(Unit) }
            override fun onActivityStopped(activity: android.app.Activity) { started = (started - 1).coerceAtLeast(0); container.visible.value = started > 0 }
            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
        runCatching { com.prism.music.data.Notifications.createChannels(this) }
        // Settings → Scans → Keep sets scanned: nothing is watched until the switch is on and a set has been scanned through.
        container.keepSetsScanned.watch()
        // If Android refused the boot/update restore, opening Prism is the second chance. Stopped and paused scans are
        // ignored by the coordinator; only a checkpoint that still says RUNNING starts work.
        container.afterFirstFrame {
            if (!com.prism.music.data.scan.ScanRestoreCoordinator.restoreAll(this@PrismApp)) {
                runCatching { com.prism.music.data.scan.ScanRestoreWorker.schedule(this@PrismApp) }
            }
        }
        // SimpleCache opens its own database the first time it is touched. Warm it on IO at app startup so a composition
        // asking availableOffline() never has to construct it on the main thread (skipped under Robolectric so tests
        // creating their own AppContainer don't collide on SimpleCache's folder lock).
        if (android.os.Build.FINGERPRINT != "robolectric") {
            container.scope.launch(kotlinx.coroutines.Dispatchers.IO) { container.warmPlayerCache() }
        }
        // Other Prism apps to share the Look with, looked up off the main thread.
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { container.familyLooks.look() } }
        // Long-press the app icon: Search, Recognize a song, Liked songs, Downloads (Reddit 1.7).
        // Off the main thread: it talks to the launcher's service and loads their icons, and start-up shouldn't wait.
        Thread({ runCatching { com.prism.music.AppShortcuts.publish(this) } }, "PrismShortcuts").start()
        // For you (1.7): Home gets its sections once, and Release Radar looks round every few days.
        container.settings.addNewHomeSections()
        // The scheduled jobs are set up off the main thread: WorkManager opens its own database the first time, and on a
        // slow phone start-up shouldn't wait for it (GitHub #103: a budget phone's Prism kept restarting).
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val startupDelay = com.prism.music.data.DevicePower.startupDelayMs(this@PrismApp)
            if (startupDelay > 0) kotlinx.coroutines.delay(startupDelay)
            runCatching { com.prism.music.data.foryou.ReleaseRadar.schedule(this@PrismApp) }
            // Rewind: the 1 December notification, and last year kept once it's over (after start-up has settled).
            runCatching { com.prism.music.data.Rewinds.schedule(this@PrismApp) }
            // The monthly recap's notice (1.8.5), posted only if its switch is on when the 1st comes.
            runCatching { com.prism.music.data.Recaps.schedule(this@PrismApp) }
            // DJ mode: the songs played most and liked get their key read once a day, on Wi-Fi while charging.
            runCatching { com.prism.music.playback.DjPrescanWorker.schedule(this@PrismApp) }
            // The sound analysis: the songs on the phone, once a day while charging with nobody using the phone.
            runCatching { com.prism.music.analysis.AnalysisWorker.schedule(this@PrismApp) }
            // Bring your history: the daily look at whether a fresh Spotify or Takeout download is due (only once one
            // was imported; a restored backup brings the dates with it).
            runCatching { com.prism.music.data.imports.ImportReminders.schedule(this@PrismApp) }
            // SoundProof AI music filter: daily dump sync and lazy index warm-up when enabled.
            val spOn = container.settings.current.soundProof.enabled
            runCatching { com.prism.music.data.soundproof.SoundProofSyncWorker.schedule(this@PrismApp, spOn) }
            if (spOn) runCatching { container.soundProof.warm() }
        }
        // The family door: another Prism app, if there is one, hears when the rows it shows change.
        runCatching { com.prism.music.family.DoorLists.watch(container) }
        com.prism.music.ui.components.onArtPalette = { url, palette -> com.prism.music.family.DoorNow.palette(this, url, palette) }
        // YouTube Music (live), 1.8.1: its job only while signed in and turned on; signing out stops it (read from its
        // preferences, so nothing is built for the many who never turn it on).
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            var was: Boolean? = null
            container.settings.flow.map { it.isLoggedIn }.distinctUntilChanged().collect { signedIn ->
                runCatching {
                    com.prism.music.data.imports.YouTubeLive.signInChanged(
                        this@PrismApp, signedIn, was, com.prism.music.data.imports.YouTubeLiveWorker.Jobs(this@PrismApp),
                    )
                }
                was = signedIn
            }
        }
        // plan-sync 1a: the account's likes and playlists read again when Prism comes back to the front (at most every five
        // minutes), and every hour in the background while signed in (not on a TV); signing out stops the job.
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            container.prismOpened.collect { runCatching { container.library.pullOnReturn() } }
        }
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            container.settings.flow.map { it.isLoggedIn }.distinctUntilChanged().collect { signedIn ->
                runCatching {
                    com.prism.music.data.AccountPullWorker.keepScheduled(
                        signedIn, container.isTv, com.prism.music.data.AccountPullWorker.AppJobs(this@PrismApp),
                    )
                }
            }
        }
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.delay(45_000)
            container.quietNetwork()
            runCatching { container.rewind.freezeLastYear() }
        }
        // Scrobbles made offline go to Last.fm once the phone is back online (#133).
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (!container.lastFm.available) return@launch
            container.network.online.collect { online -> if (online && container.lastFm.user.value != null) runCatching { container.lastFm.flush() } }
        }
        // A restored backup's settings (since 1.7.8 kept as values beside the store) go in at once, before Home shows.
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { container.backup.applyRestoredSettings() } }
        // Persistent media controls (1.8.5): when they're on, the playback service runs even with nothing playing, so
        // the card is there from the start (and after Prism is closed).
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            container.settings.flow.map { it.persistent.controls }.distinctUntilChanged().collect { on ->
                if (on) runCatching {
                    startService(android.content.Intent(this@PrismApp, com.prism.music.playback.PlaybackServices.target(this@PrismApp)))
                }
            }
        }
        // Downloads a restore left waiting carry on once the first screen is up (the download manager's calls go on the
        // main thread).
        container.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
            kotlinx.coroutines.delay(1_500)
            runCatching { container.backup.resumeDownloads() }
        }
        // Diagnostics also watch the screen's thread (1.7.4, #100): work that holds it up long enough to drop frames is
        // logged with where it was. The test copy (".dev") also says so in logcat (PrismStall).
        com.prism.music.playback.AudioDiagnostics.init(this)
        // A restart for a language change, said once the log is on (the playback service turns it on as it starts).
        container.scope.launch {
            kotlinx.coroutines.delay(10_000)
            if (com.prism.music.playback.AudioDiagnostics.enabled) AppLanguage.takeRestartNote(this@PrismApp)
                ?.let { com.prism.music.playback.AudioDiagnostics.log("language", "Prism restarted for a language change at $it") }
        }
        // How the last run ended, when it wasn't a Java crash (killed for memory, ANR, native crash: #103), off the
        // main thread (an ANR's trace can be large).
        container.scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { CrashLog.recordExits(this@PrismApp) } }
        com.prism.music.playback.MainThreadWatch.toLogcat = BuildConfig.APPLICATION_ID.endsWith(".dev")
        container.scope.launch {
            container.settings.flow.map { it.audioDiagnostics }.distinctUntilChanged().collectLatest { on ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { com.prism.music.playback.MainThreadWatch.setEnabled(on) }
                // And what Prism's memory is made of, every half minute (#103/#134: the phone closed Prism with gigabytes
                // in use, and the kind that grew says where to look). Only while a screen is up or music plays: idle in
                // the background, the line every half minute only woke the phone to say nothing had changed.
                if (on) kotlinx.coroutines.flow.combine(
                    container.visible, container.player.isPlaying, container.player.buffering,
                ) { shown, playing, buffering -> shown || playing || buffering }.distinctUntilChanged().collectLatest { active ->
                    if (active) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        DataLine.start(container.dataUse)
                        var turn = 0
                        while (true) {
                            runCatching { com.prism.music.playback.AudioDiagnostics.log("memory", MemoryLine.now()) }
                            // Every 5 minutes, what the network brought and for what (#845).
                            if (++turn % 10 == 0) runCatching { DataLine.next(container.dataUse)?.let { com.prism.music.playback.AudioDiagnostics.log("data", it) } }
                            kotlinx.coroutines.delay(30_000)
                        }
                    }
                }
            }
        }
        // A lyrics save into a music file that Prism closing cut short is put right (#16).
        if (java.io.File(filesDir, "lyrics-tags").list()?.isNotEmpty() == true) {
            container.scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { container.lyricsToFiles.recover() } }
        }
        // Debug builds: song ids pushed to …/files/scan_list.txt are scanned (tempo, loudness, key) and logged under
        // PrismMix, for tuning the analysis on real songs (with mix_dump there too, their decoded audio is kept).
        if (BuildConfig.DEBUG) getExternalFilesDir(null)?.let { java.io.File(it, "scan_list.txt") }?.takeIf { it.isFile }?.let { list ->
            container.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                for (id in list.readLines().map { it.trim() }.filter { it.isNotEmpty() }) {
                    runCatching { container.mixTempo.measure(id, network = true, edges = true, key = true) }
                }
                android.util.Log.i("PrismMix", "scan list done")
                list.delete()
            }
        }
        // Debug builds: renderers by description address, one per line in …/files/connect_renderer.txt, for casting to a
        // pretend one on a PC through adb (SSDP doesn't cross it); see SimulatedRendererTest.castFromThePhone. A
        // "googlecast://host:port" line adds a Google Cast device the same way (GoogleCastTest.castFromThePhone).
        if (BuildConfig.DEBUG) getExternalFilesDir(null)?.let { java.io.File(it, "connect_renderer.txt") }?.takeIf { it.isFile }?.let { f ->
            f.readLines().map { it.trim() }.filter { it.startsWith("http://") || it.startsWith("googlecast://") }.forEach { container.cast.addByLocation(it) }
        }
    }
}

val Context.container: AppContainer get() = (applicationContext as PrismApp).container

/**
 * #845: the diagnostics' line of what the network brought since the last one ([DataUse]), beside what Android counted for
 * Prism in that time: all of it, headers, encryption and web pages (sign-in) too, so what [DataUse] doesn't see shows.
 */
internal object DataLine {
    private var phoneAt = -1L

    private fun phone() = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid())

    /** The log begins: what came before it isn't in its first line ([DataUse.total] has it). */
    @Synchronized fun start(use: DataUse) { phoneAt = phone(); use.sinceLast() }

    @Synchronized fun next(use: DataUse): String? {
        val now = phone()
        val phone = if (now >= 0 && phoneAt in 0..now) DataUse.size(now - phoneAt) else "unknown"
        phoneAt = now
        return use.sinceLast()?.let { "$it; Android counted $phone" }
    }
}

/** One line of what this process's memory is made of, for diagnostics (in MB, as Android's own meminfo counts it). */
internal object MemoryLine {
    fun now(): String {
        val mi = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
        fun mb(stat: String) = (mi.getMemoryStat(stat)?.toLongOrNull() ?: 0L) / 1024
        val threads = java.io.File("/proc/self/task").list()?.size ?: Thread.activeCount()
        val rt = Runtime.getRuntime()
        return "total ${mb("summary.total-pss")} MB (Java ${mb("summary.java-heap")}, native ${mb("summary.native-heap")}, " +
            "graphics ${mb("summary.graphics")}, code ${mb("summary.code")}, other ${mb("summary.private-other")}, swapped ${mb("summary.total-swap")}); " +
            "Java heap ${(rt.totalMemory() - rt.freeMemory()) / 1_048_576} of ${rt.maxMemory() / 1_048_576} MB; $threads threads; " +
            "processor since the last line ${cpuShare()}"
    }

    private var cpuAt = 0L
    private var wallAt = 0L

    /** Prism's whole process, as a share of one core (#373: Android closes a background app for this figure). */
    @Synchronized private fun cpuShare(): String {
        val cpu = android.os.Process.getElapsedCpuTime()
        val wall = android.os.SystemClock.elapsedRealtime()
        val share = if (wallAt > 0 && wall > wallAt) "${(cpu - cpuAt) * 100 / (wall - wallAt)}% of a core" else "not known yet"
        cpuAt = cpu; wallAt = wall
        return share
    }
}

/** Hand-rolled dependency graph; everything lives for the app process. */
@OptIn(UnstableApi::class)
class AppContainer(val app: Application) {
    private val scopeHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        android.util.Log.e("PrismScope", "Uncaught coroutine exception", e)
        CrashLog.record(app, Thread.currentThread(), e)
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + scopeHandler)
    /** Durable "was this scan actually running?" records, kept outside the databases and outside backups. */
    val scanCheckpoints = com.prism.music.data.scan.ScanCheckpointStore(File(app.filesDir, com.prism.music.data.scan.ScanCheckpointStore.DIR))

    /** One of Prism's screens is showing (an activity is started); set by [PrismApp]. */
    val visible = MutableStateFlow(false)

    /**
     * The full player is up and its screen resumed, nothing of Prism's own over it ([com.prism.music.ui.player.TellsPlayerInSight]:
     * the phone's player in [MainActivity], the TV's player page); [playerInSight] adds whether the screen is on.
     */
    val playerShown = MutableStateFlow(false)
    /** The player screens seen now, each by its owner: an activity made anew overlaps the one it takes over from. */
    private val playersSeen = HashSet<Any>()

    /** A player screen ([owner]) is seen, or no longer; [playerShown] holds while any of them is. */
    fun playerSeen(owner: Any, seen: Boolean) = synchronized(playersSeen) {
        if (seen) playersSeen += owner else playersSeen -= owner
        playerShown.value = playersSeen.isNotEmpty()
    }

    /**
     * #845 (A16, third reading): someone can see the player: Prism on screen (the screen is on) with its full player up.
     * Canvas loops for the songs ahead and music videos' sync measures wait for it: with the player closed and the
     * screen off they came to 38 MB an hour nobody saw. A download's loop ("Save with downloads") doesn't wait.
     */
    fun playerInSight(): Boolean = visible.value && playerShown.value

    /** A music video's picture is seen: the playback service says so ([com.prism.music.playback.PictureSight]). */
    val pictureSeen = MutableStateFlow(false)
    /** Lyrics are shown somewhere besides the player: over other apps, in the car, on the lock screen, the web remote. */
    val lyricsShown = MutableStateFlow(false)
    private val lyricsSeenBy = HashSet<Any>()

    /** A place that shows the playing song's lyrics ([owner]) does so now, or no longer; [lyricsShown] holds while any does. */
    fun lyricsSeen(owner: Any, seen: Boolean) = synchronized(lyricsSeenBy) {
        if (seen) lyricsSeenBy += owner else lyricsSeenBy -= owner
        lyricsShown.value = lyricsSeenBy.isNotEmpty()
    }

    /**
     * #845: whether how far the playing video runs behind its song is of use to anyone now: the player is seen (the video,
     * a Canvas made from it, or the lyrics), or the picture or the lyrics are somewhere else. Else it isn't measured.
     */
    fun syncWanted(): Boolean = playerInSight() || pictureSeen.value || lyricsShown.value
    /** [syncWanted], followed. */
    val syncWantedNow: kotlinx.coroutines.flow.Flow<Boolean> =
        kotlinx.coroutines.flow.combine(visible, playerShown, pictureSeen, lyricsShown) { _, _, _, _ -> syncWanted() }

    /** Prism's own screen ([MainActivity]) was just opened: floating lyrics' Close ends there (not at the lock screen's player). */
    val prismOpened = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * Runs [work] off the main thread once the first screen has had a chance to draw. [PrismApp] sets [visible] in
     * onStart, which is after the activity's onCreate (where the startup calls come from) has laid out its content,
     * so waiting for it puts the work behind the first frame. The wait is bounded: work asked for with no activity
     * still always runs. Used by the library sync and the local-music / lossless scans, none of which the first frame
     * needs.
     *
     * Asked while a screen is already up (a pull-to-refresh, a sign-in, a handoff), there is no first frame to spare
     * and [work] runs at once. The returned job says when it is over.
     */
    internal fun afterFirstFrame(work: suspend () -> Unit): Job = scope.launch(Dispatchers.IO) {
        if (visible.value) {
            work()
            return@launch
        }
        kotlinx.coroutines.withTimeoutOrNull(FIRST_FRAME_WAIT_MS) { visible.first { it } }
        delay(FIRST_FRAME_SETTLE_MS)
        work()
    }

    /**
     * Runs [work] off the main thread once one of Prism's screens is showing, as [afterFirstFrame] does, but with no
     * time limit: in a process started without a screen (a scheduled job, the playback service, a widget) it waits for
     * one to open, and never runs if none does. For upkeep only the screens need (the phone's music files read and
     * watched, one-off migrations); what a job needs off-screen it asks for itself.
     */
    internal fun whenOnScreen(work: suspend () -> Unit): Job = scope.launch(Dispatchers.IO) {
        if (!visible.value) {
            visible.first { it }
            delay(FIRST_FRAME_SETTLE_MS)
        }
        work()
    }

    /**
     * Shows Android's notification prompt (set by the activity on screen). It isn't asked at start-up any more, with
     * nothing on screen to say why: the tour's "Stay in the loop" step asks, or else the first download does.
     */
    @Volatile var notificationPrompt: (() -> Unit)? = null

    /**
     * Whether Prism had been set up before this run (welcome screen done, or signed in): the tour greets a new listener
     * and someone updating differently. Set once, when the activity first starts.
     */
    @Volatile var returningUser: Boolean? = null

    /** 1.9.1: whether this run started on the first run's set-up (`FirstRunSetup`). Set once, with [returningUser]. */
    @Volatile var setUpDue: Boolean? = null

    /**
     * Asks for notifications once ever, when Prism may not post them yet and is on screen to ask. Never over a coach tour
     * (1.8.8: First steps' like downloads the song, and Android's prompt covered the next step); not marked asked then,
     * so a later download asks.
     */
    fun askNotifications() {
        if (android.os.Build.VERSION.SDK_INT < 33 || com.prism.music.data.Notifications.allowed(app)) return
        if (com.prism.music.ui.tour.TourAnchors.running) return
        val prefs = app.getSharedPreferences("prompts", android.content.Context.MODE_PRIVATE)
        if (prefs.getBoolean("notifications_asked", false)) return
        val prompt = notificationPrompt ?: return
        prefs.edit().putBoolean("notifications_asked", true).apply()
        prompt()
    }
    val settings = SettingsRepository(app, scope)
    /** The sleep timer's menu choices (time, BPM limit, finish current song, volume), kept apart from a running session. */
    val sleepPrefs = com.prism.music.data.prefs.SleepTimerPrefs(app)
    /** Looks (1.7.3): saved, Prism's own and shared looks, Undo for look changes, the day / night schedule. */
    val looks = com.prism.music.data.looks.LookStore(app, settings, scope)
    /** "Same look in all Prism apps" (the family door): idle until another Prism app is installed. */
    val familyLooks by lazy { com.prism.music.family.FamilyLooks(app, com.prism.music.family.PrismLookSide(settings, looks), visible, scope) }
    /** Looks people shared on GitHub (themes/ in Prism's repository), fetched only when the listener opens the list. */
    val lookGallery by lazy { com.prism.music.data.looks.LookGallery(http, java.io.File(app.filesDir, "looks"), { settings.lookKinds }) }
    /** "Customize this" (1.7.3): with it on, the mini player, tab bar, player and Home's sections open their own settings. */
    val customizing = MutableStateFlow(false)

    val dataUsage: com.prism.music.data.DataUsageTracker by lazy {
        com.prism.music.data.DataUsageTracker(
            context = app,
            prefs = app.getSharedPreferences("data_usage", android.content.Context.MODE_PRIVATE),
            isMetered = { network.metered.value },
            getCapMb = { settings.current.mobileDataCapMb },
            getResetDay = { settings.current.capResetDay },
            getCapAction = { settings.current.capAction },
            getDataSaver = { settings.current.dataSaver },
            getOfflineFirstMobile = { settings.current.offlineFirstMobile },
            getDataSaverByCap = { settings.current.dataSaverByCap },
            setDataSaver = { settings.setDataSaver(it) },
            setOfflineFirstMobile = { settings.setOfflineFirstMobile(it) },
            setDataSaverByCap = { settings.setDataSaverByCap(it) },
        )
    }

    private fun usageEventListener(fixed: com.prism.music.data.UsageCategory? = null): okhttp3.EventListener.Factory =
        okhttp3.EventListener.Factory {
            object : okhttp3.EventListener() {
                override fun responseBodyEnd(call: okhttp3.Call, byteCount: Long) {
                    if (byteCount > 0L) {
                        val cat = fixed ?: com.prism.music.data.DataUsageLogic.categorizeUrl(call.request().url.toString())
                        dataUsage.record(cat, byteCount)
                    }
                }
            }
        }

    /** #845: the bytes each kind of request brought, for the diagnostics log only. */
    val dataUse = DataUse()
    val network = com.prism.music.data.NetworkState(app, initialOffline = settings.current.behavior.offlineMode)
        .also { n -> dataUse.metered = { n.metered.value } }
    init {
        scope.launch {
            var wasOffline = network.isOfflineMode()
            settings.flow.map { it.behavior.offlineMode }.distinctUntilChanged().collect { on ->
                network.setOfflineMode(on)
                if (wasOffline && !on) scope.launch(Dispatchers.IO) { runCatching { resumeWaitingWork() } }
                wasOffline = on
            }
        }
    }

    /** Re-enqueues one-time background work that exited early while Offline mode was on, only when items are waiting. */
    internal suspend fun resumeWaitingWork() {
        if (network.isOfflineMode()) return
        if (db.recognitions().pending().isNotEmpty()) {
            com.prism.music.data.recognize.RecognitionWorker.schedule(app)
        }
        val week = System.currentTimeMillis() - 7L * 86_400_000L
        if (db.imports().toMatchCount(week) > 0) {
            val mobile = app.getSharedPreferences(com.prism.music.data.imports.HistoryImports.PREFS, android.content.Context.MODE_PRIVATE)
                .getBoolean("match_on_mobile", false)
            com.prism.music.data.imports.ImportMatchWorker.enqueue(app, mobile)
        }
    }

    /** The time for a party by link: the dates of YouTube's answers put a wrong clock right (nothing is asked for it). */
    val networkTime = com.prism.music.playback.together.NetworkTime(System::currentTimeMillis, android.os.SystemClock::elapsedRealtime)

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .eventListenerFactory(usageEventListener())
        .addInterceptor(com.prism.music.data.OfflineMode.Interceptor { network.isOfflineMode() })
        .addNetworkInterceptor(com.prism.music.data.OfflineMode.Interceptor { network.isOfflineMode() })
        .apply { TestHooks.network?.let(::addInterceptor) }
        .addNetworkInterceptor(dataUse)
        .addNetworkInterceptor(networkTime)
        // A redirect to another host is answered without the first host's credentials: OkHttp drops Authorization itself,
        // but not a Cookie header set by hand (InnerTube's sign-in).
        .addNetworkInterceptor { chain ->
            val first = chain.call().request()
            val request = chain.request()
            if (request.url.host == first.url.host && request.url.port == first.url.port && request.url.scheme == first.url.scheme) {
                chain.proceed(request)
            } else {
                chain.proceed(
                    request.newBuilder()
                        .removeHeader("Cookie").removeHeader("Authorization").removeHeader("X-Goog-AuthUser")
                        .build(),
                )
            }
        }
        .build()
    /**
     * googlevideo's links. 1.8.7 (#408): each fetch notes its connection's address family (never the address), the
     * resolver hears how each link fared, and links asked for over IPv4 only are fetched over IPv4 only too.
     */
    internal val streamHttp: OkHttpClient = run {
        val chunks = http.newBuilder().addNetworkInterceptor(com.prism.music.data.stream.NetFamily.Tag).build()
        val ipv4 = chunks.newBuilder().dns(com.prism.music.data.stream.Ipv4OnlyDns()).build()
        val watch = com.prism.music.data.stream.StreamWatch { url, code, family -> resolverMade?.fetched(url, code, family) }
        http.newBuilder()
            .addInterceptor(YouTubeStreamInterceptor(chunks, ipv4Client = ipv4, watch = watch, refusedChunk = com.prism.music.data.stream.Media3RefusedChunk))
            .addNetworkInterceptor(com.prism.music.data.stream.NetFamily.Tag)
            .build()
    }

    /** The resolver once it's made: a fetch before then (a Canvas clip) has nothing to tell it, and doesn't make it. */
    @Volatile private var resolverMade: StreamResolver? = null

    val innerTube = InnerTube(http, { settings.current }, settings::setVisitorData)
    val ytm = YouTubeMusic(
        innerTube,
        songsEverywhere = { settings.current.let { it.radioSongsOnly && it.songsEverywhere } },
        onPairs = { pairs ->
            pairs.forEach { (song, video) -> queue.counterparts[song.id] = video }
            plays.learnAll(pairs.map { (song, video) -> video to song }, com.prism.music.data.meta.PairSource.ALBUM_PAGE)
        },
    ).apply { moodsCache = com.prism.music.data.MoodsCache(app.filesDir) }
    val db = PrismDatabase.build(app)
    /** Versions of songs the listener picked to hear instead (1.7.9, "Play a different version"). */
    val versions = com.prism.music.data.SongVersions(app.getSharedPreferences("song_versions", android.content.Context.MODE_PRIVATE))
    /** The music videos lists show as their song ("Update music videos"), kept here so covers don't change while scrolling. */
    val videoListSongs = com.prism.music.data.VideoListSongs(app)
    /** Configurable duplicate-song hiding: cached fingerprints, pairwise decisions and the manual scan. Lazy so nothing is read before it is needed. */
    private val dedupLazy = lazy { com.prism.music.data.dedup.DedupManager(this, settings, scope) }
    val dedup get() = dedupLazy.value
    internal fun checkpointDedup() { if (dedupLazy.isInitialized()) dedupLazy.value.checkpoint() }
    /** 1.8.5: the tracks snoozed out of automatic queues, and until when. */
    val snoozes by lazy { com.prism.music.data.SnoozeStore(app) }
    /** 1.8.7 §3.2: what plays for each row, one answer for playback, downloads, covers, history and lyrics. */
    val plays = com.prism.music.data.meta.PlaysAs(com.prism.music.data.meta.PlaysAs.fileIn(app.filesDir), scope, pickOf = { versions.picks.value[it] })
    val streams by lazy { StreamResolver(app, http, settings, innerTube).apply { versionOf = versions::streamedOf; resolverMade = this } }
    val translator = com.prism.music.data.lyrics.LyricsTranslator(http.countedAs(DataKind.LYRICS), File(app.filesDir, "translations"))
    /** Artist pages' Wikipedia bios (1.8.2), kept with the artist pages. Asks nothing unless that switch is on. */
    val artistBios by lazy {
        val wikipedia = com.prism.music.data.WikipediaBios(http, "Prism/${BuildConfig.VERSION_NAME} (https://github.com/Yigder/Prism)")
        com.prism.music.data.ArtistBios(File(app.filesDir, "offline/bios"), wikipedia::find)
    }
    /** Covers kept on the phone for downloads and the library, so they show offline. */
    val artwork = com.prism.music.data.ArtworkStore(app, http.countedAs(DataKind.COVERS)) { quietNetwork() }
    /** When songs were first seen in each YouTube Music playlist, for Library → Songs' "Date added". */
    val playlistAdded = com.prism.music.data.PlaylistAdded(app)
    init {
        com.prism.music.data.PlaylistMembership.onAdded = { id, ids -> playlistAdded.noteAdded(id, ids) }
        com.prism.music.data.PlaylistMembership.onRemoved = { id, ids -> playlistAdded.noteRemoved(id, ids) }
    }
    /** The library's lists and opened playlists and albums, kept so they open offline. */
    val offline = com.prism.music.data.OfflineLibrary(app, playlistAdded)
    /** The music the listener uploaded to YouTube Music (Library → Uploads). */
    val uploads by lazy { com.prism.music.data.Uploads(this) }
    /** The last Home, shown at once at the next start while the new one loads (#126). */
    val homeCache = com.prism.music.data.HomeCache(app.filesDir)
    /** Albums and playlists played lately (Home's Recently played, #196). */
    val recentCollections by lazy { com.prism.music.data.RecentCollections(app) }
    /** Last.fm scrobbling, when the listener connects their account (#133). */
    val lastFm by lazy { com.prism.music.data.lastfm.LastFm(app, http, scope, paused = { dataSaving() }) }
    /** Per-song lyrics synced by the listener on this phone (1.8.9, S1). */
    val userLyrics = com.prism.music.data.lyrics.UserLyricsStore(File(app.filesDir, com.prism.music.data.lyrics.UserLyricsStore.DIR))
    val lyrics = LyricsRepository(http.countedAs(DataKind.LYRICS), com.prism.music.data.lyrics.LyricsDaoCache(db.lyrics()), ytm) { settings.current }.apply {
        versionNames = { com.prism.music.data.SongVersions.shared?.lyricsNames(it) }
        choices = app.getSharedPreferences("lyrics_choice", android.content.Context.MODE_PRIVATE).asStore()
        searchNames = app.getSharedPreferences("lyrics_search_as", android.content.Context.MODE_PRIVATE).asStore()
        wordShifts = app.getSharedPreferences("lyrics_word_shift", android.content.Context.MODE_PRIVATE).asStore()
        userLyrics = this@AppContainer.userLyrics
        // I122: Downloads' lyric counts, worked out once per song and kept.
        levelCache = app.getSharedPreferences("lyrics_level", android.content.Context.MODE_PRIVATE).asStore()
        rowStamps = { db.lyricsStamps().all() }
        online = { network.isOnline() }
        // #344: the same files "Save lyrics into your music files" writes to, read only once they're switched on.
        val files = com.prism.music.data.local.EmbeddedLyricsFiles(app) { s ->
            if (s.isLocal) localMusic.uriFor(s.id) else localLossless.match(s)?.uri
        }
        fileLyrics = { s -> if (settings.current.behavior.embeddedLyrics) files.lyricsOf(s) else null }
        // Generated word timings are an overlay on whatever the source gave, never a replacement for its text.
        enhancement = { s, l -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { enhance.overlay(s, l) } }
    }
    /** Search by a line of the lyrics, from the box itself (1.7.6). */
    val lyricSearch = com.prism.music.data.lyrics.LyricSearch(http.countedAs(DataKind.LYRICS), ytm, db.lyricsSearch(), db.songs(), lyrics::textLines)
    /** The listener's own artist, album and genre on songs (1.8.3), shown everywhere without changing the file. */
    val metadata = com.prism.music.data.SongMetadata(app)
    val meta = MetaRepository(http, db.meta(), metadata::genreOf, { dataSaving() }, metered = network.metered)
    private val spotifyAuthPrefs by lazy {
        app.getSharedPreferences(com.prism.music.data.spotify.SpotifyStore.AUTH_PREFS, android.content.Context.MODE_PRIVATE).also {
            com.prism.music.data.spotify.SpotifySessionNow.watch(it)
        }
    }
    /** Spotify's canvas through the session's reads; built on the first ask. */
    private val spotifyCanvasFinder by lazy { com.prism.music.data.spotify.SpotifyCanvas { op, vars -> spotify.web.read(op, vars) } }
    /** Artwork fetches (Coil): always counted under [com.prism.music.data.UsageCategory.ARTWORK]. */
    val artworkHttp: OkHttpClient = http.newBuilder().eventListenerFactory(usageEventListener(com.prism.music.data.UsageCategory.ARTWORK)).build()
    /** Canvas fetches: always counted under [com.prism.music.data.UsageCategory.CANVAS]. */
    private val canvasHttp: OkHttpClient = http.countedAs(DataKind.VIDEO).newBuilder().eventListenerFactory(usageEventListener(com.prism.music.data.UsageCategory.CANVAS)).build()

    val canvas = com.prism.music.data.canvas.CanvasRepository(canvasHttp).apply {
        hiddenPrefs = app.getSharedPreferences("canvas_hidden", android.content.Context.MODE_PRIVATE)
        savedPrefs = app.getSharedPreferences("canvas_saved", android.content.Context.MODE_PRIVATE)
        useIndex(File(app.filesDir, "canvas_index.json"))
        // 1.8.7.6, "Spotify's canvas first": asked only with its switch on and the Spotify connection the web-player
        // session (read from its file alone: nothing is built or unsealed for it), whatever Prism's own two Canvas
        // switches say; Performance mode pauses it (the settings used read it as off).
        prismCovers = { com.prism.music.data.canvas.prismCoversOn(settings.current) }
        spotify = com.prism.music.data.canvas.SpotifyCanvasSource(
            CoroutineScope(scope.coroutineContext + Dispatchers.IO),
            enabled = {
                com.prism.music.data.canvas.spotifyCanvasOn(settings.current, com.prism.music.data.spotify.SpotifyStore.sessionIn(spotifyAuthPrefs))
            },
            finder = { spotifyCanvasFinder },
            quietUntil = { this@AppContainer.spotify.web.quietUntil },
            file = File(app.filesDir, "spotify_canvas.json"),
            log = { com.prism.music.playback.AudioDiagnostics.log("spotify", it) },
        )
    }
    init {
        // Whether the session sign-in is on, for the rows and search lines that show only then (read off the main thread).
        scope.launch(Dispatchers.IO) { com.prism.music.data.spotify.SpotifySessionNow.watch(spotifyAuthPrefs) }
    }
    val videoSync by lazy { com.prism.music.playback.VideoSync(app, streamHttp, streams, scope) }
    /** Songs' tempo and edges, for Mix, and their loudness, for normalization. */
    private val mixTempoMade = lazy {
        // Phones with few cores (or little memory, or Performance mode on): scans make way while the listener scrolls (#343).
        val slow = com.prism.music.playback.MixTempo.isSlowPhone(Runtime.getRuntime().availableProcessors(), com.prism.music.data.DevicePower.mayBeSlow(app), false)
        com.prism.music.playback.MixTempo.slowPhone = { slow || settings.current.performanceMode }
        com.prism.music.playback.MixTempo(app, streamHttp, streams, ::audioOnPhone, { yieldToPlaying(null) }, { player.isPlaying.value }, waves, traits, analysis,
            buffering = { player.buffering.value }, saveAhead = ::saveForScan, onPhone = ::availableOffline)
    }
    val mixTempo by mixTempoMade
    /**
     * The sound analysis (docs/audio-analysis.md): descriptors, machine tags, the sleep score and the audio similarity
     * autoplay reads; filled by the song scan, the daily job ([com.prism.music.analysis.AnalysisWorker]) and the listener.
     */
    val analysis by lazy {
        com.prism.music.analysis.AnalysisStore(
            db.analysis(), models, { settings.current.behavior.analysis }, scope,
            makeTagger = { com.prism.music.analysis.AnalysisStore.yamnet(models) },
            normalizeTarget = { if (playsAtOneLevel()) settings.current.sound.normalizeTarget.toFloat() else null },
        )
    }
    /** Whether the player brings every song to one level (Normalize; album mode too), so a master's own level is undone. */
    fun playsAtOneLevel(): Boolean = settings.current.normalize || settings.current.sound.normalizeAlbums
    /** What's measured of songs (tempo, key, loudness, energy), in one table that smart playlists filter on (1.8.3). */
    val traits by lazy { com.prism.music.data.TraitsStore(db.traits(), scope) }
    /** Songs' loudness outlines, for the waveform progress bar (made by the song scan). */
    val waves by lazy { com.prism.music.data.SongWaves(app) }

    /**
     * #845: at Low, a song further up the queue (on screen) was fetched twice, its smallest file to measure it and the
     * player's, as small, to play. There it's saved whole as the player streams it, and measured and played from that one
     * copy. (The songs the player streams now and next are never saved here: the player has them open, and their scans
     * wait for its copy, [com.prism.music.playback.MixTempo.measure].) The scan has made sure the network may be used, and
     * has waited for the playing song. Blocking. Broken off part-way, the rest comes another time, never the other file on
     * top; nor does it when it's stopped, whether or not anything had come yet.
     */
    private fun saveForScan(fetch: com.prism.music.playback.MixTempo.Fetch): com.prism.music.playback.MixTempo.Saved {
        val id = fetch.id
        val sizes = runCatching { streams.resolve(id).contentLength to streams.analysisAudio(id).contentLength }.getOrNull()
        if (fetch.stopped) return com.prism.music.playback.MixTempo.Saved.STOPPED
        if (sizes == null || !com.prism.music.playback.MixTempo.oneCopyDoes(sizes.first, sizes.second)) return com.prism.music.playback.MixTempo.Saved.NOT_SUITED
        fun saved() = playerCache.getCachedBytes(songCacheKey(id), 0, Long.MAX_VALUE)
        val before = saved()
        warmUp(id, whole = true, cellular = true, waited = true) { w -> fetch.stopsWith(w::cancel) }
        return when {
            fetch.stopped -> com.prism.music.playback.MixTempo.Saved.STOPPED
            saved() > before -> com.prism.music.playback.MixTempo.Saved.SAVED
            else -> com.prism.music.playback.MixTempo.Saved.NOT_SUITED
        }
    }

    /**
     * #845: song [id] became the player's own to fetch (playing or next): what the queue's scan was fetching of it stops
     * at once (what's saved of it stays), or it would come twice ([com.prism.music.playback.MixTempo.letGo]).
     */
    fun stopSavingAhead(id: String) { if (mixTempoMade.isInitialized()) mixTempo.letGo(id) }

    /**
     * Where the form actually heard ([formId]: a song, its music video, the version picked for it, a file on the phone)
     * is on the phone, for scanning it without the network: a local file as it is; a download or a song cached whole,
     * copied out of its cache into [scratch]. Null when it isn't all here.
     *
     * [songId] is the queue's song the form plays for. A picked version is cached under its own id (its own bytes, never
     * the song's: [songCacheKey]) and its download is the song's, fetched again as the version when it was picked, so
     * that one is the form's bytes too. A video's audio is its own recording (its intro, its outro), so nothing else
     * falls back to the song.
     */
    internal fun audioOnPhone(formId: String, songId: String, scratch: File): android.net.Uri? {
        cachedAudio(formId, scratch)?.let { return it }
        if (formId == songId || versions.streamedOf(songId) != formId) return null
        return cachedAudio(songId, scratch)
    }

    /**
     * The form [formId]'s audio as the PC's library sync sends it (called off the main thread): a file, a finished
     * download, or a song cached whole. Unlike [audioOnPhone], a download or cache is **not** copied into a scratch
     * file: the sync opens the cache directly at the offset it needs (one read instead of a write and two reads).
     * Null when the form isn't all here.
     */
    internal fun pcAudioLocation(formId: String, songId: String): PcAudioLocation? {
        cachedLocation(formId)?.let { return it }
        if (formId == songId || versions.streamedOf(songId) != formId) return null
        return cachedLocation(songId)
    }

    private fun cachedLocation(id: String): PcAudioLocation? {
        if (id.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX))
            return localMusic.uriFor(id)?.let { PcAudioLocation.File(it) }
        versions.fileOf(id)?.let(localMusic::uriFor)?.let { return PcAudioLocation.File(it) }
        localLossless.matched[id]?.takeIf { it.uri !in localLossless.unplayable }?.let { return PcAudioLocation.File(it.uri) }
        if (downloads.isDownloaded(id)) cachedIn(downloadCache, id)?.let { return it }
        if (!playerCache.fullyCached(songCacheKey(id), 0, C.LENGTH_UNSET.toLong())) return null
        return cachedIn(playerCache, songCacheKey(id))
    }

    private fun cachedIn(cache: Cache, key: String): PcAudioLocation? {
        // A cache's content length is what the sync sends as the form's size; a cache without that metadata (a
        // DownloadManager download may record none) still knows how many bytes it holds.
        val meta = runCatching { ContentMetadata.getContentLength(cache.getContentMetadata(key)) }.getOrDefault(C.LENGTH_UNSET.toLong())
        val length = meta.takeIf { it > 0 } ?: runCatching { cache.getCachedBytes(key, 0, Long.MAX_VALUE) }.getOrDefault(0)
        return if (length > 0) PcAudioLocation.Cached(cache, key, length) else null
    }

    /**
     * [loc]'s bytes copied into [scratch] — the sync's last resort when the cache can't be read as a stream — or its
     * URI when it's a file already.
     */
    internal fun pcAudioFallback(loc: PcAudioLocation, scratch: File): android.net.Uri? = when (loc) {
        is PcAudioLocation.File -> loc.uri
        is PcAudioLocation.Cached -> copyCached(loc.cache, loc.key, scratch)
    }

    /**
     * The file on the phone matched to song [id] ([com.prism.music.data.local.LocalLossless.matched]): the player reads
     * that file for it ([PlaybackService.losslessFileFor]), so its own id ([formId]) is the recording heard — the id the
     * file is measured under. Null when none is matched, or the phone can't decode it (the stream plays that one).
     */
    private fun matchedFileId(id: String): String? {
        val track = localLossless.matched[id] ?: return null
        if (track.uri in localLossless.unplayable) return null
        // The files' ids are their MediaStore ids ([com.prism.music.data.local.LocalMusic]); a file without one isn't
        // one the library knows, so the song's own recording stands.
        val media = track.uri.lastPathSegment?.takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } } ?: return null
        return com.prism.music.data.model.Song.LOCAL_PREFIX + media
    }

    /**
     * The file on the phone [song] plays from, if any: local music, a file picked as its version, a lossless match, or
     * one of your own files. Also notes what Stats for nerds says about it ([streamDetails]).
     *
     * Called off the main thread while a long queue is built: matching (normalising titles and artists) every song of a
     * two-thousand-song queue on the main thread cost a 30 ms frame each time the rest of the queue joined.
     */
    fun localFileFor(song: com.prism.music.data.model.Song): android.net.Uri? {
        if (song.id.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX)) {
            val uri = localMusic.uriFor(song.id) ?: return null
            val format = localMusic.track(song.id)?.mime?.let(::fileFormatName)
            streamDetails[song.id] = ("On this phone" + (format?.let { " · $it" } ?: "")) to null
            return uri
        }
        // A file on the phone picked as this song's version (1.8.3, #243): played from the file, whatever the lossless
        // switches say. A file that's gone plays the song as usual.
        versions.fileOf(song.id)?.let { file ->
            (localMusic.track(file)?.uri ?: localMusic.uriFor(file).takeIf { !localMusic.scanned.value })?.let { uri ->
                val format = localMusic.track(file)?.mime?.let(::fileFormatName)
                streamDetails[song.id] = "Your file on this phone" + (format?.let { " · $it" } ?: "") to null
                return uri
            }
        }
        // Lossless files need lossless playback, as in 1.8.0; your own MP3/AAC/Ogg files (#314) need only their switch,
        // and give way to a lossless file of the same song ([com.prism.music.data.local.PlaySourceRule]).
        val kinds = com.prism.music.data.local.OwnFiles.kinds(settings.current)
        if (!kinds.any || song.isVideo) return null
        val track = localLossless.match(song, lossless = kinds.lossless, lossy = kinds.lossy) ?: return null
        streamDetails[song.id] = (if (track.lossy) com.prism.music.data.local.OwnFiles.source(track) else "Lossless · ${track.format} on this phone") to null
        return track.uri
    }

    /** [id]'s own audio on the phone (a file on the phone, its download, its whole-song cache), copied into [scratch]. */
    private fun cachedAudio(id: String, scratch: File): android.net.Uri? {
        if (id.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX)) return localMusic.uriFor(id)
        // A file on the phone picked to play in its place is its sound too.
        versions.fileOf(id)?.let(localMusic::uriFor)?.let { return it }
        // The phone's own file matched to it (OwnFiles, lossless sync): the file is what plays, so its bytes are the ones
        // to measure — a song backed by a file used to be measured by fetching its stream again.
        localLossless.matched[id]?.takeIf { it.uri !in localLossless.unplayable }?.let { return it.uri }
        // A finished download is the recording's own bytes here, and Downloads' own state says so — not the cache's
        // content-length metadata: a DownloadManager download records none (only [markWhole] writes it, for the song
        // cache), so asking the cache made every downloaded song look absent and its scan went to the network for the
        // whole song — data spent on bytes already on the phone, seconds a song in (the settings' "Measure songs now").
        if (downloads.isDownloaded(id)) {
            copyCached(downloadCache, id, scratch)?.let { return it }
        }
        // A song the player cached whole ([warmUp]): that cache keeps its length ([markWhole]), so it can be asked.
        if (!playerCache.fullyCached(songCacheKey(id), 0, C.LENGTH_UNSET.toLong())) return null
        return copyCached(playerCache, songCacheKey(id), scratch)
    }

    /** [key]'s bytes in [cache], the whole of them as the cache serves them, copied into [scratch]. Null on failure. */
    private fun copyCached(cache: Cache, key: String, scratch: File): android.net.Uri? = runCatching {
        val source = CacheDataSource(cache, null)
        source.open(DataSpec.Builder().setUri("prism://audio/$key").setKey(key).build())
        try {
            scratch.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = source.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    out.write(buf, 0, n)
                }
            }
        } finally { source.close() }
        android.net.Uri.fromFile(scratch)
    }.getOrNull()
    /**
     * What each form of a song plays at (1.1.3): its loudness as measured by the scan ([MixTempo]) or YouTube's figure,
     * keyed by the recording actually heard ([com.prism.music.playback.Loudness.formId]) — the song's, its music
     * video's, the version picked for it. The one reader of the `loudness` pref (its name unchanged: a restored backup
     * keeps the figures).
     */
    val loudnessIndex by lazy {
        com.prism.music.playback.Loudness(
            app.getSharedPreferences("loudness", android.content.Context.MODE_PRIVATE),
            measuredOf = { id -> mixTempo.loudness(id) },
            peakOf = { id -> mixTempo.peak(id) },
            measuredCurrentOf = { id -> mixTempo.loudnessCurrent(id) },
            pickedOf = { id -> versions.of(id) },
            fileMatchedId = { id -> matchedFileId(id) },
            soundFrom = soundFrom,
        )
    }
    /** Per-song lyric timing nudges, in ms (positive = lyrics earlier). Keyed by song id, plus ":video" in video mode. */
    val lyricOffsets: android.content.SharedPreferences = app.getSharedPreferences("lyric_offsets", android.content.Context.MODE_PRIVATE)

    init {
        // Misses may have been wrong (e.g. a provider was down): those past the day a look-up honours them go. Fresher
        // ones stay, so a start doesn't send every source the same questions again.
        scope.launch(Dispatchers.IO) { runCatching { db.lyrics().clearMisses() } }
    }
    val queue = QueueState()
    val nerdStats = MutableStateFlow(NerdStats())
    /** #519: Android refuses the effects the equalizer asks for (the playback service sets it; the Equalizer screen says so). */
    val eqRefused = MutableStateFlow(false)
    /** video id -> (source label, resolved stream) for the stats overlay */
    val streamDetails = ConcurrentHashMap<String, Pair<String, ResolvedStream?>>()
    /** song id -> the file its saved copy (Downloaded / Cached) came as, while that copy plays (1.8.7, #373). */
    private val copyFormats = ConcurrentHashMap<String, CachedFormat>()

    /**
     * Stats for nerds' line on where [songId]'s quality comes from: the saved copy that plays and its format, or Premium's
     * best held back by the mobile data quality. Null when there's nothing to say.
     */
    fun streamNote(songId: String): String? {
        val (source, s) = streamDetails[songId] ?: return null
        return com.prism.music.ui.player.streamQualityNote(source, s?.heldBack, copyFormats[songId])
    }
    @Volatile var onStreamResolved: ((String) -> Unit)? = null

    private val databaseProviderLazy = lazy {
        runCatching {
            val dbFile = app.getDatabasePath("exoplayer_internal.db")
            if (!File(dbFile.path + "-wal").exists()) {
                File(dbFile.path + "-shm").takeIf { it.exists() }?.delete()
            }
            if (dbFile.isFile && (!com.prism.music.data.BackupScans.isSqliteFile(dbFile) || !com.prism.music.data.BackupScans.isHealthy(dbFile))) {
                android.util.Log.w("PrismDownload", "Deleting corrupt exoplayer_internal.db before opening")
                listOf("", "-wal", "-shm", "-journal").forEach { File(dbFile.path + it).delete() }
            }
        }
        StandaloneDatabaseProvider(app)
    }
    val databaseProvider get() = databaseProviderLazy.value

    internal fun checkpointExoDb() {
        if (!databaseProviderLazy.isInitialized()) return
        runCatching {
            databaseProviderLazy.value.writableDatabase.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() }
        }
    }
    /** Bytes Smart Downloads' picks take up (kept current by [DownloadRepository]); the song cache has the rest of its space. */
    @Volatile var smartPickBytes = 0L
    /** The song cache keeps within Smart Downloads' space, less what its picks use. */
    val cacheEvictor by lazy {
        com.prism.music.download.SmartCacheEvictor(
            maxBytes = { (settings.current.offlineGb * 1_073_741_824.0).toLong() - smartPickBytes },
            favoured = { id -> runCatching { id in library.likedIds.value }.getOrDefault(false) },
            totalBytes = { (settings.current.offlineGb * 1_073_741_824.0).toLong() },
            // #535: on a TV box (8 GB in all) the song cache keeps to what the box can spare.
            roomCap = { used -> if (isTv) com.prism.music.data.TvCacheRoom.songCache(freeSpace(), used) else Long.MAX_VALUE },
        )
    }
    /** #535: a TV (Android TV / Google TV): the caches keep to [com.prism.music.data.TvCacheRoom]'s smaller rooms. */
    val isTv: Boolean by lazy { com.prism.music.ui.tv.TvDevice.isTv(app) }
    private val freeSpace by lazy { com.prism.music.data.TvCacheRoom.FreeSpace { app.cacheDir.usableSpace } }
    /** Recently played animated covers and loops together. */
    private val canvasRecentBytes: Long get() = if (isTv) com.prism.music.data.TvCacheRoom.CANVAS else 400L * 1024 * 1024
    val playerCache: SimpleCache by lazy {
        SimpleCache(File(app.cacheDir, "song_cache"), cacheEvictor, databaseProvider).also { playerCacheOpen = true }
    }
    /** Whether [playerCache] is open already: a composition asks [availableOffline], which must never open it itself. */
    @Volatile private var playerCacheOpen = false
    /** Shrinks the song cache to fit, after Smart Downloads' space or its picks changed. */
    fun trimSongCache(): kotlinx.coroutines.Job = scope.launch(Dispatchers.IO) { runCatching { cacheEvictor.trim(playerCache) } }
    internal fun warmPlayerCache() { runCatching { playerCache }.onSuccess { playerCacheOpen = true } }
    val downloadCache: SimpleCache by lazy {
        SimpleCache(File(app.filesDir, "downloads"), NoOpCacheEvictor(), databaseProvider)
    }

    val artistPrefs = com.prism.music.data.ArtistPrefs(app)
    /** The color picker's recent and starred colors. */
    val savedColors = com.prism.music.data.prefs.SavedColors(app)
    /** Where each podcast episode was left off. */
    val episodes = com.prism.music.data.EpisodeProgress(app)
    /** Podcasts added by their RSS feeds: on the phone, no YouTube (Podcasts → Add a podcast by RSS). */
    val rssPodcasts by lazy {
        com.prism.music.data.podcast.RssPodcasts(
            File(app.filesDir, com.prism.music.data.podcast.RssPodcasts.DIR),
            com.prism.music.data.podcast.RssGuard.feedClient(TestHooks.network),
        )
    }
    /**
     * What's downloaded, for screens: empty until [downloads] has started, then kept in step by it. Screens read these
     * rather than [downloads] itself, which reads the download index and cache from disk when first touched (1.7.8's
     * check: Home's first frame waited 3.4 s for it on a slow phone). Declared before [library], whose derived lists
     * depend on it; [downloads] starts in the background at launch.
     */
    val downloadState = kotlinx.coroutines.flow.MutableStateFlow<Map<String, com.prism.music.download.DownloadInfo>>(emptyMap())
    val library = LibraryRepository(this)
    /** Liked songs mirrored into a real YouTube Music playlist, when the listener turns that on. */
    val likedPlaylist = com.prism.music.data.LikedPlaylist(this)
    val localLossless = com.prism.music.data.local.LocalLossless(app)
    /** Big data files downloaded on first use (the Japanese reading dictionary, Sing's model). */
    val models = com.prism.music.data.ModelStore(app, http)
    /** Library → Local music: the phone's own music files. */
    val localMusic = com.prism.music.data.local.LocalMusic(app, scope) { settings.current.behavior.localSkipFolders }.also { music ->
        // The MediaStore observer is a system call and the scan reads the phone's files: both can wait until the
        // first screen is up. Setting the tags' model still happens before the first scan (#363). A process started
        // without a screen (a job, the playback service started by a headset or the car) reads them once, unwatched:
        // shuffling the library, offline Autoplay and the restored scans need the phone's songs with no screen open. The
        // observer that rescans on every change waits for a screen.
        afterFirstFrame {
            if (!visible.value) {
                com.prism.music.data.local.SearchTags.watch(models)
                runCatching { music.ensureScanned() }
            }
        }
        whenOnScreen {
            com.prism.music.data.local.SearchTags.watch(models)
            music.start()
        }
        // #207, #249: folders ticked or unticked (or brought back by a restored backup).
        scope.launch { settings.flow.map { it.behavior.localSkipFolders }.distinctUntilChanged().drop(1).collect { music.rescan() } }
    }
    val losslessSync by lazy { com.prism.music.download.LosslessSync(app, this) }
    // Started only after localLossless exists: a launch from an earlier init block can run on a
    // background thread before this property is assigned. Its observer, WorkManager schedule and look-ups wait for a
    // screen too, off the main thread (as with the local-music scan above). Without one (the playback service started
    // by a headset or the car), the files are still read once, with nothing looked up online: playback finds a song's
    // own file through what that read ties to it ([com.prism.music.data.local.LocalLossless.match]).
    init {
        afterFirstFrame { if (!visible.value) runCatching { losslessSync.sync(lookUp = false) } }
        whenOnScreen { losslessSync.start() }
    }
    val taste = com.prism.music.data.TasteRepository(this)
    /** Playlists and saved albums kept on the phone (no account needed). */
    val prismLibrary = com.prism.music.data.PrismLibrary(java.io.File(app.filesDir, "library")).also { lib ->
        lib.addDeleteListener { library.playlistDeleted(it) }
        lib.onDeleted = { id -> scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { transitions.forgetPlaylist(id) } } }
    }
    /**
     * Sync 1b: Prism's playlists kept in the YouTube account (off as Prism comes). Follows Prism's playlists and the
     * switch from the start; [com.prism.music.data.PrismPlaylistMirror.ask] is the pairing flow's one question.
     */
    val playlistMirror = com.prism.music.data.PrismPlaylistMirror(
        java.io.File(app.filesDir, "library"), prismLibrary, com.prism.music.data.mirror.YouTubeMirrorAccount(ytm), settings, scope,
        leaveOut = ::mirrorLeavesOut,
    )

    /**
     * Release check 1.9.0 B3: the Prism playlists the YouTube mirror leaves out, as copies another source keeps in step:
     * Bring over's copies of the account's own playlists ([com.prism.music.data.PrismAccount.Profile.brought]) and
     * Spotify's playlists kept in Prism.
     */
    fun mirrorLeavesOut(id: String): Boolean = id in account.profile.value?.brought?.values.orEmpty() || spotify.keepsFromSpotify(id)
    /**
     * The listener's own transitions between two songs of a playlist (1.8.8, Mix it yourself): read when the queue's
     * playlist is asked about, never at start. Made once, it clears out rows unused for a year.
     */
    val transitions by lazy {
        com.prism.music.data.TransitionStore(db.transitions(), scope).also { s ->
            scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { s.prune() } }
        }
    }
    /** The listener's own tags on songs (1.8.3). */
    val tags by lazy { com.prism.music.data.TagStore(db, scope, java.io.File(app.filesDir, "library")) }
    /** Smart playlists' songs (1.8.3): asked for when one opens, never at start. */
    val smart by lazy {
        com.prism.music.data.SmartPlaylists(db, { downloads.completedSongs() }, { localMusic.tracks.value.map { it.song } }, { meta.cachedGenres(it) })
    }
    /**
     * Whole playlists for Library → Songs' "From" (1.8.3, #382): Prism's own from the phone, YouTube's page after page
     * (the copy kept on the phone without a network). Only a whole read is kept ([com.prism.music.data.PlaylistSongs]):
     * a page that doesn't come, or a read the screen's leaving cancels, is read again rather than left short. A whole
     * read is also kept between starts ([com.prism.music.data.PlaylistSongsCache]); each start asks YouTube for the
     * playlist page and reads only the songs added since, not all of them again.
     */
    internal val playlistSongsCache by lazy { com.prism.music.data.PlaylistSongsCache(app.filesDir) }
    val playlistSongs by lazy {
        com.prism.music.data.PlaylistSongs(
            load = { id, cached ->
                prismLibrary.list(id)?.let { return@PlaylistSongs com.prism.music.data.PlaylistRead(it.songs, complete = true, count = it.songs.size) }
                val first = try { ytm.playlist(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                    // Offline: a whole copy from an earlier start is all of the playlist this session has.
                    cached?.let { return@PlaylistSongs com.prism.music.data.PlaylistRead(it.songs, complete = true, count = it.count) }
                    // A short offline page is shown, but read live again next time.
                    val songs = offline.page(id)?.songs ?: offline.page("VL$id")?.songs ?: throw e
                    return@PlaylistSongs com.prism.music.data.PlaylistRead(songs, complete = false)
                }
                if (cached == null) com.prism.music.data.readPlaylist(first, ytm::playlistPage)
                else com.prism.music.data.refreshPlaylist(
                    first = first,
                    cached = cached,
                    newestPage = ytm::playlistPage,
                    readAll = { com.prism.music.data.readPlaylist(first, ytm::playlistPage) },
                )
            },
            cache = playlistSongsCache,
            scope = scope,
            // A playlist read for Library → Songs is a read as good as the kept check's own: its new songs download.
            onRead = { id, songs -> keptPlaylists.fromPage(id, songs) },
            // A YouTube playlist just parsed: note when its songs were first seen in it (Date added).
            onObserved = { id, songs, complete ->
                if (!com.prism.music.data.PrismLibrary.isPrismList(id)) {
                    playlistAdded.observe(id, songs.map { it.id }, complete)
                }
            },
        )
    }
    /** "Measure now" on a smart playlist: the songs its Sound rules can't see yet, scanned one by one (Wi-Fi for streams). */
    val smartMeasure by lazy {
        com.prism.music.data.SmartMeasure(
            scope,
            { id, network -> mixTempo.measure(id, network = network, key = true, deferToPlaying = true) },
            { !this.network.isOfflineMode() && !this.network.isMeteredNow() },
            cellular = { settings.current.mix.tempoOnCellular },
            checkpoints = scanCheckpoints,
        )
    }
    /**
     * Settings → Sound & quality's "Measure songs now" (1.1.3): a set of the listener's songs through the whole-song scan
     * Normalize measures with, one at a time ([com.prism.music.data.MeasureSongs]). Each is measured as the recording
     * that actually plays ([loudnessIndex]) and only for its loudness and peak (not tempo, key or Mix's edges), so songs
     * measured already are skipped and a re-run fills the gaps. Songs not on the phone are fetched on Wi-Fi only, unless
     * mobile data is allowed for the scan.
     */
    val measureSongs by lazy {
        com.prism.music.data.MeasureSongs(
            scope,
            { form, song, network ->
                mixTempo.measure(
                    form, network = network, edges = false, key = false, wave = false, peak = true, sourceSongId = song,
                    deferToPlaying = true, eager = true,
                )
            },
            // Measured with the current scan; or scanned with nothing to measure (silence, a fade), which another scan
            // would only say again: every walk decoded those songs anew, though "Analyse now" counts them as done.
            { form, _ -> mixTempo.loudnessCurrent(form) || (mixTempo.loudness(form) == null && mixTempo.normalizationReady(form)) },
            { id -> loudnessIndex.formId(id, null) },
            // Two at once on a phone that can spare them: one song's decoding overlaps the other's analysis (1.9).
            // As many at once as the phone has the cores and memory for (1.4.2: up to 4 with the large heap).
            { mixTempo.walkWidth() },
            unmetered = { !network.isOfflineMode() && !network.isMeteredNow() },
            // A song that couldn't be measured (a stream that can't play) can be kept from being scanned again, and let back.
            skipped = { id -> mixTempo.skipped(id) },
            skip = { ids -> mixTempo.skip(ids) },
            unskipAll = { mixTempo.unskipAll() },
            checkpoints = scanCheckpoints,
            checkpointKind = com.prism.music.data.scan.ScanCheckpointStore.MEASURE,
            playing = musicPlaying,
        )
    }
    /**
     * Settings → Sound analysis' "Analyse now": the same walk as "Measure songs now" ([MeasureSongs]), over the same four
     * sets ([com.prism.music.ui.screens.settings.MeasureScope]), but asking the scan for each song's sound analysis
     * (descriptors, and the tagger's tags when its model is on the phone). What's analysed already is left out, so a walk
     * is only the work left; songs not on the phone are fetched the way measuring fetches them (the smallest stream),
     * unless mobile data isn't allowed.
     */
    val analyseSongs by lazy {
        com.prism.music.data.MeasureSongs(
            scope,
            { form, song, network ->
                // peak: the scan brings a missing or out-of-date normalization figure with it (the same decode, saved the
                // way "Measure songs now" saves it), so a song is never analysed without the player being able to play it
                // at the right level.
                mixTempo.measure(
                    form, network = network, edges = false, key = false, wave = false, peak = true, sourceSongId = song,
                    deferToPlaying = true, analyse = true, eager = true,
                )
            },
            // Done: the sound analysis has something current for it — for the recording heard *and* for the song itself,
            // which can have an analysis of its own from before it played as that recording — and, with Normalize on, the
            // player has a figure to play it at. The tagger's version counts when its model is on.
            { form, song ->
                runCatching {
                    !analysis.needs(form) && !analysis.needs(song) && (!playsAtOneLevel() || mixTempo.normalizationReady(form))
                }.getOrDefault(false)
            },
            { id -> loudnessIndex.formId(id, null) },
            // As many at once as the phone has the cores and memory for (1.4.2: up to 4 with the large heap).
            { mixTempo.walkWidth() },
            unmetered = { !network.isOfflineMode() && !network.isMeteredNow() },
            skipped = { id -> mixTempo.skipped(id) },
            skip = { ids -> mixTempo.skip(ids) },
            unskipAll = { mixTempo.unskipAll() },
            checkpoints = scanCheckpoints,
            checkpointKind = com.prism.music.data.scan.ScanCheckpointStore.ANALYSE,
            playing = musicPlaying,
        )
    }
    /** The listener's Prism Account: a name and picture kept on this phone ([com.prism.music.data.PrismAccount]). */
    val account by lazy { com.prism.music.data.PrismAccount(this) }

    /**
     * What Prism calls the listener: their Prism Account's name, else their YouTube Music account's, else "".
     * [first]: just the first name ("Sam's Phone").
     */
    fun displayName(first: Boolean = false): String {
        val name = account.profile.value?.name?.takeIf { it.isNotBlank() } ?: settings.current.accountName
        return if (first) name.trim().substringBefore(' ') else name.trim()
    }
    /** Lyrics in Latin letters (Korean, Japanese, Chinese, Arabic, Hindi…). */
    val romanizer = com.prism.music.data.lyrics.Romanizer(
        http, db.romanized(), models, scope, app.getSharedPreferences("romanize_songs", android.content.Context.MODE_PRIVATE),
        // Furigana's number+counter setting.
        furiganaParts = { settings.current.lyricsFuriganaParts },
    )
    /** Offline JMdict + online Jisho word dictionary for Japanese vocabulary mining in lyrics. */
    val japaneseWordDict by lazy { com.prism.music.data.lyrics.vocab.JapaneseWordDictionary(models, http) }
    /** Offline KANJIDIC2 + online KanjiAPI kanji dictionary for tappable kanji popups. */
    val kanjiDict by lazy { com.prism.music.data.lyrics.vocab.KanjiDictionary(models, http, japaneseWordDict) }
    /** Offline Kanjium pitch accent dictionary for Tokyo pitch contour graphs. */
    val pitchAccentDict by lazy { com.prism.music.data.lyrics.vocab.PitchAccentDictionary(models) }
    /** Bookmarked Japanese vocabulary words mined from lyrics. */
    val vocabBookmarks get() = db.vocabBookmarks()
    /** Titles in other scripts in Latin letters, for searching the library (1.8.3, #363); spelled when a search wants them. */
    val titleSpellings by lazy {
        com.prism.music.data.TitleSpellings(db.romanized(), scope, { romanizer.readingKey }) { romanizer.spellTitle(it) }
    }
    /** Lyrics mode in the searches of songs: the lyrics saved on the phone, searched offline (and in Latin letters). */
    val savedLyricsSearch by lazy {
        com.prism.music.data.lyrics.SavedLyricsSearch(scope, db.lyricsSearch(), db.romanized(), lyrics::textLines, romanizer) { versions.listPairs() }
            .also { s -> romanizer.onShown = s::respell }
    }
    /** Songs' best parts, from YouTube's "Most replayed" curves (and the chorus in the lyrics). */
    val bestParts = com.prism.music.data.BestParts(this)

    /** One-off upkeep that runs once per install, in the background, after Prism has settled. */
    private val migrations: android.content.SharedPreferences = app.getSharedPreferences("migrations", android.content.Context.MODE_PRIVATE)
    init {
        // Genre detection picked the wrong artist when several share a name (and now finds second
        // genres), so saved genres are looked up again once. Retried on a later launch if it didn't get through, but only
        // a few times while online: a library of artists the catalogues mostly don't know never reaches the half that
        // counts as done, and asked every artist again on every start. Offline, nothing is tried (or counted).
        if (!migrations.getBoolean("genres_refreshed_1", false)) whenOnScreen {
            kotlinx.coroutines.delay(15_000)
            network.online.first { it }
            // Data saver on mobile data: a whole-library genre refresh is a background sync, left for Wi-Fi.
            if (dataSaving()) return@whenOnScreen
            val songs = runCatching {
                (db.songs().liked() + db.songs().recentFlow(300).first()).map { it.toSong() }.distinctBy { it.id }
            }.getOrNull() ?: return@whenOnScreen
            val tries = migrations.getInt("genres_refreshed_1_tries", 0) + 1
            val done = meta.refreshAll(songs) || tries >= GENRE_REFRESH_TRIES
            migrations.edit().apply { if (done) putBoolean("genres_refreshed_1", true) else putInt("genres_refreshed_1_tries", tries) }.apply()
        }
        // Songs' genres come from iTunes (each song's own, by its artist's songs there): the refiner asks for one artist
        // at a time in the background, and the artists of the listener's own music are queued once, most played first.
        meta.startRefining(scope)
        // Like the one-offs below that ask the network, only in a run with a screen (a job or the playback service
        // starting Prism in the background leaves them for the next time it's opened).
        if (!migrations.getBoolean("genres_itunes_1", false)) whenOnScreen {
            kotlinx.coroutines.delay(20_000)
            if (dataSaving()) return@whenOnScreen
            val now = System.currentTimeMillis()
            val played = runCatching { db.plays().topArtists(now - 365L * 86_400_000, now, 200).map { it.artistName } }.getOrDefault(emptyList())
            val mine = runCatching { (db.songs().liked() + db.songs().recentFlow(300).first()).map { it.toSong() } }.getOrDefault(emptyList())
                .filter { !it.isLocal && !it.isEpisode }.distinctBy { it.id }.groupBy { it.primaryArtist }
            (played + mine.keys).filter { it.isNotBlank() }.distinct().forEach { meta.refineLater(it, mine[it].orEmpty()) }
            migrations.edit().putBoolean("genres_itunes_1", true).apply()
        }
        // 1.8.3: what earlier versions measured (in the scans' prefs) goes into the song_traits table, for the songs it has
        // no row for. Again after a restore that brought one without the other; nothing to do otherwise (a count).
        scope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(25_000)
            runCatching {
                val m = mixTempo
                val copied = traits.copyMissing(m.measuredIds(), m::traitsFromPrefs)
                if (copied > 0) android.util.Log.i("PrismTraits", "copied $copied songs' measurements into song_traits")
            }
        }
        // 1.4.2: a restored backup's scan results of the phone's own files are kept only where the files are the same
        // ones (a file check otherwise; it waits for the files to be readable).
        scope.launch(Dispatchers.IO) { runCatching { com.prism.music.data.ScanFilesCheck.run(this@AppContainer) } }
        // 1.8.3: a restored backup's tags, read in once (a file check otherwise).
        scope.launch(Dispatchers.IO) {
            if (java.io.File(app.filesDir, "library/" + com.prism.music.data.TagStore.PENDING).isFile) tags.readPending()
        }
        // 1.8.8: a restored backup's transitions (they go with the Library), read in once (a file check otherwise).
        scope.launch(Dispatchers.IO) {
            val f = java.io.File(app.filesDir, "library/" + com.prism.music.data.TransitionStore.PENDING)
            if (f.isFile) transitions.readPending(f)
        }
        // Restored backup's Blends (they go with the Library), read in once (a file check otherwise).
        scope.launch(Dispatchers.IO) {
            val f = java.io.File(app.filesDir, "library/" + com.prism.music.data.blend.Blends.PENDING)
            if (f.isFile) blends.readPending(f)
        }
        // Restored backup's vocabulary bookmarks and Canvas picks (they go with the Library), read in once.
        scope.launch(Dispatchers.IO) {
            runCatching { com.prism.music.data.Backup.readPendingVocabBookmarks(db, app.filesDir) }
        }
        scope.launch(Dispatchers.IO) {
            runCatching { com.prism.music.data.Backup.readPendingCanvasClips(db, app.filesDir) }
        }
        // GitHub #182: bringing the library over had starred every library song's artist; those come off once, unless the
        // account follows them. Retried on a later launch when the account's follows couldn't be asked for.
        whenOnScreen {
            kotlinx.coroutines.delay(12_000)
            if (artistPrefs.starsRepaired) return@whenOnScreen
            // A background request (the account's follows): Data saver on mobile data leaves it for Wi-Fi.
            if (dataSaving()) return@whenOnScreen
            val signedIn = settings.current.isLoggedIn
            val followed = if (signedIn) runCatching { ytm.librarySubscriptions().map { it.id }.toSet() }.getOrNull() else null
            artistPrefs.repairBroughtStars(followed, signedIn)
        }
    }
    private val downloadsMade = lazy { DownloadRepository(app, this, scope) }
    val downloads by downloadsMade

    val videoState = kotlinx.coroutines.flow.MutableStateFlow<Map<String, com.prism.music.download.VideoDownload>>(emptyMap())
    /**
     * Rows whose download is kept under their song's id, row id -> song id ([com.prism.music.download.forRow], #315):
     * music videos downloaded as their song, and (1.8.7 §3.2) while videos play as their songs, every video whose song
     * [plays] knows ([com.prism.music.data.meta.PlaysAsRules.keptAs]).
     */
    val downloadStandIns = kotlinx.coroutines.flow.MutableStateFlow<Map<String, String>>(emptyMap())
    init {
        scope.launch {
            kotlinx.coroutines.flow.combine(
                plays.learned, plays.downloaded, versions.picks,
                settings.flow.map { com.prism.music.download.swapsVideos(it) }.distinctUntilChanged(),
            ) { _, _, _, everywhere -> plays.keptAs(everywhere) }.collect { downloadStandIns.value = it }
        }
    }
    /** Songs left out when a whole list downloads (#221). */
    val downloadSkips by lazy { com.prism.music.download.DownloadSkips(app) }
    /** Playlists that stay downloaded as they grow (#298). */
    val keptPlaylists by lazy { com.prism.music.download.KeptPlaylists(this) }
    init {
        // Nothing runs for it until a playlist is kept.
        scope.launch {
            settings.flow.map { it.behavior.keptPlaylists.isNotEmpty() }.distinctUntilChanged().collectLatest { any -> if (any) keptPlaylists.watch() }
        }
    }
    val covers by lazy { com.prism.music.data.PlaylistCovers(app) }
    // Read at start, so the songs' own covers (#305) are there for the media session and Android Auto from the first song.
    init { covers }
    /** Saves lyrics into your own music files' tags (#16). */
    val lyricsToFiles by lazy { com.prism.music.data.local.LyricsToFiles(app, this) }
    val updates by lazy { com.prism.music.data.UpdateChecker(app, http, scope) { dataSaving() } }
    val backup by lazy { com.prism.music.data.Backup(this) }
    /** A backup or restore under way in the background, with its progress ([com.prism.music.playback.BackupService]). */
    val backupJob by lazy { com.prism.music.data.BackupJob(this) }
    val player = PlayerConnection(app, this)
    /**
     * Settings → Downloads & storage → Music videos → "Update music videos": matches each music video the listener picks
     * from a catalogue ([com.prism.music.data.VideoScope]), keeps the song lists show in its place, and gets its sound
     * ready so a tap starts at once. Matches found while scrolling or playing are kept by the player as it finds them,
     * so a place never visited by hand updates too; this walk does the whole set in one go, with its progress.
     */
    val videoWalk = com.prism.music.data.VideoWalk(
        scope,
        look = { video ->
            val song = matchVideo(video)
            val id = song?.id ?: video.id
            // Downloaded, a file on the phone, or a whole cached song: the player reads it from the phone, so there's no
            // address to get and nothing of it to expire — a downloaded video is still matched, just not fetched again.
            if (!availableOffline(id)) runCatching { yieldToPlaying(id); streams.resolve(id) }
        },
        finished = { keptPlaylists.checkCached() },
        checkpoints = scanCheckpoints,
        checkpointKind = com.prism.music.data.scan.ScanCheckpointStore.VIDEOS,
        // Keep sets scanned: the song found, its sound left until it plays.
        match = { video -> matchVideo(video) },
    )

    /** One music video's song found and kept for the lists (and its download, where that's on): [videoWalk]'s first half. */
    private suspend fun matchVideo(video: com.prism.music.data.model.Song): com.prism.music.data.model.Song? {
        val song = player.songFor(video, 20_000)
        if (song != null) {
            videoListSongs.put(video.id, song)
            if (player.songsEverywhere()) downloads.videoPlaysAs(video.id, song.id)
            // "Also download each music video's song": a video downloaded as itself gets its song too (when on).
            downloads.alsoDownloadSong(video, song)
        }
        return song
    }

    /**
     * Whether music is currently playing or loading: a keep-up's analyse/measure walks (Settings → Scans → Keep sets
     * scanned) run 1 song at a time while true, expanding back to full width once playback stops.
     */
    private val musicPlaying: kotlinx.coroutines.flow.Flow<Boolean> by lazy {
        kotlinx.coroutines.flow.combine(player.isPlaying, player.buffering) { p, b -> p || b }.distinctUntilChanged()
    }

    /** Settings → Downloads & storage → "Scan a set of songs": every scan above in turn over one catalogue. */
    val fullScan by lazy { com.prism.music.data.FullScan(this, scope) }
    /** Which sets a scan left with nothing to scan, and their songs then: what Keep sets scanned keeps up with. */
    val keptScans by lazy {
        com.prism.music.data.KeptScans(app.getSharedPreferences(com.prism.music.data.KeptScans.PREFS, android.content.Context.MODE_PRIVATE))
    }
    /** Keep sets scanned's watch over the sets ([PrismApp] starts it once the container is built). */
    val keepSetsScanned by lazy { com.prism.music.data.KeepSetsScanned(this, scope) }
    // "Songs, not videos" → Everywhere, where a music video the player found a song for shows as that song in lists —
    // as the match lands (scrolling, playing, a playlist's pairing) or through "Update music videos".
    init {
        scope.launch {
            settings.flow.map { it.radioSongsOnly && it.songsEverywhere }.distinctUntilChanged()
                .collect { versions.setVideosAsSongs(it) }
        }
    }
    @Volatile private var songStartedAt = 0L
    init { scope.launch { player.currentSong.collect { songStartedAt = android.os.SystemClock.elapsedRealtime() } } }
    // The analysis index in memory from the start (a few hundred ms for a whole library, off the main thread): playback
    // asks it, as each song starts, whether that song's analysis is from an older version and wants redoing. Until it's
    // read, the question answers no (a song is scanned for the reason it was going to be anyway).
    init {
        afterFirstFrame {
            val d = com.prism.music.data.DevicePower.startupDelayMs(app)
            if (d > 0) delay(d)
            runCatching { analysis.load() }
        }
    }

    /**
     * Waits until the network is free for background saving (offline copies of playlists, covers, download retries):
     * not while the music is buffering, nor in a song's first 20 s, when its stream is loading. Since 1.6.8 that saving
     * ran at every launch and sync, and on slower connections the music stalled behind it.
     */
    suspend fun quietNetwork() {
        while (player.buffering.value ||
            (player.isPlaying.value && android.os.SystemClock.elapsedRealtime() - songStartedAt < 20_000)
        ) kotlinx.coroutines.delay(2_000)
    }

    /** Sing: karaoke with the song's own backing (vocals separated on the phone). */
    val sing by lazy { com.prism.music.playback.sing.Sing(this) }
    /** Generated lyrics, vocals and instrumentals (never the original files or an added instrumental). */
    val enhanceStore by lazy { com.prism.music.data.enhance.EnhanceStore(app.filesDir) }
    /** Lyrics enhancement: word timings from Qwen3-ForcedAligner, vocals and instrumentals from HTDemucs. */
    private val enhanceMade = lazy { com.prism.music.data.enhance.EnhancementService(this, enhanceStore) }
    val enhance: com.prism.music.data.enhance.EnhancementService by enhanceMade
    /**
     * Whether the enhancement queue has work, asked without bringing the queue (and its model store) up: the background
     * budget asks this between every step of every scan.
     */
    val enhancing: Boolean get() =
        enhanceMade.isInitialized() && enhance.tasks.value.any { it.state == "queued" || it.state == "running" }
    /** 1.9.0 Karaoke (preview): Sing's score of the singer's pitch; idle until its score is on screen. */
    val karaoke by lazy { com.prism.music.playback.karaoke.Karaoke(this) }
    val dj = com.prism.music.playback.DjMode()
    val exclusions by lazy {
        com.prism.music.data.foryou.Exclusions(app).also { ex ->
            // I335 (1.9.0): folded into SoundProof when enabled; also respects skipAiSongs.
            ex.aiSongs = com.prism.music.data.foryou.AiSongs(
                enabled = { settings.current.behavior.skipAiSongs || settings.current.soundProof.enabled },
                list = { aiArtists },
                allowed = { ex.aiAllowed.value },
                ask = { id -> com.prism.music.data.innertube.AiLabel.check(innerTube, id) },
            )
        }
    }
    /** I335: read from assets/ai_artists.txt the first time the switch needs it (about 30 KB). */
    private val aiArtists by lazy {
        runCatching { app.assets.open("ai_artists.txt").use { com.prism.music.data.innertube.AiArtistList.parse(it.readBytes().decodeToString()) } }
            .getOrDefault(com.prism.music.data.innertube.AiArtistList.EMPTY)
    }
    val soundProof by lazy { com.prism.music.data.soundproof.SoundProofRepository(this) }
    val genreCatalog by lazy { com.prism.music.data.meta.GenreCatalog(app, http) }
    val customGenrePlaylists by lazy { com.prism.music.data.foryou.CustomGenrePlaylists(app) }
    val forYou by lazy { com.prism.music.data.foryou.ForYou(this) }
    /** What the listener made of Prism's recommendations: served, skipped, heard through (1.7.9). */
    val recFeedback by lazy { com.prism.music.data.foryou.RecFeedback(app) }
    val releaseRadar by lazy { com.prism.music.data.foryou.ReleaseRadar(this) }
    val blends by lazy { com.prism.music.data.blend.Blends(this) }
    /** Prism's radio and Home's lists and mixes, from the listener's own music on the phone. */
    val yourMusic by lazy { com.prism.music.data.foryou.YourMusic(this) }
    /** New to you, Deep cuts and On this day (1.8.2): only made while they're on Home, and what tuned radios go by. */
    val discover by lazy { com.prism.music.data.foryou.Discover(this) }
    /** The songs heard this session, for "No repeats this session" (1.8.2, #159). */
    val sessionHeard by lazy {
        val prefs = app.getSharedPreferences("session_heard", android.content.Context.MODE_PRIVATE)
        val serializer = kotlinx.serialization.builtins.MapSerializer(String.serializer(), Long.serializer())
        com.prism.music.playback.SessionHeard(
            load = { runCatching { kotlinx.serialization.json.Json.decodeFromString(serializer, prefs.getString("heard", null) ?: "{}") }.getOrDefault(emptyMap()) },
            // Kept through a restart only while the switch is on, and never while history is paused (#296): then it's in memory only.
            save = {
                val b = settings.current.behavior
                if (b.autoplayNoRepeats && !com.prism.music.data.HistoryPause.paused(b)) prefs.edit().putString("heard", kotlinx.serialization.json.Json.encodeToString(serializer, it)).apply()
            },
        )
    }
    /** Prism's holiday mixes, Thanksgiving and Christmas (1.8.0), made when first opened in their season, or ahead on Wi-Fi. */
    val seasonal by lazy { com.prism.music.data.seasonal.SeasonalMixes(this) }
    /** Sends a Blend's other half back over Wi-Fi, so both phones have it ([com.prism.music.data.blend.BlendExchange]). */
    val blendExchange by lazy { com.prism.music.data.blend.BlendExchange({ code, mine -> blends.import(code, mine) }, { blends.myName }) }
    val recognizer by lazy { com.prism.music.data.recognize.Recognizer(this) }

    /** Headphone correction (AutoEq profiles per headphones). */
    /** Crossfade's plan and progress, for the player's mark and blended covers (1.7.8, A6). */
    val mixState = com.prism.music.playback.MixState()
    /** Your own equalizer presets, and the one picked for each output (1.7.8, A3). */
    val eqPresets by lazy { com.prism.music.data.prefs.EqPresetStore(app) }
    val headphoneEq by lazy { com.prism.music.data.HeadphoneEq(app, http, scope, player.preferredOutput) }

    /** "Listening to Prism" on the listener's Discord profile, when they've turned it on (Settings → Discord). */
    val discord = com.prism.music.playback.DiscordPresence(app, http, scope)
    init {
        scope.launch {
            settings.flow.collect { s -> discord.setEnabled(s.discordPresence && discord.signedIn && !s.behavior.offlineMode) }
        }
    }

    /** Listen Together sessions on the local network. */
    val together by lazy { com.prism.music.playback.together.Together(app, this) }

    /** Prism Connect: speakers and TVs on the network (UPnP / DLNA). */
    private val castHolder = lazy { com.prism.music.connect.Cast(app, this) }
    val cast by castHolder
    /** Casting right now; asking doesn't set up Prism Connect's casting (the notification asks at every update). */
    val castingNow: Boolean get() = castHolder.isInitialized() && cast.casting
    private val webRemoteMade = lazy { com.prism.music.connect.WebRemote(app, this) }
    /** Prism Connect: Prism played from a browser on the same Wi-Fi (Settings → Prism Connect). */
    val webRemote by webRemoteMade
    /** Prism on a TV: this phone's own copy handed to a TV on the Wi-Fi while its settings group is switched on. */
    val tvInstall by lazy { com.prism.music.connect.TvInstall { com.prism.music.connect.TvInstall.installedApk(app.applicationInfo) } }
    /** Rewind: each year in music (Replay → a year). */
    val rewind by lazy { com.prism.music.data.Rewinds(this) }
    /** A year's Rewind to open (Home's Rewind card, the 1 December notification): Replay shows it and clears this. */
    val rewindRequest = MutableStateFlow<Int?>(null)
    /** A month's recap to open on Replay (1.8.5: Home's card, the notice's link). */
    val recapRequest = MutableStateFlow<java.time.YearMonth?>(null)
    val recaps by lazy { com.prism.music.data.Recaps(this) }
    val milestones by lazy { com.prism.music.data.MilestoneWatch(this) }
    /**
     * Bring your history (1.8.1): plays and libraries from Spotify, Google Takeout and Last.fm. Replay counts its
     * plays through [com.prism.music.data.imports.HistoryImports.replay], the mixes through its `taste`.
     */
    val imports by lazy { com.prism.music.data.imports.HistoryImports(this) }

    /**
     * The optional Spotify connection (1.8.1): Spotify's official Web API through the listener's own developer app.
     * Made when first asked (Settings, the mixes' taste); never connected, it only reads its own preferences.
     */
    val spotify by lazy { com.prism.music.data.spotify.Spotify(this) }

    /** Prism Connect: playback moving between Prism devices on the same Wi-Fi. */
    val handoff by lazy { com.prism.music.connect.Handoff(app, this) }
    /** Play on a PC: the phone's finished sound goes to a paired Prismatica Desktop over the sync link. */
    val pcBridge by lazy { com.prism.music.bridge.PcAudioBridge(app, this) }
    /**
     * Phone/desktop sync on this phone (plan-sync.md Part 2): the adapters' runner on the phone's stores, its requests
     * over [syncLink] (each session's account check first, then data), other devices' requests answered by it, and the
     * engine forgetting a pairing as it goes. Never on a TV (its link never starts). Made off the main thread by [sync]'s
     * controls once a computer is paired (at start too: see the container's last `init`), or by the hourly worker.
     */
    val phoneSync: com.prism.music.sync.PhoneSync get() = phoneSyncLazy.value
    private val phoneSyncLazy = lazy {
        com.prism.music.sync.PhoneSync.of(this, handoff.syncPairings).also { s ->
            s.start(app)
            if (!handoff.isTv) {
                com.prism.music.sync.link.SyncLinkTransport.plug(s.runner, syncLink, syncGate, handoff.syncPairings, scope, live = liveLink) { android.util.Log.w("PrismSync", it) }
            }
        }
    }
    /** GPU lyrics alignment & vocal separation offloaded to a paired Prismatica Desktop over [phoneSync]'s encrypted channel. */
    val enhanceOffload by lazy { com.prism.music.sync.EnhanceOffloadClient(syncLink, scope) }
    private val syncGate by lazy { com.prism.music.sync.link.SyncAccountGate({ handoff.ensureSyncAccount() }, handoff.syncPairings) }

    /**
     * "Playing on your other device" (1.9.1, `live_view`, off by default): what a computer paired for sync plays, and its
     * controls, over [syncLink]. Asks for nothing while off, hidden or with nothing paired; never on a TV.
     */
    val live: com.prism.music.sync.live.LiveRemote get() = liveLink
    private val liveLink by lazy {
        com.prism.music.sync.live.LiveLink(
            syncLink, syncGate, handoff.syncPairings, handoff, com.prism.music.sync.live.PhoneLive(app, player, handoff, scope),
            on = settings.flow.map { it.behavior.liveView }.stateIn(scope, SharingStarted.Eagerly, settings.current.behavior.liveView),
            shown = visible, scope = scope, computers = true,
        ).also { if (!handoff.isTv) it.start() }
    }
    /**
     * Phone/desktop sync's controls: Settings → Sync and the setup after a computer pairs read it. Cheap on the main
     * thread: [phoneSync]'s runner is made off it, once a computer is paired or a sync is asked for.
     */
    @get:Synchronized @set:Synchronized
    var sync: com.prism.music.sync.control.SyncControl
        get() = syncSet ?: com.prism.music.sync.control.DeferredSyncControl(
            handoff.syncPairings, scope,
            failedWords = { app.getString(com.prism.music.sync.SyncWords.reasonId(com.prism.music.sync.SyncFailure.DATA)) },
            log = { android.util.Log.w("PrismSync", it) },
        ) { phoneSync.control }.also { syncSet = it }
        set(v) { syncSet = v }

    /**
     * What a paired computer can be given once, on the listener's word (I378): Last.fm, the word to sign in to Spotify
     * there, the settings kept on each device. Over [phoneSync]'s link, beside its syncs and never part of one.
     */
    val once: com.prism.music.sync.once.OnceOffers by lazy {
        com.prism.music.sync.once.OnceOffers(
            handoff.pairingStore, handoff.syncPairings,
            com.prism.music.sync.once.OnceSender(handoff.syncPairings, { phoneSync.runner.transport }),
            mine = { onceMine() }, settings = { com.prism.music.sync.OnceSettings.of(settings) }, scope = scope,
        )
    }

    /** What this phone is signed in to: Last.fm with its key, Spotify only as how it's connected (never a token or cookie). */
    private fun onceMine(): com.prism.music.sync.once.OnceOffers.Mine {
        val tag = lastFm.appTag
        val user = lastFm.user.value
        val key = lastFm.sessionKey()
        val store = com.prism.music.data.spotify.SpotifyStore.Companion
        return com.prism.music.sync.once.OnceOffers.Mine(
            lastFm = if (tag != null && !user.isNullOrBlank() && key != null) com.prism.music.sync.once.OnceLastFm(user, key, tag) else null,
            spotify = when {
                !store.connectedIn(spotifyAuthPrefs) -> null
                store.sessionIn(spotifyAuthPrefs) -> com.prism.music.sync.once.OnceSpotify()
                else -> spotify.store.clientId.takeIf { com.prism.music.data.spotify.SpotifyOAuth.validClientId(it) }?.let { com.prism.music.sync.once.OnceSpotify(it) }
            },
        )
    }

    /** Whether [phoneSync] has been made (tests). */
    val phoneSyncMade: Boolean get() = phoneSyncLazy.isInitialized()
    private var syncSet: com.prism.music.sync.control.SyncControl? = null

    /**
     * The once-only "Keep Prism's playlists in your YouTube account?" sheet (D2) at a sync pairing: the playlist mirror's
     * own ([com.prism.music.data.PrismPlaylistMirror.ask]: once ever, `playlist_mirror_offered`; off until Yes).
     */
    @Volatile var mirrorOffer: com.prism.music.sync.control.MirrorOffer = com.prism.music.sync.control.MirrorOffer { playlistMirror.ask() }

    /** The phone's home network for sync: Wi-Fi or Ethernet, never mobile data or a VPN. */
    private val syncHome by lazy { com.prism.music.sync.link.AndroidSyncHome(app) }

    /**
     * Home-network sync's transport (plan-sync.md Part 2): only for the computers the setup marked for sync
     * ([com.prism.music.connect.Handoff.syncPairings]), only on the home network (bound to its address, answering its
     * subnet only, started again when it changes), never on a TV. The sync engine answers through its handler.
     */
    val syncLink: com.prism.music.sync.link.SyncNode by lazy {
        com.prism.music.sync.link.SyncNode(
            me = { handoff.device },
            kind = com.prism.music.sync.link.SyncIds.KIND_PHONE,
            pairings = handoff.syncPairings,
            home = syncHome.home,
            discovery = {
                com.prism.music.sync.link.AndroidSyncDiscovery(app.getSystemService(android.net.nsd.NsdManager::class.java), scope, syncHome.network) {
                    if (syncLink.patient) com.prism.music.sync.link.AndroidSyncDiscovery.PATIENT_RESOLVE_MS else com.prism.music.sync.link.AndroidSyncDiscovery.RESOLVE_MS
                }
            },
            scope = scope,
            kindOf = handoff::kindOf,
            // Calls go out on the home Wi-Fi or Ethernet itself, never through a VPN or mobile data.
            bind = { s -> (syncHome.network ?: throw java.io.IOException("no home network")).bindSocket(s) },
            // Each computer's last address that worked: called directly when mDNS doesn't find it.
            addresses = app.getSharedPreferences(SYNC_ADDRESSES, 0).let { p ->
                com.prism.music.sync.link.SyncAddressBook.Saved({ p.getString("a", null) }, { p.edit().putString("a", it).apply() })
            },
        )
    }
    init {
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { if (!handoff.isTv) syncLink.start() }
    }
    init {
        // Force TV mode (Settings → Speakers, TVs & browser): read now, before the first screen asks what this device is
        // (a phone that is one every check reads it from TvDevice, never from here).
        com.prism.music.ui.tv.TvDevice.forced = settings.current.tv.forceTv
        scope.launch {
            settings.flow.map { it.webRemote }.distinctUntilChanged().collect { on ->
                if (on) webRemote.setEnabled(true) else if (webRemoteMade.isInitialized()) webRemote.setEnabled(false)
            }
        }
        scope.launch {
            // A TV is always reachable for the phones paired with it (1.8.0: the phone as its remote); it takes new
            // pairings only while its pairing screen is open. Force TV mode makes a phone one at once: its record says
            // so too (a record's attributes are read once, at registration), and it stays reachable whether or not
            // "Available for handoff" is on.
            var lastTv: Boolean? = null
            settings.flow.map { it.tv.forceTv to it.handoffAvailable }.distinctUntilChanged().collect { (forced, available) ->
                // The switches write the flag at once (the screen they open asks before the setting lands), so only a
                // value that has really changed is written here: an emission still on its way can't undo that.
                val change = com.prism.music.ui.tv.tvModeChange(lastTv, forced)
                if (change != com.prism.music.ui.tv.TvModeChange.SAME) com.prism.music.ui.tv.TvDevice.forced = forced
                // A record's attributes are read once, at registration: a mode change while one is up has to register
                // again (starting the server below already registers the new one when it wasn't up).
                val up = handoff.port != null
                handoff.setAvailable(available || handoff.isTv)
                if (change == com.prism.music.ui.tv.TvModeChange.CHANGED && up) handoff.refreshAdvertise()
                lastTv = forced
            }
        }
        scope.launch {
            // Phone/desktop sync: a sign-in to another YouTube account drops this phone's sync marks, even while its data
            // sync id isn't known yet (a switch seen from the session itself); marks made meanwhile take the id once it
            // arrives. Signing out keeps them.
            var before: com.prism.music.sync.control.SyncSession? = null
            settings.flow.map { com.prism.music.sync.control.SyncSession.of(it.isLoggedIn, it.cookie, it.authUser, it.dataSyncId, it.accountEmail) }
                .distinctUntilChanged()
                .collect { now ->
                    if (com.prism.music.sync.control.SyncSession.switched(before, now)) handoff.syncPairings.accountSwitched()
                    handoff.syncPairings.accountChanged(now?.let { com.prism.music.sync.control.SyncAccount.key(it.dataSyncId) })
                    before = now
                }
        }
        // White light / Spectrum: the home-screen widgets are drawn again to match.
        scope.launch {
            // Your light too (1.7.7): the widgets take its colors on Android 12+.
            settings.flow.map { listOf(it.lightStyle, it.spectrumPreset, it.spectrumStops, it.spectrumBands) }.distinctUntilChanged().drop(1).collect {
                com.prism.music.widget.Widgets.refresh(app)
                com.prism.music.widget.RecognizeWidgets.refresh(app)
            }
        }
    }

    /** Song id explicitly allowed to stream once while offline-first on mobile data is effective. */
    @Volatile var playOnceSongId: String? = null

    /** Offline-first on mobile data is on, the phone is online, and the active network is metered. */
    fun offlineFirst(): Boolean = com.prism.music.playback.OfflineQueue.isOfflineFirst(
        offlineFirstMobile = settings.current.offlineFirstMobile,
        online = network.online.value,
        metered = network.metered.value,
    )

    /** Data saver is on and the phone is on mobile data (#40), or offline-first on mobile data is effective. */
    fun dataSaving(): Boolean = (settings.current.dataSaver && network.metered.value) || offlineFirst()

    /**
     * Whether a song plays without the network: a file on the phone, a finished download, or a song cached whole.
     * The download part reads [downloadState] (the same map the download repository publishes to its own state) rather
     * than touching the downloads lazy: screens call this from composition, and constructing the download manager
     * there opens its database on the main thread. The cache part goes through [cachedWhole], which never opens
     * [playerCache] (and its database) from a composition either.
     */
    fun availableOffline(id: String): Boolean =
        id.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX) || versions.fileOf(id) != null ||
            (downloadsMade.isInitialized() && downloads.downloads.value[id]?.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED) ||
            downloadState.value[id]?.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED ||
            cachedWhole(id)

    /**
     * [availableOffline] for a decision that must not be wrong on the "no" side: while the song cache hasn't opened
     * yet (its database is warmed on IO at start-up), a song it may hold wholly can't be told from one it doesn't, so
     * it counts as playable. The player then tries it, as before, rather than passing over a song that was on the phone.
     */
    fun availableOfflineOrUnknown(id: String): Boolean =
        id.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX) || versions.fileOf(id) != null ||
            (downloadsMade.isInitialized() && downloads.downloads.value[id]?.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED) ||
            downloadState.value[id]?.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED ||
            (!playerCacheOpen && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) || cachedWhole(id)

    /**
     * Whether the song's stream is wholly in the song cache. Off the main thread the cache is opened on first ask, as
     * it always was (playback asks this from IO); on the main thread only once the start-up warm-up has opened it, so a
     * row asking whether it plays offline never waits on that database in a frame.
     */
    private fun cachedWhole(id: String): Boolean {
        if (!playerCacheOpen && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return false
        return runCatching { playerCache.fullyCached(songCacheKey(id), 0, C.LENGTH_UNSET.toLong()) }.getOrDefault(false)
    }

    private fun Cache.fullyCached(key: String, position: Long, length: Long): Boolean {
        val total = ContentMetadata.getContentLength(getContentMetadata(key))
        if (total <= 0) return false
        val len = if (length == C.LENGTH_UNSET.toLong()) total - position else length
        return len <= 0 || isCached(key, position, len)
    }

    /**
     * Songs YouTube won't play where the listener is, and the music video whose sound plays in their place (#93: the
     * video was allowed when its song wasn't). Set by the player when a song fails as unavailable; for this run only.
     * One of [plays]' sources ([com.prism.music.data.meta.PlaysAs.blocked]).
     */
    val soundFrom: ConcurrentHashMap<String, String> get() = plays.blocked

    /**
     * 1.8.7 (#408): song downloads YouTube refused every way, and the music video whose sound comes down in their place
     * ([com.prism.music.download.DownloadRepository]), as [soundFrom] plays it. Kept with the downloads (one that stops
     * and goes on later must go on from the same recording); forgotten when the download goes.
     */
    private val downloadSounds = app.getSharedPreferences(DOWNLOAD_SOUNDS, android.content.Context.MODE_PRIVATE)

    fun downloadSoundOf(id: String): String? = downloadSounds.getString(id, null)

    fun setDownloadSound(id: String, video: String?) {
        if (video == null) { if (downloadSounds.contains(id)) downloadSounds.edit().remove(id).apply() }
        else downloadSounds.edit().putString(id, video).apply()
    }

    /**
     * The song cache's key for song [id]'s sound: a picked version ([versions]) is kept under that recording's own id, so
     * the two recordings' bytes never mix. They shared the song's key before, cleared at each pick while the player was
     * still saving the one it had been playing: what it saved after went in under the song, and back on its own
     * recording the song couldn't be read and stopped playing (1.7.9's check, "Woke Up Older").
     */
    fun songCacheKey(id: String): String = versions.streamedOf(id) ?: id

    /**
     * Plays [pick] in [song]'s place from now on (null: its own sound again). Its tempo readings go (they were of the
     * recording that played when it was scanned), and a download comes down again as the new one (each recording keeps
     * its own cached part, [songCacheKey]). Its loudness figures stay: each belongs to the recording it was measured
     * from ([loudnessIndex], 1.1.3), so a pick changing doesn't make them wrong. Playing now, the song starts again
     * where it was.
     */
    fun pickVersion(song: com.prism.music.data.model.Song, pick: com.prism.music.data.SongVersions.Pick?): Boolean {
        val previousPick = versions.picks.value[song.id]
        val previousPickId = previousPick?.id
        if (previousPickId == pick?.id?.takeIf { it != song.id }) return false
        if (pick != null) {
            val storedPick = pick.copy(original = pick.original ?: previousPick?.original ?: song)
            versions.set(song.id, storedPick)
        } else {
            versions.set(song.id, null)
        }
        // The lyrics are looked up under the version's own title and artist from now on (the song's own again when no
        // version is picked); a lyrics page open on it asks again, its state noticing the pick. A pick kept before
        // versions carried their details has no name to search under, so the listener's own stays.
        if (pick == null || pick.song != null) {
            lyrics.setSearchAs(song, pick?.song?.title.orEmpty(), pick?.song?.artistText.orEmpty())
            lyrics.forgetChoice(song)
        }
        soundFrom.remove(song.id)
        setDownloadSound(song.id, null)
        com.prism.music.playback.AudioDiagnostics.log("song", "${song.id} plays as ${pick?.id ?: "itself"} from now on (picked by the listener)")
        scope.launch(Dispatchers.Main) {
            // #328: the queue's copies of it show the version (or the song again) in the notification, the car and widgets.
            player.refreshCovers { it.id == song.id }
            player.reloadIfCurrent(song.id) {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    mixTempo.forget(song.id)
                    waves.forget(song.id)
                    streams.invalidate(song.id)
                    pick?.id?.let(streams::invalidate)
                    // A file on the phone (1.8.3) is there already: a download stays the song's own.
                    if (pick?.id?.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX) != true) downloads.redownloadVersion(song, previousPickId)
                }
            }
        }
        return true
    }

    private val downloadAccounts = java.util.concurrent.ConcurrentHashMap<String, com.prism.music.data.stream.StreamResolver.AccountOverride>()

    fun downloadAccountOf(id: String): com.prism.music.data.stream.StreamResolver.AccountOverride? = downloadAccounts[id]

    fun setDownloadAccount(id: String, account: com.prism.music.data.stream.StreamResolver.AccountOverride?) {
        if (account == null) downloadAccounts.remove(id) else downloadAccounts[id] = account
    }

    private fun resolveAudio(spec: DataSpec, useCaches: Boolean): DataSpec {
        val uri = spec.uri
        if (uri.scheme != "prism") return spec
        val song = uri.lastPathSegment ?: return spec
        // Played (and cached) as the video it plays from, so its bytes never mix with the song's own. Downloads keep
        // the song's own key, so they aren't swapped.
        // A download refused every way comes down as its music video's sound (1.8.7, [downloadSoundOf]), under the song's
        // own key still.
        val sound = if (useCaches) soundFrom[song] else downloadSoundOf(song)
        // A picked version is cached under its own id too ([songCacheKey]); its download is the song's (fetched again
        // as the version when it was picked).
        val id = if (useCaches) sound ?: songCacheKey(song) else song
        if (useCaches) {
            val saved = sound ?: song
            if (downloadCache.fullyCached(saved, spec.position, spec.length)) {
                savedCopyPlays(song, "Downloaded", readFormat(downloadFormats, saved))
                return spec.buildUpon().setKey(saved).build()
            }
            if (playerCache.fullyCached(id, spec.position, spec.length)) {
                savedCopyPlays(song, "Cached", readFormat(cacheFormats, id))
                return spec.buildUpon().setKey(STREAMED + id).build()
            }
            copyFormats.remove(song)
        }
        // The listener's own upload (#101): only their account may play it, so it's asked for that way at once instead of
        // after two refusals.
        if (uri.getQueryParameter("upload") == "1") streams.forAccount(sound ?: song)
        val altAccount = if (!useCaches) downloadAccountOf(song) else null
        val s = try {
            // The song's id, not its version's: the resolver plays the version for it. A music video's sound beside its
            // picture is looked up as the video's own (#558), so a song of the same id never shares its refusals. Only
            // the video's own id: a sound taken from another id ([soundFrom]) is that song's lookup, as on main.
            streams.resolve(
                sound ?: song,
                videoLeg = uri.getQueryParameter("leg") == "video" && (sound == null || sound == song),
                accountOverride = altAccount,
                qualityOverride = if (useCaches) null else settings.current.behavior.downloadQuality.audioQuality,
            ) { picked ->
                // #845: what's loaded of it stays with it when its link is renewed on another network.
                if (useCaches) readFormat(cacheFormats, id)?.takeIf { before ->
                    val metered = app.getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered == true
                    CachedFormat.stays(before, picked, spec.position, playerCache.getCachedBytes(id, 0, Long.MAX_VALUE), metered)
                } else null
            }
        } catch (e: Exception) {
            throw com.prism.music.data.stream.SongStreamException(song, e.message ?: tr(R.string.couldn_t_resolve_stream), e)
        }
        val format = CachedFormat.of(s)
        if (useCaches) cacheFormat(id, format) else downloadFormat(id, format, spec.position)
        streamDetails[song] = (if (useCaches) "Streaming" else "Downloading") to s
        if (useCaches) onStreamResolved?.invoke(song)
        return spec.buildUpon().setUri(s.audioUrl).setKey(if (useCaches) STREAMED + id else id).build()
    }

    /** [id] is downloaded whole, so the player reads it from Downloads ([resolveAudio]). */
    fun downloadedWhole(id: String): Boolean = runCatching { downloadCache.fullyCached(id, 0, C.LENGTH_UNSET.toLong()) }.getOrDefault(false)

    /** The format (itag) each download's bytes are in so far, kept so a later part never comes from another one. */
    private val downloadFormats = app.getSharedPreferences("download_formats", android.content.Context.MODE_PRIVATE)

    /**
     * A download that stopped part-way and starts again later can be given another format (the account's link was
     * refused and the next came from elsewhere, or the network changed the quality). Its two parts were stitched
     * into one file nothing could read: GitHub #183, "Skipping atom with length > 2147483647" from Downloads while the
     * song streamed fine. When the format changed, what was saved goes and the download starts over.
     */
    private fun downloadFormat(id: String, format: CachedFormat, position: Long) {
        val before = readFormat(downloadFormats, id)
        // 1.8.7: the same itag can be another file (another length, the volume-levelled variant): only the same file
        // carries on. A download recorded before 1.8.7 (its itag alone) that stopped part-way starts over once.
        if (before?.sameFile(format) != true && (position > 0 || downloadCache.getCachedBytes(id, 0, Long.MAX_VALUE) > 0)) {
            runCatching { downloadCache.removeResource(id) }
            downloadFormats.edit().putString(id, format.encode()).apply()
            com.prism.music.playback.AudioDiagnostics.log("download", "$id came as ${format.encode()}, not ${before?.encode() ?: "unrecorded"} as before: starting it over")
            throw IOException(tr(R.string.the_song_s_format_changed_part))
        }
        if (before != format) downloadFormats.edit().putString(id, format.encode()).apply()
    }

    /** Which file [id]'s saved bytes came as ([CachedFormat]; an Int before 1.8.7, the itag alone). Null: not recorded. */
    private fun readFormat(prefs: android.content.SharedPreferences, id: String): CachedFormat? = runCatching {
        try {
            CachedFormat.decode(prefs.getString(id, null))
        } catch (_: ClassCastException) {
            CachedFormat.decode(prefs.getInt(id, 0))
        }
    }.getOrNull()

    /** A saved copy of [song] plays ([source]: "Downloaded" or "Cached"), as [format]: Stats for nerds says which. */
    private fun savedCopyPlays(song: String, source: String, format: CachedFormat?) {
        if (format != null) copyFormats[song] = format else copyFormats.remove(song)
        // This session's stream is kept for the stats only when it's the same file as the copy: otherwise the copy's
        // own format (worked out from its size) shows, not a stream that isn't playing (#373).
        val stream = streamDetails[song]?.second?.takeIf { format != null && CachedFormat.of(it).sameFile(format) }
        streamDetails[song] = source to stream
        onStreamResolved?.invoke(song)
    }

    /** The format (itag) each song's cached part came in (1.7.8), so a later part never comes from another one. */
    private val cacheFormats = app.getSharedPreferences("cache_formats", android.content.Context.MODE_PRIVATE)

    /**
     * The song cache's side of [downloadFormat] (Reddit, 1.7.7: "Element 134 must be in a TrackEntry" on one song every
     * time): what's cached of [id] from another format goes before today's stream adds to it. Before 1.7.8 nothing was
     * recorded; such a song is caught when it can't be read ([forgetCachedAudio] from the player).
     */
    private fun cacheFormat(id: String, format: CachedFormat) {
        val before = readFormat(cacheFormats, id)
        if (before == format) return
        // 1.8.7 (plan 4.2): another file of the same itag (another length, the volume-levelled variant) isn't joined
        // on either: that made a malformed WebM that stopped seconds in. What's cached of it goes, not mixed.
        if (!CachedFormat.mayAdd(before, format, playerCache.getCachedBytes(id, 0, Long.MAX_VALUE) > 0)) {
            runCatching { playerCache.removeResource(id) }
            com.prism.music.playback.AudioDiagnostics.log("stream", "$id came as ${format.encode()}, not ${before?.encode() ?: "unrecorded"} as cached: its cached part goes")
        }
        cacheFormats.edit().putString(id, format.encode()).apply()
    }

    /**
     * [format] may be saved under [key]: nothing of it is cached yet, or what is came as that same file (recorded for
     * it, as the player's stream does). Blocking (the cache's own lock).
     */
    private fun sameFormat(key: String, format: CachedFormat): Boolean {
        val before = readFormat(cacheFormats, key)
        val cached = playerCache.getCachedBytes(key, 0, Long.MAX_VALUE) > 0
        if (!CachedFormat.mayAdd(before, format, cached)) {
            com.prism.music.playback.AudioDiagnostics.log("stream", "$key: not saved ahead as ${format.encode()}, its cached part is ${before?.encode() ?: "unrecorded"}")
            return false
        }
        if (before != format) cacheFormats.edit().putString(key, format.encode()).apply()
        return true
    }

    /** [id]'s cached part can't be read: it goes, with its format. Blocking (the cache's own lock). */
    fun forgetCachedAudio(id: String) {
        val key = songCacheKey(id)
        runCatching { playerCache.removeResource(key) }
        cacheFormats.edit().remove(key).apply()
    }

    /**
     * A feed episode's cached spans go (I299, #817): the host sent another file than the one cached. Its only key is the
     * episode's id ([rssDataSourceFactory]). Blocking (the cache's own lock), so off the main thread.
     */
    fun forgetRssAudio(id: String) {
        runCatching { playerCache.removeResource(id) }
    }

    /** A download was removed (or is being fetched again): its format no longer binds the next one. */
    fun forgetDownloadFormat(id: String) = downloadFormats.edit().remove(id).apply()

    /** The format (itag) a download came down in, when it's known (recorded since 1.7.7.1). */
    fun downloadedItag(id: String): Int? = readFormat(downloadFormats, id)?.itag

    companion object {
        /** The mark on a streamed song's key: Downloads holds no such key ([playbackDataSourceFactory]). */
        private const val STREAMED = "streamed:"
        /** The swipe feed's googlevideo chunk ([feedHttp]). */
        private const val FEED_CHUNK_BYTES = 256L * 1024

        /** The saved preferences [downloadSoundOf] reads (with the downloads in a backup). */
        const val DOWNLOAD_SOUNDS = "download_sound_from"

        /** Sync's computers' last addresses that worked ([syncLink]): this phone's network, never in a backup. */
        const val SYNC_ADDRESSES = "sync_link_addresses"

        /**
         * The key a music video's picture is read by ([videoDataSourceFactory]); [whole]: all of it is saved in Downloads.
         * One that isn't streams under a key Downloads never holds, as a song does: read under the download's own key, a
         * part saved at another quality was read as far as it reached and the stream went on from there, two files
         * joined into one nothing could read (#411: "Skipping atom with length > 2147483647" at ~1:08, every retry).
         */
        internal fun pictureKey(id: String, whole: Boolean): String = if (whole) "video:$id" else "${STREAMED}video:$id"

        /**
         * [upstream], telling [invalidate] the song (from the key it's read by) whose link YouTube turned away, and whether
         * that was a refusal (403), so its next lookup gets a fresh link: the prebuffer's (1.8.7, #408), as a download's
         * and a picture's.
         */
        internal fun forgetsRefused(upstream: DataSource, invalidate: (String, Boolean) -> Unit): DataSource =
            ForgetOnForbidden(upstream) { key, code -> invalidate(key.removePrefix(STREAMED).removePrefix("video:"), code == 403) }

        /**
         * Records [id]'s full length in [cache] once all of it is saved there. The cache only learns a length from a
         * request without one (a song played through); Load ahead's request names its length, so a song it saved whole
         * didn't count as whole, and offline Prism asked the network for it and skipped it (#213).
         */
        fun markWhole(cache: Cache, id: String, length: Long) {
            if (length <= 0 || !cache.isCached(id, 0, length)) return
            runCatching { cache.applyContentMetadataMutations(id, ContentMetadataMutations().also { ContentMetadataMutations.setContentLength(it, length) }) }
        }
    }

    /**
     * Gets a song ready to start the moment it's picked: its stream is resolved (the slow part, 1–2 s through
     * NewPipe) and, on Wi-Fi, its first ~10 seconds are saved into the song cache, so playback opens on bytes
     * already here instead of waiting on googlevideo. Blocking; call it off the main thread.
     */
    fun warmUp(
        id: String, whole: Boolean = false, cellular: Boolean = false,
        /** For Sing: waits while the player loads even the song itself, so the two never fetch it side by side. */
        forSing: Boolean = false,
        /** The caller has waited for the playing song already ([waitForPlaying]). */
        waited: Boolean = false,
        /** Handed the download as it starts (Sing stops it when it lets go of the song). */
        writer: ((androidx.media3.datasource.cache.CacheWriter) -> Unit)? = null,
    ) {
        if (id.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX)) return // a file on the phone is ready already
        if (versions.fileOf(id) != null) return // and so is one picked to play in the song's place
        if (id.startsWith(com.prism.music.data.model.Song.RSS_PREFIX)) return // an hour of a feed's audio isn't fetched on the chance
        if (network.isOfflineMode()) return
        if (downloadCache.fullyCached(id, 0, C.LENGTH_UNSET.toLong())) return
        // Whole in the song cache too: it plays from there, with nothing to look up (#845).
        if (playerCache.fullyCached(songCacheKey(id), 0, C.LENGTH_UNSET.toLong())) return
        // Data saver on mobile data pauses prefetching ahead (a song opened for Sing is the listener's own ask).
        if (dataSaving() && !forSing) return
        if (!waited) yieldToPlaying(if (forSing) null else id)
        val s = runCatching { streams.resolve(id) }.getOrNull() ?: return // live streams and failures: nothing to save
        val metered = app.getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered == true
        // On mobile data only when allowed (Settings → Load ahead on mobile data).
        if (metered && !cellular) return
        // [whole] (Settings → Load ahead): the whole song, so it plays without buffering; it needs the stream's size.
        if (whole && s.contentLength <= 0) return
        // Saved under the key the player reads it by (a picked version's own, [songCacheKey]).
        val key = songCacheKey(id)
        val bytes = if (whole) s.contentLength else PREBUFFER_BYTES.let { if (s.contentLength > 0) minOf(it, s.contentLength) else it }
        if (playerCache.isCached(key, 0, bytes)) return
        // Never added to a part cached in another format (1.8.1): the player's own stream keeps to the format it began
        // in ([cacheFormat]); saving the rest from another one joined two files into one nothing could read, kept till the
        // cache was cleared (Sing on a TV, Reddit: "I have to uninstall and reinstall the app to restore playback").
        val format = CachedFormat.of(s)
        if (!sameFormat(key, format)) return
        val spec = DataSpec.Builder().setUri(s.audioUrl).setKey(key).setPosition(0).setLength(bytes).build()
        // A link YouTube turns away here is forgotten (1.8.7, #408), as a download's is: the player would otherwise open
        // the song on the same refused link the prebuffer was given.
        val upstream = forgetsRefused(OkHttpDataSource.Factory(streamHttp).createDataSource()) { song, refused -> streams.invalidate(song, refused) }
        val source = CacheDataSource(playerCache, upstream)
        runCatching { androidx.media3.datasource.cache.CacheWriter(source, spec, null, null).also { writer?.invoke(it) }.cache() }
            // Saved whole: say so, so it plays from here offline too (#213).
            .onSuccess { if (whole) markWhole(playerCache, key, s.contentLength) }
            .onFailure { android.util.Log.w("PrismStream", "Couldn't save the start of $id ahead: $it") }
    }

    /**
     * Getting another song ready waits (up to [YIELD_MS]) while the song that's playing is loading, at its start or in a
     * stall. Resolving is heavy (NewPipe makes several requests and runs YouTube's player code), and several at once
     * slowed each other down: on the phone, resolves that took ~2 s on their own took 3–6 s side by side, the playing
     * song's own among them. [id]: the song being got ready (no wait when it's the one playing); null always waits.
     * Blocking; call it off the main thread.
     */
    fun yieldToPlaying(id: String?) {
        // Called as a song changes: the player's "loading" reaches this side a moment after the change itself. With
        // nothing playing or loading, and no song just changed, there's nothing to wait for: a walk getting a whole set
        // ready ("Update music videos") paid this quarter second on every video, often more than the resolve itself.
        val quiet = !player.isPlaying.value && !player.buffering.value &&
            android.os.SystemClock.elapsedRealtime() - songStartedAt > 1_000
        if (!quiet) Thread.sleep(250)
        val until = android.os.SystemClock.elapsedRealtime() + YIELD_MS
        while (playingLoads(id) && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(150)
    }

    /**
     * The sources for a player of Prism's own beside the main one (Sleep scores' preview, a Replay story's music): the
     * main player's streams and caches, and the platform's file reader for a song on the phone, whose content:// or file:
     * address the stream source can't open. One place, so the side players can't drift from the main one again.
     */
    fun sidePlayerSources(context: android.content.Context): androidx.media3.exoplayer.source.MediaSource.Factory =
        com.prism.music.playback.PrismMediaSourceFactory(
            playbackDataSourceFactory(), videoDataSourceFactory(), androidx.media3.datasource.DefaultDataSource.Factory(context),
        )

    /**
     * [song] as a side player plays it: from the file on the phone the main player would pick ([localFileFor]: a local
     * song, a version picked as a file, your own copy where those settings are on), else streamed. Reads the phone's
     * file list, so it's called off the main thread where it can be.
     */
    fun sidePlayerItem(song: com.prism.music.data.model.Song): androidx.media3.common.MediaItem {
        val file = runCatching { localFileFor(song) }.getOrNull()
        return if (file != null) song.toMediaItem(localFile = file, localReady = true) else song.toMediaItem()
    }

    /**
     * [yieldToPlaying] without holding a thread, and over as soon as the job is cancelled (1.9.1): each skip waited on a
     * thread of its own, so a run of quick skips on a slow connection took them all, and saving a setting waited too.
     */
    suspend fun waitForPlaying(id: String?) {
        kotlinx.coroutines.delay(250)
        val until = android.os.SystemClock.elapsedRealtime() + YIELD_MS
        while (playingLoads(id) && android.os.SystemClock.elapsedRealtime() < until) kotlinx.coroutines.delay(150)
    }

    private fun playingLoads(id: String?): Boolean = player.buffering.value && (id == null || player.currentSong.value?.id != id)
    /**
     * Download cache → song cache → network, with prism:// URIs resolved lazily. Only a whole download is read from
     * Downloads: a song that streams (or plays from the song cache) has its key marked [STREAMED], which Downloads never
     * holds, and the song cache reads it without the mark. Before, a download still coming down was read as far as it
     * had got, and the stream went on from there: another version's (1.7.9's check, "Woke Up Older"), or another
     * format's, and the two couldn't be read as one.
     */
    fun playbackDataSourceFactory(): DataSource.Factory {
        val upstream = OkHttpDataSource.Factory(streamHttp)
        val songCache = CacheDataSource.Factory()
            .setCache(playerCache)
            .setCacheKeyFactory { it.key?.removePrefix(STREAMED) ?: it.uri.toString() }
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val downloadsFirst = CacheDataSource.Factory()
            .setCache(downloadCache)
            .setUpstreamDataSourceFactory(songCache)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val songs = ResolvingDataSource.Factory(downloadsFirst) { spec -> resolveAudio(spec, true) }
        val rss = rssDataSourceFactory()
        return DataSource.Factory { com.prism.music.data.podcast.RssOrSongSource(rss.createDataSource(), songs.createDataSource()) }
    }

    /**
     * 1.9.0 swipe feed: googlevideo read in 256 KB chunks, not the player's 1 MB ones (each with the next fetched ahead).
     * A card reads a few KB of the file's header and ~0.3 MB of its clip; with 1 MB chunks a 20 s snippet cost ~2.8 MB on
     * the wire in the trial, with these and a clip ~1.35 MB (`.claude/trials-1.9.0/feed.md`).
     */
    private val feedHttp: OkHttpClient by lazy {
        val chunks = http.newBuilder().addNetworkInterceptor(com.prism.music.data.stream.NetFamily.Tag).build()
        val ipv4 = chunks.newBuilder().dns(com.prism.music.data.stream.Ipv4OnlyDns()).build()
        val watch = com.prism.music.data.stream.StreamWatch { url, code, family -> resolverMade?.fetched(url, code, family) }
        http.newBuilder()
            .addInterceptor(YouTubeStreamInterceptor(chunks, chunkSize = FEED_CHUNK_BYTES, ipv4Client = ipv4, watch = watch, refusedChunk = com.prism.music.data.stream.Media3RefusedChunk))
            .addNetworkInterceptor(com.prism.music.data.stream.NetFamily.Tag)
            .build()
    }

    /**
     * The swipe feed's songs (prism://audio/<id>): the same lookup, Downloads and song cache as the player's
     * ([playbackDataSourceFactory]), so "Play the whole song" starts on the bytes a card already has, but fetched in
     * [feedHttp]'s small chunks. A link YouTube turns away is forgotten, so the card's one retry gets a fresh one.
     */
    fun feedDataSourceFactory(): DataSource.Factory {
        val upstream = DataSource.Factory { forgetsRefused(OkHttpDataSource.Factory(feedHttp).createDataSource()) { song, refused -> streams.invalidate(song, refused) } }
        val songCache = CacheDataSource.Factory()
            .setCache(playerCache)
            .setCacheKeyFactory { it.key?.removePrefix(STREAMED) ?: it.uri.toString() }
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val downloadsFirst = CacheDataSource.Factory()
            .setCache(downloadCache)
            .setUpstreamDataSourceFactory(songCache)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return ResolvingDataSource.Factory(downloadsFirst) { spec -> resolveAudio(spec, true) }
    }

    /** [com.prism.music.data.podcast.RssGuard]'s client for a feed's own files, its bytes counted too (#845). */
    private fun rssHttp(kind: DataKind): OkHttpClient =
        com.prism.music.data.podcast.RssGuard.audioClient(TestHooks.network).newBuilder().addNetworkInterceptor(dataUse).build().countedAs(kind)

    /**
     * An episode from a feed: the song cache (it's seeked around in, as any episode is), then its own audio link through
     * [com.prism.music.data.podcast.RssGuard]'s client, which holds nothing of YouTube's.
     */
    private fun rssDataSourceFactory(): DataSource.Factory {
        val feedHttp = OkHttpDataSource.Factory(
            rssHttp(DataKind.AUDIO).newBuilder()
                .eventListenerFactory(usageEventListener(com.prism.music.data.UsageCategory.AUDIO))
                .build(),
        )
            .setUserAgent(com.prism.music.data.podcast.RssGuard.userAgent)
        val cached = CacheDataSource.Factory()
            .setCache(playerCache)
            .setUpstreamDataSourceFactory(feedHttp)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return ResolvingDataSource.Factory(cached) { spec ->
            val id = spec.uri.lastPathSegment.orEmpty()
            val link = rssPodcasts.audioUrl(id) ?: throw com.prism.music.data.podcast.RssException(com.prism.music.data.podcast.RssProblem.EPISODE_GONE)
            streamDetails[id] = "Podcast feed" to null
            onStreamResolved?.invoke(id)
            spec.buildUpon().setUri(link).setKey(id).build()
        }
    }

    /** A music video's picture: from Downloads when all of it is saved there (key `video:<id>`), else streamed (never cached, [pictureKey]). */
    fun videoDataSourceFactory(): DataSource.Factory {
        val http = OkHttpDataSource.Factory(streamHttp)
        val downloadsFirst = CacheDataSource.Factory()
            .setCache(downloadCache)
            // A link YouTube turns away is forgotten (and its next lookup goes through NewPipe), as for songs.
            .setUpstreamDataSourceFactory { ForgetOnForbidden(http.createDataSource()) { key, code -> streams.invalidate(key.removePrefix(STREAMED).removePrefix("video:"), refused = code == 403) } }
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val songs = ResolvingDataSource.Factory(downloadsFirst) { spec ->
            val id = spec.uri.lastPathSegment
            if (spec.uri.scheme != "prism" || id == null) spec
            else if (downloadCache.fullyCached("video:$id", spec.position, spec.length)) spec.buildUpon().setKey(pictureKey(id, whole = true)).build()
            else spec.buildUpon().setUri(resolveVideoUrl(id)).setKey(pictureKey(id, whole = false)).build()
        }
        val rss = rssVideoDataSourceFactory()
        return DataSource.Factory { com.prism.music.data.podcast.RssOrSongSource(rss.createDataSource(), songs.createDataSource()) }
    }

    /**
     * I307b: an episode from a feed that publishes a video file, in video mode: that file, read through the feed
     * client ([com.prism.music.data.podcast.RssGuard]'s, which holds nothing of YouTube's), never kept in a cache (a
     * video is big, and Downloads don't take feed episodes).
     */
    private fun rssVideoDataSourceFactory(): DataSource.Factory = com.prism.music.data.podcast.rssVideoDataSourceFactory(
        { id -> rssPodcasts.videoUrl(id) },
        OkHttpDataSource.Factory(rssHttp(DataKind.VIDEO)).setUserAgent(com.prism.music.data.podcast.RssGuard.userAgent),
    )

    /** I307b: [song] is an episode from a feed, and the feed publishes a video file for it. */
    fun hasRssVideo(song: com.prism.music.data.model.Song): Boolean = com.prism.music.data.podcast.rssHasVideo(song) { rssPodcasts.videoUrl(it) }

    private fun resolveVideoUrl(id: String): android.net.Uri {
        val s = try { streams.resolve(id, withVideo = true) } catch (e: Exception) { throw com.prism.music.data.stream.SongStreamException(id, e.message ?: tr(R.string.couldn_t_resolve_stream), e) }
        return android.net.Uri.parse(s.videoUrl ?: throw com.prism.music.data.stream.SongStreamException(id, "No video stream available"))
    }

    /**
     * Live streams: prism://live/<id> becomes the stream's HLS manifest; its playlists and segments are plain GETs
     * (not the POST-and-range dance [YouTubeStreamInterceptor] does for files), and nothing is cached.
     */
    fun liveDataSourceFactory(): DataSource.Factory =
        ResolvingDataSource.Factory(OkHttpDataSource.Factory(http).setUserAgent(com.prism.music.data.stream.DESKTOP_UA)) { spec ->
            val id = spec.uri.lastPathSegment
            if (spec.uri.scheme != "prism" || id == null) spec else {
                val url = try { streams.liveManifest(id) } catch (e: Exception) { throw IOException(e.message ?: tr(R.string.couldn_t_load_the_live_stream), e) }
                streamDetails[id] = "Live" to streamDetails[id]?.second
                onStreamResolved?.invoke(id)
                spec.buildUpon().setUri(url).build()
            }
        }

    /** Song downloads (prism://audio/<id>) and saved music videos' pictures (prism://video/<id>). */
    fun downloadDataSourceFactory(): DataSource.Factory {
        val http = OkHttpDataSource.Factory(streamHttp.countedAs(DataKind.DOWNLOADS))
        // A link YouTube turns away (it ran out mid-download) is forgotten, so the download's next try gets a fresh one
        // (#55): it used to try the same dead link until the download failed.
        // (A download coming down as its music video's sound forgets the video's link: that's the one it was given.)
        val upstream = DataSource.Factory {
            ForgetOnForbidden(http.createDataSource()) { key, code ->
                val id = key.removePrefix("video:")
                if (!key.startsWith("video:") && downloadAccountOf(id) != null) return@ForgetOnForbidden
                streams.invalidate(if (key.startsWith("video:")) id else downloadSoundOf(id) ?: id, refused = code == 403)
            }
        }
        return ResolvingDataSource.Factory(upstream) { spec ->
            val id = spec.uri.lastPathSegment
            if (spec.uri.scheme == "prism" && spec.uri.authority == "video" && id != null) {
                spec.buildUpon().setUri(resolveVideoUrl(id)).setKey("video:$id").build()
            } else resolveAudio(spec, false)
        }
    }

    /**
     * A radio or mix's queue from YouTube Music, as songs when Settings → Playback → "Songs, not videos" is on (#39), with
     * each song's music video remembered for the Video button. [keepFirst]: a station's first item stays as it is
     * (it can be a live stream).
     */
    suspend fun radio(
        videoId: String?, playlistId: String?, params: String? = null, continuation: String? = null, keepFirst: Boolean = false,
    ): com.prism.music.data.model.NextResult {
        val r = ytm.next(videoId, playlistId, params, continuation)
        plays.learnAll(r.songPairs(), com.prism.music.data.meta.PairSource.RADIO)
        val base = if (settings.current.radioSongsOnly) r.songsOnly(keepFirst) else r
        // I38 (#625): disliked songs stay out of YouTube's mixes and radios.
        val filtered = base.copy(songs = com.prism.music.data.foryou.MadeForYou.filterRadio(base.songs, library.dislikedIds.value, keepFirst))
        return filtered.also { queue.counterparts.putAll(it.counterparts) }
    }

    /** Animated-cover clips on the phone: recently played, and saved (from the player, by album, or with downloads). */
    val canvasStore by lazy { com.prism.music.data.canvas.CanvasStore(app, canvasHttp, canvas, ytm, databaseProvider, scope, recentMaxBytes = canvasRecentBytes) }
    /** 1.8.6: Canvas loops cut from music videos, kept as small files (recent ones in the cache, downloads' for good). */
    val clipFiles by lazy {
        com.prism.music.data.canvas.ClipFiles(File(app.cacheDir, "canvas_clips"), File(app.filesDir, "canvas_clips")) {
            // One 400 MB for everything recent that Canvas keeps (the settings say so): loops get what the animated covers leave,
            // never under 100 MB. #535: on a TV, one 128 MB, never under 32 MB.
            (canvasRecentBytes - canvasStore.recentBytes).coerceAtLeast(canvasRecentBytes / 4)
        }
    }
    val canvasClips by lazy {
        // 1.8.7: the player answer the finder had for a video is the one the fetch right after it uses.
        val answers = com.prism.music.data.canvas.PlayerAnswers()
        com.prism.music.data.canvas.ClipRepository(
            db.canvasClips(),
            com.prism.music.data.canvas.ClipFinder.create(ytm, innerTube, http.countedAs(DataKind.VIDEO), answers = answers),
            com.prism.music.data.canvas.ClipFetcher(streamHttp.countedAs(DataKind.VIDEO), { id -> kotlinx.coroutines.withContext(Dispatchers.IO) { innerTube.visionOsPlayer(id) } }, clipFiles, answers = answers),
        ).apply { files = clipFiles; refiner = com.prism.music.data.canvas.ClipDecode }
    }
    /** 1.8.6: the next two songs' loops got ready on Wi-Fi, and downloads' kept with them (plan-canvas 4.8). */
    val canvasAhead by lazy {
        com.prism.music.data.canvas.CanvasAhead(scope, object : com.prism.music.data.canvas.CanvasAhead.Facts {
            override fun settings() = settings.current
            override fun metered() = network.isOfflineMode() ||
                app.getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered == true
            // A TV shows no Canvas loops (its player has none): nothing is fetched for them there.
            override fun inSight() = playerInSight() && !isTv
            // The song's loop switched off (its animated cover's own switch is read in hasCover).
            override fun hidden(songId: String) = songId in canvas.hiddenLoops.value
            override fun saved(song: com.prism.music.data.model.Song) = canvas.isSaved(song)
            override fun savedById(songId: String) = canvas.saved.value.has(songId, null)
            override suspend fun choice(songId: String) = canvasClips.choice(songId)
            // Only an animated cover that may play counts ([canvasCoverWanted]): one that may not leaves room for the loop.
            // 1.8.7.6: Spotify's canvas is not counted (nor asked) here: it is never kept with a download (plan D5), so a
            // downloaded song keeps its loop from the video for when Spotify can't be asked.
            override suspend fun hasCover(song: com.prism.music.data.model.Song) =
                com.prism.music.data.canvas.canvasCoverWanted(settings.current, song.id in canvas.hidden.value) && canvas.canvasFor(song, spotifyOk = false) != null
            override suspend fun prepare(song: com.prism.music.data.model.Song, height: Int, saved: Boolean, allowed: () -> Boolean) =
                canvasClips.prepare(song, height, saved, allowed)
            override suspend fun videoOf(songId: String) = canvasClips.row(songId)?.videoId
            override fun unsave(videoId: String) = clipFiles.unsave(videoId)
        })
    }
    fun songCacheBytes(): Long = runCatching { playerCache.cacheSpace }.getOrDefault(0)

    fun clearSongCache() {
        runCatching { playerCache.keys.toList().forEach { playerCache.removeResource(it) } }
    }

    /**
     * #535: every cache Prism keeps, for "Clear cache": songs kept from streaming (not Smart Downloads' picks, which are
     * downloads), pictures, recently played animated covers and loops, pictures made for sharing.
     */
    val caches by lazy {
        val share = File(app.cacheDir, "share")
        fun images() = runCatching { coil3.SingletonImageLoader.get(app).diskCache }.getOrNull()
        com.prism.music.data.AppCaches(
            listOf(
                com.prism.music.data.AppCaches.Part("songs", ::songCacheBytes, ::clearSongCache),
                com.prism.music.data.AppCaches.Part("pictures", { images()?.size ?: 0L }, { images()?.clear() }),
                com.prism.music.data.AppCaches.Part("animated covers", { canvasStore.recentBytes }, { canvasStore.clearRecent() }),
                com.prism.music.data.AppCaches.Part("loops", { clipFiles.recentBytes }, { clipFiles.clearRecent() }),
                com.prism.music.data.AppCaches.Part("shared pictures", { com.prism.music.data.AppCaches.dirBytes(share) }, { com.prism.music.data.AppCaches.emptyDir(share) }),
            ),
        )
    }

    // Last, once every part phone sync reads is made: sync's controls are taken off the main thread, never on a TV; with
    // a computer paired (now or later) they build the phone's sync ([phoneSync]), which answers the computer from then on.
    init {
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (handoff.isTv) return@launch
            val control = runCatching { sync }.getOrNull() ?: return@launch
            // A computer just paired is asked about once a sync has reached it.
            once.watch(control)
        }
        // The playlist mirror starts last too: its first sync asks [mirrorLeavesOut], which reads the Prism Account and
        // Spotify, made (lazily) from parts declared after it.
        playlistMirror.start()
    }
}

/** How the PC's library sync reads a form on the phone (see [AppContainer.pcAudioLocation]). */
internal sealed interface PcAudioLocation {
    /** A file or a content URI (a local file, a picked version, a matched lossless file). */
    class File(val uri: android.net.Uri) : PcAudioLocation

    /** A finished download or a wholly cached song, read straight from [cache] at any offset (no scratch copy). */
    class Cached(val cache: Cache, val key: String, val length: Long) : PcAudioLocation
}
