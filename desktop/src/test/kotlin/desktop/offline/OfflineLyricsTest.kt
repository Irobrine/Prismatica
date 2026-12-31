package desktop.offline

import android.content.Context
import android.content.FilePrefs
import android.content.FilePrefsContext
import com.prism.music.data.OfflineMode
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.lyrics.CachedLyrics
import com.prism.music.data.lyrics.LyricsCache
import com.prism.music.data.lyrics.LyricsRepository
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AccountSettings
import com.prism.music.data.prefs.LyricsSettings
import com.prism.music.data.prefs.LyricsSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * E2/F-15: Offline's missing-lyrics pass uses the same shared `download_lyrics` prefs instance as Scans/LyricsPass (so
 * neither overwrites the other's timestamps), stamps only after a completed non-cancelled attempt, and a cancelled pass
 * leaves no timestamp behind.
 */
class OfflineLyricsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var previousOfflineMode = false

    private val lyricsSettings = object : LyricsSettings {
        override val lyricsSources: List<LyricsSource> = emptyList()
        override val skipCensored = false
        override val preferSynced = false
        override val embeddedLyrics = false
    }

    private val account = object : AccountSettings {
        override val cookie = ""
        override val authUser = 0
        override val visitorData = ""
        override val dataSyncId = ""
        override val contentCountry = ""
        override val isLoggedIn = false
    }

    @Before fun setUp() {
        previousOfflineMode = OfflineMode.active
        OfflineMode.active = false
    }

    @After fun tearDown() {
        OfflineMode.active = previousOfflineMode
        scope.cancel()
    }

    private fun song(id: String) = Song(id, "Made-up $id", listOf(ArtistRef("Nobody Real", null)), durationSec = 100)

    /** A lyrics cache whose [blockCall]-th `allFor` blocks until cancelled (0 or negative: never blocks). */
    private class GatedLyricsCache(private val blockCall: Int) : LyricsCache {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        private val calls = AtomicInteger(0)

        override suspend fun get(songId: String, source: String): CachedLyrics? = null

        override suspend fun allFor(songId: String): List<CachedLyrics> {
            if (blockCall > 0 && calls.incrementAndGet() == blockCall) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
            return emptyList()
        }

        override suspend fun put(row: CachedLyrics) {}
    }

    private fun repository(cache: LyricsCache): LyricsRepository {
        val http = OkHttpClient()
        val ytm = YouTubeMusic(InnerTube(http, { account }))
        return LyricsRepository(http, cache, ytm, { lyricsSettings })
    }

    private fun doneDownloads(data: File, song: Song): DesktopDownloads {
        val folder = File(data, "downloads").apply { mkdirs() }
        val file = File(folder, "${song.id}.webm").apply { writeBytes(ByteArray(64)) }
        DownloadIndex(File(data, "downloads.json")).put(
            DownloadEntry(
                song.id, song, DownloadState.DONE, file = file.path, mime = "audio/webm",
                length = 64, bytes = 64, addedAt = 1L,
            ),
        )
        return DesktopDownloads(
            data,
            FileFetcher(OkHttpClient(), SongSource { _, _ -> error("not fetched in this test") }, retryPausesMs = listOf(10)),
            scope,
        )
    }

    private fun offlineFor(data: File, song: Song, repo: LyricsRepository): Offline {
        val downloads = doneDownloads(data, song)
        val network = DesktopNetwork(scope, probe = { true }, initialOffline = false)
        return Offline(
            downloads, network, OfflineCovers(File(data, "covers"), OkHttpClient()),
            scope = scope, dataDir = data, lyrics = { repo },
        )
    }

    @Test fun offlineWritesDownloadLyricsIntoTheSharedPrefsInstance() = runBlocking {
        val data = tmp.newFolder("shared")
        val track = song("lyrA")
        val offline = offlineFor(data, track, repository(GatedLyricsCache(blockCall = 0)))
        try {
            // The shared instance ScanServices/LyricsPass uses for the same data folder.
            val shared: android.content.SharedPreferences =
                FilePrefsContext.shared(File(data, "prefs")).getSharedPreferences("download_lyrics", Context.MODE_PRIVATE)

            offline.retryMissingLyrics(force = true)
            // Observed through the shared live instance: Offline must be writing that same instance, not a second one.
            withTimeout(5_000) {
                while (shared.getLong(track.id, 0L) == 0L) delay(10)
            }
            assertTrue("Offline stamped its song", shared.getLong(track.id, 0L) > 0L)

            // The other writer saves its own song through the shared instance: Offline's timestamp must survive.
            shared.edit().putLong("other-song", 123L).apply()
            assertTrue("the shared writer kept Offline's timestamp", shared.getLong(track.id, 0L) > 0L)
            // A fresh instance reading the file sees both writes (no whole-file clobber).
            val reread = FilePrefs(File(File(data, "prefs"), "download_lyrics.json"))
            assertEquals(123L, reread.getLong("other-song", 0L))
            assertTrue(reread.getLong(track.id, 0L) > 0L)
        } finally {
            offline.close()
        }
    }

    @Test fun aCancelledMissingLyricsPassDoesNotStampTheSong() = runBlocking {
        val data = tmp.newFolder("cancelled")
        val track = song("lyrB")
        val cache = GatedLyricsCache(blockCall = 2)
        val offline = offlineFor(data, track, repository(cache))
        try {
            offline.retryMissingLyrics(force = true)
            withTimeout(5_000) { cache.entered.await() }
            offline.close()
            withTimeout(5_000) { cache.cancelled.await() }
            delay(200)
            val shared = FilePrefsContext.shared(File(data, "prefs"))
                .getSharedPreferences("download_lyrics", Context.MODE_PRIVATE)
            assertEquals("a cancelled pass leaves no download_lyrics timestamp", 0L, shared.getLong(track.id, 0L))
            assertFalse(shared.contains(track.id))
        } finally {
            offline.close()
        }
    }
}
