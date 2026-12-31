package desktop.ui.offline

import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import desktop.offline.DesktopDownloads
import desktop.offline.DesktopNetwork
import desktop.offline.DownloadEntry
import desktop.offline.DownloadIndex
import desktop.offline.DownloadState
import desktop.offline.FileFetcher
import desktop.offline.KeptKind
import desktop.offline.LosslessSync
import desktop.offline.Offline
import desktop.offline.OfflineCovers
import desktop.offline.SongSource
import desktop.offline.VideoDownloads
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.File

/** Shared fixtures for the Wave 5 offline UI tests. */
internal object OfflineWave5Kit {
    fun song(
        id: String,
        title: String = "Made-up $id",
        album: String? = null,
        albumId: String? = null,
        artist: String = "Nobody Real",
        isVideo: Boolean = false,
        durationSec: Int = 120,
        explicit: Boolean = false,
    ) = Song(
        id = id,
        title = title,
        artists = listOf(ArtistRef(artist, null)),
        album = album?.let { AlbumRef(it, albumId) },
        durationSec = durationSec,
        isVideo = isVideo,
        explicit = explicit,
    )

    fun downloadsAt(
        data: File,
        scope: CoroutineScope,
        known: (String) -> Song? = { null },
        settings: () -> AppSettings? = { null },
        songForVideo: (suspend (Song) -> Song?)? = null,
    ): DesktopDownloads = DesktopDownloads(
        data,
        FileFetcher(OkHttpClient(), SongSource { _, _ -> error("no network in this test") }, retryPausesMs = listOf(10)),
        scope,
        known = known,
        settings = settings,
        songForVideo = songForVideo,
    )

    /**
     * Seeds one entry in downloads.json. DONE and CACHE entries get a real file in data/downloads (so recovery keeps
     * them); QUEUED/DOWNLOADING/FAILED have none.
     */
    fun seedDownload(
        data: File,
        song: Song,
        bytes: Int = 100,
        state: DownloadState = DownloadState.DONE,
        kind: KeptKind = KeptKind.DOWNLOAD,
        smart: Boolean = false,
        addedAt: Long = 0L,
        soundFrom: String? = null,
    ): File? {
        val folder = File(data, "downloads").apply { mkdirs() }
        val file = if (state == DownloadState.DONE) File(folder, "${song.id}.webm").apply { writeBytes(ByteArray(bytes) { 1 }) } else null
        DownloadIndex(File(data, "downloads.json")).put(
            DownloadEntry(
                id = song.id, song = song, state = state, kind = kind,
                file = file?.path, length = bytes.toLong(), bytes = if (state == DownloadState.DONE) bytes.toLong() else 0L,
                addedAt = addedAt, smart = smart, soundFrom = soundFrom,
            ),
        )
        return file
    }

    /** Writes prefs/download_standins.json (video id -> song id), as Downloads keeps it. */
    fun writeStandIns(data: File, standIns: Map<String, String>) {
        val dir = File(data, "prefs").apply { mkdirs() }
        val json = Json.encodeToString(MapSerializer(String.serializer(), String.serializer()), standIns)
        File(dir, "download_standins.json").writeText(json)
    }

    /** Writes a DONE VideoDownloads entry (video/downloads.json) around a real picture file in the owned folder. */
    fun seedVideo(data: File, song: Song, bytes: Int = 4096, videoId: String = song.id): File {
        val offlineDir = File(data, "video/offline").apply { mkdirs() }
        val pic = File(offlineDir, "${song.id}.${videoId}.video.mp4").apply { writeBytes(ByteArray(bytes) { 2 }) }
        val entry = buildJsonObject {
            put("songId", song.id)
            put("song", Json.encodeToJsonElement(Song.serializer(), song))
            put("videoId", videoId)
            put("state", "DONE")
            put("pictureFile", pic.path)
            put("pictureMime", "video/mp4")
            put("audioNeeded", false)
            put("bytes", bytes.toLong())
            put("addedAt", 1L)
        }
        val root = File(data, "video").apply { mkdirs() }
        File(root, "downloads.json").writeText(Json.encodeToString(JsonArray.serializer(), buildJsonArray { add(entry) }))
        return pic
    }

    fun offlineAt(
        data: File,
        scope: CoroutineScope,
        downloads: DesktopDownloads,
        settings: AppSettings? = null,
        videoDownloads: VideoDownloads? = null,
        losslessSync: LosslessSync? = null,
    ): Offline {
        val network = DesktopNetwork(scope, probe = { false }, initialOffline = true)
        val covers = OfflineCovers(File(data, "covers"), OkHttpClient())
        if (losslessSync != null) losslessSync.attachDownloads(downloads)
        downloads.videoDownloads = videoDownloads
        return Offline(
            downloads, network, covers,
            scope = scope,
            dataDir = data,
            settings = { settings },
            videoDownloads = videoDownloads,
            losslessSync = losslessSync,
        )
    }

    fun page(id: String, title: String, songs: List<Song>, album: Boolean = false) = CollectionPage(
        id = id,
        kind = if (album) CollectionKind.ALBUM else CollectionKind.PLAYLIST,
        title = title,
        subtitle = "Made-up",
        thumbnail = null,
        songs = songs,
    )
}
