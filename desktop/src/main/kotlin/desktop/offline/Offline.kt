package desktop.offline

import androidx.compose.runtime.staticCompositionLocalOf
import com.prism.music.R
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.data.DesktopDatabase
import desktop.player.PlayerController
import desktop.player.TrackOpener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/** Offline and your files for the screens (null where this run has none: tests, or no data folder). */
val LocalOffline = staticCompositionLocalOf<Offline?> { null }

/** How far into the queue the player is followed for Load ahead (its largest choice is 3). */
private const val UP_NEXT = 3

/** How long after a song starts downloading it should be, so the stream is under way first (the phone's waits). */
private const val DOWNLOAD_ON_STREAM_DELAY_MS = 1_500L
private const val DOWNLOAD_AHEAD_DELAY_MS = 2_000L
private const val DOWNLOAD_AHEAD_GAP_MS = 750L

/**
 * Offline and your files (milestone 6, B22-B27), put together once in Main: the downloads, the network check, and what
 * the player plays a song from when a file of it is here. The screens reach it through [LocalOffline]; the player
 * through [opener].
 */
class Offline(
    val downloads: DesktopDownloads,
    val network: DesktopNetwork,
    val covers: OfflineCovers,
    /** Playlists kept downloaded (B23); null without the settings to keep them in. */
    val kept: KeptPlaylists? = null,
    private val scope: CoroutineScope? = null,
    /** Load ahead and the song cache's space (B23); null without the settings. */
    val songCache: SongCache? = null,
    /** Smart Downloads (B23); null without a database or the settings. */
    val smart: DesktopSmartDownloads? = null,
    /** The data folder (pages kept for offline live in <data>\offline). */
    private val dataDir: File = File(System.getProperty("java.io.tmpdir"), "prism-offline"),
    /** Your music folders (B25); null in tests that don't need them. */
    val local: LocalLibrary? = null,
    /** Your files in place of streams (B25). */
    private val ownFiles: OwnFileMatcher? = null,
    /** The lyrics (B27: saved into files from there). */
    private val lyrics: () -> com.prism.music.data.lyrics.LyricsRepository? = { null },
    private val settings: () -> com.prism.music.data.prefs.AppSettings? = { null },
    /** Prism's own playlists and saved lists (Library playlists); null in tests without them. */
    val ownLibrary: desktop.library.OwnLibrary? = null,
    /** Saved animated covers with downloads (DesktopCanvasStore); null until Main wires it. */
    canvasStore: desktop.canvas.DesktopCanvasStore? = null,
    /** Saved music videos for offline (VideoDownloads); null in tests without them. */
    videoDownloads: VideoDownloads? = null,
    /** Local lossless/lossy files matched to songs (LosslessSync); null in tests without them. */
    losslessSync: LosslessSync? = null,
) : AutoCloseable {
    @Volatile var canvasStore: desktop.canvas.DesktopCanvasStore? = canvasStore
    @Volatile var videoDownloads: VideoDownloads? = videoDownloads
    @Volatile var losslessSync: LosslessSync? = losslessSync
    /** Injectable hook: whether Download videos when you play them acts now (default reads [settings]); Main can wire video mode. */
    @Volatile var videoMode: () -> Boolean = { settings()?.behavior?.downloadVideoOnStream == true }
    /** Injectable clears for Storage resources (settings hooks; null: safe folder clears). */
    @Volatile var clearStems: (() -> Unit)? = null
    @Volatile var clearModels: (() -> Unit)? = null
    @Volatile var clearImageCache: (() -> Unit)? = null
    /** Songs marked Not for me (Saved while playing leaves them out); Main wires dislikes. */
    @Volatile var dislikedIds: () -> Set<String> = { emptySet() }

    /** The music video sound overrides (playback fallbacks this run and persistent download sounds). */
    val soundFrom: SoundFrom get() = downloads.soundFrom
    /** UI-facing aliases: the downloads by song id and the songs marked to skip in lists. */
    val indexedDownloads: kotlinx.coroutines.flow.StateFlow<Map<String, DownloadInfo>> get() = downloads.downloads
    val downloadSkips: kotlinx.coroutines.flow.StateFlow<Set<String>> get() = downloads.skips

    @Volatile private var player: PlayerController? = null
    @Volatile private var lyricsJob: kotlinx.coroutines.Job? = null
    private val lyricsLock = Any()
    /**
     * When each downloaded song's lyrics were last looked for (the phone's "download_lyrics" prefs). The one shared
     * instance for this data folder: ScanServices/LyricsPass read and write the same file, and a second FilePrefs
     * would overwrite their timestamps with an old map copy.
     */
    private val lyricTries by lazy {
        android.content.FilePrefsContext.shared(File(dataDir, "prefs"))
            .getSharedPreferences("download_lyrics", android.content.Context.MODE_PRIVATE)
    }

    /** The liked songs, newest first (set in Main from the database). */
    @Volatile var likedSongs: () -> List<Song> = { emptyList() }

    /**
     * "Download liked songs automatically" turned on: every song liked so far downloads, as on the phone. From then on a
     * new like downloads by itself (desktop.data.YouTubeLibraryActions).
     */
    fun likesSwitchedOn() {
        val all = { downloads.downloadAll(likedSongs()) }
        scope?.launch(Dispatchers.IO) { runCatching(all) } ?: runCatching(all)
    }

    private val _notices = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** Short words for the listener (the window's status line): a lyrics save, files that won't open. */
    val notices: kotlinx.coroutines.flow.SharedFlow<String> = _notices

    fun notice(words: String) { _notices.tryEmit(words) }

    /** Download on a playlist's page: it stays downloaded (its new songs come down by themselves), or stops. */
    fun keepPlaylist(id: String, keep: Boolean) {
        val k = kept ?: return
        if (!com.prism.music.download.PlaylistDownloads.canKeep(id)) return
        k.set(id, keep)
        if (keep) scope?.launch(Dispatchers.IO) { runCatching { k.sync(com.prism.music.download.PlaylistDownloads.keepKey(id), force = true) } }
    }

    /** L3 (the phone's KeptPlaylists.added): a song just added to [playlistId] comes down now when it's kept. */
    fun addedToPlaylist(playlistId: String, songs: List<Song>) {
        kept?.added(playlistId, songs)
    }

    /**
     * Looks for the lyrics of the finished downloads and local files that have none yet (or only plain ones), at most
     * once every three days per song unless [force] ("Get missing lyrics"). The download completion and network return
     * call it without [force]; a background pass over the library belongs to Scans (desktop/scan).
     */
    fun retryMissingLyrics(force: Boolean = false) {
        val repo = lyrics() ?: return
        if (!network.isOnline() || com.prism.music.data.OfflineMode.active) return
        val s = scope ?: return
        synchronized(lyricsLock) {
            if (lyricsJob?.isActive == true && !force) return
            val previous = lyricsJob
            previous?.cancel()
            val job = s.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[kotlinx.coroutines.Job]
                try {
                    // A replaced pass finishes first: it must not stamp a song after it was cancelled.
                    previous?.join()
                    currentCoroutineContext().ensureActive()
                    val list = (downloads.completedSongs() + local?.tracks?.value.orEmpty().map { it.song }).distinctBy { it.id }
                    val t = System.currentTimeMillis()
                    for (song in list) {
                        currentCoroutineContext().ensureActive()
                        if (!network.isOnline()) break
                        val have = try {
                            repo.savedLevel(song)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            0
                        }
                        if (have >= 3) continue
                        val last = lyricTries.getLong(song.id, 0L)
                        if (!force && t - last < 3 * 86_400_000L) continue
                        var completed = false
                        try {
                            repo.download(song)
                            completed = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // A failed look-up is not stamped: it can try again at the next check.
                        }
                        // Stamp only a completed, non-cancelled attempt that is still the current pass.
                        currentCoroutineContext().ensureActive()
                        val stillCurrent = self?.isActive == true && synchronized(lyricsLock) { lyricsJob === self }
                        if (completed && stillCurrent) {
                            runCatching { lyricTries.edit().putLong(song.id, System.currentTimeMillis()).apply() }
                        }
                    }
                } finally {
                    synchronized(lyricsLock) { if (lyricsJob === self) lyricsJob = null }
                }
            }
            lyricsJob = job
            job.start()
        }
    }

    /** The file [song] plays from on this computer, or null for the stream. */
    fun matchedFileId(song: Song): String? = ownFiles?.fileFor(song)?.id

    /** The file [song] plays from on this computer, or null for the stream. */
    fun playFile(song: Song): PlayFile? {
        // A file from your folders (or opened from outside) plays as it is: its decoder is found from its first bytes.
        if (song.isLocal) return local?.fileOf(song.id)?.let { PlayFile(it, null, com.prism.music.data.local.OwnFiles.SOURCE) }
        // Your own file of a streamed song, when its switch is on and it beats the stream (the phone's PlaySourceRule).
        ownFiles?.fileFor(song)?.let { t ->
            val f = File(t.path)
            if (f.isFile) return PlayFile(f, null, com.prism.music.data.local.OwnFiles.source(t.forMatching))
        }
        downloads.fileOf(song.id)?.let { f -> return PlayFile(f, FileFetcher.mimeOfExtension(f.extension), tr(R.string.downloaded)) }
        // A saved music video's own sound plays a video song offline too (when the song itself wasn't downloaded).
        if (song.isVideo) videoDownloads?.audioFileForSong(song.id)?.let { f ->
            return PlayFile(f, videoDownloads?.audioMimeFor(song.id) ?: FileFetcher.mimeOfExtension(f.extension), tr(R.string.downloaded))
        }
        return null
    }

    /** Keeps [song]'s Prism animated cover and loop with a finished download (no-op without a [canvasStore]). */
    fun saveCanvases(song: Song) {
        if (settings()?.behavior?.canvas?.withDownloads == false) return
        canvasStore?.saveWithDownload(song)
    }

    fun saveCanvases(songs: Collection<Song>) = songs.forEach { saveCanvases(it) }

    // ------------------------------------------------------------------ Saved while playing (Library)

    private fun versionPicks(): Map<String, String> =
        runCatching { com.prism.music.data.SongVersions.shared?.picks?.value?.mapValues { it.value.id }.orEmpty() }.getOrDefault(emptyMap())

    /** Songs saved whole while playing from streams (the phone's SavedWhilePlaying.list), newest played first. */
    fun savedWhilePlaying(): List<Song> = SavedWhilePlaying.list(downloads, dislikedIds(), versionPicks())

    fun savedWhilePlayingIds(): List<String> = savedWhilePlaying().map { it.id }

    /** Lets go of a song saved while playing (its bytes go; it can be saved again by playing again). */
    fun removeSavedWhilePlaying(id: String) = SavedWhilePlaying.remove(downloads, id)

    fun clearSavedWhilePlaying() {
        downloads.cached.value.toList().forEach { downloads.removeCached(it) }
    }

    fun isSavedWhilePlaying(id: String): Boolean = downloads.cached.value.contains(id) && downloads.hasFile(id)

    // ------------------------------------------------------------------ Storage resources

    /** Storage breakdown/clears bound to this Offline (manual downloads, smart+cache, covers, models, stems, caches). */
    fun storageResources(): StorageResources = StorageResources(
        dataDir, downloads, videoDownloads, canvasStore, clips = null,
        clearStems = clearStems?.let { fn -> { fn() } },
        clearModels = clearModels?.let { fn -> { fn() } },
        clearImageCache = clearImageCache?.let { fn -> { fn() } },
    )

    /** Saves [song]'s music video for offline (also queues the song download as on the phone). */
    fun downloadVideo(song: Song, priority: Int = DownloadPriority.REST) {
        val v = videoDownloads
        if (v != null) v.downloadVideo(song, priority) else downloads.download(song, priority = priority)
    }

    fun removeVideo(songId: String) { videoDownloads?.removeVideo(songId) }

    fun downloadedVideoId(songId: String): String? = videoDownloads?.downloadedVideoId(songId)

    fun videoSaved(videoId: String): Boolean = videoDownloads?.videoSaved(videoId) == true

    /** The local file matched to [song] by LosslessSync (synced in Downloads), or null. */
    fun syncedFileOf(song: Song): File? = losslessSync?.songs?.value?.get(song.id)?.path?.let(::File)?.takeIf { it.isFile }

    /** The file of yours whose tags hold [song]'s lyrics (B27): one in your folders, or your own file of it. */
    fun lyricsFileOf(song: Song): File? =
        if (song.isLocal) local?.fileOf(song.id) else ownFiles?.fileFor(song)?.let { File(it.path) }?.takeIf { it.isFile }

    /** The lyrics stored in [song]'s file, when Lyrics & Sing's "Lyrics in your files" source is on (the phone's hook). */
    fun lyricsInFile(song: Song): String? =
        if (settings()?.behavior?.embeddedLyrics == true) lyricsFileOf(song)?.let(FileLyrics::read) else null

    /** Saves [song]'s lyrics (the ones Prism shows) into [file] (B27), off the caller's thread; a word said when it can't. */
    fun saveLyricsIntoFile(song: Song, file: File) {
        val repo = lyrics() ?: return
        scope?.launch(Dispatchers.IO) {
            val l = runCatching { repo.best(song, fetch = network.isOnline()) }.getOrNull()
                ?.takeIf { it.lines.any { line -> !line.isGap && line.text.isNotBlank() } }
            val ok = l != null && FileLyrics.write(file, l, words = settings()?.lyrics?.fileWords == true)
            notice(if (ok) com.prism.music.trp(R.plurals.lyrics_saved_into_n_files, 1, 1) else tr(R.string.d_offline_lyrics_not_saved))
        }
    }

    /** Reads your music folders again (Local files → Scan again). */
    fun rescanLocal() {
        val lib = local ?: return
        scope?.launch(Dispatchers.IO) { runCatching { lib.scan() } }
    }

    /** Every song that plays here: downloads first, then your files. */
    fun songsHere(): List<Song> = downloads.completedSongs() + local?.tracks?.value.orEmpty().map { it.song }

    /**
     * Plays files given from outside Prism (Open with, a drop on the window, B25): folders are opened to the songs in
     * them, files Prism can't play are left out, and what's left plays from the first. Off the caller's thread.
     */
    fun openFiles(paths: List<java.nio.file.Path>, onNothing: () -> Unit = {}) {
        val lib = local ?: return
        val p = player ?: return
        val s = scope ?: return
        s.launch(Dispatchers.IO) {
            val files = paths.map { it.toFile() }.flatMap { f ->
                if (f.isDirectory) ArrayList<File>().also { out ->
                    // The same walk as your folders': never through a link or junction, so a loop can't make it endless.
                    LocalLibrary.walkFolder(f.toPath()) { p -> p.toFile().takeIf(LocalLibrary::isAudio)?.let(out::add) }
                }.sortedBy { it.path.lowercase() }
                else listOf(f).filter { it.isFile }
            }
            val songs = files.mapNotNull { runCatching { lib.open(it) }.getOrNull()?.song }
            if (songs.isNotEmpty()) p.playQueue(songs, 0) else onNothing()
        }
    }

    /** Whether [song] plays without a network (the phone's availableOffline). */
    fun availableOffline(song: Song): Boolean = playFile(song) != null

    /** The player's opener with this computer's files first. */
    fun opener(inner: TrackOpener): TrackOpener =
        OfflineTrackOpener(inner, ::playFile, { !network.isOnline() }, failed = network::failed, offlineMode = network::isOfflineMode)

    /** The network as the player asks about it, to wait for it when a stream drops. */
    fun playerNetwork(): desktop.player.PlayerNetwork = object : desktop.player.PlayerNetwork {
        override fun online() = network.isOnline()
        override fun lookNow() = network.lookNow()
        override fun lookAgain() = network.recheck()
        override fun noNetwork(e: Throwable) = DesktopNetwork.noNetwork(e)
        override fun here(song: Song) = availableOffline(song)
    }

    /** Pages kept for offline (B24): the phone's OfflineLibrary, in <data>\offline. */
    val pages: com.prism.music.data.OfflineLibrary by lazy { com.prism.music.data.OfflineLibrary(android.content.Context(dataDir)) }

    /** [inner] with offline mode (B24): kept pages and pages made from the downloads when there's no network. */
    fun musicSource(inner: desktop.data.MusicSource, signedIn: () -> Boolean = { true }, liked: () -> List<Song> = { emptyList() }): desktop.data.MusicSource =
        OfflineMusicSource(inner, pages, ::songsHere, network::isOnline, liked, failed = network::failed, signedIn = signedIn, offlineMode = network::isOfflineMode)

    /**
     * Follows the player: a played song counts as played for the song cache, and the songs coming up are loaded ahead
     * (in queue order; with Shuffle on the player doesn't say what's next, so nothing is loaded ahead then).
     */
    fun watch(player: PlayerController, scope: CoroutineScope) {
        this.player = player
        scope.launch(Dispatchers.Default) {
            player.state.map { it.current?.id to it.playKey }.distinctUntilChanged().collect { (id, _) ->
                if (id != null) {
                    downloads.played(id)
                    // Saved while playing (#159): a streamed song that plays whole stays in the song cache when online.
                    val song = player.state.value.current
                    if (song != null && song.id == id && !song.isLocal && !song.isRss && !song.isLive && !song.isEpisode &&
                        network.isOnline() && !network.isOfflineMode() && !com.prism.music.data.OfflineMode.active
                    ) runCatching { downloads.cachePlayed(song) }
                }
            }
        }
        // Download songs when you play them (download_on_stream): once the song has been playing a moment.
        scope.launch(Dispatchers.Default) {
            player.state.map { st -> st.current?.id to st.playKey }.distinctUntilChanged().collectLatest { (id, _) ->
                if (id == null) return@collectLatest
                delay(DOWNLOAD_ON_STREAM_DELAY_MS)
                val now = player.state.value
                val song = now.current?.takeIf { it.id == id } ?: return@collectLatest
                if (!now.playing) return@collectLatest
                if (settings()?.behavior?.downloadOnStream != true) return@collectLatest
                if (song.isLive || song.isEpisode || !DesktopDownloads.canDownload(song)) return@collectLatest
                runCatching { downloads.download(song) }
            }
        }
        // Download songs ahead (download_queue_ahead, 0..5): the next songs in play order, once the current one is under way.
        scope.launch(Dispatchers.Default) {
            player.state.map { st ->
                val ahead = (settings()?.behavior?.downloadQueueAhead ?: 0).coerceIn(0, 5)
                val next = if (ahead <= 0 || st.current == null) emptyList()
                else st.coming.take(ahead).mapNotNull { st.queue.getOrNull(it) }
                Triple(st.current?.id, st.playKey, next)
            }.distinctUntilChanged().collectLatest { (currentId, _, next) ->
                if (currentId == null || next.isEmpty()) return@collectLatest
                delay(DOWNLOAD_AHEAD_DELAY_MS)
                if (player.state.value.current?.id != currentId) return@collectLatest
                val n = (settings()?.behavior?.downloadQueueAhead ?: 0).coerceIn(0, 5)
                if (n <= 0) return@collectLatest
                for (song in next.take(n)) {
                    if (player.state.value.current?.id != currentId) return@collectLatest
                    if (song.isLive || song.isEpisode || song.isLocal || song.isRss) continue
                    if (!DesktopDownloads.canDownload(song)) continue
                    runCatching { downloads.download(song) }
                    delay(DOWNLOAD_AHEAD_GAP_MS)
                }
            }
        }
        // Download videos when you play them (download_video_on_stream): the song's music video, once it's playing a
        // moment (and when the injectable videoMode callback says video mode/video downloads apply).
        scope.launch(Dispatchers.Default) {
            player.state.map { st -> st.current?.id to st.playKey }.distinctUntilChanged().collectLatest { (id, _) ->
                if (id == null) return@collectLatest
                delay(DOWNLOAD_ON_STREAM_DELAY_MS)
                val now = player.state.value
                val song = now.current?.takeIf { it.id == id } ?: return@collectLatest
                if (!now.playing) return@collectLatest
                if (!videoMode()) return@collectLatest
                if (song.isLive || song.isEpisode || !DesktopDownloads.canDownload(song)) return@collectLatest
                if (!network.isOnline() || network.isOfflineMode() || com.prism.music.data.OfflineMode.active) return@collectLatest
                val v = videoDownloads ?: return@collectLatest
                runCatching { v.downloadVideo(song) }
            }
        }
        val cache = songCache ?: return
        scope.launch(Dispatchers.IO) {
            player.state.map { st ->
                val from = minOf(st.index + 1, st.queue.size)
                st.current to (if (st.shuffle || st.index < 0) emptyList() else st.queue.subList(from, minOf(from + UP_NEXT, st.queue.size)).toList())
            }.distinctUntilChanged().collect { (current, next) -> runCatching { cache.follow(current, next) } }
        }
    }

    /** Smart Downloads switched or its space changed (the phone's setSmart / setSpace). */
    fun smartChanged(on: Boolean) {
        scope?.launch(Dispatchers.IO) {
            if (on) runCatching { smart?.run(force = true) } else songCache?.trim()
        }
    }

    fun spaceChanged() {
        scope?.launch(Dispatchers.IO) {
            songCache?.trim()
            runCatching { smart?.run(force = true) }
        }
    }

    override fun close() {
        synchronized(lyricsLock) { lyricsJob?.cancel() }
        smart?.close()
        losslessSync?.close()
        videoDownloads?.close()
        local?.close()
        downloads.close()
        network.close()
    }

    companion object {
        /**
         * Everything, for this run: downloads kept in [dataDir] (the list) and the folder picked (the files), fetched
         * through [streamHttp] with the player's resolver ([resolver], set once the player exists), recorded in the
         * songs table of [database], with covers kept in `<data>\covers` and lyrics through [lyrics].
         */
        fun create(
            dataDir: File,
            streamHttp: OkHttpClient,
            http: OkHttpClient,
            resolver: () -> com.prism.music.data.stream.StreamResolver?,
            database: DesktopDatabase?,
            lyrics: () -> com.prism.music.data.lyrics.LyricsRepository?,
            scope: CoroutineScope,
            settings: com.prism.music.data.prefs.SettingsRepository? = null,
            /** A playlist's songs, and whether that's all of it (YouTube Music's playlistAll); null when unreadable. */
            readPlaylist: (suspend (String) -> Pair<List<Song>, Boolean>?)? = null,
            /** Radio from a song, for Smart Downloads' candidates; null when it can't be read. */
            radio: (suspend (Song) -> List<Song>?)? = null,
            /** The liked songs' ids (the song cache keeps them longer). */
            likedIds: () -> Set<String> = { emptySet() },
            /** Called whenever Offline mode turns on, to cancel extra clients (podcasts, etc.). */
            onOfflineOn: () -> Unit = {},
            /** Prism's own playlists and saved lists (Library), kept downloaded and read here when it's absent. */
            ownLibrary: desktop.library.OwnLibrary? = null,
            /** Called in the background after a download finishes (desktop/analysis, YouTube loudness prefetch). */
            onDownloaded: suspend (Song) -> Unit = {},
            /** Saved animated covers with downloads (made by Main from DesktopCanvas.repo/clips); null safe. */
            canvasStore: desktop.canvas.DesktopCanvasStore? = null,
            /** Saved offline videos; null: a default VideoDownloads is made from [youTubeMusic] / [videoOf]. */
            videoDownloads: VideoDownloads? = null,
            /** LosslessSync to use; null: a default is made from [local] and [youTubeMusic]. */
            losslessSync: LosslessSync? = null,
            /** Resolves a music video to its song ("Songs, not videos: Everywhere"); null: videos download as themselves. */
            songForVideo: (suspend (Song) -> Song?)? = null,
            /** Finds a music video whose sound stands in for a failed song download (#408); null: no fallback. */
            videoSoundFor: (suspend (Song, Throwable) -> String?)? = null,
            /** Finds a song's music video (for VideoDownloads); defaults to [youTubeMusic]'s findMusicVideo. */
            videoOf: (suspend (Song) -> String?)? = null,
            /** YouTube Music for video lookup and LosslessSync; null-safe. */
            youTubeMusic: com.prism.music.data.innertube.YouTubeMusic? = null,
            /** Songs marked "Not for me" (Smart Downloads leaves them out); false when none. */
            disliked: (String) -> Boolean = { false },
            /** SoundProof's block on Smart Downloads ([com.prism.music.data.soundproof.SoundProofSurface.SMART_DOWNLOADS]); false when none. */
            soundProofBlocked: (Song) -> Boolean = { false },
        ): Offline {
            val prefsCtx = desktop.data.DesktopSettings.prefsContext(dataDir)
            val initialOffline = com.prism.music.data.OfflineMode.active ||
                com.prism.music.data.OfflineMode.saved(prefsCtx) ||
                settings?.current?.behavior?.offlineMode == true
            com.prism.music.data.OfflineMode.active = initialOffline
            val covers = OfflineCovers(File(dataDir, "covers"), http)
            OfflineCovers.installed = covers
            val network = DesktopNetwork(
                scope,
                probe = {
                    DesktopNetwork.cardsUp() && (DesktopNetwork.reachable("music.youtube.com", 443, 3_000) || DesktopNetwork.throughClient(http))
                },
                initialOffline = initialOffline,
            ).also { it.start() }
            val lyricGate = Semaphore(2)
            val soundFrom = SoundFrom.forDataDir(dataDir)
            var madeRef: Offline? = null
            val saveCanvas: (Song) -> Unit = { song ->
                if (settings?.current?.behavior?.canvas?.withDownloads != false) canvasStore?.saveWithDownload(song)
            }
            val downloads = DesktopDownloads(
                dataDir,
                FileFetcher(
                    streamHttp,
                    ResolverSongSource(
                        resolver,
                        downloadQuality = { settings?.current?.behavior?.downloadQuality ?: com.prism.music.data.prefs.DownloadQuality.SAME_AS_STREAMING },
                    ),
                ),
                scope,
                // The phone's: the song goes in the songs table when it's asked for (a Smart pick flagged so).
                asked = { song, smart ->
                    database?.write { db ->
                        val old = db.songs().get(song.id)
                        db.songs().upsert(song.toEntity(old).copy(smartDownload = smart || old?.smartDownload == true))
                    }
                },
                // Its cover (the effective one: a picked/own cover beats the thumbnail) comes with it, as do its lyrics.
                whenDone = { song ->
                    covers.save(desktop.data.extras.OwnCovers.artOf(song) ?: song.thumbnail)
                    if (network.isOnline()) lyricGate.withPermit { runCatching { lyrics()?.download(song) } }
                    runCatching { madeRef?.saveCanvases(song) ?: saveCanvas(song) }
                    runCatching { onDownloaded(song) }
                },
                unmarked = { ids -> database?.write { db -> ids.forEach { db.songs().setSmart(it, false) } } },
                // An unreadable list: finished files come back for the songs the songs table knows.
                known = { id -> database?.read { db -> db.songs().get(id) }?.toSong() },
                // Made on the UI thread at start: the list is read and put right off it.
                background = true,
                // A download that failed for want of a network has the network check look again.
                failed = network::failed,
                // A failed download tried again asks for a fresh stream link (the phone's streams.invalidate).
                invalidate = { id -> resolver()?.invalidate(id) },
                settings = { settings?.current },
                songForVideo = songForVideo,
                videoSoundFor = videoSoundFor,
                soundFromStore = soundFrom,
            )
            val findVideo: (suspend (Song) -> String?)? = videoOf ?: youTubeMusic?.let { y ->
                val finder: suspend (Song) -> String? = { s -> y.findMusicVideo(s) }
                finder
            }
            val videos = videoDownloads ?: VideoDownloads(
                dataDir, streamHttp, resolver, scope,
                videoOf = findVideo,
                audioSupplied = { id -> downloads.hasFile(id) },
                settings = { settings?.current },
                mayFetch = { network.isOnline() && !network.isOfflineMode() },
                background = true,
            )
            downloads.videoDownloads = videos
            if (videos.onDownloadSong == null) videos.onDownloadSong = { song, priority -> downloads.download(song, priority = priority) }
            downloads.onRemoved = { ids -> runCatching { madeRef?.canvasStore?.forgetDownloads(ids) } }
            // Follow the Offline mode switch live without requiring a restart: block/cancel internet calls when on,
            // resume queued downloads and network probing when off.
            if (settings != null) scope.launch(Dispatchers.IO) {
                settings.flow.map { it.behavior.offlineMode }.distinctUntilChanged().collect { on ->
                    com.prism.music.data.OfflineMode.save(prefsCtx, on)
                    network.setOfflineMode(on)
                    downloads.holdOffline(on)
                    videos.holdOffline(on)
                    if (on) {
                        desktop.net.StreamHttp.cancelInternetCalls(http, streamHttp)
                        runCatching(onOfflineOn)
                    }
                }
            }
            val ownReader: (suspend (String) -> Pair<List<Song>, Boolean>?)? = ownLibrary?.let { lib ->
                { id -> lib.songsOf(id)?.let { it to true } }
            }
            val ownListSongs: ((String) -> List<Song>?)? = ownLibrary?.let { lib ->
                { id -> lib.playlists.list(id)?.songs }
            }
            val kept = if (settings != null && (readPlaylist != null || ownLibrary != null)) KeptPlaylists(
                reads = android.content.FilePrefs(File(File(dataDir, "prefs"), "${KeptPlaylists.PREFS}.json")),
                kept = { settings.current.behavior.keptPlaylists },
                setKept = settings::setKeptPlaylist,
                downloads = downloads,
                readList = readPlaylist ?: { null },
                mayFetch = network::isOnline,
                readOwn = ownReader,
                ownSongs = ownListSongs,
            ) else null
            // Kept playlists: a little after start, every half hour (each YouTube one read at most hourly), when the
            // network comes back, and when one of Prism's own playlists changes (the phone's watch).
            if (kept != null) {
                scope.launch(Dispatchers.IO) {
                    network.online.map { on -> on && !network.isOfflineMode() }.distinctUntilChanged().drop(1).collect { on ->
                        if (on) runCatching { kept.syncAll() }
                    }
                }
                if (ownLibrary != null) scope.launch(Dispatchers.IO) {
                    ownLibrary.lists.drop(1).collect {
                        delay(2_000)
                        if (network.isOnline()) runCatching { kept.syncPrismLists() }
                    }
                }
                scope.launch(Dispatchers.IO) {
                    delay(20_000)
                    while (true) {
                        runCatching { kept.syncAll() }
                        delay(30 * 60_000L)
                    }
                }
            }
            val songCache = settings?.let { st ->
                SongCache(
                    downloads,
                    aheadCount = { st.current.preload.songs },
                    spaceBytes = { (st.current.offlineGb * CacheRoom.GB).toLong() },
                    liked = likedIds,
                    mayFetch = network::isOnline,
                )
            }
            val smart = if (settings != null && database != null && radio != null) {
                val exclusions = com.prism.music.data.foryou.Exclusions(android.content.FilePrefsContext.shared(File(dataDir, "prefs")))
                DesktopSmartDownloads(
                    database, downloads, { settings.current }, radio, exclusions::blocks,
                    android.content.FilePrefs(File(File(dataDir, "prefs"), "${DesktopSmartDownloads.PREFS}.json")),
                    mayFetch = network::isOnline,
                    disliked = disliked,
                    soundProofBlocked = soundProofBlocked,
                ).also { it.start(scope) }
            } else null
            val local = LocalLibrary(
                dataDir, scope,
                skipFolders = { settings?.current?.behavior?.localSkipFolders.orEmpty() },
            ).also { it.start() }
            val own = OwnFileMatcher({ local.tracks.value }, { settings?.current })
            val lossless = losslessSync ?: LosslessSync(
                dataDir, local, { settings?.current }, scope,
                ytm = youTubeMusic,
                mayFetch = { network.isOnline() && !network.isOfflineMode() },
                downloads = downloads,
                settingsFlow = settings?.flow,
            )
            lossless.attachDownloads(downloads)
            lossless.start()
            val made = Offline(
                downloads, network, covers, kept, scope, songCache, smart, dataDir, local, own, lyrics, { settings?.current }, ownLibrary,
                canvasStore = canvasStore, videoDownloads = videos, losslessSync = lossless,
            ).also { off -> madeRef = off; lyrics()?.fileLyrics = off::lyricsInFile }
            // Downloads that failed try again when the network is back (or at start online); covers missed then come
            // now, unused ones go, and downloaded songs without lyrics get another look.
            scope.launch(Dispatchers.IO) {
                network.online.collect { on ->
                    if (on) {
                        downloads.onlineAgain()
                        val done = downloads.completedSongs()
                        done.forEach { covers.save(desktop.data.extras.OwnCovers.artOf(it) ?: it.thumbnail) }
                        runCatching { made.saveCanvases(done) }
                        if (done.isNotEmpty()) covers.prune(done.flatMap { listOf(desktop.data.extras.OwnCovers.artOf(it), it.thumbnail) } + made.pages.covers())
                        made.retryMissingLyrics()
                    }
                }
            }
            return made
        }
    }
}

/**
 * Downloaded songs' covers, kept on this computer so they show offline (the phone's ArtworkStore for downloads, #54):
 * one file per cover link, named by the link's hash, read by the image loader before it asks the network
 * ([installed]).
 */
class OfflineCovers(private val dir: File, private val http: OkHttpClient) {
    fun fileFor(url: String?): File? = when {
        url == null -> null
        // Your files' covers (B25), taken out of their tags and kept in <data>\local_art.
        url.startsWith("file:") -> runCatching { File(java.net.URI(url)) }.getOrNull()?.takeIf { it.isFile }
        url.startsWith("http") -> File(dir, nameOf(url)).takeIf { it.isFile }
        else -> null
    }

    /**
     * Keeps [url]'s picture, at the player's size where the link can ask for one (W6: a list's link is 120 px); nothing
     * when it's kept already or can't be fetched. Blocking.
     */
    fun save(url: String?) {
        if (com.prism.music.data.OfflineMode.active) return
        if (url == null || !url.startsWith("http") || fileFor(url) != null) return
        runCatching {
            val sized = desktop.ui.components.CoverSizes.let { it.sized(url, it.PLAYER) }
            val bytes = bytesOf(sized) ?: (if (sized != url) bytesOf(url) else null) ?: return
            // A page instead of a picture (a Wi-Fi's sign-in page) would otherwise stay as this song's cover.
            if (desktop.ui.components.DesktopImageLoader.sideOf(bytes) == 0) return
            dir.mkdirs()
            val tmp = File.createTempFile("cover", ".tmp", dir)
            try {
                tmp.writeBytes(bytes)
                java.nio.file.Files.move(tmp.toPath(), File(dir, nameOf(url)).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } finally { tmp.delete() }
        }
    }

    private fun bytesOf(link: String): ByteArray? = http.newCall(Request.Builder().url(link).build()).execute().use { r ->
        if (!r.isSuccessful) return null
        r.body.source().let { src -> src.request(MAX + 1); if (src.buffer.size > MAX) null else src.readByteArray() }
    }

    /**
     * Deletes covers kept no longer used by anything in [keep] (finished downloads' effective covers, kept pages' and
     * the account library's pictures): the phone's ArtworkStore.prune.
     */
    fun prune(keep: Collection<String?>) {
        val names = keep.mapNotNull { url -> url?.takeIf { it.startsWith("http") }?.let(::nameOf) }.toSet()
        dir.listFiles { f -> f.isFile && f.name.endsWith(".img") }?.forEach { f -> if (f.name !in names) runCatching { f.delete() } }
    }

    companion object {
        private const val MAX = 4L shl 20

        /** The covers of this run, for the image loader (desktop.ui.components.DesktopImageLoader); none in tests. */
        @Volatile var installed: OfflineCovers? = null

        fun nameOf(url: String): String =
            MessageDigest.getInstance("SHA-1").digest(url.toByteArray()).joinToString("") { "%02x".format(it) } + ".img"
    }
}
