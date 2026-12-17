package com.prism.music.data

import com.prism.music.data.model.PlaylistItem
import java.util.concurrent.ConcurrentHashMap

/**
 * #246 (1.8.1): which of the listener's playlists already hold a song, for Add to playlist's marks. Only what the phone
 * already knows: Prism playlists' own songs, the copies of YouTube Music playlists kept for offline (any opened one), and
 * what was added from this phone since. Nothing is asked from YouTube for it, so a playlist never opened here has no mark.
 */
object PlaylistMembership {
    /** Songs added to a YouTube Music playlist from this phone since Prism started (its kept copy may not have them yet). */
    private val added = ConcurrentHashMap<String, MutableSet<String>>()

    /** Songs taken out of a YouTube Music playlist from this phone (its kept copy may still list them). */
    private val removed = ConcurrentHashMap<String, MutableSet<String>>()

    /** One playlist, however its id is written ("VLPL…" opened from the library, "PL…" for adding). */
    internal fun key(id: String): String = id.removePrefix("VL")

    /** Told about additions here (as opposed to from a whole playlist read): a playlist's Date added records them. */
    @Volatile var onAdded: (String, Collection<String>) -> Unit = { _, _ -> }

    /** Told about removals here, so a song put back later counts as newly added. */
    @Volatile var onRemoved: (String, Collection<String>) -> Unit = { _, _ -> }

    /** [ids] went into the playlist [playlistId]. */
    fun noteAdded(playlistId: String, ids: Collection<String>) {
        if (ids.isEmpty()) return
        added.getOrPut(key(playlistId)) { ConcurrentHashMap.newKeySet() }.addAll(ids)
        removed[key(playlistId)]?.removeAll(ids.toSet())
        runCatching { onAdded(playlistId, ids) }
    }

    /** [ids] were taken out of the playlist [playlistId] (an Undo, or a tap on its ✓): they no longer count as in it. */
    fun noteRemoved(playlistId: String, ids: Collection<String>) {
        if (ids.isEmpty()) return
        added[key(playlistId)]?.removeAll(ids.toSet())
        removed.getOrPut(key(playlistId)) { ConcurrentHashMap.newKeySet() }.addAll(ids)
        runCatching { onRemoved(playlistId, ids) }
    }

    /**
     * The kept copy of [playlistId] was just read afresh from YouTube Music: it says what the playlist holds now, so what was
     * taken out from this phone no longer needs subtracting from it (a song put back from the site or another device
     * would otherwise show unticked until restart).
     */
    fun refreshed(playlistId: String) { removed.remove(key(playlistId)) }

    /** Forgets this session's additions and removals (signing out, switching accounts; tests). */
    fun forget() {
        added.clear()
        removed.clear()
    }

    /**
     * The songs of [ids] each playlist in [contents] (playlist id → its songs' ids) holds, with this session's additions
     * and taking out what was removed from this phone since; playlists holding none are left out.
     */
    fun held(ids: Collection<String>, contents: Map<String, Collection<String>>): Map<String, Set<String>> {
        val wanted = ids.toSet()
        if (wanted.isEmpty()) return emptyMap()
        return contents.keys.mapNotNull { id ->
            val inIt = ((contents[id].orEmpty().toSet() - removed[key(id)].orEmpty()) + added[key(id)].orEmpty())
                .filterTo(HashSet()) { it in wanted }
            if (inIt.isNotEmpty()) id to inIt else null
        }.toMap()
    }

    /**
     * How many of [ids] each playlist in [contents] holds, with this session's additions and taking out what was removed
     * from this phone since; playlists holding none are left out.
     */
    fun counts(ids: Collection<String>, contents: Map<String, Collection<String>>): Map<String, Int> =
        held(ids, contents).mapValues { it.value.size }

    /**
     * The songs the phone knows each of [playlists] to hold: a Prism playlist's own, else the copy kept when it was last
     * opened ([OfflineLibrary.page]). Reads files: call off the main thread.
     */
    fun known(
        playlists: List<PlaylistItem>,
        prism: Map<String, List<String>>,
        kept: (String) -> List<String>?,
    ): Map<String, List<String>> = playlists.associate { p ->
        p.id to (prism[p.id] ?: kept(p.id) ?: kept(key(p.id)) ?: kept("VL" + key(p.id)) ?: emptyList())
    }
}
