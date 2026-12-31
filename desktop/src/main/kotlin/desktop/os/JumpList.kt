package desktop.os

import com.prism.music.R
import com.prism.music.tr
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import desktop.app.Relaunch
import java.nio.file.Files

/** The tasks Prism offers on its Windows taskbar Jump List. */
enum class JumpTaskKind(val id: String) {
    PLAY_PAUSE("play_pause"),
    NEXT("next"),
    PREVIOUS("previous"),
    AMBIENT("ambient"),
    RECOGNIZE("recognize"),
    ;

    companion object {
        fun fromId(raw: String?): JumpTaskKind? = entries.firstOrNull { it.id == raw || it.name.equals(raw, true) }
    }
}

/** One Jump List task: what it is called and the command-line arguments Prism receives when it's picked. */
data class JumpListTask(
    val kind: JumpTaskKind,
    val title: String,
    val description: String,
    val args: List<String>,
)

/** The command-line arguments a Jump List task hands to Prism. */
fun jumpTaskArgs(kind: JumpTaskKind): List<String> = when (kind) {
    JumpTaskKind.PLAY_PAUSE -> listOf("--play-pause")
    JumpTaskKind.NEXT -> listOf("--next")
    JumpTaskKind.PREVIOUS -> listOf("--previous")
    JumpTaskKind.AMBIENT -> listOf("--ambient")
    JumpTaskKind.RECOGNIZE -> listOf("prism://recognize")
}

/** Default task titles from Prism's own strings (overridable in [jumpListTasks] for tests/wording). */
fun defaultJumpTaskTitle(kind: JumpTaskKind): String = when (kind) {
    JumpTaskKind.PLAY_PAUSE -> tr(R.string.widget_play)
    JumpTaskKind.NEXT -> tr(R.string.widget_next)
    JumpTaskKind.PREVIOUS -> tr(R.string.widget_previous)
    JumpTaskKind.AMBIENT -> tr(R.string.tv_ambient_screen)
    JumpTaskKind.RECOGNIZE -> tr(R.string.song_recognition)
}

/** The Jump List's tasks in order, each with its arguments. Pure: the COM writer uses this mapping. */
fun jumpListTasks(titleFor: (JumpTaskKind) -> String = ::defaultJumpTaskTitle): List<JumpListTask> =
    JumpTaskKind.entries.map { kind ->
        val title = titleFor(kind).ifBlank { kind.id }
        JumpListTask(kind, title, title, jumpTaskArgs(kind))
    }

/**
 * Prism's Windows taskbar Jump List: Play/Pause, Next, Previous, Ambient screen and Recognize, written with
 * IShellLink/ICustomDestinationList through JNA. Installed app only (a development run or a test copy leaves the
 * Jump List alone), Windows only, and every failure is silent (noted once on stderr). The tasks hand their arguments
 * to the running Prism through SingleInstance (which runs the background commands without bringing the window up).
 */
object JumpList {
    private const val CLSID_SHELL_LINK = "{00021401-0000-0000-C000-000000000046}"
    private const val IID_SHELL_LINK_W = "{000214F9-0000-0000-C000-000000000046}"
    private const val IID_PERSIST_FILE = "{0000010b-0000-0000-C000-000000000046}"
    private const val CLSID_DESTINATION_LIST = "{77f10cf0-3db5-4966-b520-b7c54fd35ed6}"
    private const val IID_CUSTOM_DESTINATION_LIST = "{6332debf-87b5-4670-90c0-5e57b408a49e}"
    private const val CLSID_OBJECT_COLLECTION = "{2d3468c1-36a7-43b6-ac24-d3f02fd9607a}"
    private const val IID_OBJECT_COLLECTION = "{5632b1a4-e38a-400a-928a-d4cd63230295}"
    private const val IID_OBJECT_ARRAY = "{92CA9DCD-5622-4bba-A805-5E9F541BD8C9}"
    private const val CLSCTX_INPROC_SERVER = 0x1

    // Vtable slots (IUnknown is 0-2).
    private const val VT_QI = 0
    private const val VT_RELEASE = 2
    private const val VT_PERSIST_SAVE = 6
    private const val VT_LINK_SET_DESCRIPTION = 7
    private const val VT_LINK_SET_ARGUMENTS = 11
    private const val VT_LINK_SET_ICON = 17
    private const val VT_LINK_SET_PATH = 20
    private const val VT_DEST_SET_APP_ID = 3
    private const val VT_DEST_BEGIN_LIST = 4
    private const val VT_DEST_ADD_USER_TASKS = 7
    private const val VT_DEST_COMMIT = 8
    private const val VT_DEST_DELETE = 9
    private const val VT_DEST_ABORT = 10
    private const val VT_COLLECTION_ADD_OBJECT = 5

    private val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    internal fun logOnce(what: String, t: Throwable) {
        if (logged.add(what)) System.err.println("Prism jump list: $what: $t")
    }

    /**
     * Writes [tasks] as Prism's Jump List for [exe] under [appId]. Installed Windows app only; returns false without
     * touching anything otherwise or on failure. [run] is injectable for tests.
     */
    fun applyIfInstalled(
        tasks: List<JumpListTask> = jumpListTasks(),
        exe: String? = Relaunch.appPath(),
        appId: String = ShellIdentity.APP_USER_MODEL_ID,
        dataDirProperty: String? = System.getProperty("prism.data"),
        windows: Boolean = ShellIdentity.isWindows(),
        write: (String, String, List<JumpListTask>) -> Unit = ::writeWindows,
    ): Boolean {
        if (!windows || exe.isNullOrBlank() || !dataDirProperty.isNullOrBlank() || tasks.isEmpty()) return false
        return runCatching { write(exe, appId, tasks) }.onFailure { logOnce("apply", it) }.isSuccess
    }

    /** The real COM writer (run on a short-lived STA daemon thread; waits at most two seconds). */
    private fun writeWindows(exe: String, appId: String, tasks: List<JumpListTask>) {
        var failure: Throwable? = null
        val thread = Thread({
            try {
                writeCom(exe, appId, tasks)
            } catch (t: Throwable) {
                failure = t
            }
        }, "prism-jumplist").apply { isDaemon = true; start() }
        runCatching { thread.join(2_000) }
        failure?.let { throw it }
    }

    private fun writeCom(exe: String, appId: String, tasks: List<JumpListTask>) {
        val init = Ole32.INSTANCE.CoInitializeEx(null, Ole32.COINIT_APARTMENTTHREADED).toInt()
        val tempDir = Files.createTempDirectory("prism-jumplist").toFile()
        try {
            if (init < 0) error("CoInitializeEx failed: 0x%08X".format(init))
            val collection = create(CLSID_OBJECT_COLLECTION, IID_OBJECT_COLLECTION)
            var dest: Pointer? = null
            try {
                for ((index, task) in tasks.withIndex()) {
                    val lnk = java.io.File(tempDir, "task-${index + 1}.lnk")
                    val link = create(CLSID_SHELL_LINK, IID_SHELL_LINK_W)
                    try {
                        checkHr(vcall(link, VT_LINK_SET_PATH, WString(exe)), "SetPath")
                        checkHr(vcall(link, VT_LINK_SET_ARGUMENTS, WString(task.args.joinToString(" "))), "SetArguments")
                        checkHr(vcall(link, VT_LINK_SET_DESCRIPTION, WString(task.description)), "SetDescription")
                        runCatching { checkHr(vcall(link, VT_LINK_SET_ICON, WString(exe), 0), "SetIconLocation") }
                        val persist = queryInterface(link, IID_PERSIST_FILE)
                        try {
                            checkHr(vcall(persist, VT_PERSIST_SAVE, WString(lnk.absolutePath), 0), "IPersistFile.Save")
                        } finally {
                            release(persist)
                        }
                        checkHr(vcall(collection, VT_COLLECTION_ADD_OBJECT, link), "IObjectCollection.AddObject")
                    } finally {
                        release(link)
                    }
                }
                dest = create(CLSID_DESTINATION_LIST, IID_CUSTOM_DESTINATION_LIST)
                checkHr(vcall(dest, VT_DEST_SET_APP_ID, WString(appId)), "SetAppID")
                runCatching { vcall(dest, VT_DEST_DELETE, WString(appId)) }
                val removed = PointerByReference()
                val minSlots = IntByReference()
                val iid = iidMemory(IID_OBJECT_ARRAY)
                checkHr(vcall(dest, VT_DEST_BEGIN_LIST, removed, iid, minSlots), "BeginList")
                runCatching { removed.value?.let { release(it) } }
                try {
                    checkHr(vcall(dest, VT_DEST_ADD_USER_TASKS, collection), "AddUserTasks")
                    checkHr(vcall(dest, VT_DEST_COMMIT), "CommitList")
                } catch (t: Throwable) {
                    runCatching { vcall(dest, VT_DEST_ABORT) }
                    throw t
                }
            } finally {
                dest?.let { release(it) }
                release(collection)
            }
        } finally {
            if (init == 0 || init == 1) runCatching { Ole32.INSTANCE.CoUninitialize() }
            runCatching { tempDir.deleteRecursively() }
        }
    }

    private fun create(clsid: String, iid: String): Pointer {
        val out = PointerByReference()
        val hr = Ole32.INSTANCE.CoCreateInstance(
            Guid.GUID.fromString(clsid), null, CLSCTX_INPROC_SERVER, Guid.GUID.fromString(iid), out,
        ).toInt()
        checkHr(hr, "CoCreateInstance($clsid)")
        return out.value ?: error("CoCreateInstance returned null")
    }

    private fun queryInterface(obj: Pointer, iid: String): Pointer {
        val out = PointerByReference()
        checkHr(vcall(obj, VT_QI, iidMemory(iid), out), "QueryInterface($iid)")
        return out.value ?: error("QueryInterface returned null")
    }

    private fun release(obj: Pointer?) {
        if (obj != null) runCatching { vcall(obj, VT_RELEASE) }
    }

    private fun iidMemory(iid: String): Memory {
        val bytes = Guid.GUID.fromString(iid).toByteArray()
        return Memory(16).apply { write(0, bytes, 0, 16) }
    }

    private fun vcall(obj: Pointer, slot: Int, vararg args: Any?): Int {
        val vtable = obj.getPointer(0)
        val fn = Function.getFunction(vtable.getPointer(slot.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION)
        return fn.invokeInt(arrayOf<Any?>(obj, *args))
    }

    private fun checkHr(hr: Int, what: String) {
        if (hr < 0) error("$what failed: 0x%08X".format(hr))
    }
}
