package desktop.search

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.ExplicitContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lyric-line hits, saved-lyrics mode ranking and the desktop lyrics search service. */
class LyricsSearchTest {
    private fun song(id: String, title: String, artist: String = "Made-up Artist", explicit: Boolean = false) =
        Song(id, title, listOf(ArtistRef(artist)), durationSec = 200, explicit = explicit)

    // ------------------------------------------------------------------ pure line search rules

    @Test fun wordsNormalizeAndDropApostrophes() {
        assertEquals(listOf("i", "got", "my", "drivers", "license"), LyricSearch.words("I got my driver's license"))
        assertEquals(listOf("beyonce", "ac", "dc"), LyricSearch.words("Beyoncé AC/DC"))
        assertEquals("shapeofyou", LyricSearch.titleKey("Shape of You (Major Lazer Remix)"))
    }

    @Test fun onlyLinesReadLikeLines() {
        assertFalse(LyricSearch.readsLikeALine(LyricSearch.words("daft punk")))
        assertFalse(LyricSearch.readsLikeALine(LyricSearch.words("one more time")))
        assertFalse("four short words", LyricSearch.readsLikeALine(LyricSearch.words("a b c d")))
        assertTrue(LyricSearch.readsLikeALine(LyricSearch.words("i got my driver's license last week")))
        assertTrue(LyricSearch.readsLikeALine(LyricSearch.words("just a small town girl living")))
    }

    @Test fun coverageIsInOrderAndCloseTogether() {
        val query = LyricSearch.words("the best you ever had")
        val line = LyricSearch.words("make up the best you ever had now")
        assertEquals(1f, LyricSearch.coverage(query, line), 0.001f)
        // Spread too far apart: not the line.
        val far = LyricSearch.words("the a b c d e f g h i j best a b c d e f g h i j you a b c d e f g h i j ever a b c d e f g h i j had")
        assertTrue(LyricSearch.coverage(query, far) < 0.5f)
        assertEquals(0f, LyricSearch.coverage(emptyList(), line), 0.001f)
        assertEquals(0f, LyricSearch.coverage(query, emptyList()), 0.001f)
    }

    @Test fun bestLineFindsALineAndOneRunningIntoTheNext() {
        val lines = listOf(
            "Is this the real life?",
            "Is this just fantasy?",
            "Caught in a landslide, no escape from reality",
        )
        val query = LyricSearch.words("is this just fantasy caught in a landslide")
        val (text, score) = LyricSearch.bestLine(query, lines)!!
        assertEquals(1f, score, 0.001f)
        assertEquals("Is this just fantasy? / Caught in a landslide, no escape from reality", text)

        val (single, singleScore) = LyricSearch.bestLine(LyricSearch.words("caught in a landslide"), lines)!!
        assertTrue(singleScore >= 0.9f)
        assertEquals("Caught in a landslide, no escape from reality", single)
        assertEquals(null, LyricSearch.bestLine(LyricSearch.words("zzzz qqqq"), lines)?.takeIf { it.second >= 0.8f })
    }

    @Test fun oneEachKeepsBestPerTitleAndToShowSuppressesShownSongs() {
        val original = song("orig", "Drivers License")
        val cover = song("cover", "drivers license (cover)")
        val demo = song("demo", "Drivers License (Demo)")
        val hits = listOf(
            LyricHit(original, "I got my drivers license last week", 0.95f),
            LyricHit(cover, "I got my drivers license last week", 1.0f),
            LyricHit(demo, "I got my drivers license last week", 0.9f),
        )
        val one = LyricSearch.oneEach(hits)
        assertEquals("title key ignores the cover's bracket", listOf("cover"), one.map { it.song.id })
        assertTrue(one.first().sure)

        val distinctHits = listOf(
            LyricHit(song("h1", "Song One"), "line one", 0.95f),
            LyricHit(song("h2", "Song Two"), "line two", 0.95f),
        )
        assertEquals(emptyList<LyricHit>(), LyricSearch.toShow(distinctHits, setOf("h2"), listOf("Other")))
        assertEquals(emptyList<LyricHit>(), LyricSearch.toShow(distinctHits, emptySet(), listOf("Song One (Remastered)")))
        assertEquals(distinctHits, LyricSearch.toShow(distinctHits, setOf("other"), listOf("Elsewhere")))
    }

    @Test fun geniusHitsParsesRealLyricSongsAndDropsScripts() {
        val json = Json.parseToJsonElement(
            """
            {"response":{"sections":[{"type":"lyric","hits":[
              {"type":"song","result":{"title":"Made-up Song","primary_artist_names":"Made-up Artist"},
               "highlights":[{"property":"lyrics","value":"I got my driver's license last week\nNothing really matters"}]},
              {"type":"song","result":{"title":"Made-up Script","primary_artist_names":"Movie Scripts"},
               "highlights":[{"property":"lyrics","value":"I got my driver's license last week"}]},
              {"type":"song","result":{"title":"Made-up Translation","primary_artist_names":"Genius Portuguese"},
               "highlights":[{"property":"lyrics","value":"I got my driver's license last week"}]},
              {"type":"song","result":{"title":"Made-up Other","primary_artist_names":"Other Artist"},
               "highlights":[{"property":"lyrics","value":"Completely different words here today"}]}
            ]}]}}
            """.trimIndent(),
        )
        val query = LyricSearch.words("i got my driver's license last week")
        val hits = LyricSearch.geniusHits(json, query)
        assertEquals(1, hits.size)
        assertEquals("Made-up Song", hits[0].title)
        assertEquals("Made-up Artist", hits[0].artist)
        assertEquals("I got my driver's license last week", hits[0].line)
        assertEquals(1f, hits[0].score, 0.001f)
    }

    // ------------------------------------------------------------------ saved lyrics rules

    private fun doc(id: String, vararg lines: String) = SavedLyricsSearch.Doc(id, "lrclib", lines.toList())

    @Test fun savedLyricsRankPhraseThenLineThenAdjacentThenScattered() {
        val docs = listOf(
            doc("a", "I got my driver's license last week", "Nothing really matters"),
            doc("b", "alpha beta", "gamma delta", "epsilon zeta"),
        )
        assertEquals(0, SavedLyricsSearch.matchAll(docs, "drivers license").single().rank)
        assertEquals("I got my driver's license last week", SavedLyricsSearch.matchAll(docs, "drivers license").single().line)
        assertEquals(0, SavedLyricsSearch.matchAll(docs, "driverslicense").single().rank)
        val adjacent = SavedLyricsSearch.matchAll(docs, "last week nothing").single()
        assertEquals(1, adjacent.rank)
        assertEquals("I got my driver's license last week / Nothing really matters", adjacent.line)
        val scattered = SavedLyricsSearch.matchAll(docs, "alpha epsilon").single { it.songId == "b" }
        assertEquals(2, scattered.rank)
        assertTrue(scattered.line == "alpha beta" || scattered.line == "epsilon zeta")
        assertTrue("single letters are ignored", SavedLyricsSearch.matchAll(docs, "a").isEmpty())
        assertTrue("nothing matches", SavedLyricsSearch.matchAll(docs, "unrelatedword").isEmpty())
    }

    @Test fun savedLyricsCanBeRestrictedToLocalIdsAndLimited() {
        val docs = listOf(doc("a", "paper line"), doc("b", "paper line"), doc("c", "paper line"))
        assertEquals(listOf("b"), SavedLyricsSearch.find("paper", docs, among = setOf("b")).map { it.songId })
        assertTrue(SavedLyricsSearch.find("paper", docs, among = emptySet()).isEmpty())
        assertEquals(2, SavedLyricsSearch.find("paper", docs, limit = 2).size)
    }

    @Test fun lyricExtrasSkipsSongsAlreadyShownByName() {
        val named = listOf(song("a", "Paper Moon"))
        val matches = listOf(SavedLyricMatch("a", "line a", 0), SavedLyricMatch("b", "line b", 1))
        assertEquals(mapOf("b" to "line b"), lyricExtras(named, matches))
        assertTrue(lyricExtras(named, emptyList()).isEmpty())
    }

    @Test fun resultsHitsAreSuppressedWhereThePhoneSuppressesThem() {
        val hit = LyricHit(song("h1", "Unknown Song"), "the line", 0.8f)
        val query = "the best you ever had"
        // The top song's title has half the words or more: no lyric clutter in normal mode.
        assertTrue(lyricsHitsForResults(listOf(hit), query, "Tonight (Best You Ever Had)", emptySet(), emptyList(), lyricsMode = false).isEmpty())
        // Lyrics mode keeps it, even with the same title among results.
        assertEquals(listOf(hit), lyricsHitsForResults(listOf(hit), query, "Tonight (Best You Ever Had)", emptySet(), listOf("Tonight (Best You Ever Had)"), lyricsMode = true))
        // Normal mode hides the line hit when the song is already shown.
        assertTrue(lyricsHitsForResults(listOf(hit), query, "Unrelated Title", setOf("h1"), listOf("Unknown Song"), lyricsMode = false).isEmpty())
        assertTrue(lyricsHitsForResults(listOf(hit), query, "Unrelated Title", emptySet(), listOf("Unknown Song"), lyricsMode = false).isEmpty())
        assertEquals(listOf(hit), lyricsHitsForResults(listOf(hit), query, "Unrelated Title", emptySet(), listOf("Other"), lyricsMode = false))
        val many = (1..20).map { LyricHit(song("h$it", "Song $it"), "line $it", 0.8f) }
        assertEquals(LYRICS_MODE_HITS, lyricsHitsForResults(many, "paper", null, emptySet(), emptyList(), lyricsMode = true).size)
    }

    @Test fun lyricsModeStateTurnsOnStaysForSearchAndClears() {
        val mode = LyricsMode()
        assertFalse(mode.on)
        assertFalse(mode.active("paper"))
        mode.toggle("paper")
        assertTrue(mode.on)
        assertTrue(mode.active("paper"))
        assertFalse(mode.active("  "))
        mode.left("paper")
        assertTrue(mode.on)
        mode.left("")
        assertFalse(mode.on)
        mode.toggle()
        mode.clear()
        assertFalse(mode.on)
    }

    // ------------------------------------------------------------------ production service

    private class FakeDao(initial: List<LyricsRow> = emptyList()) : LyricsSearchDao {
        val rows = initial.toMutableList()
        val afterCalls = mutableListOf<Long>()
        var failing = false
        override suspend fun containing(word: String, limit: Int): List<LyricsText> {
            if (failing) error("database broken")
            return rows.filter { it.content.contains(word, ignoreCase = true) }.take(limit).map { LyricsText(it.songId, it.content) }
        }
        override suspend fun savedAfter(after: Long, limit: Int): List<LyricsRow> {
            afterCalls += after
            if (failing) error("database broken")
            return rows.filter { it.row > after }.sortedBy { it.row }.take(limit)
        }
    }

    private fun row(n: Long, songId: String, content: String, source: String = "lrclib", at: Long = n) =
        LyricsRow(n, songId, source, content, at)

    @Test fun serviceFindsSavedLyricsOfflineAndSkipsShortQueries() = runBlocking {
        val dao = FakeDao(listOf(row(1, "s1", "I got my driver's license last week\nNothing really matters")))
        var youtubeCalls = 0
        val service = DesktopLyricsSearchService(
            http = OkHttpClient(),
            dao = dao,
            lines = { it.split('\n') },
            youtubeSearch = { youtubeCalls++; emptyList() },
            songsByIdLookup = { ids -> ids.map { song(it, "Drivers License") } },
            online = { false },
        )
        val hits = service.find("i got my drivers license last week")
        assertEquals(1, hits.size)
        assertEquals("s1", hits.first().song.id)
        assertEquals("I got my driver's license last week", hits.first().line)
        assertTrue(hits.first().sure)
        assertEquals("offline: YouTube is not asked", 0, youtubeCalls)

        val before = dao.rows.size
        assertTrue("short queries are not asked", service.find("daft punk one more").isEmpty())
        assertEquals(before, dao.rows.size)
    }

    @Test fun serviceUsesGeniusAndYouTubeWhenOnlineForLineHits() = runBlocking {
        val dao = FakeDao()
        var youtubeQuery: String? = null
        val genius = """
            {"response":{"sections":[{"type":"lyric","hits":[
              {"type":"song","result":{"title":"Made-up Song","primary_artist_names":"Made-up Artist"},
               "highlights":[{"property":"lyrics","value":"I got my driver's license last week\nNothing really matters"}]}
            ]}]}}
        """.trimIndent()
        val inApp = song("yt1", "Made-up Song", "Made-up Artist")
        val service = DesktopLyricsSearchService(
            http = OkHttpClient(),
            dao = dao,
            lines = { it.split('\n') },
            youtubeSearch = { q -> youtubeQuery = q; listOf(inApp) },
            online = { true },
            geniusSearch = { genius },
        )
        val hits = service.find("i got my driver's license last week")
        assertEquals(1, hits.size)
        assertEquals("yt1", hits.first().song.id)
        assertEquals("I got my driver's license last week", hits.first().line)
        assertEquals("Made-up Song Made-up Artist", youtubeQuery)
    }

    @Test fun serviceSavedReadsPagesAndFollowsUpdates() = runBlocking {
        val dao = FakeDao(listOf(row(1, "a", "alpha beta\nline two")))
        val service = DesktopLyricsSearchService(
            http = OkHttpClient(),
            dao = dao,
            lines = { it.split('\n') },
            youtubeSearch = { emptyList() },
            online = { false },
        )
        assertEquals(listOf("a"), service.saved("beta").map { it.songId })
        assertEquals("alpha beta", service.saved("beta").first().line)

        dao.rows += row(2, "b", "gamma delta")
        assertEquals(listOf("b"), service.saved("gamma").map { it.songId })

        // A newer save replaces the song's lyrics.
        dao.rows += row(3, "a", "new line")
        assertTrue(service.saved("alpha").isEmpty())
        assertTrue("pages continue after the newest row read", dao.afterCalls.contains(1L))
        assertEquals(listOf("a"), service.saved("new line").map { it.songId })

        // A miss saved over the source's lyrics takes them away.
        dao.rows += row(4, "a", "", at = 4)
        assertTrue(service.saved("new line").isEmpty())

        assertEquals(listOf("b"), service.saved("gamma", among = setOf("b")).map { it.songId })
        assertTrue(service.saved("gamma", among = emptySet()).isEmpty())
    }

    @Test fun serviceAnswersEmptyOnDatabaseErrorsAndStillReturnsYouTubeHits() = runBlocking {
        val dao = FakeDao().apply { failing = true }
        val inApp = song("yt1", "Made-up Song", "Made-up Artist")
        val genius = """
            {"response":{"sections":[{"type":"lyric","hits":[
              {"type":"song","result":{"title":"Made-up Song","primary_artist_names":"Made-up Artist"},
               "highlights":[{"property":"lyrics","value":"I got my driver's license last week"}]}
            ]}]}}
        """.trimIndent()
        val service = DesktopLyricsSearchService(
            http = OkHttpClient(),
            dao = dao,
            lines = { it.split('\n') },
            youtubeSearch = { listOf(inApp) },
            online = { true },
            geniusSearch = { genius },
        )
        assertEquals(listOf("yt1"), service.find("i got my driver's license last week").map { it.song.id })
        assertTrue(service.saved("paper").isEmpty())
    }

    @Test fun resolvingSavedHitsUsesKnownSongsThenLookupAndExplicitFilter() = runBlocking {
        val local = song("local", "Local Song")
        val remote = song("remote", "Remote Song")
        val explicitRemote = song("explicit", "Explicit Song", explicit = true)
        val service = object : LyricsSearchService {
            override suspend fun saved(query: String, among: Collection<String>?, limit: Int) = listOf(
                SavedLyricMatch("local", "local line", 0),
                SavedLyricMatch("remote", "remote line", 1),
                SavedLyricMatch("explicit", "explicit line", 2),
            )
            override suspend fun songsById(ids: List<String>) = listOf(remote, explicitRemote).filter { it.id in ids }
        }
        val hits = resolveSavedLyricHits(service, "paper", known = mapOf("local" to local), explicit = null)
        assertEquals(listOf("local", "remote", "explicit"), hits.map { it.song.id })
        assertEquals(listOf("local line", "remote line", "explicit line"), hits.map { it.line })
        assertEquals(0.8f, hits[0].score, 0.001f)
        assertEquals(0.75f, hits[1].score, 0.001f)
        val hidden = resolveSavedLyricHits(service, "paper", known = mapOf("local" to local), explicit = ExplicitContent.HIDE)
        assertEquals(listOf("local", "remote"), hidden.map { it.song.id })
        assertEquals(1, resolveSavedLyricHits(service, "paper", known = mapOf("local" to local), limit = 1).size)
    }
}
