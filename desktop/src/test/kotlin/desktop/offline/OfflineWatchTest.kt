package desktop.offline

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.BehaviorPrefs
import desktop.player.PlayerController
import desktop.player.PlayerState
import desktop.player.RangeServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

/**
 * Wave 2 offline: "Download songs when you play them" and "Download songs ahead" follow the player (B22/B23), and
 * OfflineCovers.prune drops covers nothing uses anymore.
 */
class OfflineWatchTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: RangeServer
    private lateinit var bytes: ByteArray
    private var offline: Offline? = null

    private fun song(id: String) = Song(id, "Made-up $id", listOf(ArtistRef("Nobody Real", null)), durationSec = 120)

    @Before fun setUp() {
        bytes = Random(11).nextBytes(120_000)
        server = RangeServer(mapOf("a" to tmp.newFile("watch.webm").apply { writeBytes(bytes) }))
    }

    @After fun tearDown() {
        offline?.close()
        server.close()
        scope.cancel()
    }

    private class FakePlayer(initial: PlayerState) : PlayerController {
        override val state: StateFlow<PlayerState> = MutableStateFlow(initial)
        override fun playQueue(songs: List<Song>, startIndex: Int, startMs: Long) {}
        override fun playNext(songs: List<Song>) {}
        override fun addToQueue(songs: List<Song>) {}
        override fun removeAt(index: Int) {}
        override fun move(from: Int, to: Int) {}
        override fun skipTo(index: Int) {}
        override fun play() {}
        override fun pause() {}
        override fun next() {}
        override fun previous() {}
        override fun seekTo(ms: Long) {}
        override fun setVolume(volume: Float) {}
        override fun setShuffle(on: Boolean) {}
        override fun setRepeat(mode: desktop.player.RepeatMode) {}
        override fun positionNow(): Long = 0L
    }

    private fun offlineFor(settings: AppSettings, data: File): Offline {
        val source = SongSource { _, _ -> RemoteAudio(server.url("a", 1), bytes.size.toLong(), "audio/webm", 251, 160) }
        val downloads = DesktopDownloads(data, FileFetcher(OkHttpClient(), source, retryPausesMs = listOf(10)), scope)
        val network = DesktopNetwork(scope, probe = { false }, initialOffline = true)
        return Offline(downloads, network, OfflineCovers(File(data, "covers"), OkHttpClient()), scope = scope, dataDir = data, settings = { settings })
            .also { offline = it }
    }

    private fun waitUntil(timeoutMs: Long = 8_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("condition not met in ${timeoutMs}ms", cond())
    }

    @Test fun playingASongDownloadsItWhenDownloadOnStreamIsOn() {
        val settings = AppSettings(behavior = BehaviorPrefs(downloadOnStream = true, downloadQueueAhead = 0))
        val off = offlineFor(settings, tmp.newFolder("stream"))
        val q0 = song("q0"); val q1 = song("q1")
        val player = FakePlayer(PlayerState(queue = listOf(q0, q1), index = 0, playing = true, playKey = 1))
        off.watch(player, scope)
        waitUntil(5_000) { q0.id in off.downloads.downloads.value }
        assertTrue(off.downloads.awaitIdle())
        assertEquals(DownloadState.DONE, off.downloads.stateOf(q0.id))
        assertFalse("with songs ahead off, only the playing song downloads", q1.id in off.downloads.downloads.value)
    }

    @Test fun theNextSongsDownloadWhenDownloadSongsAheadIsSet() {
        val settings = AppSettings(behavior = BehaviorPrefs(downloadOnStream = false, downloadQueueAhead = 2))
        val off = offlineFor(settings, tmp.newFolder("ahead"))
        val q = (0..3).map { song("q$it") }
        val player = FakePlayer(PlayerState(queue = q, index = 0, playing = true, playKey = 1))
        off.watch(player, scope)
        waitUntil(6_000) { "q1" in off.downloads.downloads.value && "q2" in off.downloads.downloads.value }
        assertTrue(off.downloads.awaitIdle())
        assertEquals(setOf("q1", "q2"), off.downloads.downloads.value.keys)
        assertFalse("only the next two are downloaded", "q3" in off.downloads.downloads.value)
    }

    @Test fun pruningCoversKeepsOnlyTheOnesStillUsed() {
        val dir = tmp.newFolder("covers-prune")
        val keep1 = "https://example.invalid/keep1.jpg"
        val keep2 = "https://example.invalid/keep2.jpg"
        val gone = "https://example.invalid/gone.jpg"
        val f1 = File(dir, OfflineCovers.nameOf(keep1)).apply { writeBytes(ByteArray(4)) }
        val f2 = File(dir, OfflineCovers.nameOf(keep2)).apply { writeBytes(ByteArray(4)) }
        val fg = File(dir, OfflineCovers.nameOf(gone)).apply { writeBytes(ByteArray(4)) }
        val other = File(dir, "notes.txt").apply { writeText("leave me") }
        OfflineCovers(dir, OkHttpClient()).prune(listOf(keep1, null, "file:/tmp/own.jpg", keep2))
        assertTrue(f1.isFile); assertTrue(f2.isFile)
        assertFalse("unused cover deleted", fg.exists())
        assertTrue("other files left alone", other.isFile)
    }
}
