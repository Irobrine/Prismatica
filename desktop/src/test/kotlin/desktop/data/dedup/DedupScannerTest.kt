package desktop.data.dedup

import com.prism.music.data.dedup.AudioFingerprint
import com.prism.music.data.dedup.DedupDatabase
import com.prism.music.data.dedup.DedupScanner
import com.prism.music.data.dedup.DedupStore
import com.prism.music.data.dedup.FingerprintRow
import com.prism.music.data.scan.DedupScanSnapshot
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.scanJson
import desktop.scan.dedup.DesktopDedupDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** The desktop port of the phone scanner tests: needed/outdated/exclusions/workers/stop/checkpoints. */
class DedupScannerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val folders = AtomicInteger()

    private fun ref(id: String, size: Long = 100, modified: Long = 10) = DedupScanner.FileRef(
        key = "local:$id", songId = id, uri = "/music/$id.wav", sizeBytes = size, modifiedMs = modified, durationMs = 30_000,
    )

    private val fp = AudioFingerprint(AudioFingerprint.VERSION, 30_000, 16_000, longArrayOf(1, 2, 3, 4))

    private fun <T> withDb(block: suspend (DedupDatabase, DedupStore, CoroutineScope) -> T): T = runBlocking {
        val db = DesktopDedupDatabase.open(File(tmp.newFolder("db${folders.incrementAndGet()}"), "prism_dedup.db"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            block(db, DedupStore(db.dao()), scope)
        } finally {
            scope.cancel()
            scope.coroutineContext.job.join()
            db.close()
        }
    }

    @Test
    fun onlyUnindexedStaleOrChangedFilesAreWalked() = withDb { db, store, scope ->
        val a = ref("a")
        val b = ref("b")
        store.setMeta(DedupStore.META_ALGORITHM, AudioFingerprint.VERSION.toString())
        store.putFingerprint(a.key, fp, a.sizeBytes, a.modifiedMs, 1L)
        store.markStale(b.key)
        var files = listOf(a, b, ref("c"))
        val processed = ArrayList<String>()
        val scanner = DedupScanner(scope, store, { files }, { r -> processed += r.songId; fp }, { })
        assertEquals(setOf("b", "c"), scanner.pending().map { it.songId }.toSet())
        assertTrue(scanner.indexOutdated.value)

        store.setExclusion("local:c", true, "a cover I keep", 2L)
        assertEquals(setOf("b"), scanner.pending().map { it.songId }.toSet())

        scanner.start()
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertEquals(setOf("b"), processed.toSet())
        assertEquals("ok", store.fingerprints().first { it.key == b.key }.state)
        assertEquals("false", store.meta(DedupStore.META_INDEX_OUTDATED))
        // Letting files be added for follow-up assertions in the same test shape as the phone test.
        files = listOf(a, b, ref("c"))
    }

    @Test
    fun onlyAFileTheIndexHasNeverSeenIsNew() = withDb { db, store, scope ->
        val scanned = ref("a")
        val failed = ref("b")
        val setAside = ref("c")
        val fresh = ref("d")
        store.putFingerprint(scanned.key, fp, scanned.sizeBytes, scanned.modifiedMs, 1L)
        db.dao().putFingerprint(
            FingerprintRow(failed.key, fp.encode(), AudioFingerprint.VERSION, failed.sizeBytes, failed.modifiedMs, 30_000, "failed", "could not decode", 1L),
        )
        store.setExclusion(setAside.key, true, "a cover I keep", 2L)
        var files = listOf(scanned, failed, setAside)
        val scanner = DedupScanner(scope, store, { files }, { fp }, { })

        assertEquals("the failed file is still work", listOf("b"), scanner.pending().map { it.songId })
        assertEquals("but not a new file", false, scanner.indexOutdated.value)
        assertEquals("false", store.meta(DedupStore.META_INDEX_OUTDATED))

        files = listOf(ref("a", 999), failed, setAside)
        assertEquals(setOf("a", "b"), scanner.pending().map { it.songId }.toSet())
        assertTrue(scanner.indexOutdated.value)

        files = listOf(scanned, failed, setAside, fresh)
        assertEquals(setOf("b", "d"), scanner.pending().map { it.songId }.toSet())
        assertTrue(scanner.indexOutdated.value)
        assertEquals("true", store.meta(DedupStore.META_INDEX_OUTDATED))
    }

    @Test
    fun failedFilesStayUnindexedAndAreSkippedNextTime() = withDb { _, store, scope ->
        val files = listOf(ref("a"), ref("b"))
        val handed = ArrayList<String>()
        val scanner = DedupScanner(scope, store, { files }, { r ->
            handed += r.songId
            if (r.songId == "b") error("can't decode") else fp
        }, { })
        scanner.start()
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertEquals(setOf("a", "b"), handed.toSet())
        assertEquals("failed", store.fingerprints().first { it.key == "local:b" }.state)
        assertEquals("ok", store.fingerprints().first { it.key == "local:a" }.state)
        assertEquals(1, store.failedCount())
        store.setMeta(DedupStore.META_ALGORITHM, AudioFingerprint.VERSION.toString())
        assertEquals(setOf("b"), scanner.pending().map { it.songId }.toSet())
    }

    @Test
    fun aStoppedWalkKeepsItsProgressAndTheNextPressResumesTheSameSet() = withDb { _, store, scope ->
        val files = listOf(ref("a"), ref("b"), ref("c"))
        val atB = CompletableDeferred<Unit>()
        val releaseB = CompletableDeferred<Unit>()
        val handed = ArrayList<String>()
        val scanner = DedupScanner(scope, store, { files }, { r ->
            handed += r.songId
            if (r.songId == "b") { atB.complete(Unit); releaseB.await() }
            fp
        }, { }, workers = 1)

        scanner.start()
        withTimeout(5_000) { atB.await() }
        scanner.stop()
        releaseB.complete(Unit)
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertEquals(1 to 3, scanner.progress.value)
        assertFalse(scanner.running.value)

        handed.clear()
        scanner.start()
        withTimeout(10_000) { while (scanner.progress.value != null) delay(10) }
        assertNull(scanner.progress.value)
        assertEquals(listOf("b", "c"), handed)
        assertEquals(3, store.fingerprints().count { it.state == "ok" })
    }

    @Test
    fun aStoppedWalkWithNothingLeftFinishes() = withDb { _, store, scope ->
        val a = ref("a")
        val b = ref("b")
        var files = listOf(a, b)
        val atB = CompletableDeferred<Unit>()
        val releaseB = CompletableDeferred<Unit>()
        val handed = ArrayList<String>()
        val scanner = DedupScanner(scope, store, { files }, { r ->
            handed += r.songId
            if (r.songId == "b") { atB.complete(Unit); releaseB.await() }
            fp
        }, { }, workers = 1)

        scanner.start()
        withTimeout(5_000) { atB.await() }
        scanner.stop()
        releaseB.complete(Unit)
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertEquals(1 to 2, scanner.progress.value)
        store.putFingerprint(b.key, fp, b.sizeBytes, b.modifiedMs, 5L)
        handed.clear()

        scanner.start()
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertNull(scanner.progress.value)
        assertEquals(emptyList<String>(), handed)

        files = listOf(a, b, ref("c"))
        scanner.start()
        withTimeout(10_000) { while (scanner.running.value) delay(10) }
        assertEquals(listOf("c"), handed)
        assertNull(scanner.progress.value)
    }

    @Test
    fun aFileAddedWhileAWalkWasStoppedIsStillScanned() = withDb { _, store, scope ->
        val a = ref("a")
        val b = ref("b")
        var files = listOf(a, b)
        val atB = CompletableDeferred<Unit>()
        val releaseB = CompletableDeferred<Unit>()
        val handed = ArrayList<String>()
        val scanner = DedupScanner(scope, store, { files }, { r ->
            handed += r.songId
            if (r.songId == "b") { atB.complete(Unit); releaseB.await() }
            fp
        }, { }, workers = 1)

        scanner.start()
        withTimeout(5_000) { atB.await() }
        scanner.stop()
        releaseB.complete(Unit)
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertEquals(1 to 2, scanner.progress.value)

        files = listOf(a, b, ref("c"))
        handed.clear()
        scanner.start()
        withTimeout(10_000) { while (scanner.running.value) delay(10) }
        assertEquals("the new file is fingerprinted too", listOf("b", "c"), handed)
        assertEquals("and the index is up to date again", false, scanner.indexOutdated.value)
        assertEquals("false", store.meta(DedupStore.META_INDEX_OUTDATED))
        assertEquals(3, store.fingerprints().count { it.state == "ok" })
    }

    @Test
    fun aCorruptCachedFingerprintDoesNotStopTheWalk() = withDb { db, store, scope ->
        val a = ref("a")
        val b = ref("b")
        val c = ref("c")
        store.putFingerprint(a.key, fp, a.sizeBytes, a.modifiedMs, 1L)
        db.dao().putFingerprint(
            FingerprintRow(b.key, byteArrayOf(1, 2, 3), AudioFingerprint.VERSION, b.sizeBytes, b.modifiedMs, 30_000, "ok", null, 1L),
        )
        val handed = ArrayList<String>()
        val scanner = DedupScanner(scope, store, { listOf(a, b, c) }, { r -> handed += r.songId; fp }, { }, workers = 1)
        scanner.start()
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertEquals(listOf("c"), handed)
        assertNull(scanner.progress.value)
        assertFalse(scanner.running.value)
    }

    @Test
    fun aStoppedFileIsNotRecordedAsAFailure() = withDb { _, store, scope ->
        val scanner = DedupScanner(
            scope, store, { listOf(ref("a")) },
            { throw kotlinx.coroutines.CancellationException("the scan was stopped") }, { },
        )
        scanner.start()
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertTrue("no failed row for a stop: ${store.fingerprints()}", store.fingerprints().isEmpty())
        assertFalse(scanner.running.value)
    }

    @Test
    fun aProcessInterruptedWalkResumesOnlyFilesWithoutCachedFingerprints() = runBlocking {
        val db = DesktopDedupDatabase.open(File(tmp.newFolder("resume"), "prism_dedup.db"))
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = DedupStore(db.dao())
            val checkpoints = ScanCheckpointStore(tmp.newFolder("dedup-checkpoints"))
            val files = listOf(ref("a"), ref("b"), ref("c"), ref("d"))
            val atB = CompletableDeferred<Unit>()
            val first = DedupScanner(
                firstScope, store, { files },
                { if (it.songId == "b") { atB.complete(Unit); awaitCancellation() } else fp },
                { }, workers = 1, checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.DEDUP,
            )
            first.start(runId = "dedup-run")
            withTimeout(5_000) { atB.await() }
            val saved = checkpoints.load(ScanCheckpointStore.DEDUP)!!
            assertEquals(ScanState.RUNNING, saved.state)
            assertNull(saved.owner)
            assertEquals("dedup-run", saved.runId)
            assertEquals(
                files.map { it.key }.toSet(),
                scanJson.decodeFromString(DedupScanSnapshot.serializer(), saved.data).fileKeys,
            )

            // Process death: the scope is cancelled without scanner.stop(), leaving RUNNING behind.
            firstScope.cancel()
            firstScope.coroutineContext.job.join()
            assertEquals(ScanState.RUNNING, checkpoints.load(ScanCheckpointStore.DEDUP)!!.state)

            val handed = java.util.concurrent.CopyOnWriteArrayList<String>()
            val second = DedupScanner(
                secondScope, store, { files }, { r -> handed += r.songId; fp }, { },
                workers = 1, checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.DEDUP,
            )
            assertFalse("an older run's Stop cannot claim this checkpoint", second.restoreInterrupted(expectedRunId = "older-dedup-run"))
            assertEquals("a refused restore leaves the record untouched", saved, checkpoints.load(ScanCheckpointStore.DEDUP))
            assertFalse(second.running.value)
            assertTrue(handed.isEmpty())
            assertTrue(second.restoreInterrupted(expectedRunId = "dedup-run"))
            withTimeout(5_000) { while (second.running.value) delay(5) }
            assertEquals(listOf("b", "c", "d"), handed)
            assertEquals(4, store.fingerprints().count { it.state == "ok" })
            val done = checkpoints.load(ScanCheckpointStore.DEDUP)!!
            assertEquals(ScanState.DONE, done.state)
            assertNull(done.owner)
            assertEquals("dedup-run", done.runId)
            assertEquals(
                files.map { it.key }.toSet(),
                scanJson.decodeFromString(DedupScanSnapshot.serializer(), done.data).fileKeys,
            )
        } finally {
            firstScope.cancel()
            secondScope.cancel()
            db.close()
        }
    }

    @Test
    fun aStoppedWalkIsNotRestoredAfterProcessDeath() = runBlocking {
        val db = DesktopDedupDatabase.open(File(tmp.newFolder("stopped"), "prism_dedup.db"))
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = DedupStore(db.dao())
            val checkpoints = ScanCheckpointStore(tmp.newFolder("stopped-dedup-checkpoints"))
            val files = listOf(ref("a"), ref("b"), ref("c"))
            val atB = CompletableDeferred<Unit>()
            val first = DedupScanner(
                firstScope, store, { files },
                { if (it.songId == "b") { atB.complete(Unit); awaitCancellation() } else fp },
                { }, workers = 1, checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.DEDUP,
            )
            first.start()
            withTimeout(5_000) { atB.await() }
            first.stop()
            assertEquals(ScanState.STOPPED, checkpoints.load(ScanCheckpointStore.DEDUP)!!.state)
            firstScope.cancel()
            firstScope.coroutineContext.job.join()

            val handed = java.util.concurrent.CopyOnWriteArrayList<String>()
            val second = DedupScanner(
                secondScope, store, { files }, { r -> handed += r.songId; fp }, { },
                workers = 1, checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.DEDUP,
            )
            assertFalse(second.restoreInterrupted())
            assertTrue(handed.isEmpty())
            assertEquals(ScanState.STOPPED, checkpoints.load(ScanCheckpointStore.DEDUP)!!.state)
        } finally {
            firstScope.cancel()
            secondScope.cancel()
            db.close()
        }
    }

    @Test
    fun anInitialEmptyCheckpointRestartsTheDueCheck() = withDb { _, store, scope ->
        val file = ref("a")
        val checkpoints = ScanCheckpointStore(tmp.newFolder("initial-dedup-checkpoints"))
        val data = scanJson.encodeToString(DedupScanSnapshot.serializer(), DedupScanSnapshot(emptySet()))
        checkpoints.save(ScanCheckpointStore.DEDUP, ScanState.RUNNING, data, runId = "initial-dedup-run")
        val handed = java.util.concurrent.CopyOnWriteArrayList<String>()
        val scanner = DedupScanner(
            scope, store, { listOf(file) }, { r -> handed += r.songId; fp }, { },
            workers = 1, checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.DEDUP,
        )
        assertTrue(scanner.restoreInterrupted(expectedRunId = "initial-dedup-run"))
        withTimeout(5_000) { while (scanner.running.value) delay(5) }
        assertEquals(listOf("a"), handed)
        val done = checkpoints.load(ScanCheckpointStore.DEDUP)!!
        assertEquals(ScanState.DONE, done.state)
        assertEquals("initial-dedup-run", done.runId)
        assertEquals(setOf(file.key), scanJson.decodeFromString(DedupScanSnapshot.serializer(), done.data).fileKeys)
    }

    @Test
    fun aMalformedDedupCheckpointIsDiscarded() = withDb { _, store, scope ->
        val checkpoints = ScanCheckpointStore(tmp.newFolder("malformed-dedup-checkpoints"))
        val scanner = DedupScanner(
            scope, store, { emptyList() }, { error("not fingerprinted") }, { },
            checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.DEDUP,
        )
        checkpoints.save(ScanCheckpointStore.DEDUP, ScanState.RUNNING, "{not json")
        assertFalse(scanner.restoreInterrupted())
        assertNull(checkpoints.load(ScanCheckpointStore.DEDUP))
    }

    @Test
    fun dedupRestoreRequiresTheCheckpointOwner() = withDb { _, store, scope ->
        val file = ref("a")
        val checkpoints = ScanCheckpointStore(tmp.newFolder("owned-dedup-checkpoints"))
        val data = scanJson.encodeToString(DedupScanSnapshot.serializer(), DedupScanSnapshot(setOf(file.key)))
        checkpoints.save(ScanCheckpointStore.DEDUP, ScanState.RUNNING, data, ScanCheckpointStore.OWNER_FULL_SCAN)
        val scanner = DedupScanner(
            scope, store, { listOf(file) }, { fp }, { },
            checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.DEDUP,
        )
        assertFalse(scanner.restoreInterrupted())
        assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, checkpoints.load(ScanCheckpointStore.DEDUP)!!.owner)
        assertTrue(scanner.restoreInterrupted(ScanCheckpointStore.OWNER_FULL_SCAN))
        withTimeout(5_000) { while (scanner.running.value) delay(5) }
        val done = checkpoints.load(ScanCheckpointStore.DEDUP)!!
        assertEquals(ScanState.DONE, done.state)
        assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, done.owner)
    }

    @Test
    fun aDelayedStopForAnOlderRunCannotStopItsReplacement() = withDb { _, store, scope ->
        val releaseOld = CompletableDeferred<Unit>()
        val releaseReplacement = CompletableDeferred<Unit>()
        val oldFile = ref("a")
        val replacementFile = ref("b")
        var files = listOf(oldFile)
        val atOld = CompletableDeferred<Unit>()
        val atReplacement = CompletableDeferred<Unit>()
        val checkpoints = ScanCheckpointStore(tmp.newFolder("stale-stop-dedup-checkpoints"))
        val scanner = DedupScanner(
            scope, store, { files },
            {
                when (it.songId) {
                    "a" -> { atOld.complete(Unit); releaseOld.await() }
                    "b" -> { atReplacement.complete(Unit); releaseReplacement.await() }
                }
                fp
            },
            { }, workers = 1, checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.DEDUP,
        )
        scanner.start(runId = "old-dedup-run")
        withTimeout(5_000) { atOld.await() }
        assertEquals("old-dedup-run", checkpoints.load(ScanCheckpointStore.DEDUP)?.runId)
        scanner.stop("old-dedup-run")
        assertEquals(ScanState.STOPPED, checkpoints.load(ScanCheckpointStore.DEDUP)?.state)

        files = listOf(replacementFile)
        scanner.start(runId = "replacement-dedup-run")
        withTimeout(5_000) { atReplacement.await() }
        val replacement = checkpoints.load(ScanCheckpointStore.DEDUP)
        assertEquals(ScanState.RUNNING, replacement?.state)
        assertEquals("replacement-dedup-run", replacement?.runId)

        scanner.stop("old-dedup-run")
        assertTrue("the stale Stop leaves the replacement running", scanner.running.value)
        assertEquals(0 to 1, scanner.progress.value)
        assertEquals("and leaves its checkpoint untouched", replacement, checkpoints.load(ScanCheckpointStore.DEDUP))

        releaseReplacement.complete(Unit)
        withTimeout(5_000) { while (scanner.running.value) delay(5) }
        val done = checkpoints.load(ScanCheckpointStore.DEDUP)!!
        assertEquals(ScanState.DONE, done.state)
        assertEquals("replacement-dedup-run", done.runId)
        releaseOld.complete(Unit)
        Unit
    }

    @Test
    fun recomputeForgetsDeletedRowsOfAnyStateOrVersion() = withDb { db, store, scope ->
        val a = ref("a")
        val b = ref("b")
        store.putFingerprint(a.key, fp, a.sizeBytes, a.modifiedMs, 1L)
        db.dao().putFingerprint(
            FingerprintRow("local:gone-failed", fp.encode(), AudioFingerprint.VERSION, 100, 10, 30_000, "failed", "could not decode", 1L),
        )
        db.dao().putFingerprint(
            FingerprintRow("local:gone-old", fp.encode(), AudioFingerprint.VERSION - 1, 100, 10, 30_000, "ok", null, 1L),
        )
        val scanner = DedupScanner(scope, store, { listOf(a, b) }, { fp }, { }, workers = 1)
        scanner.start()
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertEquals(
            "deleted failed/old rows are forgotten; current files stay",
            setOf(a.key, b.key),
            store.fingerprints().map { it.key }.toSet(),
        )
        assertEquals(0, store.failedCount())
    }

    @Test
    fun startingWhileRunningCancelsTheOldWalkAndDropsItsStaleFingerprint() = withDb { _, store, scope ->
        val a = ref("a")
        val b = ref("b")
        var currentFiles = listOf(a)
        val atA = CompletableDeferred<Unit>()
        val releaseA = java.util.concurrent.CountDownLatch(1)
        val oldReturned = CompletableDeferred<Unit>()
        val scanner = DedupScanner(scope, store, { currentFiles }, { r ->
            if (r.key == a.key) {
                atA.complete(Unit)
                releaseA.await()
                oldReturned.complete(Unit)
            }
            fp
        }, { }, workers = 1)
        scanner.start()
        withTimeout(5_000) { atA.await() }
        currentFiles = listOf(b)
        scanner.start()
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertEquals(setOf(b.key), store.fingerprints().map { it.key }.toSet())
        releaseA.countDown()
        withTimeout(5_000) { oldReturned.await() }
        delay(200)
        assertEquals(
            "the replaced walk does not store its stale result",
            setOf(b.key),
            store.fingerprints().map { it.key }.toSet(),
        )
    }

    @Test
    fun stopThenStartDoesNotLetTheStoppedWalkWrite() = withDb { _, store, scope ->
        val a = ref("a")
        val b = ref("b")
        var currentFiles = listOf(a)
        val firstAt = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val oldReturned = CompletableDeferred<Unit>()
        var first = true
        val scanner = DedupScanner(scope, store, { currentFiles }, { r ->
            if (r.key == a.key && first) {
                first = false
                firstAt.complete(Unit)
                release.await()
                oldReturned.complete(Unit)
            }
            fp
        }, { }, workers = 1)
        scanner.start()
        withTimeout(5_000) { firstAt.await() }
        scanner.stop()
        currentFiles = listOf(b)
        scanner.start()
        withTimeout(5_000) { while (scanner.running.value) delay(10) }
        assertEquals(setOf(b.key), store.fingerprints().map { it.key }.toSet())
        release.countDown()
        withTimeout(5_000) { oldReturned.await() }
        delay(200)
        assertEquals(setOf(b.key), store.fingerprints().map { it.key }.toSet())
    }

    @Test
    fun replacementAndStopCancelTheBlockingFingerprinter() = withDb { _, store, scope ->
        val a = ref("a")
        val entered = CompletableDeferred<Unit>()
        val observed = CompletableDeferred<Boolean>()
        val calls = AtomicInteger(0)
        val scanner = DedupScanner(
            scope, store, { listOf(a) }, { error("the cancellable fingerprinter is used") }, { },
            workers = 1,
            fingerprintCancellable = { _, cancelled ->
                if (calls.incrementAndGet() == 1) {
                    entered.complete(Unit)
                    val end = System.currentTimeMillis() + 5_000
                    while (!cancelled() && System.currentTimeMillis() < end) Thread.sleep(5)
                    observed.complete(cancelled())
                    throw kotlinx.coroutines.CancellationException("replaced")
                }
                fp
            },
        )
        scanner.start()
        withTimeout(5_000) { entered.await() }
        scanner.start()
        assertTrue("the replaced walk's fingerprinter saw cancellation", withTimeout(5_000) { observed.await() })
        withTimeout(5_000) { while (scanner.running.value) delay(5) }
        assertEquals(setOf(a.key), store.fingerprints().map { it.key }.toSet())
    }

    @Test
    fun stopCancelsTheBlockingFingerprinter() = withDb { _, store, scope ->
        val a = ref("a")
        val entered = CompletableDeferred<Unit>()
        val observed = CompletableDeferred<Boolean>()
        val scanner = DedupScanner(
            scope, store, { listOf(a) }, { error("the cancellable fingerprinter is used") }, { },
            workers = 1,
            fingerprintCancellable = { _, cancelled ->
                entered.complete(Unit)
                val end = System.currentTimeMillis() + 5_000
                while (!cancelled() && System.currentTimeMillis() < end) Thread.sleep(5)
                observed.complete(cancelled())
                throw kotlinx.coroutines.CancellationException("stopped")
            },
        )
        scanner.start()
        withTimeout(5_000) { entered.await() }
        scanner.stop()
        assertTrue("the stopped walk's fingerprinter saw cancellation", withTimeout(5_000) { observed.await() })
        withTimeout(5_000) { while (scanner.running.value) delay(5) }
        assertTrue(store.fingerprints().isEmpty())
    }

    @Test
    fun aReplacedWalkCannotFinalizeOverItsReplacementCheckpoint() = withDb { _, store, scope ->
        val checkpoints = ScanCheckpointStore(tmp.newFolder("replaced-dedup-checkpoints"))
        val first = listOf(ref("a"), ref("b"))
        val second = listOf(ref("c"), ref("d"))
        val firstKeys = first.map { it.key }.toSet()
        var files = first
        val atAutomatic = CompletableDeferred<Unit>()
        val cancelledAutomatic = CompletableDeferred<Unit>()
        val scanner = DedupScanner(
            scope, store, { files }, { fp },
            {
                if (files.map { f -> f.key }.toSet() == firstKeys) {
                    atAutomatic.complete(Unit)
                    try { awaitCancellation() } finally { cancelledAutomatic.complete(Unit) }
                }
            },
            workers = 1, checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.DEDUP,
        )
        scanner.start()
        withTimeout(5_000) { atAutomatic.await() }
        assertEquals(
            firstKeys,
            scanJson.decodeFromString(DedupScanSnapshot.serializer(), checkpoints.load(ScanCheckpointStore.DEDUP)!!.data).fileKeys,
        )

        files = second
        scanner.start()
        withTimeout(5_000) { cancelledAutomatic.await() }
        withTimeout(5_000) { while (scanner.running.value) delay(5) }
        val done = checkpoints.load(ScanCheckpointStore.DEDUP)!!
        assertEquals(ScanState.DONE, done.state)
        assertEquals(second.map { it.key }.toSet(), scanJson.decodeFromString(DedupScanSnapshot.serializer(), done.data).fileKeys)
    }
}
