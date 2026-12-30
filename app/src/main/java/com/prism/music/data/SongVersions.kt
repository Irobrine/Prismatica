package com.prism.music.data

import android.content.SharedPreferences
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.innertube.TopSearch
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * #328 (1.8.1.1): the song as Prism shows it: as the version picked to play in its place, if any, with the listener's
 * own artist and album edits (1.8.3) on top.
 */
val Song.shown: Song get() = SongVersions.shownOf(this)

/**
 * A song as a list shows it: [shown], and with "Songs, not videos" → Everywhere a music video as the song the player
 * found for it ([SongVersions.listShown]), so a playlist or a library's list shows the song where it would play it.
 */
val Song.listShown: Song get() = SongVersions.listShownOf(this)

/**
 * The version of a song the listener picked to hear in its place (1.7.9, Reddit: an album's song played as someone's
 * guitar cover, and nothing in Prism could change it). Song id → the picked recording's id, kept on the phone.
 * Everything that fetches the song's sound (playing, caching, downloading, scans) asks for the pick instead
 * ([com.prism.music.data.stream.StreamResolver.versionOf]); the song keeps its own id, lyrics, likes and history.
 * A pick can also be one of the phone's own files ([Song.isLocal], chosen in the sheet's search): then there's no
 * stream to ask for ([streamedOf]) and the player reads the file in its place ([fileOf]).
 * Where it shows (#328, 1.8.1.1: the player, lists, the notification, the car, widgets), it shows as the pick: its
 * cover, title, artists, album and length ([shown], and [com.prism.music.data.PlaylistCovers.art] for the cover).
 */
class SongVersions(private val prefs: SharedPreferences) {
    /**
     * A picked version: its id, what the menu shows for it ("Artist · Album · 3:41") and, picked since 1.8.1.1, the
     * version itself, whose details the song then shows (#328). Picks kept before that have none and show as the song.
     */
    data class Pick(val id: String, val label: String, val song: Song? = null, val original: Song? = null)

    private val _picks = MutableStateFlow(read())
    val picks: StateFlow<Map<String, Pick>> = _picks

    /** The same picks as Compose state, so a song on screen shows a new pick (or the original again) at once. */
    private val shownPicks = androidx.compose.runtime.mutableStateOf(_picks.value)

    /** Counts the changes, as Compose state: a list sorted by what songs show knows to put them in order again. */
    private val _revision = androidx.compose.runtime.mutableIntStateOf(0)

    /** Changes whenever a pick is set or the picks are read again, or lists start showing videos as their songs. */
    val revision: Int get() = _revision.intValue

    /**
     * "Songs, not videos" → Everywhere: whether a music video's song takes its place in lists. The pairs themselves are
     * [VideoListSongs]', found as the player matches videos and by "Update music videos".
     */
    private val videosAsSongs = androidx.compose.runtime.mutableStateOf(false)

    init { shared = this }

    /** Reads the picks again (after "Bring your Prism" merged a phone's in, 1.8.0). */
    fun reload() { _picks.value = read(); shownPicks.value = _picks.value; _revision.intValue++ }

    /** The recording that plays for [songId], or null for its own. */
    fun of(songId: String): String? = _picks.value[songId]?.id

    /** A file on this phone picked for [songId] (1.8.3, #243): its local id. It plays from the file. */
    fun fileOf(songId: String): String? = of(songId)?.takeIf { it.startsWith(Song.LOCAL_PREFIX) }

    /**
     * The recording to fetch from YouTube for [songId]: its pick, unless that's a file on the phone, which is never
     * streamed (casting, downloads and scans then use the song's own).
     */
    fun streamedOf(songId: String): String? = of(songId)?.takeUnless { it.startsWith(Song.LOCAL_PREFIX) }

    /** Plays [pick] for [songId] from now on; null goes back to the song's own. */
    fun set(songId: String, pick: Pick?) {
        val ed = prefs.edit()
        if (pick == null || pick.id == songId) ed.remove(songId) else ed.putString(songId, encode(pick))
        ed.apply()
        _picks.value = read(if (pick == null || pick.id == songId) _picks.value - songId else _picks.value + (songId to pick))
        shownPicks.value = _picks.value
        _revision.intValue++
        com.prism.music.sync.SyncSignal.changed()
    }

    /**
     * #328: [song] as it shows, with the picked version's cover, title, artists, album and length (it plays as that
     * recording). Its id and what it is (a song or a video, an upload) stay its own, so likes, playlists and history
     * still name it. With no pick (or one kept before 1.8.1.1), [song] itself. Read in a composable, it follows a pick.
     */
    fun shown(song: Song): Song {
        val picks = shownPicks.value
        if (picks.isEmpty()) return song
        return shownAs(song, picks[song.id]?.song)
    }

    /** The picked version's cover for song [songId], if it has one (#328). */
    fun coverOf(songId: String): String? = shownPicks.value.takeIf { it.isNotEmpty() }?.get(songId)?.song?.thumbnail

    /** "Songs, not videos" → Everywhere, where a music video whose song an update found shows as that song in lists. */
    fun setVideosAsSongs(on: Boolean) {
        if (videosAsSongs.value == on) return
        videosAsSongs.value = on
        // A list put in order by what its songs show goes in order again: their titles, artists and albums changed.
        _revision.intValue++
    }

    /**
     * [shown], then, with "Songs, not videos" → Everywhere, a music video as the song the player found for it
     * ([VideoListSongs]): its title, artists, album, cover and length, as a picked version shows its own. The row keeps
     * its id (likes, downloads and the playlist's own entry stay the video's) and shows as a song, not a video. A version
     * the listener picked wins: they already chose what this song shows as. The listener's own edits go on top, as
     * everywhere ([com.prism.music.data.SongMetadata.shownOf]).
     */
    fun listShown(song: Song): Song {
        val now = shown(song)
        val found = if (shownPicks.value.containsKey(song.id) || !now.isVideo || now.isLive || now.isEpisode || now.isLocal) null
        else if (videosAsSongs.value) VideoListSongs.shared?.of(now.id) else null
        val display = found?.let(::shown)
        val listed = if (display == null) now else now.copy(
            title = display.title.ifBlank { now.title },
            artists = display.artists.ifEmpty { now.artists },
            album = display.album,
            durationSec = display.durationSec.takeIf { it > 0 } ?: now.durationSec,
            thumbnail = display.thumbnail ?: now.thumbnail,
            explicit = display.explicit,
            isVideo = false,
        )
        return SongMetadata.shownOf(listed)
    }

    /**
     * The music videos lists show as their song right now, video id → that song's id: what [listShown] does to a row,
     * as pairs ("Songs, not videos" → Everywhere on, a song found for the video, no version picked in its place).
     * Lyrics mode reads a row by the song it shows, so a video row shown as its song is found by that song's lyrics.
     */
    fun listPairs(): Map<String, String> {
        if (!videosAsSongs.value) return emptyMap()
        val picks = _picks.value
        return VideoListSongs.shared?.pairs().orEmpty()
            .filter { (videoId, song) -> videoId !in picks && song.id != videoId }
            .mapValues { it.value.id }
    }

    /**
     * The title and artist a picked version's lyrics are looked up by: the version's own (a cover, a live take or a file
     * on the phone has its lyrics under its name), or null when the song plays as itself or the pick has no details.
     */
    fun lyricsNames(song: Song): Pair<String, String>? {
        val v = shownPicks.value[song.id]?.song ?: return null
        return v.title.ifBlank { song.title } to v.artistText
    }

    private fun encode(pick: Pick): String {
        val songJson = pick.song?.let { com.prism.music.data.innertube.InnerTube.json.encodeToString(Song.serializer(), it) }
        val originalJson = pick.original?.let { com.prism.music.data.innertube.InnerTube.json.encodeToString(Song.serializer(), it) }
        if (originalJson != null) return listOf(pick.id, pick.label, songJson.orEmpty(), originalJson).joinToString("\t")
        return listOfNotNull(pick.id, pick.label, songJson).joinToString("\t")
    }

    private fun read(now: Map<String, Pick>? = null): Map<String, Pick> = now ?: prefs.all.mapNotNull { (k, v) ->
        val parts = (v as? String)?.split('\t', limit = 4) ?: return@mapNotNull null
        val version = parts.getOrNull(2)?.takeIf { it.isNotBlank() }?.let { runCatching { com.prism.music.data.innertube.InnerTube.json.decodeFromString(Song.serializer(), it) }.getOrNull() }
        val original = parts.getOrNull(3)?.takeIf { it.isNotBlank() }?.let { runCatching { com.prism.music.data.innertube.InnerTube.json.decodeFromString(Song.serializer(), it) }.getOrNull() }
        parts[0].takeIf { it.isNotBlank() }?.let { id ->
            k to Pick(id, parts.getOrElse(1) { "" }, version?.takeIf { s -> s.id == id }, original?.takeIf { s -> s.id == k })
        }
    }.toMap()

    companion object {
        /** The phone's picks, for what draws a song without the app's container at hand (the media session, a row). */
        @Volatile var shared: SongVersions? = null
            internal set

        /**
         * [shown] for [song], then the listener's own artist and album edits (1.8.3): the one way every list, player and
         * notification asks what to show for a song.
         */
        fun shownOf(song: Song): Song = SongMetadata.shownOf(shared?.shown(song) ?: song)

        /**
         * [listShown] for [song], the way a list row and a list's order ask what to show; [song] itself before the
         * app's lists are up.
         */
        fun listShownOf(song: Song): Song = shared?.listShown(song) ?: song

        /** [song] as it shows when [version] plays in its place ([shown]); [song] itself with none. */
        fun shownAs(song: Song, version: Song?): Song {
            val v = version ?: return song
            return song.copy(
                title = v.title.ifBlank { song.title },
                artists = v.artists.ifEmpty { song.artists },
                album = v.album,
                durationSec = v.durationSec.takeIf { it > 0 } ?: song.durationSec,
                thumbnail = v.thumbnail ?: song.thumbnail,
                explicit = v.explicit,
            )
        }

        private val BRACKETS = Regex("\\s*[(\\[][^)\\]]*[)\\]]")
        private val DASH = Regex("\\s+[-–—]\\s+.*$")
        private val NOT_LETTERS = Regex("[^\\p{L}\\p{N}]")
        private val SLASHES = Regex("[/|]+")

        /** A title without its brackets and " - Remastered"-style tails, letters and digits only. */
        fun bare(title: String): String =
            title.replace(BRACKETS, " ").replace(DASH, "").lowercase().replace(NOT_LETTERS, "")

        /**
         * The songs and videos a Top search (the app's own Search results) offers, best first: its top card when it is
         * one, then its Songs and Videos rows in Search's order, each once. Its Live row stays out: a stream on air
         * isn't a recording to play in a song's place.
         */
        fun recordings(top: TopSearch): List<Song> =
            (listOfNotNull(top.top as? SongItem) +
                top.sections
                    .filter { it.first == SearchFilter.SONGS || it.first == SearchFilter.VIDEOS }
                    .flatMap { (_, items) -> items.filterIsInstance<SongItem>() })
                .map { it.song }
                .distinctBy { it.id }

        /**
         * The other recordings of [song] among search [results]: the same title (brackets and tails aside), not the song
         * itself, one of each; the song's own artist first, slowed / sped-up / karaoke edits last, songs before videos.
         * At most [max].
         */
        fun candidates(song: Song, results: List<Song>, max: Int = 12): List<Song> {
            val want = bare(song.title)
            if (want.isEmpty()) return emptyList()
            val mine = song.artists.map { it.name.lowercase() }.filter { it.isNotBlank() }.toSet()
            fun byArtist(s: Song) = s.artists.any { a -> a.name.lowercase().let { n -> mine.any { it in n || n in it } } }
            val asked = com.prism.music.data.innertube.SearchRank.norm(song.title)
            // "sped up//nightcore": slashes would join the words, so they part them first.
            fun knockoff(s: Song) = com.prism.music.data.innertube.SearchRank.knockoffMarks(s.title.replace(SLASHES, " "), asked).isNotEmpty()
            return results.asSequence()
                .filter { it.id != song.id && !it.isLive && !it.isEpisode && bare(it.title) == want }
                .distinctBy { it.id }
                .sortedWith(compareBy({ knockoff(it) }, { !byArtist(it) }, { it.isVideo }))
                .take(max)
                .toList()
        }

        /**
         * [songs] as [filter] offers them: Top results keep songs and videos, Songs only songs, Videos only videos; a
         * live stream or podcast episode is never a version. One of each.
         */
        fun offered(filter: SearchFilter, songs: List<Song>): List<Song> = songs
            .filter { s ->
                !s.isLive && !s.isEpisode && when (filter) {
                    SearchFilter.SONGS -> !s.isVideo
                    SearchFilter.VIDEOS -> s.isVideo
                    else -> true
                }
            }
            .distinctBy { it.id }

        /**
         * #393 (1.8.8.5): of the listed [versions], those the words typed in the sheet's filter fit: each word somewhere in
         * the title, the artists or the album (or "video" for a video), case and accents aside. Blank: all of them.
         */
        fun matching(versions: List<Song>, query: String): List<Song> {
            val words = LibrarySearch.norm(query).split(' ').filter { it.isNotBlank() }
            if (words.isEmpty()) return versions
            return versions.filter { v ->
                val hay = LibrarySearch.norm(listOfNotNull(v.title, v.artistText, v.album?.title, if (v.isVideo) "video" else null).joinToString(" "))
                words.all { it in hay }
            }
        }

        /**
         * #393: what a search of YouTube for the typed words offers as [song]'s version: any song or video found, not the
         * song itself, nor a live stream or an episode; one of each, in the search's order, at most [max].
         */
        fun searched(song: Song, results: List<Song>, max: Int = 20): List<Song> =
            results.asSequence().filter { it.id != song.id && !it.isLive && !it.isEpisode }.distinctBy { it.id }.take(max).toList()

        /**
         * I294 (1.8.9.6, #810): the explicit copy of the clean [song] among search [results]: marked explicit, a song (not a
         * video), the same recording ([candidates]' title and artist match, [sameRecording]'s album and length). Null when
         * [song] is itself explicit, or YouTube has no such sibling.
         */
        fun explicitSibling(song: Song, results: List<Song>): Song? {
            if (song.explicit || song.isVideo || song.isLive || song.isEpisode) return null
            return candidates(song, results).firstOrNull { it.explicit && sameRecording(song, it) }
        }

        /**
         * I294: whether a look for [song]'s explicit copy is made at all: the switch is on, explicit songs may play
         * ([ExplicitContent.SHOW], so never with Skip or Hide), there's a network, and the clean song isn't already on the
         * phone (its file plays as it is).
         */
        fun looksForExplicit(song: Song, prefer: Boolean, mode: com.prism.music.data.prefs.ExplicitContent, online: Boolean, onPhone: Boolean): Boolean =
            prefer && mode == com.prism.music.data.prefs.ExplicitContent.SHOW && online && !onPhone &&
                !song.explicit && !song.isVideo && !song.isLive && !song.isEpisode && !song.isLocal && !song.isUpload && !song.isRss

        /** [song], or its explicit copy when the switch is on and [lookup] (the search for it, null when it failed) finds one. */
        suspend fun preferringExplicit(
            song: Song, prefer: Boolean, mode: com.prism.music.data.prefs.ExplicitContent, online: Boolean, onPhone: Boolean,
            lookup: suspend (Song) -> List<Song>?,
        ): Song {
            if (!looksForExplicit(song, prefer, mode, online, onPhone)) return song
            return lookup(song)?.let { explicitSibling(song, it) } ?: song
        }

        /** [v] is [song]'s own recording put up again (same album and length): "Another upload" in the list. */
        fun sameRecording(song: Song, v: Song): Boolean =
            !v.isVideo && song.album?.title != null && v.album?.title.equals(song.album?.title, ignoreCase = true) &&
                (song.durationSec <= 0 || v.durationSec <= 0 || kotlin.math.abs(song.durationSec - v.durationSec) <= 2)
    }
}
