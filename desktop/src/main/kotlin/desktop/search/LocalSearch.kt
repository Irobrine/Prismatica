package desktop.search

import com.prism.music.data.LibrarySearch
import com.prism.music.data.local.SearchTags
import com.prism.music.data.model.Song
import desktop.offline.DownloadInfo
import desktop.offline.DownloadState
import desktop.offline.LocalTrack
import desktop.offline.Offline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** What "On this phone" searches on the desktop: your music folders' files and the downloads that finished. */
data class OnThisPhoneData(
    val files: List<Song> = emptyList(),
    val downloads: List<Song> = emptyList(),
) {
    val all: List<Song> get() = files + downloads
}

/** The source Search reads "On this phone" from (Main/Offline in production, a fake in tests). */
interface OnThisPhoneSource {
    val data: StateFlow<OnThisPhoneData>
}

/** The data from the local library's tracks and the downloads that are DONE, newest download first. */
internal fun onThisPhoneData(
    tracks: List<LocalTrack>,
    downloads: Map<String, DownloadInfo>,
): OnThisPhoneData = OnThisPhoneData(
    files = tracks.map { it.song },
    downloads = downloads.values
        .filter { it.state == DownloadState.DONE }
        .sortedByDescending { it.addedAt }
        .map { it.song },
)

/**
 * "On this phone" for Search, from the desktop's [Offline] (Local files and Downloads). The first value is ready at
 * once from the flows' current values; later changes follow them while [scope] is alive.
 */
class OfflineOnThisPhone internal constructor(
    tracks: StateFlow<List<LocalTrack>>,
    downloads: StateFlow<Map<String, DownloadInfo>>,
    scope: CoroutineScope,
) : OnThisPhoneSource {
    constructor(offline: Offline, scope: CoroutineScope) : this(
        offline.local?.tracks ?: MutableStateFlow(emptyList()),
        offline.downloads.downloads,
        scope,
    )

    override val data: StateFlow<OnThisPhoneData> = combine(tracks, downloads, ::onThisPhoneData)
        .stateIn(scope, SharingStarted.Eagerly, onThisPhoneData(tracks.value, downloads.value))
}

/**
 * Pre-indexed songs for "On this phone" search: normalizes titles, artists and albums once per song list, so each
 * query only scans precomputed strings with combined-first rejection. Desktop port of the phone's PhoneSearchIndex;
 * Latin reading tags come from the desktop's [SearchTags] stand-in (empty until a reader is available).
 */
class PhoneSearchIndex(songs: List<Song>) {
    private class Entry(
        val song: Song,
        val title: String,
        val titleJoined: String,
        val artist: String,
        val artistJoined: String,
        val album: String,
        val albumJoined: String,
        val combined: String,
        val combinedJoined: String,
        val sortTitle: String,
    )

    private val entries: Array<Entry> = Array(songs.size) { i ->
        val s = songs[i]
        val title = withRoman(LibrarySearch.norm(s.title), SearchTags.forTitle(s.title))
        val titleJoined = title.replace(" ", "")
        val artistText = s.artistText
        val artist = withRoman(LibrarySearch.norm(artistText), SearchTags.forText(artistText))
        val artistJoined = artist.replace(" ", "")
        val albumText = s.album?.title.orEmpty()
        val album = withRoman(LibrarySearch.norm(albumText), SearchTags.forText(albumText))
        val albumJoined = album.replace(" ", "")
        Entry(
            song = s,
            title = title,
            titleJoined = titleJoined,
            artist = artist,
            artistJoined = artistJoined,
            album = album,
            albumJoined = albumJoined,
            combined = "$title $artist $album",
            combinedJoined = "$titleJoined$artistJoined$albumJoined",
            sortTitle = s.title.lowercase(),
        )
    }

    /**
     * Songs whose title, artist or album has every word of [query] (or its letters joined, "acdc" for "AC/DC"),
     * best first: titles that start with it, then titles, artists and albums that have it. Ties sorted by title.
     * Each song once.
     */
    fun find(query: String): List<Song> {
        val q = LibrarySearch.norm(query)
        val words = q.split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val joined = q.replace(" ", "")
        fun matches(hay: String, hayJoined: String): Boolean {
            var allIn = true
            for (w in words) {
                if (w !in hay) { allIn = false; break }
            }
            return allIn || (joined.isNotEmpty() && joined in hayJoined)
        }
        val hits = ArrayList<Pair<Int, Entry>>()
        for (i in entries.indices) {
            val e = entries[i]
            // Fast rejection: if the combined fields don't match, no single field can match either.
            if (!matches(e.combined, e.combinedJoined)) continue
            val titleMatch = matches(e.title, e.titleJoined)
            val artistMatch = if (titleMatch) false else matches(e.artist, e.artistJoined)
            val rank = when {
                titleMatch && (e.title.startsWith(q) || (joined.isNotEmpty() && e.titleJoined.startsWith(joined))) -> 0
                titleMatch -> 1
                artistMatch -> 2
                else -> 3
            }
            hits += rank to e
        }
        hits.sortWith(compareBy({ it.first }, { it.second.sortTitle }))
        return hits.map { it.second.song }.distinctBy { it.id }
    }

    companion object {
        private fun withRoman(normal: String, roman: List<String>): String {
            if (roman.isEmpty()) return normal
            val sb = StringBuilder(normal.length + roman.size * 16)
            sb.append(normal)
            for (i in roman.indices) {
                val r = LibrarySearch.norm(roman[i])
                if (r.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(r)
                }
            }
            return sb.toString()
        }
    }
}

/** [songs] matched as the phone's phoneMatches does (a fresh index for one query). */
fun phoneMatches(query: String, songs: List<Song>): List<Song> = PhoneSearchIndex(songs).find(query)

/** What a single "On this phone" search shows: the file matches, the download matches and the lines of lyric-only matches. */
data class OnThisPhoneResults(
    val files: List<Song>,
    val downloads: List<Song>,
    val lyricLines: Map<String, String>,
) {
    val isEmpty: Boolean get() = files.isEmpty() && downloads.isEmpty()
}

/**
 * The phone's PhoneResults calculation: files and downloads matched by name, then (in lyrics mode) saved-lyric
 * matches among them added after the name matches, with the quoted line for each added song.
 */
fun onThisPhoneResults(
    data: OnThisPhoneData,
    query: String,
    fileIndex: PhoneSearchIndex,
    downloadIndex: PhoneSearchIndex,
    lyricMatches: List<SavedLyricMatch> = emptyList(),
): OnThisPhoneResults {
    val f = fileIndex.find(query)
    val d = downloadIndex.find(query)
    val lines = lyricExtras(f + d, lyricMatches)
    if (lines.isEmpty()) return OnThisPhoneResults(f, d, lines)
    val allSongs = data.all
    val fileIds = data.files.mapTo(HashSet()) { it.id }
    val byId = allSongs.associateBy { it.id }
    val extra = lines.keys.mapNotNull { byId[it] }
    return OnThisPhoneResults(
        files = (f + extra.filter { it.id in fileIds }).distinctBy { it.id },
        downloads = (d + extra.filter { it.id !in fileIds }).distinctBy { it.id },
        lyricLines = lines,
    )
}

/** The fewest songs "On this phone" shows at the top of All results. */
const val ON_THIS_PHONE_TOP_HITS = 3

/** At most [limit] "On this phone" matches for the top of All results: files and downloads together, each song once. */
fun onThisPhoneTopHits(fileHits: List<Song>, downloadHits: List<Song>, limit: Int = ON_THIS_PHONE_TOP_HITS): List<Song> =
    (fileHits + downloadHits).distinctBy { it.id }.take(limit)
