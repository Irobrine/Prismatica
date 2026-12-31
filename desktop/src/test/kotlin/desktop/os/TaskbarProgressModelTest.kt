package desktop.os

import org.junit.Assert.assertEquals
import org.junit.Test

/** The taskbar's pure progress aggregation. */
class TaskbarProgressModelTest {
    @Test fun noWorkIsNoProgress() {
        val m = TaskbarProgressModel()
        assertEquals(TaskbarSnapshot(TaskbarState.NONE), m.snapshot())
    }

    @Test fun normalWorkIsSummedByBytes() {
        val m = TaskbarProgressModel()
        m.update("a", TaskbarState.NORMAL, value = 10, total = 100)
        m.update("b", TaskbarState.NORMAL, value = 30, total = 100)
        val s = m.snapshot()
        assertEquals(TaskbarState.NORMAL, s.state)
        assertEquals(0.2f, s.fraction, 0.0001f)
        m.remove("a")
        assertEquals(0.3f, m.snapshot().fraction, 0.0001f)
        m.update("b", TaskbarState.NONE)
        assertEquals(TaskbarState.NONE, m.snapshot().state)
    }

    @Test fun errorAndIndeterminateWinAndPausedOnlyWhenAllPaused() {
        val m = TaskbarProgressModel()
        m.update("a", TaskbarState.INDETERMINATE)
        assertEquals(TaskbarState.INDETERMINATE, m.snapshot().state)
        m.update("b", TaskbarState.NORMAL, 5, 10)
        assertEquals("indeterminate wins over normal", TaskbarState.INDETERMINATE, m.snapshot().state)
        m.update("a", TaskbarState.ERROR)
        assertEquals(TaskbarState.ERROR, m.snapshot().state)
        m.update("a", TaskbarState.PAUSED, 1, 10)
        assertEquals("one normal one paused: normal", TaskbarState.NORMAL, m.snapshot().state)
        assertEquals(0.3f, m.snapshot().fraction, 0.0001f)
        m.update("b", TaskbarState.PAUSED, 2, 10)
        assertEquals(TaskbarState.PAUSED, m.snapshot().state)
        assertEquals(0.15f, m.snapshot().fraction, 0.0001f)
        m.clear()
        assertEquals(TaskbarState.NONE, m.snapshot().state)
    }

    @Test fun aZeroTotalContributesNoFraction() {
        val m = TaskbarProgressModel()
        m.update("a", TaskbarState.NORMAL, 0, 0)
        val s = m.snapshot()
        assertEquals(TaskbarState.NORMAL, s.state)
        assertEquals(0f, s.fraction, 0.0001f)
    }
}
