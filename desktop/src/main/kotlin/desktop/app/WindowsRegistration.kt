package desktop.app

import java.util.concurrent.TimeUnit

/**
 * B49: `prism://` links, and Prism in Windows' "Open with" list for music files, registered by the installed app itself
 * under the current user (HKCU\Software\Classes, no admin). It never takes over a file type: Prism is only added to
 * each type's OpenWithProgids, so the app the listener picked stays their default. Runs only from the installed
 * Prism.exe ([Relaunch.appPath]), never from tests or a development run, and writes only when something differs.
 */
object WindowsRegistration {
    const val PROG_ID = "Prism.AudioFile"
    private const val CLASSES = "HKCU\\Software\\Classes"
    const val RUN_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    const val RUN_VALUE_NAME = "Prism"
    const val MINIMIZED_ARG = "--minimized"

    /** One `reg add` call: the key, the value's name (null for the default value) and its data. */
    data class RegValue(val key: String, val name: String?, val data: String)

    fun isWindows(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")

    /** Whether "Start with Windows" can be registered (installed Windows Prism.exe). */
    fun canStartWithWindows(): Boolean = isWindows() && Relaunch.appPath() != null

    /** Command written under [RUN_KEY] so Prism starts hidden in the tray at Windows sign-in. */
    fun startupCommand(exe: String): String = "\"$exe\" $MINIMIZED_ARG"

    /** Reads whether Prism is currently registered under `HKCU\...\Run`. */
    fun isStartWithWindowsEnabled(run: (List<String>) -> String? = ::runReg): Boolean {
        if (!isWindows()) return false
        val out = run(listOf("reg", "query", RUN_KEY, "/v", RUN_VALUE_NAME)) ?: return false
        val exe = Relaunch.appPath()
        return if (exe != null) names(out, exe) else out.contains(RUN_VALUE_NAME, ignoreCase = true)
    }

    /**
     * Enables or disables "Start with Windows" under `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` with
     * `--minimized`. Returns true if the registry reflects the requested state.
     */
    fun setStartWithWindows(
        enabled: Boolean,
        exe: String? = Relaunch.appPath(),
        run: (List<String>) -> String? = ::runReg,
    ): Boolean {
        if (!isWindows()) return false
        return if (enabled) {
            val target = exe?.takeIf { it.isNotBlank() } ?: return false
            run(addArgs(RegValue(RUN_KEY, RUN_VALUE_NAME, startupCommand(target)))) != null
        } else {
            run(listOf("reg", "delete", RUN_KEY, "/v", RUN_VALUE_NAME, "/f"))
            run(listOf("reg", "query", RUN_KEY, "/v", RUN_VALUE_NAME)) == null
        }
    }

    /** Everything Prism registers for [exe], the installed Prism.exe. */
    fun values(exe: String): List<RegValue> {
        val open = "\"$exe\" \"%1\""
        val protocol = listOf(
            RegValue("$CLASSES\\prism", null, "URL:Prism"),
            RegValue("$CLASSES\\prism", "URL Protocol", ""),
            RegValue("$CLASSES\\prism\\DefaultIcon", null, "\"$exe\",0"),
            RegValue("$CLASSES\\prism\\shell\\open\\command", null, open),
        )
        val progId = listOf(
            RegValue("$CLASSES\\$PROG_ID", null, "Prism"),
            RegValue("$CLASSES\\$PROG_ID\\DefaultIcon", null, "\"$exe\",0"),
            RegValue("$CLASSES\\$PROG_ID\\shell\\open\\command", null, open),
        )
        // Only "Open with": an empty value named after the ProgID under each type's OpenWithProgids.
        val openWith = openWithExtensions().map { RegValue("$CLASSES\\.$it\\OpenWithProgids", PROG_ID, "") }
        return protocol + progId + openWith
    }

    /** Every file extension Prism adds itself to "Open with" for (music files and Look files, `.zip` included). */
    internal fun openWithExtensions(): List<String> = (SUPPORTED_AUDIO_EXTENSIONS + LOOK_FILE_EXTENSIONS).sorted()

    /** The `reg.exe` arguments that write [v]. */
    fun addArgs(v: RegValue): List<String> =
        listOf("reg", "add", v.key) + (if (v.name == null) listOf("/ve") else listOf("/v", v.name)) +
            listOf("/t", "REG_SZ", "/d", v.data, "/f")

    /** Registers in the background when run as the installed app and the open command doesn't already name this exe. */
    fun registerIfInstalled(run: (List<String>) -> String? = ::runReg) {
        val exe = Relaunch.appPath() ?: return
        // A copy tried beside the installed one (with a data folder of its own) leaves the installed one's links alone.
        if (!System.getProperty("prism.data").isNullOrBlank()) return
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) return
        Thread({
            runCatching {
                val now = run(listOf("reg", "query", "$CLASSES\\prism\\shell\\open\\command", "/ve")).orEmpty()
                // Check every extension Prism registers for "Open with" (not only .mp3 and Look files): a missing
                // one (an old version's install, a new type such as .zip) must bring the writes on.
                val queries = openWithExtensions().map { ext -> run(listOf("reg", "query", "$CLASSES\\.$ext\\OpenWithProgids", "/v", PROG_ID)) }
                if (needsWrite(now, queries.firstOrNull(), exe, queries.drop(1))) values(exe).forEach { run(addArgs(it)) }
            }
        }, "prism-registration").apply { isDaemon = true }.start()
    }

    /** Whether the registry (as `reg query` printed it) needs writing for [exe]. */
    internal fun needsWrite(
        protocolQuery: String,
        openWithQuery: String?,
        exe: String,
        extraOpenWith: List<String?> = emptyList(),
    ): Boolean = !names(protocolQuery, exe) || openWithQuery == null || extraOpenWith.any { it == null }

    /**
     * Whether [query] names [exe]. reg.exe writes in the console's code page, so a letter like é comes back as other
     * characters: any few stand for each letter outside ASCII, or every start would write the keys again.
     */
    private fun names(query: String, exe: String): Boolean {
        val letters = "\"$exe\"".map { if (it.code < 128) Regex.escape(it.toString()) else "[^\"]{1,4}?" }.joinToString("")
        return Regex(letters, RegexOption.IGNORE_CASE).containsMatchIn(query)
    }

    /**
     * Runs [args]. A quote inside one is written as \" : Java passes it on as it is, where it would end the argument and
     * reg.exe would refuse the call (W3, 1.9.0 check: `prism://` links and "Open with" were never registered).
     */
    internal fun runReg(args: List<String>): String? = runCatching {
        val p = ProcessBuilder(args.map { it.replace("\"", "\\\"") }).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroyForcibly(); null } else if (p.exitValue() == 0) out else null
    }.getOrNull()
}
