package desktop.offline

import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.download.PlaylistDownloads
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A download as lists show it (the phone's DownloadInfo, with the desktop's states). */
data class DownloadInfo(
    val song: Song,
    val state: DownloadState,
    val percent: Float,
    val bytes: Long,
    val addedAt: Long,
    val failure: String? = null,
    val smart: Boolean = false,
    /** What kind of failure it was, for automatic retry (null when it didn't fail). */
    val failureKind: DownloadFailureKind? = null,
    /** A file on this computer matched to the song by LosslessSync (a lossless or own lossy file), not a Prism download. */
    val lossless: Boolean = false,
    /** The matched local file's path for a lossless entry (never deleted by Downloads). */
    val ownFile: String? = null,
)

/** A song synced from one of the listener's own files (LosslessSync): shown in Downloads, played from the file. */
data class SyncedLossless(
    val song: Song,
    val path: String,
    val lossless: Boolean = true,
    val addedAt: Long = 0,
    val bytes: Long = 0,
)

/**
 * Downloads on this computer (B22): songs, a whole list's songs, their covers and lyrics. The phone's
 * DownloadRepository rules, with a queue and file store of Prism's own in place of Media3's DownloadManager:
 *
 * - A song is fetched through [source] (the player's stream resolver, so the same stream and Premium quality) and
 *   [fetcher] (Prism's HTTP client with the stream interceptor), [workers] at a time, in the order asked for.
 * - Its bytes go to a part file and become the finished file in one rename ([FileFetcher]); the list ([DownloadIndex])
 *   is written before a part exists and after the rename, so a crash at any moment is mended by [recover].
 * - Asked for, its song goes in the songs table (the phone's `upsert(song.toEntity(...))`), and once it's here
 *   [whenDone] keeps its cover and lyrics.
 * - Files go to [folder] (Downloads & data → where downloads go); a finished file stays where it was made when the
 *   folder changes.
 * - Failed downloads keep why ([DownloadFailureText]); those that failed for want of a network try again by
 *   themselves when it's back ([onlineAgain]).
 *
 * The song cache (B23) lives in the same list as [KeptKind.CACHE] entries: never listed here, evicted by [SongCache].
 */
class DesktopDownloads(
    private val dataDir: File,
    private val fetcher: FileFetcher,
    private val scope: CoroutineScope,
    /** Called on a worker thread when a song is asked for (the songs table) and when it's done (cover, lyrics). */
    private val asked: suspend (Song, smart: Boolean) -> Unit = { _, _ -> },
    private val whenDone: suspend (Song) -> Unit = {},
    /** Smart Downloads' flag back off for songs taken out (the songs table's `smartDownload`). */
    private val unmarked: suspend (Collection<String>) -> Unit = {},
    workers: Int = 3,
    private val now: () -> Long = System::currentTimeMillis,
    /** A song Prism knows by id (the songs table), to take finished files back when the list was unreadable. */
    private val known: (String) -> Song? = { null },
    /**
     * The list is read and put right ([recover]) on a thread of its own (the app: it is made on the UI thread);
     * else here and now (tests). Downloads wait for it either way.
     */
    background: Boolean = false,
    /** A download that failed (the network check looks again when it was for want of a network). */
    private val failed: (Throwable) -> Unit = {},
    /** Forgets a song's cached stream link before a failed download is tried again ([StreamResolver.invalidate]). */
    private val invalidate: (String) -> Unit = {},
    /** Settings (music videos downloaded as songs, "Also download each music video's song"); null in tests. */
    private val settings: () -> AppSettings? = { null },
    /** Resolves a music video to its song (the phone's player.songFor); null: videos download as themselves. */
    songForVideo: (suspend (Song) -> Song?)? = null,
    /** Finds a music video whose sound stands in for a failed song download; null: no fallback (defaults safe). */
    videoSoundFor: (suspend (Song, Throwable) -> String?)? = null,
    /** Shared SoundFrom store; one in prefs/download_sound_from.json when absent. */
    soundFromStore: SoundFrom? = null,
) : AutoCloseable {
    val index = DownloadIndex(File(dataDir, "downloads.json"))
    private val prefs = android.content.FilePrefs(File(File(dataDir, "prefs"), "$PREFS.json"))
    private val skipPrefs = android.content.FilePrefs(File(File(dataDir, "prefs"), "download_skips.json"))
    /** When each refused download was last tried again by itself (the phone's "download_auto_retry"). */
    private val autoRetryPrefs = android.content.FilePrefs(File(File(dataDir, "prefs"), "download_auto_retry.json"))
    /** Music videos downloaded as their song (video id -> song id), the phone's "download_standins". */
    private val standInPrefs = android.content.FilePrefs(File(File(dataDir, "prefs"), "${DownloadStandIns.PREFS}.json"))
    /** Songs the listener deleted themselves, so "also download the video's song" doesn't fetch them back. */
    private val removedPrefs = android.content.FilePrefs(File(File(dataDir, "prefs"), "${DownloadStandIns.REMOVED_PREFS}.json"))

    @Volatile var songForVideo: (suspend (Song) -> Song?)? = songForVideo
    @Volatile var videoSoundFor: (suspend (Song, Throwable) -> String?)? = videoSoundFor
    /** A video row resolved to its song (desktop.scan.VideoListSongs): called with (video, song). */
    @Volatile var onVideoSong: ((Song, Song) -> Unit)? = null
    /** A download fell back to its music video's sound: called with (song id, video id). */
    @Volatile var onFallback: ((String, String) -> Unit)? = null
    /** Own files synced by LosslessSync, merged into [downloads] (never deleted by Downloads). */
    @Volatile var losslessProvider: (() -> Map<String, SyncedLossless>)? = null
    /** LosslessSync, so deleting hides a synced song and downloading unhides it (null in tests without it). */
    @Volatile var losslessSync: LosslessSync? = null
    /** Offline videos store, so removing a song takes its saved video too (null in tests without it). */
    @Volatile var videoDownloads: VideoDownloads? = null

    /** The music video sound overrides: playback (this run) and downloads (persisted). */
    val soundFrom: SoundFrom = soundFromStore ?: SoundFrom(File(File(dataDir, "prefs"), "${SoundFrom.PREFS}.json"))

    private val _standIns = MutableStateFlow(DownloadStandIns.readStandIns(standInPrefs))
    /** Music videos kept as their songs: video id -> song id (the phone's "download_standins"). */
    val standIns: StateFlow<Map<String, String>> = _standIns

    private val pool: ExecutorService = Executors.newFixedThreadPool(workers) { r -> Thread(r, "prism-download").apply { isDaemon = true } }
    /** Each queued or running download's stop switch. */
    private val running = ConcurrentHashMap<String, AtomicBoolean>()
    /** Songs queued again from inside their own failed run (the video-sound fallback), to start once the run ends. */
    private val restart = ConcurrentHashMap.newKeySet<String>()
    /** Live progress (bytes so far, whole length) of what is coming down now. */
    private val live = ConcurrentHashMap<String, Pair<Long, Long>>()
    @Volatile private var closed = false
    /** Offline mode is on: running fetches stop and stay queued without counting as failed. */
    @Volatile private var offlineHold = com.prism.music.data.OfflineMode.active

    private val _downloads = MutableStateFlow<Map<String, DownloadInfo>>(emptyMap())
    /** The listener's downloads (their own and Smart Downloads' picks), by song id. */
    val downloads: StateFlow<Map<String, DownloadInfo>> = _downloads

    private val _cached = MutableStateFlow<Set<String>>(emptySet())
    /** Songs in the song cache, whole (B23): they play from it, offline too. */
    val cached: StateFlow<Set<String>> = _cached

    private val _skips = MutableStateFlow(skipPrefs.all.keys.toSet())
    /** Songs marked to skip when a whole list downloads (#221), the phone's "download_skips". */
    val skips: StateFlow<Set<String>> = _skips

    /** The folder new downloads go to: the one picked, else `<data>\downloads`. */
    val folder: File
        get() = prefs.getString(KEY_FOLDER, null)?.let(::File)?.takeIf { it.isDirectory || it.mkdirs() } ?: defaultFolder

    val defaultFolder: File get() = File(dataDir, "downloads")

    private val _folderPath = MutableStateFlow(folder.path)
    val folderPath: StateFlow<String> = _folderPath

    /** New downloads go to [dir] from now on (null: back to the data folder's). Downloads already here stay where they are. */
    fun setFolder(dir: File?) {
        val used = prefs.getStringSet(KEY_USED, emptySet()).orEmpty() + listOfNotNull(dir?.absolutePath)
        prefs.edit().apply { if (dir == null) remove(KEY_FOLDER) else putString(KEY_FOLDER, dir.absolutePath) }
            .putStringSet(KEY_USED, used).apply()
        _folderPath.value = folder.path
    }

    // ------------------------------------------------------------------ Whose files these are

    /**
     * The folders Prism downloads into (the data folder's, every one picked since), real paths with links resolved.
     * Only files directly in them are ever deleted, renamed or cleaned up: the folder picked may be the listener's own
     * Downloads, shared with every other program.
     */
    private fun roots(): Set<java.nio.file.Path> =
        (listOf(defaultFolder, folder) + prefs.getStringSet(KEY_USED, emptySet()).orEmpty().map(::File))
            .mapNotNull { d -> runCatching { d.toPath().toRealPath() }.getOrNull() }.toSet()

    /**
     * [f] when it's one of Prism's own: directly in a download folder (reached without links), and not a link itself.
     * Null for anything else, which is then left alone, whatever the list says.
     */
    internal fun ownFile(
        f: File?,
        roots: Set<java.nio.file.Path> = roots(),
        /** Folders' real paths found so far in one pass over the list (thousands of files share a few folders). */
        realOf: MutableMap<java.nio.file.Path, java.nio.file.Path>? = null,
    ): File? {
        if (f == null) return null
        return runCatching {
            val p = f.toPath().toAbsolutePath().normalize()
            val dir = p.parent ?: return null
            val parent = realOf?.get(dir) ?: dir.toRealPath().also { realOf?.put(dir, it) }
            if (parent !in roots) return null
            if (java.nio.file.Files.isSymbolicLink(p)) return null
            parent.resolve(p.fileName).toFile()
        }.getOrNull()
    }

    private fun deleteOwn(f: File?, roots: Set<java.nio.file.Path> = roots()) {
        val own = ownFile(f, roots) ?: return
        if (own.delete() || !own.exists() || own.name.endsWith(FileFetcher.PART_SUFFIX)) return
        // Windows won't delete a file the player has open: it goes at the next start instead ([deleteLeft]).
        synchronized(prefs) {
            prefs.edit().putStringSet(KEY_LEFT, prefs.getStringSet(KEY_LEFT, emptySet()).orEmpty() + own.path).apply()
        }
    }

    /** Deletes the files that were in use when their download was removed, unless the list names them again. */
    private fun deleteLeft(roots: Set<java.nio.file.Path>) {
        val left = synchronized(prefs) { prefs.getStringSet(KEY_LEFT, emptySet()).orEmpty() }
        if (left.isEmpty()) return
        val named = index.all().mapNotNull { e -> ownFile(e.file?.let(::File), roots)?.path }.toSet()
        val still = left.filter { path ->
            val f = File(path)
            when {
                path in named -> false
                // Its drive isn't connected now: the next start looks again.
                f.parentFile?.isDirectory != true -> true
                else -> ownFile(f, roots)?.let { !it.delete() && it.exists() } == true
            }
        }.toSet()
        synchronized(prefs) {
            // (Whatever was added meanwhile stays.)
            val now = prefs.getStringSet(KEY_LEFT, emptySet()).orEmpty()
            prefs.edit().putStringSet(KEY_LEFT, now - (left - still)).apply()
        }
    }

    /** Open once the list is read and put right: no download runs before (it would race the clean-up of parts). */
    private val ready = java.util.concurrent.CountDownLatch(1)

    init {
        val prepare = Runnable {
            try {
                recover()
                publish()
            } catch (e: Exception) {
                System.err.println("downloads: couldn't put the list right: $e")
            } finally {
                ready.countDown()
            }
        }
        if (background) Thread(prepare, "prism-downloads-start").apply { isDaemon = true }.start() else prepare.run()
    }

    /** Waits until the list is read and put right (true), at most [ms]. */
    fun awaitReady(ms: Long = 30_000): Boolean = ready.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)

    // ------------------------------------------------------------------ Music video stand-ins, removed songs, sound overrides

    /** The id a download is kept under: a video downloaded as its song is its song's; else the id itself. */
    fun keptAs(id: String): String =
        if (index[id]?.kind == KeptKind.DOWNLOAD || _downloads.value.containsKey(id) || losslessProvider?.invoke()?.containsKey(id) == true) id
        else _standIns.value[id] ?: id

    /** Row id -> the song id its download is kept under (the phone's rowsKeptAs). */
    fun standInsMap(): Map<String, String> = _standIns.value

    /** A list row's download: its own, or its song's for a video downloaded as its song. */
    fun rowOf(id: String): DownloadInfo? = _downloads.value[id] ?: _standIns.value[id]?.let { _downloads.value[it] }

    /** Whether a list row counts as downloaded (its own download or its stand-in song's). */
    fun rowDownloaded(id: String): Boolean = rowOf(id)?.state == DownloadState.DONE

    /** Whether [song] downloads as its song ("Songs, not videos: Everywhere"). */
    fun downloadsAsSong(song: Song): Boolean = DownloadStandIns.downloadsAsSong(song, settings())

    /** Whether the listener deleted [id] themselves (until they download it again). */
    fun removedByYou(id: String): Boolean = removedPrefs.getString(id, null) != null

    private fun noteRemovedByYou(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val e = removedPrefs.edit()
        ids.forEach { e.putString(it, "true") }
        e.apply()
    }

    private fun forgetRemoved(ids: Collection<String>) {
        val had = ids.filter { removedPrefs.getString(it, null) != null }
        if (had.isEmpty()) return
        val e = removedPrefs.edit()
        had.forEach(e::remove)
        e.apply()
    }

    private fun relatedIds(id: String): Set<String> = buildSet {
        add(id)
        add(keptAs(id))
        _standIns.value[id]?.let { add(it) }
        _standIns.value.forEach { (video, song) -> if (song == id) add(video) }
    }

    private fun standIn(videoId: String, songId: String) {
        if (videoId == songId || _standIns.value[videoId] == songId) return
        _standIns.value = _standIns.value + (videoId to songId)
        standInPrefs.edit().putString(videoId, songId).apply()
        publish()
    }

    /** Republish after LosslessSync's list changed (its entries are merged into [downloads]). */
    fun refreshLossless() = publish()

    // ------------------------------------------------------------------ Asking

    /**
     * Downloads [song] (the phone's `download`): nothing for a file on this computer, a feed's episode or a live
     * stream, or one that's here or on its way. One in the song cache already becomes a download without a new fetch.
     */
    fun download(song: Song, smart: Boolean = false, priority: Int = DownloadPriority.REST, asIs: Boolean = false, auto: Boolean = false) =
        downloadMany(listOf(song), smart = smart, priority = priority, asIs = asIs, auto = auto)

    /** [download] for many songs, with the list written and shown once for the new ones, not once for each song. */
    fun downloadMany(
        songs: Collection<Song>,
        smart: Boolean = false,
        priority: Int = DownloadPriority.REST,
        asIs: Boolean = false,
        auto: Boolean = false,
    ) {
        if (closed) return
        val s = settings()
        val direct = ArrayList<Song>()
        val videos = ArrayList<Song>()
        for (song in songs) if (!asIs && DownloadStandIns.downloadsAsSong(song, s)) videos += song else direct += song
        if (videos.isNotEmpty()) {
            val resolve = songForVideo
            if (resolve == null) {
                // No hook wired: keep the old behaviour (a video downloads as itself).
                direct += videos
            } else {
                for (video in videos) {
                    scope.launch(Dispatchers.IO) {
                        val audio = runCatching { resolve(video) }.getOrNull()?.takeIf { !it.isVideo && it.id != video.id }
                        if (audio != null) {
                            standIn(video.id, audio.id)
                            runCatching { onVideoSong?.invoke(video, audio) }
                            downloadMany(listOf(audio), smart = smart, priority = priority, asIs = true, auto = auto)
                        } else {
                            downloadMany(listOf(video), smart = smart, priority = priority, asIs = true, auto = auto)
                        }
                    }
                }
            }
        }
        if (direct.isEmpty()) return
        enqueue(direct, smart, priority, auto)
    }

    private fun enqueue(songs: Collection<Song>, smart: Boolean, priority: Int, auto: Boolean) {
        val wanted = songs.filter(::canDownload).distinctBy { it.id }
        if (wanted.isEmpty()) return
        // Downloaded again: wanted after all, on every kept list (the phone's KeptPlaylists.forgive), and no longer
        // "removed by you".
        if (!smart && !auto) {
            val ids = wanted.flatMap { relatedIds(it.id) }.toSet()
            onAsked?.invoke(ids)
            forgetRemoved(ids)
        }
        val fresh = ArrayList<DownloadEntry>()
        /** Asked for now, in order, and whether its file is whole already (it was in the song cache). */
        val begun = ArrayList<Pair<Song, Boolean>>()
        /** Smart Downloads' picks the listener asked for themselves: theirs from now on, never tidied away. */
        val theirs = ArrayList<String>()
        /** Videos downloaded as themselves, to also queue their songs when the setting is on. */
        val videosAsSelf = ArrayList<Song>()
        for (song in wanted) {
            // A lossless file that was taken out of Downloads just comes back (no fetch needed).
            if (!smart && !auto && losslessSync?.unhide(song.id) == true) continue
            val had = index[song.id]
            val kept = keptAs(song.id)
            val keptExisting = if (kept != song.id) index[kept] else null
            val present = (keptExisting ?: had)?.takeIf { it.kind == KeptKind.DOWNLOAD && it.state != DownloadState.FAILED }
            if (present != null) {
                if (!smart && present.smart) {
                    index.update(present.id) { it.copy(smart = false) }
                    theirs += song.id
                }
                continue
            }
            if (had != null && had.smart) theirs += song.id
            if (had != null && had.kind == KeptKind.CACHE && had.state != DownloadState.FAILED) {
                // In the song cache (whole, or still coming down): it becomes a download in place, in one change of the
                // list, so a worker writing its file and format meanwhile is never overwritten.
                val now = index.update(song.id) { it.copy(kind = KeptKind.DOWNLOAD, smart = smart, addedAt = now(), song = song) }
                begun += song to (now?.state == DownloadState.DONE)
                continue
            }
            fresh += (had ?: DownloadEntry(song.id, song, DownloadState.QUEUED, addedAt = now()))
                .copy(song = song, state = DownloadState.QUEUED, kind = KeptKind.DOWNLOAD, failure = null, failureKind = null, smart = smart)
            begun += song to false
            if (song.isVideo && !song.isUpload && !song.isLive && !song.isEpisode) videosAsSelf += song
        }
        if (begun.isEmpty() && theirs.isEmpty()) return
        index.putAll(fresh)
        publish()
        scope.launch(Dispatchers.IO) {
            begun.forEach { (song, _) -> runCatching { asked(song, smart) } }
            if (theirs.isNotEmpty()) runCatching { unmarked(theirs) }
            begun.forEach { (song, here) -> if (here) runCatching { whenDone(song) } }
        }
        begun.forEach { (song, here) -> if (!here) start(song.id) }
        // "Also download each music video's song" (Settings -> Scans -> Music videos).
        for (video in videosAsSelf) {
            val finder = songForVideo ?: continue
            if (settings()?.behavior?.downloadVideoSongs != true) continue
            scope.launch(Dispatchers.IO) {
                val found = runCatching { finder(video) }.getOrNull()?.takeIf { !it.isVideo && it.id != video.id } ?: return@launch
                alsoDownloadSong(video, found, requested = true)
            }
        }
    }

    /**
     * "Also download each music video's song": queues [song], the one found for [video], when the video is downloaded
     * as itself ([requested]: just asked for) and [DownloadStandIns.alsoGetSong] agrees. Nothing links the two.
     */
    fun alsoDownloadSong(video: Song, song: Song, requested: Boolean = false) {
        if (song.id == video.id || song.isLocal || song.isRss) return
        val asItself = requested || index[video.id]?.let { it.kind == KeptKind.DOWNLOAD && it.state == DownloadState.DONE } == true
        val state = _downloads.value[keptAs(song.id)]?.state ?: _downloads.value[song.id]?.state
        val go = DownloadStandIns.alsoGetSong(
            on = settings()?.behavior?.downloadVideoSongs == true,
            videoKeptAsItself = asItself,
            songState = state,
            removedByYou = relatedIds(song.id).any(::removedByYou),
            skipped = relatedIds(song.id).any { it in _skips.value },
        )
        if (!go) return
        download(song, asIs = true, auto = true)
    }

    /** A list's download: everything on it but the songs marked to skip (#221), one after another. */
    fun downloadAll(songs: List<Song>) = downloadMany(PlaylistDownloads.wanted(songs, _skips.value, _standIns.value))

    /** Keeps [song] in the song cache (Load ahead, B23); nothing when it's here in any way already. */
    fun cache(song: Song) {
        if (closed || !canDownload(song) || index[song.id] != null) return
        index.put(DownloadEntry(song.id, song, DownloadState.QUEUED, kind = KeptKind.CACHE, addedAt = now(), lastPlayed = now()))
        start(song.id)
    }

    /**
     * Keeps a song that played streamed whole in the song cache ("Saved while playing", #159): the same CACHE kind and
     * eviction as Load ahead. Nothing when it's here in any way already; a cached one counts as just played.
     */
    fun cachePlayed(song: Song) {
        if (closed || !canDownload(song) || song.isEpisode) return
        val had = index[song.id]
        if (had != null) {
            if (had.kind == KeptKind.CACHE && now() - had.lastPlayed > 60_000) index.update(song.id) { it.copy(lastPlayed = now()) }
            return
        }
        index.put(DownloadEntry(song.id, song, DownloadState.QUEUED, kind = KeptKind.CACHE, addedAt = now(), lastPlayed = now()))
        start(song.id)
    }

    /** Lets go of a song saved while playing (the listener's Remove on the Saved while playing list). */
    fun removeCached(id: String) {
        if (index[id]?.kind == KeptKind.CACHE) evict(listOf(id))
    }

    /** The cached songs with their space and when they last played (Saved while playing, eviction). */
    data class CachedSong(val song: Song, val bytes: Long, val lastPlayed: Long)

    fun cacheEntries(): List<CachedSong> = index.all().filter { it.kind == KeptKind.CACHE && it.state == DownloadState.DONE }.map {
        CachedSong(it.song, it.bytes, it.lastPlayed)
    }

    fun cachedSongs(): List<Song> = cacheEntries().sortedByDescending { it.lastPlayed }.map { it.song }

    /** Marks a song to skip in lists' downloads, or takes that back; one still to come stops there (the phone's rule). */
    fun setSkipped(id: String, skip: Boolean) {
        if (skip) skipPrefs.edit().putBoolean(id, true).apply() else skipPrefs.edit().remove(id).apply()
        _skips.value = if (skip) _skips.value + id else _skips.value - id
        if (skip && index[id]?.let { it.kind == KeptKind.DOWNLOAD && it.state != DownloadState.DONE } == true) removeMany(listOf(id))
    }

    /**
     * Unblocks [ids] and tries them again: clears their skips, forgets their cached stream links and downloads the songs
     * (the phone's unblockAndRetry). Songs can come from [songs], the download list, or [known]; those that can't be
     * found are forgiven on kept playlists.
     */
    fun unblockAndRetry(ids: Collection<String>, songs: Map<String, Song> = emptyMap()) {
        if (ids.isEmpty()) return
        val editor = skipPrefs.edit()
        ids.forEach(editor::remove)
        editor.apply()
        _skips.value = _skips.value - ids.toSet()
        for (id in ids) {
            runCatching { invalidate(id) }
            val kept = keptAs(id)
            if (kept != id) runCatching { invalidate(kept) }
            val sound = soundFrom.downloadSoundOf(id) ?: soundFrom.downloadSoundOf(kept)
            if (sound != null) runCatching { invalidate(sound) }
        }
        val found = ArrayList<Song>()
        val missing = ArrayList<String>()
        for (id in ids) {
            val song = songs[id] ?: index[id]?.song ?: runCatching { known(id) }.getOrNull()
            if (song != null) found += song else missing += id
        }
        if (missing.isNotEmpty()) runCatching { onAsked?.invoke(missing.toSet()) }
        forgetRemoved((ids + ids.map(::keptAs)).toSet())
        if (found.isNotEmpty()) downloadMany(found)
    }

    /** Offline mode turned on or off: holds queued/running downloads without failing them, then resumes when off. */
    fun holdOffline(on: Boolean) {
        // (Told at every start too: nothing was held then, and failed downloads wait for the network as always.)
        if (!on && !offlineHold) return
        offlineHold = on
        if (on) {
            running.values.forEach { it.set(true) }
        } else {
            index.all().filter { it.state == DownloadState.QUEUED }.forEach { start(it.id) }
            onlineAgain()
        }
    }

    /**
     * Starts failed downloads again: all of them, or those in [only]. The listener's own Try again always works at
     * once; automatic retries ([autoRetryFailed]) leave a 403 alone for six hours ([AUTO_RETRY_GAP_MS]). A fresh stream
     * link is asked for on every retry (the phone's stream invalidation).
     */
    fun retryFailed(only: Set<String>? = null) {
        val failed = index.all().filter { it.state == DownloadState.FAILED && (only == null || it.id in only) }
        if (failed.isEmpty()) return
        failed.forEach {
            runCatching { invalidate(it.id) }
            val sound = it.soundFrom ?: soundFrom.downloadSoundOf(it.id)
            if (sound != null) runCatching { invalidate(sound) }
        }
        index.putAll(failed.map { it.copy(state = DownloadState.QUEUED, failure = null, failureKind = null) })
        publish()
        failed.forEach { start(it.id) }
    }

    /**
     * Failed downloads tried again by themselves (at start, quiet or when the network comes back): every failed one,
     * except a YouTube refusal (403), which is tried at most every six hours so a refusing song isn't asked for again
     * and again each start (the phone's retryFailed(auto = true)).
     */
    fun autoRetryFailed(only: Set<String>? = null) {
        val t = now()
        val due = index.all().filter { it.state == DownloadState.FAILED && (only == null || it.id in only) }
            .filter { e ->
                if (e.failureKind != DownloadFailureKind.REFUSED_403) return@filter true
                val last = autoRetryPrefs.getLong(e.id, 0L)
                (t - last >= AUTO_RETRY_GAP_MS || last > t).also { go -> if (go) autoRetryPrefs.edit().putLong(e.id, t).apply() }
            }.map { it.id }.toSet()
        if (due.isNotEmpty()) retryFailed(due)
    }

    /** The network is back (or the app started online): failed downloads try again (the phone's retry on reconnect). */
    fun onlineAgain() = autoRetryFailed()

    // ------------------------------------------------------------------ Taking away

    /** Deletes [id]'s download (finished or not): its file, its part and its place in the list. */
    fun remove(id: String) = removeMany(listOf(id))

    /**
     * Deletes these downloads. [byListener]: their choice, so a kept playlist doesn't fetch them back (Smart Downloads
     * tidying up, or the song cache making room, isn't that).
     */
    fun removeMany(ids: Collection<String>, byListener: Boolean = true) {
        if (ids.isEmpty()) return
        val mapped = ids.map(::keptAs).distinct()
        val all = (ids + mapped).toSet()
        // A synced local file shown in Downloads is only hidden, never deleted (the file is the listener's own).
        val onlySynced = mapped.filter { index[it]?.kind != KeptKind.DOWNLOAD && losslessProvider?.invoke()?.containsKey(it) == true }
        if (byListener) {
            onDeletedByListener?.invoke(all)
            noteRemovedByYou(all)
            if (onlySynced.isNotEmpty()) losslessSync?.hide(onlySynced)
        }
        (ids + mapped).forEach { running[it]?.set(true); soundFrom.clearDownload(it); soundFrom.removePlayback(it) }
        val gone = index.remove(ids + mapped)
        gone.forEach(::deleteFiles)
        // Saved videos for the songs (or for a video that came down as one of them) go with the download.
        runCatching { videoDownloads?.removeVideos(ids + mapped) }
        if (all.isNotEmpty()) runCatching { onRemoved?.invoke(all) }
        publish()
        val smart = gone.filter { it.smart }.map { it.id }
        if (smart.isNotEmpty()) scope.launch(Dispatchers.IO) { runCatching { unmarked(smart) } }
    }

    /** Every download deleted (the song cache stays: Smart Downloads' space keeps it), and kept playlists stop keeping. */
    fun removeAll() {
        onStopAll?.invoke()
        // Delete all hides synced local files too (their files stay where they are).
        val synced = losslessProvider?.invoke()?.keys.orEmpty()
        if (synced.isNotEmpty()) losslessSync?.hide(synced)
        runCatching { videoDownloads?.clearAll() }
        // byListener false: kept playlists stopped above, so nothing is recorded as deleted (the phone's removeAllDownloads).
        val removed = index.all().filter { it.kind == KeptKind.DOWNLOAD }.map { it.id }
        removeMany(removed, byListener = false)
        val forgotten = (removed + synced).toSet()
        if (forgotten.isNotEmpty()) runCatching { onRemoved?.invoke(forgotten) }
    }

    /**
     * Removes the songs the listener downloaded themselves, leaving Smart Downloads' picks, the song cache and synced
     * local lossless files intact, and stops kept playlists first (the phone's clearManualDownloads).
     */
    fun clearManual() {
        onStopAll?.invoke()
        // Manual downloads include saved videos (the phone's clearManualDownloads); local lossless files stay.
        runCatching { videoDownloads?.clearAll() }
        val manual = index.all().filter { it.kind == KeptKind.DOWNLOAD && !it.smart }.map { it.id }
        if (manual.isNotEmpty()) removeMany(manual, byListener = false)
    }

    /** Song cache entries taken out ([SongCache]'s eviction). */
    internal fun evict(ids: Collection<String>) = removeMany(ids.filter { index[it]?.kind == KeptKind.CACHE }, byListener = false)

    private fun deleteFiles(e: DownloadEntry) {
        val f = e.file?.let(::File) ?: return
        val roots = roots()
        deleteOwn(f, roots)
        deleteOwn(fetcher.partOf(f), roots)
    }

    // ------------------------------------------------------------------ Reading

    fun isDownloaded(id: String) = _downloads.value[id]?.state == DownloadState.DONE

    /** [id]'s song, from the download list, a synced file, or the songs table, for the blocked songs dialog. */
    fun lookupSong(id: String): Song? = index[id]?.song ?: losslessProvider?.invoke()?.get(id)?.song ?: runCatching { known(id) }.getOrNull()

    /** The finished file [id] plays from (a download, the song cache or a synced local file), or null. */
    fun fileOf(id: String): File? =
        index[id]?.takeIf { it.state == DownloadState.DONE }?.file?.let(::File)?.takeIf { it.isFile }
            ?: losslessProvider?.invoke()?.get(id)?.path?.let(::File)?.takeIf { it.isFile }

    /** Whether [id] plays from a file here (download, cache or synced local file). */
    fun hasFile(id: String): Boolean = fileOf(id) != null

    /** It played: the song cache keeps the most recently played longest. */
    fun played(id: String) {
        val e = index[id] ?: return
        if (e.kind == KeptKind.CACHE && now() - e.lastPlayed > 60_000) index.update(id) { it.copy(lastPlayed = now()) }
    }

    /** Newest first, finished only (the phone's completedSongs, #77). */
    fun completedSongs(): List<Song> = _downloads.value.values.filter { it.state == DownloadState.DONE }.sortedByDescending { it.addedAt }.map { it.song }

    /** Bytes the downloads take (the song cache and synced local files not counted). */
    val totalBytes: Long get() = index.all().filter { it.kind == KeptKind.DOWNLOAD }.sumOf { it.bytes }

    /** Bytes the listener's own manual downloads take (Smart picks, cache and local files not counted). */
    fun manualBytes(): Long = index.all().filter { it.kind == KeptKind.DOWNLOAD && !it.smart }.sumOf { it.bytes }

    /** Bytes Smart Downloads' picks take. */
    fun smartPickBytes(): Long = index.all().filter { it.kind == KeptKind.DOWNLOAD && it.smart }.sumOf { it.bytes }

    /** Bytes the song cache takes. */
    fun cacheBytes(): Long = index.all().filter { it.kind == KeptKind.CACHE }.sumOf { it.bytes }

    // ------------------------------------------------------------------ The queue

    private fun start(id: String) {
        if (closed || offlineHold) return
        val stop = AtomicBoolean(false)
        if (running.putIfAbsent(id, stop) != null) return
        try {
            pool.execute {
                try { run(id, stop) } finally {
                    running.remove(id, stop); live.remove(id)
                    val again = restart.remove(id)
                    // Asked for again while this run was stopping, or queued again by the video-sound fallback: it starts now.
                    if ((stop.get() || again) && !closed && !offlineHold && index[id]?.state == DownloadState.QUEUED) start(id)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            running.remove(id, stop)
        }
    }

    private fun run(id: String, stop: AtomicBoolean) {
        ready.await()
        if (stop.get() || offlineHold) return
        val e = index[id] ?: return
        if (e.state == DownloadState.DONE) return
        // A part already made goes on only where Prism keeps its downloads; a list naming anywhere else starts over.
        val made = ownFile(e.file?.let(::File))
        var current = made
        var lastPublish = 0L
        try {
            index.update(id) { it.copy(state = DownloadState.DOWNLOADING) }
            publish()
            // The video whose sound this one comes down from, when YouTube refused the song every way (#408).
            val sound = e.soundFrom ?: soundFrom.downloadSoundOf(id)
            val fetched = if (sound != null && sound != e.song.id) e.song.copy(id = sound, isVideo = false) else e.song
            val done = fetcher.fetch(
                fetched,
                // A part already made keeps its folder; the name's extension is the format's.
                targetFor = { audio -> File(made?.parentFile ?: folder, FileFetcher.fileName(id, audio.mime)) },
                resumeItag = if (made != null) e.itag else 0,
                stop = stop,
                progress = { bytes, length ->
                    live[id] = bytes to length
                    val t = System.nanoTime()
                    if (t - lastPublish > 250_000_000L) { lastPublish = t; publishProgress(id, bytes, length) }
                },
                started = { audio, file ->
                    current = file
                    index.update(id) { it.copy(file = file.path, mime = audio.mime, itag = audio.itag, bitrate = audio.bitrate, length = audio.length) }
                },
                forDownload = e.kind == KeptKind.DOWNLOAD,
            )
            if (stop.get() && index[id] == null) { deleteOwn(done.file); return }
            val after = index.update(id) {
                it.copy(state = DownloadState.DONE, file = done.file.path, bytes = done.bytes, length = done.bytes, failure = null,
                    failureKind = null, mime = done.audio.mime, itag = done.audio.itag, bitrate = done.audio.bitrate)
            }
            if (after == null) { deleteOwn(done.file); return }
            runCatching { autoRetryPrefs.edit().remove(id).apply() }
            live.remove(id)
            publish()
            if (after.kind == KeptKind.DOWNLOAD) scope.launch(Dispatchers.IO) { runCatching { whenDone(after.song) } }
            // A song cached ahead, or a Smart Downloads pick, that just completed may need the cache trimmed (`Downloads.kt` 547).
            if (after.kind == KeptKind.CACHE || after.smart) onCached?.invoke()
        } catch (_: FetchStoppedException) {
            // Deleted, or Prism quitting: a deleted one is gone from the list (its part goes now that it's closed); a
            // quit leaves it queued with its part.
            if (index[id] != null) index.update(id) { it.copy(state = DownloadState.QUEUED) }
            else deleteOwn(current?.let(fetcher::partOf))
        } catch (t: Throwable) {
            if (offlineHold || t.isOfflineModeException()) {
                if (index[id] != null) index.update(id) { it.copy(state = DownloadState.QUEUED) }
                else deleteOwn(current?.let(fetcher::partOf))
                return
            }
            System.err.println("download $id failed: $t")
            runCatching { failed(t) }
            val entry = index[id]
            when {
                // Deleted while it failed: nothing of it stays.
                entry == null -> deleteOwn(current?.let(fetcher::partOf))
                entry.kind == KeptKind.CACHE -> evict(listOf(id))
                else -> {
                    val why = runCatching { DownloadFailureText.describe(t) }.getOrNull()
                    val kind = runCatching { DownloadFailureText.kindOf(t) }.getOrNull() ?: DownloadFailureKind.OTHER
                    val already = entry.soundFrom != null || soundFrom.downloadSoundOf(id) != null
                    val finder = videoSoundFor
                    var fellBack = false
                    // 1.8.7 (#408): a song refused every way (or unavailable here) comes down as its music video's sound
                    // instead, once, when its video runs about as long as the song.
                    if (!already && finder != null && DownloadFallback.mayTry(entry.song, t, already)) {
                        val videoId = runCatching { runBlocking { finder(entry.song, t) } }.getOrNull()
                        if (!videoId.isNullOrBlank() && videoId != entry.song.id) {
                            soundFrom.setDownloadSound(id, videoId)
                            index.update(id) {
                                it.copy(state = DownloadState.QUEUED, failure = null, failureKind = null, soundFrom = videoId,
                                    file = null, mime = null, itag = 0, bitrate = 0, length = -1, bytes = 0)
                            }
                            runCatching { invalidate(entry.song.id) }
                            runCatching { invalidate(videoId) }
                            runCatching { onFallback?.invoke(id, videoId) }
                            restart.add(id)
                            publish()
                            fellBack = true
                        }
                    }
                    if (!fellBack) index.update(id) { it.copy(state = DownloadState.FAILED, failure = why, failureKind = kind) }
                }
            }
        } finally {
            // However it ended, the screens hear of it (never left showing a download that stopped).
            live.remove(id)
            publish()
        }
    }

    /** Told of downloads the listener deleted, songs asked for again, and Delete all ([KeptPlaylists]). */
    @Volatile var onDeletedByListener: ((Set<String>) -> Unit)? = null
    @Volatile var onAsked: ((Set<String>) -> Unit)? = null
    /** Told of every id whose files were taken away (last one standing: canvas covers/loops saved with the download). */
    @Volatile var onRemoved: ((Set<String>) -> Unit)? = null
    /** Called before Delete all and clear-manual downloads: kept playlists stop keeping (KeptPlaylists.stopAll). */
    @Volatile var onStopAll: (() -> Unit)? = null

    /** Every id with a download of any kind (finished, on its way or failed), the cache's left out. */
    fun knownIds(): Set<String> = index.all().filter { it.kind == KeptKind.DOWNLOAD }.map { it.id }.toSet() +
        losslessProvider?.invoke()?.keys.orEmpty()

    /** The song cache's entries, for its space ([CacheRoom]): a finished one's size, or the size on its way. */
    internal fun cacheItems(): List<CacheRoom.Item> = index.all().filter { it.kind == KeptKind.CACHE }.map {
        CacheRoom.Item(it.id, if (it.state == DownloadState.DONE) it.bytes else maxOf(it.length, it.bytes, 0L), it.lastPlayed)
    }

    /** Smart Downloads' picks (finished or on their way) and the space the finished ones take. */
    fun smartIds(): Set<String> = index.all().filter { it.kind == KeptKind.DOWNLOAD && it.smart }.map { it.id }.toSet()
    fun smartBytes(): Long = index.all().filter { it.kind == KeptKind.DOWNLOAD && it.smart }.sumOf { it.bytes }

    /** A download's state (the song cache's left out), or null. */
    fun stateOf(id: String): DownloadState? =
        index[id]?.takeIf { it.kind == KeptKind.DOWNLOAD }?.state
            ?: if (losslessProvider?.invoke()?.containsKey(id) == true) DownloadState.DONE else null

    /** A finished download's size, or null. */
    fun bytesOf(id: String): Long? =
        index[id]?.takeIf { it.state == DownloadState.DONE }?.bytes
            ?: losslessProvider?.invoke()?.get(id)?.bytes

    /** Smart Downloads tidying up, or the song cache cleared: not the listener's choice, so kept lists don't hear of it. */
    internal fun removeQuietly(ids: Collection<String>) = removeMany(ids, byListener = false)

    /** Clear Smart Downloads: its picks and the song cache go; downloads you asked for stay (the phone's rule). */
    fun clearSmart() = removeQuietly(smartIds() + index.all().filter { it.kind == KeptKind.CACHE }.map { it.id })

    /** Ids of failed downloads. */
    fun failedIds(): Set<String> = index.all().filter { it.state == DownloadState.FAILED }.map { it.id }.toSet()

    /** Told when a cached song is whole (the song cache then checks its space). */
    @Volatile internal var onCached: (() -> Unit)? = null

    /**
     * After a crash or a quit, the list and the files agree again: a finished file the list didn't hear of yet (a crash
     * between the rename and the list's write) counts as done when it is whole; a finished one whose file is gone is
     * dropped (not when its whole folder is out of reach: a drive that isn't connected comes back); anything not
     * finished is queued again from its part; part files nothing names are deleted. Then the queue starts again.
     */
    fun recover() {
        val roots = roots()
        val realOf = HashMap<java.nio.file.Path, java.nio.file.Path>()
        // A restore of a phone backup's Downloads part left finished audio and its list to take in (before the queue starts).
        applyPendingImport(roots)
        if (index.wasUnreadable) refind(roots)
        val all = index.all()
        val fixed = ArrayList<DownloadEntry>()
        val gone = ArrayList<String>()
        for (e in all) {
            val f = e.file?.let(::File)
            when (e.state) {
                DownloadState.DONE -> if (f == null || !f.isFile && (f.parentFile?.isDirectory == true || f.parentFile == defaultFolder)) gone += e.id
                DownloadState.QUEUED, DownloadState.DOWNLOADING -> {
                    if (f != null && f.isFile && e.length > 0 && f.length() == e.length && !fetcher.partOf(f).exists()) {
                        fixed += e.copy(state = DownloadState.DONE, bytes = f.length(), failure = null)
                    } else {
                        if (f != null && f.isFile) deleteOwn(f, roots) // not whole: a finished name only ever holds a whole file
                        if (e.state == DownloadState.DOWNLOADING) fixed += e.copy(state = DownloadState.QUEUED)
                    }
                }
                DownloadState.FAILED -> Unit
            }
        }
        index.putAll(fixed)
        index.remove(gone)
        deleteLeft(roots)
        // Prism's own part files the list doesn't name (a download deleted while a worker still wrote it), in Prism's
        // download folders only. Another program's .part files are never touched.
        val named = index.all().mapNotNull { it.file?.let { p -> ownFile(fetcher.partOf(File(p)), roots, realOf)?.path } }.toSet()
        roots.forEach { dir ->
            dir.toFile().listFiles { f -> f.name.endsWith(FileFetcher.PART_SUFFIX) }?.forEach { part ->
                val own = ownFile(part, roots, realOf)
                if (own != null && own.path !in named) own.delete()
            }
        }
        index.all().filter { it.state == DownloadState.QUEUED }.forEach { start(it.id) }
    }

    /**
     * Takes in the finished phone downloads a restore staged ([DownloadImport.FILE]): their audio is already in the
     * default downloads folder. A song this computer already has finished stays as it is (its own audio is kept); a
     * queued/failed one is replaced by the finished imported file. Called before [refind], so an unreadable old list
     * still brings this computer's other finished files back too. A list that doesn't read is dropped, not left to
     * fail every start.
     */
    private fun applyPendingImport(roots: Set<java.nio.file.Path>) {
        val file = File(dataDir, DownloadImport.FILE)
        if (!file.isFile) return
        val pending = runCatching { DownloadImport.decode(file.readText()) }.getOrElse {
            System.err.println("downloads: couldn't read ${file.name}: $it")
            file.delete()
            return
        }
        if (pending.isEmpty()) {
            file.delete()
            return
        }
        val added = ArrayList<DownloadEntry>()
        val replaced = ArrayList<File>()
        for (p in pending) {
            val own = ownFile(File(defaultFolder, p.file), roots) ?: continue
            if (!own.isFile) continue
            val existing = index[p.id]
            if (existing != null && existing.kind == KeptKind.DOWNLOAD && existing.state == DownloadState.DONE &&
                existing.file?.let(::File)?.isFile == true
            ) continue
            existing?.file?.let(::File)?.takeIf { it.path != own.path }?.let { replaced += it }
            added += DownloadEntry(
                id = p.id, song = p.song, state = DownloadState.DONE, kind = KeptKind.DOWNLOAD,
                file = own.path, mime = p.mime, itag = p.itag, bitrate = p.bitrate,
                length = p.bytes, bytes = own.length(), addedAt = p.addedAt,
            )
        }
        if (added.isNotEmpty() && !index.putAll(added)) return
        // Imported files not taken in (this computer already had the song, or the file was missing) go again, and so
        // does a replaced cache/queued entry's old file when nothing names it any more.
        val referenced = index.all().mapNotNull { it.file }.toSet()
        for (p in pending) {
            val f = ownFile(File(defaultFolder, p.file), roots) ?: continue
            if (f.path !in referenced) runCatching { f.delete() }
        }
        for (old in replaced) if (old.path !in referenced) deleteOwn(old, roots)
        file.delete()
    }

    /**
     * The list was unreadable: finished files in Prism's download folders whose song Prism knows ([known]) come back
     * as downloads (a finished name only ever holds a whole file). Nothing is deleted for it.
     */
    private fun refind(roots: Set<java.nio.file.Path>) {
        val found = ArrayList<DownloadEntry>()
        roots.forEach { dir ->
            dir.toFile().listFiles()?.forEach { f ->
                val own = ownFile(f, roots) ?: return@forEach
                if (!own.isFile || FileFetcher.mimeOfExtension(own.extension) == null) return@forEach
                val id = own.nameWithoutExtension
                if (index[id] != null || found.any { it.id == id }) return@forEach
                val song = runCatching { known(id) }.getOrNull() ?: return@forEach
                found += DownloadEntry(
                    id, song, DownloadState.DONE, file = own.path, mime = FileFetcher.mimeOfExtension(own.extension),
                    length = own.length(), bytes = own.length(), addedAt = own.lastModified(),
                )
            }
        }
        index.putAll(found)
    }

    private fun publish() {
        val list = index.all()
        val media = list.filter { it.kind == KeptKind.DOWNLOAD }.associate { e ->
            val (bytes, length) = live[e.id] ?: (e.bytes to e.length)
            val pct = if (e.state == DownloadState.DONE) 100f else percentOf(bytes, length)
            e.id to DownloadInfo(
                e.song, e.state, pct, if (e.state == DownloadState.DONE) e.bytes else bytes, e.addedAt,
                e.failure, e.smart, e.failureKind,
            )
        }
        // Synced local lossless/lossy files are listed as downloads (the phone's _lossless + _media; a real download wins).
        val synced = losslessProvider?.invoke()?.mapValues { (_, s) ->
            DownloadInfo(s.song, DownloadState.DONE, 100f, s.bytes, s.addedAt, null, false, null, lossless = true, ownFile = s.path)
        }.orEmpty()
        _downloads.value = synced + media
        _cached.value = list.filter { it.kind == KeptKind.CACHE && it.state == DownloadState.DONE }.map { it.id }.toSet()
    }

    private fun percentOf(bytes: Long, length: Long) = if (length > 0) (bytes * 100f / length).coerceIn(0f, 100f) else 0f

    /** One song got further: only its line changes (several times a second for each worker, however long the list is). */
    private fun publishProgress(id: String, bytes: Long, length: Long) = _downloads.update { all ->
        val d = all[id] ?: return@update all
        all + (id to d.copy(percent = percentOf(bytes, length), bytes = bytes))
    }

    /** Stops the workers; what was coming down stays as parts, queued for the next start. */
    override fun close() {
        closed = true
        running.values.forEach { it.set(true) }
        pool.shutdownNow()
        runCatching { pool.awaitTermination(3, TimeUnit.SECONDS) }
    }

    /** Waits for the queue to empty (tests). */
    internal fun awaitIdle(timeoutMs: Long = 20_000): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (running.isNotEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
        return running.isEmpty()
    }

    companion object {
        const val PREFS = "download_place"
        private const val KEY_FOLDER = "folder"
        /** Every folder picked for downloads (files may still be there): where Prism may tidy its own files. */
        private const val KEY_USED = "folders_used"
        /** Files removed while something had them open, to delete at the next start. */
        private const val KEY_LEFT = "files_left"
        /** How often a download YouTube refused (403) tries again by itself (the phone's AUTO_RETRY_GAP_MS). */
        const val AUTO_RETRY_GAP_MS = 6 * 60 * 60_000L

        /** The phone's rule: a file on this computer is offline already; episodes from a feed and live streams don't download. */
        fun canDownload(song: Song) = !song.isLocal && !song.isRss && !song.isLive
    }
}
