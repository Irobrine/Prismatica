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
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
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
                merge(lib.likedShown, c.downloadState, c.localMusic.tracks, pl.lists, pl.playlists, lib.playlists)
                    .debounce(CATALOG_DEBOUNCE_MS)
                    .collect { rebuild() }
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

    private fun open(from: Entry, row: BrowseItem) {
        AudioDiagnostics.log("bridge", "the PC opens ${row.id} from ${from.id}")
        val (source, load) = when (row) {
            is AlbumItem -> QueueSource(QueueKind.ALBUM, row.title, originId = row.id, page = row) to suspend { c.ytm.album(row.id).songs }
            is ArtistItem -> QueueSource(QueueKind.OTHER, row.title, originId = row.id) to suspend {
                val shelves = c.ytm.artist(row.id).shelves
                (shelves.firstOrNull { s -> s.items.isNotEmpty() && s.items.all { it is SongItem } } ?: shelves.firstOrNull { s -> s.items.any { it is SongItem } })
                    ?.items?.filterIsInstance<SongItem>()?.map { it.song }.orEmpty()
            }
            is PodcastItem -> QueueSource(QueueKind.PLAYLIST, row.title, originId = row.playlistId, page = row) to suspend { c.ytm.podcast(row.id).episodes.map { it.song } }
            is PlaylistItem -> QueueSource(QueueKind.PLAYLIST, row.title, originId = row.id.removePrefix("VL"), page = row) to suspend { playlistSongs(row.id) }
            else -> return
        }
        val e = Entry(OPENED, BridgeProtocol.LIST_OPENED, row.title, -1, { source }) {
            withContext(Dispatchers.IO) { withTimeoutOrNull(30_000) { runCatching { load() }.getOrNull() } }.orEmpty().let(::rows)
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
        val key = listOf(song.id, lyrics, mode, skip, jaReady, furiganaOn, s.lyricsFuriganaParts, s.lyricsExtraPlace, c.romanizer.furiganaReady)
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
            link.sendQueueItems(listOf(encodeExtras(song.id, lines, if (roman == null) RomanizeMode.OFF else mode, above, roman, ruby)))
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
        private const val CATALOG_DEBOUNCE_MS = 1_000L
        private const val EXTRAS_DEBOUNCE_MS = 300L

        /**
         * LYRICS_EXTRA (docs/pc-bridge.md): how romanization shows (0 not, 1 beside the line, 2 instead of it), where (0 under,
         * 1 over), the romanized lines with their words' timings, and the furigana: readings over ranges of a line's text as
         * LYRICS sent it (UTF-16 units).
         */
        internal fun encodeExtras(songId: String, lines: List<LyricLine>, mode: RomanizeMode, above: Boolean, roman: List<LyricLine?>?, ruby: List<List<RubySpan>>?): ByteArray {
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
