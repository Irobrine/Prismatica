package desktop.os

import com.sun.jna.WString
import com.sun.jna.platform.win32.Shell32
import desktop.app.Relaunch

/**
 * Prism's own Windows application identity (AppUserModelID): groups Prism's windows and taskbar button under one id
 * and lets notifications and the Jump List belong to it. Set once, early, by the installed app only: a development
 * run or a test never changes the process identity. Off Windows, or if Windows refuses, it does nothing.
 */
object ShellIdentity {
    const val APP_USER_MODEL_ID = "Prismatica.Prism"

    fun isWindows(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")

    /** Whether this is the installed app (not a development run or a copy with its own data folder). */
    fun isInstalled(appPath: String? = Relaunch.appPath(), dataDirProperty: String? = System.getProperty("prism.data")): Boolean =
        appPath != null && dataDirProperty.isNullOrBlank()

    /**
     * Sets the process's AppUserModelID when installed on Windows. [set] is injectable for tests; nothing is called
     * when not installed, not Windows, or when a separate data folder marks a test copy.
     */
    fun apply(
        appPath: String? = Relaunch.appPath(),
        dataDirProperty: String? = System.getProperty("prism.data"),
        windows: Boolean = isWindows(),
        set: (String) -> Boolean = ::setWindows,
    ): Boolean {
        if (!windows || !isInstalled(appPath, dataDirProperty)) return false
        return runCatching { set(APP_USER_MODEL_ID) }.getOrDefault(false)
    }

    /** The Windows call itself; safe on failure. */
    fun setWindows(id: String): Boolean = runCatching {
        Shell32.INSTANCE.SetCurrentProcessExplicitAppUserModelID(WString(id)).toInt() >= 0
    }.getOrDefault(false)
}
