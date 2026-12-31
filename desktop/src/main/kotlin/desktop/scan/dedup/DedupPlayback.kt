package desktop.scan.dedup

import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupSettingsLogic
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Representative
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * The phone's duplicate-hiding playback rule, kept apart from the manager so it can be tested with plain flows:
 * if the version that is playing belongs to a duplicate group and duplicate hiding is on for any section, the group's
 * representative takes its place (keeping the queue and position). The listener never has a hidden version keep playing
 * just because a scan finished or a page's toggle changed.
 */
internal object DedupPlayback {
    /** True when at least one of the five sections hides duplicates (global default, or any section's own override). */
    fun anyScopeEnabled(settings: AppSettings): Boolean {
        val dedup = settings.behavior.dedup
        val overrides = DedupSettingsLogic.parse(dedup.overrides)
        return DedupScope.entries.any { DedupSettingsLogic.enabled(it, dedup.enabled, overrides) }
    }

    /** The group [playingId] belongs to, if any. */
    fun groupOf(playingId: String, groups: List<Grouping.Group>): Grouping.Group? =
        groups.firstOrNull { playingId in it.members }

    /**
     * The id to play instead of [playingId] when it has become hidden, or null when no swap is needed (not in a group,
     * or already the representative). Uses the same pin/preference/audio/quality order as playback.
     */
    fun replacementFor(playingId: String, groups: List<Grouping.Group>, candidates: List<Candidate>): String? {
        groupOf(playingId, groups) ?: return null
        val replacement = Representative.replacement(playingId, groups, candidates)
        return replacement.takeIf { it != playingId }
    }
}

/**
 * Starts the auto-swap watcher: combines the playing song, current groups and live settings, and when the playing song
 * becomes hidden calls [swap] with the group's representative ([resolve] supplies full metadata for the target id).
 *
 * The watcher is deliberately idempotent: the same (playing id -> target id) attempt is made once, so a player that
 * refuses the swap (or has none wired) is never called in a loop. The remembered attempt resets when the playing song
 * changes, when any section's hiding is turned off, or when a different target is chosen. Cancel the returned job on
 * close.
 */
internal fun CoroutineScope.launchDedupAutoSwap(
    playing: Flow<Song?>,
    groups: Flow<List<Grouping.Group>>,
    settings: Flow<AppSettings>,
    candidatesFor: (Collection<String>) -> List<Candidate>,
    resolve: suspend (playing: Song, targetId: String) -> Song,
    swap: (Song) -> Boolean,
    isClosed: () -> Boolean = { false },
): Job = launch {
    val lastAttempt = AtomicReference<Pair<String, String>?>(null)
    combine(playing, groups, settings) { current, gs, s -> Triple(current, gs, s) }
        .distinctUntilChanged()
        .collectLatest { (current, gs, s) ->
            if (isClosed()) return@collectLatest
            val active = current
            if (active == null) {
                lastAttempt.set(null)
                return@collectLatest
            }
            if (!DedupPlayback.anyScopeEnabled(s)) {
                lastAttempt.set(null)
                return@collectLatest
            }
            val previous = lastAttempt.get()
            if (previous != null && previous.first != active.id) lastAttempt.set(null)
            val group = DedupPlayback.groupOf(active.id, gs) ?: return@collectLatest
            val target = DedupPlayback.replacementFor(active.id, gs, candidatesFor(group.members)) ?: return@collectLatest
            val attempt = active.id to target
            if (lastAttempt.get() == attempt) return@collectLatest
            lastAttempt.set(attempt)
            if (isClosed()) return@collectLatest
            val version = resolve(active, target)
            if (isClosed()) return@collectLatest
            runCatching { swap(version) }
        }
}
