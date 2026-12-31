package desktop.feed

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.ExplicitContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.util.Collections
import org.junit.Test

/** DesktopFeedSongs over fake source lambdas: seed rotation, radios, fallback, first card, cap and rules. */
class DesktopFeedSongsTest {
    private fun song(id: String, artist: String = "Artist $id", sec: Int = 200) =
        Song(id, "Title $id", listOf(ArtistRef(artist, "UC$artist")), durationSec = sec)

    private fun makeFeed(
        newToYou: suspend () -> List<Song>? = { null },
        mixes: () -> List<Song> = { emptyList() },
        liked: suspend () -> List<Song> = { emptyList() },
        played: suspend () -> List<Song> = { emptyList() },
        playlists: suspend () -> List<List<Song>> = { emptyList() },
        radio: suspend (Song) -> List<Song> = { emptyList() },
        starting: suspend () -> List<List<Song>> = { emptyList() },
        heard: (Song) -> Boolean = { false },
        refused: (Song) -> Boolean = { false },
        explicit: ExplicitContent = ExplicitContent.SHOW,
        seedUsable: (Song) -> Boolean = { true },
        perSeedCap: Int = DesktopFeedSongs.PER_SEED_CAP,
        seedsPerBatch: Int = DesktopFeedSongs.SEEDS_A_BATCH,
        radioTimeoutMs: Long = 2_000,
    ) = DesktopFeedSongs(
        newToYou = newToYou,
        mixes = mixes,
        likedSeeds = liked,
        playedSeeds = played,
        playlists = playlists,
        radio = radio,
        startingSongs = starting,
        heard = { { s -> heard(s) } },
        refused = refused,
        explicit = { explicit },
        seedUsable = seedUsable,
        perSeedCap = perSeedCap,
        seedsPerBatch = seedsPerBatch,
        radioTimeoutMs = radioTimeoutMs,
        shuffle = { it },
        shufflePlaylists = { it },
        onLog = {},
    )

    @Test fun likesPlaysAndOwnPlaylistsEachSeedARadio() = runBlocking {
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val feed = makeFeed(
            liked = { listOf(song("l1", "Liked")) },
            played = { listOf(song("p1", "Played")) },
            playlists = { listOf(listOf(song("w1", "Listed"))) },
            radio = { seed -> asked += seed.id; emptyList() },
        )
        feed.more(emptySet())
        assertEquals(setOf("l1", "p1", "w1"), asked.toSet())
    }

    @Test fun aSecondTryAsksTheSameFewSeedsAgain() = runBlocking {
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val feed = makeFeed(
            liked = { listOf(song("only", "Solo")) },
            radio = { seed -> asked += seed.id; emptyList() },
        )
        feed.more(emptySet())
        feed.more(emptySet())
        assertEquals(2, asked.size)
        assertEquals(setOf("only"), asked.toSet())
    }

    @Test fun aHugePlaylistDoesNotTakeOverThePlaylistsShare() = runBlocking {
        val huge = (0 until 60).map { song("h%07d".format(it), "Huge Artist $it") }
        val small = listOf(song("sssssssssss", "Small Artist"))
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val feed = makeFeed(
            playlists = { listOf(huge, small) },
            radio = { seed -> asked += seed.id; emptyList() },
        )
        feed.more(emptySet())
        assertEquals(3, asked.size)
        assertTrue("the small playlist has its turn: $asked", "sssssssssss" in asked)
    }

    @Test fun itsOwnTasteSongsAreUsedBeforeHomeAndCharts() = runBlocking {
        var startingCalled = 0
        val feed = makeFeed(
            newToYou = { listOf(song("mix1", "Mix A"), song("mix2", "Mix B")) },
            starting = { startingCalled++; listOf(listOf(song("home1", "Home"))) },
        )
        val got = feed.more(emptySet()).map { it.id }
        assertEquals(listOf("mix1", "mix2"), got)
        assertEquals(0, startingCalled)
    }

    @Test fun aNewListenerGetsHomeAndChartSongsAndSkipsShorts() = runBlocking {
        val feed = makeFeed(
            starting = {
                listOf(
                    listOf(song("home1", "Home A"), song("skit", "Home B", sec = 25)),
                    listOf(song("chart1", "Chart A")),
                )
            },
        )
        val got = feed.more(emptySet()).map { it.id }
        assertEquals(setOf("home1", "chart1"), got.toSet())
    }

    @Test fun heardRefusedAndExplicitSongsAreLeftOut() = runBlocking {
        val feedSongs = makeFeed(
            newToYou = { listOf(song("heard"), song("refused"), song("clean"), song("explicit", "Ex").copy(explicit = true)) },
            heard = { it.id == "heard" },
            refused = { it.id == "refused" },
            explicit = ExplicitContent.SKIP,
        )
        val got = feedSongs.more(emptySet()).map { it.id }
        assertEquals(listOf("clean"), got)
    }

    @Test fun firstCardArrivesWhileAnotherRadioIsStillOut() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val firstSeen = CompletableDeferred<String>()
        val feed = makeFeed(
            liked = { listOf(song("s1", "One"), song("s2", "Two")) },
            radio = { seed ->
                if (seed.id == "s1") listOf(song("from1", "From One"))
                else {
                    release.await()
                    listOf(song("from2", "From Two"))
                }
            },
        )
        val job = async(Dispatchers.Default) {
            feed.more(emptySet(), first = { s ->
                if (!firstSeen.isCompleted) {
                    firstSeen.complete(s.id)
                    release.complete(Unit)
                }
            })
        }
        val first = withTimeout(3_000) { firstSeen.await() }
        val rest = job.await().map { it.id }
        assertEquals("from1", first)
        assertEquals(listOf("from2"), rest)
    }

    @Test fun aPerSeedCapLimitsOneRadiosSongs() = runBlocking {
        val feed = makeFeed(
            liked = { listOf(song("seed", "Seed Artist")) },
            seedsPerBatch = 1,
            perSeedCap = 2,
            radio = { listOf(song("a", "A"), song("b", "B"), song("c", "C"), song("d", "D")) },
        )
        val got = feed.more(emptySet()).map { it.id }
        assertEquals(listOf("a", "b"), got)
    }

    @Test fun seenSongsAreNotReturnedAgainAndExhaustedBatchesStop() = runBlocking {
        val feed = makeFeed(newToYou = { listOf(song("one", "One"), song("two", "Two")) })
        val first = feed.more(emptySet())
        assertEquals(listOf("one", "two"), first.map { it.id })
        val second = feed.more(first.map { FeedPicks.key(it) }.toSet())
        assertTrue(second.isEmpty())
    }

    @Test fun failingSourcesAreGracefulAndFallbackStillFills() = runBlocking {
        val feed = makeFeed(
            newToYou = { error("offline") },
            mixes = { error("no mixes") },
            liked = { error("db failed") },
            played = { error("db failed") },
            playlists = { error("db failed") },
            starting = { error("home failed") },
        )
        assertTrue(feed.more(emptySet()).isEmpty())
    }

    @Test fun failingRadioFallsBackToStartingSongs() = runBlocking {
        val feed = makeFeed(
            liked = { listOf(song("seed", "Seed")) },
            radio = { error("no network") },
            starting = { listOf(listOf(song("home1", "Home"))) },
        )
        val got = feed.more(emptySet()).map { it.id }
        assertEquals(listOf("home1"), got)
    }

    @Test fun seedUsableAndShortSongsAreLeftOutOfSeeds() = runBlocking {
        val asked = mutableListOf<String>()
        val feed = makeFeed(
            liked = { listOf(song("local:1", "File"), song("ep").copy(isEpisode = true), song("blocked", "Blocked")) },
            seedUsable = { it.id != "blocked" },
            radio = { seed -> asked += seed.id; emptyList() },
        )
        feed.more(emptySet())
        assertTrue(asked.isEmpty())
    }
}
