package desktop.scan

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Which of the four sets of songs ([MeasureScope]) "Scan a set of songs" has left with nothing to scan, and the set's
 * songs at that moment (the snapshot): what Settings -> Scans -> Keep sets scanned keeps up with ([KeepSetsScanned]).
 *
 * A set is marked when the picker says "Nothing left to scan" for it, or when a scan of it goes through every step, and
 * that whether or not the switch is on: turned on later, it already knows which sets were scanned through. A keep-up
 * then adds the songs it went through ([keptUp]), and songs that left the set are let go ([prune]), so the snapshot is
 * always "the set's songs that have been seen to".
 *
 * Kept in their own preferences ("kept_scans", the backup's Scan results): one switch and one list of ids per set. On
 * the desktop this is the phone's prefs JSON (`prefs/kept_scans.json` through FilePrefsContext), with the same keys and
 * shape, so the phone's backup part still carries it. The Library can be several thousand ids, so each set's list is
 * read only when asked for.
 */
class KeptScans(private val prefs: SharedPreferences) {
    private val _marked = MutableStateFlow(MeasureScope.entries.filter { prefs.getBoolean(markedKey(it), false) }.toSet())

    /** The sets scanned through, which the picker says are kept scanned (with the switch on). */
    val marked: StateFlow<Set<MeasureScope>> = _marked

    fun isMarked(set: MeasureScope): Boolean = set in _marked.value

    /** [set]'s songs when it was last seen to: scanned through, or kept up. Empty for a set never marked. */
    fun snapshot(set: MeasureScope): Set<String> = prefs.getStringSet(idsKey(set), null)?.toHashSet() ?: emptySet()

    /** Marks [set] as scanned through, with [ids] its songs then (in place of any snapshot it had). */
    fun mark(set: MeasureScope, ids: Collection<String>) = synchronized(this) {
        prefs.edit().putBoolean(markedKey(set), true).putStringSet(idsKey(set), ids.toHashSet()).apply()
        _marked.value = _marked.value + set
    }

    /** Adds [ids], the new songs a keep-up went through, to [set]'s snapshot; nothing for a set not marked. */
    fun keptUp(set: MeasureScope, ids: Collection<String>) = synchronized(this) {
        if (!isMarked(set) || ids.isEmpty()) return@synchronized
        prefs.edit().putStringSet(idsKey(set), snapshot(set) + ids).apply()
    }

    /**
     * Lets go of the snapshot's songs no longer in [set] ([current], its songs now), so one that leaves and comes back is
     * new again. Nothing when [current] is empty: a set not read yet (the computer's files at launch) mustn't empty it.
     */
    fun prune(set: MeasureScope, current: Collection<String>) = synchronized(this) {
        if (!isMarked(set) || current.isEmpty()) return@synchronized
        val had = snapshot(set)
        val kept = pruned(had, current)
        if (kept.size != had.size) prefs.edit().putStringSet(idsKey(set), kept).apply()
    }

    companion object {
        /** The preferences file (the backup's Scan results part). */
        const val PREFS = "kept_scans"

        private fun markedKey(set: MeasureScope) = "marked_" + set.name
        private fun idsKey(set: MeasureScope) = "ids_" + set.name

        /** The songs of [current] not in [snapshot], in [current]'s order, each once: what a keep-up scans. */
        fun newSongs(current: Collection<String>, snapshot: Set<String>): List<String> =
            current.asSequence().filter { it !in snapshot }.distinct().toList()

        /** [snapshot] less the songs no longer in [current]. */
        fun pruned(snapshot: Set<String>, current: Collection<String>): Set<String> {
            val now = current as? Set<String> ?: current.toHashSet()
            return snapshot.filterTo(HashSet()) { it in now }
        }
    }
}
