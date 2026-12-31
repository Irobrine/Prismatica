package desktop.os

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Windows idle time: wrap-safe tick subtraction and an injectable clock. */
class IdleTimeTest {
    private fun clock(last: Int?, now: Long?) = object : IdleClock {
        override fun lastInputTick(): Int? = last
        override fun tickCount64(): Long? = now
    }

    @Test fun theTickCounterWrappingDoesNotMakeIdleTimeNegativeOrHuge() {
        assertEquals(512L, IdleTime.idleFromTicks(0xFFFFFF00.toInt(), 0x1_0000_0100L))
        assertEquals(256L, IdleTime.idleFromTicks(0xFFFFFF00.toInt(), 0L))
        assertEquals(0L, IdleTime.idleFromTicks(1234, 1234L))
        assertEquals(5_000L, IdleTime.idleFromTicks(10_000, 15_000L))
    }

    @Test fun injectedClockValuesAreUsedAndFailuresAreNull() {
        assertEquals(5_000L, IdleTime.idleMs(clock(10_000, 15_000L))!!)
        assertNull(IdleTime.idleMs(clock(null, 15_000L)))
        assertNull(IdleTime.idleMs(clock(10_000, null)))
        assertTrue(IdleTime.isIdle(5_000L, clock(10_000, 15_000L)))
        assertFalse(IdleTime.isIdle(5_001L, clock(10_000, 15_000L)))
        assertFalse(IdleTime.isIdle(0L, clock(null, null)))
    }

    @Test fun aClockThatThrowsIsTreatedAsUnknown() {
        val bad = object : IdleClock {
            override fun lastInputTick(): Int = throw IllegalStateException("made-up")
            override fun tickCount64(): Long = 0
        }
        assertNull(IdleTime.idleMs(bad))
    }
}
