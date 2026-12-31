package desktop.canvas

import com.prism.music.data.canvas.CanvasArtwork
import com.prism.music.data.canvas.CanvasRepository
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import desktop.data.writeWhole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Saved animated covers with downloads on the desktop (the phone's CanvasStore, adapted to Windows): Prism's own
 * animated covers only (never Spotify's), kept in `<data>/canvas/saved` and recorded in `saved_covers.json` (atomic
 * write). Loops cut from music videos live in [DesktopClips]'s [ClipFiles] (`canvas/clips_saved`, `canvas/clips_recent`)
 * and are moved between recent and saved by [DesktopClips.keepWithDownload]/[DesktopClips.forgetDownloads].
 *
 * `savedBytes` / `recentBytes` include both the saved animated cover files and the clips' folders, so the Storage
 * resources page counts them as "Animated covers". `clearSaved` drops saved covers and saved loops; `clearRecent` drops
 * the recent loops. `prune` removes saved files nothing references any more.
 *
 * Wire in Main with:
 * ```
 * val canvasStore = DesktopCanvasStore(dataDir, net.http, canvas.repo, canvas.clips, { settingsRepo.current }, appScope)
 * canvasStore.attach(canvas)
 * offline.canvasStore = canvasStore
 * ```
 * (or pass it to [desktop.offline.Offline.create]). Without wiring, the store still works on its own and Offline's
 * hooks are no-ops.
 */
class DesktopCanvasStore(
    dataDir: File,
    private val http: OkHttpClient? = null,
    private val repo: CanvasRepository? = null,
    private val clips: DesktopClips? = null,
    private val settings: () -> AppSettings? = { null },
    private val scope: CoroutineScope? = null,
    private val mayFetch: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
    /** Tests/injection: the Prism cover for a song instead of asking [repo]. */
    private val artFor: (suspend (Song) -> CanvasArtwork?)? = null,
) : AutoCloseable {
    private val dir = File(dataDir, "canvas")
    private val savedDir = File(dir, "saved")
    private val indexFile = File(dir, "saved_covers.json")
    private val lock = Any()

    @Serializable
    private data class SavedCover(
        val songId: String,
        val url: String,
        val file: String,
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val fallbackUrl: String? = null,
        val savedAt: Long = 0,
    )

    private val entries = LinkedHashMap<String, SavedCover>()
    private val busy = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var loaded = false

    private fun load() {
        if (loaded) return
        loaded = true
        if (!indexFile.isFile) return
        runCatching { JSON.decodeFromString(LIST, indexFile.readText()) }
            .onSuccess { list -> list.forEach { entries[it.songId] = it } }
            .onFailure { System.err.println("canvas: couldn't read ${indexFile.name}: $it") }
    }

    private fun saveIndex() {
        runCatching { writeWhole(indexFile, JSON.encodeToString(LIST, entries.values.toList())) }
            .onFailure { System.err.println("canvas: couldn't write ${indexFile.name}: $it") }
    }

    /** Where [url]'s saved file is kept (hashed, with an extension from the link). */
    private fun fileFor(url: String): File {
        val safe = url.substringBefore('?').substringAfterLast('/').substringAfterLast('.', "mp4").filter { it.isLetterOrDigit() }.take(6).ifBlank { "mp4" }
        val name = MessageDigest.getInstance("SHA-1").digest(url.toByteArray()).joinToString("") { "%02x".format(it) } + ".$safe"
        return File(savedDir, name)
    }

    /**
     * Keeps the Prism animated cover for [song] with its download: marks it saved in [CanvasRepository], moves any
     * recent loop of the song to the saved loops ([DesktopClips.keepWithDownload]) and, when online and Canvas's
     * "with downloads" is on, fetches its clip into the saved folder. Blocks when no scope was given; otherwise runs
     * in the background. Prism's own covers only; Spotify's canvas is never saved.
     */
    fun saveWithDownload(song: Song) {
        repo?.setSavedWithDownload(song.id, true)
        val run: suspend () -> Unit = {
            runCatching { clips?.keepWithDownload(song) }
            fetchCover(song)
        }
        val s = scope
        if (s != null) s.launch(Dispatchers.IO) { runCatching { run() } } else runBlocking { runCatching { run() } }
    }

    private suspend fun fetchCover(song: Song) {
        if (!mayFetch() || com.prism.music.data.OfflineMode.active) return
        if (settings()?.behavior?.canvas?.withDownloads == false) return
        val r = repo
        val h = http ?: return
        val custom = artFor
        if (r == null && custom == null) return
        if (busy.add(song.id).not()) return
        try {
            val art = runCatching { custom?.invoke(song) ?: r?.prismCoverFor(song) }.getOrNull() ?: return
            // Spotify's canvas is never saved (plan D5), and HLS playlists are kept for the player's streaming path.
            if (art.spotify) return
            val url = art.url.takeIf { it.startsWith("http") && !it.substringBefore('?').endsWith(".m3u8") } ?: return
            synchronized(lock) {
                load()
                entries[song.id]?.takeIf { it.url == url && File(it.file).isFile }?.let { return }
            }
            val bytes = fetch(h, url) ?: art.fallbackUrl?.takeIf { it.startsWith("http") && !it.substringBefore('?').endsWith(".m3u8") }?.let { fetch(h, it) } ?: return
            if (bytes.isEmpty()) return
            savedDir.mkdirs()
            val target = fileFor(url)
            val tmp = File.createTempFile("cover", ".part", savedDir)
            try {
                tmp.writeBytes(bytes)
                java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } finally { tmp.delete() }
            val old = synchronized(lock) {
                load()
                val prev = entries.put(song.id, SavedCover(song.id, url, target.path, art.title, art.artist, art.album, art.fallbackUrl, now()))
                saveIndex()
                prev?.file?.let(::File)?.takeIf { it.path != target.path }
            }
            if (old != null && !referenced(old.path)) old.delete()
        } finally {
            busy.remove(song.id)
        }
    }

    private fun fetch(http: OkHttpClient, url: String): ByteArray? = runCatching {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return null
            val body = r.body
            if (body.contentLength() > MAX_BYTES) return null
            body.bytes().takeIf { it.isNotEmpty() && it.size <= MAX_BYTES }
        }
    }.getOrNull()

    /** The saved Prism animated cover file for [song], or null when none is kept. */
    fun savedArtworkFor(song: Song): CanvasArtwork? {
        val e = synchronized(lock) { load(); entries[song.id] } ?: return null
        val f = File(e.file)
        if (!f.isFile) return null
        return CanvasArtwork(url = f.absolutePath, fallbackUrl = e.fallbackUrl, title = e.title ?: song.title, artist = e.artist ?: song.artistText, album = e.album ?: song.album?.title)
    }

    /** Whether a saved animated cover file is kept for [song]. */
    fun hasSaved(songId: String): Boolean = synchronized(lock) { load(); entries[songId]?.let { File(it.file).isFile } == true }

    /** The saved animated cover file for [songId], if kept. */
    fun savedFileFor(songId: String): File? = synchronized(lock) { load(); entries[songId]?.let { File(it.file) } }?.takeIf { it.isFile }

    /** Deletes saved covers nothing saved uses any more (prune of [CanvasRepository]'s saved ids/downloads and albums). */
    fun prune() {
        val saved = repo?.saved?.value
        val gone = synchronized(lock) {
            load()
            val out = ArrayList<SavedCover>()
            if (saved != null) {
                val it = entries.values.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (!saved.has(e.songId, e.album)) { out += e; it.remove() }
                }
                if (out.isNotEmpty()) saveIndex()
            }
            out
        }
        gone.forEach { e -> if (!referenced(e.file)) File(e.file).delete() }
    }

    private fun referenced(file: String): Boolean = synchronized(lock) { load(); entries.values.any { it.file == file } }

    /** Everything kept on disk for animated covers (saved covers + saved loops). */
    val savedBytes: Long
        get() = synchronized(lock) { load(); dirBytes(savedDir) } + (clips?.files?.savedBytes ?: 0L)

    /** Everything kept for recently played loops. */
    val recentBytes: Long get() = clips?.files?.recentBytes ?: 0L

    /** Clears the saved animated covers and loops (the settings page's remove all). */
    fun clearSaved() {
        repo?.clearSaved()
        clips?.files?.clearSaved()
        synchronized(lock) {
            load()
            entries.clear()
            saveIndex()
        }
        savedDir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    /** Clears the recent loops. */
    fun clearRecent() {
        clips?.files?.clearRecent()
    }

    /** Forgets saved covers/loops for downloaded songs that were removed (their loops go back to recent and prune). */
    fun forgetDownloads(ids: Collection<String>) {
        if (ids.isEmpty()) return
        ids.forEach { repo?.setSavedWithDownload(it, false) }
        val deleted = ArrayList<SavedCover>()
        synchronized(lock) {
            load()
            for (id in ids) entries.remove(id)?.let { deleted += it }
            if (deleted.isNotEmpty()) saveIndex()
        }
        deleted.forEach { e -> if (!referenced(e.file)) File(e.file).delete() }
        val block: suspend () -> Unit = { runCatching { clips?.forgetDownloads(ids) } }
        val s = scope
        if (s != null) s.launch(Dispatchers.IO) { block() } else runBlocking { block() }
    }

    /** Hooks this store into [DesktopCanvas]'s offline source (saved covers show with no network). */
    fun attach(canvas: DesktopCanvas) {
        canvas.offlineArtwork = { song -> savedArtworkFor(song) }
        canvas.clips = clips ?: canvas.clips
    }

    override fun close() = Unit

    companion object {
        private const val MAX_BYTES = 80L * 1024 * 1024
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val LIST = ListSerializer(SavedCover.serializer())

        /** Sum of the files under [dir], never following symbolic links. Read-only (touches nothing). */
        fun dirBytes(dir: File): Long {
            if (!dir.exists()) return 0L
            if (java.nio.file.Files.isSymbolicLink(dir.toPath())) return 0L
            return runCatching {
                dir.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                    .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                    .sumOf { runCatching { it.length() }.getOrDefault(0L) }
            }.getOrDefault(0L)
        }
    }
}
