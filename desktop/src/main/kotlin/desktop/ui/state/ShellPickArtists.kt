package desktop.ui.state

import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.MoodItem
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.SongItem
import desktop.data.MusicSource
import desktop.ui.screens.PickArtist
import desktop.ui.screens.PickGenre

/**
 * Loads the moods/genres shown on Pick artists: the longest Moods & genres shelf's tiles (phone
 * `PickArtistsScreen.loadGenres`). Empty when YouTube Music is unavailable.
 */
suspend fun pickGenresFrom(musicSource: MusicSource): List<PickGenre> {
    val shelves = runCatching { musicSource.moodsAndGenres() }.getOrDefault(emptyList())
    val moodShelf = shelves.filter { shelf -> shelf.items.any { it is MoodItem } }
        .maxByOrNull { shelf -> shelf.items.count { it is MoodItem } }
    return moodShelf?.items?.filterIsInstance<MoodItem>().orEmpty()
        .map { PickGenre(it.id, it.title, it.params) }
        .distinctBy { it.id + "|" + (it.params ?: "") }
}

/**
 * Artists of the chosen genres for Pick artists: main artists of the songs on each genre's shelves, then any
 * artist names from albums/playlists resolved through [searchSource] (exact name match, phone `genreArtists`).
 */
suspend fun pickArtistsForGenres(
    musicSource: MusicSource,
    searchSource: SearchSource?,
    chosen: List<PickGenre>,
    limit: Int = 40,
): List<PickArtist> {
    val found = LinkedHashMap<String, PickArtist>()
    val names = LinkedHashSet<String>()
    for (genre in chosen.take(6)) {
        val shelves = runCatching { musicSource.browseMood(genre.id, genre.params) }.getOrDefault(emptyList())
        for (shelf in shelves) {
            for (item in shelf.items) {
                when (item) {
                    is SongItem -> item.song.artists.forEach { ref ->
                        val id = ref.id?.takeIf { it.isNotBlank() }
                        if (id != null) {
                            found.putIfAbsent(id, PickArtist(id, ref.name, item.song.thumbnail))
                        } else if (ref.name.isNotBlank()) {
                            names.add(ref.name.trim())
                        }
                    }
                    is AlbumItem -> names.add(item.subtitle.substringBefore('•').substringBefore('·').trim())
                    is PlaylistItem -> names.add(item.subtitle.substringBefore('•').substringBefore('·').trim())
                    else -> Unit
                }
            }
        }
    }
    if (searchSource != null) {
        for (name in names.filter { it.isNotBlank() }.take(24)) {
            if (found.size >= limit) break
            val artist = runCatching {
                searchSource.search(name).artists.firstOrNull { it.title.trim().equals(name, ignoreCase = true) }
            }.getOrNull()
            if (artist != null) found.putIfAbsent(artist.id, PickArtist(artist.id, artist.title, artist.thumbnail))
        }
    }
    return found.values.take(limit)
}

/** Search artists for the Pick artists search box. */
suspend fun searchPickArtists(searchSource: SearchSource?, query: String): List<PickArtist> {
    val q = query.trim()
    if (q.isEmpty() || searchSource == null) return emptyList()
    return runCatching { searchSource.search(q).artists }.getOrDefault(emptyList())
        .map { PickArtist(it.id, it.title, it.thumbnail) }
}
