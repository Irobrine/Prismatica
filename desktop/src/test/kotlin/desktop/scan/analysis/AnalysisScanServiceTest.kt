package desktop.scan.analysis

import com.prism.music.analysis.SongFeatures
import com.prism.music.data.prefs.AnalysisPrefs
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.SongPairSnapshot
import com.prism.music.data.scan.SongsScanSnapshot
import desktop.data.DesktopDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** The desktop analysis walk: pending/dedup/skip, progress, couldn'ts, stop/resume, checkpoints, network/status/count. */
class AnalysisScanServiceTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var database: DesktopDatabase
    private lateinit var store: AnalysisStore
    private lateinit var scope: CoroutineScope
    private val features = SongFeatures(seconds = 180f, lufs = -18f, bpm = 90f, pulseClarity = 0.5f, onsetRate = 2f)

    @Before fun setUp() {
        database = DesktopDatabase.open(File(tmp.newFolder(), "prism.db"))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = AnalysisStore(database.db.analysis(), FakeTaggerModel(false), { AnalysisPrefs(tagger = false) }, scope)
        runBlocking { store.load() }
    }

    @After fun tearDown() {
        scope.cancel()
        database.close()
    }

    private fun record(form: String, song: String, source: String?) {
        store.record(form, source, features, emptyList())
        if (source != null && source != form) store.record(song, null, features, emptyList())
    }

    private fun await(timeoutMs: Long = 5_000, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("timed out waiting", done())
    }

    private fun service(
        online: () -> Boolean = { true },
        width: () -> Int = { 1 },
        measure: suspend (String, String, String?, Boolean, Boolean) -> Unit,
        formOf: (String) -> String = { it },
        playsAtOneLevel: () -> Boolean = { false },
        normalizationReady: (String) -> Boolean = { false },
        skipped: (String) -> Boolean = { false },
        skip: (Collection<String>) -> Unit = {},
        unskipAll: () -> Unit = {},
        forgetFailed: (Collection<String>) -> Unit = {},
        checkpoints: ScanCheckpointStore? = null,
        playing: kotlinx.coroutines.flow.Flow<Boolean> = MutableStateFlow(false),
        reviewCountFlow: kotlinx.coroutines.flow.Flow<Int> = MutableStateFlow(0),
    ) = AnalysisScanService(
        scope, store, measure, formOf = formOf, playsAtOneLevel = playsAtOneLevel,
        normalizationReady = normalizationReady, width = width, online = online,
        skipped = skipped, skip = skip, unskipAll = unskipAll, forgetFailed = forgetFailed,
        checkpoints = checkpoints, playing = playing, reviewCountFlow = reviewCountFlow,
    )

    @Test fun pendingDeduplicatesFormsAndLeavesOutMeasuredAndSkipped() {
        var skipped = setOf("skipMe")
        val s = service(
            measure = { _, _, _, _, _ -> },
            formOf = { if (it == "song2") "form1" else it },
            skipped = { it in skipped },
        )
        val pending = s.pending(listOf("a", "song2", "skipMe"))
        assertEquals(listOf("a" to "a", "form1" to "song2"), pending)
        assertEquals(1, s.kept(listOf("a", "song2", "skipMe")))
        record("a", "a", null)
        assertEquals(listOf("form1" to "song2"), s.pending(listOf("a", "song2", "skipMe")))
        skipped = emptySet()
        assertEquals(0, s.kept(listOf("a", "song2", "skipMe")))
    }

    @Test fun walkCountsProgressListsCouldntAndFinishes() {
        val seenNetwork = java.util.concurrent.atomic.AtomicBoolean(true)
        val seenAnalyse = java.util.concurrent.atomic.AtomicBoolean(false)
        val s = service(
            measure = { form, song, source, network, analyse ->
                seenNetwork.set(network)
                seenAnalyse.set(analyse)
                if (form == "bad") throw IOException("no stream")
                record(form, song, source)
            },
        )
        s.start(listOf("g1" to "g1", "bad" to "bad", "g2" to "g2"), network = true)
        await { !s.running.value && s.status.value == AnalysisStatus.DONE }
        assertTrue(seenNetwork.get())
        assertTrue("analyse=true is passed", seenAnalyse.get())
        assertNull(s.progress.value)
        assertEquals(listOf("bad" to "bad"), s.couldnt.value)
        assertTrue(store.has("g1") && store.has("g2"))
        assertFalse(store.has("bad"))
        assertEquals(2, s.analysedCount.value)
        // A failed song can be kept from being tried again and taken out of couldn't; Scan again puts all back.
        var unskipped = 0
        val s2 = service(measure = { _, _, _, _, _ -> }, skip = {}, unskipAll = { unskipped++ })
        s2.skipFailed("bad", "bad")
        s2.scanAgain()
        assertEquals(1, unskipped)
    }

    @Test fun stopKeepsTheCountAndResumeCarriesOn() {
        val gate = CompletableDeferred<Unit>()
        val started = java.util.concurrent.atomic.AtomicInteger(0)
        val s = service(
            measure = { form, song, source, _, _ ->
                if (form == "s2") {
                    started.set(2)
                    gate.await()
                }
                record(form, song, source)
                if (form == "s1") started.set(1)
            },
        )
        s.start(listOf("s1" to "s1", "s2" to "s2", "s3" to "s3"), network = false)
        await { started.get() == 2 }
        s.stop()
        await { !s.running.value }
        assertEquals(AnalysisStatus.STOPPED, s.status.value)
        assertEquals(1 to 3, s.progress.value)
        assertTrue(store.has("s1"))
        assertFalse(store.has("s2"))
        assertNotNull(s.progress.value)
        gate.complete(Unit)
        s.resume()
        await { !s.running.value && s.status.value == AnalysisStatus.DONE }
        assertNull(s.progress.value)
        assertTrue(store.has("s1") && store.has("s2") && store.has("s3"))
        assertNull(s.couldnt.value)
    }

    @Test fun checkpointSavesStopAndRestoresOnlyRunningWalks() {
        val dir = tmp.newFolder("scan_checkpoints")
        val checkpoints = ScanCheckpointStore(dir)
        val gate = CompletableDeferred<Unit>()
        val s = service(measure = { _, _, _, _, _ -> gate.await() }, checkpoints = checkpoints)
        s.start(listOf("cp1" to "cp1", "cp2" to "cp2"), network = true)
        await { checkpoints.load(ScanCheckpointStore.ANALYSE)?.state == ScanState.RUNNING }
        s.stop()
        await { !s.running.value }
        assertEquals(ScanState.STOPPED, checkpoints.load(ScanCheckpointStore.ANALYSE)?.state)
        assertFalse("a stopped walk isn't restored", service(measure = { _, _, _, _, _ -> }, checkpoints = checkpoints).restoreInterrupted())
        gate.complete(Unit)

        // A process left RUNNING is restored and finishes the pairs still missing.
        val snapshot = SongsScanSnapshot(listOf(SongPairSnapshot("r1", "r1"), SongPairSnapshot("r2", "r2")), cellular = false)
        checkpoints.save(
            ScanCheckpointStore.ANALYSE, ScanState.RUNNING,
            Json.encodeToString(SongsScanSnapshot.serializer(), snapshot), owner = null, runId = "run-1",
        )
        val restored = service(
            measure = { form, song, source, _, _ -> record(form, song, source) },
            checkpoints = checkpoints,
        )
        assertTrue(restored.restoreInterrupted(expectedRunId = "run-1"))
        await { !restored.running.value && restored.status.value == AnalysisStatus.DONE }
        assertTrue(store.has("r1") && store.has("r2"))
        assertEquals(ScanState.DONE, checkpoints.load(ScanCheckpointStore.ANALYSE)?.state)
    }

    @Test fun networkOfflineStatusAndReviewCountFlows() {
        val reviews = MutableStateFlow(4)
        val networks = mutableListOf<Boolean>()
        val offline = service(
            online = { false },
            measure = { _, _, _, network, _ -> networks += network },
            reviewCountFlow = reviews,
        )
        assertFalse(offline.network(false))
        assertFalse(offline.network(true))
        offline.start(listOf("o1" to "o1"), network = offline.network(false))
        await { !offline.running.value && offline.status.value == AnalysisStatus.DONE }
        assertEquals(listOf(false), networks)
        await { offline.reviewCount.value == 4 }
        reviews.value = 1
        await { offline.reviewCount.value == 1 }

        val online = service(online = { true }, measure = { _, _, _, _, _ -> })
        assertTrue(online.network(false))
        assertEquals(AnalysisStatus.IDLE, online.status.value)
        assertNull(online.progress.value)
    }

    @Test fun concurrencyWidthRunsSongsAtOnceInOrder() {
        val active = java.util.concurrent.atomic.AtomicInteger(0)
        val peak = java.util.concurrent.atomic.AtomicInteger(0)
        val s = service(
            width = { 2 },
            measure = { form, song, source, _, _ ->
                val now = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, now) }
                Thread.sleep(60)
                record(form, song, source)
                active.decrementAndGet()
            },
        )
        s.start(listOf("c1" to "c1", "c2" to "c2", "c3" to "c3", "c4" to "c4"), network = false)
        await { !s.running.value && s.status.value == AnalysisStatus.DONE }
        assertTrue("peak $peak", peak.get() >= 2)
        assertTrue(store.has("c1") && store.has("c4"))
    }

    @Test fun concurrentHashMapUseIsSafe() {
        val started = ConcurrentHashMap<String, Boolean>()
        val s = service(measure = { form, song, source, _, _ -> started[form] = true; record(form, song, source) })
        s.start(listOf("m1" to "m1", "m2" to "m2"), network = false)
        await { !s.running.value && s.status.value == AnalysisStatus.DONE }
        assertTrue(started["m1"] == true && started["m2"] == true)
    }

    @Test fun normalizationGateRequiresAReadyFigureWhenPlayingAtOneLevel() {
        record("g", "g", null)
        var oneLevel = false
        var ready = setOf<String>()
        val s = service(
            measure = { _, _, _, _, _ -> },
            playsAtOneLevel = { oneLevel },
            normalizationReady = { it in ready },
        )
        assertTrue("Normalize/Albums off: current analysis is enough", s.pending(listOf("g")).isEmpty())
        // Normalize on (and normalizeAlbums-only both wire the same oneLevel flag) needs the normalization figure.
        oneLevel = true
        assertEquals(listOf("g" to "g"), s.pending(listOf("g")))
        ready = setOf("g")
        assertTrue("analysis current + normalization ready", s.pending(listOf("g")).isEmpty())
        oneLevel = false
        ready = emptySet()
        assertTrue("off again: no figure needed", s.pending(listOf("g")).isEmpty())
    }

    @Test fun gentleWalkThrottlesWhilePlayingAndExpandsWhenPaused() {
        val playing = MutableStateFlow(true)
        val started = java.util.concurrent.CopyOnWriteArrayList<String>()
        val gates = listOf("a", "b", "c", "d").associateWith { CompletableDeferred<Unit>() }
        val s = service(width = { 2 }, playing = playing, measure = { form, song, source, _, _ ->
            started += form
            gates.getValue(form).await()
            record(form, song, source)
        })
        s.start(gates.keys.map { it to it }, network = false, gentle = true)
        await { started == listOf("a") }
        runBlocking { kotlinx.coroutines.delay(100) }
        assertEquals("one while playing", listOf("a"), started)
        gates.getValue("a").complete(Unit)
        await { started == listOf("a", "b") }
        runBlocking { kotlinx.coroutines.delay(100) }
        assertEquals(listOf("a", "b"), started)
        playing.value = false
        await { started == listOf("a", "b", "c") }
        gates.getValue("b").complete(Unit)
        await { started.size == 4 }
        assertEquals("d", started[3])
        gates.getValue("c").complete(Unit)
        gates.getValue("d").complete(Unit)
        await { !s.running.value && s.status.value == AnalysisStatus.DONE }
    }

    @Test fun stopInterruptsABlockingAnalyseAndResumeDoesNotOverlapOldWorkers() {
        val active = java.util.concurrent.atomic.AtomicInteger()
        val maxActive = java.util.concurrent.atomic.AtomicInteger()
        val firstAttempt = java.util.concurrent.atomic.AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val s = service(width = { 1 }, measure = { form, song, source, _, _ ->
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
                record(form, song, source)
            } finally {
                active.decrementAndGet()
            }
        })
        s.start(listOf("a" to "a", "b" to "b"), network = false)
        await { entered.isCompleted }
        s.stop()
        await { !s.running.value }
        assertEquals("underWay reset on stop", 0, s.underWay.value)
        runBlocking { kotlinx.coroutines.delay(100) }
        assertFalse("the stopped worker stored no analysis", store.has("a"))
        assertEquals(0 to 2, s.progress.value)
        s.resume()
        await { !s.running.value && s.status.value == AnalysisStatus.DONE }
        assertTrue(store.has("a") && store.has("b"))
        assertEquals("old worker exited before resume's worker ran", 1, maxActive.get())
    }

    @Test fun formResolutionFilesUnderTheFormAndKeepsTheSongAsSource() {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String, String?>>()
        val s = service(
            measure = { form, song, source, _, _ ->
                seen += Triple(form, song, source)
                record(form, song, source)
            },
            formOf = { if (it == "song") "cover" else it },
        )
        val pairs = s.pending(listOf("song"))
        assertEquals(listOf("cover" to "song"), pairs)
        s.start(pairs, network = false)
        await { !s.running.value && s.status.value == AnalysisStatus.DONE }
        assertEquals(listOf(Triple("cover", "song", "song")), seen.toList())
        assertTrue(store.has("cover") && store.has("song"))
    }

    @Test fun explicitStartAndSkipFailedClearTheFailureWait() {
        val failed = ConcurrentHashMap.newKeySet<String>()
        val s = service(
            measure = measure@{ form, song, source, _, _ ->
                if (form in failed) return@measure
                record(form, song, source)
            },
            forgetFailed = { ids -> failed.removeAll(ids.toSet()) },
        )
        failed += "a"
        s.start(listOf("a" to "a"), network = false)
        await { !s.running.value && s.status.value == AnalysisStatus.DONE }
        assertTrue("explicit start cleared the failure wait", "a" !in failed)
        assertTrue(store.has("a"))
        failed += "b"
        s.skipFailed("b", "b")
        assertTrue("skipFailed cleared the failure wait", "b" !in failed)
    }
}
