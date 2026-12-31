package desktop.offline

import com.prism.music.data.canvas.CanvasArtwork
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import desktop.canvas.DesktopCanvasStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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

/** Wave 5 saved animated covers with downloads (DesktopCanvasStore): Prism covers only, atomic, pruned, cleared. */
class DesktopCanvasStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var body = ByteArray(64) { 7 }
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        asked += chain.request().url.toString()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok")
            .body(body.toResponseBody(null)).build()
    }.build()

    @After fun end() = scope.cancel()

    private fun song(id: String) = Song(id, "Made-up $id", durationSec = 180, thumbnail = "https://example.invalid/$id.jpg")

    private fun waitUntil(ms: Long = 5_000, what: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue("condition not met", what())
    }

    @Test fun aDownloadedSongKeepsItsPrismAnimatedCoverOfflineAndClearsOrForgetsIt() {
        val data = tmp.newFolder("canvas-data")
        val s = song("c1")
        val store = DesktopCanvasStore(
            data, http, repo = null, clips = null,
            settings = { AppSettings() }, scope = scope, mayFetch = { true },
            artFor = { song -> CanvasArtwork("https://example.invalid/${song.id}.mp4", title = "Made-up") },
        )
        store.saveWithDownload(s)
        waitUntil { store.hasSaved(s.id) }
        val art = store.savedArtworkFor(s)
        assertNotNull(art)
        assertTrue(File(art!!.url).isFile)
        assertTrue(store.savedBytes > 0)
        assertTrue(asked.any { it.contains("c1.mp4") })
        // Saved covers show as the offline source for the song.
        assertNotNull(store.savedFileFor(s.id))

        // Forgetting a download removes its saved cover file but leaves another song's alone.
        val other = song("c2")
        store.saveWithDownload(other)
        waitUntil { store.hasSaved(other.id) }
        store.forgetDownloads(listOf(s.id))
        assertFalse(store.hasSaved(s.id))
        assertNull(store.savedArtworkFor(s))
        assertTrue(store.hasSaved(other.id))

        // Clearing saved covers removes every saved file.
        store.clearSaved()
        assertFalse(store.hasSaved(other.id))
        assertEquals(0L, store.savedBytes)
        assertTrue(File(data, "canvas/saved").listFiles().orEmpty().isEmpty())
        store.clearRecent()
    }

    @Test fun spotifyCanvasAndHlsAreNeverSavedAndOfflineModeStopsTheFetch() {
        val data = tmp.newFolder("canvas-prism-only")
        val s = song("s1")
        val hls = song("h1")
        val spot = song("sp1")
        val store = DesktopCanvasStore(
            data, http, repo = null, clips = null,
            settings = { AppSettings() }, scope = scope, mayFetch = { true },
            artFor = { song ->
                when (song.id) {
                    s.id -> CanvasArtwork("https://example.invalid/cover.mp4")
                    hls.id -> CanvasArtwork("https://example.invalid/cover.m3u8")
                    spot.id -> CanvasArtwork("https://example.invalid/spotify.mp4", spotify = true)
                    else -> null
                }
            },
        )
        // A clean run for the allowed song below; HLS and Spotify ask the network for nothing.
        store.saveWithDownload(hls)
        store.saveWithDownload(spot)
        Thread.sleep(200)
        assertFalse("HLS playlists are left for the streaming player", store.hasSaved(hls.id))
        assertFalse("Spotify's canvas is never saved", store.hasSaved(spot.id))
        assertTrue(asked.isEmpty())

        com.prism.music.data.OfflineMode.active = true
        try {
            store.saveWithDownload(s)
            Thread.sleep(200)
            assertFalse("offline mode fetches nothing", store.hasSaved(s.id))
        } finally {
            com.prism.music.data.OfflineMode.active = false
        }
        // The setting "animated covers with downloads" off skips the fetch too.
        val off = DesktopCanvasStore(
            data, http, repo = null, clips = null,
            settings = { AppSettings(behavior = AppSettings().behavior.copy(canvas = AppSettings().behavior.canvas.copy(withDownloads = false))) },
            scope = scope, mayFetch = { true },
            artFor = { CanvasArtwork("https://example.invalid/cover.mp4") },
        )
        off.saveWithDownload(s)
        Thread.sleep(200)
        assertFalse(off.hasSaved(s.id))
    }
}
