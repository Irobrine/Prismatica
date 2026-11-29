package com.prism.music

import com.prism.music.data.MeasureSongs
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.SongsScanSnapshot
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Settings → Sound & quality's "Measure songs now" (1.1.3, [MeasureSongs]): a set of songs through the whole-song scan,
 * one at a time, counting the ones it has walked; a stop measures nothing more and keeps its count, and being carried on
 * from there measures only what's left; the songs a walk is made of are each song's form (the recording that actually
 * plays), once each, minus what's measured already; and whether songs not on the phone may be fetched is the network's
 * and the listener's setting's together.
 */
class MeasureSongsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @get:Rule val tmp = TemporaryFolder()

    /** The forms measured so far, by the current scan (as [com.prism.music.playback.MixTempo.loudnessCurrent] has it). */
    private val measuredNow = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The recording each song plays as, where that isn't the song itself (a version picked for it). */
    private val versions = mutableMapOf<String, String>()

    /**
     * What the walk asked for: the form, the song it plays for, and whether it could use the network. A copy-on-write
     * list: the walk adds to it on its own threads while a test reads and iterates it, which a synchronized list does
     * not make safe for an iterator.
     */
    private val asked = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String?, Boolean>>()

    @After fun close() = scope.cancel()

    private fun engine(
        scope: CoroutineScope = this.scope,
        metered: Boolean = false,
        width: () -> Int = { 1 },
        measure: suspend (String, String?, Boolean) -> Unit = { form, song, network -> asked += Triple(form, song, network); measuredNow += form },
        measured: (String, String) -> Boolean = { form, _ -> form in measuredNow },
        checkpoints: ScanCheckpointStore? = null,
        checkpointKind: String? = null,
    ) = MeasureSongs(
        scope,
        measure,
        measured,
        { versions[it] ?: it },
        width = width,
        unmetered = { !metered },
        checkpoints = checkpoints,
        checkpointKind = checkpointKind,
    )

    private fun checkpointStore() = ScanCheckpointStore(tmp.root.resolve("checkpoints"))

    /** Process death: cancel the old scope and wait for it, without calling the runner's cooperative [MeasureSongs.stop]. */
    private fun processDeath(scope: CoroutineScope) = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    /** Waits for [check] to hold (the walk runs on threads of its own), failing with what was waited for instead of hanging. */
    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!check()) delay(5) }
        } catch (e: Throwable) {
            throw AssertionError("$what: it didn't happen", e)
        }
    }

    /** Each song is asked for as its own form, and the song it plays for is carried only where that's another id. */
    @Test fun everySongIsMeasuredAsTheRecordingThatPlays() {
        versions["picked"] = "cover"
        val e = engine()
        val pairs = e.pending(listOf("a", "picked", "b"))
        assertEquals(listOf("a" to "a", "cover" to "picked", "b" to "b"), pairs)
        e.start(pairs, network = false)
        until("the walk") { e.progress.value == null && asked.size == 3 }
        assertEquals(
            "a form that is its own song carries no source (null), and every one is asked for with the network it was given",
            listOf(Triple("a", null, false), Triple("cover", "picked", false), Triple("b", null, false)), asked.toList(),
        )
    }

    /** What's measured with the current scan isn't work: it's left out of the pairs, and one form is one scan. */
    @Test fun measuredFormsAndRepeatsAreLeftOut() {
        measuredNow += "b"
        measuredNow += "cover"
        versions["a"] = "cover"
        val e = engine()
        assertEquals("'a' plays as 'cover', which is measured, and 'b' is", listOf("c" to "c"), e.pending(listOf("a", "b", "c", "c")))
        assertEquals(emptyList<Pair<String, String>>(), e.pending(emptyList()))
    }

    /**
     * A song that plays as another recording's form is still work while its *own* analysis is from an older version: the
     * form being analysed says nothing about the row the song's page shows, so both count.
     */
    @Test fun aSongsOwnAnalysisCountsEvenWhenItsFormIsCurrent() {
        versions["a"] = "cover"
        val current = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val e = MeasureSongs(
            scope,
            { form, song, _ -> asked += Triple(form, song, false); current += form; current += song!! },
            { form, song -> form in current && song in current },
            { versions[it] ?: it },
            unmetered = { false },
        )
        // The form is analysed (a newer version of the recording) but the song's own row isn't.
        current += "cover"
        assertEquals("the song's own analysis is work too", listOf("cover" to "a"), e.pending(listOf("a")))
        e.start(e.pending(listOf("a")), network = false)
        until("the walk") { e.progress.value == null && !e.running.value }
        assertEquals(listOf(Triple("cover", "a", false)), asked.toList())
        assertEquals("and both are current now", emptyList<Pair<String, String>>(), e.pending(listOf("a")))
    }

    /** One at a time, and the count is what has been walked: 0 of 3 while the first is measured, 3 of 3 at the end. */
    @Test fun itWalksOneAtATimeAndCountsThem() {
        val gates = List(3) { CompletableDeferred<Unit>() }
        val at = AtomicInteger()
        val e = engine(measure = { form, _, _ -> asked += Triple(form, null, false); gates[at.getAndIncrement()].await() })
        e.start(listOf("a" to "a", "b" to "b", "c" to "c"), network = false)
        // The count is 0 of 3 before the first scan starts (the row says so at once): wait for the scan itself too.
        until("the first song") { e.progress.value == (0 to 3) && asked.size == 1 }
        assertEquals("only the first is asked for", listOf("a"), asked.map { it.first })
        gates[0].complete(Unit)
        until("the second song") { e.progress.value == (1 to 3) && asked.size == 2 }
        assertEquals(listOf("a", "b"), asked.map { it.first })
        gates[1].complete(Unit)
        until("the third song") { e.progress.value == (2 to 3) && asked.size == 3 }
        gates[2].complete(Unit)
        until("the end") { e.progress.value == null }
        assertEquals(listOf("a", "b", "c"), asked.map { it.first })
    }

    /**
     * On a phone that can spare the cores a walk measures two songs at once ([MeasureSongs]'s `width`): one decodes
     * while the other is analysed. The count is still songs walked — a song counts when its scan has finished, never
     * when it starts — so it can't run ahead of the work done.
     */
    @Test fun twoAtOnceWhereThePhoneCanSpareThem() {
        val gates = List(4) { CompletableDeferred<Unit>() }
        val at = AtomicInteger()
        val inside = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val most = AtomicInteger()
        val e = engine(width = { 2 }, measure = { form, _, _ ->
            asked += Triple(form, null, false)
            inside += form
            most.set(maxOf(most.get(), inside.size))
            gates[at.getAndIncrement()].await()
            inside -= form
            measuredNow += form
        })
        e.start(listOf("a" to "a", "b" to "b", "c" to "c", "d" to "d"), network = false)
        until("two songs at once") { asked.size == 2 }
        assertEquals("nothing is counted until a scan has finished", 0 to 4, e.progress.value)
        gates[0].complete(Unit)
        until("the first counted and the third under way") { e.progress.value == (1 to 4) && asked.size == 3 }
        assertEquals("never more than two", 2, most.get())
        gates[1].complete(Unit)
        gates[2].complete(Unit)
        gates[3].complete(Unit)
        until("the end") { e.progress.value == null }
        assertEquals(listOf("a", "b", "c", "d"), asked.map { it.first }.sorted())
        assertEquals("each song was scanned once", 4, asked.size)
    }


    /**
     * Stopped with two songs under way: neither counts, nothing after them starts, and the count stays where it was so
     * the row can carry on (a resumed walk recomputes what's left from what's measured, not from this count).
     */
    @Test
    fun stoppingTwoAtOnceCountsNeitherAndStartsNothingMore() {
        val hold = CompletableDeferred<Unit>()
        val entered = AtomicInteger()
        val e = engine(width = { 2 }, measure = { form, _, _ -> asked += Triple(form, null, false); entered.incrementAndGet(); hold.await() })
        e.start(listOf("a" to "a", "b" to "b", "c" to "c", "d" to "d"), network = false)
        until("both under way") { entered.get() == 2 }
        assertEquals(0 to 4, e.progress.value)
        e.stop()
        until("the walk to end") { !e.running.value }
        assertEquals("neither of the two counted", 0 to 4, e.progress.value)
        runBlocking { delay(50) }
        assertEquals("and nothing after them", 2, entered.get())
        hold.complete(Unit)
    }

    /**
     * Stopped part-way: the song being measured is cancelled, nothing after it is measured, and the count it got to is
     * kept — not cleared — so the row can carry on from there rather than start the set over.
     */
    @Test fun stoppingItKeepsTheCountAndMeasuresNothingMore() {
        val gate = CompletableDeferred<Unit>()
        val entered = AtomicInteger()
        val e = engine(measure = { form, _, _ -> asked += Triple(form, null, false); if (entered.incrementAndGet() == 1) gate.await(); measuredNow += form })
        e.start(listOf("a" to "a", "b" to "b", "c" to "c", "d" to "d"), network = false)
        until("the first song") { entered.get() == 1 }
        assertEquals(0 to 4, e.progress.value)
        assertTrue(e.running.value)
        e.stop()
        until("the walk to end") { !e.running.value }
        assertEquals("its count stays where it got to", 0 to 4, e.progress.value)
        assertEquals("the one being measured was cancelled inside the scan", 1, entered.get())
        runBlocking { delay(50) }
        assertEquals("and no song after it", 1, entered.get())
        assertFalse("nothing it walked was counted measured", "a" in measuredNow)
    }

    /**
     * Carried on after a stop ([MeasureSongs.resume]), a walk measures only what's left — the finished song never
     * again — and its count runs on from where it stopped: 1 of 3 at the stop, then on to the end.
     */
    @Test fun aStoppedWalkCarriesOnWhereItStopped() {
        val gate = CompletableDeferred<Unit>()
        val e = engine(measure = { form, _, _ -> asked += Triple(form, null, false); if (form == "b") gate.await(); measuredNow += form })
        e.start(listOf("a" to "a", "b" to "b", "c" to "c"), network = false)
        until("the second song") { asked.map { it.first } == listOf("a", "b") }
        assertEquals("the first finished, the second is under way", 1 to 3, e.progress.value)
        e.stop()
        until("the walk to end") { !e.running.value }
        assertEquals("its count stays at what finished", 1 to 3, e.progress.value)
        gate.complete(Unit)
        e.resume()
        until("the rest") { e.progress.value == null && asked.map { it.first } == listOf("a", "b", "b", "c") }
        assertFalse("the finished first song is never walked again", asked.count { it.first == "a" } > 1)
    }

    /** A second tap stops the walk running and starts its own: two walks never count at once. */
    @Test fun aSecondStartTakesOver() {
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val e = engine(measure = { form, _, _ -> if (form == "a" || form == "b") first.await() else second.await() })
        e.start(listOf("a" to "a", "b" to "b"), network = false)
        until("the first walk") { e.progress.value == (0 to 2) && e.running.value }
        e.start(listOf("c" to "c", "d" to "d", "e" to "e"), network = false)
        until("the newer walk's count at once") { e.progress.value == (0 to 3) }
        second.complete(Unit)
        until("its end") { e.progress.value == null && !e.running.value }
        assertFalse("the first walk was stopped, not waited for", first.isCompleted)
    }

    /**
     * A song the scan couldn't measure (a stream that can't play, no network for it) is still work: the walk says what it
     * couldn't measure instead of finishing as though it had done it, and a song kept from being scanned leaves the count
     * and the report, until [MeasureSongs.scanAgain] lets it back.
     */
    @Test fun whatCouldntBeMeasuredIsSaidAndCanBeKeptFromBeingScanned() {
        val kept = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val e = MeasureSongs(
            scope,
            // The scan runs but leaves no figure: a stream that can't play, say.
            { form, _, _ -> asked += Triple(form, null, false) },
            { form, _ -> form in measuredNow },
            { versions[it] ?: it },
            unmetered = { false },
            skipped = { it in kept },
            skip = { ids -> kept += ids },
            unskipAll = { kept.clear() },
        )
        assertEquals(listOf("a" to "a"), e.pending(listOf("a")))
        e.start(listOf("a" to "a"), network = false)
        until("the walk") { e.progress.value == null && !e.running.value }
        assertEquals("it says what it couldn't measure", listOf("a" to "a"), e.couldnt.value)
        assertEquals("and it's still the work left", 1, e.pending(listOf("a")).size)
        // Kept from being scanned: out of the work and out of the report.
        e.skipFailed("a", "a")
        assertEquals(setOf("a"), kept)
        assertNull(e.couldnt.value)
        assertEquals("not work any more", emptyList<Pair<String, String>>(), e.pending(listOf("a")))
        assertEquals("and counted as kept", 1, e.kept(listOf("a")))
        // Let back: the work is there again.
        e.scanAgain()
        assertEquals(1, e.pending(listOf("a")).size)
        assertEquals(0, e.kept(listOf("a")))
    }

    /** Songs not on the phone are fetched on an unmetered network, or with mobile data allowed for measuring. */
    @Test fun theNetworkIsTheUnmeteredOneOrTheListenersSetting() {
        assertTrue("on Wi-Fi", engine(metered = false).network(cellular = false))
        assertFalse("on mobile data, not allowed", engine(metered = true).network(cellular = false))
        assertTrue("on mobile data, allowed", engine(metered = true).network(cellular = true))

        val e = engine(metered = true)
        val network = e.network(cellular = false)
        e.start(e.pending(listOf("a")), network)
        until("the walk") { e.progress.value == null && asked.isNotEmpty() }
        assertEquals("a metered network with it off: nothing is fetched", false, asked[0].third)
    }

    /** Process death after one song: the RUNNING record brings back only the two that haven't been measured. */
    @Test fun anInterruptedWalkRestoresOnlyRemainingWork() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.MEASURE
        val oldScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hold = CompletableDeferred<Unit>()
        val restoredGate = CompletableDeferred<Unit>()
        val before = java.util.concurrent.CopyOnWriteArrayList<String>()
        val after = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String?, Boolean>>()
        val pairs = listOf("a" to "a", "b" to "b", "c" to "c")
        try {
            val old = engine(
                scope = oldScope,
                metered = true,
                measure = { form, _, _ ->
                    before += form
                    if (form == "a") measuredNow += form else hold.await()
                },
                checkpoints = store,
                checkpointKind = kind,
            )
            old.start(
                pairs, network = false, owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = "measure-run",
            )
            until("one measured and the next under way") { before == listOf("a", "b") }
            assertEquals(1 to 3, old.progress.value)
            processDeath(oldScope)

            val saved = store.load(kind)
            assertEquals(ScanState.RUNNING, saved?.state)
            assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, saved?.owner)
            assertEquals("measure-run", saved?.runId)
            val snapshot = scanJson.decodeFromString(SongsScanSnapshot.serializer(), saved!!.data)
            assertEquals("the original set is durable", pairs, snapshot.pairs.map { it.form to it.song })

            val restarted = engine(
                metered = true,
                measure = { form, song, network ->
                    after += Triple(form, song, network)
                    if (form == "b") restoredGate.await()
                    measuredNow += form
                },
                checkpoints = store,
                checkpointKind = kind,
            )
            assertFalse("a standalone restore cannot take a FullScan child", restarted.restoreInterrupted())
            assertFalse(
                "a Stop from an older run cannot claim this checkpoint",
                restarted.restoreInterrupted(
                    expectedOwner = ScanCheckpointStore.OWNER_FULL_SCAN,
                    expectedRunId = "older-measure-run",
                ),
            )
            assertEquals("a refused restore leaves the record untouched", saved, store.load(kind))
            assertFalse(restarted.running.value)
            assertTrue(after.isEmpty())
            assertTrue(
                restarted.restoreInterrupted(
                    expectedOwner = ScanCheckpointStore.OWNER_FULL_SCAN,
                    expectedRunId = "measure-run",
                ),
            )
            until("the restored walk's first remaining song") { after.size == 1 }
            assertEquals("it counts from the work already done", 1 to 3, restarted.progress.value)
            restoredGate.complete(Unit)
            until("the restored walk's end") { restarted.progress.value == null && !restarted.running.value }
            assertEquals(
                listOf(Triple("b", null, false), Triple("c", null, false)),
                after.toList(),
            )
            val done = store.load(kind)
            assertEquals("a natural finish leaves a DONE child record", ScanState.DONE, done?.state)
            assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, done?.owner)
            assertEquals("measure-run", done?.runId)
            assertEquals(pairs, scanJson.decodeFromString(SongsScanSnapshot.serializer(), done!!.data).pairs.map { it.form to it.song })
        } finally {
            processDeath(oldScope)
        }
    }

    /** A listener's stop is durable too: cancelling the process afterwards must not turn it into an interrupted walk. */
    @Test fun aStoppedWalkIsNotRestoredAfterProcessDeath() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.MEASURE
        val oldScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hold = CompletableDeferred<Unit>()
        val oldAsked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val restoredAsked = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            val old = engine(
                scope = oldScope,
                measure = { form, _, _ -> oldAsked += form; hold.await() },
                checkpoints = store,
                checkpointKind = kind,
            )
            old.start(listOf("a" to "a", "b" to "b"), network = false)
            until("the stopped walk's first song") { oldAsked.size == 1 }
            old.stop()
            assertEquals("STOPPED is written before cancellation", ScanState.STOPPED, store.load(kind)?.state)
            assertFalse(old.running.value)
            processDeath(oldScope)

            val restarted = engine(
                measure = { form, _, _ -> restoredAsked += form },
                checkpoints = store,
                checkpointKind = kind,
            )
            assertFalse(restarted.restoreInterrupted())
            assertTrue(restoredAsked.isEmpty())
            assertNull(restarted.progress.value)
            assertEquals(ScanState.STOPPED, store.load(kind)?.state)
        } finally {
            processDeath(oldScope)
        }
    }

    /** Wi-Fi with mobile data off stays offline after a restart on a metered network. */
    @Test fun aRestoredWalkKeepsTheCellularChoiceRatherThanTodaysNetwork() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.MEASURE
        val oldScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hold = CompletableDeferred<Unit>()
        val entered = AtomicInteger()
        val after = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String?, Boolean>>()
        try {
            val old = engine(
                scope = oldScope,
                metered = false,
                measure = { _, _, _ -> entered.incrementAndGet(); hold.await() },
                checkpoints = store,
                checkpointKind = kind,
            )
            old.start(listOf("a" to "a"), network = true, cellular = false)
            until("the Wi-Fi walk") { entered.get() == 1 }
            processDeath(oldScope)
            assertFalse(scanJson.decodeFromString(SongsScanSnapshot.serializer(), store.load(kind)!!.data).cellular)

            val restarted = engine(
                metered = true,
                measure = { form, song, network -> after += Triple(form, song, network); measuredNow += form },
                checkpoints = store,
                checkpointKind = kind,
            )
            assertTrue(restarted.restoreInterrupted())
            until("the restored walk") { restarted.progress.value == null && !restarted.running.value }
            assertEquals("mobile data is still not allowed", listOf(Triple("a", null, false)), after.toList())
            assertEquals(ScanState.DONE, store.load(kind)?.state)
        } finally {
            processDeath(oldScope)
        }
    }

    /** A replaced walk's cancelled finally cannot clear the newer walk's RUNNING record. */
    @Test fun aReplacedWalkLeavesTheNewCheckpointAlone() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.MEASURE
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val walkAsked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val e = engine(
            measure = { form, _, _ ->
                walkAsked += form
                if (form == "a") first.await() else second.await()
            },
            checkpoints = store,
            checkpointKind = kind,
        )
        e.start(listOf("a" to "a", "b" to "b"), network = false)
        until("the first walk") { walkAsked == listOf("a") }
        e.start(listOf("c" to "c", "d" to "d"), network = false)
        until("the replacement") { walkAsked.contains("c") }
        first.complete(Unit)
        runBlocking { delay(50) }

        val saved = store.load(kind)
        assertEquals(ScanState.RUNNING, saved?.state)
        val snapshot = scanJson.decodeFromString(SongsScanSnapshot.serializer(), saved!!.data)
        assertEquals(listOf("c" to "c", "d" to "d"), snapshot.pairs.map { it.form to it.song })
        second.complete(Unit)
        until("the replacement's end") { e.progress.value == null && !e.running.value }
        val done = store.load(kind)
        assertEquals(ScanState.DONE, done?.state)
        assertEquals(listOf("c" to "c", "d" to "d"), scanJson.decodeFromString(SongsScanSnapshot.serializer(), done!!.data).pairs.map { it.form to it.song })
    }

    /** A queued Stop carrying the replaced walk's id cannot cancel or overwrite the replacement. */
    @Test fun aDelayedStopForAnOlderRunCannotStopItsReplacement() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.MEASURE
        val oldGate = CompletableDeferred<Unit>()
        val replacementGate = CompletableDeferred<Unit>()
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val e = engine(
            measure = { form, _, _ ->
                asked += form
                if (form == "a") oldGate.await() else replacementGate.await()
                measuredNow += form
            },
            checkpoints = store,
            checkpointKind = kind,
        )
        e.start(listOf("a" to "a"), network = false, runId = "old-measure-run")
        until("the old walk") { asked == listOf("a") }
        assertEquals("old-measure-run", store.load(kind)?.runId)
        e.stop("old-measure-run")
        assertEquals(ScanState.STOPPED, store.load(kind)?.state)

        e.start(listOf("b" to "b"), network = false, runId = "replacement-measure-run")
        until("the replacement") { asked == listOf("a", "b") }
        val replacement = store.load(kind)
        assertEquals(ScanState.RUNNING, replacement?.state)
        assertEquals("replacement-measure-run", replacement?.runId)

        e.stop("old-measure-run")
        assertTrue("the stale Stop leaves the replacement running", e.running.value)
        assertEquals(0 to 1, e.progress.value)
        assertEquals("and leaves its checkpoint untouched", replacement, store.load(kind))

        replacementGate.complete(Unit)
        until("the replacement's end") { e.progress.value == null && !e.running.value }
        assertEquals(ScanState.DONE, store.load(kind)?.state)
        assertEquals("replacement-measure-run", store.load(kind)?.runId)
    }

    /** An explicitly captured legacy null identity is still conditional, unlike the no-argument UI Stop. */
    @Test fun anExplicitNullIdentityCannotStopANewRun() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.MEASURE
        val gate = CompletableDeferred<Unit>()
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val e = engine(
            measure = { form, _, _ -> asked += form; gate.await(); measuredNow += form },
            checkpoints = store,
            checkpointKind = kind,
        )
        try {
            e.start(listOf("a" to "a"), network = false, runId = "new-measure-run")
            until("the new walk") { asked == listOf("a") }

            e.stop(expectedRunId = null, requireMatch = true)
            assertTrue(e.running.value)
            assertEquals("new-measure-run", store.load(kind)?.runId)

            e.stop()
            assertFalse(e.running.value)
            assertEquals(ScanState.STOPPED, store.load(kind)?.state)
        } finally {
            gate.complete(Unit)
        }
    }

    /** A RUNNING record whose payload cannot be read is not retried forever. */
    @Test fun aMalformedRunningSnapshotIsCleared() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.MEASURE
        store.save(kind, ScanState.RUNNING, "{")
        val e = engine(checkpoints = store, checkpointKind = kind)

        assertFalse(e.restoreInterrupted())
        assertNull(store.load(kind))
        assertFalse(e.running.value)
    }

    /** Manually carrying on a FullScan child detaches it, so the standalone restart coordinator can take it later. */
    @Test fun aManualResumeClearsFullScanOwnership() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.MEASURE
        val oldScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val first = CompletableDeferred<Unit>()
        val resumed = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val before = java.util.concurrent.CopyOnWriteArrayList<String>()
        val after = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            val old = engine(
                scope = oldScope,
                measure = { form, _, _ ->
                    before += form
                    when (calls.incrementAndGet()) {
                        1 -> first.await()
                        2 -> resumed.await()
                    }
                    measuredNow += form
                },
                checkpoints = store,
                checkpointKind = kind,
            )
            old.start(
                listOf("a" to "a", "b" to "b"), network = false,
                owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = "full-scan-measure",
            )
            until("the FullScan child") { before == listOf("a") }
            old.stop()
            assertEquals(ScanState.STOPPED, store.load(kind)?.state)
            assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, store.load(kind)?.owner)

            old.resume(runId = "manual-measure")
            until("the manually resumed child") { before == listOf("a", "a") }
            assertEquals(ScanState.RUNNING, store.load(kind)?.state)
            assertEquals("manual-measure", store.load(kind)?.runId)
            assertNull("manual resume clears the former FullScan owner", store.load(kind)?.owner)
            processDeath(oldScope)

            val restarted = engine(
                measure = { form, _, _ -> after += form; measuredNow += form },
                checkpoints = store,
                checkpointKind = kind,
            )
            assertFalse(restarted.restoreInterrupted(expectedOwner = ScanCheckpointStore.OWNER_FULL_SCAN))
            assertEquals(ScanState.RUNNING, store.load(kind)?.state)
            assertTrue(
                "the standalone coordinator can now restore it",
                restarted.restoreInterrupted(expectedRunId = "manual-measure"),
            )
            until("the independent restored walk") { restarted.progress.value == null && !restarted.running.value }
            assertEquals(listOf("a", "b"), after.toList())
            val done = store.load(kind)
            assertEquals(ScanState.DONE, done?.state)
            assertEquals("manual-measure", done?.runId)
            assertNull(done?.owner)
        } finally {
            processDeath(oldScope)
        }
    }

    /** The lifecycle lock makes a replacement wait for the old natural finalization instead of being finished by it. */
    @Test fun aReplacementCannotBeFinishedByTheOldWalksFinalization() {
        val store = checkpointStore()
        val kind = ScanCheckpointStore.MEASURE
        val finalizing = CompletableDeferred<Unit>()
        val releaseFinalization = java.util.concurrent.CountDownLatch(1)
        val replacementGate = CompletableDeferred<Unit>()
        val measuredChecks = AtomicInteger()
        val walked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val e = engine(
            measure = { form, _, _ ->
                walked += form
                if (form == "c") replacementGate.await()
                measuredNow += form
            },
            measured = { form, _ ->
                if (measuredChecks.incrementAndGet() == 1) {
                    finalizing.complete(Unit)
                    check(releaseFinalization.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                form in measuredNow
            },
            checkpoints = store,
            checkpointKind = kind,
        )
        var replacing: Thread? = null
        try {
            e.start(listOf("a" to "a", "b" to "b"), network = false)
            until("the old walk's finalization") { finalizing.isCompleted }

            val replacementStarted = CompletableDeferred<Unit>()
            val replacementDone = CompletableDeferred<Unit>()
            val replacementThread = kotlin.concurrent.thread(start = false) {
                replacementStarted.complete(Unit)
                e.start(listOf("c" to "c", "d" to "d"), network = false)
                replacementDone.complete(Unit)
            }
            replacing = replacementThread
            replacementThread.start()
            runBlocking { withTimeout(5_000) { replacementStarted.await() } }
            until("the replacement waiting for the lifecycle lock") { replacementThread.state == Thread.State.BLOCKED }
            assertFalse(replacementDone.isCompleted)

            releaseFinalization.countDown()
            until("the replacement running") { replacementDone.isCompleted && walked.contains("c") }
            val running = store.load(kind)
            assertEquals(ScanState.RUNNING, running?.state)
            assertEquals(
                listOf("c" to "c", "d" to "d"),
                scanJson.decodeFromString(SongsScanSnapshot.serializer(), running!!.data).pairs.map { it.form to it.song },
            )
            replacementGate.complete(Unit)
            until("the replacement's end") { e.progress.value == null && !e.running.value }
            val done = store.load(kind)
            assertEquals(ScanState.DONE, done?.state)
            assertEquals(
                listOf("c" to "c", "d" to "d"),
                scanJson.decodeFromString(SongsScanSnapshot.serializer(), done!!.data).pairs.map { it.form to it.song },
            )
        } finally {
            releaseFinalization.countDown()
            replacementGate.complete(Unit)
            replacing?.join()
        }
    }
}
