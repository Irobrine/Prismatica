package desktop.os

import com.sun.jna.Function
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.ptr.PointerByReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Windows' taskbar progress states (ITaskbarList3::SetProgressState flags, TBPF_*). */
enum class TaskbarState(val winFlag: Int) {
    NONE(0),
    INDETERMINATE(0x1),
    NORMAL(0x2),
    ERROR(0x4),
    PAUSED(0x8),
}

/** One piece of work shown in the taskbar: [state] and [value] of [total] (0 total: no fraction). */
data class TaskbarProgressItem(
    val id: String,
    val state: TaskbarState = TaskbarState.NONE,
    val value: Long = 0L,
    val total: Long = 0L,
)

/** What the taskbar should show now: the combined [state] and [fraction] 0..1 for NORMAL/PAUSED. */
data class TaskbarSnapshot(val state: TaskbarState, val fraction: Float = 0f)

/**
 * Combines several pieces of work (downloads, a library scan, dedupe) into one taskbar progress state. Pure and
 * thread-safe: any ERROR wins, then any INDETERMINATE, else the NORMAL/PAUSED work's bytes summed; PAUSED only when all
 * active work is paused. No work at all is [TaskbarState.NONE].
 */
class TaskbarProgressModel {
    private val items = ConcurrentHashMap<String, TaskbarProgressItem>()

    fun update(item: TaskbarProgressItem) {
        if (item.state == TaskbarState.NONE) items.remove(item.id) else items[item.id] = item
    }

    fun update(id: String, state: TaskbarState, value: Long = 0L, total: Long = 0L) =
        update(TaskbarProgressItem(id, state, value, total))

    fun remove(id: String) { items.remove(id) }
    fun clear() { items.clear() }

    fun snapshot(): TaskbarSnapshot {
        val all = items.values.toList()
        if (all.isEmpty()) return TaskbarSnapshot(TaskbarState.NONE)
        if (all.any { it.state == TaskbarState.ERROR }) return TaskbarSnapshot(TaskbarState.ERROR, fraction(all))
        if (all.any { it.state == TaskbarState.INDETERMINATE }) return TaskbarSnapshot(TaskbarState.INDETERMINATE)
        val active = all.filter { it.state == TaskbarState.NORMAL || it.state == TaskbarState.PAUSED }
        if (active.isEmpty()) return TaskbarSnapshot(TaskbarState.NONE)
        val state = if (active.all { it.state == TaskbarState.PAUSED }) TaskbarState.PAUSED else TaskbarState.NORMAL
        return TaskbarSnapshot(state, fraction(active))
    }

    private fun fraction(list: Collection<TaskbarProgressItem>): Float {
        var value = 0.0
        var total = 0.0
        for (i in list) {
            val t = i.total.coerceAtLeast(0L)
            if (t <= 0L) continue
            total += t
            value += i.value.coerceIn(0L, t)
        }
        return if (total > 0.0) (value / total).toFloat().coerceIn(0f, 1f) else 0f
    }
}

/**
 * Windows' taskbar progress button (ITaskbarList3) for Prism's main window. COM is created and called on one daemon
 * thread in the single-threaded apartment (STA); callers hand over the newest state from any thread and never block.
 * Off Windows, with no window handle, or when COM fails, every call is a silent no-op (the first failure is noted once).
 */
object TaskbarProgress : AutoCloseable {
    private const val CLSID_TASKBAR_LIST = "{56FDF344-FD6D-11d0-958A-006097C9A090}"
    private const val IID_ITASKBAR_LIST3 = "{EA1AFB91-9E28-4B86-90E9-9E9F8A5EEA84}"
    private const val CLSCTX_ALL = 0x17
    private const val VT_HR_INIT = 3
    private const val VT_SET_PROGRESS_VALUE = 9
    private const val VT_SET_PROGRESS_STATE = 10

    private val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")
    private val logged = ConcurrentHashMap.newKeySet<String>()

    private val executor by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "prism-taskbar").apply { isDaemon = true } }
    }
    private val queued = AtomicBoolean(false)
    private val latest = AtomicReference<Request?>(null)
    @Volatile private var closed = false

    // Only touched on the executor thread.
    private var com: Pointer? = null
    private var comInitialized = false
    private var lastWindow: Pointer? = null
    private var lastState: TaskbarState? = null

    private data class Request(val hwnd: Pointer, val state: TaskbarState, val fraction: Float)

    /** Shows [state]/[fraction] on [window]'s taskbar button (the newest request wins). */
    fun update(window: java.awt.Window?, state: TaskbarState, fraction: Float = 0f) {
        if (!isWindows || window == null || closed) return
        val hwnd = runCatching { Native.getComponentPointer(window) }.getOrNull() ?: return
        submit(Request(hwnd, state, fraction.coerceIn(0f, 1f)))
    }

    /** Shows [snapshot] on [window]'s taskbar button. */
    fun update(window: java.awt.Window?, snapshot: TaskbarSnapshot) =
        update(window, snapshot.state, snapshot.fraction)

    /** Updates by a raw window handle (tests and callers that already have one). */
    fun update(hwnd: Pointer?, state: TaskbarState, fraction: Float = 0f) {
        if (!isWindows || hwnd == null || closed) return
        submit(Request(hwnd, state, fraction.coerceIn(0f, 1f)))
    }

    private fun submit(request: Request) {
        latest.set(request)
        if (queued.compareAndSet(false, true)) {
            runCatching { executor.execute { drain() } }.onFailure {
                queued.set(false)
                logOnce("queue", it)
            }
        }
    }

    private fun drain() {
        try {
            while (true) {
                val req = latest.getAndSet(null) ?: break
                if (closed) break
                runCatching { applyOnThread(req) }.onFailure { logOnce("update", it) }
            }
        } finally {
            queued.set(false)
            if (latest.get() != null && !closed && queued.compareAndSet(false, true)) {
                runCatching { executor.execute { drain() } }.onFailure { logOnce("queue", it) }
            }
        }
    }

    private fun applyOnThread(req: Request) {
        val obj = com ?: initCom()
        val previousWindow = lastWindow
        if (previousWindow != null && previousWindow != req.hwnd && lastState != TaskbarState.NONE) {
            runCatching { vcall(obj, VT_SET_PROGRESS_STATE, previousWindow, TaskbarState.NONE.winFlag) }
        }
        vcall(obj, VT_SET_PROGRESS_STATE, req.hwnd, req.state.winFlag)
        if (req.state == TaskbarState.NORMAL || req.state == TaskbarState.PAUSED) {
            val total = 10_000L
            val value = (req.fraction * total).toLong().coerceIn(0L, total)
            vcall(obj, VT_SET_PROGRESS_VALUE, req.hwnd, value, total)
        }
        lastWindow = req.hwnd
        lastState = req.state
    }

    private fun initCom(): Pointer {
        val hr = Ole32.INSTANCE.CoInitializeEx(null, Ole32.COINIT_APARTMENTTHREADED).toInt()
        if (hr < 0) error("CoInitializeEx failed: 0x%08X".format(hr))
        comInitialized = hr == 0 || hr == 1
        val clsid = Guid.GUID.fromString(CLSID_TASKBAR_LIST)
        val iid = Guid.GUID.fromString(IID_ITASKBAR_LIST3)
        val out = PointerByReference()
        val created = Ole32.INSTANCE.CoCreateInstance(clsid, null, CLSCTX_ALL, iid, out).toInt()
        if (created < 0) error("CoCreateInstance(ITaskbarList3) failed: 0x%08X".format(created))
        val ptr = out.value ?: error("ITaskbarList3 was null")
        try {
            val initHr = vcall(ptr, VT_HR_INIT)
            if (initHr < 0) error("ITaskbarList3::HrInit failed: 0x%08X".format(initHr))
        } catch (t: Throwable) {
            runCatching { vcall(ptr, 2) }
            throw t
        }
        com = ptr
        return ptr
    }

    private fun vcall(obj: Pointer, slot: Int, vararg args: Any?): Int {
        val vtable = obj.getPointer(0)
        val fn = Function.getFunction(vtable.getPointer(slot.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION)
        return fn.invokeInt(arrayOf<Any?>(obj, *args))
    }

    /** Ends taskbar progress and lets go of COM (at exit; safe to call more than once). */
    override fun close() {
        if (closed) return
        closed = true
        latest.set(null)
        runCatching {
            val done = executor.submit {
                runCatching {
                    val obj = com
                    val win = lastWindow
                    if (obj != null && win != null && lastState != TaskbarState.NONE) {
                        vcall(obj, VT_SET_PROGRESS_STATE, win, TaskbarState.NONE.winFlag)
                    }
                    if (obj != null) runCatching { vcall(obj, 2) }
                    com = null
                    if (comInitialized) {
                        comInitialized = false
                        runCatching { Ole32.INSTANCE.CoUninitialize() }
                    }
                }.onFailure { logOnce("close", it) }
            }
            runCatching { done.get(1, TimeUnit.SECONDS) }
        }
        runCatching { executor.shutdown() }
    }

    internal fun logOnce(what: String, t: Throwable) {
        if (logged.add(what)) System.err.println("Prism taskbar: $what: $t")
    }
}
