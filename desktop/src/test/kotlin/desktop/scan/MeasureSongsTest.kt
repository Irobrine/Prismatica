package desktop.scan

import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.SongsScanSnapshot
import com.prism.music.data.scan.scanJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Desktop MeasureSongs: pending forms, width, progress, stop/resume, couldnt/skip, gentle and checkpoints. */
class MeasureSongsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @get:Rule val tmp = TemporaryFolder()

    private val measuredNow = ConcurrentHashMap.newKeySet<String>()
    private val versions = mutableMapOf<String, String>()
    private val asked = CopyOnWriteArrayList<Triple<String, String?, Boolean>>()

    @After fun close() = scope.cancel()

    private fun engine(
        width: () -> Int = { 1 },
        measure: suspend (String, String?, Boolean) -> Unit = { form, source, _ -> asked += Triple(form, source, false); measuredNow += form },
        measured: (String, String) -> Boolean = { form, _ -> form in measuredNow },
        skipped: (String) -> Boolean = { false },
        skip: (Collection<String>) -> Unit = {},
        unskipAll: () -> Unit = {},
        forgetFailed: (Collection<String>) -> Unit = {},
        checkpoints: ScanCheckpointStore? = null,
        kind: String? = null,
        playing: kotlinx.coroutines.flow.Flow<Boolean> = MutableStateFlow(false),
    ) = MeasureSongs(
        scope, measure, measured, { versions[it] ?: it }, width = width, unmetered = { true },
        skipped = skipped, skip = skip, unskipAll = unskipAll, forgetFailed = forgetFailed,
        checkpoints = checkpoints, checkpointKind = kind, playing = playing,
    )

    @Test fun eachSongIsMeasuredAsItsFormOnceAndCounted() {
        versions["picked"] = "cover"
        val e = engine()
        val pairs = e.pending(listOf("a", "picked", "b", "a"))
        assertEquals(listOf("a" to "a", "cover" to "picked", "b" to "b"), pairs)
        e.start(pairs, network = false)
        until("the walk") { e.progress.value == null && !e.running.value }
        assertEquals(listOf("a" to null, "cover" to "picked", "b" to null), asked.map { it.first to it.second })
    }

    @Test fun measuredFormsAreLeftOutAndProgressMovesOnlyWhenDone() {
        measuredNow += "b"
        versions["a"] = "b"
        val e = engine()
        assertEquals("a plays as b (measured)", emptyList<Pair<String, String>>(), e.pending(listOf("a", "b")))
        assertEquals(listOf("c" to "c"), e.pending(listOf("c", "c")))

        val gates = List(3) { CompletableDeferred<Unit>() }
        val at = AtomicInteger()
        val w = engine(width = { 2 }, measure = { form, _, _ ->
            asked += Triple(form, null, false)
            gates[at.getAndIncrement()].await()
            measuredNow += form
        })
        w.start(listOf("a" to "a", "b" to "b", "c" to "c"), network = false)
        until("two under way") { asked.size == 2 }
        assertEquals(0 to 3, w.progress.value)
        assertEquals(2, w.underWay.value)
        gates[0].complete(Unit)
        until("one counted") { w.progress.value == (1 to 3) }
        gates[1].complete(Unit)
        gates[2].complete(Unit)
        until("end") { w.progress.value == null && !w.running.value }
        assertEquals(setOf("a", "b", "c"), measuredNow)
    }

    @Test fun stopKeepsCountAndResumeOnlyWalksWhatIsLeft() {
        val gate = CompletableDeferred<Unit>()
        val e = engine(measure = { form, _, _ ->
            asked += Triple(form, null, false)
            if (form == "b") gate.await()
            measuredNow += form
        })
        e.start(listOf("a" to "a", "b" to "b", "c" to "c"), network = false)
        until("second under way") { asked.map { it.first } == listOf("a", "b") }
        assertEquals(1 to 3, e.progress.value)
        e.stop()
        until("stopped") { !e.running.value }
        assertEquals(1 to 3, e.progress.value)
        gate.complete(Unit)
        e.resume()
        until("rest") { e.progress.value == null && !e.running.value && asked.map { it.first } == listOf("a", "b", "b", "c") }
        assertEquals(1, asked.count { it.first == "a" })
    }

    @Test fun couldntIsReportedAndSkippedSongsLeaveWorkUntilScanAgain() {
        val kept = ConcurrentHashMap.newKeySet<String>()
        val e = engine(
            measure = { form, _, _ -> asked += Triple(form, null, false) },
            measured = { form, _ -> form in measuredNow },
            skipped = { it in kept }, skip = { kept += it }, unskipAll = { kept.clear() },
        )
        e.start(listOf("a" to "a"), network = false)
        until("walk") { e.progress.value == null && !e.running.value }
        assertEquals(listOf("a" to "a"), e.couldnt.value)
        assertEquals(1, e.pending(listOf("a")).size)
        e.skipFailed("a", "a")
        assertNull(e.couldnt.value)
        assertTrue(e.pending(listOf("a")).isEmpty())
        assertEquals(1, e.kept(listOf("a")))
        e.scanAgain()
        assertEquals(1, e.pending(listOf("a")).size)
    }

    @Test fun gentleWalkThrottlesWhilePlayingAndExpandsWhenPaused() {
        val playing = MutableStateFlow(true)
        val started = CopyOnWriteArrayList<String>()
        val gates = listOf("a", "b", "c", "d").associateWith { CompletableDeferred<Unit>() }
        val e = engine(width = { 2 }, playing = playing, measure = { form, _, _ ->
            started += form
            gates.getValue(form).await()
            measuredNow += form
        })
        e.start(gates.keys.map { it to it }, network = false, gentle = true)
        until("first") { started == listOf("a") }
        runBlocking { delay(100) }
        assertEquals("one while playing", listOf("a"), started)
        gates.getValue("a").complete(Unit)
        until("second") { started == listOf("a", "b") }
        runBlocking { delay(100) }
        assertEquals(listOf("a", "b"), started)
        playing.value = false
        // Width 2: the waiting worker takes c while b is still held; d starts once b finishes.
        until("second worker active") { started == listOf("a", "b", "c") }
        gates.getValue("b").complete(Unit)
        until("fourth under way") { started.size == 4 }
        assertEquals("d", started[3])
        gates.getValue("c").complete(Unit)
        gates.getValue("d").complete(Unit)
        until("end") { e.progress.value == null && !e.running.value }
    }

    @Test fun networkIsOnlineOrCellularAndInterruptedWalkRestoresOnlyRemaining() {
        val e = engine()
        assertTrue(e.network(cellular = false))
        val store = ScanCheckpointStore(tmp.root.resolve("checkpoints"))
        val runId = ScanCheckpointStore.newRunId()
        store.save(
            ScanCheckpointStore.MEASURE, ScanState.RUNNING,
            scanJson.encodeToString(SongsScanSnapshot.serializer(), SongsScanSnapshot(
                listOf(com.prism.music.data.scan.SongPairSnapshot("a", "a"), com.prism.music.data.scan.SongPairSnapshot("b", "b")),
                cellular = false,
            )),
            runId = runId,
        )
        measuredNow += "a"
        val restored = engine(checkpoints = store, kind = ScanCheckpointStore.MEASURE)
        assertTrue(restored.restoreInterrupted())
        until("restored walk") { restored.progress.value == null && !restored.running.value }
        assertEquals(listOf("b"), asked.map { it.first })
        assertFalse("nothing left is not restored", restored.restoreInterrupted())
    }

    @Test fun stoppingWhileHeldDoesNotCountTheSongUnderWay() {
        val hold = CompletableDeferred<Unit>()
        val entered = AtomicInteger()
        val e = engine(measure = { form, _, _ -> entered.incrementAndGet(); hold.await(); measuredNow += form })
        e.start(listOf("a" to "a", "b" to "b"), network = false)
        until("under way") { entered.get() == 1 }
        e.stop()
        until("stopped") { !e.running.value }
        runBlocking { delay(50) }
        assertEquals(0 to 2, e.progress.value)
        hold.complete(Unit)
        assertTrue("nothing counted", measuredNow.isEmpty())
    }

    @Test fun explicitRetryAndSkipClearTheScannerFailureWait() {
        val failed = ConcurrentHashMap.newKeySet<String>()
        val attempts = AtomicInteger()
        val e = engine(
            measure = measure@{ form, _, _ ->
                if (form in failed) return@measure
                if (attempts.incrementAndGet() == 1) {
                    failed += form
                    throw java.io.IOException("temporary")
                }
                asked += Triple(form, null, false)
                measuredNow += form
            },
            forgetFailed = { ids -> failed.removeAll(ids.toSet()) },
        )
        e.start(listOf("a" to "a"), network = false)
        until("first walk") { e.progress.value == null && !e.running.value }
        assertEquals(listOf("a" to "a"), e.couldnt.value)
        assertTrue("a" in failed)
        // An explicit walk (Try again / start) clears the failure wait first, so it measures at once.
        e.start(listOf("a" to "a"), network = false)
        until("retry walk") { e.progress.value == null && !e.running.value }
        assertTrue("measured on retry", "a" in measuredNow)
        assertNull(e.couldnt.value)
        // skipFailed clears the wait too.
        failed += "b"
        e.skipFailed("b", "b")
        assertTrue("b" !in failed)
    }

    @Test fun stopInterruptsABlockingMeasureAndResumeDoesNotOverlapOldWorkers() {
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val firstAttempt = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val e = engine(width = { 1 }, measure = { form, _, _ ->
            val n = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, n) }
            try {
                if (form == "a" && firstAttempt.compareAndSet(true, false)) {
                    entered.complete(Unit)
                    while (true) {
                        try { Thread.sleep(1000) } catch (ex: InterruptedException) { throw ex }
                    }
                }
                Thread.sleep(20)
                measuredNow += form
            } finally {
                active.decrementAndGet()
            }
        })
        e.start(listOf("a" to "a", "b" to "b"), network = false)
        until("a blocking") { entered.isCompleted }
        e.stop()
        until("stopped") { !e.running.value }
        assertEquals("underWay reset on stop", 0, e.underWay.value)
        runBlocking { delay(100) }
        assertTrue("the stopped worker stored nothing", "a" !in measuredNow)
        assertEquals(0 to 2, e.progress.value)
        e.resume()
        until("resume finished") { e.progress.value == null && !e.running.value }
        assertTrue(measuredNow.containsAll(listOf("a", "b")))
        assertEquals("old worker exited before resume's worker ran", 1, maxActive.get())
    }
}
