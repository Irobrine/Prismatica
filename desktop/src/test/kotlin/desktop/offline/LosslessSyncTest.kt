package desktop.offline

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** Wave 5 lossless sync: local files become downloadable songs, hiding never deletes them, and failed lookups stop. */
class LosslessSyncTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opened = ArrayList<AutoCloseable>()

    @After fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    private fun track(data: File, name: String = "tune.flac", title: String = "Made-up Tune", artist: String = "Nobody Real", mime: String = "audio/flac"): LocalTrack {
        val f = File(data, name).apply { parentFile?.mkdirs(); writeBytes(ByteArray(64)) }
        return LocalTrack(
            path = f.path, size = f.length(), modified = 1_700_000_000L, title = title, artist = artist,
            durationMs = 4_000, mime = mime, lossless = !mime.contains("mpeg") && !mime.contains("mp3"), sampleRate = 44_100, kbps = 320,
        )
    }

    private fun downloads(data: File): DesktopDownloads =
        DesktopDownloads(data, FileFetcher(OkHttpClient(), SongSource { _, _ -> error("no network in this test") }), scope).also { opened += it }

    private fun waitUntil(ms: Long = 4_000, what: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue("condition not met", what())
    }

    @Test fun matchedLosslessFilesShowInDownloadsAndHidingNeverDeletesThem() = runBlocking {
        val data = tmp.newFolder("lossless-data")
        val t = track(data)
        val local = LocalLibrary(data, scope).also { opened += it }
        val dl = downloads(data)
        val settings = AppSettings(lossless = true, losslessLocal = true)
        val sync = LosslessSync(
            data, local, { settings }, scope,
            downloads = dl, tracksOf = { listOf(t) },
        ).also { opened += it }
        sync.lookUpFor = { LocalTrack -> Song("ytSync1", LocalTrack.title, listOf(ArtistRef("Nobody Real", null)), durationSec = 4) }
        sync.sync()
        assertEquals(setOf("ytSync1"), sync.songs.value.keys)
        assertTrue(dl.downloads.value["ytSync1"]!!.lossless)
        assertEquals(t.path, dl.downloads.value["ytSync1"]!!.ownFile)
        assertTrue(dl.isDownloaded("ytSync1"))
        assertEquals(File(t.path), dl.fileOf("ytSync1"))

        // Removing from Downloads only hides it; the file stays.
        dl.remove("ytSync1")
        assertFalse("ytSync1" in sync.songs.value)
        assertNull(dl.downloads.value["ytSync1"])
        assertNull(dl.fileOf("ytSync1"))
        assertTrue("the user's file is never deleted", File(t.path).isFile)

        // Downloading it again unhides it (no fetch needed).
        dl.download(Song("ytSync1", "Made-up Tune", listOf(ArtistRef("Nobody Real", null)), durationSec = 4))
        waitUntil { "ytSync1" in sync.songs.value && "ytSync1" in dl.downloads.value }
        assertTrue(File(t.path).isFile)

        // clearManual and clearSmart keep synced local files; Delete all hides them without deleting the file.
        dl.clearManual()
        waitUntil { "ytSync1" in sync.songs.value }
        dl.clearSmart()
        waitUntil { "ytSync1" in sync.songs.value }
        dl.removeAll()
        waitUntil { "ytSync1" !in sync.songs.value && "ytSync1" !in dl.downloads.value }
        assertTrue("still on disk after Delete all", File(t.path).isFile)
        // Unhide is safe to call for a hidden linked song.
        assertTrue(sync.unhide("ytSync1"))
        waitUntil { "ytSync1" in sync.songs.value }
    }

    @Test fun lookupsStopAfterThreeUnansweredFilesAndMissesAreNotRecorded() = runBlocking {
        val data = tmp.newFolder("lossless-busy")
        val local = LocalLibrary(data, scope).also { opened += it }
        val dl = downloads(data)
        val tracks = (1..5).map { track(data, "t$it.flac", title = "Tune $it") }
        val settings = AppSettings(lossless = true, losslessLocal = true)
        val sync = LosslessSync(data, local, { settings }, scope, downloads = dl, tracksOf = { tracks }).also { opened += it }
        val calls = AtomicInteger()
        sync.lookUpFor = { calls.incrementAndGet(); throw IOException("no connection") }
        sync.pauseMs = 0
        sync.sync()
        assertEquals("stops after three unanswered", 3, calls.get())
        val misses = android.content.FilePrefs(File(File(data, "prefs"), "lossless_misses.json"))
        assertTrue("failed lookups are not put off for a week", misses.all.isEmpty())
    }

    @Test fun hidingTheSettingClearsTheListAndYtmAbsenceIsSafe() = runBlocking {
        val data = tmp.newFolder("lossless-off")
        val t = track(data)
        val local = LocalLibrary(data, scope).also { opened += it }
        val dl = downloads(data)
        var settings = AppSettings(lossless = true, losslessLocal = true)
        val sync = LosslessSync(data, local, { settings }, scope, downloads = dl, tracksOf = { listOf(t) }).also { opened += it }
        sync.lookUpFor = { Song("ytSync2", "Made-up Tune", listOf(ArtistRef("Nobody Real", null)), durationSec = 4) }
        sync.sync()
        assertNotNull(sync.songs.value["ytSync2"])
        // Without ytm and without the test lookup, existing links still publish (no network needed).
        sync.lookUpFor = null
        sync.sync(lookUp = true)
        assertNotNull(sync.songs.value["ytSync2"])
        settings = AppSettings(lossless = false, losslessLocal = false)
        sync.sync(lookUp = false)
        assertTrue(sync.songs.value.isEmpty())
        assertTrue("local file untouched", File(t.path).isFile)
        assertFalse(dl.downloads.value.containsKey("ytSync2"))
    }
}
