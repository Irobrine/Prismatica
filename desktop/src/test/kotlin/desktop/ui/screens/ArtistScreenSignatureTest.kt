package desktop.ui.screens

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.Strings
import com.prism.music.data.model.ArtistPage
import com.prism.music.data.prefs.AppSettings
import desktop.ui.homelib.FakeSource
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** ArtistScreen's optional signature parameters: header signature, genre lookup, style button only when wired. */
class ArtistScreenSignatureTest {
    @get:Rule val rule = createComposeRule()

    private val page = ArtistPage("UC1", "Lumen Bay", null, "Warm synth pop.", "500K subscribers", emptyList(), null, null)
    private val source = FakeSource(onArtist = { page })

    @Test
    fun withoutCallbacksTheHeaderNameStillRendersAndNoSignatureButtonAppears() {
        Strings.withLanguage("en") {
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(), systemDark = false) {
                    ArtistScreen("UC1", "Lumen Bay", source, onPlaySongs = { _, _ -> }, onNavigate = {})
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag("artist_name").assertIsDisplayed().assertTextEquals("Lumen Bay")
            rule.onNodeWithTag("artist_signature").assertDoesNotExist()
        }
    }

    @Test
    fun genreLookupAndSignatureDialogCallBackWithArtistIdAndStyleKey() {
        Strings.withLanguage("en") {
            val asked = mutableListOf<String>()
            val saved = mutableListOf<Pair<String, String?>>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(), systemDark = false) {
                    ArtistScreen(
                        artistId = "UC1",
                        initialTitle = "Lumen Bay",
                        musicSource = source,
                        onPlaySongs = { _, _ -> },
                        onNavigate = {},
                        signatures = mapOf("UC1" to "serif"),
                        onSetSignature = { id, key -> saved += id to key },
                        artistGenre = { name -> asked += name; "Rock" },
                    )
                }
            }
            rule.waitUntil(5_000) { asked.isNotEmpty() }
            assertEquals(listOf("Lumen Bay"), asked)
            rule.onNodeWithTag("artist_name").assertTextEquals("Lumen Bay")
            rule.onNodeWithTag("artist_signature").performClick()
            rule.waitUntil(5_000) { rule.onAllNodesWithTag(ArtistSignatureTags.DIALOG).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(ArtistSignatureTags.style("standard")).performClick()
            rule.waitUntil(5_000) { saved.isNotEmpty() }
            assertEquals(listOf("UC1" to "standard"), saved)
            // The dialog closes after picking.
            rule.waitUntil(5_000) { rule.onAllNodesWithTag(ArtistSignatureTags.DIALOG).fetchSemanticsNodes().isEmpty() }
        }
    }
}
