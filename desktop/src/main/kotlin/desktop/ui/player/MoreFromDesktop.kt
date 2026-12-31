package desktop.ui.player

import com.prism.music.data.MoreFrom
import com.prism.music.data.SongVersions
import com.prism.music.data.innertube.SearchRank
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** What one "More from this…" pick found: [songs] shuffled (up to the number asked for); [offline]: no online answer. */
data class MoreFromPick(val songs: List<Song>, val offline: Boolean)

/** How long a tap gives YouTube before the computer's own songs are all there is (the phone's ONLINE_BUDGET_MS). */
internal const val ONLINE_BUDGET_MS = 2_000L

/** The phone's MoreFromPools: a short-lived pool per artist/album and a backoff when YouTube can't answer. */
class MoreFromPools(
    private val ttlMs: Long = 15_000L,
    private val downMs: Long = 60_000L,
) {
    private class Pool(val songs: List<Song>, val at: Long)
    private val pools = ConcurrentHashMap<String, Pool>()
    @Volatile private var downUntil = 0L

    fun key(song: Song, from: MoreFrom): String = when (from) {
        MoreFrom.ARTIST -> "artist:" + (song.artists.firstOrNull()?.let { it.id ?: SearchRank.norm(it.name) }
            ?: SearchRank.norm(song.primaryArtist))
        MoreFrom.ALBUM -> "album:" + (song.album?.id ?: SearchRank.norm(song.album?.title.orEmpty()))
    }

    fun get(key: String, now: Long): List<Song>? = pools[key]?.takeIf { now - it.at < ttlMs }?.songs

    fun put(key: String, songs: List<Song>, now: Long) {
        if (pools.size > 32) pools.clear()
        pools[key] = Pool(songs, now)
    }

    fun down(now: Long) { downUntil = now + downMs }
    fun up() { downUntil = 0 }
    fun isDown(now: Long): Boolean = now < downUntil
}

/** The phone's MoreFrom rules: who shares an artist or an album, and how online and on-device picks are mixed. */
object MoreFromRules {
    fun sharesArtist(candidate: Song, song: Song): Boolean {
        if (song.artists.isEmpty() || candidate.artists.isEmpty()) return false
        val ids = song.artists.mapNotNull { it.id }.toSet()
        val names = song.artists.map { SearchRank.norm(it.name) }.filter { it.isNotBlank() }.toSet()
        return candidate.artists.any { ref -> (ref.id != null && ref.id in ids) || SearchRank.norm(ref.name) in names }
    }

    fun sharesAlbum(candidate: Song, song: Song): Boolean {
        val mine = song.album ?: return false
        val theirs = candidate.album ?: return false
        if (mine.id != null && theirs.id != null) return mine.id == theirs.id
        val mineTitle = SearchRank.norm(mine.title)
        if (mineTitle.isBlank() || SearchRank.norm(theirs.title) != mineTitle) return false
        return sharesArtist(candidate, song)
    }

    fun sameRecording(a: Song, b: Song): Boolean =
        a.title.isNotBlank() && a.artists.isNotEmpty() && SongVersions.bare(a.title) == SongVersions.bare(b.title) &&
            sharesArtist(a, b)

    /** The songs already on the computer for [from] (Downloads and Local files), never the song itself. */
    fun deviceSongs(song: Song, from: MoreFrom, device: List<Song>): List<Song> {
        val all = device.asSequence().filter { it.id != song.id && !it.isEpisode && !it.isLive }
        return when (from) {
            MoreFrom.ARTIST -> all.filter { sharesArtist(it, song) }
            MoreFrom.ALBUM -> all.filter { sharesAlbum(it, song) }
        }.distinctBy { it.id }.toList()
    }

    fun shuffled(pool: List<Song>, count: Int, exclude: Set<String> = emptySet()): List<Song> {
        if (count <= 0) return emptyList()
        return pool.asSequence().filter { it.id !in exclude }.distinctBy { it.id }.toList().shuffled().take(count).toList()
    }

    /**
     * Up to [want] shuffled songs, about a third from [device] even when [online] has plenty; [online] null: only the
     * computer's own. Nothing repeats, and a file here isn't added beside YouTube's copy of the same recording.
     */
    fun mix(online: List<Song>?, device: List<Song>, want: Int, exclude: Set<String>): List<Song> {
        if (want <= 0) return emptyList()
        val picked = mutableListOf<Song>()
        val deviceShare = if (online == null) want else want / 3
        picked += shuffled(device, deviceShare, exclude = exclude)
        val pool = online.orEmpty().filterNot { candidate -> picked.any { sameRecording(it, candidate) } }
        picked += shuffled(pool, want - picked.size, exclude = exclude + picked.map { it.id })
        if (picked.size < want) picked += shuffled(device, want - picked.size, exclude = exclude + picked.map { it.id })
        if (picked.size < want) picked += shuffled(pool, want - picked.size, exclude = exclude + picked.map { it.id })
        picked.shuffle()
        return picked
    }
}

/**
 * The desktop's "More from this…" service (the phone's AppContainer.moreFromSongs): online picks come from YouTube
 * Music when it answers within the budget, mixed with the computer's own library; offline (or unanswered) the
 * computer's songs are all there is. Never throws; all there are come back when fewer than asked.
 */
class DesktopMoreFrom(
    /** Online catalogue for [MoreFrom.ARTIST] or [MoreFrom.ALBUM]; empty when nothing online is known. */
    private val online: suspend (Song, MoreFrom) -> List<Song> = { _, _ -> emptyList() },
    /** The songs on this computer (downloads, local files, cached songs). */
    private val device: () -> List<Song> = { emptyList() },
    private val isOnline: () -> Boolean = { true },
    private val pools: MoreFromPools = MoreFromPools(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val budgetMs: Long = ONLINE_BUDGET_MS,
) {
    suspend fun songs(song: Song, from: MoreFrom, count: Int): MoreFromPick = withContext(Dispatchers.IO) {
        val want = MoreFrom.clamp(count)
        val current = setOfNotNull(song.id, runCatching { SongVersions.shared?.of(song.id) }.getOrNull())
        val onlineNow = isOnline()
        if (!onlineNow) pools.up()
        val key = pools.key(song, from)
        val now = clock()
        var pool = if (onlineNow) pools.get(key, now) else null
        if (pool == null && onlineNow && !pools.isDown(now)) {
            val found = try {
                withinOrNull(budgetMs) { online(song, from) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (found != null) {
                pools.put(key, found, clock())
                pool = found
            } else {
                pools.down(clock())
            }
        }
        val answered = pool != null
        val own = MoreFromRules.deviceSongs(song, from, device())
        val picked = MoreFromRules.mix(pool, own, want, exclude = current)
        MoreFromPick(picked, offline = !answered)
    }

    private suspend fun <T> withinOrNull(budgetMs: Long, block: suspend () -> T): T? = coroutineScope {
        val job = async { block() }
        val out = try {
            withTimeoutOrNull(budgetMs) { job.await() }
        } catch (e: Exception) {
            job.cancel()
            throw e
        }
        if (out == null) job.cancel()
        out
    }

    companion object {
        /** The phone's online lookups, against the shared YouTubeMusic client. */
        fun onlineFrom(ytm: YouTubeMusic): suspend (Song, MoreFrom) -> List<Song> = { song, from ->
            onlineMoreFrom(ytm, song, from)
        }

        private suspend fun onlineMoreFrom(ytm: YouTubeMusic, song: Song, from: MoreFrom): List<Song> {
            return when (from) {
                MoreFrom.ARTIST -> {
                    val ref = song.artists.firstOrNull()
                    if (ref == null) return emptyList()
                    val id = ref.id ?: ytm.artistIdByName(ref.name)
                    if (id == null) return emptyList()
                    val page = ytm.artist(id)
                    val pageSongs = page.shelves.flatMap { it.items }.filterIsInstance<SongItem>().map { it.song }
                    val catalogue = page.shelves.firstOrNull { s -> s.moreBrowseId?.startsWith("VL") == true && s.items.any { it is SongItem && !it.song.isVideo } }
                        ?.moreBrowseId?.let { vl ->
                            try {
                                ytm.playlist(vl).songs
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                emptyList()
                            }
                        }.orEmpty()
                    (catalogue + pageSongs).filter { !it.isVideo && !it.isEpisode && !it.isLive && MoreFromRules.sharesArtist(it, song) }
                }
                MoreFrom.ALBUM -> {
                    if (song.isLocal) return emptyList()
                    val id = song.album?.id?.takeIf { it.isNotBlank() } ?: return emptyList()
                    ytm.album(id).songs.filter { !it.isEpisode && !it.isLive }
                }
            }
        }

        /** The desktop service over [ytm] (null: no online source), the computer's songs and the network check. */
        fun create(
            ytm: YouTubeMusic?,
            device: () -> List<Song>,
            isOnline: () -> Boolean = { true },
        ) = DesktopMoreFrom(
            online = ytm?.let(::onlineFrom) ?: { _, _ -> emptyList() },
            device = device,
            isOnline = isOnline,
        )
    }
}
