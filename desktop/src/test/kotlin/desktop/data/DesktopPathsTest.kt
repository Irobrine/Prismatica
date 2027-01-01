package desktop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DesktopPathsTest {
    @Test
    fun theDataFolderIsLocalAppDataPrism() {
        assertEquals(File("C:\\Users\\someone\\AppData\\Local", "Prism"),
            DesktopPaths.resolve(property = null, localAppData = "C:\\Users\\someone\\AppData\\Local", home = "C:\\Users\\someone", appPath = null))
    }

    @Test
    fun theSystemPropertyWins() {
        assertEquals(File("D:\\elsewhere"), DesktopPaths.resolve(property = "D:\\elsewhere", localAppData = "C:\\x", home = "C:\\y", appPath = null))
    }

    @Test
    fun withoutLocalAppDataItStaysInTheHomeFolder() {
        assertEquals(File("/home/someone", ".prism"), DesktopPaths.resolve(property = null, localAppData = null, home = "/home/someone", appPath = null))
    }

    @Test
    fun anInstalledAppKeepsItsDataInsideItsInstallFolder() {
        val dir = Files.createTempDirectory("prism-install-").toFile()
        try {
            val install = File(dir, "PrismaticaApp").apply { mkdirs() }
            val exe = File(install, "Prismatica.exe").apply { writeText("") }
            assertEquals(File(install, "Prism"), DesktopPaths.resolve(property = null, localAppData = "C:\\Users\\someone\\AppData\\Local", home = "C:\\Users\\someone", appPath = exe.path))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** The test task points prism.data into the build folder: no test writes to the real one. */
    @Test
    fun testsNeverUseTheRealFolder() {
        val real = System.getenv("LOCALAPPDATA")?.let { File(it, "Prism").canonicalPath }
        val now = DesktopPaths.dataDir.canonicalPath
        assertTrue(now, now.replace('\\', '/').contains("/build/test-data"))
        if (real != null) assertFalse(now.startsWith(real))
        assertEquals(File(DesktopPaths.dataDir, "prism.db"), DesktopPaths.databaseFile)
    }

    /**
     * The listener's data travels inside the installed app's folder (`PrismaticaApp\Prism`), so an install on another
     * drive keeps its library and sign-in with it.
     */
    @Test
    fun theInstallerKeepsPrismInsideItsDataFolder() {
        val build = File("build.gradle.kts").readText()
        val named = Regex("""installationPath = "([^"]+)"""").find(build)?.groupValues?.get(1)
        val dir = Files.createTempDirectory("prism-install-").toFile()
        try {
            val install = File(dir, named ?: Regex("""packageName = "([^"]+)"""").find(build)!!.groupValues[1]).apply { mkdirs() }
            val exe = File(install, "Prismatica.exe").apply { writeText("") }
            val data = DesktopPaths.resolve(property = null, localAppData = "C:/Users/someone/AppData/Local", home = "C:/Users/someone", appPath = exe.path)
            assertTrue("$data is not inside the install folder $install", data.startsWith(install))
        } finally {
            dir.deleteRecursively()
        }
    }
}
