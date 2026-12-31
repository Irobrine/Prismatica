package desktop.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The screensaver registry helper: pure plans and only SCRNSAVE.EXE ever written. */
class ScreensaverRegistrationTest {
    private val scr = "C:\\Users\\Test\\AppData\\Local\\PrismaticaApp\\Prism.scr"

    @Test fun thePlanOnlyChangesWhenTheValueDiffers() {
        assertEquals(emptyList<ScreensaverRegistration.RegOp>(), ScreensaverRegistration.plan(null, null))
        assertEquals(emptyList<ScreensaverRegistration.RegOp>(), ScreensaverRegistration.plan(scr, scr))
        assertEquals(listOf(ScreensaverRegistration.RegOp.Set(scr)), ScreensaverRegistration.plan(null, scr))
        assertEquals(listOf(ScreensaverRegistration.RegOp.Set(scr)), ScreensaverRegistration.plan("C:\\old.scr", scr))
        assertEquals(listOf(ScreensaverRegistration.RegOp.Delete), ScreensaverRegistration.plan(scr, null))
        assertEquals(listOf(ScreensaverRegistration.RegOp.Set("C:\\old.scr")), ScreensaverRegistration.restorePlan("C:\\old.scr"))
        assertEquals(listOf(ScreensaverRegistration.RegOp.Delete), ScreensaverRegistration.restorePlan(null))
    }

    @Test fun theRegistryArgumentsNeverTouchActiveOrTimeout() {
        val set = ScreensaverRegistration.regArgs(ScreensaverRegistration.RegOp.Set(scr)).joinToString(" ")
        assertTrue(set.contains(ScreensaverRegistration.DESKTOP_KEY))
        assertTrue(set.contains(ScreensaverRegistration.VALUE_NAME))
        assertTrue(set.contains(scr))
        val del = ScreensaverRegistration.regArgs(ScreensaverRegistration.RegOp.Delete).joinToString(" ")
        assertTrue(del.contains("reg delete"))
        assertTrue(del.contains(ScreensaverRegistration.VALUE_NAME))
        for (args in listOf(set, del)) {
            assertFalse(args.contains("ScreenSaveActive", ignoreCase = true))
            assertFalse(args.contains("ScreenSaveTimeOut", ignoreCase = true))
            assertFalse(args.contains("ScreenSaverIsSecure", ignoreCase = true))
        }
    }

    @Test fun readsTheValueFromRegQueryOutput() {
        val out = "\r\nHKEY_CURRENT_USER\\Control Panel\\Desktop\r\n    SCRNSAVE.EXE    REG_SZ    C:\\Apps\\Prism.scr\r\n\r\n"
        assertEquals("C:\\Apps\\Prism.scr", ScreensaverRegistration.parseValue(out))
        assertEquals("C:\\Apps\\Prism.scr", ScreensaverRegistration.parseValue("    SCRNSAVE.EXE    REG_SZ    \"C:\\Apps\\Prism.scr\""))
        assertNull(ScreensaverRegistration.parseValue("nothing here"))
        val fakeRun: (List<String>) -> String? = { out }
        assertEquals("C:\\Apps\\Prism.scr", ScreensaverRegistration.current(fakeRun))
    }

    @Test fun nothingRunsInDevelopmentOrTestsAndInstalledWritesOnlyWithInjectedRun() {
        var ran = false
        val never: (List<String>) -> String? = { ran = true; null }
        assertFalse(ScreensaverRegistration.register(scrPath = scr, dataDirProperty = null, windows = true, installed = false, run = never))
        assertFalse(ScreensaverRegistration.register(scrPath = scr, dataDirProperty = null, windows = false, installed = true, run = never))
        assertFalse(ScreensaverRegistration.register(scrPath = scr, dataDirProperty = "C:/data", windows = true, installed = true, run = never))
        assertFalse(ScreensaverRegistration.restore(null, dataDirProperty = null, windows = false, installed = true, run = never))
        assertFalse(ran)

        val calls = ArrayList<List<String>>()
        val fakeRun: (List<String>) -> String? = { args ->
            calls += args
            if (args.size >= 2 && args[1] == "query") "    SCRNSAVE.EXE    REG_SZ    C:\\old.scr" else "ok"
        }
        assertTrue(ScreensaverRegistration.register(scrPath = scr, dataDirProperty = null, windows = true, installed = true, run = fakeRun))
        assertEquals(2, calls.size)
        assertTrue(calls[0].contains("query"))
        assertTrue(calls[1].contains("add"))
        assertTrue(calls[1].any { it.contains(scr) })
        assertNotNull(calls[1].firstOrNull { it.contains(ScreensaverRegistration.VALUE_NAME) })

        val calls2 = ArrayList<List<String>>()
        val fakeRun2: (List<String>) -> String? = { args -> calls2 += args; if (args.getOrNull(1) == "query") null else "ok" }
        assertTrue(ScreensaverRegistration.restore("C:\\old.scr", dataDirProperty = null, windows = true, installed = true, run = fakeRun2))
        assertTrue(calls2.any { it.getOrNull(1) == "add" && it.any { a -> a.contains("old.scr") } })
    }
}
