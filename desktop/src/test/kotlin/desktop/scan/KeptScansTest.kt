package desktop.scan

import android.content.FilePrefsContext
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.scan.ScanCheckpointStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Desktop KeptScans/KeepSetsScanned/FullScan keep-up: snapshots, watcher, refusal, stop and gentle walk. */
class KeptScansTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun close() = scope.cancel()

    private fun setNormalize(s: SettingsRepository, on: Boolean) = runBlocking {
        s.setNormalize(on)
        withTimeout(3_000) { s.flow.first { it.normalize == on } }
    }

    private fun setKeepSets(s: SettingsRepository, on: Boolean) = runBlocking {
        s.setKeepSetsScanned(on)
        withTimeout(3_000) { s.flow.first { it.behavior.keepSetsScanned == on } }
    }

    @Test fun newSongsPrunedAndSnapshotsSurviveARestart() {
        assertEquals(listOf("c", "a"), KeptScans.newSongs(listOf("c", "b", "a", "c"), setOf("b")))
        assertTrue(KeptScans.newSongs(listOf("a", "b"), setOf("a", "b", "gone")).isEmpty())
        assertEquals(setOf("a"), KeptScans.pruned(setOf("a", "gone"), listOf("a", "new")))

        val dir = Files.createTempDirectory("kept-scans-").toFile()
        val prefs = FilePrefsContext(File(dir, "prefs")).getSharedPreferences(KeptScans.PREFS, 0)
        val kept = KeptScans(prefs)
        assertTrue(kept.marked.value.isEmpty())
        kept.keptUp(MeasureScope.LIKED, listOf("x"))
        assertTrue(kept.snapshot(MeasureScope.LIKED).isEmpty())
        kept.mark(MeasureScope.LIKED, listOf("a", "b"))
        kept.keptUp(MeasureScope.LIKED, listOf("c"))
        kept.prune(MeasureScope.LIKED, emptyList())
        assertEquals(setOf("a", "b", "c"), kept.snapshot(MeasureScope.LIKED))
        kept.prune(MeasureScope.LIKED, listOf("a", "c", "d"))

        val again = KeptScans(FilePrefsContext(File(dir, "prefs")).getSharedPreferences(KeptScans.PREFS, 0))
        assertEquals(setOf(MeasureScope.LIKED), again.marked.value)
        assertTrue(again.isMarked(MeasureScope.LIKED))
        assertFalse(again.isMarked(MeasureScope.LIBRARY))
        assertEquals(setOf("a", "c"), again.snapshot(MeasureScope.LIKED))
        assertEquals(listOf("d"), KeptScans.newSongs(listOf("a", "c", "d"), again.snapshot(MeasureScope.LIKED)))
    }

    @Test fun aWholeScanMarksItsSetAndKeepUpAddsOnlyNewSongs() {
        val world = TestScanWorld(scope)
        setNormalize(world.settings, false)
        world.sets[MeasureScope.LIKED] = listOf(testSong("a"), testSong("b"))
        world.likedIdsState.value = setOf("a", "b")

        world.fullScan.start(MeasureScope.LIKED)
        until("whole scan finished") { !world.fullScan.running.value }
        assertTrue(world.keptScans.isMarked(MeasureScope.LIKED))
        assertEquals(setOf("a", "b"), world.keptScans.snapshot(MeasureScope.LIKED))
        assertTrue(world.analyseDone.containsAll(listOf("a", "b")))

        // Keep-up: only the new song is walked; the snapshot gains it without marking anything else.
        world.events.clear()
        world.sets[MeasureScope.LIKED] = world.sets[MeasureScope.LIKED].orEmpty() + testSong("new")
        world.likedIdsState.value = setOf("a", "b", "new")
        assertTrue(world.fullScan.keepUp(MeasureScope.LIKED, listOf("new")))
        until("keep-up finished") { !world.fullScan.running.value && !world.fullScan.keepingUp }
        assertEquals(setOf("a", "b", "new"), world.keptScans.snapshot(MeasureScope.LIKED))
        assertTrue(world.events.any { it == "analyse:new" })
        assertFalse("old songs aren't walked again", world.events.any { it == "analyse:a" || it == "analyse:b" })
    }

    @Test fun keepUpIsRefusedWhileListenersWalkRunsOrIsStoppedPartWay() {
        val world = TestScanWorld(scope)
        setNormalize(world.settings, false)
        val gate = CompletableDeferred<Unit>()
        world.onAnalyse = { if (it == "theirs") gate.await() }
        world.analyseSongs.start(listOf("theirs" to "theirs"), network = true)
        until("listener walk under way") { world.events.contains("analyse:theirs") }

        assertFalse("refused while running", world.fullScan.keepUp(MeasureScope.LIKED, listOf("new")))
        assertNull(world.fullScan.state.value)
        world.analyseSongs.stop()
        assertFalse("refused while stopped part way", world.fullScan.keepUp(MeasureScope.LIKED, listOf("new")))
        assertTrue(world.analyseSongs.progress.value != null)
        gate.complete(Unit)
    }

    @Test fun stoppedKeepUpLeavesNothingToCarryOn() {
        val world = TestScanWorld(scope)
        setNormalize(world.settings, false)
        world.keptScans.mark(MeasureScope.LIKED, listOf("old"))
        world.sets[MeasureScope.LIKED] = listOf(testSong("old"), testSong("new"))
        world.likedIdsState.value = setOf("old", "new")
        val gate = CompletableDeferred<Unit>()
        world.onAnalyse = { if (it == "new") gate.await() }
        assertTrue(world.fullScan.keepUp(MeasureScope.LIKED, listOf("new")))
        until("keep-up analysing") { world.events.contains("analyse:new") }
        world.fullScan.stop()
        assertFalse(world.fullScan.running.value)
        assertNull("no stopped state", world.fullScan.state.value)
        assertNull(world.checkpoints.load(ScanCheckpointStore.FULL_SCAN))
        until("child stopped") { world.analyseSongs.progress.value == null && !world.analyseSongs.running.value }
        assertNull(world.checkpoints.load(ScanCheckpointStore.ANALYSE))
        assertEquals(setOf("old"), world.keptScans.snapshot(MeasureScope.LIKED))
        assertFalse(world.fullScan.listenerBusy())
        gate.complete(Unit)
    }

    @Test fun watcherKeepsNewLikedSongsOnlyAndRunsGentlyWhileMusicPlays() {
        val world = TestScanWorld(scope, settleMs = 20, retryMs = 20)
        setNormalize(world.settings, false)
        setKeepSets(world.settings, true)
        world.keptScans.mark(MeasureScope.LIKED, listOf("old"))
        world.sets[MeasureScope.LIKED] = listOf(testSong("old"), testSong("new1"), testSong("new2"))
        world.likedIdsState.value = setOf("old", "new1", "new2")
        world.playing.value = true
        val gates = listOf("new1", "new2").associateWith { CompletableDeferred<Unit>() }
        world.onAnalyse = { form -> gates[form]?.await() }

        world.keepSetsScanned.watch()
        until("keep-up started with new songs") {
            world.events.any { it == "analyse:new1" || it == "analyse:new2" }
        }
        runBlocking { delay(150) }
        assertEquals("one at a time while music plays", 1, world.events.count { it.startsWith("analyse:new") })
        assertTrue("old wasn't walked", world.events.none { it == "analyse:old" })

        // Paused: the walk expands to its full width and starts the second new song.
        world.playing.value = false
        until("both new songs under way") { world.events.count { it.startsWith("analyse:new") } == 2 }
        gates.values.forEach { it.complete(Unit) }
        until("keep-up finished") { !world.fullScan.running.value && SettingSnapshot.snapshotOf(world) == setOf("old", "new1", "new2") }
        assertTrue(world.events.none { it == "analyse:old" })
    }

    private object SettingSnapshot {
        fun snapshotOf(world: TestScanWorld) = world.keptScans.snapshot(MeasureScope.LIKED)
    }
}
