package desktop.ui.offline

import com.prism.music.R
import com.prism.music.data.SongMetadata
import com.prism.music.data.local.SearchTags
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.offline.LocalLibrary
import desktop.offline.LocalTrack

/**
 * Local files' sort keys and grouping (the phone's LocalMusicScreen models): songs, albums and artists each keep their
 * own order, persisted as one string in `local_sort` ("songs:TITLE:0|albums:TITLE:0|artists:NAME:0"). Before #35 the
 * setting held only the songs' order ("TITLE", "ADDED", ...), which still parses.
 */
enum class SongKey(val label: String, val dirs: Pair<String, String> = AZ) {
    TITLE(tr(R.string.title)),
    ARTIST(tr(R.string.artist)),
    ALBUM(tr(R.string.album)),
    ADDED(tr(R.string.date_added), NEWEST),
    YEAR(tr(R.string.year), NEWEST),
    DURATION(tr(R.string.length), tr(R.string.longest_first) to tr(R.string.shortest_first)),
    SIZE(tr(R.string.file_size), tr(R.string.largest_first) to tr(R.string.smallest_first)),
}

enum class AlbumKey(val label: String, val dirs: Pair<String, String> = AZ) {
    TITLE(tr(R.string.title)),
    ARTIST(tr(R.string.artist)),
    YEAR(tr(R.string.year), NEWEST),
    ADDED(tr(R.string.date_added), NEWEST),
    SONGS(tr(R.string.number_of_songs), MOST),
}

enum class ArtistKey(val label: String, val dirs: Pair<String, String> = AZ) {
    NAME(tr(R.string.name)),
    SONGS(tr(R.string.number_of_songs), MOST),
    ALBUMS(tr(R.string.number_of_albums), MOST),
}

val AZ = tr(R.string.a_to_z) to tr(R.string.z_to_a)
val NEWEST = tr(R.string.newest_first) to tr(R.string.oldest_first)
val MOST = tr(R.string.most_first) to tr(R.string.fewest_first)

/** One list's order: what by, and whether it's the other way round from usual. */
data class LocalOrder<K>(val key: K, val reversed: Boolean = false)

/** Songs', albums' and artists' orders, kept in one setting. */
data class LocalOrders(
    val songs: LocalOrder<SongKey>,
    val albums: LocalOrder<AlbumKey>,
    val artists: LocalOrder<ArtistKey>,
) {
    fun encode(): String =
        "songs:${songs.key}:${if (songs.reversed) 1 else 0}|albums:${albums.key}:${if (albums.reversed) 1 else 0}|" +
            "artists:${artists.key}:${if (artists.reversed) 1 else 0}"

    companion object {
        private inline fun <reified K : Enum<K>> part(v: String, name: String, def: K): LocalOrder<K> {
            val bits = v.split('|').firstOrNull { it.startsWith("$name:") }?.split(':') ?: return LocalOrder(def)
            val key = enumValues<K>().firstOrNull { it.name == bits.getOrNull(1) } ?: def
            return LocalOrder(key, bits.getOrNull(2) == "1")
        }

        fun parse(v: String): LocalOrders {
            if (!v.contains(':')) {
                return LocalOrders(
                    LocalOrder(SongKey.entries.firstOrNull { it.name == v } ?: SongKey.TITLE),
                    LocalOrder(AlbumKey.TITLE),
                    LocalOrder(ArtistKey.NAME),
                )
            }
            return LocalOrders(part(v, "songs", SongKey.TITLE), part(v, "albums", AlbumKey.TITLE), part(v, "artists", ArtistKey.NAME))
        }

        val DEFAULT = LocalOrders(LocalOrder(SongKey.TITLE), LocalOrder(AlbumKey.TITLE), LocalOrder(ArtistKey.NAME))
    }
}

/** How many of the newest files and albums "Recently added" and "Added albums" show. */
const val ADDED_SONGS = 100
const val ADDED_ALBUMS = 40

/** One album among the files, its songs in track order. */
data class LocalAlbum(
    val id: String,
    val title: String,
    val artist: String,
    val year: Int,
    val tracks: List<LocalTrack>,
) {
    val art: String? get() = tracks.firstNotNullOfOrNull { it.song.thumbnail }
    /** When its newest file last changed (the desktop's closest measure to the phone's date added). */
    val addedAt: Long get() = tracks.maxOf { it.modified }
}

/** One artist among the files, with their albums. */
data class LocalArtist(
    val key: String,
    val name: String,
    val tracks: List<LocalTrack>,
    val albums: List<LocalAlbum>,
) {
    val art: String? get() = albums.firstNotNullOfOrNull { it.art }
}

internal fun <T> Comparator<T>.way(reversed: Boolean): Comparator<T> = if (reversed) reversed() else this

/** The song as Prism shows it, with the listener's metadata edits when SongMetadata is available. */
fun shownSong(track: LocalTrack): Song = SongMetadata.shownOf(track.song)

fun shownSongs(tracks: List<LocalTrack>): Map<String, Song> = tracks.associate { it.id to SongMetadata.shownOf(it.song) }

/** How a file's year tag is read ("2020", "2020-05-01"): 0 when it names none. */
fun yearOf(track: LocalTrack): Int =
    track.year.trim().toIntOrNull() ?: Regex("\\d{4}").find(track.year.trim())?.value?.toIntOrNull() ?: 0

internal fun artistKey(name: String): String = name.trim().lowercase().ifBlank { "\uFFFF" }

/** Songs in their track order within an album, as the phone's inTrackOrder. */
fun inTrackOrder(tracks: List<LocalTrack>): List<LocalTrack> {
    val shown = shownSongs(tracks)
    return tracks.sortedWith(
        compareBy<LocalTrack> { it.track.takeIf { n -> n > 0 } ?: Int.MAX_VALUE }
            .thenBy { shown.getValue(it.id).title.lowercase() },
    )
}

/**
 * The files' albums: grouped by their shown album title, with the listener's metadata edits joined to a file album
 * when the edited title names one (as on the phone), otherwise an edited-only album. Files without an album tag group
 * by folder so unrelated untagged files don't all become one album.
 */
fun albumsOf(tracks: List<LocalTrack>): List<LocalAlbum> {
    if (tracks.isEmpty()) return emptyList()
    val shown = shownSongs(tracks)
    fun editedAlbum(t: LocalTrack): String? = SongMetadata.shared?.of(t.id)?.album?.trim()?.takeIf { it.isNotEmpty() }
    fun albumTitle(t: LocalTrack): String? = shown.getValue(t.id).album?.title?.trim()?.takeIf { it.isNotEmpty() }
    fun ownKey(t: LocalTrack): String {
        val title = albumTitle(t)
        return if (title != null) "album:${title.lowercase()}" else "folder:${LocalLibrary.folderKey(LocalLibrary.folderOf(t.path)).lowercase()}"
    }

    // Files' own albums by title: an edited song joins one when its new title names just that one.
    val ownByTitle = tracks.filter { editedAlbum(it) == null }
        .filter { albumTitle(it) != null }
        .groupBy { albumTitle(it)!!.lowercase() }
        .mapValues { (_, ts) -> ts.map(::ownKey).distinct() }

    fun keyOf(t: LocalTrack): String {
        val edit = editedAlbum(t) ?: return ownKey(t)
        return ownByTitle[edit.lowercase()]?.singleOrNull() ?: "edited:${edit.lowercase()}"
    }

    val unknownAlbum = tr(R.string.unknown_album)
    return tracks.groupBy(::keyOf).map { (key, ts) ->
        val title = ts.firstNotNullOfOrNull { t -> if (editedAlbum(t) == null) albumTitle(t) else null }
            ?: ts.firstNotNullOfOrNull { albumTitle(it) }
            ?: editedAlbum(ts.first())
            ?: unknownAlbum
        val artist = ts.map { shown.getValue(it.id).primaryArtist }.filter { it.isNotBlank() }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
        LocalAlbum(key, title, artist, ts.maxOf(::yearOf), inTrackOrder(ts))
    }.sortedWith(compareBy<LocalAlbum> { it.title == unknownAlbum }.thenBy { it.title.lowercase() })
}

/** The files grouped by their shown primary artist, each with their albums. */
fun artistsOf(tracks: List<LocalTrack>, albums: List<LocalAlbum> = albumsOf(tracks)): List<LocalArtist> {
    if (tracks.isEmpty()) return emptyList()
    val shown = shownSongs(tracks)
    val albumOf = albums.flatMap { a -> a.tracks.map { it.id to a.id } }.toMap()
    val unknownArtist = tr(R.string.unknown_artist)
    return tracks.groupBy { artistKey(shown.getValue(it.id).primaryArtist) }.map { (key, ts) ->
        val ids = ts.mapNotNull { albumOf[it.id] }.toSet()
        val name = shown.getValue(ts.first().id).primaryArtist
        LocalArtist(key, name.ifBlank { unknownArtist }, ts, albums.filter { it.id in ids })
    }.sortedWith(compareBy<LocalArtist> { it.key == "\uFFFF" }.thenBy { it.name.lowercase().removePrefix("the ") })
}

/** The songs in the chosen order (favourites and search use the same order). */
fun sortedTracks(tracks: List<LocalTrack>, order: LocalOrder<SongKey>): List<LocalTrack> {
    if (tracks.isEmpty()) return tracks
    val r = order.reversed
    val shown = shownSongs(tracks)
    fun title(t: LocalTrack) = shown.getValue(t.id).title.lowercase()
    fun album(t: LocalTrack) = shown.getValue(t.id).album?.title?.lowercase().orEmpty()
    val byTitle = compareBy<LocalTrack> { title(it) }
    val inAlbum = compareBy<LocalTrack> { album(it) }
        .thenBy { it.track.takeIf { n -> n > 0 } ?: Int.MAX_VALUE }.thenBy { title(it) }
    return tracks.sortedWith(
        when (order.key) {
            SongKey.TITLE -> byTitle.way(r)
            SongKey.ARTIST -> compareBy<LocalTrack> { artistKey(shown.getValue(it.id).primaryArtist) }.way(r).thenBy { album(it) }.then(inAlbum)
            SongKey.ALBUM -> compareBy<LocalTrack> { album(it).ifBlank { "\uFFFF" } }.way(r).then(inAlbum)
            SongKey.ADDED -> compareByDescending<LocalTrack> { it.modified }.way(r).then(byTitle)
            SongKey.YEAR -> compareByDescending<LocalTrack> { yearOf(it) }.way(r).then(inAlbum)
            SongKey.DURATION -> compareByDescending<LocalTrack> { shown.getValue(it.id).durationSec }.way(r).then(byTitle)
            SongKey.SIZE -> compareByDescending<LocalTrack> { it.size }.way(r).then(byTitle)
        },
    )
}

fun sortedAlbums(albums: List<LocalAlbum>, order: LocalOrder<AlbumKey>): List<LocalAlbum> {
    if (albums.isEmpty()) return albums
    val r = order.reversed
    val unknownAlbum = tr(R.string.unknown_album)
    val unknownLast = compareBy<LocalAlbum> { it.title == unknownAlbum }
    val byTitle = compareBy<LocalAlbum> { it.title.lowercase() }
    return albums.sortedWith(
        when (order.key) {
            AlbumKey.TITLE -> unknownLast.then(byTitle.way(r))
            AlbumKey.ARTIST -> compareBy<LocalAlbum> { artistKey(it.artist) }.way(r).thenByDescending { it.year }.then(byTitle)
            AlbumKey.YEAR -> compareByDescending<LocalAlbum> { it.year }.way(r).then(byTitle)
            AlbumKey.ADDED -> compareByDescending<LocalAlbum> { it.addedAt }.way(r).then(byTitle)
            AlbumKey.SONGS -> compareByDescending<LocalAlbum> { it.tracks.size }.way(r).then(byTitle)
        },
    )
}

fun sortedArtists(artists: List<LocalArtist>, order: LocalOrder<ArtistKey>): List<LocalArtist> {
    if (artists.isEmpty()) return artists
    val r = order.reversed
    val byName = compareBy<LocalArtist> { it.key == "\uFFFF" }.thenBy { it.name.lowercase().removePrefix("the ") }
    return artists.sortedWith(
        when (order.key) {
            ArtistKey.NAME -> compareBy<LocalArtist> { it.key == "\uFFFF" }.then(compareBy<LocalArtist> { it.name.lowercase().removePrefix("the ") }.way(r))
            ArtistKey.SONGS -> compareByDescending<LocalArtist> { it.tracks.size }.way(r).then(byName)
            ArtistKey.ALBUMS -> compareByDescending<LocalArtist> { it.albums.size }.way(r).then(byName)
        },
    )
}

/** Newest files first, the phone's Recently added section list. */
fun addedSongTracks(tracks: List<LocalTrack>): List<LocalTrack> =
    tracks.sortedByDescending { it.modified }.take(ADDED_SONGS)

/** Newest albums first, the phone's Added albums section list. */
fun addedAlbumsOf(albums: List<LocalAlbum>): List<LocalAlbum> =
    albums.sortedByDescending { it.addedAt }.take(ADDED_ALBUMS)

/** The liked files in the chosen order. */
fun favouriteTracks(tracks: List<LocalTrack>, likedIds: Set<String>, order: LocalOrder<SongKey>): List<LocalTrack> =
    sortedTracks(tracks.filter { it.id in likedIds }, order)

/** Recently played files, newest first, by the order the phone's recentLocalIds keeps them. */
fun recentTracks(tracks: List<LocalTrack>, recentIds: List<String>): List<LocalTrack> {
    val byId = tracks.associateBy { it.id }
    return recentIds.mapNotNull { byId[it] }
}

/**
 * Searches the files over their shown title, artists, album and file metadata (album artist, year, filename): every
 * word typed must be in the text, or the words joined without spaces (the phone's Local files search).
 */
fun searchTracks(tracks: List<LocalTrack>, query: String, order: LocalOrder<SongKey>): List<LocalTrack> {
    val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return emptyList()
    val joined = words.joinToString("")
    return sortedTracks(tracks, order).filter { t ->
        val s = SongMetadata.shownOf(t.song)
        val hay = buildString {
            append(SearchTags.textFor(s))
            append(' ').append(s.title).append(' ').append(s.artistText).append(' ').append(s.album?.title.orEmpty())
            append(' ').append(t.albumArtist).append(' ').append(t.year)
            append(' ').append(java.io.File(t.path).nameWithoutExtension)
            append(' ').append(t.path)
        }.lowercase()
        words.all { it in hay } || joined in hay.replace(" ", "")
    }
}

/** Precomputed lists for the albums/artists pages: the artist's own songs on each of their albums. */
fun artistAlbumTracks(artist: LocalArtist): List<Pair<LocalAlbum, List<LocalTrack>>> {
    val mine = artist.tracks.mapTo(HashSet()) { it.id }
    return artist.albums.map { a -> a to a.tracks.filter { it.id in mine } }.filter { it.second.isNotEmpty() }
}

/** The local album's cover key in OwnCovers (kept apart from YouTube albums). */
fun localAlbumCoverKey(album: LocalAlbum): String = "local:${album.id}"
