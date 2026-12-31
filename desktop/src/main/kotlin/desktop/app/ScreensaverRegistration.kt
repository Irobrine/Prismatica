package desktop.app

/**
 * Prism as the Windows screensaver: the helper for the current user's `SCRNSAVE.EXE` value under
 * `HKCU\Control Panel\Desktop` (no admin). It never writes `ScreenSaveActive`, `ScreenSaveTimeOut` or any other
 * desktop value: turning the screensaver on or off, and its wait, stay the listener's own Windows settings.
 *
 * Installed app only, Windows only, and a no-op in tests/development (no `jpackage.app-path`, or a separate
 * `prism.data` folder). The pure plan/restore functions and registry argument builders are tested with made-up values.
 */
object ScreensaverRegistration {
    const val DESKTOP_KEY = "HKCU\\Control Panel\\Desktop"
    const val VALUE_NAME = "SCRNSAVE.EXE"

    /** One registry change: set SCRNSAVE.EXE to [path], or delete it. */
    sealed interface RegOp {
        data class Set(val path: String) : RegOp
        data object Delete : RegOp
    }

    /** The changes to go from [current] to [target] (null: no Prism screensaver). Nothing when already so. */
    fun plan(current: String?, target: String?): List<RegOp> {
        val cur = current?.takeIf { it.isNotBlank() }
        val want = target?.takeIf { it.isNotBlank() }
        return when {
            want == cur -> emptyList()
            want == null -> if (cur == null) emptyList() else listOf(RegOp.Delete)
            else -> listOf(RegOp.Set(want))
        }
    }

    /** The changes that put back [previous] (null: delete SCRNSAVE.EXE). */
    fun restorePlan(previous: String?): List<RegOp> =
        if (previous.isNullOrBlank()) listOf(RegOp.Delete) else listOf(RegOp.Set(previous))

    /** The `reg.exe` arguments for [op]. Only ever touches SCRNSAVE.EXE. */
    fun regArgs(op: RegOp): List<String> = when (op) {
        is RegOp.Set -> WindowsRegistration.addArgs(WindowsRegistration.RegValue(DESKTOP_KEY, VALUE_NAME, op.path))
        RegOp.Delete -> listOf("reg", "delete", DESKTOP_KEY, "/v", VALUE_NAME, "/f")
    }

    /** The current SCRNSAVE.EXE value as `reg query` prints it, or null when unset/unreadable. */
    fun current(run: (List<String>) -> String? = WindowsRegistration::runReg): String? {
        val out = run(listOf("reg", "query", DESKTOP_KEY, "/v", VALUE_NAME)) ?: return null
        return parseValue(out)
    }

    /** Reads the `SCRNSAVE.EXE    REG_SZ    <path>` line of `reg query` output. */
    internal fun parseValue(out: String): String? {
        val line = out.lineSequence().firstOrNull { it.contains(VALUE_NAME, ignoreCase = true) } ?: return null
        val m = Regex("""REG_(?:EXPAND_)?SZ\s+(.+)$""", RegexOption.IGNORE_CASE).find(line.trim()) ?: return null
        return m.groupValues[1].trim().trim('"').takeIf { it.isNotEmpty() }
    }

    /**
     * Points SCRNSAVE.EXE at [scrPath] when installed on Windows, writing only when it differs. Returns true when the
     * registry now holds the wanted value (or nothing needed doing). [run]/[windows]/[dataDirProperty] are injectable
     * for tests; nothing is run when not installed.
     */
    fun register(
        scrPath: String? = Relaunch.appPath(),
        dataDirProperty: String? = System.getProperty("prism.data"),
        windows: Boolean = WindowsRegistration.isWindows(),
        installed: Boolean = Relaunch.appPath() != null,
        run: (List<String>) -> String? = WindowsRegistration::runReg,
    ): Boolean {
        if (!windows || !installed || !dataDirProperty.isNullOrBlank() || scrPath.isNullOrBlank()) return false
        val ops = plan(current(run), scrPath)
        if (ops.isEmpty()) return true
        return ops.all { op -> run(regArgs(op)) != null }
    }

    /**
     * Puts back [previous] (null: deletes SCRNSAVE.EXE), the value read before [register]. Same guards as [register].
     */
    fun restore(
        previous: String?,
        dataDirProperty: String? = System.getProperty("prism.data"),
        windows: Boolean = WindowsRegistration.isWindows(),
        installed: Boolean = Relaunch.appPath() != null,
        run: (List<String>) -> String? = WindowsRegistration::runReg,
    ): Boolean {
        if (!windows || !installed || !dataDirProperty.isNullOrBlank()) return false
        val ops = if (previous == null) plan(current(run), null) else restorePlan(previous)
        if (ops.isEmpty()) return true
        return ops.all { op -> run(regArgs(op)) != null }
    }
}
