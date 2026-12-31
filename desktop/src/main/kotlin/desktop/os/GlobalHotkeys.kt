package desktop.os

import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinUser
import java.util.concurrent.atomic.AtomicReference

/** A modifier for a global hotkey (Windows MOD_* flags). */
enum class HotkeyModifier(val winFlag: Int, val token: String) {
    CTRL(0x2, "Ctrl"),
    ALT(0x1, "Alt"),
    SHIFT(0x4, "Shift"),
    WIN(0x8, "Win"),
    ;

    companion object {
        fun parse(raw: String): HotkeyModifier? = when (raw.trim().lowercase()) {
            "ctrl", "control" -> CTRL
            "alt" -> ALT
            "shift" -> SHIFT
            "win", "windows", "meta", "super" -> WIN
            else -> null
        }
    }
}

/** What a global hotkey does in Prism (the action ids are stable for settings/backups). */
enum class HotkeyAction(val id: String) {
    TOGGLE_PLAY("play_pause"),
    NEXT("next"),
    PREVIOUS("previous"),
    TOGGLE_LIKE("like"),
    TOGGLE_AMBIENT("ambient"),
    SHOW_HIDE("show_hide"),
    TOGGLE_MINI("mini_player"),
    ;

    companion object {
        fun fromId(raw: String?): HotkeyAction? {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty()) return null
            return entries.firstOrNull { it.id.equals(s, ignoreCase = true) || it.name.equals(s, ignoreCase = true) }
        }
    }
}

/** A parsed key combination: modifiers plus Windows' virtual-key code. */
data class HotkeyChord(val modifiers: Set<HotkeyModifier>, val vk: Int, val keyName: String) {
    /** The MOD_* value for RegisterHotKey, with MOD_NOREPEAT (0x4000) so a held key doesn't repeat. */
    val winModifiers: Int get() = modifiers.fold(MOD_NOREPEAT) { acc, m -> acc or m.winFlag }

    companion object {
        const val MOD_NOREPEAT = 0x4000
    }
}

/** One action bound to one chord. */
data class HotkeyBinding(val action: HotkeyAction, val chord: HotkeyChord)

/** Parsed bindings: accepted ones, and the ones refused with why. */
data class HotkeyPlan(
    val bindings: List<HotkeyBinding> = emptyList(),
    val rejected: Map<HotkeyAction, String> = emptyMap(),
)

/** Parses "Ctrl+Alt+Space", "Win+Shift+M", "Ctrl+MediaPlayPause" and the like; null when it isn't a key combination. */
fun parseHotkeyChord(raw: String?): HotkeyChord? {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return null
    val parts = text.split('+').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return null
    val mods = LinkedHashSet<HotkeyModifier>()
    var key: String? = null
    for (part in parts) {
        val mod = HotkeyModifier.parse(part)
        if (mod != null) {
            if (key != null) return null // a modifier after the key
            mods += mod
        } else {
            if (key != null) return null // two keys
            key = part
        }
    }
    val keyName = key ?: return null
    val vk = virtualKey(keyName) ?: return null
    return HotkeyChord(mods, vk, canonicalKeyName(keyName, vk))
}

/** Formats a chord back to "Ctrl+Alt+Space" (for settings and tests). */
fun formatHotkeyChord(chord: HotkeyChord): String =
    (listOf(HotkeyModifier.CTRL, HotkeyModifier.ALT, HotkeyModifier.SHIFT, HotkeyModifier.WIN).filter { it in chord.modifiers }
        .map { it.token } + chord.keyName).joinToString("+")

/** Windows virtual-key code for a key name, or null when it isn't one Prism binds. */
fun virtualKey(name: String): Int? {
    val s = name.trim()
    if (s.isEmpty()) return null
    if (s.length == 1) {
        val c = s[0].uppercaseChar()
        if (c in 'A'..'Z') return c.code
        if (c in '0'..'9') return c.code
    }
    val upper = s.uppercase()
    if (upper.length in 2..3 && upper[0] == 'F' && upper.drop(1).all { it.isDigit() }) {
        val n = upper.drop(1).toIntOrNull() ?: return null
        if (n in 1..24) return 0x70 + (n - 1)
    }
    return when (upper) {
        "SPACE", "SPACEBAR" -> 0x20
        "ENTER", "RETURN" -> 0x0D
        "ESC", "ESCAPE" -> 0x1B
        "TAB" -> 0x09
        "BACKSPACE" -> 0x08
        "DELETE", "DEL" -> 0x2E
        "INSERT", "INS" -> 0x2D
        "HOME" -> 0x24
        "END" -> 0x23
        "PAGEUP", "PGUP" -> 0x21
        "PAGEDOWN", "PGDN" -> 0x22
        "LEFT" -> 0x25
        "UP" -> 0x26
        "RIGHT" -> 0x27
        "DOWN" -> 0x28
        "MEDIAPLAYPAUSE", "MEDIA_PLAY_PAUSE", "PLAYPAUSE" -> 0xB3
        "MEDIANEXTTRACK", "MEDIANEXT", "MEDIA_NEXT" -> 0xB0
        "MEDIAPREVTRACK", "MEDIAPREVIOUS", "MEDIAPREV", "MEDIA_PREVIOUS" -> 0xB1
        "MEDIASTOP", "MEDIA_STOP" -> 0xB2
        else -> null
    }
}

private fun canonicalKeyName(name: String, vk: Int): String {
    if (name.length == 1) return name.uppercase()
    val upper = name.uppercase()
    return when (vk) {
        0x20 -> "Space"
        0x0D -> "Enter"
        0x1B -> "Escape"
        0x09 -> "Tab"
        0x08 -> "Backspace"
        0x2E -> "Delete"
        0x2D -> "Insert"
        0x24 -> "Home"
        0x23 -> "End"
        0x21 -> "PageUp"
        0x22 -> "PageDown"
        0x25 -> "Left"
        0x26 -> "Up"
        0x27 -> "Right"
        0x28 -> "Down"
        0xB3 -> "MediaPlayPause"
        0xB0 -> "MediaNext"
        0xB1 -> "MediaPrevious"
        0xB2 -> "MediaStop"
        else -> if (upper.startsWith("F") && vk in 0x70..0x87) upper else name
    }
}

/**
 * Parses action -> chord text bindings. Blank values are skipped; an invalid chord or a chord already used by an
 * earlier action is refused (conflict-safe: one chord never binds two actions).
 */
fun parseHotkeyBindings(raw: Map<HotkeyAction, String?>): HotkeyPlan {
    val out = ArrayList<HotkeyBinding>()
    val rejected = LinkedHashMap<HotkeyAction, String>()
    val used = HashMap<Pair<Set<HotkeyModifier>, Int>, HotkeyAction>()
    for ((action, text) in raw) {
        if (text.isNullOrBlank()) continue
        val chord = parseHotkeyChord(text)
        if (chord == null) {
            rejected[action] = "unknown key combination"
            continue
        }
        val key = chord.modifiers to chord.vk
        val previous = used[key]
        if (previous != null) {
            rejected[action] = "already used by ${previous.id}"
            continue
        }
        used[key] = action
        out += HotkeyBinding(action, chord)
    }
    return HotkeyPlan(out, rejected)
}

/** Parses action ids (settings keys) -> chord text. Unknown action ids are ignored. */
fun parseHotkeyBindingsById(raw: Map<String, String?>): HotkeyPlan =
    parseHotkeyBindings(raw.entries.mapNotNull { (k, v) -> HotkeyAction.fromId(k)?.let { it to v } }.toMap())

/**
 * Registers parsed bindings through [register]/[unregister], keeping track of what is active. A chord already bound
 * here is skipped; a chord Windows or another program refused (register false) is reported false and the rest still
 * register. Pure enough to test with made-up register/unregister functions; the real ones live in [GlobalHotkeys].
 */
class HotkeyRegistry(
    private val register: (id: Int, modifiers: Int, vk: Int) -> Boolean,
    private val unregister: (id: Int) -> Unit,
) {
    private val active = LinkedHashMap<Int, HotkeyChord>()
    private val used = HashMap<Pair<Set<HotkeyModifier>, Int>, Int>()

    @Synchronized
    fun apply(plan: HotkeyPlan): Map<HotkeyAction, Boolean> {
        active.keys.toList().forEach { id -> runCatching { unregister(id) } }
        active.clear()
        used.clear()
        val result = LinkedHashMap<HotkeyAction, Boolean>()
        for (b in plan.bindings) {
            val id = idOf(b.action)
            val key = b.chord.modifiers to b.chord.vk
            if (key in used) {
                result[b.action] = false
                continue
            }
            val ok = runCatching { register(id, b.chord.winModifiers, b.chord.vk) }.getOrDefault(false)
            if (ok) {
                active[id] = b.chord
                used[key] = id
            }
            result[b.action] = ok
        }
        return result
    }

    /** The active chord for [action], if registered. */
    @Synchronized
    fun activeChord(action: HotkeyAction): HotkeyChord? = active[idOf(action)]

    @Synchronized
    fun close() {
        active.keys.toList().forEach { id -> runCatching { unregister(id) } }
        active.clear()
        used.clear()
    }

    companion object {
        fun idOf(action: HotkeyAction): Int = action.ordinal + 1
        fun actionOf(id: Int): HotkeyAction? = HotkeyAction.entries.getOrNull(id - 1)
    }
}

/**
 * Global hotkeys on Windows through JNA's RegisterHotKey/UnregisterHotKey and a message loop on one daemon thread.
 * Nothing is registered until [apply] is called; off Windows, with `-Dprism.hotkeys=off`, or when disabled, every call
 * is a no-op. [close] unregisters everything and stops the thread. Safe to call [apply] and [close] from any thread.
 */
class GlobalHotkeys(
    private val onHotkey: (HotkeyAction) -> Unit,
    private val enabled: () -> Boolean = { System.getProperty("os.name").orEmpty().startsWith("Windows") && System.getProperty("prism.hotkeys") != "off" },
) : AutoCloseable {
    private val pending = AtomicReference<HotkeyPlan?>(null)
    @Volatile private var closed = false
    private val lock = Any()
    private var thread: Thread? = null
    private var registry: HotkeyRegistry? = null

    /** Replaces the active bindings (unregisters the old, registers the new) on the hotkey thread. */
    fun apply(plan: HotkeyPlan) {
        if (closed || !runCatching { enabled() }.getOrDefault(false)) return
        pending.set(plan)
        synchronized(lock) {
            if (thread == null) {
                thread = Thread({ loop() }, "prism-hotkeys").apply { isDaemon = true; start() }
            }
        }
    }

    /** Parses and applies raw action -> chord text bindings. */
    fun applyRaw(raw: Map<HotkeyAction, String?>) {
        val plan = parseHotkeyBindings(raw)
        apply(plan)
    }

    private fun loop() {
        var reg: HotkeyRegistry? = null
        try {
            // Create this thread's message queue before RegisterHotKey (hWnd null binds to the thread's queue).
            val msg = WinUser.MSG()
            User32.INSTANCE.PeekMessage(msg, null, 0, 0, 0)
            val r = HotkeyRegistry(
                register = { id, modifiers, vk -> User32.INSTANCE.RegisterHotKey(null, id, modifiers, vk) },
                unregister = { id -> runCatching { User32.INSTANCE.UnregisterHotKey(null, id) } },
            )
            reg = r
            synchronized(lock) { registry = r }
            while (!closed) {
                pending.getAndSet(null)?.let { plan -> runCatching { r.apply(plan) } }
                var handled = false
                while (User32.INSTANCE.PeekMessage(msg, null, 0, 0, 1)) {
                    handled = true
                    if (msg.message == WinUser.WM_HOTKEY) {
                        val id = msg.wParam.toInt()
                        HotkeyRegistry.actionOf(id)?.let { action -> runCatching { onHotkey(action) } }
                    }
                    runCatching { User32.INSTANCE.TranslateMessage(msg) }
                    runCatching { User32.INSTANCE.DispatchMessage(msg) }
                }
                if (!handled) runCatching { Thread.sleep(20) }
            }
        } catch (t: Throwable) {
            if (!closed) logOnce("loop", t)
        } finally {
            runCatching { reg?.close() }
            synchronized(lock) { registry = null; thread = null }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        pending.set(null)
        val t = synchronized(lock) { thread }
        if (t != null) {
            runCatching { t.interrupt() }
            runCatching { t.join(750) }
        }
    }

    companion object {
        private val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        internal fun logOnce(what: String, t: Throwable) {
            if (logged.add(what)) System.err.println("Prism hotkeys: $what: $t")
        }
    }
}
