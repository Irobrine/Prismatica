package com.prism.music

import com.prism.music.data.lyrics.InOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * "Get missing lyrics" asked the word-by-word sources one after another; now they're raced with a head start each
 * ([InOrder.first]). The choice has to stay the one asking in turn made: the first source in order with an answer
 * that's taken, whichever answers first.
 */
class LyricsPassOrderTest {
    /** One source: how long it takes, and what it answers ("ok…" is taken, "no…" is passed over, null is nothing). */
    private data class Source(val ms: Long, val answer: String?)

    private fun sequential(sources: List<Source>): String? = sources.firstNotNullOfOrNull { it.answer?.takeIf { a -> a.startsWith("ok") } }

    @Test
    fun theWinnerIsTheOneAskingInTurnPicks() = runBlocking {
        val timings = listOf(0L, 20L, 90L)
        val answers = listOf(null, "no", "ok")
        val one = timings.flatMap { t -> answers.map { a -> t to a } }
        // Every mix of three sources' timings and answers, each answer naming its source so a wrong pick shows.
        val cases = one.flatMap { a -> one.flatMap { b -> one.map { c -> listOf(a, b, c) } } }.map { set ->
            set.mapIndexed { i, (t, a) -> Source(t, a?.let { "$it$i" }) }
        }
        val results = cases.map { sources ->
            async(Dispatchers.Default) {
                val taken = Collections.synchronizedList(mutableListOf<Int>())
                val inTake = AtomicInteger()
                val got = InOrder.first(sources.size, headStartMs = 40, ask = { i -> delay(sources[i].ms); sources[i].answer }, take = { i, a ->
                    assertEquals("one answer taken at a time", 1, inTake.incrementAndGet())
                    taken += i
                    inTake.decrementAndGet()
                    a?.takeIf { it.startsWith("ok") }
                })
                Triple(sources, got, taken.toList())
            }
        }.awaitAll()
        for ((sources, got, taken) in results) {
            assertEquals("$sources", sequential(sources), got)
            // Taken strictly in order, and none after the winner.
            val upTo = sources.indexOfFirst { it.answer?.startsWith("ok") == true }.let { if (it < 0) sources.lastIndex else it }
            assertEquals("$sources", (0..upTo).toList(), taken)
        }
    }

    @Test
    fun aLaterSourceIsAskedWhileAnEarlierOneIsSlow() = runBlocking {
        val asked = LongArray(2) { -1 }
        val start = System.nanoTime()
        val got = InOrder.first(2, headStartMs = 50, ask = { i ->
            asked[i] = (System.nanoTime() - start) / 1_000_000
            if (i == 0) { delay(300); "first" } else "second"
        }, take = { _, a -> a })
        // The second answered long before the first, but the first is first in order.
        assertEquals("first", got)
        assertTrue("second asked after the head start: ${asked[1]} ms", asked[1] in 40L..250L)
        val took = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $took ms", took < 600)
    }

    @Test
    fun anAnswerOnTimeLetsTheNextBeAskedAtOnce() = runBlocking {
        val asked = LongArray(3) { -1 }
        val start = System.nanoTime()
        val got = InOrder.first(3, headStartMs = 5_000, ask = { i ->
            asked[i] = (System.nanoTime() - start) / 1_000_000
            delay(30)
            if (i == 2) "third" else null
        }, take = { _, a -> a })
        assertEquals("third", got)
        assertTrue("none waited out the head start: ${asked.toList()}", asked[2] < 2_000)
    }

    @Test
    fun whatIsStillOutIsDroppedNotWaitedFor() = runBlocking {
        val cancelled = CompletableDeferred<Boolean>()
        val start = System.nanoTime()
        val got = InOrder.first(2, headStartMs = 10, ask = { i ->
            if (i == 0) { delay(100); "first" } else {
                try { delay(10_000); "second" } catch (e: CancellationException) { cancelled.complete(true); throw e }
            }
        }, take = { _, a -> a })
        assertEquals("first", got)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
        assertTrue(withTimeout(2_000) { cancelled.await() })
    }

    @Test
    fun aLaterSourceFailingDoesNotMatterOnceDecided() = runBlocking {
        val got = InOrder.first(2, headStartMs = 10, ask = { i ->
            if (i == 0) { delay(100); "first" } else throw IllegalStateException("down")
        }, take = { _, a -> a })
        assertEquals("first", got)
    }

    @Test
    fun anEarlierSourceFailingFailsAsAskingInTurnDid() {
        runBlocking {
            try {
                InOrder.first(2, headStartMs = 10, ask = { i -> if (i == 0) throw IllegalStateException("down") else "second" }, take = { _, a -> a })
                fail("the first source's failure comes through")
            } catch (e: IllegalStateException) {
                assertEquals("down", e.message)
            }
        }
    }

    @Test
    fun nothingTakenIsNull() = runBlocking {
        assertEquals(null, InOrder.first(0, 10, ask = { "x" }, take = { _, a -> a }))
        assertEquals(null, InOrder.first(3, 10, ask = { null }, take = { _, a: String? -> a }))
    }
}
