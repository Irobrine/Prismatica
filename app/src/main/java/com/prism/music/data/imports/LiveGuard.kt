package com.prism.music.data.imports

import android.content.SharedPreferences
import com.prism.music.data.innertube.InnerTubeException
import com.prism.music.data.spotify.SpotifyGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A live history source's kill switch (1.8.1, as Spotify's features have theirs): a failure counts, a success clears
 * the count, and [LIMIT] failures running pause the source for a day (written to diagnostics), so a YouTube that has
 * stopped answering is never asked again and again. Kept in the source's own preferences, so a restart doesn't reset it.
 */
class LiveGuard(
    private val prefs: SharedPreferences,
    private val name: String,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    enum class State { OK, NOT_ANSWERING, PAUSED }

    /** Why the last try failed (I514): the page says it. */
    enum class Why { REFUSED, OFFLINE, OTHER }

    private val failuresKey = FAILURES
    private val pausedKey = PAUSED_UNTIL

    private val _state = MutableStateFlow(stateNow())
    /** What the page says, worked out when asked for: a pause ends without a run. */
    val state: StateFlow<State> get() = _state.also { it.value = stateNow() }

    private val _why = MutableStateFlow(whyNow())
    /** Why the last try failed; null when it worked, or nothing was tried since a reset. */
    val why: StateFlow<Why?> = _why

    private fun whyNow() = prefs.getString(WHY, null)?.let { n -> Why.entries.firstOrNull { it.name == n } }

    /** When the last try failed ([why]). */
    val failedAt: Long get() = prefs.getLong(FAILED_AT, 0)

    private fun note(why: Why) {
        prefs.edit().putString(WHY, why.name).putLong(FAILED_AT, now()).apply()
        _why.value = why
    }

    val failures: Int get() = prefs.getInt(failuresKey, 0)
    val pausedUntil: Long get() = prefs.getLong(pausedKey, 0)

    /** The source may ask now. */
    fun mayRun(): Boolean = pausedUntil <= now()

    private fun stateNow() = when {
        pausedUntil > now() -> State.PAUSED
        failures > 0 -> State.NOT_ANSWERING
        else -> State.OK
    }

    fun succeeded() {
        if (failures != 0 || pausedUntil != 0L || _why.value != null) prefs.edit().remove(failuresKey).remove(pausedKey).remove(WHY).remove(FAILED_AT).apply()
        _why.value = null
        _state.value = State.OK
    }

    /** A run failed with [e]. Returns true when that paused the source. */
    fun failed(e: Throwable): Boolean {
        // No internet isn't YouTube failing.
        if (SpotifyGuard.noConnection(e)) { note(Why.OFFLINE); return false }
        note(if (generateSequence(e) { it.cause }.take(8).any { (it as? InnerTubeException)?.refused == true }) Why.REFUSED else Why.OTHER)
        val n = failures + 1
        val edit = prefs.edit()
        val paused = n >= LIMIT
        if (paused) {
            edit.putLong(pausedKey, now() + DAY_MS).putInt(failuresKey, 0)
            log("$name: $n failures running, paused for a day (last: ${e.javaClass.simpleName}: ${e.message})")
        } else {
            edit.putInt(failuresKey, n)
            log("$name: failed ($n of $LIMIT): ${e.javaClass.simpleName}: ${e.message}")
        }
        edit.commit()
        _state.value = stateNow()
        return paused
    }

    /** Turned off and on again, or signed out. */
    fun reset() {
        prefs.edit().remove(failuresKey).remove(pausedKey).remove(WHY).remove(FAILED_AT).apply()
        _why.value = null
        _state.value = State.OK
    }

    companion object {
        const val LIMIT = 5
        const val FAILURES = "guard_failures"
        const val PAUSED_UNTIL = "guard_paused_until"
        const val DAY_MS = 86_400_000L
        private const val WHY = "guard_why"
        private const val FAILED_AT = "guard_failed_at"
    }
}
