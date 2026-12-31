package desktop.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Every OpenWith extension is checked before deciding not to write (not only .mp3 and Look files). */
class WindowsRegistrationOpenWithTest {
    private val exe = "C:\\Users\\Test\\AppData\\Local\\PrismaticaApp\\Prism.exe"

    @Test fun allExtensionsIncludingZipAreRegisteredAndChecked() {
        val exts = WindowsRegistration.openWithExtensions()
        assertTrue("zip is a Look file type", "zip" in exts)
        assertTrue(exts.containsAll(SUPPORTED_AUDIO_EXTENSIONS))
        assertTrue(exts.containsAll(LOOK_FILE_EXTENSIONS))
        val v = WindowsRegistration.values(exe)
        for (ext in exts) {
            assertTrue(ext, v.contains(WindowsRegistration.RegValue("HKCU\\Software\\Classes\\.$ext\\OpenWithProgids", WindowsRegistration.PROG_ID, "")))
        }
        // A missing extension anywhere in the list asks for a write, even when the first one is present.
        val current = "    (Default)    REG_SZ    \"$exe\" \"%1\""
        assertTrue(WindowsRegistration.needsWrite(current, "Prism.AudioFile REG_SZ", exe, listOf("ok", null)))
    }

    @Test fun anInstalledRunQueriesEveryExtensionAndWritesWhenOneIsMissing() {
        assumeTrue(System.getProperty("os.name").orEmpty().startsWith("Windows"))
        val app = File.createTempFile("Prism", ".exe")
        val before = listOf("jpackage.app-path", "prism.data").associateWith { System.getProperty(it) }
        val queried = Collections.synchronizedList(ArrayList<List<String>>())
        val added = Collections.synchronizedList(ArrayList<List<String>>())
        val expectedAdds = WindowsRegistration.values(exe).size
        val done = CountDownLatch(expectedAdds)
        try {
            System.setProperty("jpackage.app-path", app.path)
            System.clearProperty("prism.data")
            WindowsRegistration.registerIfInstalled { args ->
                queried += args
                when {
                    args.getOrNull(1) == "query" && args.any { it.contains("prism\\shell\\open\\command") } ->
                        "    (Default)    REG_SZ    \"${app.path}\" \"%1\""
                    args.getOrNull(1) == "query" && args.any { it.contains(".zip\\OpenWithProgids") } -> null
                    args.getOrNull(1) == "query" && args.any { it.contains("OpenWithProgids") } -> "Prism.AudioFile REG_SZ"
                    args.getOrNull(1) == "add" -> { added += args; done.countDown(); "ok" }
                    else -> null
                }
            }
            assertTrue("all registrations written", done.await(5, TimeUnit.SECONDS))
            val extQueries = queried.filter { it.getOrNull(1) == "query" && it.any { a -> a.contains("OpenWithProgids") } }
            assertEquals(WindowsRegistration.openWithExtensions().size, extQueries.size)
            assertTrue(extQueries.any { it.any { a -> a.contains(".zip\\OpenWithProgids") } })
            assertEquals(expectedAdds, added.size)
        } finally {
            before.forEach { (k, v) -> if (v == null) System.clearProperty(k) else System.setProperty(k, v) }
            app.delete()
        }
    }
}
