package desktop.scan

import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.scan.FullScanSnapshot
import com.prism.music.data.scan.LyricsScanSnapshot
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.scanJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Desktop FullScan: step gating/order, offline incomplete, stop/resume and checkpoint restore. */
class FullScanTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun close() = scope.cancel()

    private fun setNormalize(s: SettingsRepository, on: Boolean) = runBlocking {
        s.setNormalize(on)
        withTimeout(3_000) { s.flow.first { it.normalize == on } }
    }

    private fun setDedup(s: SettingsRepository, on: Boolean) = runBlocking {
        s.setDedupEnabled(on)
        withTimeout(3_000) { s.flow.first { it.behavior.dedup.enabled == on } }
    }

    @Test fun stepsAreGatedByNormalizeAndDedupAndSet() {
        val world = TestScanWorld(scope)
        setNormalize(world.settings, true)
        setDedup(world.settings, false)
        assertEquals(
            listOf(FullScan.Step.VIDEOS, FullScan.Step.LYRICS, FullScan.Step.ANALYSE, FullScan.Step.MEASURE),
            world.fullScan.stepsFor(MeasureScope.LIBRARY),
        )
        setDedup(world.settings, true)
        assertEquals(
            listOf(FullScan.Step.VIDEOS, FullScan.Step.LYRICS, FullScan.Step.ANALYSE, FullScan.Step.MEASURE),
            world.fullScan.stepsFor(MeasureScope.LIBRARY),
        )
        assertEquals(
            listOf(FullScan.Step.VIDEOS, FullScan.Step.LYRICS, FullScan.Step.ANALYSE, FullScan.Step.MEASURE, FullScan.Step.DUPLICATES),
            world.fullScan.stepsFor(MeasureScope.DOWNLOADED),
        )
        assertEquals(
            listOf(FullScan.Step.VIDEOS, FullScan.Step.LYRICS, FullScan.Step.ANALYSE, FullScan.Step.MEASURE, FullScan.Step.DUPLICATES),
            world.fullScan.stepsFor(MeasureScope.PHONE),
        )
        setNormalize(world.settings, false)
        assertEquals(
            listOf(FullScan.Step.VIDEOS, FullScan.Step.LYRICS, FullScan.Step.ANALYSE, FullScan.Step.DUPLICATES),
            world.fullScan.stepsFor(MeasureScope.DOWNLOADED),
        )
    }

    @Test fun chainRunsVideosLyricsAnalyseMeasureDuplicatesInOrder() {
        val world = TestScanWorld(scope)
        setNormalize(world.settings, true)
        setDedup(world.settings, true)
        world.sets[MeasureScope.DOWNLOADED] = listOf(testSong("a"), testSong("b"))
        world.videoLists[MeasureScope.DOWNLOADED] = listOf(testSong("v", video = true))
        world.fullScan.start(MeasureScope.DOWNLOADED)
        until("chain finished") { !world.fullScan.running.value }
        val e = world.events.toList()
        assertTrue("video first: $e", e.contains("video:v"))
        assertTrue("lyrics second: $e", e.contains("lyrics"))
        assertTrue("analyse third: $e", e.contains("analyse:a") && e.contains("analyse:b"))
        assertTrue("measure fourth: $e", e.contains("measure:a") && e.contains("measure:b"))
        assertTrue("dedup last: $e", e.contains("dedup"))
        assertTrue(e.indexOf("video:v") < e.indexOf("lyrics"))
        assertTrue(e.indexOf("lyrics") < e.indexOfFirst { it.startsWith("analyse:") })
        assertTrue(e.indexOfLast { it.startsWith("analyse:") } < e.indexOfFirst { it.startsWith("measure:") })
        assertTrue(e.indexOfLast { it.startsWith("measure:") } < e.indexOf("dedup"))
        assertEquals(setOf("a", "b"), world.keptScans.snapshot(MeasureScope.DOWNLOADED))
    }

    @Test fun offlineSkipsNetworkStepsAndDoesNotMarkTheSet() {
        val world = TestScanWorld(scope)
        setNormalize(world.settings, false)
        world.onlineFlowState.value = false
        world.sets[MeasureScope.LIBRARY] = listOf(testSong("a"))
        world.likedIdsState.value = setOf("a")
        world.fullScan.start(MeasureScope.LIBRARY)
        until("offline chain finished") { !world.fullScan.running.value }
        val e = world.events.toList()
        assertFalse("no video lookup offline: $e", e.any { it.startsWith("video:") })
        assertFalse("no lyrics offline: $e", e.contains("lyrics"))
        assertTrue("local analysis still runs: $e", e.contains("analyse:a"))
        assertFalse("set isn't marked scanned through", world.keptScans.isMarked(MeasureScope.LIBRARY))
    }

    @Test fun stopKeepsPlaceAndResumeCarriesOnFromTheStoppedStep() {
        val world = TestScanWorld(scope)
        setNormalize(world.settings, false)
        world.sets[MeasureScope.LIBRARY] = listOf(testSong("a"), testSong("b"))
        world.likedIdsState.value = setOf("a", "b")
        val gate = CompletableDeferred<Unit>()
        world.onAnalyse = { if (it == "b") gate.await() }
        world.fullScan.start(MeasureScope.LIBRARY)
        until("analysing") { world.events.contains("analyse:b") }
        world.fullScan.stop()
        assertFalse(world.fullScan.running.value)
        val stopped = world.checkpoints.load(ScanCheckpointStore.FULL_SCAN)
        assertEquals(ScanState.STOPPED, stopped?.state)
        assertNotNull(world.fullScan.state.value)
        val at = world.fullScan.state.value!!.step
        assertEquals(FullScan.Step.ANALYSE, at)
        gate.complete(Unit)
        world.fullScan.resume()
        until("resumed and finished") { !world.fullScan.running.value }
        assertTrue(world.analyseDone.containsAll(listOf("a", "b")))
        assertEquals(1, world.events.count { it == "analyse:a" })
        assertTrue(world.keptScans.isMarked(MeasureScope.LIBRARY))
        assertEquals(setOf("a", "b"), world.keptScans.snapshot(MeasureScope.LIBRARY))
    }

    @Test fun interruptedChainRestoresOnlyRunningCheckpoints() {
        val world = TestScanWorld(scope)
        setNormalize(world.settings, false)
        world.sets[MeasureScope.LIBRARY] = listOf(testSong("a"))
        world.likedIdsState.value = setOf("a")
        val snapshot = FullScanSnapshot(MeasureScope.LIBRARY.name, listOf(FullScan.Step.ANALYSE.name), 0)
        world.checkpoints.save(
            ScanCheckpointStore.FULL_SCAN, ScanState.STOPPED,
            scanJson.encodeToString(FullScanSnapshot.serializer(), snapshot), runId = "stopped-run",
        )
        assertFalse("a listener-stopped scan is not auto-resumed", world.fullScan.restoreInterrupted())
        world.checkpoints.save(
            ScanCheckpointStore.FULL_SCAN, ScanState.RUNNING,
            scanJson.encodeToString(FullScanSnapshot.serializer(), snapshot), runId = "running-run",
        )
        assertTrue(world.fullScan.restoreInterrupted())
        until("restored chain finished") { !world.fullScan.running.value }
        assertTrue(world.analyseDone.contains("a"))
        assertEquals(ScanState.DONE, world.checkpoints.load(ScanCheckpointStore.FULL_SCAN)?.state)
    }

    @Test fun restoredLyricsThatDidNotStartLeaveTheScanIncomplete() {
        val world = TestScanWorld(scope)
        setNormalize(world.settings, false)
        world.sets[MeasureScope.LIBRARY] = listOf(testSong("a"))
        world.likedIdsState.value = setOf("a")
        val runId = "fs-lyrics-run"
        // A RUNNING lyrics child of a FullScan that died mid-LYRICS, restored while offline.
        world.checkpoints.save(
            ScanCheckpointStore.LYRICS, ScanState.RUNNING,
            scanJson.encodeToString(
                LyricsScanSnapshot.serializer(),
                LyricsScanSnapshot(listOf(testSong("a")), total = 1, skipWait = true),
            ),
            owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = runId,
        )
        val snapshot = FullScanSnapshot(MeasureScope.LIBRARY.name, listOf(FullScan.Step.LYRICS.name), 0)
        world.checkpoints.save(
            ScanCheckpointStore.FULL_SCAN, ScanState.RUNNING,
            scanJson.encodeToString(FullScanSnapshot.serializer(), snapshot), runId = runId,
        )
        world.onlineFlowState.value = false
        assertTrue(world.fullScan.restoreInterrupted())
        until("restored chain finished") { !world.fullScan.running.value }
        assertFalse("lyrics didn't run, so the set is not marked scanned through", world.keptScans.isMarked(MeasureScope.LIBRARY))
        assertTrue(world.events.none { it.startsWith("lyrics-download:") })
    }
}
