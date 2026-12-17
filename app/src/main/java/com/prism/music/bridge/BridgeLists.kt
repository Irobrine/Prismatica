package com.prism.music.bridge

import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.data.ExplicitFilter
import com.prism.music.data.PrismLibrary
import com.prism.music.data.ModelStore
import com.prism.music.data.SongMetadata
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.LyricWord
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.lyrics.RubySpan
import com.prism.music.data.lyrics.SourceFurigana
import com.prism.music.data.lyrics.roman.Script
import com.prism.music.data.prefs.RomanizeMode
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.PodcastItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.download.PlaylistDownloads
import com.prism.music.playback.AudioDiagnostics
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.tr
import com.prism.music.ui.screens.chipName
import com.prism.music.ui.screens.chipOrder
import com.prism.music.ui.screens.phoneMatches
import com.prism.music.ui.screens.sortedByKey
import com.prism.music.ui.screens.sortedByKeyDescending
import com.prism.music.data.listShown
import com.prism.music.data.openArtist
import com.prism.music.data.model.quickPicks
import com.prism.music.data.model.speedDial
import com.prism.music.data.db.mergeUploads
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import coil3.toBitmap
import coil3.request.allowHardware
import com.prism.music.data.shown
import com.prism.music.data.moreFromSongs
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Library songs, Downloads, Local files, the playlists and search results as lists on the PC, and the song's lyrics
 * (docs/pc-bridge.md, "Lists, search and lyrics on the PC"): the same lists Prismatica's screens show, played the same
 * way (the same queue's name), paged to the PC as it asks, after audio. Main thread, except where it says IO.
 */
internal class BridgeLists(private val c: AppContainer, private val link: BridgeLink, private val scope: CoroutineScope) {
    /**
     * One list on the PC: its kind (BridgeProtocol LIST_*), title, what it plays as, and its rows once loaded: songs, and
     * in search results also pages (albums, artists, playlists, shows) that open.
     */
    private class Entry(val id: String, val kind: Int, val title: String, val countHint: Int, val source: () -> QueueSource, val load: suspend () -> List<BrowseItem>) {
        var songs: List<BrowseItem>? = null
        var version = 0L
        var loadedAt = 0L
        var loading: Job? = null
        /** The last filtered view asked for: its filter, for the rows' version, and its rows. */
        var filtered: Triple<String, Long, List<BrowseItem>>? = null

        /** The rows the PC sees for [filter] (blank: all of them), as the phone's search of a list finds them. */
        fun view(filter: String): List<BrowseItem> {
            val all = songs.orEmpty()
            if (filter.isBlank()) return all
            filtered?.takeIf { it.first == filter && it.second == version }?.let { return it.third }
            val songRows = all.filterIsInstance<SongItem>()
            val byId = songRows.associateBy { it.song.id }
            val words = filter.lowercase().split(' ').filter { it.isNotBlank() }
            val rows = phoneMatches(filter, songRows.map { it.song }).mapNotNull { byId[it.id] } +
                all.filter { it !is SongItem && words.all { w -> w in it.title.lowercase() || w in it.subtitle.lowercase() } }
            filtered = Triple(filter, version, rows)
            return rows
        }
    }

    private fun rows(songs: List<Song>): List<BrowseItem> = songs.map { SongItem(it) }

    private val entries = LinkedHashMap<String, Entry>()
    private var catalogVersion = 0L
    private var search: Entry? = null
    private var opened: Entry? = null
    private var openJob: Job? = null
    private var searchJob: Job? = null
    private var jobs = emptyList<Job>()

    @OptIn(FlowPreview::class)
    fun start() {
        val lib = c.library
        val pl = c.prismLibrary
        jobs = listOf(
            // The catalog follows the library: songs liked, downloads done, local files found, playlists made or saved.
            scope.launch {
                merge(lib.likedShown, c.downloadState, c.localMusic.tracks, pl.lists, pl.playlists, lib.playlists, lib.albums, lib.artists, pl.albums, c.settings.flow, com.prism.music.ui.screens.homeShelfCache)
                    .debounce(CATALOG_DEBOUNCE_MS)
                    .collect { rebuild() }
            },
            // Home's YouTube shelves as the phone last kept them, until it loads Home again.
            scope.launch {
                keptShelves = runCatching { c.homeCache.read() }.getOrNull().orEmpty()
                rebuild()
            },
            // Romanization and furigana follow the phone's settings (and its pick for the song, and a dictionary coming).
            scope.launch {
                combine(c.settings.flow, c.romanizer.overrides, c.models.states) { _, _, _ -> }
                    .debounce(EXTRAS_DEBOUNCE_MS)
                    .collect { extrasChanged() }
            },
        )
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        searchJob?.cancel()
        openJob?.cancel()
    }

    /** The lists as Prismatica's Library shows them, sent to the PC when they change. */
    private fun rebuild() {
        val next = LinkedHashMap<String, Entry>()
        fun keep(e: Entry) {
            // A list already on the PC keeps what it has (its version and songs) until it's asked for again.
            next[e.id] = entries[e.id]?.takeIf { it.kind == e.kind && it.title == e.title } ?: e
        }
        val liked = c.library.likedShown.value
        keep(Entry(SONGS, BridgeProtocol.LIST_SONGS, tr(R.string.liked_songs), liked.size,
            { QueueSource(QueueKind.LIBRARY, tr(R.string.liked_songs)) }) { rows(c.library.likedShown.value) })
        val downloads = runCatching { c.downloads.completedSongs() }.getOrDefault(emptyList())
        keep(Entry(DOWNLOADS, BridgeProtocol.LIST_DOWNLOADS, tr(R.string.downloads), downloads.size,
            { QueueSource(QueueKind.PLAYLIST, tr(R.string.downloads), originId = "downloads") }) { rows(c.downloads.completedSongs()) })
        if (c.localMusic.hasPermission()) keep(Entry(LOCAL, BridgeProtocol.LIST_LOCAL, tr(R.string.local_files), c.localMusic.tracks.value.size,
            { QueueSource(QueueKind.LIBRARY, tr(R.string.local_files)) }) {
            c.localMusic.ensureScanned()
            rows(c.localMusic.tracks.value.sortedBy { SongMetadata.shownOf(it.song).title.lowercase() }.map { it.song })
        })
        // The playlists, as Library → Playlists lists them: the app's own, then saved ones (signed out), then the account's.
        val loggedIn = c.library.playlists.value.isNotEmpty()
        val items = c.prismLibrary.lists.value.map { it.item() to it.songs.size } +
            (if (loggedIn) emptyList() else c.prismLibrary.playlists.value.map { it.item() to -1 }) +
            c.library.playlists.value.filterIsInstance<PlaylistItem>().filter { PlaylistDownloads.canKeep(it.id) }.map { it to -1 }
        for ((item, count) in items.distinctBy { it.first.id }) {
            keep(Entry("pl:" + item.id, BridgeProtocol.LIST_PLAYLIST, item.title, count,
                { QueueSource(QueueKind.PLAYLIST, item.title, originId = item.id.removePrefix("VL"), page = PlaylistItem(item.id, item.title, item.subtitle, item.thumbnail)) },
            ) { rows(playlistSongs(item.id)) })
        }
        // Library's pills (but Downloads, a tab of its own already), in the phone's order, and Home's sections the PC has.
        keep(Entry(LIB_PLAYLISTS, BridgeProtocol.LIST_LIBRARY, tr(R.string.playlists), -1, { QueueSource(QueueKind.OTHER, tr(R.string.playlists)) }) { libraryPlaylists() })
        keep(Entry(LIB_SONGS, BridgeProtocol.LIST_LIBRARY, tr(R.string.songs), if (com.prism.music.data.SongsFrom.decode(c.library.sortOf(com.prism.music.data.SongsFrom.KEY)).isDefault) liked.size else -1,
            { QueueSource(QueueKind.LIBRARY, tr(R.string.songs)) }) { rows(librarySongs()) })
        keep(Entry(LIB_ALBUMS, BridgeProtocol.LIST_LIBRARY, tr(R.string.albums), -1, { QueueSource(QueueKind.OTHER, tr(R.string.albums)) }) { libraryAlbums() })
        keep(Entry(LIB_ARTISTS, BridgeProtocol.LIST_LIBRARY, tr(R.string.artists), -1, { QueueSource(QueueKind.OTHER, tr(R.string.artists)) }) { libraryArtists() })
        keep(Entry(LIB_HISTORY, BridgeProtocol.LIST_LIBRARY, tr(R.string.history), -1, { QueueSource(QueueKind.OTHER, tr(R.string.history)) }) { rows(history()) })
        for (s in homeLayout()) homeEntry(s)?.let { if (it.id !in next) keep(it) }
        // The playlists a song can be added to (the PC's Add to playlist menu; not a tab).
        keep(Entry(ADD_TARGETS, BridgeProtocol.LIST_TARGETS, tr(R.string.add_to_playlist), -1, { QueueSource(QueueKind.OTHER, "") }) { addTargets() })
        search?.let { next[it.id] = it }
        opened?.let { next[it.id] = it }
        val changed = next.keys.toList() != entries.keys.toList() || next.values.any { it.countHint != (entries[it.id]?.countHint ?: -2) || it.title != entries[it.id]?.title }
        // Lists whose songs changed under them (a song liked, a download done): their next request gets the new songs.
        for (e in next.values) if (e.songs != null && e.id != SEARCH && e.id != OPENED && e.countHint >= 0 && e.countHint != e.songs!!.size) e.loadedAt = 0
        entries.clear()
        entries.putAll(next)
        if (changed) publishCatalog()
    }

    private suspend fun playlistSongs(id: String): List<Song> {
        if (PrismLibrary.isPrismList(id)) return c.prismLibrary.list(id)?.songs.orEmpty()
        return withContext(Dispatchers.IO) {
            val cached: List<Song>? = withTimeoutOrNull(30_000) { runCatching { c.playlistSongs.songs(id) }.getOrNull() }
            cached ?: withTimeoutOrNull(30_000) { runCatching { c.ytm.playlistAll(id, limit = 2000).songs }.getOrNull() } ?: emptyList()
        }
    }

    private fun publishCatalog() {
        catalogVersion = (catalogVersion + 1) and 0xFFFF_FFFFL
        val m = MessageWriter(64 + entries.size * 64).begin(BridgeProtocol.LISTS).u32(catalogVersion.toInt()).u16(entries.size)
        for (e in entries.values) m.str(e.id).u8(e.kind).str(e.title.take(200)).u32(if (e.countHint < 0) -1 else e.countHint)
        // Search's pills, in the listener's order: the first is where search starts, as on the phone.
        val pills = chipOrder(c.settings.current.searchChips)
        m.u8(pills.size)
        for (f in pills) m.str(chipName(f)).str(f?.label ?: tr(R.string.on_this_phone))
        // The Library pill the phone opens on (its setting; Downloads and Tags aren't Library pills on the PC).
        m.str(when (c.settings.current.library.startTab) { "SONGS" -> LIB_SONGS; "ALBUMS" -> LIB_ALBUMS; "ARTISTS" -> LIB_ARTISTS; "HISTORY" -> LIB_HISTORY; else -> LIB_PLAYLISTS })
        link.setLists(m.finish().toArray())
    }

    /** LIST_REQUEST: the list's length and version, then the songs asked for (those matching its filter). */
    suspend fun request(p: ByteBuffer) {
        val id = p.str() ?: return
        if (p.remaining() < 10) return
        p.int // the PC's version: whatever it has, the phone's current one answers
        val first = p.int
        val count = (p.short.toInt() and 0xFFFF).coerceAtMost(BridgeProtocol.QUEUE_REQUEST_MAX)
        // Only the songs that match what's typed in the list's search box (absent: all of them).
        val filter = (if (p.hasRemaining()) p.str() else null)?.trim()?.take(200).orEmpty()
        val e = entries[id] ?: return
        if (e.songs != null && (e.id == SEARCH || e.id == OPENED || System.currentTimeMillis() - e.loadedAt < FRESH_MS)) {
            val rows = if (filter.isEmpty()) e.view(filter) else withContext(Dispatchers.Default) { e.view(filter) }
            answer(e, rows, first, count, filter)
            return
        }
        if (e.loading?.isActive == true) return
        e.loading = scope.launch {
            val loaded = runCatching { e.load() }.getOrElse { emptyList() }
            if (e.songs?.map { it.id } != loaded.map { it.id }) e.version = (e.version + 1) and 0xFFFF_FFFFL
            e.songs = loaded
            e.loadedAt = System.currentTimeMillis()
            val rows = withContext(Dispatchers.Default) { e.view(filter) }
            answer(e, rows, first, count, filter)
        }
    }

    private fun answer(e: Entry, rows: List<BrowseItem>, first: Int, count: Int, filter: String = "") {
        val out = ArrayList<ByteArray>()
        out += MessageWriter(64).begin(BridgeProtocol.LIST_INFO).str(e.id).u32(e.version.toInt()).u32(rows.size).str(filter).finish().toArray()
        var at = first.coerceAtLeast(0)
        val end = minOf(rows.size, first + count)
        val downloaded = runCatching { c.downloadState.value }.getOrDefault(emptyMap())
        while (at < end) {
            val n = minOf(BridgeProtocol.QUEUE_ITEMS_MAX, end - at)
            val m = MessageWriter(n * 140).begin(BridgeProtocol.LIST_ITEMS).str(e.id).u32(e.version.toInt()).u32(at).u16(n)
            for (i in at until at + n) writeRow(m, rows[i], downloaded)
            m.str(filter)
            out += m.finish().toArray()
            at += n
        }
        link.sendQueueItems(out)
    }

    private fun writeRow(m: MessageWriter, row: BrowseItem, downloaded: Map<String, com.prism.music.download.DownloadInfo>) {
        if (row is SongItem) {
            val s = row.song
            val flags = (if (s.explicit) 1 else 0) or (if (downloaded[s.id]?.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED) 2 else 0)
            m.str(s.id).str(s.title.take(200)).str(s.artistText.take(200)).u32((s.durationSec.coerceAtLeast(0) * 1000L).toInt()).u8(flags)
            return
        }
        val (page, said) = when (row) {
            is AlbumItem -> 1 to tr(R.string.album)
            is ArtistItem -> 2 to tr(R.string.artist)
            is PodcastItem -> 4 to tr(R.string.podcast)
            is com.prism.music.data.model.MoodItem -> 3 to tr(R.string.moods_genres)
            else -> 3 to tr(R.string.playlist)
        }
        // A page that opens: what kind in bits 4-6, and under it what the phone's search shows.
        m.str(row.id).str(row.title.take(200)).str(row.subtitle.ifBlank { said }.take(200)).u32(0).u8(4 or (page shl 4))
    }

    /** SEARCH: the results for the query, with the pill picked on the PC, into the list `search`, as the app's search finds them. */
    fun search(p: ByteBuffer) {
        if (p.remaining() < 4) return
        p.int
        val query = p.str()?.trim().orEmpty()
        val pill = (if (p.hasRemaining()) p.str() else null) ?: SearchFilter.SONGS.name
        searchJob?.cancel()
        if (query.isEmpty()) {
            search = null
            entries.remove(SEARCH)
            publishCatalog()
            return
        }
        searchJob = scope.launch {
            val songs = withContext(Dispatchers.Default) {
                withTimeoutOrNull(20_000) { runCatching { searchRows(query, pill) }.getOrNull() }
            }.orEmpty()
            val e = Entry(SEARCH, BridgeProtocol.LIST_SEARCH, query, songs.size, { QueueSource(QueueKind.OTHER, tr(R.string.search)) }) { songs }
            e.songs = songs
            e.version = ((search?.version ?: 0L) + 1) and 0xFFFF_FFFFL
            e.loadedAt = System.currentTimeMillis()
            search = e
            entries[SEARCH] = e
            publishCatalog()
            answer(e, songs, 0, BridgeProtocol.QUEUE_ITEMS_MAX * 2)
        }
    }

    /** COMMAND 12: play the list from a song (as tapping it in that screen does), or just that song next or at the end. */
    fun play(p: ByteBuffer) {
        val id = p.str() ?: return
        if (p.remaining() < 4) return
        val pos = p.int
        val key = p.str() ?: return
        val how = if (p.hasRemaining()) p.get().toInt() and 0xFF else 0
        val e = entries[id] ?: return
        if (how == 3) { shuffle(e); return }
        val rows = e.songs ?: return
        val row = rows.firstOrNull { it.id == key } ?: return
        if (row !is SongItem) { open(e, row); return }
        val songs = rows.filterIsInstance<SongItem>().map { it.song }
        val at = songs.indexOfFirst { it.id == key }
        if (at < 0) return
        val pc = c.player
        AudioDiagnostics.log("bridge", "the PC plays ${songs[at].id} from ${e.id} ($how)")
        when (how) {
            1 -> pc.playNext(songs[at])
            2 -> pc.addToQueue(songs[at])
            else -> pc.playQueue(songs.take(PLAY_LIMIT), at.coerceAtMost(PLAY_LIMIT - 1), e.source())
        }
    }

    /** COMMAND 12, how 3: the whole list shuffled, as its Shuffle button in Prismatica does (loaded first if need be). */
    private fun shuffle(e: Entry) {
        scope.launch {
            val fresh = e.songs?.takeIf { e.id == SEARCH || e.id == OPENED || System.currentTimeMillis() - e.loadedAt < FRESH_MS }
            val rows = fresh ?: runCatching { e.load() }.getOrElse { emptyList() }.also { loaded ->
                if (e.songs?.map { it.id } != loaded.map { it.id }) e.version = (e.version + 1) and 0xFFFF_FFFFL
                e.songs = loaded
                e.loadedAt = System.currentTimeMillis()
            }
            val songs = rows.filterIsInstance<SongItem>().map { it.song }
            AudioDiagnostics.log("bridge", "the PC shuffles ${e.id} (${songs.size} songs)")
            if (songs.isNotEmpty()) c.player.playQueue(songs, 0, e.source(), shuffle = true)
        }
    }

    /** What the phone's Search finds for [query] under [pill] (a SearchFilter's name, or PHONE: the phone's own music). */
    private suspend fun searchRows(query: String, pill: String): List<BrowseItem> {
        val explicit = c.settings.current.behavior.explicitContent
        val filter = SearchFilter.entries.firstOrNull { it.name == pill }
        val rows: List<BrowseItem> = when (filter) {
            null -> {
                c.localMusic.ensureScanned()
                rows((phoneMatches(query, c.localMusic.tracks.value.map { it.song }) + phoneMatches(query, c.downloads.completedSongs())).distinctBy { it.id })
            }
            SearchFilter.TOP -> {
                val taste = runCatching { c.taste.searchTaste() }.getOrDefault(com.prism.music.data.innertube.SearchRank.Taste.NONE)
                val top = ExplicitFilter.top(explicit, c.ytm.searchTop(query, taste))
                listOfNotNull(top.top) + top.sections.flatMap { it.second }
            }
            else -> ExplicitFilter.items(explicit, c.ytm.search(query, filter).items)
        }
        return rows.filter { it is SongItem || it is AlbumItem || it is ArtistItem || it is PlaylistItem || it is PodcastItem }.distinctBy { it.id }
    }

    /**
     * An artist's songs as its page in Prismatica has them: YouTube Music's songs shelf (the one titled with "song", all
     * songs and no videos), whole (the playlist behind its "See all"), else the few on the page. Offline, the page Prismatica
     * keeps or makes from the phone.
     */
    private suspend fun artistSongs(id: String): List<Song> {
        val opened = c.openArtist(id)
        val top = opened.page.shelves.firstOrNull { s ->
            s.items.isNotEmpty() && s.items.all { it is SongItem && !it.song.isVideo } && s.title.lowercase().contains("song")
        } ?: if (opened.fromPhone) opened.page.shelves.firstOrNull { s -> s.items.any { it is SongItem } } else null
        val quick = top?.items?.filterIsInstance<SongItem>()?.map { it.song }.orEmpty()
        val more = top?.moreBrowseId?.takeIf { it.startsWith("VL") && !opened.kept }
        val full = more?.let { runCatching { playlistSongs(it) }.getOrNull()?.filter { !it.isVideo } }
        return full?.takeIf { it.size > quick.size } ?: quick
    }

    // ------------------------------------------------------------------ Library's pills, as its screen lists them

    /** Pinned ones first (newest pin on top), then the rest as sorted (LibraryScreen's pinnedFirst). */
    private fun <T : BrowseItem> pinnedFirst(list: List<T>): List<T> {
        val pinned = c.library.pinned.value
        if (pinned.isEmpty()) return list
        val rank = pinned.withIndex().associate { (i, id) -> id.removePrefix("VL") to i }
        val (top, rest) = list.partition { it.id.removePrefix("VL") in rank }
        return top.sortedBy { rank[it.id.removePrefix("VL")] } + rest
    }

    /** Library → Playlists: Prism's own, saved ones (signed out), the account's; in the listener's sort; not those in folders. */
    private fun libraryPlaylists(): List<BrowseItem> {
        val loggedIn = c.settings.current.isLoggedIn
        val mine: List<BrowseItem> = c.prismLibrary.lists.value.map { it.item() } +
            (if (loggedIn) emptyList() else c.prismLibrary.playlists.value.map { it.item() }) +
            c.library.playlists.value.filter { PlaylistDownloads.canKeep(it.id) }
        val order = c.library.playlistOrder.value
        val sorted = when (c.library.playlistSort.value ?: if (order.isEmpty()) "LIBRARY" else "CUSTOM") {
            "CUSTOM" -> com.prism.music.data.LibraryRepository.inOrder(mine, order)
            "TITLE" -> mine.sortedBy { it.title.lowercase() }
            else -> mine
        }
        val inFolders = c.prismLibrary.folders.value.flatMap { f -> f.playlists.map { it.removePrefix("VL") } }.toSet()
        return pinnedFirst(sorted).filterNot { it.id.removePrefix("VL") in inFolders }.distinctBy { it.id }
    }

    /** Library → Songs: liked songs (or those and the playlists picked in "From"), in its sort. */
    private suspend fun librarySongs(): List<Song> {
        val liked = c.library.likedShown.value
        val likedAt = c.library.likedTimes.value
        val from = com.prism.music.data.SongsFrom.decode(c.library.sortOf(com.prism.music.data.SongsFrom.KEY))
        val lists = from.playlists.map { id ->
            c.prismLibrary.lists.value.firstOrNull { it.id == id }?.songs ?: runCatching { c.playlistSongs.songs(id) }.getOrNull().orEmpty()
        }
        val playlistAdded = c.playlistAdded.times.value
        val playlistTimes = from.playlists.associateWith { id ->
            c.prismLibrary.list(id)?.addedAt
                ?: playlistAdded[id.removePrefix("VL")]
                ?: playlistAdded[id]
                ?: emptyMap()
        }
        val manual = if (from.downloads) runCatching { c.downloads.completedManualEntries() }.getOrDefault(emptyList()) else emptyList()
        val smart = if (from.smartDownloads) runCatching { c.downloads.completedSmartEntries() }.getOrDefault(emptyList()) else emptyList()
        val localTracks = if (from.local) c.localMusic.tracks.value else emptyList()
        val merged = com.prism.music.data.SongsFrom.mergeTimed(
            liked,
            lists,
            from,
            downloads = manual.map { it.first },
            smartDownloads = smart.map { it.first },
            local = localTracks.map { it.song },
            likedAt = likedAt,
            playlistAt = playlistTimes,
            downloadAt = manual.associate { it.first.id to it.second },
            smartDownloadAt = smart.associate { it.first.id to it.second },
            localAt = localTracks.associate { it.song.id to it.modifiedAt },
        )
        return withContext(Dispatchers.Default) {
            when (c.library.sortOf("library:songs")) {
                "ADDED" -> merged.songs.sortedByKeyDescending { merged.addedAt[it.id] ?: 0L }
                "TITLE" -> merged.songs.sortedByKey { it.listShown.title.lowercase() }
                "ARTIST" -> merged.songs.sortedByKey({ it.listShown.primaryArtist.lowercase() }, { it.listShown.album?.title?.lowercase() ?: "" })
                "ALBUM" -> merged.songs.sortedByKey({ it.listShown.album?.title?.lowercase() ?: "\uFFFF" }, { it.listShown.title.lowercase() })
                else -> merged.songs
            }
        }
    }

    /** Library → Albums: saved on the phone, the account's (and from songs, signed out), in its sort and filter. */
    private fun libraryAlbums(): List<BrowseItem> {
        val saved = c.prismLibrary.albums.value
        val albums = (saved.map { it.item() } + c.library.albums.value + if (c.settings.current.isLoggedIn) emptyList() else c.library.albumsFromSongs.value).distinctBy { it.id }
        val albumSongs = c.library.albumSongs.value
        val downloaded = c.library.downloadedPerAlbum.value
        fun artistOf(a: BrowseItem) = albumSongs[a.id]?.first()?.primaryArtist ?: a.subtitle.split(" • ").firstOrNull { it != "Album" && it != "Single" && it != "EP" } ?: ""
        val sorted = when (com.prism.music.ui.screens.AlbumSort.of(c.library.sortOf("library:albums"))) {
            com.prism.music.ui.screens.AlbumSort.LIBRARY -> albums
            com.prism.music.ui.screens.AlbumSort.DOWNLOADED -> albums.sortedByDescending { downloaded.first[it.id] ?: downloaded.second[it.title.lowercase()] ?: 0 }
            com.prism.music.ui.screens.AlbumSort.MOST -> albums.sortedByDescending { albumSongs[it.id]?.size ?: 0 }
            com.prism.music.ui.screens.AlbumSort.TITLE -> albums.sortedByKey { it.title.lowercase() }
            com.prism.music.ui.screens.AlbumSort.ARTIST -> albums.sortedByKey({ artistOf(it).lowercase() }, { it.title.lowercase() })
            com.prism.music.ui.screens.AlbumSort.ADDED -> com.prism.music.ui.screens.albumsRecentlyAdded(albums, saved.associate { it.id to it.savedAt }, c.library.albumsSeen.times.value)
        }
        // Albums, singles or both (Library → Albums' filter).
        val kind = c.library.sortOf("library:albums:kind")
        val single = tr(R.string.single)
        fun isSingle(a: BrowseItem) = a.subtitle.split(" • ").firstOrNull()?.trim().let { it == "Single" || it == "EP" || it == single }
        return pinnedFirst(sorted.filter { a -> when (kind) { "ALBUMS" -> !isSingle(a); "SINGLES" -> isSingle(a); else -> true } })
    }

    /** Library → Artists: favourites first, the account's, then those of the songs; in its sort. */
    private fun libraryArtists(): List<BrowseItem> {
        val favorites = c.artistPrefs.favorites.value
        val starred = favorites.map { f -> ArtistItem(f.id, f.name, tr(R.string.favorite), f.thumbnail) }
        val artists: List<BrowseItem> = (starred + c.library.artists.value + c.library.artistsFromSongs.value).distinctBy { it.id }
        val fav = favorites.map { it.id }.toSet()
        val songs = c.library.artistSongs.value
        val sorted = when (c.library.sortOf("library:artists")) {
            "MOST" -> artists.sortedWith(compareByDescending<BrowseItem> { it.id in fav }.thenByDescending { songs[it.id] ?: 0 })
            "NAME" -> artists.sortedByKey({ if (it.id in fav) 0 else 1 }, { it.title.lowercase().removePrefix("the ") })
            else -> artists
        }
        return pinnedFirst(sorted)
    }

    /** Library → History, on this phone: newest first, a song played again in a row the same day once. */
    private suspend fun history(): List<Song> {
        val rows = c.db.plays().historyFlow(limit = HISTORY_LIMIT, minMs = 0).first()
        val zone = java.time.ZoneId.systemDefault()
        val out = ArrayList<Song>(rows.size)
        var lastId: String? = null
        var lastDay: java.time.LocalDate? = null
        for (r in rows) {
            val day = java.time.Instant.ofEpochMilli(r.playedAt).atZone(zone).toLocalDate()
            if (r.song.id == lastId && day == lastDay) continue
            lastId = r.song.id
            lastDay = day
            out += r.song.toSong()
        }
        return out
    }

    // ------------------------------------------------------------------ Home's sections

    /** Made for you: the phone's mixes (Daily Mixes, the time of day's...) and those of the library, each a page that opens. */
    private suspend fun madeForYou(): List<BrowseItem> {
        runCatching { c.forYou.refresh() }
        val online = c.network.online.value
        val made = c.forYou.mixes.value.orEmpty().filter { it.songs.isNotEmpty() }
        val yours = runCatching { c.yourMusic.sections(offlineOnly = !online).mixes }.getOrDefault(emptyList())
        return (made + yours).distinctBy { it.id }.map { PlaylistItem(MIX_PREFIX + it.id, it.title, it.subtitle, null) }
    }

    private suspend fun mixSongs(id: String): List<Song> =
        (if (id.startsWith(com.prism.music.data.seasonal.HolidayMixes.PREFIX)) c.seasonal.mix(id) else c.forYou.mix(id) ?: c.yourMusic.mix(id))?.songs.orEmpty()

    /** What a page opens into, as its screen in Prismatica: its songs (or, for a mood, its playlists), and how they play. */
    private fun pageOf(row: BrowseItem): Pair<QueueSource, suspend () -> List<BrowseItem>>? = when (row) {
        is AlbumItem -> QueueSource(QueueKind.ALBUM, row.title, originId = row.id, page = row) to suspend { rows(c.ytm.album(row.id).songs) }
        is ArtistItem -> QueueSource(QueueKind.PLAYLIST, tr(R.string.top_songs, row.title), originId = row.id) to suspend { rows(artistSongs(row.id)) }
        is PodcastItem -> QueueSource(QueueKind.PLAYLIST, row.title, originId = row.playlistId, page = row) to suspend { rows(c.ytm.podcast(row.id).episodes.map { it.song }) }
        is com.prism.music.data.model.MoodItem -> QueueSource(QueueKind.OTHER, row.title) to suspend {
            // A mood or genre: its shelves' playlists (and what else they hold), as its page lists them.
            c.ytm.browseShelves(row.id, row.params)
                .filter { !com.prism.music.data.meta.Genres.isRegional(it.title) }
                .flatMap { sh -> sh.items.filter { (it !is com.prism.music.data.model.MoodItem && it !is PlaylistItem) || !com.prism.music.data.meta.Genres.isRegional(it.title) } }
                .distinctBy { it.id }
        }
        is PlaylistItem -> when {
            row.id == NAV_LIKED -> QueueSource(QueueKind.LIBRARY, row.title) to suspend { rows(c.library.likedShown.value) }
            row.id == NAV_DOWNLOADS -> QueueSource(QueueKind.PLAYLIST, row.title, originId = "downloads") to suspend { rows(c.downloads.completedSongs()) }
            row.id.startsWith(GENRE_PREFIX) -> QueueSource(QueueKind.PLAYLIST, row.title, originId = "liked") to suspend { rows(genreSongs(row.id.removePrefix(GENRE_PREFIX))) }
            row.id.startsWith(MIX_PREFIX) -> QueueSource(QueueKind.PLAYLIST, row.title, originId = row.id.removePrefix(MIX_PREFIX)) to suspend { rows(mixSongs(row.id.removePrefix(MIX_PREFIX))) }
            // A station (an artist's radio, a mix of YouTube Music's): played as the radio it is.
            row.isMix -> QueueSource(QueueKind.RADIO, row.title) to suspend { rows(c.radio(row.seedVideoId, row.id, row.params, keepFirst = true).songs) }
            else -> QueueSource(QueueKind.PLAYLIST, row.title, originId = row.id.removePrefix("VL"), page = row) to suspend { rows(playlistSongs(row.id)) }
        }
        else -> null
    }

    // ------------------------------------------------------------------ Home, every section as the phone shows it

    /** Home's shelves from YouTube Music, as the phone has them now (or kept them last). */
    @Volatile private var keptShelves: List<com.prism.music.data.model.Shelf> = emptyList()

    private fun homeShelves(): List<com.prism.music.data.model.Shelf> = com.prism.music.ui.screens.homeShelfCache.value.ifEmpty { keptShelves }

    private fun knownShelves(): Map<String, String> =
        c.app.getSharedPreferences("home_shelf_ids", android.content.Context.MODE_PRIVATE).all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

    /** Home's sections as the phone shows them: the listener's layout (in season), then YouTube's shelves added by themselves. */
    private fun homeLayout(): List<com.prism.music.data.prefs.HomeSectionConfig> {
        val s = c.settings.current
        val layout = com.prism.music.data.prefs.HomeSections.inSeason(s.home.layout, c.seasonal.today()).filter { it.visible }
        val shelves = homeShelves()
        if (!s.autoAddSections || shelves.isEmpty()) return layout
        val placed = com.prism.music.ui.screens.matchShelves(s.home.layout.map { it.key }.filter { it.startsWith(com.prism.music.data.prefs.HomeSections.YT_PREFIX) }, shelves, knownShelves()).values
        val picks = shelves.quickPicks(s.accountName)
        val dial = shelves.speedDial(s.accountName)?.takeIf { s.home.layout.any { it.key == com.prism.music.data.prefs.HomeSections.SPEED_DIAL && it.visible } }
        val extra = com.prism.music.ui.screens.extraShelves(shelves, s.home.layout.map { it.key }.toSet(), placed, picks, picks, dial, s.home.hideKinds)
            .map { com.prism.music.data.prefs.HomeSectionConfig(com.prism.music.data.prefs.HomeSections.shelfKey(it.title), it.title) }
        return layout + extra
    }

    private fun offline(songs: List<Song>): List<Song> = if (c.network.online.value) songs else songs.filter { c.availableOffline(it.id) }

    /** One section of Home as a list: its rows (songs, or pages that open) and how its songs play. */
    private fun homeEntry(cfg: com.prism.music.data.prefs.HomeSectionConfig): Entry? {
        val key = cfg.key
        val title = cfg.titled()
        val id = when (key) { com.prism.music.data.prefs.HomeSections.MADE_FOR_YOU -> HOME_MADE_FOR_YOU; com.prism.music.data.prefs.HomeSections.QUICK_PICKS -> HOME_QUICK_PICKS; else -> "home:$key" }
        val songs = cfg.style == com.prism.music.data.prefs.SectionStyle.LIST
        val load: suspend () -> List<BrowseItem> = when {
            key == com.prism.music.data.prefs.HomeSections.MADE_FOR_YOU -> { { madeForYou() } }
            key == com.prism.music.data.prefs.HomeSections.QUICK_PICKS -> { { rows(quickPicks()) } }
            key == com.prism.music.data.prefs.HomeSections.REPLAY -> { { rows(replaySongs()) } }
            key == com.prism.music.data.prefs.HomeSections.GREETING -> { { greeting() } }
            key == com.prism.music.data.prefs.HomeSections.NEW_RELEASES -> { { newReleases() } }
            key == com.prism.music.data.prefs.HomeSections.RECENT -> { {
                val collections = c.recentCollections.items.value
                if (c.settings.current.behavior.recentShows == com.prism.music.data.prefs.RecentShows.COLLECTIONS && collections.isNotEmpty()) collections
                else rows(offline(c.library.recent.value).take(20))
            } }
            key == com.prism.music.data.prefs.HomeSections.GENRES -> { { topGenres() } }
            key == com.prism.music.data.prefs.HomeSections.MOODS -> { { if (!c.network.online.value) emptyList() else c.taste.rank(c.ytm.moodsAndGenres()).picks.take(12) } }
            key == com.prism.music.data.prefs.HomeSections.LIKED -> { { rows(offline(c.library.likedShown.value).take(20)) } }
            key == com.prism.music.data.prefs.HomeSections.DOWNLOADS -> { { withContext(Dispatchers.IO) { if (c.downloadState.value.isEmpty()) emptyList() else rows(c.downloads.completedSongs().take(20)) } } }
            key == com.prism.music.data.prefs.HomeSections.SPEED_DIAL -> { { speedDial() } }
            key == com.prism.music.data.prefs.HomeSections.ON_REPEAT -> { { rows(c.yourMusic.sections(offlineOnly = !c.network.online.value).onRepeat) } }
            key == com.prism.music.data.prefs.HomeSections.REPEAT_REWIND -> { { rows(c.yourMusic.sections(offlineOnly = !c.network.online.value).repeatRewind) } }
            key == com.prism.music.data.prefs.HomeSections.FORGOTTEN -> { { rows(c.yourMusic.sections(offlineOnly = !c.network.online.value).forgotten) } }
            key == com.prism.music.data.prefs.HomeSections.SEASONAL -> { {
                if (!c.network.online.value) emptyList()
                else com.prism.music.data.seasonal.HolidayMixes.on(c.seasonal.today()).map { m -> PlaylistItem(MIX_PREFIX + m.id, tr(m.name), tr(m.blurb), null) }
            } }
            key == com.prism.music.data.prefs.HomeSections.NEW_TO_YOU || key == com.prism.music.data.prefs.HomeSections.DEEP_CUTS -> { {
                val mixId = if (key == com.prism.music.data.prefs.HomeSections.NEW_TO_YOU) com.prism.music.data.foryou.Discover.NEW else com.prism.music.data.foryou.Discover.DEEP
                runCatching { c.discover.refresh(mixId) }
                rows(offline((c.discover.mixes.value[mixId] ?: c.forYou.mix(mixId))?.songs.orEmpty()))
            } }
            key == com.prism.music.data.prefs.HomeSections.ON_THIS_DAY -> { {
                val today = c.seasonal.today()
                runCatching { c.discover.loadOnThisDay(today) }
                rows(offline(c.discover.onThisDaySongs(today)))
            } }
            key.startsWith("pin:") || key.startsWith("rule:") -> { {
                rows(offline(runCatching { com.prism.music.ui.screens.OwnSections.songs(c, key) }.getOrDefault(emptyList())).take(if (songs) 20 else 30))
            } }
            // YouTube Music's own shelves (and keys this version doesn't know, as the phone falls back to them).
            else -> { { youtubeShelf(key) } }
        }
        return Entry(id, BridgeProtocol.LIST_HOME, title, -1, { QueueSource(QueueKind.OTHER, title) }, load)
    }

    /** A YouTube Music shelf of Home, matched as the phone matches it (its title, or its "more" link in another language). */
    private fun youtubeShelf(key: String): List<BrowseItem> {
        if (!c.network.online.value) return emptyList()
        val s = c.settings.current
        val shelves = homeShelves()
        val shelf = com.prism.music.ui.screens.matchShelves(listOf(key), shelves, knownShelves())[key]
            ?: shelves.firstOrNull { com.prism.music.data.prefs.HomeSections.shelfKey(it.title) == key } ?: return emptyList()
        if (com.prism.music.ui.screens.shelfKind(shelf) in s.home.hideKinds) return emptyList()
        return ExplicitFilter.items(s.behavior.explicitContent, shelf.items).distinctBy { it.id + "|" + it.title }
    }

    /** Replay: this year's most played songs so far. */
    private suspend fun replaySongs(): List<Song> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val start = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.DAY_OF_YEAR, 1); set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val ids = runCatching { c.db.plays().topSongs(start, now, 50).mergeUploads().map { it.songId } }.getOrDefault(emptyList())
        val byId = runCatching { c.db.songs().getAll(ids).associateBy { it.id } }.getOrDefault(emptyMap())
        ids.mapNotNull { byId[it]?.toSong() }
    }

    /** The shortcut tiles: Liked songs and Downloads, the playlists pinned there, then the albums played last. */
    private fun greeting(): List<BrowseItem> {
        val s = c.settings.current
        val out = ArrayList<BrowseItem>()
        for (sc in s.home.shortcuts) when (sc) {
            com.prism.music.data.prefs.HomeShortcut.LIKED -> out += PlaylistItem(NAV_LIKED, tr(R.string.liked_songs), "", null)
            com.prism.music.data.prefs.HomeShortcut.DOWNLOADS -> out += PlaylistItem(NAV_DOWNLOADS, tr(R.string.downloads), "", null)
            else -> Unit // the others open a screen, with no songs of their own
        }
        val lists = c.prismLibrary.lists.value
        for (p in s.home.playlists) {
            if (p.id.startsWith(PrismLibrary.PREFIX)) {
                val l = lists.firstOrNull { it.id == p.id } ?: continue
                out += l.item()
            } else out += PlaylistItem(p.id, p.title, "", p.thumbnail)
        }
        val recent = c.library.recent.value.distinctBy { s0 ->
            s0.album?.id ?: s0.album?.title?.let { "t:" + it.lowercase() + "|" + s0.primaryArtist.lowercase() } ?: s0.id
        }.take(s.home.recentTiles)
        for (song in recent) {
            val albumId = song.album?.id
            out += if (albumId != null) AlbumItem(albumId, song.album?.title.orEmpty(), song.primaryArtist, song.thumbnail) else SongItem(song)
        }
        return out
    }

    /** New from your artists: releases of the last 30 days, newest first (only starred artists', if so set). */
    private suspend fun newReleases(): List<BrowseItem> {
        if (!c.network.online.value) return emptyList()
        val today = java.time.LocalDate.now()
        var list = c.db.releases().fresh(today.year - 1).filter { com.prism.music.data.foryou.ReleaseRadar.isRecent(it, today, 30) }
        if (c.library.sortOf(com.prism.music.data.foryou.ReleaseRadar.STARRED_ONLY) != null)
            list = com.prism.music.data.foryou.ReleaseRadar.fromFavorites(list, c.artistPrefs.favorites.value.map { it.id }.toSet())
        return list.take(15).map { AlbumItem(it.id, it.title, "${it.kind} · ${it.artistName}", it.thumbnail, it.playlistId) }
    }

    /** Your top genres, from your liked songs: each opens your liked songs of that genre. */
    private suspend fun topGenres(): List<BrowseItem> {
        val sample = c.library.likedShown.value.take(150)
        val genres = c.meta.cachedGenres(sample)
        return com.prism.music.ui.tv.tvTopGenres(sample, genres).take(8).map { (g, songs) ->
            PlaylistItem(GENRE_PREFIX + g, com.prism.music.data.meta.Genres.shown(g), tr(R.string.liked_songs), songs.firstOrNull()?.thumbnail)
        }
    }

    private suspend fun genreSongs(genre: String): List<Song> {
        val liked = c.library.likedShown.value
        val genres = c.meta.cachedGenres(liked)
        return liked.filter { genres[it.id] == genre }
    }

    /** Speed dial: YouTube Music's tiles and yours, as the phone puts them together. */
    private suspend fun speedDial(): List<BrowseItem> {
        val s = c.settings.current
        val dial = homeShelves().speedDial(s.accountName)?.items.orEmpty()
        val mine = runCatching { com.prism.music.ui.screens.speedDialFromHistory(c) }.getOrDefault(emptyList())
        val more = (c.library.recent.value + c.library.likedShown.value).filter { !it.isEpisode && !it.isLive }.map(::SongItem)
        val tiles = com.prism.music.ui.screens.speedDialTiles(dial, mine, more, s.speedDialYouTubeOnly && dial.size >= 3, s.behavior.speedDialYoursFirst)
        val shown = if (c.network.online.value) tiles else tiles.filter { it is SongItem && c.availableOffline(it.id) }
        return if (shown.size < 3) emptyList() else shown
    }

    /**
     * Quick picks as Home shows them: YouTube Music's (Home's source setting), else today's set the phone made (it's
     * kept), else one made now as Home makes it, and kept so the phone shows the same. Offline, the phone's own.
     */
    private suspend fun quickPicks(): List<Song> {
        val s = c.settings.current
        if (!c.network.online.value) return runCatching { c.yourMusic.offlinePicks(count = 20) }.getOrDefault(emptyList())
        val filterSp: (List<Song>) -> List<Song> = { list ->
            list.filterNot { c.soundProof.blocks(it, com.prism.music.data.soundproof.SoundProofSurface.QUICK_PICKS) }
        }
        val youtube = c.homeCache.read()?.quickPicks(s.accountName)?.items?.filterIsInstance<SongItem>()?.map { it.song }.orEmpty()
        if (s.behavior.quickPicksSource == com.prism.music.data.prefs.QuickPicksSource.YOUTUBE) return filterSp(youtube)
        val day = java.time.LocalDate.now().toString()
        val whose = "${s.authUser}|${s.dataSyncId}|${s.accountName}"
        c.homeCache.readPicks(day, whose)?.let { return filterSp(it) }
        var asked = 0
        var failed = 0
        val made = withContext(Dispatchers.IO) {
            runCatching {
                c.yourMusic.quickPicks(youtube, radioOf = { seed: Song ->
                    asked++
                    try { c.ytm.next(seed.id, playlistId = "RDAMVM${seed.id}").songs } catch (e: Exception) { failed++; throw e }
                })
            }.getOrDefault(youtube)
        }
        if (made.isNotEmpty() && !(asked > 0 && failed == asked)) c.homeCache.writePicks(day, whose, made)
        return made
    }

    /** OPEN: a page in a list (an album, artist, playlist or show in search results) opens as the list `open`. */
    fun open(p: ByteBuffer) {
        val id = p.str() ?: return
        if (p.remaining() < 4) return
        p.int
        val key = p.str() ?: return
        val e = entries[id] ?: return
        val row = e.songs?.firstOrNull { it.id == key } ?: return
        if (row !is SongItem) open(e, row)
    }

    private fun open(from: Entry, row: BrowseItem) = open(from.id, row)

    private fun open(fromId: String, row: BrowseItem) {
        AudioDiagnostics.log("bridge", "the PC opens ${row.id} from $fromId")
        val (source, load) = pageOf(row) ?: return
        showOpened(row.title, source, load)
    }

    /** A page opened on the PC: the list `open`, replacing the one before, loaded now and its first rows sent. */
    private fun showOpened(title: String, source: QueueSource, load: suspend () -> List<BrowseItem>) {
        val e = Entry(OPENED, BridgeProtocol.LIST_OPENED, title, -1, { source }) {
            withContext(Dispatchers.IO) { withTimeoutOrNull(30_000) { runCatching { load() }.getOrNull() } }.orEmpty()
        }
        e.version = ((opened?.version ?: 0L) + 1) and 0xFFFF_FFFFL
        opened = e
        entries[OPENED] = e
        publishCatalog()
        openJob?.cancel()
        openJob = scope.launch {
            e.songs = e.load()
            e.loadedAt = System.currentTimeMillis()
            e.version = (e.version + 1) and 0xFFFF_FFFFL
            answer(e, e.songs.orEmpty(), 0, BridgeProtocol.QUEUE_ITEMS_MAX * 2)
        }
    }

    // ------------------------------------------------------------------ the song menu

    /** A queued song by its index and uid (PcBridge's queue). */
    var queueSong: (Int, String) -> Song? = { _, _ -> null }

    /** A short message for the listener, shown on the PC. */
    private fun notice(text: String) {
        link.sendQueueItems(listOf(MessageWriter(64 + text.length * 3).begin(BridgeProtocol.NOTICE).str(text.take(200)).finish().toArray()))
    }

    /** SONG_ACTION: what Prismatica's song menu does, for a song of a list, the queue, or the one playing. */
    fun songAction(p: ByteBuffer) {
        val listId = p.str() ?: return
        if (p.remaining() < 4) return
        val pos = p.int
        val key = p.str().orEmpty()
        if (!p.hasRemaining()) return
        val action = p.get().toInt() and 0xFF
        val arg = (if (p.hasRemaining()) p.str() else null).orEmpty()
        val song = when (listId) {
            NOW -> c.player.currentSong.value
            QUEUE -> queueSong(pos, key)
            else -> entries[listId]?.songs?.let { rows -> (rows.getOrNull(pos)?.takeIf { it.id == key } ?: rows.firstOrNull { it.id == key }) as? SongItem }?.song
        } ?: return
        val shown = song.shown
        AudioDiagnostics.log("bridge", "the PC's song menu: $action on ${song.id}")
        when (action) {
            1 -> { c.player.playRadio(song); notice("Radio from \u201c${shown.title}\u201d") }
            2 -> {
                val ref = if (song.isLocal || song.isEpisode) null else shown.artists.firstOrNull { it.name.isNotBlank() }
                if (ref == null) notice("No artist page for this song")
                else open(listId, ArtistItem(ref.id ?: (com.prism.music.data.innertube.YouTubeMusic.ARTIST_BY_NAME + ref.name), ref.name, "", null))
            }
            3 -> {
                val albumId = shown.album?.id
                if (albumId == null) notice("No album page for this song")
                else open(listId, AlbumItem(albumId, shown.album?.title.orEmpty(), shown.artistText, shown.thumbnail))
            }
            4, 5 -> scope.launch {
                val from = if (action == 4) com.prism.music.data.MoreFrom.ARTIST else com.prism.music.data.MoreFrom.ALBUM
                val songs = runCatching { c.moreFromSongs(shown, from, c.settings.current.view.parts.moreFromCount) }.getOrNull()?.songs.orEmpty()
                if (songs.isEmpty()) notice("Nothing more found")
                else {
                    c.player.playNext(songs, null)
                    notice(if (songs.size == 1) "1 song plays next" else "${songs.size} songs play next")
                }
            }
            6 -> if (!c.network.online.value) notice("Offline: playlists with this song need YouTube Music")
            else showOpened("Playlists with \u201c${shown.title}\u201d", QueueSource(QueueKind.OTHER, shown.title)) {
                withContext(Dispatchers.IO) { c.ytm.relatedPlaylists(shown) }
            }
            7 -> scope.launch { addTo(arg, listOf(song)) }
            8 -> scope.launch { createWith(arg.trim(), listOf(song)) }
        }
    }

    /**
     * SONG_ACTIONS: one action for several songs of a list (by position and key) or of the queue (by queue index and
     * uid), picked together on the PC: play next, add to the queue, add to a playlist or a new one, remove from the
     * queue, or sync their lyrics.
     */
    fun songActions(p: ByteBuffer) {
        val listId = p.str() ?: return
        if (!p.hasRemaining()) return
        val action = p.get().toInt() and 0xFF
        val arg = p.str().orEmpty()
        if (p.remaining() < 4) return
        val n = p.int
        if (n < 0 || n > 100_000) return
        val picked = ArrayList<Pair<Int, String>>(n)
        repeat(n) {
            if (p.remaining() < 6) return
            val pos = p.int
            picked += pos to (p.str() ?: return)
        }
        AudioDiagnostics.log("bridge", "the PC's song menu: $action on ${picked.size} songs of $listId")
        if (action == BridgeProtocol.ACTION_REMOVE_FROM_QUEUE) {
            if (listId != QUEUE) return
            val q = c.player.queue.value
            val playing = c.player.currentIndex.value
            // From the last up, so each removal leaves the others' indexes as they were; never the song playing.
            val indexes = picked.mapNotNull { (index, uid) -> (q.firstOrNull { it.index == index && it.uid == uid } ?: q.firstOrNull { it.uid == uid })?.index }
                .filter { it != playing }.distinct().sortedDescending()
            for (i in indexes) c.player.removeAt(i)
            notice(if (indexes.size == 1) "Removed 1 song from the queue" else "Removed ${indexes.size} songs from the queue")
            return
        }
        val songs = when (listId) {
            NOW -> listOfNotNull(c.player.currentSong.value)
            QUEUE -> picked.mapNotNull { (index, uid) -> queueSong(index, uid) }
            else -> {
                val rows = entries[listId]?.songs ?: return
                val byId = rows.filterIsInstance<SongItem>().associateBy { it.id }
                picked.mapNotNull { (pos, key) -> ((rows.getOrNull(pos)?.takeIf { it.id == key } as? SongItem) ?: byId[key])?.song }
            }
        }.distinctBy { it.id }
        if (songs.isEmpty()) return
        val count = if (songs.size == 1) "1 song" else "${songs.size} songs"
        when (action) {
            BridgeProtocol.ACTION_PLAY_NEXT -> { c.player.playNext(songs, null); notice("$count play${if (songs.size == 1) "s" else ""} next") }
            BridgeProtocol.ACTION_ADD_TO_QUEUE -> { c.player.addToQueue(songs, null); notice("Added $count to the queue") }
            BridgeProtocol.ACTION_ADD_TO_PLAYLIST -> scope.launch { addTo(arg, songs) }
            BridgeProtocol.ACTION_NEW_PLAYLIST -> scope.launch { createWith(arg.trim(), songs) }
            BridgeProtocol.ACTION_SYNC_LYRICS -> { syncJob?.cancel(); syncJob = scope.launch { syncLyrics(songs, onlyUnsynced = arg == SYNC_UNSYNCED) } }
        }
    }

    private var syncJob: Job? = null

    /** The PC's Cancel: a batch still looking at its songs' lyrics stops before queuing anything. */
    fun cancelSync() {
        syncJob?.cancel()
        syncJob = null
        c.enhance.note.value = null
    }

    /**
     * Word timings for [songs], as the phone's own batch does, after a look at each song's lyrics: a song without any
     * is left out, and with [onlyUnsynced] so is one whose lyrics are already timed word by word. Vocals are separated
     * first where timing against them is the setting and nothing's separated yet. What was queued and left out is
     * told on the PC.
     */
    private suspend fun syncLyrics(songs: List<Song>, onlyUnsynced: Boolean) {
        val enhance = c.enhance
        if (!enhance.alignerReady()) { notice("Syncing lyrics needs the PC's lyrics engine (over USB) or the phone's models"); return }
        notice(if (songs.size == 1) "Looking at the song's lyrics…" else "Looking at the lyrics of ${songs.size} songs…")
        val gate = kotlinx.coroutines.sync.Semaphore(4)
        val looked = java.util.concurrent.atomic.AtomicInteger()
        // The PC's window shows where it is (ENHANCE_STATUS's note).
        fun note() { enhance.note.value = "Looking at lyrics: ${looked.get()} of ${songs.size}" }
        note()
        val found = try {
            coroutineScope {
                songs.map { song ->
                    async {
                        gate.withPermit {
                            (song to withContext(Dispatchers.IO) { withTimeoutOrNull(SOURCE_WAIT_MS) { runCatching { c.lyrics.sourceLyrics(song) }.getOrNull() } })
                                .also { looked.incrementAndGet(); note() }
                        }
                    }
                }.awaitAll()
            }
        } finally {
            enhance.note.value = null
        }
        val none = found.count { (_, l) -> l == null || l.lines.none { !it.isGap && it.text.isNotBlank() } }
        val worded = found.count { (_, l) -> l != null && l.lines.any { !it.isGap && it.text.isNotBlank() } && l.wordSynced }
        val picked = found.filter { (_, l) -> l != null && l.lines.any { !it.isGap && it.text.isNotBlank() } && !(onlyUnsynced && l.wordSynced) }.map { it.first }
        if (picked.isNotEmpty()) {
            val withVocals = c.settings.current.enhanceAlignWithVocals && enhance.separatorReady()
            val (separate, ready) = picked.partition { withVocals && !enhance.store.hasVocals(it.id) }
            if (separate.isNotEmpty()) enhance.enqueue(separate, linkedSetOf(com.prism.music.data.enhance.EnhanceKind.VOCALS, com.prism.music.data.enhance.EnhanceKind.LYRICS))
            if (ready.isNotEmpty()) enhance.enqueue(ready, setOf(com.prism.music.data.enhance.EnhanceKind.LYRICS))
        }
        val left = buildList {
            if (none > 0) add("$none without lyrics")
            if (onlyUnsynced && worded > 0) add("$worded already word by word")
        }
        val head = when (picked.size) {
            0 -> "Nothing to sync"
            1 -> "Syncing 1 song's lyrics"
            else -> "Syncing ${picked.size} songs' lyrics"
        }
        notice(if (left.isEmpty()) head else "$head (${left.joinToString(", ")} left out)")
    }

    /** Add to playlist's choices, as its sheet lists them: your Prism playlists, then YouTube Music's when signed in. */
    private fun addTargets(): List<BrowseItem> {
        val mine: List<BrowseItem> = c.prismLibrary.lists.value.filter { it.smart == null }.map { it.item() }
        val yours: List<BrowseItem> = if (!c.settings.current.isLoggedIn) emptyList()
        else c.library.playlists.value.filterIsInstance<PlaylistItem>().filter { !it.id.startsWith("LM") && !it.isMix }
        return (mine + yours).distinctBy { it.id }
    }

    private suspend fun addTo(id: String, songs: List<Song>) {
        if (id.isBlank()) return
        val name = addTargets().firstOrNull { it.id == id }?.title ?: c.prismLibrary.list(id)?.title ?: "the playlist"
        if (PrismLibrary.isPrismList(id)) {
            val added = c.prismLibrary.add(id, songs)
            notice(if (added > 0) "Added to $name" else "Already in $name")
            return
        }
        // As the phone's sheet: ask YouTube what's in it first, and add only what isn't.
        val ids = songs.map { it.id }
        val slots = runCatching { c.ytm.playlistSlots(id) }.getOrNull()
        val missing = if (slots == null) ids else ids.filterNot { it in slots.keys }
        if (missing.isEmpty()) { notice("Already in $name"); return }
        val result = runCatching { c.ytm.addSongsToPlaylist(id, missing) }.getOrNull()
        if (result == null) { notice("Couldn't add to $name"); return }
        if (result.added + result.alreadyThere > 0) com.prism.music.data.PlaylistMembership.noteAdded(id, ids)
        if (result.added > 0) c.library.playlistChanged(id)
        notice(if (result.added > 0) "Added to $name" else "Already in $name")
    }

    private suspend fun createWith(name: String, songs: List<Song>) {
        if (name.isBlank()) return
        // Signed out, or a song from the phone's files: a Prism playlist, as the sheet makes.
        if (!c.settings.current.isLoggedIn || songs.any { it.isLocal }) {
            c.prismLibrary.create(name, songs)
            notice("Created $name")
            return
        }
        val id = runCatching { c.ytm.createPlaylist(name, songs.map { it.id }) }.getOrNull()
        if (id == null) { notice("Couldn't create $name"); return }
        c.library.created(id.removePrefix("VL"), name, songs.size)
        notice("Created $name")
    }

    // ------------------------------------------------------------------ the cover

    private var coverSent: String? = null
    private var coverJob: Job? = null
    /** Streams that started playing on the PC, counted: a song's cover waits for its stream (its start buffer). */
    private val streamStarts = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun streamStarted() { streamStarts.value++ }

    /** A new connection: it has no cover yet. */
    fun connected() {
        coverSent = null
        coverSongChanged()
    }

    /**
     * The song changed: its cover goes to the PC once the PC plays it (after its start buffer, so the cover doesn't
     * slow the start), or at once when nothing is playing; one per song.
     */
    fun coverSongChanged() {
        val song = c.player.currentSong.value ?: return
        if (coverSent == song.id || !link.ready.value) return
        coverJob?.cancel()
        coverJob = scope.launch {
            if (c.player.isPlaying.value) {
                val before = streamStarts.value
                withTimeoutOrNull(COVER_WAIT_MS) { streamStarts.first { it != before } }
            }
            val jpeg = coverJpeg(song)
            ensureActive()
            if (c.player.currentSong.value?.id != song.id) return@launch
            coverSent = song.id
            val m = MessageWriter(64 + (jpeg?.size ?: 0)).begin(BridgeProtocol.COVER).str(song.id)
            if (jpeg != null) m.bytes(jpeg, 0, jpeg.size)
            link.sendQueueItems(listOf(m.finish().toArray()))
        }
    }

    /** The song's cover as the player shows it (a picked one, the file's own...), square, small, as a JPEG. */
    private suspend fun coverJpeg(song: Song): ByteArray? = withContext(Dispatchers.IO) {
        val url = runCatching { c.covers.art(song) }.getOrNull() ?: return@withContext null
        runCatching {
            val req = coil3.request.ImageRequest.Builder(c.app).data(com.prism.music.data.model.hiRes(url, 544)).size(COVER_PX * 2).allowHardware(false).build()
            val bmp = (coil3.SingletonImageLoader.get(c.app).execute(req) as? coil3.request.SuccessResult)?.image?.toBitmap() ?: return@runCatching null
            val side = minOf(bmp.width, bmp.height)
            val square = android.graphics.Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
            val small = if (side > COVER_PX) android.graphics.Bitmap.createScaledBitmap(square, COVER_PX, COVER_PX, true) else square
            java.io.ByteArrayOutputStream().also { small.compress(android.graphics.Bitmap.CompressFormat.JPEG, COVER_QUALITY, it) }.toByteArray()
        }.getOrNull()
    }

    // ------------------------------------------------------------------ lyrics' source

    private var sourcesJob: Job? = null

    /** LYRICS_SOURCES_REQUEST: each source's lyrics for the song, as Prismatica's source sheet looks them up. */
    fun lyricsSourcesRequest(p: ByteBuffer) {
        val id = p.str().orEmpty()
        val song = c.player.currentSong.value?.takeIf { id.isEmpty() || it.id == id } ?: return
        sourcesJob?.cancel()
        sourcesJob = scope.launch {
            val sources = c.settings.current.lyricsSources
            val found = IntArray(sources.size) { 1 }
            val censored = BooleanArray(sources.size)
            fun send() {
                val shown = lyricsCache?.takeIf { it.first == song.id }?.second?.source?.name.orEmpty()
                val m = MessageWriter(128 + sources.size * 32).begin(BridgeProtocol.LYRICS_SOURCES).str(song.id).str(shown).u16(sources.size)
                sources.forEachIndexed { i, s -> m.str(s.name).str(s.label).u8(found[i]).u8(if (censored[i]) 1 else 0) }
                link.sendQueueItems(listOf(m.finish().toArray()))
            }
            send()
            coroutineScope {
                sources.forEachIndexed { i, src ->
                    launch {
                        val l = withContext(Dispatchers.IO) { withTimeoutOrNull(SOURCE_WAIT_MS) { runCatching { c.lyrics.fetch(song, src) }.getOrNull() } }
                        ensureActive()
                        found[i] = when { l == null || l.lines.isEmpty() -> 2; l.wordSynced -> 5; l.synced -> 4; else -> 3 }
                        censored[i] = l?.censored == true
                        send()
                    }
                }
            }
        }
    }

    /** LYRICS_SOURCE: the song's lyrics from this source from now on (as a choice in Prismatica), sent again. */
    fun lyricsSource(p: ByteBuffer) {
        val id = p.str() ?: return
        val name = p.str() ?: return
        val src = com.prism.music.data.prefs.LyricsSource.entries.firstOrNull { it.name == name } ?: return
        val song = c.player.currentSong.value?.takeIf { it.id == id } ?: return
        AudioDiagnostics.log("bridge", "the PC picks ${src.name} lyrics for ${song.id}")
        c.lyrics.choose(song, src)
        lyricsCache = null
        lyricsFor = null
        extrasKey = null
        songChanged()
    }

    // ------------------------------------------------------------------ lyrics

    private var lyricsWanted = false
    private var lyricsFor: String? = null
    private var lyricsCache: Pair<String, com.prism.music.data.lyrics.Lyrics?>? = null
    private var lyricsJob: Job? = null

    /** LYRICS_REQUEST: lyrics while the PC shows them ("-": not any more). */
    fun lyricsRequest(p: ByteBuffer) {
        val id = p.str().orEmpty()
        lyricsWanted = id != "-"
        if (lyricsWanted) { lyricsFor = null; songChanged() }
    }

    /** The song playing changed (or the lyric shift did): its lyrics go to the PC while it shows them. */
    fun songChanged() {
        if (!lyricsWanted) return
        val song = c.player.currentSong.value ?: return
        if (lyricsFor == song.id && lyricsJob?.isActive == true) return
        lyricsFor = song.id
        lyricsJob?.cancel()
        lyricsJob = scope.launch {
            val cached = lyricsCache?.takeIf { it.first == song.id }
            val lyrics = cached?.second ?: if (song.isEpisode || song.isLive) null else withContext(Dispatchers.IO) {
                withTimeoutOrNull(20_000) { runCatching { c.lyrics.auto(song) }.getOrNull() }
            }?.let(::cleaned)
            // Cancelled meanwhile (the next song): runCatching took the cancellation for a failure, and this song's "no
            // lyrics" would have been kept and sent.
            ensureActive()
            if (lyrics != null || cached == null) lyricsCache = song.id to lyrics
            link.sendQueueItems(listOf(encodeLyrics(song.id, lyrics, c.player.lyricShift.value)))
            sendExtras(song, lyrics, force = true)
        }
    }

    /** The lines as the phone draws them: a source's parenthesized readings become furigana (as LyricsState.lines). */
    private fun cleaned(l: Lyrics): Lyrics = l.copy(lines = l.lines.map { line -> SourceFurigana.of(line.text)?.cleanLine(line) ?: line })

    private var extrasJob: Job? = null
    private var extrasKey: List<Any?>? = null

    /** A setting for romanization or furigana changed: the lyrics on the PC get them again, as the phone now shows them. */
    private fun extrasChanged() {
        if (!lyricsWanted) return
        val song = c.player.currentSong.value ?: return
        val cached = lyricsCache?.takeIf { it.first == song.id } ?: return
        sendExtras(song, cached.second)
    }

    /**
     * The romanized lines and the furigana the phone shows with [lyrics] (its settings, its pick for this song), worked
     * out by the phone's own romanizer and sent after the lyrics as LYRICS_EXTRA; again when what they depend on changes.
     */
    private fun sendExtras(song: Song, lyrics: Lyrics?, force: Boolean = false) {
        val s = c.settings.current
        val override = c.romanizer.overrides.value[song.id]
        val mode = when (override) {
            false -> RomanizeMode.OFF
            true -> if (s.romanize == RomanizeMode.OFF) RomanizeMode.UNDER else s.romanize
            null -> s.romanize
        }
        // Scripts of the phone's own language are left as they are, unless asked for (all songs, or this one).
        val skip = if (s.romanizeAll || override == true) emptySet() else Script.native(java.util.Locale.getDefault().language)
        val models = c.models.states.value
        val jaReady = models[ModelStore.Model.JAPANESE] == ModelStore.State.Ready || models[ModelStore.Model.SUDACHI] == ModelStore.State.Ready
        val furiganaOn = s.lyricsFurigana
        val key = listOf(song.id, lyrics, mode, skip, jaReady, furiganaOn, s.lyricsFuriganaParts, s.lyricsExtraPlace, c.romanizer.furiganaReady,
            s.lyrics.translate, s.lyrics.translateTo)
        if (!force && key == extrasKey) return
        extrasKey = key
        extrasJob?.cancel()
        val lines = lyrics?.lines.orEmpty()
        val above = s.lyricsExtraPlace == com.prism.music.data.prefs.LyricsExtraPlace.ABOVE
        extrasJob = scope.launch {
            val roman = if (mode == RomanizeMode.OFF || lines.isEmpty() || lines.none { (Script.foreignIn(it.text) - skip).isNotEmpty() }) null
            else runCatching { c.romanizer.romanize(song.id, lines, skip, network = c.network.online.value, title = song.title) }
                .getOrNull()?.takeIf { r -> r.any { it != null } }
            // Furigana: a Japanese song (kana in its title or words) with kanji or numbers, and a dictionary on the phone.
            val japanese = Script.KANA in Script.foreignIn(song.title) || lines.any { Script.KANA in Script.foreignIn(it.text) }
            val readable = lines.any { l -> l.text.any { ch -> ch.isDigit() || Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN } }
            val ruby = if (!furiganaOn || !japanese || !readable || !c.romanizer.furiganaReady) null
            else runCatching { c.romanizer.furigana(lines) }.getOrNull()
            // Cancelled meanwhile (another song's came after): runCatching swallowed the cancellation, and these, sent
            // late, replaced the new song's on the PC (no romaji or furigana until the lyrics were asked for again).
            ensureActive()
            val shownMode = if (roman == null) RomanizeMode.OFF else mode
            link.sendQueueItems(listOf(encodeExtras(song.id, lines, shownMode, above, roman, ruby)))
            // Translations (the phone's setting): from the network, so after the rest, then all of it again.
            if (!s.lyrics.translate || lines.isEmpty() || !c.network.online.value) return@launch
            val to = s.lyrics.translateTo.ifBlank { com.prism.music.ui.player.defaultTranslateTarget() }
            val asked = lines.map { l -> if (l.isGap || (l.text.startsWith("[") && l.text.endsWith("]"))) "" else l.text }
            val t = runCatching { c.translator.translate(asked, to) }.getOrNull()
            ensureActive()
            // As the player shows them: none for a song already in that language, nor a line the same as its own.
            val shownTr = t?.takeUnless { it.sameLanguage }?.translations?.mapIndexed { i, x ->
                x?.takeUnless { it.isBlank() || it.equals(lines.getOrNull(i)?.text?.trim(), true) }
            }
            if (shownTr == null || shownTr.none { it != null }) return@launch
            link.sendQueueItems(listOf(encodeExtras(song.id, lines, shownMode, above, roman, ruby, shownTr)))
        }
    }

    fun shiftChanged() {
        if (!lyricsWanted) return
        val song = c.player.currentSong.value ?: return
        val cached = lyricsCache?.takeIf { it.first == song.id } ?: return
        link.sendQueueItems(listOf(encodeLyrics(song.id, cached.second, c.player.lyricShift.value)))
    }

    companion object {
        const val SONGS = "songs"
        const val DOWNLOADS = "downloads"
        const val LOCAL = "local"
        const val SEARCH = "search"
        const val OPENED = "open"
        const val ADD_TARGETS = "add:targets"
        /** SONG_ACTION's list ids for the song playing and a queued song. */
        const val NOW = "now"
        const val QUEUE = "queue"
        /** SONG_ACTIONS' sync lyrics: only songs whose lyrics aren't timed word by word (else every song with lyrics). */
        const val SYNC_UNSYNCED = "unsynced"
        /** The cover's side, its JPEG quality, and how long it waits for the PC to start playing the song. */
        private const val COVER_PX = 256
        private const val COVER_QUALITY = 82
        private const val COVER_WAIT_MS = 8_000L
        private const val SOURCE_WAIT_MS = 20_000L
        const val LIB_PLAYLISTS = "lib:playlists"
        const val LIB_SONGS = "lib:songs"
        const val LIB_ALBUMS = "lib:albums"
        const val LIB_ARTISTS = "lib:artists"
        const val LIB_HISTORY = "lib:history"
        const val HOME_MADE_FOR_YOU = "home:made_for_you"
        const val HOME_QUICK_PICKS = "home:quick_picks"
        /** A Made for you mix among a list's pages: a playlist row whose id is this and the mix's. */
        private const val MIX_PREFIX = "mix:"
        /** Home's shortcut tiles and genres among a list's pages: playlist rows that open these. */
        private const val NAV_LIKED = "nav:liked"
        private const val NAV_DOWNLOADS = "nav:downloads"
        private const val GENRE_PREFIX = "genre:"
        private const val HISTORY_LIMIT = 300
        private const val CATALOG_DEBOUNCE_MS = 1_000L
        private const val EXTRAS_DEBOUNCE_MS = 300L

        /**
         * LYRICS_EXTRA (docs/pc-bridge.md): how romanization shows (0 not, 1 beside the line, 2 instead of it), where (0 under,
         * 1 over), the romanized lines with their words' timings, and the furigana: readings over ranges of a line's text as
         * LYRICS sent it (UTF-16 units).
         */
        internal fun encodeExtras(
            songId: String, lines: List<LyricLine>, mode: RomanizeMode, above: Boolean, roman: List<LyricLine?>?, ruby: List<List<RubySpan>>?,
            translations: List<String?>? = null,
        ): ByteArray {
            val m = MessageWriter(256).begin(BridgeProtocol.LYRICS_EXTRA).str(songId)
                .u8(when (mode) { RomanizeMode.OFF -> 0; RomanizeMode.UNDER -> 1; RomanizeMode.INSTEAD -> 2 }).u8(if (above) 1 else 0)
            fun words(ws: List<LyricWord>) {
                m.u16(ws.size.coerceAtMost(0xFFFF))
                for (w in ws.take(0xFFFF)) m.u32(w.startMs.coerceAtLeast(0).toInt()).u32(w.endMs.coerceAtLeast(0).toInt()).str(w.text.take(200))
            }
            val r = if (mode == RomanizeMode.OFF) emptyList() else roman.orEmpty().withIndex().filter { it.value != null && it.index < 0xFFFF }
            m.u16(r.size)
            for ((i, l) in r) {
                m.u16(i).str(l!!.text.take(1000))
                words(l.words)
                words(l.background)
            }
            // Only readings over text the PC has (LYRICS sends at most 1000 units of a line).
            val f = ruby.orEmpty().withIndex().mapNotNull { (i, spans) ->
                val len = lines.getOrNull(i)?.text?.length?.coerceAtMost(1000) ?: return@mapNotNull null
                spans.filter { it.start in 0 until it.end && it.end <= len && it.reading.isNotEmpty() }.takeIf { it.isNotEmpty() && i < 0xFFFF }?.let { i to it }
            }
            m.u16(f.size)
            for ((i, spans) in f) {
                m.u16(i).u16(spans.size.coerceAtMost(0xFFFF))
                for (sp in spans.take(0xFFFF)) m.u16(sp.start).u16(sp.end).str(sp.reading.take(100))
            }
            // Translations, line by line (after the furigana, so a reader that doesn't know them stops before).
            val tl = translations.orEmpty().withIndex().filter { it.value != null && it.index < 0xFFFF }
            m.u16(tl.size)
            for ((i, text) in tl) m.u16(i).str(text!!.take(1000))
            return m.finish().toArray()
        }
        /** A list loaded this recently answers from memory (search results always do). */
        private const val FRESH_MS = 30_000L
        /** Played from the PC, a list queues at most this many songs (as the app queues a playlist). */
        private const val PLAY_LIMIT = 1000

        /** LYRICS (docs/pc-bridge.md): [lyrics] null is "none". */
        internal fun encodeLyrics(songId: String, lyrics: com.prism.music.data.lyrics.Lyrics?, offsetMs: Long): ByteArray {
            val lines = lyrics?.lines.orEmpty()
            val kind = when {
                lyrics == null || lines.isEmpty() -> 0
                !lyrics.synced -> 1
                lines.any { it.words.isNotEmpty() } -> 3
                else -> 2
            }
            val m = MessageWriter(256 + lines.size * 200).begin(BridgeProtocol.LYRICS).str(songId).u8(kind)
                .str(lyrics?.source?.label.orEmpty()).u32(offsetMs.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
                .u16(if (kind == 0) 0 else lines.size.coerceAtMost(0xFFFF))
            if (kind != 0) for (l in lines.take(0xFFFF)) {
                val flags = (if (l.isGap) 1 else 0) or (if (l.alignEnd) 2 else 0)
                m.u32(l.timeMs.coerceAtLeast(0).toInt()).u32(l.endMs.coerceAtLeast(0).toInt()).str(l.text.take(1000)).u8(flags)
                m.u16(l.words.size.coerceAtMost(0xFFFF))
                for (w in l.words) m.u32(w.startMs.coerceAtLeast(0).toInt()).u32(w.endMs.coerceAtLeast(0).toInt()).str(w.text.take(200))
                m.u16(l.background.size.coerceAtMost(0xFFFF))
                for (w in l.background) m.u32(w.startMs.coerceAtLeast(0).toInt()).u32(w.endMs.coerceAtLeast(0).toInt()).str(w.text.take(200))
            }
            // The words timed in parts (a syllable or character each, as Japanese and Chinese lyrics are filled): after
            // the lines, so a reader that doesn't know them stops before.
            val timed = ArrayList<Triple<Int, Int, Pair<Boolean, List<com.prism.music.data.lyrics.LyricPart>>>>()
            if (kind == 3) lines.take(0xFFFF).forEachIndexed { li, l ->
                l.words.forEachIndexed { wi, w -> if (w.text.length <= 200) w.timedParts.takeIf { it.isNotEmpty() }?.let { timed += Triple(li, wi, false to it) } }
                l.background.forEachIndexed { wi, w -> if (w.text.length <= 200) w.timedParts.takeIf { it.isNotEmpty() }?.let { timed += Triple(li, wi, true to it) } }
            }
            m.u16(timed.size.coerceAtMost(0xFFFF))
            for ((li, wi, bp) in timed.take(0xFFFF)) {
                m.u16(li).u16(wi).u8(if (bp.first) 1 else 0).u16(bp.second.size)
                for (part in bp.second) m.u32(part.startMs.coerceAtLeast(0).toInt()).u32(part.endMs.coerceAtLeast(0).toInt()).u16(part.length)
            }
            return m.finish().toArray()
        }

        private fun ByteBuffer.str(): String? {
            if (remaining() < 2) return null
            val n = short.toInt() and 0xFFFF
            if (remaining() < n) return null
            return String(ByteArray(n).also { get(it) }, Charsets.UTF_8)
        }
    }
}
