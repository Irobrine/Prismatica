package desktop.data

import android.content.Context
import android.content.MemoryPrefs
import android.content.SharedPreferences
import com.prism.music.data.PinnedSongs
import com.prism.music.data.PlaylistFolder
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * The Library's order and view choices on this computer, in the phone's own `library_order` preferences file
 * (`prefs/library_order.json` on the desktop, `shared_prefs/library_order.xml` on the phone), with the same keys:
 *
 * - `playlists` (the listener's own playlist order, one id a line) and `playlist_sort` (a [PlaylistSort] name);
 * - `pinned` (playlists, albums and artists pinned to the top of their tab, newest pin first, folders as `folder:<id>`);
 * - `hidden_playlists` (playlist ids, without `VL`);
 * - `sort:<list>` (each tab's sort: `library:songs`, `library:albums`, `library:artists`, the kind chips'
 *   `library:playlists:kind` / `library:albums:kind`, and `library:songs:from`);
 * - `albums:first_seen` (album id → when Prism first saw it, for Albums → Recently added).
 *
 * [prefs] null keeps everything in memory only (tests and a run without a data folder). State flows follow every
 * change made through this object, and a second object over the same preferences reads what is on disk at start.
 */
class LibraryOrder(private val prefs: SharedPreferences?) {
    private val _playlistOrder = MutableStateFlow(lines(KEY_PLAYLISTS))
    /** The listener's own playlist order (ids, top first); empty until they arrange them. */
    val playlistOrder: StateFlow<List<String>> = _playlistOrder.asStateFlow()

    private val _playlistSort = MutableStateFlow(readString(KEY_PLAYLIST_SORT))
    /** How the Library's playlists are sorted (a [desktop.ui.screens.PlaylistSort] name), or null for its default. */
    val playlistSort: StateFlow<String?> = _playlistSort.asStateFlow()

    private val _pinned = MutableStateFlow(lines(KEY_PINNED))
    /** Playlists, albums, artists and folders pinned to the top of their Library tab, newest pin first. */
    val pinned: StateFlow<List<String>> = _pinned.asStateFlow()

    private val _pinnedSongs = MutableStateFlow(PinnedSongs.decode(readString(KEY_PINNED_SONGS)))
    /** Songs pinned to the top of Library → Songs (newest pin first), shared with Android via `library_order`. */
    val pinnedSongs: StateFlow<List<Song>> = _pinnedSongs.asStateFlow()

    private val _hiddenPlaylists = MutableStateFlow(lines(KEY_HIDDEN_PLAYLISTS).toSet())
    /** Playlists hidden from Library's Playlists (ids without `VL`). */
    val hiddenPlaylists: StateFlow<Set<String>> = _hiddenPlaylists.asStateFlow()

    private val _albumFirstSeen = MutableStateFlow(AlbumFirstSeen.decode(readString(KEY_ALBUMS_FIRST_SEEN)))
    /** Album id → when Prism first saw it in the account's library (ms). */
    val albumFirstSeen: StateFlow<Map<String, Long>> = _albumFirstSeen.asStateFlow()

    /** The phone's name for the same times ([albumFirstSeen]). */
    val albumsSeen: StateFlow<Map<String, Long>> get() = albumFirstSeen

    private fun readString(key: String): String? = prefs?.getString(key, null)

    private fun lines(key: String): List<String> = readString(key).orEmpty().split("\n").filter { it.isNotBlank() }

    private fun putString(key: String, value: String?) {
        val editor = prefs?.edit() ?: return
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.apply()
    }

    fun sortOf(list: String): String? = readString("sort:$list")

    /** Keeps a list's sort under its own name; null goes back to its default. */
    fun setSort(list: String, name: String?) = putString("sort:$list", name)

    fun setPlaylistOrder(ids: List<String>) {
        _playlistOrder.value = ids
        putString(KEY_PLAYLISTS, ids.joinToString("\n"))
    }

    fun setPlaylistSort(name: String) {
        _playlistSort.value = name
        putString(KEY_PLAYLIST_SORT, name)
    }

    fun setPinned(id: String, on: Boolean) {
        val now = _pinned.value.filterNot { it == id }.let { if (on) listOf(id) + it else it }
        _pinned.value = now
        putString(KEY_PINNED, now.joinToString("\n"))
    }

    fun isSongPinned(id: String): Boolean = _pinnedSongs.value.any { it.id == id }

    @Synchronized
    fun setSongPinned(song: Song, on: Boolean) {
        val next = if (on) PinnedSongs.pin(_pinnedSongs.value, song) else PinnedSongs.unpin(_pinnedSongs.value, song.id)
        if (next == _pinnedSongs.value) return
        _pinnedSongs.value = next
        putString(KEY_PINNED_SONGS, PinnedSongs.encode(next))
    }

    @Synchronized
    fun setSongsPinned(songs: Collection<Song>, on: Boolean) {
        val next = PinnedSongs.setPinned(_pinnedSongs.value, songs, on)
        if (next == _pinnedSongs.value) return
        _pinnedSongs.value = next
        putString(KEY_PINNED_SONGS, PinnedSongs.encode(next))
    }

    fun toggleSongPinned(song: Song) = setSongPinned(song, !isSongPinned(song.id))

    fun setHidden(id: String, on: Boolean) {
        val key = id.removePrefix("VL")
        val now = if (on) _hiddenPlaylists.value + key else _hiddenPlaylists.value - key
        _hiddenPlaylists.value = now
        putString(KEY_HIDDEN_PLAYLISTS, now.joinToString("\n"))
    }

    /** Notes the albums in the library as just read: ones not seen before are first seen at [now]. */
    @Synchronized
    fun noteAlbumsSeen(ids: List<String>, now: Long = System.currentTimeMillis()) {
        val next = AlbumFirstSeen.noted(_albumFirstSeen.value, ids, now)
        if (next == _albumFirstSeen.value) return
        _albumFirstSeen.value = next
        putString(KEY_ALBUMS_FIRST_SEEN, AlbumFirstSeen.encode(next))
    }

    /** [noteAlbumsSeen] under the phone's AlbumFirstSeen name. */
    fun note(ids: List<String>, now: Long = System.currentTimeMillis()) = noteAlbumsSeen(ids, now)

    /** [forgetAlbum] under the phone's AlbumFirstSeen name. */
    fun forget(id: String) = forgetAlbum(id)

    /** An album taken out of the library: saved again later, it is new again. */
    @Synchronized
    fun forgetAlbum(id: String) {
        if (id !in _albumFirstSeen.value) return
        val next = _albumFirstSeen.value - id
        _albumFirstSeen.value = next
        putString(KEY_ALBUMS_FIRST_SEEN, AlbumFirstSeen.encode(next))
    }

    companion object {
        /** The phone's preferences file name. */
        const val PREFS = "library_order"
        const val KEY_PLAYLISTS = "playlists"
        const val KEY_PLAYLIST_SORT = "playlist_sort"
        const val KEY_PINNED = "pinned"
        const val KEY_PINNED_SONGS = PinnedSongs.KEY
        const val KEY_HIDDEN_PLAYLISTS = "hidden_playlists"
        const val KEY_ALBUMS_FIRST_SEEN = "albums:first_seen"

        const val KEY_SONGS = "library:songs"
        const val KEY_SONGS_FROM = "library:songs:from"
        const val KEY_ALBUMS = "library:albums"
        const val KEY_ALBUMS_KIND = "library:albums:kind"
        const val KEY_ARTISTS = "library:artists"
        const val KEY_PLAYLISTS_KIND = "library:playlists:kind"

        /** The same prefs the rest of the desktop keeps (`prefs/library_order.json` under [dataDir]). */
        fun open(dataDir: File = DesktopPaths.dataDir): LibraryOrder =
            LibraryOrder(DesktopSettings.prefsContext(dataDir).getSharedPreferences(PREFS, Context.MODE_PRIVATE))

        /** Kept in memory only. */
        fun inMemory(prefs: SharedPreferences = MemoryPrefs()): LibraryOrder = LibraryOrder(prefs)

        /** A folder's key among the pins (beside playlists', albums' and artists' ids). */
        fun folderPin(id: String) = "folder:$id"

        /** The folders pinned to the top of Library's Playlists (newest pin first), and the rest in their own order. */
        fun pinnedFolders(folders: List<PlaylistFolder>, pinned: List<String>): Pair<List<PlaylistFolder>, List<PlaylistFolder>> {
            val rank = pinned.withIndex().associate { (i, id) -> id to i }
            val (top, rest) = folders.partition { folderPin(it.id) in rank }
            return top.sortedBy { rank[folderPin(it.id)] } to rest
        }

        /** What Library's Playlists shows of [list]: the ones not [hidden], or with [onlyHidden] only those. */
        fun <T : BrowseItem> shownOf(list: List<T>, hidden: Set<String>, onlyHidden: Boolean = false): List<T> =
            if (hidden.isEmpty()) (if (onlyHidden) emptyList() else list)
            else list.filter { (it.id.removePrefix("VL") in hidden) == onlyHidden }

        /** [items] in the listener's [order]; ones not placed yet lead, in the order they came in. */
        fun <T : BrowseItem> inOrder(items: List<T>, order: List<String>): List<T> {
            if (order.isEmpty()) return items
            val at = order.withIndex().associate { it.value to it.index }
            val (placed, fresh) = items.partition { it.id in at }
            return fresh + placed.sortedBy { at.getValue(it.id) }
        }

        /** Pinned ones first (newest pin on top), then the rest in their order. */
        fun <T : BrowseItem> pinnedFirst(list: List<T>, pinned: List<String>): List<T> {
            if (pinned.isEmpty()) return list
            val rank = pinned.withIndex().associate { (i, id) -> id.removePrefix("VL") to i }
            val (top, rest) = list.partition { it.id.removePrefix("VL") in rank }
            return top.sortedBy { rank[it.id.removePrefix("VL")] } + rest
        }
    }
}

/** The phone's [com.prism.music.data.AlbumFirstSeen] rules, kept on the desktop's own preferences file. */
object AlbumFirstSeen {
    const val KEY = "albums:first_seen"

    /** [known] with [now] for each of [ids] it doesn't have yet. */
    fun noted(known: Map<String, Long>, ids: List<String>, now: Long): Map<String, Long> {
        val fresh = ids.filter { it.isNotEmpty() && it !in known }
        return if (fresh.isEmpty()) known else known + fresh.associateWith { now }
    }

    /** [albums] with the most recently added first; ties (and ones with no time) stay in the order they came in. */
    fun <T> newestFirst(albums: List<T>, addedAt: (T) -> Long?): List<T> = albums.sortedByDescending { addedAt(it) ?: 0L }

    fun encode(times: Map<String, Long>): String = times.entries.joinToString("\n") { "${it.key}\t${it.value}" }

    fun decode(text: String?): Map<String, Long> = text.orEmpty().lineSequence().mapNotNull { line ->
        val at = line.substringAfterLast('\t', "").toLongOrNull() ?: return@mapNotNull null
        line.substringBeforeLast('\t').takeIf { it.isNotEmpty() }?.let { it to at }
    }.toMap()
}
