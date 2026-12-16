package com.prism.music.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Test

class EffectivePreloadTest {
    @Test
    fun `when dataSaving is true, effectivePreload is always START`() {
        for (stored in Preload.entries) {
            assertEquals(Preload.START, effectivePreload(stored, dataSaving = true))
        }
    }

    @Test
    fun `when dataSaving is false, effectivePreload preserves stored setting`() {
        for (stored in Preload.entries) {
            assertEquals(stored, effectivePreload(stored, dataSaving = false))
        }
    }

    @Test
    fun `shouldRunBackgroundWork is false when dataSaving is true and true when false`() {
        assertEquals(false, shouldRunBackgroundWork(dataSaving = true))
        assertEquals(true, shouldRunBackgroundWork(dataSaving = false))
    }
}
