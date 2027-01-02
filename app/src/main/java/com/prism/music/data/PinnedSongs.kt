package com.prism.music.data

import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import kotlinx.serialization.builtins.ListSerializer

/**
 * Songs pinned to the top of Library → Songs.
 *
 * Stored in `library_order` preferences under [KEY] as a JSON array of [Song] snapshots (newest pin first), so both
 * Android and Desktop share the exact same format and Library backups round-trip it cleanly. Older builds ignore the
 * unknown key.
 *
 * This is a view-level feature for Library → Songs only: pinning does not like, download, or add songs to any
 * playlist, and does not touch duplicate-song representative pins or Home's Speed dial pins.
 */
object PinnedSongs {
    /** Key in `library_order` shared preferences (shared between Android and Desktop). */
    const val KEY = "pinned_songs"

    private val serializer = ListSerializer(Song.serializer())

    /**
     * Only music songs may be pinned to Library → Songs: YouTube songs, uploads, music videos, and local files.
     * Podcast episodes, RSS feed episodes, and live streams are never eligible.
     */
    fun isEligible(song: Song): Boolean = !song.isEpisode && !song.isRss && !song.isLive

    /** Decodes stored pinned songs (newest pin first), dropping any malformed entries or ineligible items. */
    fun decode(raw: String?): List<Song> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { InnerTube.json.decodeFromString(serializer, raw) }
            .getOrDefault(emptyList())
            .filter(::isEligible)
            .distinctBy { it.id }
    }

    /** Encodes [songs] (newest pin first) for storage in `library_order`. */
    fun encode(songs: List<Song>): String =
        InnerTube.json.encodeToString(serializer, songs.filter(::isEligible).distinctBy { it.id })

    /** Pins [song] to the top (newest pin first) if eligible; moves an already-pinned song to the top with fresh data. */
    fun pin(current: List<Song>, song: Song): List<Song> {
        if (!isEligible(song)) return current
        return listOf(song) + current.filterNot { it.id == song.id }
    }

    /** Removes [songId] from the pinned list. */
    fun unpin(current: List<Song>, songId: String): List<Song> =
        current.filterNot { it.id == songId }

    /**
     * Pins or unpins a batch of [songs]. When pinning, eligible songs are prepended (newest pin first, preserving their
     * selection order) without duplicates; ineligible songs are ignored.
     */
    fun setPinned(current: List<Song>, songs: Collection<Song>, pinned: Boolean): List<Song> {
        if (!pinned) {
            val ids = songs.mapTo(HashSet()) { it.id }
            return if (ids.isEmpty()) current else current.filterNot { it.id in ids }
        }
        val eligible = songs.filter(::isEligible).distinctBy { it.id }
        if (eligible.isEmpty()) return current
        val ids = eligible.mapTo(HashSet()) { it.id }
        return eligible + current.filterNot { it.id in ids }
    }

    /**
     * Select-many toggle rule: if every eligible song in [songs] is already in [pinnedIds], unpin them all; otherwise
     * pin the unpinned eligible ones. Returns `(pinThem, targetSongs)`.
     */
    fun selectionPlan(songs: Collection<Song>, pinnedIds: Set<String>): Pair<Boolean, List<Song>> {
        val eligible = songs.filter(::isEligible).distinctBy { it.id }
        val allPinned = eligible.isNotEmpty() && eligible.all { it.id in pinnedIds }
        return if (allPinned) false to eligible else true to eligible.filter { it.id !in pinnedIds }
    }

    /**
     * Splits Library → Songs into the pinned block (newest pin first, preferring live [Song] instances from [base] when
     * present and falling back to the stored snapshot when off-source) and the unpinned remainder from [base].
     *
     * Never duplicates a song id; callers sort only the unpinned remainder and concatenate `pinned + sortedUnpinned`.
     */
    fun splitForLibrary(base: List<Song>, pinned: List<Song>): Pair<List<Song>, List<Song>> {
        val validPins = pinned.filter(::isEligible).distinctBy { it.id }
        if (validPins.isEmpty()) return emptyList<Song>() to base
        val liveById = base.associateBy { it.id }
        val pinnedIds = validPins.mapTo(HashSet()) { it.id }
        val top = validPins.map { liveById[it.id] ?: it }
        val rest = base.filterNot { it.id in pinnedIds }
        return top to rest
    }

    /**
     * Ensures any pinned songs in [list] appear first in [pinnedOrder] (newest pin first), preserving the relative
     * order of non-pinned songs. Useful after combining name and lyric search matches.
     */
    fun pinnedFirst(list: List<Song>, pinnedOrder: List<String>): List<Song> {
        if (pinnedOrder.isEmpty() || list.isEmpty()) return list
        val rank = pinnedOrder.withIndex().associate { (i, id) -> id to i }
        val (top, rest) = list.partition { it.id in rank }
        if (top.isEmpty()) return list
        return top.sortedBy { rank.getValue(it.id) } + rest
    }
}
