package desktop.offline

import android.content.FilePrefs
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.stream.ResolvedStream
import com.prism.music.data.stream.StreamResolver
import desktop.data.writeWhole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A music video saved for offline: its picture, plus the video's own audio when that isn't the song's (the phone's VideoDownload). */
data class VideoDownloadInfo(
    val videoId: String,
    val state: DownloadState,
    val percent: Float = 0f,
    val bytes: Long = 0L,
    val addedAt: Long = 0L,
    val failure: String? = null,
)

@Serializable
private data class VideoEntry(
    val songId: String,
    val song: Song,
    val videoId: String = "",
    val state: DownloadState = DownloadState.QUEUED,
    val pictureFile: String? = null,
    val pictureMime: String? = null,
    val pictureItag: Int = 0,
    val audioFile: String? = null,
    val audioMime: String? = null,
    val audioItag: Int = 0,
    val audioNeeded: Boolean = false,
    val bytes: Long = 0L,
    val addedAt: Long = 0L,
    val failure: String? = null,
    val failureKind: DownloadFailureKind? = null,
)

/**
 * Music videos kept for offline on the desktop (the phone's `Downloads.videos` / `downloadVideo`): the video's picture
 * and, when the video isn't the song itself (or its audio isn't supplied by a song download), the video's own audio.
 * Files live in `<data>/video/offline`, the list in `<data>/video/downloads.json` (atomic [writeWhole]); parts are
 * `<name>.prism.part` and become whole files in one atomic move via [FileFetcher]. Downloads never touch anything
 * outside the owned `offline` folder; locked files are retried at the next start.
 *
 * The player's video mode reads the saved picture through [desktop.video.MusicVideos.offline]
 * (`MusicVideos.source(videoId)`); [videoFile] and [downloadedVideoId] are the lookup, and [audioFileForSong] is the
 * video's own sound for the player/offline opener when the song itself wasn't downloaded. [Offline] wires
 * `download_video_on_stream` and song downloads when it is created (via its own `videoDownloads`).
 */
class VideoDownloads(
    private val dataDir: File,
    private val http: OkHttpClient,
    private val resolver: () -> StreamResolver?,
    private val scope: CoroutineScope,
    /** Finds the music video for a song (YouTubeMusic.findMusicVideo); null: only songs already videos have one. */
    private val videoOf: (suspend (Song) -> String?)? = null,
    /** Whether [songId]'s audio is already playable here (a downloaded song), so a video of the same id needs no audio part. */
    private val audioSupplied: (String) -> Boolean = { false },
    private val settings: () -> AppSettings? = { null },
    private val mayFetch: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
    private val background: Boolean = false,
    /** Injectable stream lookup (tests); null uses [resolver]. */
    private val resolveVideo: ((String) -> ResolvedStream)? = null,
    /** Injectable link invalidation paired with [resolveVideo] (tests). */
    private val invalidateVideo: ((String, Boolean, Boolean) -> Unit)? = null,
) : AutoCloseable {
    /** Called with (song, videoId) once both parts are whole (Offline can also download the song). */
    @Volatile var onVideoDone: ((Song, String) -> Unit)? = null
    /** Called with (song, priority) to also download the song itself; Offline wires this to DesktopDownloads. */
    @Volatile var onDownloadSong: ((Song, Int) -> Unit)? = null
    private val root = File(dataDir, "video")
    private val offlineDir = File(root, "offline")
    private val indexFile = File(root, "downloads.json")
    private val leftPrefs = FilePrefs(File(root, "video_left.json"))
    private val lock = Any()
    private val entries = LinkedHashMap<String, VideoEntry>()
    private var loaded = false
    private val pool: ExecutorService = Executors.newFixedThreadPool(2) { r -> Thread(r, "prism-video-dl").apply { isDaemon = true } }
    private val running = ConcurrentHashMap<String, AtomicBoolean>()
    private val live = ConcurrentHashMap<String, Pair<Long, Long>>()
    @Volatile private var closed = false
    @Volatile private var offlineHold = com.prism.music.data.OfflineMode.active
    private val ready = CountDownLatch(1)

    private val _videos = MutableStateFlow<Map<String, VideoDownloadInfo>>(emptyMap())
    /** Saved/downloading videos by song id (the phone's `videos`). */
    val videos: StateFlow<Map<String, VideoDownloadInfo>> = _videos

    init {
        val prepare = Runnable {
            try { recoverInternal() } catch (e: Exception) { System.err.println("videos: couldn't put the list right: $e") }
            finally { ready.countDown() }
        }
        if (background) Thread(prepare, "prism-videos-start").apply { isDaemon = true }.start() else prepare.run()
    }

    private fun load() {
        if (loaded) return
        loaded = true
        if (!indexFile.isFile) return
        runCatching { JSON.decodeFromString(LIST, indexFile.readText()) }
            .onSuccess { list -> list.forEach { entries[it.songId] = it } }
            .onFailure {
                System.err.println("videos: couldn't read ${indexFile.name}, starting a new list: $it")
                runCatching { indexFile.copyTo(File(indexFile.path + ".bad"), overwrite = true) }
            }
    }

    private fun save() {
        runCatching { writeWhole(indexFile, JSON.encodeToString(LIST, entries.values.toList())) }
            .onFailure { System.err.println("videos: couldn't write ${indexFile.name}: $it") }
    }

    private fun update(songId: String, change: (VideoEntry) -> VideoEntry): VideoEntry? = synchronized(lock) {
        load()
        val old = entries[songId] ?: return null
        val new = change(old)
        if (new != old) { entries[songId] = new; save() }
        new
    }

    private fun put(entry: VideoEntry) = synchronized(lock) { load(); entries[entry.songId] = entry; save() }
    private fun get(songId: String): VideoEntry? = synchronized(lock) { load(); entries[songId] }

    private fun publish() {
        val list = synchronized(lock) { load(); entries.values.toList() }
        _videos.value = list.associate { e ->
            val (bytes, length) = live[e.songId] ?: (e.bytes to maxOf(e.bytes, 1L))
            val pct = if (e.state == DownloadState.DONE) 100f else if (e.state == DownloadState.FAILED) 0f else if (length > 0) (bytes * 100f / length).coerceIn(0f, 100f) else if (e.state == DownloadState.DOWNLOADING) 50f else 0f
            e.songId to VideoDownloadInfo(e.videoId, e.state, pct, if (e.state == DownloadState.DONE) e.bytes else bytes, e.addedAt, e.failure)
        }
    }

    // ------------------------------------------------------------------ Owned files

    private fun safeId(id: String) = id.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(80).ifBlank { "id" }

    private fun ownFile(f: File?): File? {
        if (f == null) return null
        return runCatching {
            offlineDir.mkdirs()
            val p = f.toPath().toAbsolutePath().normalize()
            val parent = p.parent?.toRealPath() ?: return null
            if (parent != offlineDir.toPath().toRealPath()) return null
            if (java.nio.file.Files.isSymbolicLink(p)) return null
            parent.resolve(p.fileName).toFile()
        }.getOrNull()
    }

    private fun deleteOwn(f: File?) {
        val own = ownFile(f) ?: return
        if (own.delete() || !own.exists() || own.name.endsWith(FileFetcher.PART_SUFFIX)) return
        // Locked (the player has it open): tried again at the next start.
        synchronized(leftPrefs) { leftPrefs.edit().putString("left:" + own.path, own.path).apply() }
    }

    private fun deleteEntryFiles(e: VideoEntry) {
        e.pictureFile?.let(::File)?.let { deleteOwn(it); deleteOwn(partOf(it)) }
        e.audioFile?.let(::File)?.let { deleteOwn(it); deleteOwn(partOf(it)) }
    }

    private fun partOf(f: File) = File(f.path + FileFetcher.PART_SUFFIX)

    private fun deleteLeft() {
        val left = synchronized(leftPrefs) { leftPrefs.all.values.mapNotNull { it as? String } }
        if (left.isEmpty()) return
        val still = ArrayList<String>()
        for (path in left) {
            val f = File(path)
            if (!f.exists()) continue
            if (ownFile(f)?.delete() != true && f.exists()) still += path
        }
        synchronized(leftPrefs) {
            val e = leftPrefs.edit()
            leftPrefs.all.keys.forEach { e.remove(it) }
            still.forEach { e.putString("left:$it", it) }
            e.apply()
        }
    }

    // ------------------------------------------------------------------ Asking

    /**
     * Saves [song]'s music video for offline: its picture and its own sound when needed (the phone's `downloadVideo`).
     * Also queues the song download when [onDownloadSong] is wired (Offline's default). [priority] is kept for parity
     * (the desktop's queue is FIFO). Nothing for a live stream.
     */
    fun downloadVideo(song: Song, priority: Int = DownloadPriority.REST) {
        if (closed || song.isLive) return
        // The song itself goes to Downloads too (as on the phone; Offline wires the hook).
        runCatching { onDownloadSong?.invoke(song, priority) }
        if (offlineHold || !mayFetch()) return
        val existing = get(song.id)
        if (existing != null && (existing.state == DownloadState.DONE || existing.state == DownloadState.QUEUED || existing.state == DownloadState.DOWNLOADING)) return
        val entry = (existing ?: VideoEntry(song.id, song, addedAt = now(), videoId = if (song.isVideo) song.id else ""))
            .copy(song = song, state = DownloadState.QUEUED, failure = null, failureKind = null, addedAt = existing?.addedAt?.takeIf { it > 0 } ?: now(),
                videoId = if (song.isVideo) song.id else "")
        put(entry)
        publish()
        start(song.id)
    }

    /** Takes back a saved video (the song stays downloaded). Safe for files the player has open. */
    fun removeVideo(songId: String) {
        running[songId]?.set(true)
        val gone = synchronized(lock) { load(); entries.remove(songId)?.also { save() } }
        gone?.let(::deleteEntryFiles)
        publish()
    }

    /** Takes back the saved videos for [ids]: a song id, or a video id (any entry whose video is one of them). */
    fun removeVideos(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val want = ids.toSet()
        val gone = synchronized(lock) {
            load()
            val out = entries.values.filter { it.songId in want || it.videoId in want }
            out.forEach { entries.remove(it.songId) }
            if (out.isNotEmpty()) save()
            out
        }
        gone.forEach { running[it.songId]?.set(true); deleteEntryFiles(it) }
        publish()
    }

    /** Deletes every saved video and its files, inside the owned folder only. */
    fun clearAll() {
        val all = synchronized(lock) { load(); entries.values.toList().also { entries.clear(); save() } }
        all.forEach { running[it.songId]?.set(true); deleteEntryFiles(it) }
        // Leftover parts of deleted downloads in the owned folder.
        offlineDir.listFiles { f -> f.name.endsWith(FileFetcher.PART_SUFFIX) }?.forEach { ownFile(it)?.delete() }
        publish()
    }

    /** Offline mode or the network went away: holds queued videos without failing them, and resumes when back. */
    fun holdOffline(on: Boolean) {
        if (!on && !offlineHold) return
        offlineHold = on
        if (on) running.values.forEach { it.set(true) }
        else synchronized(lock) { load(); entries.values.filter { it.state == DownloadState.QUEUED }.map { it.songId } }.forEach(::start)
    }

    // ------------------------------------------------------------------ Reading

    /** The video id saved whole for [songId] (null until every part is here). */
    fun downloadedVideoId(songId: String): String? {
        val e = get(songId) ?: return null
        if (e.state != DownloadState.DONE) return null
        val p = e.pictureFile?.let(::File)?.takeIf { it.isFile }
        if (p == null) return null
        if (e.audioNeeded && e.audioFile?.let(::File)?.isFile != true) return null
        return e.videoId
    }

    /** Whether the video [videoId] is all here, whichever song it was saved for. */
    fun videoSaved(videoId: String): Boolean =
        synchronized(lock) { load(); entries.values.any { it.videoId == videoId && downloadedVideoId(it.songId) != null } }

    /** The saved picture file of [videoId], or null (for MusicVideos.source's offline hook). */
    fun videoFile(videoId: String): File? {
        val e = synchronized(lock) { load(); entries.values.firstOrNull { it.videoId == videoId } } ?: return null
        if (downloadedVideoId(e.songId) == null) return null
        return e.pictureFile?.let(::File)?.takeIf { it.isFile }
    }

    /** The saved picture file of [songId]. */
    fun pictureFileFor(songId: String): File? =
        if (downloadedVideoId(songId) == null) null else get(songId)?.pictureFile?.let(::File)?.takeIf { it.isFile }

    /** The saved video's own audio file for [songId] (when one was needed). */
    fun audioFileForSong(songId: String): File? = audioFileFor(songId)

    /** The saved video's own audio file for [songId] (when one was needed). */
    fun audioFileFor(songId: String): File? {
        val e = get(songId) ?: return null
        if (e.state != DownloadState.DONE) return null
        return e.audioFile?.let(::File)?.takeIf { it.isFile }
    }

    /** The saved audio's mime type, when known. */
    fun audioMimeFor(songId: String): String? = get(songId)?.audioMime

    /** Total bytes of every saved/partly saved video. */
    val totalBytes: Long get() = synchronized(lock) { load(); entries.values.sumOf { it.bytes } }

    /** How many videos are whole. */
    val completedCount: Int get() = synchronized(lock) { load(); entries.values.count { it.state == DownloadState.DONE } }

    /** A video's download state by song id, or null. */
    fun stateOf(songId: String): DownloadState? = get(songId)?.state

    /** The failure words of a failed video, or null. */
    fun failureOf(songId: String): String? = get(songId)?.failure

    // ------------------------------------------------------------------ Recovery and work

    /**
     * After a crash or a quit: finished entries whose files are gone are dropped; unfinished ones are queued again from
     * their parts; parts nothing names and files deferred while locked are cleaned up inside the owned folder; queued
     * ones start again.
     */
    fun recover() {
        ready.await(30_000, TimeUnit.MILLISECONDS)
        recoverInternal()
    }

    private fun recoverInternal() {
        offlineDir.mkdirs()
        val fixed = ArrayList<VideoEntry>()
        val gone = ArrayList<VideoEntry>()
        synchronized(lock) {
            load()
            for (e in entries.values) {
                val pic = e.pictureFile?.let(::File)
                val aud = e.audioFile?.let(::File)
                when (e.state) {
                    DownloadState.DONE -> {
                        val ok = pic != null && pic.isFile && (!e.audioNeeded || (aud != null && aud.isFile))
                        if (!ok) gone += e
                    }
                    DownloadState.QUEUED, DownloadState.DOWNLOADING -> {
                        // A finished name only holds a whole file: a partial file under it is started over.
                        if (pic != null && pic.isFile && partOf(pic).exists()) deleteOwn(pic)
                        if (aud != null && aud.isFile && partOf(aud).exists()) deleteOwn(aud)
                        fixed += if (e.state == DownloadState.DOWNLOADING) e.copy(state = DownloadState.QUEUED) else e
                    }
                    DownloadState.FAILED -> Unit
                }
            }
            fixed.forEach { entries[it.songId] = it }
            gone.forEach { entries.remove(it.songId) }
            if (fixed.isNotEmpty() || gone.isNotEmpty()) save()
        }
        gone.forEach(::deleteEntryFiles)
        deleteLeft()
        // Prism's own stray parts not named by any entry (deleted while a worker wrote it).
        val named = synchronized(lock) {
            load()
            entries.values.flatMap { e -> listOfNotNull(e.pictureFile?.let { partOf(File(it)).path }, e.audioFile?.let { partOf(File(it)).path }) }.toSet()
        }
        offlineDir.listFiles { f -> f.name.endsWith(FileFetcher.PART_SUFFIX) }?.forEach { f ->
            if (ownFile(f)?.path !in named) ownFile(f)?.delete()
        }
        publish()
        synchronized(lock) { load(); entries.values.filter { it.state == DownloadState.QUEUED }.map { it.songId } }.forEach(::start)
    }

    private fun start(songId: String) {
        if (closed || offlineHold) return
        val stop = AtomicBoolean(false)
        if (running.putIfAbsent(songId, stop) != null) return
        try {
            pool.execute {
                try { run(songId, stop) } finally {
                    running.remove(songId, stop); live.remove(songId)
                    if (!closed && !offlineHold && get(songId)?.state == DownloadState.QUEUED) start(songId)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            running.remove(songId, stop)
        }
    }

    private fun run(songId: String, stop: AtomicBoolean) {
        ready.await()
        if (stop.get() || offlineHold) return
        val e = get(songId) ?: return
        if (e.state == DownloadState.DONE) return
        try {
            update(songId) { it.copy(state = DownloadState.DOWNLOADING, failure = null, failureKind = null) }
            publish()
            // Which music video: the song itself when it is one, else the injected finder.
            var videoId = e.videoId.takeIf { it.isNotBlank() }
            if (videoId == null) videoId = if (e.song.isVideo) e.song.id else runCatching { runBlocking { videoOf?.invoke(e.song) } }.getOrNull()
            if (videoId.isNullOrBlank()) {
                // No video for this song: nothing is kept (the phone tells the listener; desktop removes the placeholder).
                synchronized(lock) { load(); entries.remove(songId); save() }
                publish()
                return
            }
            val vId = videoId
            val first = resolveFor(vId)
            val picUrl = first.videoUrl ?: throw IOException("no picture stream for $vId")
            val picMime = videoMime(first)
            val picExt = if (picMime.contains("webm")) "webm" else "mp4"
            val needAudio = vId != songId || !audioSupplied(songId)
            update(songId) { it.copy(videoId = vId, audioNeeded = needAudio) }

            // ---- picture
            var entry = get(songId) ?: return
            val picTarget = ownFile(entry.pictureFile?.let(::File)) ?: File(offlineDir, "${safeId(songId)}.${safeId(vId)}.video.$picExt")
            if (entry.pictureFile == null) update(songId) { it.copy(pictureFile = picTarget.path, pictureMime = picMime, pictureItag = videoItag(first)) }
            if (entry.pictureFile?.let(::File)?.isFile != true || entry.pictureFile != picTarget.path) {
                val source = PartSource({ resolveFor(vId) }, { code -> invalidateFor(vId, code == 403, code in 500..599) }, true, picUrl, -1, picMime, videoItag(first))
                val fetcher = FileFetcher(http, source, retryPausesMs = listOf(50, 100, 200))
                val done = fetcher.fetch(
                    entry.song, targetFor = { picTarget }, resumeItag = if (partOf(picTarget).isFile) entry.pictureItag else 0,
                    stop = stop, progress = { bytes, length -> live[songId] = bytes to maxOf(length, 1L) },
                    started = { audio, file -> update(songId) { it.copy(pictureFile = file.path, pictureMime = audio.mime, pictureItag = audio.itag) } },
                    forDownload = true,
                )
                if (stop.get() && get(songId) == null) { deleteOwn(done.file); return }
                update(songId) { it.copy(pictureFile = done.file.path, pictureMime = done.audio.mime, pictureItag = done.audio.itag, bytes = done.bytes) }
            }

            // ---- audio (the video's own sound, when the song/the video doesn't supply it)
            entry = get(songId) ?: return
            if (needAudio) {
                val audioMime = first.mimeType
                val ext = FileFetcher.extensionOf(audioMime)
                val audTarget = ownFile(entry.audioFile?.let(::File)) ?: File(offlineDir, "${safeId(songId)}.${safeId(vId)}.audio.$ext")
                if (entry.audioFile == null) update(songId) { it.copy(audioFile = audTarget.path, audioMime = audioMime, audioItag = first.itag) }
                if (entry.audioFile?.let(::File)?.isFile != true || entry.audioFile != audTarget.path) {
                    val source = PartSource({ resolveFor(vId) }, { code -> invalidateFor(vId, code == 403, code in 500..599) }, false, first.audioUrl, first.contentLength, audioMime, first.itag)
                    val fetcher = FileFetcher(http, source, retryPausesMs = listOf(50, 100, 200))
                    val picBytes = get(songId)?.bytes ?: 0L
                    val done = fetcher.fetch(
                        entry.song, targetFor = { audTarget }, resumeItag = if (partOf(audTarget).isFile) entry.audioItag else 0,
                        stop = stop, progress = { bytes, length -> live[songId] = (picBytes + bytes) to (picBytes + maxOf(length, 1L)) },
                        started = { audio, file -> update(songId) { it.copy(audioFile = file.path, audioMime = audio.mime, audioItag = audio.itag) } },
                        forDownload = true,
                    )
                    if (stop.get() && get(songId) == null) { deleteOwn(done.file); return }
                    update(songId) { it.copy(audioFile = done.file.path, audioMime = done.audio.mime, audioItag = done.audio.itag, bytes = (get(songId)?.bytes ?: 0L) + done.bytes) }
                }
            }
            val after = update(songId) {
                val total = listOfNotNull(it.pictureFile, it.audioFile).map { f -> File(f).takeIf(File::isFile)?.length() ?: 0L }.sum()
                it.copy(state = DownloadState.DONE, bytes = total, failure = null, failureKind = null)
            } ?: return
            if (after.state == DownloadState.DONE) {
                live.remove(songId)
                publish()
                runCatching { onVideoDone?.invoke(after.song, after.videoId) }
            }
        } catch (e: FetchStoppedException) {
            if (get(songId) != null) update(songId) { it.copy(state = DownloadState.QUEUED) }
            else get(songId)?.let(::deleteEntryFiles)
        } catch (t: Throwable) {
            if (offlineHold || t.isOfflineModeException()) {
                if (get(songId) != null) update(songId) { it.copy(state = DownloadState.QUEUED) }
                return
            }
            System.err.println("video $songId failed: $t")
            if (get(songId) == null) return
            update(songId) {
                it.copy(
                    state = DownloadState.FAILED,
                    failure = runCatching { DownloadFailureText.describe(t) }.getOrNull(),
                    failureKind = runCatching { DownloadFailureText.kindOf(t) }.getOrNull() ?: DownloadFailureKind.OTHER,
                )
            }
        } finally {
            live.remove(songId)
            publish()
        }
    }

    private fun videoMime(s: ResolvedStream): String {
        val codec = s.videoCodec.orEmpty().lowercase()
        return if (codec.contains("vp9") || codec.contains("vp8") || codec.contains("av01")) "video/webm" else "video/mp4"
    }

    /** YouTube's video itag isn't on ResolvedStream; the height/codec pair identifies a rendition well enough for resume. */
    private fun videoItag(s: ResolvedStream): Int =
        (s.videoHeight * 1000 + (s.videoCodec.hashCode() and 0xff)).let { if (it == 0) 999_999 else it }

    private fun resolveFor(videoId: String): ResolvedStream {
        resolveVideo?.let { return it(videoId) }
        val r = resolver() ?: throw IOException("no stream resolver")
        return r.resolve(videoId, withVideo = true)
    }

    private fun invalidateFor(videoId: String, refused: Boolean, unavailable: Boolean) {
        val custom = resolveVideo
        if (custom != null) {
            invalidateVideo?.invoke(videoId, refused, unavailable)
        } else {
            resolver()?.invalidate(videoId, refused = refused, unavailable = unavailable)
        }
    }

    /** A fixed link for a video part, refreshed through the resolver after a 403/5xx. */
    private class PartSource(
        private val resolveAgain: () -> ResolvedStream,
        private val invalidateAgain: (Int) -> Unit,
        private val video: Boolean,
        firstUrl: String,
        firstLength: Long,
        firstMime: String,
        firstItag: Int,
    ) : SongSource {
        private val initial = RemoteAudio(firstUrl, firstLength, firstMime, firstItag, 0)
        @Volatile private var used = false
        override fun link(song: Song, refusedCode: Int): RemoteAudio {
            if (refusedCode <= 0 && !used) {
                used = true
                return initial
            }
            if (refusedCode > 0) invalidateAgain(refusedCode)
            val s = resolveAgain()
            return if (video) {
                val webm = s.videoCodec.orEmpty().lowercase().let { it.contains("vp9") || it.contains("vp8") || it.contains("av01") }
                RemoteAudio(
                    s.videoUrl ?: throw IOException("no picture stream"), -1, if (webm) "video/webm" else "video/mp4",
                    s.videoHeight * 1000 + (s.videoCodec.hashCode() and 0xff), 0,
                )
            } else {
                RemoteAudio(s.audioUrl, s.contentLength, s.mimeType, s.itag, s.bitrate)
            }
        }
    }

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
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        private val LIST = ListSerializer(VideoEntry.serializer())
    }
}
