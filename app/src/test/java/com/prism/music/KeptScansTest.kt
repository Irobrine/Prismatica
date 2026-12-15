package com.prism.music

import android.app.Application
import android.content.Context
import com.prism.music.data.FullScan
import com.prism.music.data.KeptScans
import com.prism.music.data.MeasureSongs
import com.prism.music.data.scan.FullScanSnapshot
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.SongsScanSnapshot
import com.prism.music.data.scan.scanJson
import com.prism.music.ui.screens.settings.MeasureScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Settings → Scans → Keep sets scanned: which sets are marked as scanned through and with which songs ([KeptScans]),
 * what a keep-up works on, and how a keep-up run of [FullScan] ends — a set marked by a whole scan's end, a keep-up's
 * songs added to its snapshot, and a keep-up that gives way to the listener or is stopped leaving nothing behind.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KeptScansTest {
    private lateinit var c: AppContainer
    private lateinit var scope: CoroutineScope
    private lateinit var scan: FullScan

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(KeptScans.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        c = AppContainer(app)
        listOf(
            ScanCheckpointStore.FULL_SCAN, ScanCheckpointStore.VIDEOS, ScanCheckpointStore.LYRICS,
            ScanCheckpointStore.ANALYSE, ScanCheckpointStore.MEASURE, ScanCheckpointStore.DEDUP,
        ).forEach(c.scanCheckpoints::clear)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scan = FullScan(c, scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        lazyOf(c).closeAfterTest()
    }

    @Test
    fun newSongsAreThoseNotInTheSnapshotInTheSetsOrder() {
        assertEquals(listOf("c", "a"), KeptScans.newSongs(listOf("c", "b", "a", "c"), setOf("b")))
        assertEquals(emptyList<String>(), KeptScans.newSongs(listOf("a", "b"), setOf("a", "b", "gone")))
        assertEquals(setOf("a"), KeptScans.pruned(setOf("a", "gone"), listOf("a", "new")))
    }

    @Test
    fun marksAndSnapshotsAreKeptAcrossARestart() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences(KeptScans.PREFS, Context.MODE_PRIVATE)
        val kept = KeptScans(prefs)
        assertTrue(kept.marked.value.isEmpty())
        // A keep-up of a set never scanned through adds nothing.
        kept.keptUp(MeasureScope.LIKED, listOf("x"))
        assertTrue(kept.snapshot(MeasureScope.LIKED).isEmpty())

        kept.mark(MeasureScope.LIKED, listOf("a", "b"))
        kept.keptUp(MeasureScope.LIKED, listOf("c"))
        // A set not read yet (empty) doesn't empty the snapshot; one read lets go of songs that left.
        kept.prune(MeasureScope.LIKED, emptyList())
        assertEquals(setOf("a", "b", "c"), kept.snapshot(MeasureScope.LIKED))
        kept.prune(MeasureScope.LIKED, listOf("a", "c", "d"))

        val again = KeptScans(prefs)
        assertEquals(setOf(MeasureScope.LIKED), again.marked.value)
        assertTrue(again.isMarked(MeasureScope.LIKED))
        assertFalse(again.isMarked(MeasureScope.LIBRARY))
        assertEquals(setOf("a", "c"), again.snapshot(MeasureScope.LIKED))
        assertEquals(listOf("d"), KeptScans.newSongs(listOf("a", "c", "d"), again.snapshot(MeasureScope.LIKED)))
    }

    @Test
    fun theScanCheckpointCarriesAKeepUpAndOldOnesStillRead() {
        val snapshot = FullScanSnapshot(
            MeasureScope.LIKED.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = true,
            keepUp = true, only = listOf("a", "b"), ids = listOf("a"),
        )
        val json = scanJson.encodeToString(FullScanSnapshot.serializer(), snapshot)
        assertEquals(snapshot, scanJson.decodeFromString(FullScanSnapshot.serializer(), json))
        // Written before Keep sets scanned: no keep-up, no songs, no set as it started.
        val old = scanJson.decodeFromString(
            FullScanSnapshot.serializer(), """{"scope":"PHONE","steps":["ANALYSE"],"at":0,"cellular":false}""",
        )
        assertFalse(old.keepUp)
        assertTrue(old.only.isEmpty())
        assertNull(old.ids)
        val child = scanJson.decodeFromString(SongsScanSnapshot.serializer(), """{"pairs":[{"form":"f","song":"s"}],"cellular":false}""")
        assertFalse(child.gentle)
    }

    @Test
    fun aWholeScanThatFinishesMarksItsSetAsItStarted() = runBlocking {
        setLazy(c, "analyseSongs", doneWork())
        saveFullScan(FullScanSnapshot(MeasureScope.LIKED.name, listOf(FullScan.Step.ANALYSE.name), 0, ids = listOf("a", "b")))

        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { scan.running.first { !it } }

        assertTrue(c.keptScans.isMarked(MeasureScope.LIKED))
        assertEquals(setOf("a", "b"), c.keptScans.snapshot(MeasureScope.LIKED))
    }

    @Test
    fun aKeepUpThatFinishesAddsItsSongsWithoutMarking() = runBlocking {
        setLazy(c, "analyseSongs", doneWork())
        // Not marked: a keep-up's end marks nothing.
        saveFullScan(FullScanSnapshot(MeasureScope.LIKED.name, listOf(FullScan.Step.ANALYSE.name), 0, keepUp = true, only = listOf("new")))
        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { scan.running.first { !it } }
        assertFalse(c.keptScans.isMarked(MeasureScope.LIKED))

        c.keptScans.mark(MeasureScope.LIKED, listOf("old"))
        saveFullScan(FullScanSnapshot(MeasureScope.LIKED.name, listOf(FullScan.Step.ANALYSE.name), 0, keepUp = true, only = listOf("new")))
        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { scan.running.first { !it } }
        assertNull(scan.state.value)
        assertEquals(setOf("old", "new"), c.keptScans.snapshot(MeasureScope.LIKED))
    }

    @Test
    fun aKeepUpWaitsForTheListenersScan() = runBlocking {
        val starts = Channel<String>(Channel.UNLIMITED)
        val work = blockingWork(ScanCheckpointStore.ANALYSE) { form -> starts.send(form) }
        setLazy(c, "analyseSongs", work)
        work.start(listOf("theirs" to "theirs"), network = false)
        assertEquals("theirs", withTimeout(5_000) { starts.receive() })

        assertFalse("refused while the listener's walk runs", scan.keepUp(MeasureScope.LIKED, listOf("new")))
        assertNull(scan.state.value)
        work.stop()
        assertFalse("refused while it is stopped part-way, to carry on", scan.keepUp(MeasureScope.LIKED, listOf("new")))
        assertTrue(work.progress.value != null)
    }

    @Test
    fun aKeepUpGivesWayWhenTheListenerTakesItsStepOver() = runBlocking {
        val starts = Channel<String>(Channel.UNLIMITED)
        val work = blockingWork(ScanCheckpointStore.ANALYSE) { form -> starts.send(form) }
        setLazy(c, "analyseSongs", work)
        c.keptScans.mark(MeasureScope.LIKED, listOf("old"))
        saveFullScan(FullScanSnapshot(MeasureScope.LIKED.name, listOf(FullScan.Step.ANALYSE.name), 0, keepUp = true, only = listOf("new")))
        assertTrue(scan.restoreInterrupted())
        assertEquals("new", withTimeout(5_000) { starts.receive() })
        assertTrue(scan.keepingUp)
        assertTrue(scan.state.value?.keepUp == true)

        // The listener's own walk: theirs runs on, the keep-up lets go of everything and adds nothing.
        work.start(listOf("theirs" to "theirs"), network = false)
        assertEquals("theirs", withTimeout(5_000) { starts.receive() })
        withTimeout(5_000) { scan.running.first { !it } }
        assertNull(scan.state.value)
        assertNull(c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN))
        assertTrue(work.running.value)
        assertEquals(setOf("old"), c.keptScans.snapshot(MeasureScope.LIKED))
        work.stop()
    }

    @Test
    fun aStoppedKeepUpLeavesNothingToCarryOn() = runBlocking {
        val starts = Channel<String>(Channel.UNLIMITED)
        val work = blockingWork(ScanCheckpointStore.ANALYSE) { form -> starts.send(form) }
        setLazy(c, "analyseSongs", work)
        c.keptScans.mark(MeasureScope.LIKED, listOf("old"))
        saveFullScan(FullScanSnapshot(MeasureScope.LIKED.name, listOf(FullScan.Step.ANALYSE.name), 0, keepUp = true, only = listOf("new")))
        assertTrue(scan.restoreInterrupted())
        assertEquals("new", withTimeout(5_000) { starts.receive() })

        scan.stop()
        assertFalse(scan.running.value)
        assertNull("no \"stopped at step\" holding the row", scan.state.value)
        assertNull(c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN))
        assertNull("Analyse now has no stopped count to carry on", work.progress.value)
        assertNull(c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE))
        assertEquals(setOf("old"), c.keptScans.snapshot(MeasureScope.LIKED))
        // Free for the next keep-up.
        assertFalse(scan.listenerBusy())
    }

    @Test
    fun gentleWalkThrottlesToOneWhilePlayingAndExpandsWhenPaused() = runBlocking {
        val playing = MutableStateFlow(true)
        val started = Channel<String>(Channel.UNLIMITED)
        val gates = listOf("a", "b", "c", "d", "e").associateWith { CompletableDeferred<Unit>() }
        val work = MeasureSongs(
            scope,
            measure = { form, _, _ ->
                started.send(form)
                gates.getValue(form).await()
            },
            measured = { _, _ -> false },
            formOf = { it },
            width = { 3 },
            unmetered = { true },
            playing = playing,
        )
        work.start(gates.keys.map { it to it }, network = false, gentle = true)

        // While playing, only 1 song starts at a time.
        assertEquals("a", withTimeout(5_000) { started.receive() })
        assertNull("extra workers wait while music plays", withTimeoutOrNull(150) { started.receive() })
        assertEquals(1, work.underWay.value)

        // Finishing the first song starts the next, still 1 at a time.
        gates.getValue("a").complete(Unit)
        assertEquals("b", withTimeout(5_000) { started.receive() })
        assertNull("still 1 at a time while playing", withTimeoutOrNull(150) { started.receive() })

        // Pausing music dynamically expands concurrency back to full width (3).
        playing.value = false
        val expanded = setOf(
            withTimeout(5_000) { started.receive() },
            withTimeout(5_000) { started.receive() },
        )
        assertEquals(setOf("c", "d"), expanded)
        withTimeout(5_000) { work.underWay.first { it == 3 } }

        // Resuming music throttles back down and the walk still finishes cleanly while playing.
        playing.value = true
        gates.getValue("b").complete(Unit)
        gates.getValue("c").complete(Unit)
        gates.getValue("d").complete(Unit)
        assertEquals("e", withTimeout(5_000) { started.receive() })
        gates.getValue("e").complete(Unit)
        withTimeout(5_000) { work.running.first { !it } }
        assertFalse(work.running.value)
    }

    @Test
    fun wholeScanOnMobileDataWithUnscannedStreamsDoesNotMarkSet() = runBlocking {
        c.db.songs().upsert(
            com.prism.music.data.db.SongEntity(
                id = "a", title = "A", artistName = "Artist", artistId = null,
                albumTitle = null, albumId = null, durationSec = 180, thumbnail = null, liked = true,
            ),
        )
        withTimeout(5_000) { c.library.likedIds.first { "a" in it } }
        setLazy(c, "analyseSongs", failingWork(unmetered = false))
        saveFullScan(FullScanSnapshot(MeasureScope.LIKED.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false, ids = listOf("a")))
        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { scan.running.first { !it } }
        assertFalse("metered scan with unscanned streams must not mark set", c.keptScans.isMarked(MeasureScope.LIKED))

        // On Wi-Fi, a broken stream in couldnt still marks the set so Keep sets scanned won't loop forever.
        setLazy(c, "analyseSongs", failingWork(unmetered = true))
        saveFullScan(FullScanSnapshot(MeasureScope.LIKED.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false, ids = listOf("a")))
        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { scan.running.first { !it } }
        assertTrue(c.keptScans.isMarked(MeasureScope.LIKED))
    }

    @Test
    fun keepUpOnMobileDataWithUnscannedStreamsDoesNotSnapshotThem() = runBlocking {
        c.keptScans.mark(MeasureScope.LIKED, listOf("old"))
        setLazy(c, "analyseSongs", failingWork(unmetered = false))
        saveFullScan(FullScanSnapshot(MeasureScope.LIKED.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false, keepUp = true, only = listOf("new")))
        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { scan.running.first { !it } }
        assertEquals("unscanned stream on mobile data stays out of snapshot", setOf("old"), c.keptScans.snapshot(MeasureScope.LIKED))

        // Once on Wi-Fi, the keep-up advances the snapshot.
        setLazy(c, "analyseSongs", failingWork(unmetered = true))
        saveFullScan(FullScanSnapshot(MeasureScope.LIKED.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false, keepUp = true, only = listOf("new")))
        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { scan.running.first { !it } }
        assertEquals(setOf("old", "new"), c.keptScans.snapshot(MeasureScope.LIKED))
    }

    /** An analysis where every song fails to measure (leaves [MeasureSongs.couldnt] non-empty). */
    private fun failingWork(unmetered: Boolean) = MeasureSongs(
        scope,
        measure = { _, _, _ -> },
        measured = { _, _ -> false },
        formOf = { it },
        unmetered = { unmetered },
        checkpoints = c.scanCheckpoints,
        checkpointKind = ScanCheckpointStore.ANALYSE,
    )

    /** An analysis with nothing left to do: every song counts as analysed. */
    private fun doneWork() = MeasureSongs(
        scope,
        measure = { _, _, _ -> },
        measured = { _, _ -> true },
        formOf = { it },
        unmetered = { false },
        checkpoints = c.scanCheckpoints,
        checkpointKind = ScanCheckpointStore.ANALYSE,
    )

    private fun blockingWork(kind: String, onStart: suspend (form: String) -> Unit): MeasureSongs = MeasureSongs(
        scope,
        measure = { form, _, _ ->
            onStart(form)
            awaitCancellation()
        },
        measured = { _, _ -> false },
        formOf = { it },
        unmetered = { false },
        checkpoints = c.scanCheckpoints,
        checkpointKind = kind,
    )

    private fun saveFullScan(snapshot: FullScanSnapshot) {
        c.scanCheckpoints.save(
            ScanCheckpointStore.FULL_SCAN, ScanState.RUNNING,
            scanJson.encodeToString(FullScanSnapshot.serializer(), snapshot), runId = ScanCheckpointStore.newRunId(),
        )
    }

    private fun setLazy(instance: Any, property: String, value: Any) {
        val field = instance.javaClass.getDeclaredField("$property\$delegate").apply { isAccessible = true }
        field.set(instance, lazy { value })
    }
}
