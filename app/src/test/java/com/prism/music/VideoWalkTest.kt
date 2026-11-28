package com.prism.music

import com.prism.music.data.VideoWalk
import com.prism.music.data.model.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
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
}
