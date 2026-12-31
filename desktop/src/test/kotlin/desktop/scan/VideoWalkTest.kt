package desktop.scan

import com.prism.music.data.model.Song
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.VideoScanSnapshot
import com.prism.music.data.scan.scanJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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

/** Desktop VideoWalk: width, stop/resume, replacement, stale stops, checkpoints, gentle match and VideoScope. */
class VideoWalkTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val asked = CopyOnWriteArrayList<String>()
    private val looked = ConcurrentHashMap<String, AtomicInteger>()
    private val finishedCalls = AtomicInteger()
    @Volatile private var before: suspend (Song) -> Unit = {}
    private val walk = VideoWalk(
        scope,
        look = { video ->
            asked += video.id
            before(video)
            looked.getOrPut(video.id) { AtomicInteger() }.incrementAndGet()
        },
        finished = { finishedCalls.incrementAndGet() },
    )

    @After fun close() = scope.cancel()

    private fun videos(prefix: String, n: Int) = List(n) { testSong("$prefix$it", video = true) }

    @Test fun listenerWalkLooksAtFewAtOnceEachOnceAndSkipsNonVideos() {
        val set = videos("v", 12)
        val inFlight = AtomicInteger()
        val three = CompletableDeferred<Unit>()
        before = {
            if (inFlight.incrementAndGet() >= VideoWalk.LISTENER_WIDTH) three.complete(Unit)
            runBlocking { kotlinx.coroutines.withTimeout(5_000) { three.await() } }
            inFlight.decrementAndGet()
        }
        walk.start(set + set.take(2) + testSong("plain"), VideoWalk.LISTENER_WIDTH)
        assertTrue(walk.running.value)
        until("walk finished") { !walk.running.value }
        assertTrue("three at once", three.isCompleted)
        assertEquals(set.map { it.id }.toSet(), looked.keys)
        assertTrue(looked.values.all { it.get() == 1 })
        assertNull(walk.progress.value)
        assertEquals(1, finishedCalls.get())
    }

    @Test fun stoppedWalkKeepsCountAndResumeLooksOnlyAtTheRest() {
        val set = videos("v", 8)
        val held = CompletableDeferred<Unit>()
        val hold = AtomicBoolean(true)
        before = { if (hold.get() && it.id == "v4") { held.complete(Unit); awaitCancellation() } }
        walk.start(set)
        until("reached v4") { held.isCompleted }
        walk.stop()
        assertFalse(walk.running.value)
        assertEquals(4 to 8, walk.progress.value)
        assertEquals(0, finishedCalls.get())
        hold.set(false)
        walk.resume()
        until("resumed finished") { walk.progress.value == null && !walk.running.value }
        assertEquals(set.map { it.id }.toSet(), looked.keys)
        assertEquals(set.size, looked.values.sumOf { it.get() })
        assertEquals(set.size + 1, asked.size)
        assertEquals(1, finishedCalls.get())
    }

    @Test fun secondStartTakesPlaceOfRunningWalk() {
        val first = videos("a", 5)
        val second = videos("b", 6)
        val stuck = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        before = {
            if (it.id.startsWith("a")) {
                stuck.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
        }
        walk.start(first)
        until("first looking") { stuck.isCompleted }
        walk.start(second)
        until("second finished") { walk.progress.value == null && !walk.running.value }
        until("first cut short") { cancelled.isCompleted }
        runBlocking { delay(100) }
        assertEquals(listOf("a0"), asked.filter { it.startsWith("a") })
        assertEquals(second.map { it.id }.toSet(), looked.keys)
        assertEquals(1, finishedCalls.get())
    }

    @Test fun checkpointRestoresOnlyUnfinishedAndStaleStopIsIgnored() {
        val checkpoints = ScanCheckpointStore(tmp.newFolder("video-checkpoints"))
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val set = videos("v", 6)
        val hitSecond = CompletableDeferred<Unit>()
        val first = VideoWalk(
            localScope,
            look = { if (it.id == "v1") { hitSecond.complete(Unit); awaitCancellation() } },
            checkpoints = checkpoints,
            checkpointKind = ScanCheckpointStore.VIDEOS,
        )
        try {
            first.start(set, owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = "video-run")
            until("v0 done and v1 under way") { hitSecond.isCompleted }
            val saved = checkpoints.load(ScanCheckpointStore.VIDEOS)!!
            assertEquals(ScanState.RUNNING, saved.state)
            assertEquals("video-run", saved.runId)
            val snap = scanJson.decodeFromString(VideoScanSnapshot.serializer(), saved.data)
            assertEquals(setOf("v0"), snap.done)
            assertEquals(1, snap.width)
            assertTrue(snap.listener)

            // Old run's delayed stop cannot stop a replacement.
            val oldGate = CompletableDeferred<Unit>()
            val replacementGate = CompletableDeferred<Unit>()
            val replacementStarted = CompletableDeferred<Unit>()
            val second = VideoWalk(
                localScope,
                look = { video ->
                    when (video.id) {
                        "n0" -> { replacementStarted.complete(Unit); replacementGate.await() }
                        "n1" -> oldGate.await()
                    }
                },
                checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.VIDEOS,
            )
            second.start(videos("n", 2), owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = "new-run")
            until("replacement under way") { replacementStarted.isCompleted }
            second.stop("video-run")
            assertTrue("stale stop ignored", second.running.value)
            replacementGate.complete(Unit)
            oldGate.complete(Unit)
            until("replacement end") { !second.running.value }
            assertEquals("new-run", checkpoints.load(ScanCheckpointStore.VIDEOS)?.runId)

            // Process death of the first (cancel scope) leaves RUNNING; restore takes only what's left.
            localScope.cancel()
            runBlocking { kotlinx.coroutines.withTimeout(5_000) { localScope.coroutineContext[kotlinx.coroutines.Job]?.join() } }
            // Restore checks the recorded run; put the first's record back (newer replacement finished it).
            checkpoints.save(
                ScanCheckpointStore.VIDEOS, ScanState.RUNNING, saved.data,
                owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = "video-run",
            )
            val restoredScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val restoredAsked = CopyOnWriteArrayList<String>()
            val restored = VideoWalk(
                restoredScope,
                look = { restoredAsked += it.id },
                checkpoints = checkpoints, checkpointKind = ScanCheckpointStore.VIDEOS,
            )
            try {
                assertTrue(restored.restoreInterrupted(ScanCheckpointStore.OWNER_FULL_SCAN, "video-run"))
                until("restored finished") { !restored.running.value && restored.progress.value == null }
                assertFalse("v0 not looked again", "v0" in restoredAsked)
                assertEquals(set.map { it.id }.toSet() - "v0", restoredAsked.toSet())
            } finally {
                restoredScope.cancel()
            }
        } finally {
            localScope.cancel()
        }
    }

    @Test fun gentleWalkMatchesOnlyAndVideoScopeFiltersMatchingTitles() {
        val matched = CopyOnWriteArrayList<String>()
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gentle = VideoWalk(
                localScope,
                look = { matched += "look:${it.id}" },
                match = { matched += "match:${it.id}" },
            )
            gentle.start(listOf(testSong("v", video = true)), width = 1, owner = ScanCheckpointStore.OWNER_FULL_SCAN, gentle = true)
            until("gentle end") { !gentle.running.value }
            assertEquals(listOf("match:v"), matched.toList())
        } finally {
            localScope.cancel()
        }

        val world = TestScanWorld(scope)
        world.sets[MeasureScope.LIBRARY] = listOf(testSong("s"), testSong("v1", video = true), testSong("v2", video = true))
        world.sets[MeasureScope.LIKED] = listOf(testSong("v1", video = true))
        world.sets[MeasureScope.PHONE] = listOf(testSong("local:abc", video = true))
        world.sets[MeasureScope.DOWNLOADED] = listOf(testSong("d1", video = true), testSong("d2"))
        runBlocking {
            assertEquals(setOf("v1", "v2"), VideoScope.LIBRARY.videos(world).map { it.id }.toSet())
            assertEquals(setOf("d1"), VideoScope.DOWNLOADED.videos(world).map { it.id }.toSet())
            assertTrue("local files have no YouTube video", VideoScope.PHONE.videos(world).isEmpty())
            assertEquals(listOf("v1"), VideoScope.LIKED.videos(world).map { it.id })
        }
    }
}
