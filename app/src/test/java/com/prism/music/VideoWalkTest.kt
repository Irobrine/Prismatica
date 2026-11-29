package com.prism.music

import com.prism.music.data.VideoWalk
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Settings → "Update music videos" ([VideoWalk]): a walk looks at every music video of its set once, a few at a time when
 * the listener started it; a stop keeps what it looked at and a resume looks only at the rest; and a second start takes
 * the place of a walk already running, which looks at nothing more.
 */
class VideoWalkTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Every look that was asked for, finished or not. */
    private val asked = CopyOnWriteArrayList<String>()

    /** Looks that finished, by video id: how many times each. */
    private val looked = ConcurrentHashMap<String, AtomicInteger>()

    private val finishedCalls = AtomicInteger()

    /** What a look does before it finishes; a test sets it before starting a walk. */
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

    private fun videos(prefix: String, n: Int) = List(n) { Song(id = "$prefix$it", title = "Video $it", isVideo = true) }

    /** Waits for [check] to hold (the walk runs on threads of its own), failing with what was waited for instead of hanging. */
    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!check()) delay(5) }
        } catch (e: Throwable) {
            throw AssertionError("$what: it didn't happen", e)
        }
    }

    @Test fun `a listener's walk looks at a few videos at once and at each one once`() {
        val set = videos("v", 12)
        // The first looks wait until three are under way together: only a walk three wide gets past them.
        val inFlight = AtomicInteger()
        val three = CompletableDeferred<Unit>()
        before = {
            if (inFlight.incrementAndGet() >= VideoWalk.LISTENER_WIDTH) three.complete(Unit)
            withTimeout(5_000) { three.await() }
            inFlight.decrementAndGet()
        }
        walk.start(set + set.take(2) + Song(id = "plain", title = "Not a video"), VideoWalk.LISTENER_WIDTH)
        assertTrue("running is set before the walk launches", walk.running.value)
        until("the walk finished") { !walk.running.value }

        assertTrue("three looks ran at once", three.isCompleted)
        assertEquals(set.map { it.id }.toSet(), looked.keys)
        assertTrue("each video looked at once", looked.values.all { it.get() == 1 })
        assertEquals(set.size, asked.size)
        assertNull(walk.progress.value)
        assertEquals(1, finishedCalls.get())
    }

    @Test fun `a stopped walk keeps its count and a resume looks only at the rest`() {
        val set = videos("v", 8)
        val held = CompletableDeferred<Unit>()
        val hold = AtomicBoolean(true)
        before = { if (hold.get() && it.id == "v4") { held.complete(Unit); awaitCancellation() } }
        walk.start(set)
        until("the walk reached v4") { held.isCompleted }
        walk.stop()

        assertFalse(walk.running.value)
        assertEquals(4 to 8, walk.progress.value)
        assertEquals(0, finishedCalls.get())

        hold.set(false)
        walk.resume()
        until("the resumed walk finished") { walk.progress.value == null && !walk.running.value }

        assertEquals(set.map { it.id }.toSet(), looked.keys)
        assertTrue("each video looked at once", looked.values.all { it.get() == 1 })
        assertEquals(set.size, looked.values.sumOf { it.get() })
        // What the first part looked at wasn't asked for again: only v4, whose look the stop cut short, was asked twice.
        assertEquals(set.size + 1, asked.size)
        assertEquals(1, finishedCalls.get())
    }

    @Test fun `a resume carries on as wide as the walk was started`() {
        val set = videos("v", 9)
        // First part: every look is held, and the stop comes once three are held together.
        val held = AtomicInteger()
        before = { held.incrementAndGet(); awaitCancellation() }
        walk.start(set, VideoWalk.LISTENER_WIDTH)
        until("three looks held at once") { held.get() == VideoWalk.LISTENER_WIDTH }
        walk.stop()
        assertEquals(0 to set.size, walk.progress.value)

        // The resume: its first looks wait until three are under way together, so only a walk three wide finishes.
        val inFlight = AtomicInteger()
        val three = CompletableDeferred<Unit>()
        before = {
            if (inFlight.incrementAndGet() >= VideoWalk.LISTENER_WIDTH) three.complete(Unit)
            withTimeout(5_000) { three.await() }
            inFlight.decrementAndGet()
        }
        walk.resume()
        until("the resumed walk finished") { walk.progress.value == null && !walk.running.value }
        assertTrue("three looks ran at once", three.isCompleted)
        assertEquals(set.map { it.id }.toSet(), looked.keys)
        assertTrue("each video looked at once", looked.values.all { it.get() == 1 })
        assertEquals(1, finishedCalls.get())
    }

    @Test fun `a second start takes the place of the walk running`() {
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
        until("the first walk is looking") { stuck.isCompleted }
        walk.start(second)
        until("the second walk finished") { walk.progress.value == null && !walk.running.value }
        until("the first walk's look was cut short") { cancelled.isCompleted }

        // Let anything the first walk might still do land before counting.
        runBlocking { delay(100) }
        assertEquals(listOf("a0"), asked.filter { it.startsWith("a") })
        assertEquals(second.map { it.id }.toSet(), looked.keys)
        assertTrue("each video looked at once", looked.values.all { it.get() == 1 })
        assertNull(walk.progress.value)
        assertFalse(walk.running.value)
        assertEquals(1, finishedCalls.get())
    }

    @Test fun `a delayed Stop for an older run cannot stop its replacement`() {
        val checkpoints = ScanCheckpointStore(tmp.newFolder("stale-stop-video-checkpoints"))
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val oldStarted = CompletableDeferred<Unit>()
        val replacementStarted = CompletableDeferred<Unit>()
        val oldGate = CompletableDeferred<Unit>()
        val replacementGate = CompletableDeferred<Unit>()
        val walk = VideoWalk(
            localScope,
            look = { video ->
                when {
                    video.id.startsWith("a") -> { oldStarted.complete(Unit); oldGate.await() }
                    video.id.startsWith("b") -> { replacementStarted.complete(Unit); replacementGate.await() }
                }
            },
            checkpoints = checkpoints,
            checkpointKind = ScanCheckpointStore.VIDEOS,
        )
        try {
            walk.start(videos("a", 2), owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = "old-video-run")
            until("the old walk") { oldStarted.isCompleted }
            assertEquals("old-video-run", checkpoints.load(ScanCheckpointStore.VIDEOS)?.runId)
            walk.stop("old-video-run")
            assertEquals(ScanState.STOPPED, checkpoints.load(ScanCheckpointStore.VIDEOS)?.state)

            walk.start(
                videos("b", 2), owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = "replacement-video-run",
            )
            until("the replacement") { replacementStarted.isCompleted }
            val replacement = checkpoints.load(ScanCheckpointStore.VIDEOS)
            assertEquals(ScanState.RUNNING, replacement?.state)
            assertEquals("replacement-video-run", replacement?.runId)

            walk.stop("old-video-run")
            assertTrue("the stale Stop leaves the replacement running", walk.running.value)
            assertEquals(0 to 2, walk.progress.value)
            assertEquals("and leaves its checkpoint untouched", replacement, checkpoints.load(ScanCheckpointStore.VIDEOS))

            replacementGate.complete(Unit)
            until("the replacement's end") { !walk.running.value }
            val done = checkpoints.load(ScanCheckpointStore.VIDEOS)!!
            assertEquals(ScanState.DONE, done.state)
            assertEquals("replacement-video-run", done.runId)
        } finally {
            oldGate.complete(Unit)
            replacementGate.complete(Unit)
            localScope.cancel()
        }
    }

    @Test fun `a process-interrupted walk resumes only videos not counted done`() {
        val set = videos("v", 6)
        val checkpoints = ScanCheckpointStore(tmp.newFolder("video-checkpoints"))
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val atSecond = CompletableDeferred<Unit>()
        val first = VideoWalk(
            firstScope,
            look = { if (it.id == "v1") { atSecond.complete(Unit); awaitCancellation() } },
            checkpoints = checkpoints,
            checkpointKind = ScanCheckpointStore.VIDEOS,
        )
        try {
            // FullScan owns a one-at-a-time walk too, so this makes the one completed video deterministic.
            first.start(set, owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = "video-run")
            until("the first video was counted and the second started") { atSecond.isCompleted }
            val saved = checkpoints.load(ScanCheckpointStore.VIDEOS)!!
            assertEquals(ScanState.RUNNING, saved.state)
            assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, saved.owner)
            assertEquals("video-run", saved.runId)
            val snapshot = scanJson.decodeFromString(VideoScanSnapshot.serializer(), saved.data)
            assertEquals(set.map { it.id }.toSet(), snapshot.targets.map { it.id }.toSet())
            assertEquals(setOf("v0"), snapshot.done)
            assertEquals(1, snapshot.width)
            assertTrue(snapshot.listener)

            // Process death: cancel the scope without telling the walk to stop.
            firstScope.cancel()
            runBlocking { firstScope.coroutineContext.job.join() }
            assertEquals(ScanState.RUNNING, checkpoints.load(ScanCheckpointStore.VIDEOS)!!.state)

            val looked = CopyOnWriteArrayList<String>()
            val second = VideoWalk(
                secondScope,
                look = { looked += it.id },
                checkpoints = checkpoints,
                checkpointKind = ScanCheckpointStore.VIDEOS,
            )
            assertFalse("a manual restore must not take a FullScan-owned walk", second.restoreInterrupted())
            assertFalse(
                "an older run's Stop cannot claim this checkpoint",
                second.restoreInterrupted(ScanCheckpointStore.OWNER_FULL_SCAN, expectedRunId = "older-video-run"),
            )
            assertEquals("a refused restore leaves the record untouched", saved, checkpoints.load(ScanCheckpointStore.VIDEOS))
            assertFalse(second.running.value)
            assertTrue(looked.isEmpty())
            assertTrue(second.restoreInterrupted(ScanCheckpointStore.OWNER_FULL_SCAN, expectedRunId = "video-run"))
            assertEquals(1 to set.size, second.progress.value)
            until("the restored walk finished") { !second.running.value }
            assertEquals(set.drop(1).map { it.id }, looked)
            val done = checkpoints.load(ScanCheckpointStore.VIDEOS)!!
            assertEquals(ScanState.DONE, done.state)
            assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, done.owner)
            assertEquals("video-run", done.runId)
            assertEquals(
                set.map { it.id }.toSet(),
                scanJson.decodeFromString(VideoScanSnapshot.serializer(), done.data).done,
            )
        } finally {
            firstScope.cancel()
            secondScope.cancel()
        }
    }

    @Test fun `a stopped walk is not restored after process death`() {
        val checkpoints = ScanCheckpointStore(tmp.newFolder("stopped-video-checkpoints"))
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val atSecond = CompletableDeferred<Unit>()
        val first = VideoWalk(
            firstScope,
            look = { if (it.id == "v1") { atSecond.complete(Unit); awaitCancellation() } },
            checkpoints = checkpoints,
            checkpointKind = ScanCheckpointStore.VIDEOS,
        )
        try {
            first.start(videos("v", 4), owner = ScanCheckpointStore.OWNER_FULL_SCAN)
            until("the walk reached its second video") { atSecond.isCompleted }
            first.stop()
            val saved = checkpoints.load(ScanCheckpointStore.VIDEOS)!!
            assertEquals(ScanState.STOPPED, saved.state)
            assertEquals(setOf("v0"), scanJson.decodeFromString(VideoScanSnapshot.serializer(), saved.data).done)
            firstScope.cancel()
            runBlocking { firstScope.coroutineContext.job.join() }

            val looked = CopyOnWriteArrayList<String>()
            val second = VideoWalk(
                secondScope,
                look = { looked += it.id },
                checkpoints = checkpoints,
                checkpointKind = ScanCheckpointStore.VIDEOS,
            )
            assertFalse(second.restoreInterrupted(ScanCheckpointStore.OWNER_FULL_SCAN))
            assertTrue(looked.isEmpty())
            assertEquals(ScanState.STOPPED, checkpoints.load(ScanCheckpointStore.VIDEOS)!!.state)
        } finally {
            firstScope.cancel()
            secondScope.cancel()
        }
    }

    @Test fun `a manual resume clears a former FullScan owner`() {
        val checkpoints = ScanCheckpointStore(tmp.newFolder("resumed-video-checkpoints"))
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val held = CompletableDeferred<Unit>()
        val hold = AtomicBoolean(true)
        val walk = VideoWalk(
            localScope,
            look = {
                if (hold.get() && it.id == "v1") {
                    held.complete(Unit)
                    awaitCancellation()
                }
            },
            checkpoints = checkpoints,
            checkpointKind = ScanCheckpointStore.VIDEOS,
        )
        try {
            walk.start(videos("v", 4), owner = ScanCheckpointStore.OWNER_FULL_SCAN)
            until("the FullScan walk reached its second video") { held.isCompleted }
            walk.stop()
            assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, checkpoints.load(ScanCheckpointStore.VIDEOS)!!.owner)

            hold.set(false)
            walk.resume()
            assertEquals(1 to 4, walk.progress.value)
            assertNull("a one-at-a-time manual resume is no longer a FullScan child", checkpoints.load(ScanCheckpointStore.VIDEOS))
            until("the manually resumed walk finished") { !walk.running.value }
            assertNull(checkpoints.load(ScanCheckpointStore.VIDEOS))
        } finally {
            localScope.cancel()
        }
    }

    @Test fun `a running checkpoint with no videos left finishes as DONE`() {
        val checkpoints = ScanCheckpointStore(tmp.newFolder("finished-video-checkpoints"))
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val looked = CopyOnWriteArrayList<String>()
        val walk = VideoWalk(
            localScope,
            look = { looked += it.id },
            checkpoints = checkpoints,
            checkpointKind = ScanCheckpointStore.VIDEOS,
        )
        try {
            val target = videos("v", 1).single()
            val snapshot = VideoScanSnapshot(listOf(target), setOf(target.id), 1, true)
            checkpoints.save(
                ScanCheckpointStore.VIDEOS, ScanState.RUNNING,
                scanJson.encodeToString(VideoScanSnapshot.serializer(), snapshot),
                ScanCheckpointStore.OWNER_FULL_SCAN,
            )
            assertFalse(walk.restoreInterrupted(ScanCheckpointStore.OWNER_FULL_SCAN))
            assertTrue(looked.isEmpty())
            val done = checkpoints.load(ScanCheckpointStore.VIDEOS)!!
            assertEquals(ScanState.DONE, done.state)
            assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, done.owner)
        } finally {
            localScope.cancel()
        }
    }

    @Test fun `a malformed video checkpoint is discarded`() {
        val checkpoints = ScanCheckpointStore(tmp.newFolder("malformed-video-checkpoints"))
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val walk = VideoWalk(
            localScope,
            look = {},
            checkpoints = checkpoints,
            checkpointKind = ScanCheckpointStore.VIDEOS,
        )
        try {
            checkpoints.save(ScanCheckpointStore.VIDEOS, ScanState.RUNNING, "{not json")
            assertFalse(walk.restoreInterrupted())
            assertNull(checkpoints.load(ScanCheckpointStore.VIDEOS))
        } finally {
            localScope.cancel()
        }
    }

    @Test fun `an automatic one-at-a-time walk leaves no restart checkpoint`() {
        val checkpoints = ScanCheckpointStore(tmp.newFolder("automatic-video-checkpoints"))
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val automatic = VideoWalk(
            localScope,
            look = {},
            checkpoints = checkpoints,
            checkpointKind = ScanCheckpointStore.VIDEOS,
        )
        try {
            automatic.start(videos("auto", 3))
            until("the automatic walk finished") { !automatic.running.value }
            assertNull(checkpoints.load(ScanCheckpointStore.VIDEOS))
        } finally {
            localScope.cancel()
        }
    }
}
