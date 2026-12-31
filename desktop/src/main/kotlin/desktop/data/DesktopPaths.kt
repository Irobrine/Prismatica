package desktop.data

import java.io.File

/**
 * Where Prism Desktop keeps its data: `%LOCALAPPDATA%\Prism` on Windows (not Roaming: a play history and caches don't
 * belong on a roaming profile), beside the installed app's folder (`PrismaticaApp` + `Prism`, so an install on another
 * drive keeps its library, downloads and phone transfers on that drive). The system property `prism.data` overrides it,
 * and the test task always sets it, so a test never writes to the real folder.
 */
object DesktopPaths {
    const val DATA_PROPERTY = "prism.data"

    /** The data folder, made if missing. */
    val dataDir: File get() = resolve().apply { mkdirs() }

    /** The database, the phone's file name (`prism.db`), with its -wal and -shm beside it. */
    val databaseFile: File get() = File(dataDir, "prism.db")

    /** Copies kept before anything replaces the database (a phone library brought in). */
    val keptDir: File get() = File(dataDir, "kept").apply { mkdirs() }

    /** Scratch space (a backup being read), emptied by whoever made it. */
    val workDir: File get() = File(dataDir, "work").apply { mkdirs() }

    /**
     * The folder for [property] (`-Dprism.data`), else beside the installed app (`jpackage.app-path`'s folder's
     * parent + `Prism`), else [localAppData] (`%LOCALAPPDATA%`) + `Prism`, else a folder in [home] (a system without
     * it; the desktop is Windows-only for now).
     */
    internal fun resolve(
        property: String? = System.getProperty(DATA_PROPERTY),
        localAppData: String? = System.getenv("LOCALAPPDATA"),
        home: String = System.getProperty("user.home", "."),
        appPath: String? = System.getProperty("jpackage.app-path"),
    ): File = when {
        !property.isNullOrBlank() -> File(property)
        !appPath.isNullOrBlank() -> besideInstall(appPath) ?: fallback(localAppData, home)
        else -> fallback(localAppData, home)
    }

    private fun fallback(localAppData: String?, home: String): File =
        if (!localAppData.isNullOrBlank()) File(localAppData, "Prism") else File(home, ".prism")

    /** The data folder beside the install folder (`.../PrismaticaApp` -> `.../Prism`), matching Prism.cfg's start archive. */
    private fun besideInstall(appPath: String): File? {
        val exe = File(appPath)
        if (!exe.isFile) return null
        val install = exe.absoluteFile.parentFile ?: return null
        val parent = install.parentFile ?: return null
        return File(parent, "Prism")
    }
}
