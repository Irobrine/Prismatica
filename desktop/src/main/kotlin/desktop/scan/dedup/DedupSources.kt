package desktop.scan.dedup

import com.prism.music.data.dedup.DedupScanner
import com.prism.music.data.dedup.Quality
import com.prism.music.data.model.Song
import desktop.data.DesktopDatabase
import desktop.offline.DownloadState
import desktop.offline.DesktopDownloads
import desktop.offline.LocalLibrary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File

/** The file, duration, size and sound quality of one version, for the dedup manager and its sheet. */
data class DedupFileInfo(
    /** The stable key the dedup cache and exclusions use (local song id, or `download:<id>`). */
    val key: String,
    val path: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val quality: Quality,
    /** "FLAC", "MP3", "AAC", "OPUS", …; blank when unknown. */
    val format: String = "",
)

/**
 * What the dedup manager reads from this computer: local files, finished downloads, known songs (likes, playlists,
 * queue, picks) and their quality. Kept behind an interface so the manager, scanner and UI can be tested with fakes
 * and so Main wires the real sources explicitly.
 */
interface DedupSources {
    /** Local library files and finished downloads, with path + size + mtime for change detection. */
    fun files(): List<DedupScanner.FileRef>

    /** Reads any cached data the sources keep (for example liked songs from the database). Called on refresh. */
    suspend fun prepare() {}

    /** Songs known without a database round trip: local files, downloads, queue, likes cache and playlists. */
    fun knownSongs(): List<Song>

    /** Songs by id, adding database rows (songs table, likes and playlists stored there) to the known ones. */
    suspend fun songsById(ids: List<String>): List<Song>

    /** SongVersions picks: the song's id -> the picked version's id. */
    fun picks(): Map<String, String> = emptyMap()

    /** The file behind [id] (local file or finished download), if this version has one. */
    fun fileInfo(id: String): DedupFileInfo? = null

    /** The exclusion/cache key of the file behind [songId], or null if it has no local/downloaded file. */
    fun fileKey(songId: String): String? = files().firstOrNull { it.songId == songId }?.key

    /** Emits when the local file set or finished downloads change; the manager refreshes the "new files" hint. */
    val changes: Flow<Unit>? get() = null

    /** Whether [play] can play a pair (the sheet's Compare button is hidden when false). */
    val canPlay: Boolean get() = false

    /** Plays the two versions for Compare. */
    fun play(songs: List<Song>) {}

    /** The song now playing, when a player is wired; null when no player is wired. */
    val playing: Flow<Song?>? get() = null

    /** Swaps the playing song in place for [song], keeping its place and position; false when no player is wired. */
    fun swapCurrent(song: Song): Boolean = false

    fun close() {}
}

/**
 * The real dedup sources of the desktop app: LocalLibrary tracks/files, DesktopDownloads completed files/songs,
 * database songs and liked songs (DesktopDatabase), Prism's playlists (OwnLibrary/PrismLibrary), the player's queue,
 * SongVersions picks and the player's queue for Compare.
 */
class DesktopDedupSources(
    private val database: DesktopDatabase? = null,
    private val local: LocalLibrary? = null,
    private val downloads: DesktopDownloads? = null,
    private val queueSongs: () -> List<Song> = { emptyList() },
    private val likedSongs: suspend () -> List<Song> = { emptyList() },
    private val playlistSongs: () -> List<Song> = { emptyList() },
    private val pickIds: () -> Map<String, String> = { emptyMap() },
    private val play: ((List<Song>) -> Unit)? = null,
    playing: Flow<Song?>? = null,
    swapCurrent: (Song) -> Boolean = { false },
) : DedupSources {
    @Volatile private var likedCache: List<Song> = emptyList()
    private val playingFlow: Flow<Song?>? = playing
    private val swapCurrentFn: (Song) -> Boolean = swapCurrent

    override suspend fun prepare() {
        likedCache = runCatching { likedSongs() }.getOrDefault(emptyList())
    }

    override fun files(): List<DedupScanner.FileRef> {
        val out = ArrayList<DedupScanner.FileRef>()
        local?.tracks?.value.orEmpty().forEach { track ->
            val file = File(track.path)
            val exists = file.isFile
            out += DedupScanner.FileRef(
                key = track.id,
                songId = track.song.id,
                uri = track.path,
                sizeBytes = if (exists) file.length() else track.size,
                modifiedMs = if (exists) file.lastModified() else track.modified,
                durationMs = if (track.durationMs > 0) track.durationMs else track.song.durationSec * 1000L,
            )
        }
        downloads?.downloads?.value.orEmpty().forEach { (id, info) ->
            if (info.state != DownloadState.DONE) return@forEach
            val file = downloads?.fileOf(id)
            out += DedupScanner.FileRef(
                key = DOWNLOAD_PREFIX + id,
                songId = id,
                uri = file?.absolutePath.orEmpty(),
                sizeBytes = file?.length() ?: info.bytes,
                modifiedMs = file?.lastModified() ?: info.addedAt,
                durationMs = info.song.durationSec * 1000L,
            )
        }
        return out
    }

    override fun knownSongs(): List<Song> {
        val byId = LinkedHashMap<String, Song>()
        local?.tracks?.value.orEmpty().forEach { byId[it.song.id] = it.song }
        downloads?.downloads?.value.orEmpty().values.forEach { if (it.state == DownloadState.DONE) byId[it.song.id] = it.song }
        queueSongs().forEach { byId[it.id] = it }
        likedCache.forEach { byId[it.id] = it }
        playlistSongs().forEach { byId[it.id] = it }
        return byId.values.toList()
    }

    override suspend fun songsById(ids: List<String>): List<Song> {
        if (ids.isEmpty()) return emptyList()
        val found = LinkedHashMap<String, Song>()
        for (song in knownSongs()) if (song.id in ids) found[song.id] = song
        val missing = ids.filter { it !in found }
        val db = database
        if (missing.isNotEmpty() && db != null) {
            val rows = runCatching {
                db.read { r ->
                    missing.chunked(500).flatMap { chunk -> r.songs().getAll(chunk) }
                }
            }.getOrDefault(emptyList())
            rows.forEach { entity ->
                val song = runCatching { entity.toSong() }.getOrNull()
                if (song != null) found[song.id] = song
            }
        }
        // Downloads and local files are the authority for their own ids.
        return ids.mapNotNull { found[it] }
    }

    override fun picks(): Map<String, String> = runCatching { pickIds() }.getOrDefault(emptyMap())

    override fun fileInfo(id: String): DedupFileInfo? {
        val track = local?.tracks?.value?.firstOrNull { it.id == id }
        if (track != null) {
            val file = File(track.path)
            val format = formatOfTrack(track.mime, track.lossless)
            return DedupFileInfo(
                key = track.id,
                path = track.path,
                sizeBytes = if (file.isFile) file.length() else track.size,
                durationMs = if (track.durationMs > 0) track.durationMs else track.song.durationSec * 1000L,
                quality = qualityOfTrack(track.mime, track.kbps, track.sampleRate, track.bits, track.lossless),
                format = format,
            )
        }
        val info = downloads?.downloads?.value?.get(id)?.takeIf { it.state == DownloadState.DONE } ?: return null
        val file = downloads?.fileOf(id)
        val format = file?.extension?.lowercase()?.let(::formatOfExtension).orEmpty()
        return DedupFileInfo(
            key = DOWNLOAD_PREFIX + id,
            path = file?.absolutePath.orEmpty(),
            sizeBytes = file?.length() ?: info.bytes,
            durationMs = info.song.durationSec * 1000L,
            quality = Quality.of(format, 0, 0, 0),
            format = format,
        )
    }

    override fun fileKey(songId: String): String? {
        if (local?.tracks?.value?.any { it.id == songId } == true) return songId
        val info = downloads?.downloads?.value?.get(songId)
        if (info?.state == DownloadState.DONE) return DOWNLOAD_PREFIX + songId
        return null
    }

    override val changes: Flow<Unit>? = run {
        val localFlow = local?.tracks?.map { tracks ->
            tracks.sortedBy { it.id }.joinToString("|") { "${it.id}:${it.size}:${it.modified}" }
        }?.distinctUntilChanged()
        val downloadsFlow = downloads?.downloads?.map { map ->
            map.values.filter { it.state == DownloadState.DONE }.sortedBy { it.song.id }
                .joinToString("|") { "${it.song.id}:${it.bytes}:${it.addedAt}" }
        }?.distinctUntilChanged()
        when {
            localFlow != null && downloadsFlow != null -> combine(localFlow, downloadsFlow) { _, _ -> Unit }.distinctUntilChanged()
            localFlow != null -> localFlow.map { Unit }
            downloadsFlow != null -> downloadsFlow.map { Unit }
            else -> null
        }
    }

    override val canPlay: Boolean get() = play != null

    override fun play(songs: List<Song>) {
        play?.invoke(songs)
    }

    override val playing: Flow<Song?>? get() = playingFlow

    override fun swapCurrent(song: Song): Boolean = swapCurrentFn(song)

    override fun close() {
        // LocalLibrary, DesktopDownloads and DesktopDatabase are owned by Offline/Main, not by the dedup sources.
    }

    companion object {
        const val DOWNLOAD_PREFIX = "download:"

        fun formatOfExtension(ext: String): String = when (ext.lowercase()) {
            "flac" -> "FLAC"
            "alac" -> "ALAC"
            "wav" -> "WAV"
            "aiff", "aif" -> "AIFF"
            "mp3" -> "MP3"
            "m4a", "mp4", "aac" -> "AAC"
            "opus", "webm" -> "OPUS"
            "ogg", "oga", "vorbis" -> "OGG"
            else -> ""
        }

        fun formatOfTrack(mime: String, lossless: Boolean): String = when {
            lossless || mime.contains("flac", true) && !mime.contains("opus", true) -> when {
                mime.contains("alac", true) -> "ALAC"
                mime.contains("wav", true) -> "WAV"
                mime.contains("aif", true) -> "AIFF"
                else -> "FLAC"
            }
            mime.contains("mpeg", true) -> "MP3"
            mime.contains("mp4", true) -> "AAC"
            mime.contains("opus", true) -> "OPUS"
            mime.contains("ogg", true) || mime.contains("vorbis", true) -> "OGG"
            mime.contains("wav", true) -> "WAV"
            else -> ""
        }

        fun qualityOfTrack(mime: String, kbps: Int, sampleRate: Int, bits: Int, lossless: Boolean): Quality =
            Quality.of(formatOfTrack(mime, lossless), kbps, sampleRate, bits)
    }
}
