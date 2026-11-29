package com.prism.music

import com.prism.music.playback.MixTempo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.4.2: how a batched decode packs a song's access units into one input buffer (Android 15's large audio frames). The
 * packing is the only part that can be read without a phone: the decode around it is the codec's.
 */
class MixTempoBatchTest {
    /** [sizes] as one buffer's units, then the end of the stream unless [endless]. */
    private fun source(sizes: List<Int>, endless: Boolean = false): Pair<(Int) -> Int, () -> Long> {
        var i = 0
        var time = 0L
        val read: (Int) -> Int = {
            if (i < sizes.size) sizes[i++] else if (endless) sizes.last() else -1
        }
        val clock: () -> Long = { time++.toLong() * 20_000 }
        return read to clock
    }

    @Test fun unitsGoInContiguousAndInOrder() {
        val (read, time) = source(listOf(500, 400, 600))
        val packed = MixTempo.Batched.pack(1024 * 1024, read = read, time = time)
        // Three packets, then the end of the stream as an empty unit after them.
        assertEquals(listOf(0, 500, 900, 1500), packed.map { it.offset })
        assertEquals(listOf(500, 400, 600, 0), packed.map { it.size })
        assertEquals(listOf(0L, 20_000L, 40_000L, 0L), packed.map { it.timeUs })
        assertTrue("the end came with them", packed.last().end)
        assertEquals("the end is an empty unit of its own", 0, packed.last().size)
    }

    @Test fun aBufferHoldsAtMostItsUnits() {
        val (read, time) = source(List(100) { 1000 })
        val packed = MixTempo.Batched.pack(1024 * 1024, read = read, time = time)
        assertEquals(MixTempo.Batched.UNITS, packed.size)
        assertFalse("no end of stream yet", packed.last().end)
    }

    @Test fun aNearlyFullBufferStopsBeforeItOverflows() {
        // Room for two 1000-byte units and a little more: the third would leave less than the reserve, so it waits.
        val (read, time) = source(List(100) { 1000 })
        val packed = MixTempo.Batched.pack(capacity = 2050, reserve = 1060, read = read, time = time)
        assertEquals(1, packed.size)
    }

    @Test fun theEndOfTheStreamIsSaidOnce() {
        val (read, time) = source(listOf(300, 200))
        val packed = MixTempo.Batched.pack(1024 * 1024, read = read, time = time)
        assertEquals(3, packed.size)
        assertEquals(1, packed.count { it.end })
        assertTrue(packed.last().end)
    }

    @Test fun nothingToReadIsNoUnits() {
        val packed = MixTempo.Batched.pack(1024, read = { -1 })
        assertEquals(1, packed.size)
        assertTrue(packed.single().end)
    }
}
