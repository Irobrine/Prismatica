package desktop.offline

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.stream.ResolvedStream
import desktop.player.RangeServer
import desktop.video.MusicVideos
import desktop.video.VideoSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.random.Random

/** Wave 5 offline videos: picture + audio parts, atomic parts, recovery, owned-folder deletion, MusicVideos playback. */
class VideoDownloadsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: RangeServer
    private lateinit var bytes: ByteArray
    private val opened = ArrayList<AutoCloseable>()

    @Before fun setUp() {
        com.prism.music.data.OfflineMode.active = false
        bytes = Random(9).nextBytes(90_000)
        val f = tmp.newFile("served.bin").apply { writeBytes(bytes) }
        server = RangeServer(mapOf("pic" to f, "aud" to f))
    }

    @After fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        server.close()
        scope.cancel()
    }

    private fun resolved(videoId: String) = ResolvedStream(
        videoId = videoId,
        audioUrl = server.url("aud", 1),
        itag = 251,
        mimeType = "audio/webm",
        codec = "opus",
        bitrate = 160,
        sampleRate = 48_000,
        channels = 2,
        contentLength = bytes.size.toLong(),
        client = "test",
        expiresAtMs = 0,
        videoUrl = server.url("pic", 1),
        videoHeight = 720,
        videoCodec = "avc1.4d401f",
    )

    private fun videoStore(
        data: File,
        resolve: (String) -> ResolvedStream = ::resolved,
        invalidate: ((String, Boolean, Boolean) -> Unit)? = null,
        audioSupplied: (String) -> Boolean = { false },
        videoOf: (suspend (Song) -> String?)? = null,
    ): VideoDownloads = VideoDownloads(
        data, OkHttpClient(), { null }, scope,
        videoOf = videoOf, audioSupplied = audioSupplied,
        resolveVideo = resolve, invalidateVideo = invalidate,
    ).also { opened += it }

    private fun song(id: String, video: Boolean = false) =
        Song(id, "Made-up $id", listOf(ArtistRef("Nobody Real", null)), durationSec = 120, isVideo = video)

    private fun waitUntil(ms: Long = 8_000, what: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("condition not met in ${ms}ms", what())
    }

    @Test fun aVideoSavesItsPictureAndOwnSoundUnderTheOwnedFolder() {
        val data = tmp.newFolder("video-data")
        val vd = videoStore(data)
        val s = song("vidA", video = true)
        vd.downloadVideo(s)
        waitUntil { vd.stateOf(s.id) == DownloadState.DONE }
        assertEquals("vidA", vd.downloadedVideoId(s.id))
        assertTrue(vd.videoSaved("vidA"))
        assertNotNull(vd.videoFile("vidA"))
        assertNotNull(vd.audioFileForSong(s.id))
        assertEquals(2 * bytes.size.toLong(), vd.totalBytes)
        assertEquals(1, vd.completedCount)
        val dir = File(data, "video/offline")
        assertEquals(2, dir.listFiles()!!.count { it.isFile })
        assertTrue("no parts left", dir.listFiles()!!.none { it.name.endsWith(FileFetcher.PART_SUFFIX) })
        assertTrue(File(data, "video/downloads.json").isFile)
        // A second open reads the list and finds the saved video (no network).
        val again = videoStore(data)
        assertEquals("vidA", again.downloadedVideoId(s.id))
        assertTrue(again.videoSaved("vidA"))
        assertEquals(1, again.completedCount)
    }

    @Test fun aVideoOfTheSameIdNeedsNoAudioWhenTheSongIsAlreadyHere() {
        val data = tmp.newFolder("video-no-audio")
        val vd = videoStore(data, audioSupplied = { true })
        val s = song("vidB", video = true)
        vd.downloadVideo(s)
        waitUntil { vd.stateOf(s.id) == DownloadState.DONE }
        assertNotNull(vd.videoFile(s.id))
        assertNull(vd.audioFileForSong(s.id))
        assertEquals(bytes.size.toLong(), vd.totalBytes)
    }

    @Test fun aSongsVideoIsFoundByTheInjectedFinderAndRemovalStaysInsideTheOwnedFolder() {
        val data = tmp.newFolder("video-remove")
        val vd = videoStore(data, videoOf = { song -> if (song.id == "songC") "mvC" else null })
        val outside = File(data, "outside.txt").apply { writeText("keep me") }
        val s = song("songC")
        vd.downloadVideo(s)
        waitUntil { vd.stateOf(s.id) == DownloadState.DONE }
        assertEquals("mvC", vd.downloadedVideoId(s.id))
        assertEquals("mvC", vd.videos.value[s.id]?.videoId)
        assertTrue(vd.videoSaved("mvC"))
        vd.removeVideo(s.id)
        assertNull(vd.downloadedVideoId(s.id))
        assertFalse(vd.videoSaved("mvC"))
        assertEquals(0, vd.totalBytes)
        assertTrue("files outside the owned folder are never touched", outside.isFile)
        assertEquals(0, File(data, "video/offline").listFiles()!!.size)

        // clearAll removes saved videos and leaves unrelated files alone.
        vd.downloadVideo(s)
        waitUntil { vd.stateOf(s.id) == DownloadState.DONE }
        vd.clearAll()
        assertEquals(0, vd.completedCount)
        assertEquals(0, File(data, "video/offline").listFiles()!!.size)
        assertTrue(outside.isFile)
    }

    @Test fun recoveryCleansStalePartsAndFailureIsRecorded() {
        val data = tmp.newFolder("video-recover")
        val vd = videoStore(data)
        val s = song("vidD", video = true)
        vd.downloadVideo(s)
        waitUntil { vd.stateOf(s.id) == DownloadState.DONE }
        val stale = File(data, "video/offline/stale.prism.part").apply { writeBytes(ByteArray(20)) }
        val again = videoStore(data)
        assertFalse("stray part cleaned up", stale.exists())
        assertEquals("vidD", again.downloadedVideoId(s.id))

        val badData = tmp.newFolder("video-fail")
        val bad = videoStore(badData, resolve = { throw IOException("no network") })
        val other = song("vidE", video = true)
        bad.downloadVideo(other)
        waitUntil { bad.stateOf(other.id) == DownloadState.FAILED }
        assertNotNull(bad.failureOf(other.id))
        assertFalse(bad.videoSaved("vidE"))
    }

    @Test fun thePlayerReadsTheSavedVideoOfflineThroughMusicVideos() = runBlocking {
        val data = tmp.newFolder("video-play")
        val vd = videoStore(data, videoOf = { if (it.id == "songPlay") "mvPlay" else null })
        val s = song("songPlay")
        vd.downloadVideo(s)
        waitUntil { vd.stateOf(s.id) == DownloadState.DONE }
        val mv = MusicVideos(null, { null }, OkHttpClient(), OkHttpClient(), File(data, "video"), scope, { AppSettings() })
        mv.offline = vd
        assertEquals("mvPlay", mv.videoOf(s))
        val src = mv.source("mvPlay")
        assertTrue(src is VideoSource.Link)
        val file = File((src as VideoSource.Link).url)
        assertTrue(file.isFile)
        assertTrue(file.path.startsWith(File(data, "video/offline").path))
        // A video downloaded for a song is not found by videoOf when it was never saved.
        assertNull(mv.videoOf(song("neverSaved")))
    }
}
