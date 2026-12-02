package com.prism.music.bridge

import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.data.ExplicitFilter
import com.prism.music.data.PrismLibrary
import com.prism.music.data.SongMetadata
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.download.PlaylistDownloads
import com.prism.music.playback.AudioDiagnostics
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.tr
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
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
    /** One list on the PC: its kind (BridgeProtocol LIST_*), title, what it plays as, and its songs once loaded. */
    private class Entry(val id: String, val kind: Int, val title: String, val countHint: Int, val source: () -> QueueSource, val load: suspend () -> List<Song>) {
        var songs: List<Song>? = null
        var version = 0L
        var loadedAt = 0L
        var loading: Job? = null
    }

    private val entries = LinkedHashMap<String, Entry>()
    private var catalogVersion = 0L
    private var search: Entry? = null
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
        )
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        searchJob?.cancel()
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
            { QueueSource(QueueKind.LIBRARY, tr(R.string.liked_songs)) }) { c.library.likedShown.value })
        val downloads = runCatching { c.downloads.completedSongs() }.getOrDefault(emptyList())
        keep(Entry(DOWNLOADS, BridgeProtocol.LIST_DOWNLOADS, tr(R.string.downloads), downloads.size,
            { QueueSource(QueueKind.PLAYLIST, tr(R.string.downloads), originId = "downloads") }) { c.downloads.completedSongs() })
        if (c.localMusic.hasPermission()) keep(Entry(LOCAL, BridgeProtocol.LIST_LOCAL, tr(R.string.local_files), c.localMusic.tracks.value.size,
            { QueueSource(QueueKind.LIBRARY, tr(R.string.local_files)) }) {
            c.localMusic.ensureScanned()
            c.localMusic.tracks.value.sortedBy { SongMetadata.shownOf(it.song).title.lowercase() }.map { it.song }
        })
        // The playlists, as Library → Playlists lists them: the app's own, then saved ones (signed out), then the account's.
        val loggedIn = c.library.playlists.value.isNotEmpty()
        val items = c.prismLibrary.lists.value.map { it.item() to it.songs.size } +
            (if (loggedIn) emptyList() else c.prismLibrary.playlists.value.map { it.item() to -1 }) +
            c.library.playlists.value.filterIsInstance<PlaylistItem>().filter { PlaylistDownloads.canKeep(it.id) }.map { it to -1 }
        for ((item, count) in items.distinctBy { it.first.id }) {
            keep(Entry("pl:" + item.id, BridgeProtocol.LIST_PLAYLIST, item.title, count,
                { QueueSource(QueueKind.PLAYLIST, item.title, originId = item.id.removePrefix("VL"), page = PlaylistItem(item.id, item.title, item.subtitle, item.thumbnail)) },
            ) { playlistSongs(item.id) })
        }
        search?.let { next[it.id] = it }
        val changed = next.keys.toList() != entries.keys.toList() || next.values.any { it.countHint != (entries[it.id]?.countHint ?: -2) || it.title != entries[it.id]?.title }
        // Lists whose songs changed under them (a song liked, a download done): their next request gets the new songs.
        for (e in next.values) if (e.songs != null && e.id != SEARCH && e.countHint >= 0 && e.countHint != e.songs!!.size) e.loadedAt = 0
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
        link.setLists(m.finish().toArray())
    }

    /** LIST_REQUEST: the list's length and version, then the songs asked for. */
    fun request(p: ByteBuffer) {
        val id = p.str() ?: return
        if (p.remaining() < 10) return
        p.int // the PC's version: whatever it has, the phone's current one answers
        val first = p.int
        val count = (p.short.toInt() and 0xFFFF).coerceAtMost(BridgeProtocol.QUEUE_REQUEST_MAX)
        val e = entries[id] ?: return
        val songs = e.songs
        if (songs != null && (e.id == SEARCH || System.currentTimeMillis() - e.loadedAt < FRESH_MS)) { answer(e, songs, first, count); return }
        if (e.loading?.isActive == true) return
        e.loading = scope.launch {
            val loaded = runCatching { e.load() }.getOrElse { emptyList() }
            if (e.songs?.map { it.id } != loaded.map { it.id }) e.version = (e.version + 1) and 0xFFFF_FFFFL
            e.songs = loaded
            e.loadedAt = System.currentTimeMillis()
            answer(e, loaded, first, count)
        }
    }

    private fun answer(e: Entry, songs: List<Song>, first: Int, count: Int) {
        val out = ArrayList<ByteArray>()
        out += MessageWriter(64).begin(BridgeProtocol.LIST_INFO).str(e.id).u32(e.version.toInt()).u32(songs.size).finish().toArray()
        var at = first.coerceAtLeast(0)
        val end = minOf(songs.size, first + count)
        val downloaded = runCatching { c.downloadState.value }.getOrDefault(emptyMap())
        while (at < end) {
            val n = minOf(BridgeProtocol.QUEUE_ITEMS_MAX, end - at)
            val m = MessageWriter(n * 140).begin(BridgeProtocol.LIST_ITEMS).str(e.id).u32(e.version.toInt()).u32(at).u16(n)
            for (i in at until at + n) {
                val s = songs[i]
                val flags = (if (s.explicit) 1 else 0) or (if (downloaded[s.id]?.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED) 2 else 0)
                m.str(s.id).str(s.title.take(200)).str(s.artistText.take(200)).u32((s.durationSec.coerceAtLeast(0) * 1000L).toInt()).u8(flags)
            }
            out += m.finish().toArray()
            at += n
        }
        link.sendQueueItems(out)
    }

    /** SEARCH: songs for the query into the list `search`, as the app's search finds them. */
    fun search(p: ByteBuffer) {
        if (p.remaining() < 4) return
        p.int
        val query = p.str()?.trim().orEmpty()
        searchJob?.cancel()
        if (query.isEmpty()) {
            search = null
            entries.remove(SEARCH)
            publishCatalog()
            return
        }
        searchJob = scope.launch {
            val songs = withContext(Dispatchers.Default) {
                withTimeoutOrNull(20_000) {
                    runCatching {
                        val items = c.ytm.search(query, SearchFilter.SONGS).items
                        ExplicitFilter.items(c.settings.current.behavior.explicitContent, items).filterIsInstance<SongItem>().map { it.song }
                    }.getOrNull()
                }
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
        val songs = e.songs ?: return
        val at = pos.takeIf { songs.getOrNull(it)?.id == key } ?: songs.indexOfFirst { it.id == key }
        if (at < 0) return
        val pc = c.player
        AudioDiagnostics.log("bridge", "the PC plays ${songs[at].id} from ${e.id} ($how)")
        when (how) {
            1 -> pc.playNext(songs[at])
            2 -> pc.addToQueue(songs[at])
            else -> pc.playQueue(songs.take(PLAY_LIMIT), at.coerceAtMost(PLAY_LIMIT - 1), e.source())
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
            }
            if (lyrics != null || cached == null) lyricsCache = song.id to lyrics
            link.sendQueueItems(listOf(encodeLyrics(song.id, lyrics, c.player.lyricShift.value)))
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
        private const val CATALOG_DEBOUNCE_MS = 1_000L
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
