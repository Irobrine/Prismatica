package desktop.offline

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.download.PlaylistDownloads
import desktop.player.RangeServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
import kotlin.random.Random

/**
 * B23: playlists kept downloaded (the phone's KeptPlaylists): new songs come down by themselves, a song you deleted
 * isn't fetched back, downloading it again takes that back, and a list is read at most hourly (Prism's own lists come
 * from this computer with no wait). Made-up songs; a local server; no network.
 */
class KeptPlaylistsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var server: RangeServer
    private lateinit var downloads: DesktopDownloads
    private lateinit var readsPrefs: android.content.SharedPreferences
    private val keptSet = HashSet<String>()
    private var list: List<Song> = emptyList()
    private var reads = 0
    private var clock = 1_000_000_000L

    private fun song(id: String) = Song(id, "Made-up $id", listOf(ArtistRef("Nobody Real", null)), durationSec = 100)

    @Before fun setUp() {
        val bytes = Random(5).nextBytes(200_000)
        server = RangeServer(mapOf("a" to tmp.newFile("s.webm").apply { writeBytes(bytes) }))
        val source = SongSource { _, _ -> RemoteAudio(server.url("a", 1), bytes.size.toLong(), "audio/webm", 251, 160) }
        downloads = DesktopDownloads(tmp.newFolder("data"), FileFetcher(OkHttpClient(), source, retryPausesMs = listOf(10)), scope)
        readsPrefs = android.content.FilePrefs(File(tmp.root, "kept.json"))
    }

    @After fun tearDown() {
        downloads.close()
        server.close()
        scope.cancel()
    }

    private fun kept(
        readListOverride: (suspend (String) -> Pair<List<Song>, Boolean>?)? = null,
        readOwn: (suspend (String) -> Pair<List<Song>, Boolean>?)? = null,
        ownSongs: ((String) -> List<Song>?)? = null,
    ) = KeptPlaylists(
        reads = readsPrefs,
        kept = { keptSet.toSet() },
        setKept = { key, keep -> if (keep) keptSet += key else keptSet -= key },
        downloads = downloads,
        readList = readListOverride ?: { reads++; list to true },
        mayFetch = { true },
        now = { clock },
        readOwn = readOwn,
        ownSongs = ownSongs,
    )

    private fun done() = downloads.downloads.value.filterValues { it.state == DownloadState.DONE }.keys

    @Test fun newSongsComeDownAndDeletedOnesStayGone() = runBlocking {
        val k = kept()
        k.set("VLPLmade", true)
        assertTrue(k.isKept("PLmade"))
        list = listOf(song("k1"), song("k2"))
        k.sync("PLmade", force = true)
        assertTrue(downloads.awaitIdle())
        assertEquals(setOf("k1", "k2"), done())
        // You delete k1; the list gains k3: k3 comes down, k1 doesn't come back.
        downloads.remove("k1")
        list = listOf(song("k1"), song("k2"), song("k3"))
        k.sync("PLmade", force = true)
        assertTrue(downloads.awaitIdle())
        assertEquals(setOf("k2", "k3"), done())
        // Downloading k1 again yourself takes the deletion back: it stays from then on.
        downloads.download(song("k1"))
        assertTrue(downloads.awaitIdle())
        downloads.remove("k2")
        downloads.download(song("k2"))
        assertTrue(downloads.awaitIdle())
        k.sync("PLmade", force = true)
        assertTrue(downloads.awaitIdle())
        assertEquals(setOf("k1", "k2", "k3"), done())
    }

    @Test fun aKeptListIsReadAtMostHourly() = runBlocking {
        val k = kept()
        k.set("PLhourly", true)
        list = listOf(song("h1"))
        k.syncAll()
        k.syncAll()
        assertEquals(1, reads)
        clock += 61 * 60_000L
        k.syncAll()
        assertEquals(2, reads)
        assertTrue(downloads.awaitIdle())
    }

    @Test fun stoppingKeepingLeavesTheDownloadsAsTheyAre() = runBlocking {
        val k = kept()
        k.set("PLstop", true)
        list = listOf(song("s1"))
        k.sync("PLstop", force = true)
        assertTrue(downloads.awaitIdle())
        k.set("PLstop", false)
        list = listOf(song("s1"), song("s2"))
        k.syncAll()
        assertTrue(downloads.awaitIdle())
        assertEquals(setOf("s1"), done())
    }

    @Test fun stopAllClearsKeptPlaylistsAndDeletedRecords() = runBlocking {
        val k = kept()
        k.set("PLone", true)
        k.set("PLtwo", true)
        list = listOf(song("sa1"))
        k.sync("PLone", force = true)
        assertTrue(downloads.awaitIdle())
        downloads.remove("sa1")
        assertTrue("deletion recorded", readsPrefs.all.keys.any { it.startsWith("deleted:") })
        k.stopAll()
        assertTrue("no playlist stays kept", keptSet.isEmpty())
        assertFalse("no deleted records stay", readsPrefs.all.keys.any { it.startsWith("deleted:") })
        assertFalse(k.isKept("PLone"))
        assertFalse(k.isKept("PLtwo"))
    }

    @Test fun aStopAllDuringAReadDiscardsWhatCameBack() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Pair<List<Song>, Boolean>>()
        val k = kept(readListOverride = { started.complete(Unit); gate.await() })
        k.set("PLrace", true)
        val job = scope.async { k.sync("PLrace", force = true) }
        started.await()
        k.stopAll()
        gate.complete(listOf(song("race1")) to true)
        job.await()
        assertTrue(downloads.awaitIdle())
        assertTrue("nothing fetched after stopAll", done().isEmpty())
    }

    @Test fun aReadThatFailsOrComesBackNullIsNotThrottled() = runBlocking {
        var calls = 0
        var mode = 0 // 0 throw, 1 null, 2 good
        val k = kept(readListOverride = {
            calls++
            when (mode) {
                0 -> throw java.io.IOException("Youtube read failed")
                1 -> null
                else -> list to true
            }
        })
        k.set("PLfail", true)
        list = listOf(song("f1"))
        k.syncAll()
        assertEquals(1, calls)
        assertFalse("a failed read marks no read time", "PLfail" in readsPrefs.all.keys)
        mode = 1
        k.syncAll()
        assertEquals("an empty read is tried again at once", 2, calls)
        assertFalse("a null read marks no read time", "PLfail" in readsPrefs.all.keys)
        mode = 2
        k.syncAll()
        assertTrue(downloads.awaitIdle())
        assertEquals(3, calls)
        assertEquals(setOf("f1"), done())
        assertTrue("a successful read marks its time", readsPrefs.getLong("PLfail", 0L) == clock)
    }

    @Test fun prismPlaylistsAreReadLocallyWithoutHourlyWaitAndUnkeptWhenGone() = runBlocking {
        var own: List<Song>? = listOf(song("p1"))
        var ownCalls = 0
        val k = kept(
            readListOverride = { error("a Prism playlist must not read YouTube") },
            readOwn = { ownCalls++; own?.let { it to true } },
            ownSongs = { own },
        )
        k.set("prism:mine", true)
        assertTrue(k.isKept("prism:mine"))
        k.sync("prism:mine")
        assertTrue(downloads.awaitIdle())
        assertEquals(setOf("p1"), done())
        assertEquals(1, ownCalls)
        k.sync("prism:mine")
        assertEquals("Prism playlists are not held to the hourly YouTube wait", 2, ownCalls)
        assertFalse("no read time is kept for a Prism playlist", "prism:mine" in readsPrefs.all.keys)
        // Deleting the song on the Prism list records it; an id that isn't on it doesn't.
        downloads.remove("p1")
        assertEquals(setOf("p1"), readsPrefs.getStringSet("deleted:prism:mine", emptySet()))
        downloads.remove("notOnList")
        assertEquals(setOf("p1"), readsPrefs.getStringSet("deleted:prism:mine", emptySet()))
        // Deleted from Prism: nothing left to keep.
        own = null
        k.sync("prism:mine")
        assertFalse(k.isKept("prism:mine"))
        assertFalse("prism:mine" in keptSet)
    }

    @Test fun fromPageFetchesWithoutReadingTheList() = runBlocking {
        val k = kept()
        k.set("PLpage", true)
        list = listOf(song("other"))
        k.fromPage("PLpage", listOf(song("fp1")))
        assertTrue(downloads.awaitIdle())
        assertEquals(setOf("fp1"), done())
        assertEquals("no playlist read for an open page", 0, reads)
    }

    @Test fun aSongAddedToAKeptPlaylistComesDownNow() = runBlocking {
        val k = kept()
        k.set("VLPLadded", true)
        k.added("VLPLadded", listOf(song("ad1")))
        assertTrue(downloads.awaitIdle())
        assertEquals(setOf("ad1"), done())
        assertEquals("no playlist read for an added song", 0, reads)
        k.added("PLnotKept", listOf(song("ad2")))
        assertTrue(downloads.awaitIdle())
        assertEquals(setOf("ad1"), done())
    }

    @Test fun mayFetchFollowsThePhonesRulesIncludingDataSaver() {
        assertTrue(PlaylistDownloads.mayFetch(online = true, metered = false, wifiOnly = true))
        assertTrue(PlaylistDownloads.mayFetch(online = true, metered = true, wifiOnly = false))
        assertFalse(PlaylistDownloads.mayFetch(online = true, metered = true, wifiOnly = true))
        assertFalse(PlaylistDownloads.mayFetch(online = false, metered = false, wifiOnly = false))
        assertFalse(PlaylistDownloads.mayFetch(online = true, metered = true, wifiOnly = false, dataSaving = true))
        assertTrue(PlaylistDownloads.mayFetch(online = true, metered = false, wifiOnly = false, dataSaving = false))
    }

    @Test fun aStopAllDuringFetchTakesBackTheQueuedDownloads() = runBlocking {
        val k = kept()
        k.set("PLfetchrace", true)
        list = listOf(song("fr1"))
        val inFetch = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        downloads.onAsked = {
            inFetch.complete(Unit)
            runBlocking { release.await() }
        }
        val job = scope.async { k.sync("PLfetchrace", force = true) }
        withTimeout(5_000) { inFetch.await() }
        k.stopAll()
        release.complete(Unit)
        job.await()
        assertTrue(downloads.awaitIdle())
        assertTrue("no downloads stay queued after stopAll during fetch", downloads.downloads.value.isEmpty())
        assertTrue(downloads.knownIds().isEmpty())
    }

    @Test fun aStopAllDuringAddedOrFromPageFetchTakesBackTheQueuedDownloads() = runBlocking {
        val k = kept()
        k.set("PLaddrace", true)
        val addInFetch = CompletableDeferred<Unit>()
        val addRelease = CompletableDeferred<Unit>()
        downloads.onAsked = {
            addInFetch.complete(Unit)
            runBlocking { addRelease.await() }
        }
        val addedJob = scope.async { k.added("PLaddrace", listOf(song("ad1"))) }
        withTimeout(5_000) { addInFetch.await() }
        k.stopAll()
        addRelease.complete(Unit)
        addedJob.await()
        assertTrue(downloads.awaitIdle())
        assertTrue("no downloads stay queued after stopAll during added", downloads.knownIds().isEmpty())

        k.set("PLpagerace", true)
        val pageInFetch = CompletableDeferred<Unit>()
        val pageRelease = CompletableDeferred<Unit>()
        downloads.onAsked = {
            pageInFetch.complete(Unit)
            runBlocking { pageRelease.await() }
        }
        val pageJob = scope.async { k.fromPage("PLpagerace", listOf(song("pg1"))) }
        withTimeout(5_000) { pageInFetch.await() }
        k.stopAll()
        pageRelease.complete(Unit)
        pageJob.await()
        assertTrue(downloads.awaitIdle())
        assertTrue("no downloads stay queued after stopAll during fromPage", downloads.knownIds().isEmpty())
    }

    @Test fun deletingAllDownloadsStopsKeepingAndClearsRecords() = runBlocking {
        val k = kept()
        k.set("PLall", true)
        list = listOf(song("a1"))
        k.sync("PLall", force = true)
        assertTrue(downloads.awaitIdle())
        downloads.remove("a1")
        assertTrue(readsPrefs.all.keys.any { it.startsWith("deleted:") })
        downloads.removeAll()
        assertTrue(downloads.awaitIdle())
        assertTrue("keep setting cleared by Delete all", keptSet.isEmpty())
        assertFalse("deleted records cleared by Delete all", readsPrefs.all.keys.any { it.startsWith("deleted:") })
    }
}
