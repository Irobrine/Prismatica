package desktop.shell

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** The phone's TV ambient screen setting: never show it, and keep the player on instead. */
const val AMBIENT_KEEP_PLAYER = -1

/**
 * Whether the ambient screen should show now (the phone's ui/tv/Ambient.kt ambientDue): music playing, allowed, a
 * positive number of minutes since the last input, and Windows' idle time at least that long. Null idle time (off
 * Windows, or couldn't be read) never shows it.
 */
fun ambientIdleDue(playing: Boolean, allowed: Boolean, minutes: Int, idleMs: Long?): Boolean =
    playing && allowed && minutes > 0 && idleMs != null && idleMs >= minutes * 60_000L

/**
 * Whether the ambient screen may come at all on this computer: a positive minutes setting, enabled, and not over a
 * music video or Sing (the phone's ambientAllowed, without the TV/charging conditions).
 */
fun ambientIdleAllowed(minutes: Int, video: Boolean, singing: Boolean, enabled: Boolean = true): Boolean =
    enabled && minutes > 0 && !video && !singing

/**
 * Polls the ambient policy and fires [onDue] once while it is due; when it stops being due (or after [reset]) the next
 * quiet spell fires again. No UI dependencies: Main calls [poll] from its timer, or [start] runs the loop.
 */
class AmbientIdleController(
    private val playing: () -> Boolean,
    private val allowed: () -> Boolean,
    private val minutes: () -> Int,
    private val idleMs: () -> Long?,
    private val onDue: () -> Unit,
) {
    @Volatile private var fired = false

    /** Checks now; true when it just became due and [onDue] was called. */
    @Synchronized
    fun poll(): Boolean {
        val due = ambientIdleDue(playing(), allowed(), minutes(), runCatching { idleMs() }.getOrNull())
        if (!due) {
            fired = false
            return false
        }
        if (fired) return false
        fired = true
        runCatching { onDue() }
        return true
    }

    /** The ambient screen was closed (or the user interacted): the next quiet spell counts from now. */
    @Synchronized
    fun reset() { fired = false }

    /** Runs [poll] every [everyMs] in [scope] until cancelled. */
    fun start(scope: CoroutineScope, everyMs: Long = 5_000L): Job = scope.launch {
        while (isActive) {
            poll()
            delay(everyMs)
        }
    }
}
