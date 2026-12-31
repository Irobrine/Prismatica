package desktop.offline

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import desktop.player.RangeServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Wave 5 offline core: video-song stand-ins, download video's song, sound-from fallback, saved while playing. */
class DesktopOfflineCoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: RangeServer
    private lateinit var bytes: ByteArray
    private val opened = ArrayList<AutoCloseable>()

    private fun song(id: String, title: String = "Made-up $id", video: Boolean = false) =
        Song(id, title, listOf(ArtistRef("Nobody Real", null)), durationSec = 120, isVideo = video)

    @Before fun setUp() {
        bytes = Random(5).nextBytes(120_000)
        server = RangeServer(mapOf("a" to tmp.newFile("a.webm").apply { writeBytes(bytes) }))
    }

    @After fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        server.close()
        scope.cancel()
    }

    private fun source() = SongSource { _, _ -> RemoteAudio(server.url("a", 1), bytes.size.toLong(), "audio/webm", 251, 160) }

    private fun downloads(
        data: File,
        settings: () -> AppSettings? = { null },
        songForVideo: (suspend (Song) -> Song?)? = null,
        videoSoundFor: (suspend (Song, Throwable) -> String?)? = null,
    ): DesktopDownloads = DesktopDownloads(
        data,
        FileFetcher(OkHttpClient(), source(), retryPausesMs = listOf(10), refreshPauseMs = 0),
        scope,
        settings = settings,
        songForVideo = songForVideo,
        videoSoundFor = videoSoundFor,
    ).also { opened += it }

    private fun waitUntil(ms: Long = 8_000, what: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("condition not met in ${ms}ms", what())
    }

    @Test fun aMusicVideoWithVideosSwappedDownloadsAsItsSongAndRemembersTheStandIn() {
        val settings = AppSettings(radioSongsOnly = true, songsEverywhere = true)
        val video = song("vid1", "Made-up video", video = true)
        val audio = song("aud1", "Made-up song")
        val d = downloads(tmp.newFolder("standin"), { settings }, songForVideo = { if (it.id == video.id) audio else null })
        d.download(video)
        // Wait for the published list too: index updates a moment before publish().
        waitUntil { d.index[audio.id]?.state == DownloadState.DONE && d.rowOf(video.id)?.state == DownloadState.DONE }
        assertEquals(audio.id, d.keptAs(video.id))
        assertEquals(mapOf(video.id to audio.id), d.standIns.value)
        assertEquals(audio.id, d.rowOf(video.id)?.song?.id)
        assertEquals(DownloadState.DONE, d.rowOf(video.id)?.state)
        assertNotNull(d.fileOf(audio.id))
        assertTrue("stand-ins are kept in prefs", File(File(tmp.root, "standin/prefs"), "download_standins.json").isFile)
        // A list row of the video counts as downloaded (PlaylistDownloads' stand-in rule).
        assertTrue(com.prism.music.download.PlaylistDownloads.allDownloaded(listOf(video), emptySet(), d.standIns.value) { d.rowOf(it)?.state == DownloadState.DONE })
    }

    @Test fun withoutASongResolverAVideoStillDownloadsAsItself() {
        val settings = AppSettings(radioSongsOnly = true, songsEverywhere = true)
        val video = song("vid2", "Made-up video", video = true)
        val d = downloads(tmp.newFolder("no-resolver"), { settings })
        d.download(video)
        waitUntil { d.index[video.id]?.state == DownloadState.DONE }
        assertTrue(d.standIns.value.isEmpty())
        assertNotNull(d.fileOf(video.id))
    }

    @Test fun alsoGetTheVideosSongAndRemovedByYouStaysAwayUntilDownloadedAgain() {
        val settings = AppSettings(
            radioSongsOnly = true, songsEverywhere = false,
            behavior = com.prism.music.data.prefs.BehaviorPrefs(downloadVideoSongs = true),
        )
        val video = song("vid3", "Made-up video", video = true)
        val song = song("song3", "Made-up song")
        val d = downloads(tmp.newFolder("also"), { settings }, songForVideo = { if (it.id == video.id) song else null })
        d.download(video)
        waitUntil { d.index[song.id]?.state == DownloadState.DONE }
        assertEquals(DownloadState.DONE, d.index[video.id]?.state)
        // Removing the song records "removed by you" and blocks the automatic re-download.
        d.remove(song.id)
        assertTrue(d.removedByYou(song.id))
        d.alsoDownloadSong(video, song, requested = true)
        waitUntil { d.awaitIdle() }
        assertNull(d.stateOf(song.id))
        // Downloading it by hand forgives it.
        d.download(song)
        waitUntil { d.index[song.id]?.state == DownloadState.DONE }
        assertFalse(d.removedByYou(song.id))
    }

    @Test fun aRefusedSongDownloadFallsBackToItsVideosSoundOnceAndPersistsSoundFrom() {
        val song = song("refused1")
        val finder = AtomicInteger()
        val data = tmp.newFolder("fallback-data")
        val sound = SoundFrom.forDataDir(data)
        val custom = SongSource { s, _ ->
            if (s.id == song.id) throw FetchRefusedException(403)
            RemoteAudio(server.url("a", 1), bytes.size.toLong(), "audio/webm", 251, 160)
        }
        val d = DesktopDownloads(
            data,
            FileFetcher(OkHttpClient(), custom, retryPausesMs = listOf(10), refreshPauseMs = 0),
            scope,
            videoSoundFor = { _, _ -> finder.incrementAndGet(); "vidFallback" },
            soundFromStore = sound,
        ).also { opened += it }
        d.download(song)
        waitUntil { d.index[song.id]?.state == DownloadState.DONE }
        assertEquals(1, finder.get())
        assertEquals("vidFallback", d.index[song.id]?.soundFrom)
        assertEquals("vidFallback", d.soundFrom.downloadSoundOf(song.id))
        assertTrue("persisted in prefs", File(File(data, "prefs"), "download_sound_from.json").isFile)
        // Retrying/removing invalidates the video sound too and forgets it.
        d.remove(song.id)
        assertNull(d.soundFrom.downloadSoundOf(song.id))
        assertNull(d.index[song.id])
    }

    @Test fun fallbackIsTriedOnlyOnceAndNeverForVideosFilesLiveEpisodesOrFeeds() {
        val song = song("refused2")
        val finder = AtomicInteger()
        val d = downloads(tmp.newFolder("once"), videoSoundFor = { _, _ -> finder.incrementAndGet(); "vidAlwaysBad" })
        // The source refuses every id (including the fallback video).
        val failing = DesktopDownloads(
            tmp.newFolder("once-fail"),
            FileFetcher(OkHttpClient(), SongSource { _, _ -> throw FetchRefusedException(403) }, retryPausesMs = listOf(10), refreshPauseMs = 0),
            scope,
            videoSoundFor = { _, _ -> finder.incrementAndGet(); "vidAlwaysBad" },
        ).also { opened += it }
        failing.download(song)
        waitUntil { failing.index[song.id]?.state == DownloadState.FAILED }
        assertEquals(1, finder.get())
        assertEquals("vidAlwaysBad", failing.index[song.id]?.soundFrom)
        // Never for video, file, live, episode or feed.
        val err = FetchRefusedException(403)
        assertFalse(DownloadFallback.mayTry(song.copy(isVideo = true), err, false))
        assertFalse(DownloadFallback.mayTry(song.copy(id = Song.LOCAL_PREFIX + "f"), err, false))
        assertFalse(DownloadFallback.mayTry(song.copy(isLive = true), err, false))
        assertFalse(DownloadFallback.mayTry(song.copy(isEpisode = true), err, false))
        assertFalse(DownloadFallback.mayTry(song.copy(id = Song.RSS_PREFIX + "r"), err, false))
        assertTrue(DownloadFallback.mayTry(song, err, false))
        assertFalse("already fallen back", DownloadFallback.mayTry(song, err, true))
        assertTrue(DownloadFallback.sameLength(200, 208))
        assertFalse(DownloadFallback.sameLength(200, 209))
        assertFalse(DownloadFallback.sameLength(200, 0))
        // d untouched no-op
        assertTrue(d.downloads.value.isEmpty())
    }

    @Test fun aPlayedStreamedSongIsSavedWholeAndListedExcludingDownloadsAndDislikes() {
        val d = downloads(tmp.newFolder("saved"))
        val played = song("played1")
        val downloaded = song("downloaded1")
        val disliked = song("disliked1")
        d.cachePlayed(played)
        d.cachePlayed(disliked)
        d.download(downloaded)
        waitUntil { d.cached.value.containsAll(setOf(played.id, disliked.id)) && d.isDownloaded(downloaded.id) }
        assertEquals(listOf(played.id), SavedWhilePlaying.list(d, notForMe = setOf(disliked.id)).map { it.id })
        assertTrue(played.id in SavedWhilePlaying.songIds(d.cached.value, emptyMap()))
        assertTrue(SavedWhilePlaying.shown(linkedSetOf(played.id, downloaded.id), d::isDownloaded, emptySet()).contains(played.id))
        assertFalse(SavedWhilePlaying.shown(linkedSetOf(played.id, downloaded.id), d::isDownloaded, emptySet()).contains(downloaded.id))
        SavedWhilePlaying.remove(d, played.id)
        waitUntil { played.id !in d.cached.value }
        assertFalse(d.hasFile(played.id))
        assertNotNull(d.fileOf(downloaded.id))
    }

    @Test fun soundFromKeepsDownloadAndPlaybackLinksSeparately() {
        val data = tmp.newFolder("soundfrom")
        val store = SoundFrom.forDataDir(data)
        store.setDownloadSound("a", "vidA")
        assertEquals("vidA", store.downloadSoundOf("a"))
        assertEquals("vidA", store.linkIdFor("a"))
        store.setPlayback("b", "vidB")
        assertEquals("vidB", store.linkIdFor("b"))
        assertEquals(mapOf("b" to "vidB"), store.playbackMap())
        assertEquals("c", store.linkIdFor("c"))
        store.remove("b")
        assertEquals("b", store.linkIdFor("b"))
        store.clearDownloads()
        assertEquals("a", store.linkIdFor("a"))
    }
}
