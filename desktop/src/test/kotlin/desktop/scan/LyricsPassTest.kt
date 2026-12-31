package desktop.scan

import android.content.MemoryPrefs
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.model.Song
import com.prism.music.data.scan.LyricsScanSnapshot
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.scanJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Desktop LyricsPass: levels/3-day wait, force vs retryWait, stop/resume, offline, checkpoints and owner stops. */
class LyricsPassTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @get:Rule val tmp = TemporaryFolder()

    private val prefs = MemoryPrefs()
    private val store by lazy { ScanCheckpointStore(tmp.newFolder("lyrics-checkpoints")) }
    private var now = 1_000_000_000L
    private var online = true
    private var offlineMode = false
    private val levels = ConcurrentHashMap<String, Int>()
    private val downloads = CopyOnWriteArrayList<String>()
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private var cancelOn: String? = null
    private var savedLevelsGate: CompletableDeferred<Unit>? = null
    private val prepassStarted = CompletableDeferred<Unit>()

    @After fun close() = scope.cancel()

    private val provider = object : LyricsProvider {
        override suspend fun savedLevel(song: Song): Int = levels[song.id] ?: 0
        override suspend fun savedLevels(songs: List<Song>, fresh: Boolean, found: (Map<String, Int>) -> Unit): Map<String, Int> {
            savedLevelsGate?.let { gate -> prepassStarted.complete(Unit); gate.await() }
            return songs.associate { it.id to (levels[it.id] ?: 0) }
        }
        override suspend fun download(song: Song): Lyrics? {
            downloads += song.id
            if (song.id == cancelOn) throw kotlinx.coroutines.CancellationException("cancelled")
            gates[song.id]?.await()
            return null
        }
        override fun level(l: Lyrics?): Int = 0
    }

    private fun pass(songs: List<Song>) = LyricsPass(
        scope = scope,
        lyrics = provider,
        tries = prefs,
        checkpoints = store,
        online = { online },
        offlineMode = { offlineMode },
        songs = { songs },
        now = { now },
    )

    private val songs = listOf(testSong("a"), testSong("b"), testSong("c"), testSong("d"))

    @Test fun levelsAndThreeDayWaitDecideWhatIsDue() {
        levels["a"] = 2
        levels["b"] = 3
        levels["c"] = 0
        levels["d"] = 3
        prefs.edit().putLong("a", now - 1 * DAY).putLong("c", now - 4 * DAY).apply()
        val p = pass(songs)
        runBlocking {
            assertEquals(listOf("c"), p.lyricsLeft(songs))
            // Offline: nothing is due to look up.
            online = false
            assertTrue(p.lyricsLeft(songs).isEmpty())
            online = true
        }
        // The listener's forced pass skips the wait: tries every song below word-by-word.
        p.backfillLyrics(force = true, songs = songs, retryWait = false)
        until("forced pass") { !p.lyricsRunning.value && downloads.size == 2 }
        assertEquals(listOf("a", "c"), downloads.sorted())
        // retryWait (Scan a set of songs) only asks what the wait allows: none now.
        downloads.clear()
        p.backfillLyrics(force = true, songs = songs, retryWait = true)
        until("retry wait pass") { !p.lyricsRunning.value }
        assertTrue("still waiting", downloads.isEmpty())
        // After three days, a and c are due again.
        now += 4 * DAY
        runBlocking { assertEquals(setOf("a", "c"), pass(songs).lyricsLeft(songs).toSet()) }
    }

    @Test fun stopKeepsCountAndResumeOnlyWalksTheRest() {
        // Five songs and three workers: the first three are under way, stopped before any finishes; d and e wait for
        // the resume.
        val five = songs + testSong("e")
        val holds = listOf("a", "b", "c").associateWith { CompletableDeferred<Unit>() }
        gates.putAll(holds)
        val p = pass(five)
        p.backfillLyrics(force = true, songs = five, retryWait = false)
        until("a, b and c asked") { downloads.containsAll(listOf("a", "b", "c")) }
        p.stopLyrics()
        assertFalse(p.lyricsRunning.value)
        holds.values.forEach { it.complete(Unit) }
        until("paused with count") { p.lyricsPaused.value && !p.lyricsRunning.value && p.lyricsPass.value == (3 to 5) }
        assertEquals(3 to 5, p.lyricsPass.value)
        // The stop saved the paused record at once; once the songs already in hand finish, the saved remainder is d and e.
        until("paused snapshot trimmed") {
            val s = store.load(ScanCheckpointStore.LYRICS)
            s != null && runCatching {
                scanJson.decodeFromString(LyricsScanSnapshot.serializer(), s.data).left.map { it.id }
            }.getOrNull() == listOf("d", "e")
        }
        val saved = store.load(ScanCheckpointStore.LYRICS)
        assertEquals(ScanState.PAUSED, saved?.state)
        val snapshot = scanJson.decodeFromString(LyricsScanSnapshot.serializer(), saved!!.data)
        assertEquals(listOf("d", "e"), snapshot.left.map { it.id })

        p.backfillLyrics(force = true)
        until("resumed pass") { !p.lyricsRunning.value && p.lyricsPass.value == null }
        assertEquals(listOf("a", "b", "c", "d", "e"), downloads.sorted())
        assertEquals(ScanState.DONE, store.load(ScanCheckpointStore.LYRICS)?.state)
    }

    @Test fun offlineOrOfflineModeNeverLooksUp() {
        levels["a"] = 0
        val p = pass(songs)
        offlineMode = true
        p.backfillLyrics(force = true, songs = songs)
        assertFalse(p.lyricsRunning.value)
        assertTrue(downloads.isEmpty())
        offlineMode = false
        online = false
        p.backfillLyrics(force = true, songs = songs)
        until("starts then finds offline") { !p.lyricsRunning.value }
        assertTrue(downloads.isEmpty())
    }

    @Test fun interruptedForcedPassRestoresLeftSongsFromItsCheckpoint() {
        levels["a"] = 3
        val runId = ScanCheckpointStore.newRunId()
        val snapshot = LyricsScanSnapshot(listOf(testSong("b"), testSong("c")), total = 3, skipWait = true)
        store.save(
            ScanCheckpointStore.LYRICS, ScanState.RUNNING,
            scanJson.encodeToString(LyricsScanSnapshot.serializer(), snapshot), owner = null, runId = runId,
        )
        val p = pass(songs)
        val restored = runBlocking { p.restoreInterrupted() }
        assertTrue(restored)
        until("restored pass") { !p.lyricsRunning.value && downloads.size == 2 }
        assertEquals(listOf("b", "c"), downloads.sorted())
        val done = store.load(ScanCheckpointStore.LYRICS)!!
        assertEquals(ScanState.DONE, done.state)
        assertEquals(runId, done.runId)
    }

    @Test fun cancelledDownloadDoesNotStampATryAndPrepassStopStaysPaused() {
        levels["a"] = 0
        cancelOn = "a"
        val p = pass(listOf(testSong("a")))
        p.backfillLyrics(force = true, songs = listOf(testSong("a")))
        until("cancelled pass ends") { !p.lyricsRunning.value }
        assertEquals("a cancelled lookup isn't stamped for three days", 0L, prefs.getLong("a", 0L))
    }

    @Test fun prepassStopKeepsPausedStateAndResumesTheRest() {
        val gate = CompletableDeferred<Unit>()
        savedLevelsGate = gate
        val p = pass(songs)
        p.backfillLyrics(force = true, songs = songs, retryWait = false)
        until("prepass started") { prepassStarted.isCompleted }
        p.stopLyrics()
        assertTrue("paused even before the count is published", p.lyricsPaused.value)
        gate.complete(Unit)
        runBlocking { delay(100) }
        assertFalse(p.lyricsRunning.value)
        assertTrue("paused stays after the stopped prepass returns", p.lyricsPaused.value)
        assertEquals(ScanState.PAUSED, store.load(ScanCheckpointStore.LYRICS)?.state)
        assertTrue(downloads.isEmpty())
        p.backfillLyrics(force = true)
        until("resumed pass") { !p.lyricsRunning.value && downloads.size == 4 }
        assertEquals(listOf("a", "b", "c", "d"), downloads.sorted())
        assertEquals(ScanState.DONE, store.load(ScanCheckpointStore.LYRICS)?.state)
    }

    @Test fun restoreInterruptedOfflineModeKeepsCheckpointAndPausedCount() {
        levels["a"] = 3
        val runId = ScanCheckpointStore.newRunId()
        val snapshot = LyricsScanSnapshot(listOf(testSong("b"), testSong("c")), total = 3, skipWait = true)
        store.save(
            ScanCheckpointStore.LYRICS, ScanState.RUNNING,
            scanJson.encodeToString(LyricsScanSnapshot.serializer(), snapshot), owner = null, runId = runId,
        )
        offlineMode = true
        val p = pass(songs)
        assertFalse("restore doesn't claim a running pass while Offline mode blocks it", runBlocking { p.restoreInterrupted() })
        assertFalse(p.lyricsRunning.value)
        assertTrue("count kept paused", p.lyricsPaused.value)
        assertTrue("nothing downloaded offline", downloads.isEmpty())
        assertEquals("checkpoint stays resumable", ScanState.RUNNING, store.load(ScanCheckpointStore.LYRICS)?.state)
        offlineMode = false
        p.backfillLyrics(force = true)
        until("resumed from remaining") { !p.lyricsRunning.value && downloads.size == 2 }
        assertEquals(listOf("b", "c"), downloads.sorted())
        assertEquals(ScanState.DONE, store.load(ScanCheckpointStore.LYRICS)?.state)
    }

    @Test fun staleStopLeavesReplacementAndDropForgetsKeepUpPass() {
        val holds = listOf("a", "b", "c").associateWith { CompletableDeferred<Unit>() }
        gates.putAll(holds)
        val p = pass(songs)
        p.backfillLyrics(force = true, songs = songs, owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = "run-1")
        until("first three asked") { downloads.containsAll(listOf("a", "b", "c")) }
        val runId = store.load(ScanCheckpointStore.LYRICS)?.runId
        assertEquals("run-1", runId)
        p.stopLyrics(expectedRunId = "other", requireMatch = true)
        assertTrue("stale stop ignored", p.lyricsRunning.value)
        p.stopLyrics(expectedRunId = "run-1", requireMatch = true)
        assertFalse(p.lyricsRunning.value)
        holds.values.forEach { it.complete(Unit) }
        until("paused") { p.lyricsPaused.value && !p.lyricsRunning.value }
        p.dropStoppedLyrics("run-1")
        assertFalse(p.lyricsPaused.value)
        assertNull(p.lyricsPass.value)
        assertNull(store.load(ScanCheckpointStore.LYRICS))
    }

    private companion object {
        const val DAY = 86_400_000L
    }
}
