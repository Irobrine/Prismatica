package desktop.ui.screens

import android.content.FilePrefsContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import desktop.data.ArtistPrefs
import desktop.data.FavoriteArtist
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The desktop Pick artists screen: grid, favorites row, search, finish/skip and the refresh callback. */
class PickArtistsUiTest {
    @get:Rule val rule = createComposeRule()

    private fun newPrefs(): ArtistPrefs =
        ArtistPrefs(FilePrefsContext.shared(File(Files.createTempDirectory("pick-artists-ui-").toFile(), "prefs")))

    private val genres = listOf(PickGenre("g1", "Jazz"), PickGenre("g2", "Metal"))
    private val artists = listOf(
        PickArtist("a1", "A One", "https://example.invalid/a1.jpg"),
        PickArtist("a2", "A Two", null),
    )

    private fun waitForTag(tag: String) =
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    @Test fun artistsLoadStarringTogglesAndFinishRefreshes() {
        val prefs = newPrefs()
        var done = 0
        var changed = 0
        var requested: List<PickGenre>? = null
        rule.setContent {
            PrismDesktopTheme {
                PickArtistsScreen(
                    artistPrefs = prefs, onboarding = true, onDone = { done++ },
                    loadGenres = { genres },
                    loadArtists = { chosen -> requested = chosen; artists },
                    onChanged = { changed++ },
                )
            }
        }
        waitForTag(PickArtistsTags.artist("a1"))
        rule.onNodeWithTag(PickArtistsTags.genre("g1")).assertIsDisplayed()
        assertEquals("starting genres are offered when none is picked", genres.map { it.id }, requested!!.map { it.id })

        rule.onNodeWithTag(PickArtistsTags.artist("a1")).performClick()
        rule.waitUntil(5_000) { prefs.isFavorite("a1") }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag(PickArtistsTags.favorite("a1")).fetchSemanticsNodes().isNotEmpty())

        rule.onNodeWithTag(PickArtistsTags.artist("a2")).performClick()
        rule.waitUntil(5_000) { prefs.isFavorite("a2") }
        rule.waitForIdle()

        rule.onNodeWithTag(PickArtistsTags.SKIP).performClick()
        rule.waitUntil(5_000) { done == 1 }
        assertEquals("finishing with new stars asks for a refresh", 1, changed)
    }

    @Test fun favoritesRowUnstars() {
        val prefs = newPrefs()
        prefs.setFavorite(FavoriteArtist("a1", "A One", "https://example.invalid/a1.jpg"), true)
        var done = 0
        var changed = 0
        rule.setContent {
            PrismDesktopTheme {
                PickArtistsScreen(
                    artistPrefs = prefs, onboarding = false, onDone = { done++ },
                    loadGenres = { genres }, loadArtists = { artists }, onChanged = { changed++ },
                )
            }
        }
        waitForTag(PickArtistsTags.favorite("a1"))
        rule.onNodeWithTag(PickArtistsTags.favorite("a1")).performClick()
        rule.waitUntil(5_000) { !prefs.isFavorite("a1") }
        rule.waitForIdle()
        // Back on the Your artists page finishes with onDone; the list changed, so onChanged too.
        rule.onNodeWithTag(PickArtistsTags.BACK).performClick()
        rule.waitUntil(5_000) { done == 1 }
        assertEquals(1, changed)
    }

    @Test fun searchAsksTheInjectedSearchAndShowsItsArtists() {
        val prefs = newPrefs()
        val queries = ArrayList<String>()
        rule.setContent {
            PrismDesktopTheme {
                PickArtistsScreen(
                    artistPrefs = prefs, onboarding = true, onDone = {},
                    loadGenres = { genres },
                    loadArtists = { artists },
                    searchArtists = { q -> queries += q; listOf(PickArtist("s1", "Found $q")) },
                )
            }
        }
        waitForTag(PickArtistsTags.artist("a1"))
        rule.onNodeWithTag(PickArtistsTags.SEARCH).performTextInput("mira")
        rule.onNodeWithTag(PickArtistsTags.SEARCH_ACTION).performClick()
        waitForTag(PickArtistsTags.artist("s1"))
        rule.waitForIdle()
        assertEquals(listOf("mira"), queries)
        assertTrue(rule.onAllNodesWithTag(PickArtistsTags.artist("a1")).fetchSemanticsNodes().isEmpty())
    }

    @Test fun skipWithoutChangesDoesNotRefresh() {
        val prefs = newPrefs()
        var done = 0
        var changed = 0
        rule.setContent {
            PrismDesktopTheme {
                PickArtistsScreen(
                    artistPrefs = prefs, onboarding = true, onDone = { done++ },
                    loadGenres = { genres }, loadArtists = { artists }, onChanged = { changed++ },
                )
            }
        }
        waitForTag(PickArtistsTags.artist("a1"))
        rule.onNodeWithTag(PickArtistsTags.SKIP).performClick()
        rule.waitUntil(5_000) { done == 1 }
        assertEquals(0, changed)
        assertFalse(prefs.favorites.value.isNotEmpty())
    }

    @Test fun startingGenresPicksPopHipHopRockOrTheFirstFew() {
        val named = listOf(PickGenre("1", "Pop"), PickGenre("2", "Rock"), PickGenre("3", "Hip-Hop"), PickGenre("4", "Jazz"))
        assertEquals(listOf("1", "2", "3"), startingGenres(named).map { it.id })
        val other = listOf(PickGenre("a", "Jazz"), PickGenre("b", "Metal"), PickGenre("c", "Blues"), PickGenre("d", "Folk"))
        assertEquals(listOf("a", "b", "c"), startingGenres(other).map { it.id })
    }
}
