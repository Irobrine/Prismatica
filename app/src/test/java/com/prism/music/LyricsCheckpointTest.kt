package com.prism.music

import android.app.Application
import com.prism.music.data.db.LyricsDao
import com.prism.music.data.db.LyricsEntity
import com.prism.music.data.lyrics.LyricsRepository
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.scan.LyricsScanSnapshot
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.scanJson
import com.prism.music.download.DownloadRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A forced lyrics pass keeps its exact remaining set; paused and FullScan-owned records are not standalone restarts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LyricsCheckpointTest {
    private lateinit var c: AppContainer
    private lateinit var repo: DownloadRepository
    private lateinit var initScope: CoroutineScope
    private lateinit var entered: CompletableDeferred<Unit>
    private lateinit var release: CompletableDeferred<Unit>
    private lateinit var replacementEntered: CompletableDeferred<Unit>
    private lateinit var replacementRelease: CompletableDeferred<Unit>

    private val first = Song("checkpoint01", "First", listOf(ArtistRef("Artist")), durationSec = 60)
    private val second = Song("checkpoint02", "Second", listOf(ArtistRef("Artist")), durationSec = 60)

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        c = AppContainer(app)
        c.scanCheckpoints.clear(ScanCheckpointStore.LYRICS)
        entered = CompletableDeferred()
        release = CompletableDeferred()
        replacementEntered = CompletableDeferred()
        replacementRelease = CompletableDeferred()
        val dao = object : LyricsDao {
            override suspend fun get(songId: String, source: String): LyricsEntity? = null
            override suspend fun allFor(songId: String): List<LyricsEntity> {
                when (songId) {
                    first.id -> {
                        entered.complete(Unit)
                        release.await()
                    }
                    second.id -> {
                        replacementEntered.complete(Unit)
                        replacementRelease.await()
                    }
                }
                return emptyList()
            }
            override suspend fun put(e: LyricsEntity) {}
            override suspend fun clearMisses() {}
        }
        setField(c, "lyrics", LyricsRepository(c.http, dao, c.ytm) { c.settings.current })
        // The repository's launch-time download work is irrelevant here and must not race the checkpoint under test.
        initScope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { it.cancel() }
        repo = DownloadRepository(app, c, initScope)
    }

    @After
    fun tearDown() {
        release.complete(Unit)
        replacementRelease.complete(Unit)
        val job = lyricsJob()
        job?.cancel()
        runBlocking { withTimeout(1_000) { job?.join() } }
        initScope.cancel()
        lazyOf(c).closeAfterTest()
    }

    @Test
    fun forcedStartSupersedesOldRecordWithRunningBeforeWork() = runBlocking {
        val oldRunId = "old-run"
        saveLyrics(ScanState.PAUSED, LyricsScanSnapshot(listOf(second), total = 4, skipWait = true), runId = oldRunId)

        repo.backfillLyrics(force = true, songs = listOf(first), service = false, retryWait = true)
        val running = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)
        assertEquals(ScanState.RUNNING, running?.state)
        val runId = running?.runId
        assertNotNull(runId)
        assertNotEquals(oldRunId, runId)
        val snapshot = running?.data?.let { scanJson.decodeFromString(LyricsScanSnapshot.serializer(), it) }
        assertEquals(listOf(first), snapshot?.left)
        assertEquals(1, snapshot?.total)
        assertEquals(false, snapshot?.skipWait)
        assertEquals(listOf(first), snapshot?.songs)
        withTimeout(5_000) { entered.await() }

        repo.stopLyrics()
        val paused = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)
        assertEquals(ScanState.PAUSED, paused?.state)
        assertEquals(runId, paused?.runId)
    }

    @Test
    fun naturalCompletionFinishesCheckpointWithPayloadAndOwner() = runBlocking {
        val runId = "completed-run"
        repo.backfillLyrics(
            force = true, songs = emptyList(), service = false, owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = runId,
        )
        withTimeout(5_000) { lyricsJob()?.join() }

        val done = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)
        assertEquals(ScanState.DONE, done?.state)
        assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, done?.owner)
        assertEquals(runId, done?.runId)
        assertEquals(
            LyricsScanSnapshot(emptyList(), total = 0, skipWait = true, songs = emptyList()),
            done?.data?.let { scanJson.decodeFromString(LyricsScanSnapshot.serializer(), it) },
        )
        assertFalse(repo.lyricsRunning.value)
    }

    @Test
    fun activeCheckpointHydratesRemainingSongsAndStopWritesPaused() = runBlocking {
        val explicit = listOf(first, second)
        val snapshot = LyricsScanSnapshot(explicit, total = 5, skipWait = false, songs = explicit)
        val runId = "restored-run"
        saveLyrics(ScanState.RUNNING, snapshot, runId = runId)

        assertTrue(repo.restoreInterruptedLyrics())
        withTimeout(5_000) { entered.await() }

        assertTrue(repo.lyricsRunning.value)
        assertEquals(3 to 5, repo.lyricsPass.value)
        val running = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)
        assertEquals(ScanState.RUNNING, running?.state)
        assertNull(running?.owner)
        assertEquals(runId, running?.runId)
        assertEquals(snapshot, running?.data?.let { scanJson.decodeFromString(LyricsScanSnapshot.serializer(), it) })
        assertFalse("an already moving pass is followed, not hydrated twice", repo.restoreInterruptedLyrics())

        repo.stopLyrics()
        assertFalse(repo.lyricsRunning.value)
        assertTrue(repo.lyricsPaused.value)
        val paused = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)
        assertEquals(ScanState.PAUSED, paused?.state)
        assertEquals(runId, paused?.runId)
        assertEquals(snapshot, paused?.data?.let { scanJson.decodeFromString(LyricsScanSnapshot.serializer(), it) })
    }

    @Test
    fun stopFromOldRunCannotPauseReplacement() = runBlocking {
        val oldRunId = "old-run"
        val replacementRunId = "replacement-run"
        repo.backfillLyrics(force = true, songs = listOf(first), service = false, retryWait = true, runId = oldRunId)
        withTimeout(5_000) { entered.await() }

        repo.backfillLyrics(
            force = true, songs = listOf(second), service = false, retryWait = true, runId = replacementRunId,
        )
        val replacement = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)
        assertEquals(ScanState.RUNNING, replacement?.state)
        assertEquals(replacementRunId, replacement?.runId)

        repo.stopLyrics(oldRunId)
        assertTrue(repo.lyricsRunning.value)
        assertFalse(repo.lyricsPaused.value)
        assertEquals(ScanState.RUNNING, c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)?.state)
        assertEquals(replacementRunId, c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)?.runId)

        // The replacement waits for the old song to finish, then must still reach its own first song.
        release.complete(Unit)
        withTimeout(5_000) { replacementEntered.await() }
        repo.stopLyrics(replacementRunId)
        assertFalse(repo.lyricsRunning.value)
        val paused = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)
        assertEquals(ScanState.PAUSED, paused?.state)
        assertEquals(replacementRunId, paused?.runId)
    }

    @Test
    fun legacyRestoreAssignsRunIdAndKeepsItThroughResume() = runBlocking {
        val snapshot = LyricsScanSnapshot(listOf(first), total = 2, skipWait = true)
        saveLyrics(ScanState.RUNNING, snapshot)

        assertTrue(repo.restoreInterruptedLyrics())
        withTimeout(5_000) { entered.await() }
        val running = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)
        assertEquals(ScanState.RUNNING, running?.state)
        val runId = running?.runId
        assertNotNull(runId)

        repo.stopLyrics(runId)
        val paused = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)
        assertEquals(ScanState.PAUSED, paused?.state)
        assertEquals(runId, paused?.runId)
    }

    @Test
    fun restoreWithMismatchedRunIdRefusesWithoutClearing() = runBlocking {
        val snapshot = LyricsScanSnapshot(listOf(first), total = 1, skipWait = true)
        saveLyrics(ScanState.RUNNING, snapshot, runId = "saved-run")
        val before = c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)

        assertFalse(repo.restoreInterruptedLyrics(expectedOwner = null, expectedRunId = "different-run"))
        assertFalse(repo.lyricsRunning.value)
        assertNull(lyricsJob())
        assertEquals(before, c.scanCheckpoints.load(ScanCheckpointStore.LYRICS))
    }

    @Test
    fun stoppedOrPausedCheckpointIsNotRestored() = runBlocking {
        val snapshot = LyricsScanSnapshot(listOf(first), total = 2, skipWait = true)
        for (state in listOf(ScanState.STOPPED, ScanState.PAUSED)) {
            saveLyrics(state, snapshot)

            assertFalse(repo.restoreInterruptedLyrics())
            assertFalse(repo.lyricsRunning.value)
            assertEquals(state, c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)?.state)
        }
    }

    @Test
    fun fullScanOwnedCheckpointIsNotAStandaloneRestart() = runBlocking {
        saveLyrics(ScanState.RUNNING, LyricsScanSnapshot(listOf(first), total = 1, skipWait = true), ScanCheckpointStore.OWNER_FULL_SCAN)

        assertFalse(repo.restoreInterruptedLyrics())
        assertFalse(repo.lyricsRunning.value)
        assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)?.owner)
    }

    @Test
    fun emptyRunningCheckpointIsCleared() = runBlocking {
        saveLyrics(ScanState.RUNNING, LyricsScanSnapshot(emptyList(), total = 0, skipWait = true))

        assertFalse(repo.restoreInterruptedLyrics())
        assertNull(c.scanCheckpoints.load(ScanCheckpointStore.LYRICS))
    }

    private fun saveLyrics(
        state: ScanState, snapshot: LyricsScanSnapshot, owner: String? = null, runId: String? = null,
    ) {
        c.scanCheckpoints.save(
            ScanCheckpointStore.LYRICS, state, scanJson.encodeToString(LyricsScanSnapshot.serializer(), snapshot), owner, runId,
        )
    }

    private fun lyricsJob(): Job? =
        repo.javaClass.getDeclaredField("lyricsJob").apply { isAccessible = true }.get(repo) as? Job

    private fun setField(instance: Any, name: String, value: Any) {
        val field = instance.javaClass.getDeclaredField(name).apply { isAccessible = true }
        field.set(instance, value)
    }
}
