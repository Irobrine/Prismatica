package desktop.ui.search

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ExplicitContent
import desktop.search.LyricHit
import desktop.search.LyricsMode
import desktop.search.LyricsSearchService
import desktop.search.OnThisPhoneData
import desktop.search.OnThisPhoneSource
import desktop.search.SavedLyricMatch
import desktop.ui.screens.PHONE_CHIP
import desktop.ui.screens.SearchScreen
import desktop.ui.screens.SearchTab
import desktop.ui.screens.defaultSearchTab
import desktop.ui.screens.searchTabOrder
import desktop.ui.settings.pages.chipLabel
import desktop.ui.settings.pages.chipOrder
import desktop.ui.state.SearchSections
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Choice 4: "On this phone" search, lyric-line/saved-lyrics hits, lyrics mode and Search's chips on the desktop. */
@OptIn(ExperimentalTestApi::class)
class SearchParityUiTest {
    @get:Rule val rule = createComposeRule()

    private fun song(id: String, title: String, artist: String = "Made-up Band", explicit: Boolean = false) =
        Song(id, title, listOf(ArtistRef(artist)), AlbumRef("Made-up Album"), durationSec = 200, explicit = explicit)

    private fun exists(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(tag: String) = rule.waitUntil(5_000) { exists(tag) }

    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)

    private class FakePhone(initial: OnThisPhoneData) : OnThisPhoneSource {
        override val data: StateFlow<OnThisPhoneData> = MutableStateFlow(initial)
    }

    private class FakeLyrics(
        private val lineHits: List<LyricHit> = emptyList(),
        private val savedHits: List<SavedLyricMatch> = emptyList(),
        private val extraSongs: List<Song> = emptyList(),
    ) : LyricsSearchService {
        var findCalls = 0
        var savedCalls = 0
        override suspend fun find(query: String): List<LyricHit> {
            findCalls++
            return lineHits
        }

        override suspend fun saved(query: String, among: Collection<String>?, limit: Int): List<SavedLyricMatch> {
            savedCalls++
            val ids = among?.toSet()
            return savedHits.filter { ids == null || it.songId in ids }
        }

        override suspend fun songsById(ids: List<String>): List<Song> = extraSongs.filter { it.id in ids }
    }

    // ------------------------------------------------------------------ rules

    @Test fun chipsOrderIncludesPhoneLastAndKeepsSavedOrder() {
        assertEquals(SearchTab.entries.toList(), searchTabOrder(emptyList()))
        assertEquals(SearchTab.PHONE, SearchTab.entries.last())
        assertEquals(SearchTab.PHONE, searchTabOrder(emptyList()).last())
        assertEquals(
            listOf(SearchTab.ALL, SearchTab.SONGS, SearchTab.PLAYLISTS, SearchTab.PHONE),
            searchTabOrder(listOf("TOP", "SONGS", "FEATURED_PLAYLISTS")).filter { it != SearchTab.ALBUMS && it != SearchTab.ARTISTS },
        )
        assertEquals(
            listOf(SearchTab.ALBUMS, SearchTab.PHONE, SearchTab.ALL),
            searchTabOrder(listOf("ALBUMS", "PHONE")).take(3),
        )
        assertEquals(SearchTab.ALL, defaultSearchTab(searchTabOrder(emptyList()), online = true))
        assertEquals(SearchTab.PHONE, defaultSearchTab(searchTabOrder(emptyList()), online = false))
        assertEquals(SearchTab.PHONE, defaultSearchTab(searchTabOrder(listOf("PHONE", "ALBUMS")), online = true))

        val settingsChips = chipOrder(emptyList())
        assertEquals("On this phone is the last chip by default", PHONE_CHIP, settingsChips.last())
        assertEquals(listOf("ALBUMS", PHONE_CHIP), chipOrder(listOf("ALBUMS", PHONE_CHIP)).take(2))
        assertEquals(SearchFilter.entries.map { it.name } + PHONE_CHIP, settingsChips)
        assertNotEquals("PHONE", chipLabel(PHONE_CHIP))
        assertTrue(chipLabel(PHONE_CHIP).isNotBlank())
    }

    // ------------------------------------------------------------------ All results

    @Test fun allResultsShowThreeOnThisPhoneHitsAndMoreOpensPhoneTab() {
        val files = (1..3).map { song("local$it", "Paper Local $it") }
        val download = song("dl1", "Paper Download")
        val phone = FakePhone(OnThisPhoneData(files = files, downloads = listOf(download)))
        val remote = song("remote1", "Paper Remote")
        val asked = mutableListOf<String>()
        val source = SearchSource { q -> asked += q; SearchSections(songs = listOf(remote)) }
        rule.setContent {
            PrismDesktopTheme {
                SearchScreen(
                    query = "paper",
                    searchSource = source,
                    onPlaySongs = { _, _ -> },
                    onThisPhone = phone,
                )
            }
        }
        waitFor("search_phone_song_local1")
        waitFor("search_song_remote1")
        assertTrue(exists("search_phone_song_local2"))
        assertTrue(exists("search_phone_song_local3"))
        assertFalse("the fourth local match is not among the top three", exists("search_phone_song_dl1"))
        assertTrue(exists("search_on_this_phone_more"))
        val phoneTop = node("search_phone_song_local1").fetchSemanticsNode().boundsInRoot.top
        val remoteTop = node("search_song_remote1").fetchSemanticsNode().boundsInRoot.top
        assertTrue("On this phone comes before the other result sections", phoneTop < remoteTop)
        val callsBefore = asked.size
        node("search_on_this_phone_more").performClick()
        waitFor("search_phone_results")
        waitFor("search_phone_song_dl1")
        assertTrue(exists("search_phone_song_local1"))
        assertFalse("All results gave way to the On this phone tab", exists("search_song_remote1"))
        assertEquals("selecting On this phone asks no network search", callsBefore, asked.size)
    }

    @Test fun offlineOpensOnPhoneAndSkipsNetworkUntilAnOnlineChipIsSelected() {
        val local = song("local1", "Paper Moon")
        val phone = FakePhone(OnThisPhoneData(files = listOf(local)))
        val remote = song("remote1", "Paper Remote")
        var calls = 0
        val source = SearchSource { _ -> calls++; SearchSections(songs = listOf(remote)) }
        rule.setContent {
            PrismDesktopTheme {
                SearchScreen(
                    query = "paper",
                    searchSource = source,
                    onPlaySongs = { _, _ -> },
                    onThisPhone = phone,
                    online = false,
                )
            }
        }
        waitFor("search_phone_results")
        waitFor("search_phone_song_local1")
        assertEquals("offline: no network search while On this phone is selected", 0, calls)
        assertFalse(exists("search_loading"))

        node("search_tab_all").performClick()
        waitFor("search_song_remote1")
        assertEquals("switching to an online chip searches", 1, calls)

        node("search_tab_phone").performClick()
        waitFor("search_phone_results")
        assertTrue(exists("search_phone_song_local1"))
        assertEquals("going back to On this phone asks the network nothing", 1, calls)
    }

    // ------------------------------------------------------------------ lyrics

    @Test fun savedLyricsNeedLyricsModeAndShowQuotedLines() {
        val lineHit = LyricHit(song("line1", "Line Hit"), "i got my drivers license last week", 0.95f)
        val saved = listOf(SavedLyricMatch("saved1", "paper line from saved", 0))
        val service = FakeLyrics(
            lineHits = listOf(lineHit),
            savedHits = saved,
            extraSongs = listOf(song("saved1", "Saved Song")),
        )
        val source = SearchSource { SearchSections() }
        rule.setContent {
            PrismDesktopTheme {
                SearchScreen(
                    query = "paper",
                    searchSource = source,
                    onPlaySongs = { _, _ -> },
                    lyricsSearch = service,
                )
            }
        }
        waitFor("lyricsMode")
        assertEquals("a one-word query is not a line", 0, service.findCalls)
        assertFalse("lyrics mode starts off", exists("search_lyric_song_saved1"))

        node("lyricsMode").performClick()
        waitFor("search_lyric_song_saved1")
        assertTrue(exists("search_lyric_line_saved1"))
        node("search_lyric_line_saved1").assertTextContains("paper line from saved", substring = true)
        assertEquals("saved mode works for any query length", 0, service.findCalls)
        assertTrue(service.savedCalls > 0)
    }

    @Test fun lineHitsNeedALineAndShowQuotedLine() {
        val lineHit = LyricHit(song("line1", "Line Hit"), "I got my driver's license last week", 0.95f)
        val service = FakeLyrics(lineHits = listOf(lineHit))
        val source = SearchSource { SearchSections() }
        rule.setContent {
            PrismDesktopTheme {
                SearchScreen(
                    query = "i got my drivers license last week",
                    searchSource = source,
                    onPlaySongs = { _, _ -> },
                    lyricsSearch = service,
                )
            }
        }
        waitFor("search_lyric_song_line1")
        assertTrue(exists("search_lyric_line_line1"))
        node("search_lyric_line_line1").assertTextContains("I got my driver's license last week", substring = true)
        assertEquals(1, service.findCalls)
    }

    @Test fun explicitFilterHidesExplicitLyricHits() {
        val explicit = song("line1", "Explicit Hit", explicit = true)
        val clean = song("normal1", "Clean Hit")
        val service = FakeLyrics(
            lineHits = listOf(
                LyricHit(explicit, "a line with explicit words", 0.95f),
                LyricHit(clean, "a clean line with words", 0.9f),
            ),
        )
        val source = SearchSource { SearchSections() }
        val settings = AppSettings().let { it.copy(behavior = it.behavior.copy(explicitContent = ExplicitContent.HIDE)) }
        rule.setContent {
            PrismDesktopTheme(settings = settings) {
                SearchScreen(
                    query = "a line with explicit words",
                    searchSource = source,
                    onPlaySongs = { _, _ -> },
                    lyricsSearch = service,
                )
            }
        }
        waitFor("search_lyric_song_normal1")
        assertFalse("Hide them leaves the explicit lyric hit out", exists("search_lyric_song_line1"))
    }

    @Test fun lyricsModeOnPhoneTabAddsSavedLyricsAmongLocalFilesAndDownloads() {
        val localNamed = song("named", "Paper Moon")
        val localLyricOnly = song("local1", "Made-up Local Title")
        val downloadLyricOnly = song("dl1", "Made-up Download Title")
        val phone = FakePhone(
            OnThisPhoneData(
                files = listOf(localNamed, localLyricOnly),
                downloads = listOf(downloadLyricOnly),
            ),
        )
        val service = FakeLyrics(
            savedHits = listOf(
                SavedLyricMatch("local1", "paper line local", 0),
                SavedLyricMatch("dl1", "paper line download", 0),
                SavedLyricMatch("remote", "paper line remote", 0),
            ),
        )
        val source = SearchSource { SearchSections() }
        rule.setContent {
            PrismDesktopTheme {
                SearchScreen(
                    query = "paper",
                    searchSource = source,
                    onPlaySongs = { _, _ -> },
                    onThisPhone = phone,
                    lyricsSearch = service,
                    online = false,
                )
            }
        }
        // On this phone opens offline: the name match shows, nothing lyric-only yet.
        waitFor("search_phone_results")
        waitFor("search_phone_song_named")
        assertFalse(exists("search_phone_song_local1"))
        assertFalse(exists("search_phone_song_dl1"))

        node("lyricsMode").performClick()
        waitFor("search_phone_song_local1")
        waitFor("search_phone_song_dl1")
        assertTrue(exists("search_lyric_line_local1"))
        assertTrue(exists("search_lyric_line_dl1"))
        node("search_lyric_line_local1").assertTextContains("paper line local", substring = true)
        node("search_lyric_line_dl1").assertTextContains("paper line download", substring = true)
        assertFalse("a song not on this computer is not added to the On this phone tab", exists("search_phone_song_remote"))
    }

    // ------------------------------------------------------------------ empty state

    @Test fun nothingOnThisPhoneMatchesShowsThePhoneWords() {
        val local = song("local1", "Made-up Local")
        val phone = FakePhone(OnThisPhoneData(files = listOf(local)))
        val source = SearchSource { SearchSections() }
        rule.setContent {
            PrismDesktopTheme {
                SearchScreen(
                    query = "zzz no match",
                    searchSource = source,
                    onPlaySongs = { _, _ -> },
                    onThisPhone = phone,
                    online = false,
                )
            }
        }
        waitFor("search_phone_empty")
        assertTrue(exists("search_phone_empty"))
    }

    @Test fun lyricsModeToggleIsStableState() {
        val mode = LyricsMode()
        mode.toggle("paper")
        assertTrue(mode.on)
        mode.clear()
        assertFalse(mode.on)
    }
}
