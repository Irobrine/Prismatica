package desktop.os

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native

/** Where [IdleTime] gets its two Windows ticks; tests provide a made-up clock. */
interface IdleClock {
    /** GetLastInputInfo's dwTime (the low 32 bits of GetTickCount at the last input), or null if unreadable. */
    fun lastInputTick(): Int?

    /** GetTickCount64 (milliseconds since Windows started), or null if unreadable. */
    fun tickCount64(): Long?
}

/**
 * Windows' last input time and tick count, read with GetLastInputInfo and GetTickCount64. Off Windows, or if either
 * call fails, it returns nulls; nothing here throws.
 */
object WindowsIdleClock : IdleClock {
    private interface User32Idle : Library {
        fun GetLastInputInfo(info: Memory): Int
    }

    private interface Kernel32Idle : Library {
        fun GetTickCount64(): Long
    }

    private val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")
    private val user32: User32Idle by lazy { Native.load("user32", User32Idle::class.java) }
    private val kernel32: Kernel32Idle by lazy { Native.load("kernel32", Kernel32Idle::class.java) }

    override fun lastInputTick(): Int? {
        if (!isWindows) return null
        return runCatching {
            val info = Memory(8)
            info.clear()
            info.setInt(0, 8) // LASTINPUTINFO.cbSize
            if (user32.GetLastInputInfo(info) == 0) return null
            info.getInt(4) // LASTINPUTINFO.dwTime
        }.getOrNull()
    }

    override fun tickCount64(): Long? {
        if (!isWindows) return null
        return runCatching { kernel32.GetTickCount64() }.getOrNull()
    }
}

/**
 * How long this computer has been idle: the difference between GetLastInputInfo's 32-bit tick and the low 32 bits of
 * GetTickCount64, subtracted modulo 2^32 so the tick counter's wrap every ~49.7 days doesn't make it negative or
 * huge. Null off Windows or when either call fails. [clock] is injectable for tests.
 */
object IdleTime {
    @Volatile
    var clock: IdleClock = WindowsIdleClock

    val isWindows: Boolean get() = System.getProperty("os.name").orEmpty().startsWith("Windows")

    /** Idle milliseconds now, or null off Windows / when unreadable. */
    fun idleMs(): Long? = if (isWindows) idleMs(clock) else null

    /** Idle milliseconds from [clock], or null when either tick is unavailable. */
    fun idleMs(clock: IdleClock): Long? = runCatching {
        val last = clock.lastInputTick() ?: return null
        val now = clock.tickCount64() ?: return null
        idleFromTicks(last, now)
    }.getOrNull()

    /**
     * Unsigned 32-bit difference between [lastInputTick] (GetLastInputInfo.dwTime) and the low 32 bits of
     * [tickCount64] (GetTickCount64), so a wrap of the 32-bit tick counter between the two is handled.
     */
    fun idleFromTicks(lastInputTick: Int, tickCount64: Long): Long =
        ((tickCount64 and 0xFFFF_FFFFL) - (lastInputTick.toLong() and 0xFFFF_FFFFL)) and 0xFFFF_FFFFL

    /** Whether this computer has been idle at least [thresholdMs] (false when idle time isn't known). */
    fun isIdle(thresholdMs: Long, clock: IdleClock = this.clock): Boolean =
        (idleMs(clock) ?: return false) >= thresholdMs
}
