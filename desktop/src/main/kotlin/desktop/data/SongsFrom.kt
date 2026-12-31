package desktop.data

import com.prism.music.data.model.Song

/** The songs shown for a "Songs from" choice and each one's latest added time across the selected sources (0: unknown). */
data class MergedSongs(val songs: List<Song>, val addedAt: Map<String, Long>)

/**
 * Library → Songs' "From" (the phone's data.SongsFrom, 1.8.3, #382): liked songs and the songs of playlists the
 * listener picks, in the source order they choose, together and once each. Only a view: nothing is liked and nothing
 * is written to the account.
 */
data class SongsFrom(val sources: List<Source> = listOf(Source.Liked)) {
    sealed interface Source {
        data object Liked : Source
        data object Downloads : Source
        data object SmartDownloads : Source
        data object Local : Source
        data class Playlist(val id: String) : Source
    }

    /** The old choice shape, still used by callers that only choose membership: Liked first when it is chosen. */
    constructor(liked: Boolean, playlists: List<String>) : this(buildList {
        if (liked) add(Source.Liked)
        playlists.distinct().forEach { add(Source.Playlist(it)) }
    })

    val liked get() = Source.Liked in sources
    val downloads get() = Source.Downloads in sources
    val smartDownloads get() = Source.SmartDownloads in sources
    val local get() = Source.Local in sources
    val playlists get() = sources.filterIsInstance<Source.Playlist>().map { it.id }

    /** Liked songs only: Songs as it was before 1.8.3. */
    val isDefault get() = sources.size == 1 && sources.single() == Source.Liked

    fun encode(): String = VERSION + "|" + sources.joinToString(",") { source ->
        when (source) {
            Source.Liked -> LIKED
            Source.Downloads -> DOWNLOADS
            Source.SmartDownloads -> SMART_DOWNLOADS
            Source.Local -> LOCAL
            is Source.Playlist -> PLAYLIST_PREFIX + source.id
        }
    }

    /**
     * #666: keeps only playlists that still exist in [availableIds] (matching with or without YouTube's `VL` prefix).
     * Prevents stale/deleted/other-account playlist ids from showing a non-zero count when nothing is ticked.
     */
    fun onlyIn(availableIds: Set<String>): SongsFrom {
        if (playlists.isEmpty()) return this
        val norm = availableIds.mapTo(HashSet()) { it.removePrefix("VL") }
        val keptSources = sources.filter { s -> s !is Source.Playlist || s.id in availableIds || s.id.removePrefix("VL") in norm }
        if (keptSources.size == sources.size) return this
        return if (keptSources.isEmpty()) SongsFrom() else SongsFrom(keptSources)
    }

    companion object {
        private const val VERSION = "v2"
        private const val LIKED = "liked"
        private const val DOWNLOADS = "downloads"
        private const val SMART_DOWNLOADS = "smart_downloads"
        private const val LOCAL = "local"
        private const val PLAYLIST_PREFIX = "p:"
        const val KEY = "library:songs:from"

        /**
         * #666 review: the pruned choice to save, or null to save nothing. Only after a sync read the library this run
         * ([synced]) and with its lists in: offline or before they load, an empty list would throw every pick away.
         */
        fun prunedToSave(current: SongsFrom, known: Set<String>, synced: Boolean): SongsFrom? {
            if (!synced || known.isEmpty()) return null
            return current.onlyIn(known).takeIf { it != current }
        }

        fun decode(s: String?): SongsFrom {
            if (s.isNullOrBlank() || '|' !in s) return SongsFrom()
            val (a, b) = s.split('|', limit = 2)
            if (a == VERSION) {
                val sources = b.split(',').mapNotNull { token ->
                    val trimmed = token.trim()
                    when {
                        trimmed == LIKED -> Source.Liked
                        trimmed == DOWNLOADS -> Source.Downloads
                        trimmed == SMART_DOWNLOADS -> Source.SmartDownloads
                        trimmed == LOCAL -> Source.Local
                        trimmed.startsWith(PLAYLIST_PREFIX) -> trimmed.removePrefix(PLAYLIST_PREFIX).trim()
                            .takeIf { it.isNotEmpty() }?.let { Source.Playlist(it) }
                        else -> null
                    }
                }.distinct()
                // Nothing chosen at all would be an empty tab with no way to tell why: liked songs then.
                return if (sources.isEmpty()) SongsFrom() else SongsFrom(sources)
            }
            val lists = b.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            // Legacy values are liked|id1,id2: their Liked source was always first.
            return if (a != LIKED && lists.isEmpty()) SongsFrom() else SongsFrom(a == LIKED, lists)
        }

        /**
         * Each source's songs as a block, in the listener's chosen source order and each playlist's own order; a song
         * in several shows once, where it first comes.
         */
        fun merge(
            liked: List<Song>,
            lists: List<List<Song>>,
            from: SongsFrom,
            downloads: List<Song> = emptyList(),
            smartDownloads: List<Song> = emptyList(),
            local: List<Song> = emptyList(),
        ): List<Song> = mergeTimed(liked, lists, from, downloads, smartDownloads, local).songs

        /**
         * [merge], also working out each shown song's added time: the most recent known time across every selected
         * source that holds it (not only where it first comes), so "Date added" sees a song in Likes and a playlist or
         * Downloads by its latest entry there. Times are per song id; missing ones are 0 and sort last.
         */
        fun mergeTimed(
            liked: List<Song>,
            lists: List<List<Song>>,
            from: SongsFrom,
            downloads: List<Song> = emptyList(),
            smartDownloads: List<Song> = emptyList(),
            local: List<Song> = emptyList(),
            likedAt: Map<String, Long> = emptyMap(),
            playlistAt: Map<String, Map<String, Long>> = emptyMap(),
            downloadAt: Map<String, Long> = emptyMap(),
            smartDownloadAt: Map<String, Long> = emptyMap(),
            localAt: Map<String, Long> = emptyMap(),
        ): MergedSongs {
            val byId = from.playlists.zip(lists).toMap()
            val seen = HashSet<String>()
            val out = ArrayList<Song>()
            val times = HashMap<String, Long>()
            from.sources.forEach { source ->
                val songs = when (source) {
                    Source.Liked -> liked
                    Source.Downloads -> downloads
                    Source.SmartDownloads -> smartDownloads
                    Source.Local -> local
                    is Source.Playlist -> byId[source.id].orEmpty()
                }
                val sourceTimes = when (source) {
                    Source.Liked -> likedAt
                    Source.Downloads -> downloadAt
                    Source.SmartDownloads -> smartDownloadAt
                    Source.Local -> localAt
                    is Source.Playlist -> playlistAt[source.id].orEmpty()
                }
                songs.forEach { song ->
                    if (seen.add(song.id)) out += song
                    val at = sourceTimes[song.id] ?: 0L
                    val known = times[song.id]
                    if (known == null) times[song.id] = at
                    else if (at > known) times[song.id] = at
                }
            }
            return MergedSongs(out, times)
        }
    }
}
