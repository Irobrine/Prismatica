package com.prism.music.data

import com.prism.music.data.prefs.CapAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class DataUsageLogicTest {
    @Test
    fun `periodStart returns current month when on or after resetDay`() {
        assertEquals(LocalDate.of(2026, 12, 1), DataUsageLogic.periodStart(LocalDate.of(2026, 12, 1), 1))
        assertEquals(LocalDate.of(2026, 12, 15), DataUsageLogic.periodStart(LocalDate.of(2026, 12, 16), 15))
        assertEquals(LocalDate.of(2026, 12, 15), DataUsageLogic.periodStart(LocalDate.of(2026, 12, 15), 15))
    }

    @Test
    fun `periodStart returns previous month when before resetDay`() {
        assertEquals(LocalDate.of(2026, 11, 15), DataUsageLogic.periodStart(LocalDate.of(2026, 12, 14), 15))
        assertEquals(LocalDate.of(2025, 12, 20), DataUsageLogic.periodStart(LocalDate.of(2026, 1, 5), 20))
    }

    @Test
    fun `periodStart clamps resetDay to 1_28`() {
        assertEquals(LocalDate.of(2026, 2, 28), DataUsageLogic.periodStart(LocalDate.of(2026, 3, 1), 31))
        assertEquals(LocalDate.of(2026, 12, 1), DataUsageLogic.periodStart(LocalDate.of(2026, 12, 1), 0))
    }

    @Test
    fun `evaluateCapTrigger handles off, 90pct, 100pct, and already triggered`() {
        val mb = 1024L * 1024L
        assertEquals(CapTrigger.NONE, DataUsageLogic.evaluateCapTrigger(500 * mb, 0, false, false))
        assertEquals(CapTrigger.NONE, DataUsageLogic.evaluateCapTrigger(89 * mb, 100, false, false))
        assertEquals(CapTrigger.WARN_90, DataUsageLogic.evaluateCapTrigger(90 * mb, 100, false, false))
        assertEquals(CapTrigger.NONE, DataUsageLogic.evaluateCapTrigger(95 * mb, 100, true, false))
        assertEquals(CapTrigger.REACHED_100, DataUsageLogic.evaluateCapTrigger(100 * mb, 100, true, false))
        assertEquals(CapTrigger.REACHED_100, DataUsageLogic.evaluateCapTrigger(105 * mb, 100, false, false))
        assertEquals(CapTrigger.NONE, DataUsageLogic.evaluateCapTrigger(110 * mb, 100, true, true))
    }

    @Test
    fun `evaluateRolloverUndo only undoes what cap turned on`() {
        val noCap = DataUsageLogic.evaluateRolloverUndo(
            dataSaverByCap = false,
            capAction = CapAction.DATA_SAVER,
            currentDataSaver = true,
            currentOfflineFirstMobile = false,
        )
        assertFalse(noCap.turnOffDataSaver)
        assertFalse(noCap.turnOffOfflineFirst)
        assertFalse(noCap.clearByCapFlag)

        val undoSaver = DataUsageLogic.evaluateRolloverUndo(
            dataSaverByCap = true,
            capAction = CapAction.DATA_SAVER,
            currentDataSaver = true,
            currentOfflineFirstMobile = true,
        )
        assertTrue(undoSaver.turnOffDataSaver)
        assertFalse(undoSaver.turnOffOfflineFirst)
        assertTrue(undoSaver.clearByCapFlag)

        val undoOffline = DataUsageLogic.evaluateRolloverUndo(
            dataSaverByCap = true,
            capAction = CapAction.OFFLINE_FIRST,
            currentDataSaver = true,
            currentOfflineFirstMobile = true,
        )
        assertFalse(undoOffline.turnOffDataSaver)
        assertTrue(undoOffline.turnOffOfflineFirst)
        assertTrue(undoOffline.clearByCapFlag)
    }
}
