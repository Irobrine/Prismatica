package desktop.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ambient idle policy and the poll controller. */
class AmbientIdleTest {
    @Test fun dueNeedsPlayingAllowedMinutesAndEnoughIdle() {
        assertTrue(ambientIdleDue(playing = true, allowed = true, minutes = 3, idleMs = 180_000L))
        assertFalse(ambientIdleDue(true, true, 3, 179_999L))
        assertFalse(ambientIdleDue(false, true, 3, 999_999L))
        assertFalse(ambientIdleDue(true, false, 3, 999_999L))
        assertFalse(ambientIdleDue(true, true, 0, 999_999L))
        assertFalse(ambientIdleDue(true, true, AMBIENT_KEEP_PLAYER, 999_999L))
        assertFalse(ambientIdleDue(true, true, 3, null))
        assertTrue(ambientIdleAllowed(3, video = false, singing = false))
        assertFalse(ambientIdleAllowed(3, video = true, singing = false))
        assertFalse(ambientIdleAllowed(3, video = false, singing = true))
        assertFalse(ambientIdleAllowed(0, video = false, singing = false))
        assertFalse(ambientIdleAllowed(3, video = false, singing = false, enabled = false))
    }

    @Test fun theControllerFiresOncePerQuietSpellAndResets() {
        var playing = true
        var allowed = true
        var minutes = 3
        var idle: Long? = 180_000L
        var fired = 0
        val c = AmbientIdleController({ playing }, { allowed }, { minutes }, { idle }) { fired++ }
        assertTrue(c.poll())
        assertEquals(1, fired)
        assertFalse("doesn't fire again while still due", c.poll())
        assertEquals(1, fired)
        // Not due: resets, so the next quiet spell fires again.
        idle = 10_000L
        assertFalse(c.poll())
        idle = 180_000L
        assertTrue(c.poll())
        assertEquals(2, fired)
        // Disabled (video, singing, keep player): never due.
        allowed = false
        c.reset()
        assertFalse(c.poll())
        assertEquals(2, fired)
        // Null idle time is never due.
        allowed = true
        idle = null
        assertFalse(c.poll())
        assertEquals(2, fired)
    }
}
