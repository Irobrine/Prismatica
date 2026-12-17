package com.prism.music.data

import android.content.Context
import android.util.Log
import com.prism.music.data.innertube.InnerTube
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * When each song was first seen in a YouTube Music playlist, by playlist id (without "VL") and song id (ms since 1970).
 *
 * YouTube Music's playlist rows carry no added date (only title, artists, album and length), so Library → Songs' "Date
 * added" uses the time the app saw a song enter the playlist instead: when a playlist read first contains it (new songs
 * added from the site, another device or Prism), or when the app adds it here. A later read keeps the first time.
 * Removing a song (seen in a whole read, or from this phone) forgets it, so putting it back gives the new time. Kept in
 * shared preferences ("playlist_added"), part of a Library backup; [times] updates as reads happen.
 */
class PlaylistAdded(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    private data class Kept(val lists: Map<String, Map<String, Long>> = emptyMap())

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lock = Any()
    private var kept: Map<String, Map<String, Long>> = read()
    private val _times = MutableStateFlow(kept)

    /** Playlist id (without VL) → song id → when the app first saw it in that playlist. */
    val times: StateFlow<Map<String, Map<String, Long>>> = _times

    /** The added times known for [playlistId]'s songs now. */
    fun times(playlistId: String): Map<String, Long> = synchronized(lock) {
        kept[PlaylistMembership.key(playlistId)].orEmpty()
    }

    /**
     * [ids] are in [playlistId] as this read saw it. [complete]: the whole playlist was read, so songs absent from it
     * left; otherwise these are added without forgetting what wasn't shown. Songs already known keep their first time.
     */
    fun observe(playlistId: String, ids: Collection<String>, complete: Boolean) {
        if (ids.isEmpty() && !complete) return
        val key = PlaylistMembership.key(playlistId)
        val now = clock()
        synchronized(lock) {
            val before = kept[key].orEmpty()
            val next = LinkedHashMap<String, Long>()
            if (complete) {
                ids.forEach { id -> next[id] = before[id] ?: now }
            } else {
                next.putAll(before)
                ids.forEach { id -> if ((next[id] ?: 0L) <= 0L) next[id] = now }
            }
            if (next == before) return
            val all = kept.toMutableMap()
            if (next.isEmpty()) all.remove(key) else all[key] = next
            publish(all)
        }
    }

    /**
     * Rebuilds [playlistId]'s added times from its order ([ids] top to bottom): starts at the bottom with the earliest
     * time and moves up 1 ms per song with no waiting, so the topmost song is the latest. Current times for the
     * playlist are replaced; later playlist reads keep these times for songs that stay.
     */
    fun repopulate(playlistId: String, ids: Collection<String>) {
        val ordered = ids.distinct()
        val key = PlaylistMembership.key(playlistId)
        synchronized(lock) {
            if (ordered.isEmpty()) {
                if (key !in kept) return
                publish(kept - key)
                return
            }
            val now = clock()
            val next = LinkedHashMap<String, Long>()
            var at = now - (ordered.size - 1L)
            for (id in ordered.asReversed()) {
                next[id] = at
                at += 1L
            }
            publish(kept + (key to next))
        }
    }

    /** [ids] went into [playlistId] here: songs not already known get this moment (an existing one keeps its time). */
    fun noteAdded(playlistId: String, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val key = PlaylistMembership.key(playlistId)
        val now = clock()
        synchronized(lock) {
            val before = kept[key].orEmpty()
            val next = LinkedHashMap(before)
            var changed = false
            ids.forEach { id ->
                if ((next[id] ?: 0L) <= 0L) { next[id] = now; changed = true }
            }
            if (!changed) return
            publish(kept + (key to next))
        }
    }

    /** [ids] were taken out of [playlistId] here: forgotten, so adding them back counts as a new addition. */
    fun noteRemoved(playlistId: String, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val key = PlaylistMembership.key(playlistId)
        synchronized(lock) {
            val before = kept[key].orEmpty()
            if (ids.none { it in before }) return
            val next = before.toMutableMap()
            ids.forEach { next.remove(it) }
            val all = kept.toMutableMap()
            if (next.isEmpty()) all.remove(key) else all[key] = next
            publish(all)
        }
    }

    /** Signing out or switching accounts: no YouTube playlist times of the old account stay. */
    fun clear() {
        synchronized(lock) {
            if (kept.isEmpty()) return
            publish(emptyMap())
        }
    }

    /** Caller holds [lock]. */
    private fun publish(all: Map<String, Map<String, Long>>) {
        kept = all
        _times.value = all
        runCatching {
            prefs.edit().putString(KEY, InnerTube.json.encodeToString(Kept.serializer(), Kept(all))).apply()
        }.onFailure { Log.w(TAG, "couldn't keep playlist added times", it) }
    }

    private fun read(): Map<String, Map<String, Long>> = runCatching {
        prefs.getString(KEY, null)?.let { text ->
            InnerTube.json.decodeFromString(Kept.serializer(), text).lists
        }
    }.getOrNull().orEmpty()

    companion object {
        const val PREFS = "playlist_added"
        private const val KEY = "lists"
        private const val TAG = "PlaylistAdded"
    }
}
