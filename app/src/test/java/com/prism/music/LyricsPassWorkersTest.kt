package com.prism.music

import com.prism.music.download.PassWorkers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * "Get missing lyrics" works on a few songs at once ([PassWorkers]): every song once, no more at a time than asked, and a
 * Stop lets the songs under way finish (their lyrics are saved) while no new one starts. What's left to carry on from is
 * the songs not done, whatever order the ones under way finished in.
 */
class LyricsPassWorkersTest {
    @Test
    fun everySongOnceAndNoMoreAtATimeThanAsked() = runBlocking {
        val items = (0 until 20).toList()
        val seen = Collections.synchronizedList(mutableListOf<Int>())
        val now = AtomicInteger()
        val most = AtomicInteger()
        withContext(Dispatchers.Default) {
            PassWorkers.run(items, 3, go = { true }) { i ->
                most.accumulateAndGet(now.incrementAndGet()) { a, b -> maxOf(a, b) }
                delay(10L + (i % 4) * 7L)
                now.decrementAndGet()
                seen += i
            }
        }
        assertEquals(items, seen.sorted())
        assertEquals(3, most.get())
    }

    @Test
    fun oneAtATimeGoesInOrder() = runBlocking {
        val seen = Collections.synchronizedList(mutableListOf<Int>())
        withContext(Dispatchers.Default) {
            PassWorkers.run((0 until 8).toList(), 1, go = { true }) { i -> delay((8 - i).toLong()); seen += i }
        }
        assertEquals((0 until 8).toList(), seen)
    }

    @Test
    fun aStopLetsTheSongsUnderWayFinishAndStartsNoMore() = runBlocking {
        val items = (0 until 12).toList()
        val stop = AtomicBoolean(false)
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val left = LinkedHashMap<Int, Int>().apply { items.forEach { put(it, it) } }
        val lock = Any()
        var done = 0
        withContext(Dispatchers.Default) {
            PassWorkers.run(items, 3, go = { !stop.get() }) { i ->
                started += i
                // The Stop comes as song 4 starts, with 3 (and perhaps 5) under way too; the later ones finish first.
                if (i == 4) stop.set(true)
                delay(if (i < 3) 5L else (6 - i) * 40L)
                // As the pass does: counted, and dropped from what's left by its id, only once it's done.
                synchronized(lock) { done++; left.remove(i) }
            }
        }
        // Nothing started after the Stop but what was already under way, and each of those finished.
        assertTrue("started $started", started.size in 5..6 && started.sorted() == (0 until started.size).toList())
        assertEquals(started.size, done)
        // What's left is exactly the songs never started, in order, to carry on from.
        assertEquals((started.size until items.size).toList(), left.keys.toList())
    }

    @Test
    fun aStopBeforeAnythingStartsDoesNothing() = runBlocking {
        val ran = AtomicInteger()
        PassWorkers.run((0 until 5).toList(), 3, go = { false }) { ran.incrementAndGet() }
        assertEquals(0, ran.get())
        PassWorkers.run(emptyList<Int>(), 3, go = { true }) { ran.incrementAndGet() }
        assertEquals(0, ran.get())
    }
}
