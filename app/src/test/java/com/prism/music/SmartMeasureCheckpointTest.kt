package com.prism.music

import com.prism.music.data.SmartMeasure
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.SmartMeasureSnapshot
import com.prism.music.data.scan.scanJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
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

/** Smart playlists' "Measure now": only process-interrupted work comes back; a listener's stop stays stopped. */
class SmartMeasureCheckpointTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @get:Rule val tmp = TemporaryFolder()

    @After fun close() = scope.cancel()

    private fun checkpointStore() = ScanCheckpointStore(tmp.root.resolve("checkpoints"))

    /** Process death: cancel the old scope and wait for it, without calling the runner's cooperative [SmartMeasure.stop]. */
    private fun processDeath(scope: CoroutineScope) = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!check()) delay(5) }
        } catch (e: Throwable) {
            throw AssertionError("$what: it didn't happen", e)
        }
    }

    @Test fun anInterruptedMeasurePassRestoresItsIdsAndCellularChoice() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.SMART_MEASURE
        val oldScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hold = CompletableDeferred<Unit>()
        val before = java.util.concurrent.CopyOnWriteArrayList<String>()
        val after = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Boolean>>()
        val ids = listOf("a", "b", "c")
        try {
            val old = SmartMeasure(
                oldScope,
                { id, _ -> before += id; hold.await() },
                unmetered = { true },
                cellular = { false },
                checkpoints = store,
            )
            assertTrue("the existing return value still says Wi-Fi may fetch", old.start(ids, runId = "smart-run"))
            until("the interrupted pass") { before.size == 1 }
            assertEquals(0 to 3, old.progress.value)
            processDeath(oldScope)

            val saved = store.load(kind)
            assertEquals(ScanState.RUNNING, saved?.state)
            assertEquals("smart-run", saved?.runId)
            val snapshot = scanJson.decodeFromString(SmartMeasureSnapshot.serializer(), saved!!.data)
            assertEquals(ids, snapshot.ids)
            assertFalse(snapshot.cellular)

            val restarted = SmartMeasure(
                scope,
                { id, network -> after += id to network },
                unmetered = { false },
                // A changed setting after restart must not replace the interrupted pass's saved choice.
                cellular = { true },
                checkpoints = store,
            )
            assertFalse(
                "an older run's Stop cannot claim this checkpoint",
                restarted.restoreInterrupted(expectedRunId = "older-smart-run"),
            )
            assertEquals("a refused restore leaves the record untouched", saved, store.load(kind))
            assertFalse(restarted.running.value)
            assertTrue(after.isEmpty())
            assertTrue(restarted.restoreInterrupted(expectedRunId = "smart-run"))
            until("the restored pass") { restarted.progress.value == null && !restarted.running.value }
            assertEquals(listOf("a" to false, "b" to false, "c" to false), after.toList())
            val done = store.load(kind)
            assertEquals("a natural finish leaves a DONE record", ScanState.DONE, done?.state)
            assertEquals("smart-run", done?.runId)
            val doneSnapshot = scanJson.decodeFromString(SmartMeasureSnapshot.serializer(), done!!.data)
            assertEquals(ids, doneSnapshot.ids)
            assertFalse(doneSnapshot.cellular)
        } finally {
            processDeath(oldScope)
        }
    }

    @Test fun aDelayedStopForAnOlderRunCannotStopItsReplacement() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.SMART_MEASURE
        val oldGate = CompletableDeferred<Unit>()
        val replacementGate = CompletableDeferred<Unit>()
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val measure = SmartMeasure(
            scope,
            { id, _ ->
                asked += id
                if (id == "a") oldGate.await() else replacementGate.await()
            },
            unmetered = { false },
            checkpoints = store,
        )
        try {
            measure.start(listOf("a"), runId = "old-smart-run")
            until("the old pass") { asked == listOf("a") }
            assertEquals("old-smart-run", store.load(kind)?.runId)
            measure.stop("old-smart-run")
            assertEquals(ScanState.STOPPED, store.load(kind)?.state)

            measure.start(listOf("b"), runId = "replacement-smart-run")
            until("the replacement") { asked == listOf("a", "b") }
            val replacement = store.load(kind)
            assertEquals(ScanState.RUNNING, replacement?.state)
            assertEquals("replacement-smart-run", replacement?.runId)

            measure.stop("old-smart-run")
            assertTrue("the stale Stop leaves the replacement running", measure.running.value)
            assertEquals(0 to 1, measure.progress.value)
            assertEquals("and leaves its checkpoint untouched", replacement, store.load(kind))

            replacementGate.complete(Unit)
            until("the replacement's end") { measure.progress.value == null && !measure.running.value }
            assertEquals(ScanState.DONE, store.load(kind)?.state)
            assertEquals("replacement-smart-run", store.load(kind)?.runId)
        } finally {
            oldGate.complete(Unit)
            replacementGate.complete(Unit)
        }
    }

    @Test fun aStoppedMeasurePassIsNotRestoredAfterProcessDeath() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.SMART_MEASURE
        val oldScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hold = CompletableDeferred<Unit>()
        val oldAsked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val restoredAsked = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            val old = SmartMeasure(
                oldScope,
                { id, _ -> oldAsked += id; hold.await() },
                unmetered = { false },
                checkpoints = store,
            )
            assertFalse(old.start(listOf("a", "b")))
            until("the stopped pass") { oldAsked.size == 1 }
            old.stop()
            assertEquals("STOPPED is written before cancellation", ScanState.STOPPED, store.load(kind)?.state)
            assertNull(old.progress.value)
            assertFalse(old.running.value)
            processDeath(oldScope)

            val restarted = SmartMeasure(
                scope,
                { id, _ -> restoredAsked += id },
                unmetered = { false },
                checkpoints = store,
            )
            assertFalse(restarted.restoreInterrupted())
            assertTrue(restoredAsked.isEmpty())
            assertNull(restarted.progress.value)
            assertEquals(ScanState.STOPPED, store.load(kind)?.state)
        } finally {
            processDeath(oldScope)
        }
    }

    /** A malformed RUNNING payload is cleared rather than retried on every startup. */
    @Test fun aMalformedRunningSnapshotIsCleared() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.SMART_MEASURE
        store.save(kind, ScanState.RUNNING, "{")
        val measure = SmartMeasure(
            scope,
            { id, _ -> error("a malformed checkpoint must not measure $id") },
            unmetered = { false },
            checkpoints = store,
        )

        assertFalse(measure.restoreInterrupted())
        assertNull(store.load(kind))
        assertFalse(measure.running.value)
    }
}
