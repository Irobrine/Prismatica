package desktop.data.dedup

import com.prism.music.data.dedup.AudioFingerprint
import com.prism.music.data.dedup.DedupScanner
import com.prism.music.data.dedup.DedupStore
import desktop.scan.dedup.DesktopDedupDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Several files fingerprinted at once: every file once, monotonic count, heap limit, stop resumes exactly the rest. */
class DedupWorkersTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun ref(id: String) = DedupScanner.FileRef(
        key = "local:$id", songId = id, uri = "/music/$id.wav", sizeBytes = 100, modifiedMs = 10, durationMs = 30_000,
    )

    private val fp = AudioFingerprint(AudioFingerprint.VERSION, 30_000, 16_000, longArrayOf(1, 2, 3, 4))

    private fun <T> withStore(block: suspend (DedupStore, CoroutineScope) -> T): T = runBlocking {
        val db = DesktopDedupDatabase.open(File(tmp.newFolder(), "prism_dedup.db"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            block(DedupStore(db.dao()), scope)
        } finally {
            scope.cancel()
            scope.coroutineContext.job.join()
            db.close()
        }
    }

    private fun walk(count: Int, workers: Int, headroom: () -> Long): Pair<Int, List<Pair<Int, Int>?>> = withStore { store, scope ->
        val files = (1..count).map { ref("f$it") }
        val active = AtomicInteger(0)
        val most = AtomicInteger(0)
        val handed = ConcurrentLinkedQueue<String>()
        val scanner = DedupScanner(scope, store, { files }, { r ->
            handed += r.songId
            val now = active.incrementAndGet()
            most.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            delay(40)
            active.decrementAndGet()
            fp
        }, { }, workers = workers, headroom = headroom)
        val shown = CopyOnWriteArrayList<Pair<Int, Int>?>()
        val watcher = scope.launch(Dispatchers.Unconfined) { scanner.progress.collect { shown += it } }
        scanner.start()
        repeat(400) { if (scanner.running.value) delay(20) }
        watcher.cancel()
        assertEquals(false, scanner.running.value)
        assertEquals("every file once", files.map { it.songId }.sorted(), handed.sorted())
        assertEquals(count, store.fingerprints().count { it.state == "ok" })
        assertEquals(null, scanner.progress.value)
        most.get() to shown.toList()
    }

    @Test
    fun severalFilesAreFingerprintedAtOnceAndTheCountOnlyGoesForward() {
        val (most, shown) = walk(12, workers = 3, headroom = { Long.MAX_VALUE })
        assertTrue("files ran together: $most", most in 2..3)
        val counts = shown.filterNotNull()
        assertTrue("the count was shown", counts.isNotEmpty())
        assertTrue("it never went back: $counts", counts.zipWithNext().all { (a, b) -> b.first >= a.first && b.second == a.second })
        assertEquals(12, counts.last().first)
    }

    @Test
    fun aShortHeapHoldsTheWalkToFewerFilesButNeverToNone() {
        val (one, _) = walk(5, workers = 4, headroom = { 0L })
        assertEquals("no room: one file at a time", 1, one)
        val two = DedupScanner.HEAP_RESERVE_BYTES + 2 * DedupScanner.HEAP_PER_WORKER_BYTES + 1
        val (most, _) = walk(8, workers = 4, headroom = { two })
        assertEquals("room for two", 2, most)
    }

    @Test
    fun aStoppedWalkOfSeveralWorkersResumesWithExactlyTheFilesLeft() = withStore { store, scope ->
        val files = (1..6).map { ref("f$it") }
        val atSlow = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val handed = ConcurrentLinkedQueue<String>()
        val scanner = DedupScanner(scope, store, { files }, { r ->
            handed += r.songId
            if (r.songId == "f2") { atSlow.complete(Unit); release.await() }
            fp
        }, { }, workers = 3, headroom = { Long.MAX_VALUE })

        scanner.start()
        atSlow.await()
        repeat(200) { if (scanner.progress.value != (5 to 6)) delay(20) }
        assertEquals(5 to 6, scanner.progress.value)
        scanner.stop()
        release.complete(Unit)
        repeat(100) { if (scanner.running.value) delay(20) }
        assertEquals("a stop keeps the count", 5 to 6, scanner.progress.value)
        assertEquals(5, store.fingerprints().count { it.state == "ok" })

        handed.clear()
        scanner.start()
        repeat(200) { if (scanner.progress.value != null) delay(20) }
        assertEquals(null, scanner.progress.value)
        assertEquals("only the file left is fingerprinted again", listOf("f2"), handed.toList())
        assertEquals(6, store.fingerprints().count { it.state == "ok" })
    }
}
