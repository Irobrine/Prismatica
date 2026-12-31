package desktop.feed

import com.prism.music.data.model.Song
import com.prism.music.data.prefs.ExplicitContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The desktop feed's songs, from what Prism already makes on this computer: New to you (when it exists), the songs new
 * to the listener in the Daily Mixes / time-of-day mix, and YouTube Music's radios of a few of the listener's songs:
 * liked, played and from their own playlists, a share each (the phone's FeedSongs rules). Everything external is a
 * lambda, so tests fake every source, failure and timeout; nothing is asked of any service beyond the injected radios
 * and the injected Home/charts fallback.
 */
class DesktopFeedSongs(
    /** New to you mix's songs (Discover.NEW); nullable when not made or signed out. */
    private val newToYou: suspend () -> List<Song>? = { null },
    /** The songs of the listener's mixes (Daily Mixes / time-of-day), flattened. */
    private val mixes: () -> List<Song> = { emptyList() },
    /** The listener's liked songs (seed pool). */
    private val likedSeeds: suspend () -> List<Song> = { emptyList() },
    /** The listener's played songs (seed pool). */
    private val playedSeeds: suspend () -> List<Song> = { emptyList() },
    /** The listener's own playlists, each as its songs: one seed per playlist in turn. */
    private val playlists: suspend () -> List<List<Song>> = { emptyList() },
    /** YouTube Music's radio of a seed song (songs, best first). */
    private val radio: suspend (Song) -> List<Song> = { emptyList() },
    /** Fallback starting songs when the listener's own taste gave nothing: Home, charts (each a list, best first). */
    private val startingSongs: suspend () -> List<List<Song>> = { emptyList() },
    /** Everything the listener has heard, ever: returns a predicate matching ids and remastered names. */
    private val heard: suspend () -> (Song) -> Boolean = { { false } },
    /** Songs that must not be cards: disliked, liked, excluded, turned down. */
    private val refused: (Song) -> Boolean = { false },
    /** The explicit-content setting (SHOW / SKIP / HIDE). */
    private val explicit: () -> ExplicitContent = { ExplicitContent.SHOW },
    /** Whether a song can seed a radio: excludes files, episodes, live streams, uploads and out-of-taste songs. */
    private val seedUsable: (Song) -> Boolean = { true },
    private val radioTimeoutMs: Long = RADIO_WAIT_MS,
    /** At most this many songs kept from one seed's radio (the picker still applies the batch limit). */
    private val perSeedCap: Int = PER_SEED_CAP,
    private val seedsPerBatch: Int = SEEDS_A_BATCH,
    private val shuffle: (List<Song>) -> List<Song> = { it.shuffled() },
    private val shufflePlaylists: (List<List<Song>>) -> List<List<Song>> = { it.shuffled() },
    private val onLog: (String) -> Unit = { System.err.println("PrismFeed: $it") },
) {
    private val lock = Any()
    private val seedsUsed = HashSet<String>()
    private var mixesGiven = false

    /**
     * Up to [limit] more cards, none of [seen] (keys, [FeedPicks.key]). Empty when nothing more can be found. [first] is
     * handed one card as soon as any source has one (#878), before the slower ones answer; it isn't in what's returned.
     */
    suspend fun more(seen: Set<String>, limit: Int = BATCH, first: (Song) -> Unit = NoFirst): List<Song> = withContext(Dispatchers.IO) {
        val heardFn: (Song) -> Boolean = try {
            heard()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("heard songs failed: $e")
            val none: (Song) -> Boolean = { _: Song -> false }
            none
        }
        val explicitMode = runCatching { explicit() }.getOrDefault(ExplicitContent.SHOW)
        val rules = FeedPicks.Rules(
            heard = heardFn,
            refused = { s -> runCatching { refused(s) }.getOrDefault(false) },
            explicit = explicitMode,
        )

        val given = ArrayList<Song>(1)
        fun offer(from: List<List<Song>>) {
            if (first === NoFirst || from.isEmpty()) return
            val card = synchronized(given) {
                if (given.isEmpty()) FeedPicks.pick(from, rules, seen, 1).firstOrNull()?.also { given += it } else null
            }
            if (card != null) {
                try {
                    first(card)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("first card callback failed: $e")
                }
            }
        }

        val sources = ArrayList<List<Song>>()
        val takeMixes = synchronized(lock) {
            if (!mixesGiven) {
                mixesGiven = true
                true
            } else false
        }
        if (takeMixes) {
            attempt("New to you") { newToYou() }?.let { songs -> if (songs.isNotEmpty()) sources += shuffle(songs) }
            val mixSongs = attempt("mixes") { mixes() }.orEmpty()
            // A mix's known songs are left out by the rules; what's left are the new ones it found.
            if (mixSongs.isNotEmpty()) sources += shuffle(mixSongs)
            offer(sources)
        }

        val seeds = seeds()
        if (seeds.isNotEmpty()) {
            val radios = coroutineScope {
                seeds.map { seed ->
                    async {
                        val answer = withTimeoutOrNull(radioTimeoutMs) {
                            attempt("radio of ${seed.id}") { radio(seed) }
                        }.orEmpty()
                        val songs = answer.filter { it.id != seed.id }.take(perSeedCap)
                        offer(listOf(songs))
                        songs
                    }
                }.awaitAll()
            }
            // The radios first: they change from batch to batch, the mixes don't.
            sources.addAll(0, radios)
        }

        var picked = FeedPicks.pick(sources, rules, seen, limit - given.size, before = given)
        if (picked.isEmpty()) {
            // Nothing from the listener's own taste (a new listener, or signed out with nothing the radios gave): Home
            // and the charts, under the same rules, so the feed doesn't open empty or stop at the [first] card.
            val own = sources.size
            sources += attempt("Home and the charts") { startingSongs() }.orEmpty()
            picked = FeedPicks.pick(sources, rules, seen, limit - given.size, before = given)
            log("own taste gave nothing; ${picked.size} cards from Home and the charts (${sources.size - own} sources)")
        }
        picked.also {
            log("${it.size} cards from ${sources.size} sources (${seeds.size} radios; sizes ${sources.map { l -> l.size }})")
        }
    }

    /**
     * A few seeds not used yet (I401): liked songs, songs played and songs from the listener's own playlists take turns,
     * so neither one old like nor one huge playlist is the whole taste. One each artist.
     */
    private suspend fun seeds(): List<Song> {
        val liked = usableSongList(attempt("liked songs") { likedSeeds() }.orEmpty())
        val played = usableSongList(attempt("played songs") { playedSeeds() }.orEmpty()).take(HEARD_SEEDS)
        val lists = attempt("playlists' songs") { playlists() }.orEmpty()
        val playlistPool = usableSongList(playlistSongs(lists))
        val pools = listOf(shuffle(liked), shuffle(played), shuffle(playlistPool)).map { pool -> pool.distinctBy { it.id } }
        if (pools.all { it.isEmpty() }) {
            log("no seeds: nothing liked, played or in a playlist that has a radio")
            return emptyList()
        }
        val out = ArrayList<Song>()
        synchronized(lock) {
            // A listener with only a few songs uses them all up in one batch: when every seed has had its turn, they
            // start over, so "try again" asks their radios again instead of nothing.
            if (pools.all { pool -> pool.all { it.id in seedsUsed } }) seedsUsed.clear()
            val queues = pools.map { pool -> pool.filter { it.id !in seedsUsed }.iterator() }
            val artists = HashSet<String>()
            var any = true
            while (any && out.size < seedsPerBatch) {
                any = false
                for (queue in queues) {
                    if (out.size >= seedsPerBatch) break
                    while (queue.hasNext()) {
                        val s = queue.next()
                        if (!artists.add(s.primaryArtist.lowercase())) continue
                        out += s
                        seedsUsed += s.id
                        any = true
                        break
                    }
                }
            }
        }
        return out
    }

    private fun usableSongList(list: List<Song>): List<Song> = list.filter {
        !it.isLocal && !it.isEpisode && !it.isLive && !it.isUpload && runCatching { seedUsable(it) }.getOrDefault(true)
    }

    /**
     * The songs of the listener's own playlists, one from each playlist in turn: a long playlist gets no more turns than
     * a short one.
     */
    private fun playlistSongs(lists: List<List<Song>>): List<Song> {
        val shuffledLists = shufflePlaylists(lists.map { shuffle(it) })
        val max = shuffledLists.maxOfOrNull { it.size } ?: 0
        return (0 until max).asSequence()
            .flatMap { i -> shuffledLists.asSequence().mapNotNull { it.getOrNull(i) } }
            .take(HEARD_SEEDS)
            .toList()
    }

    /** [block]'s answer, or null, with the failure logged (a silent one hid why the feed came up empty). */
    private suspend fun <T> attempt(what: String, block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("$what failed: $e")
            null
        }

    private fun log(message: String) {
        runCatching { onLog(message) }
    }

    companion object {
        /** Default [more] callback; checking identity avoids reserving the first card for a no-op caller. */
        private val NoFirst: (Song) -> Unit = {}

        const val BATCH = 12
        const val SEEDS_A_BATCH = 3
        const val HEARD_SEEDS = 200
        const val RADIO_WAIT_MS = 12_000L
        /** At most this many songs kept from one seed's radio list. */
        const val PER_SEED_CAP = 25
    }
}
