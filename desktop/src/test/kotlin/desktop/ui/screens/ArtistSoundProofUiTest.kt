package desktop.ui.screens

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.data.model.ArtistPage
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.SoundProofPrefs
import desktop.soundproof.SoundProofRepository
import desktop.ui.components.LocalSoundProofPrefs
import desktop.ui.components.LocalSoundProofRepository
import desktop.ui.homelib.FakeSource
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Artist page SoundProof badge and header vote action: shown only while SoundProof is enabled and wired. */
class ArtistSoundProofUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val page = ArtistPage("UC1", "Lumen Bay", null, "Warm synth pop.", "500K subscribers", emptyList(), null, null)
    private val source = FakeSource(onArtist = { page })

    private fun repo(prefs: SoundProofPrefs): SoundProofRepository {
        val dir = File(tmp.root, "soundproof").also { it.mkdirs() }
        return SoundProofRepository(OkHttpClient(), dir, settings = { prefs }, online = { false })
    }

    private fun show(prefs: SoundProofPrefs?, repo: SoundProofRepository?): MutableList<Route> {
        val navigated = mutableListOf<Route>()
        rule.setContent {
            CompositionLocalProvider(
                LocalSoundProofRepository provides repo,
                LocalSoundProofPrefs provides prefs,
            ) {
                PrismDesktopTheme(settings = AppSettings(), systemDark = false) {
                    ArtistScreen(
                        artistId = "UC1",
                        initialTitle = "Lumen Bay",
                        musicSource = source,
                        onPlaySongs = { _, _ -> },
                        onNavigate = { navigated += it },
                    )
                }
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("artist_name").fetchSemanticsNodes().isNotEmpty()
        }
        return navigated
    }

    private fun waitForTag(tag: String) {
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun enabledBadgeOpensTheVoteSheetAndCloses() {
        val prefs = SoundProofPrefs(enabled = true, showBadge = true)
        show(prefs, repo(prefs))
        rule.onNodeWithTag("soundproof_badge").assertIsDisplayed().performClick()
        waitForTag("soundproof_sheet")
        rule.onNodeWithTag("soundproof_sheet").assertIsDisplayed()
        rule.onNodeWithTag("desktop:sheet:close").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("soundproof_sheet").fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun headerActionOpensTheSheetAndReachesSoundProofSettings() {
        val prefs = SoundProofPrefs(enabled = true, showBadge = false)
        val navigated = show(prefs, repo(prefs))
        rule.onNodeWithTag("soundproof_badge").assertDoesNotExist()
        rule.onNodeWithTag("artist_soundproof").assertIsDisplayed().performClick()
        waitForTag("soundproof_sheet")
        rule.onNodeWithTag("soundproof_open_settings").performClick()
        rule.waitUntil(5_000) { Route.SoundProof in navigated }
        assertEquals(Route.SoundProof, navigated.last())
    }

    @Test
    fun disabledSoundProofShowsNoBadgeOrAction() {
        val prefs = SoundProofPrefs(enabled = false, showBadge = true)
        show(prefs, repo(prefs))
        rule.onNodeWithTag("soundproof_badge").assertDoesNotExist()
        rule.onNodeWithTag("artist_soundproof").assertDoesNotExist()
    }

    @Test
    fun missingRepositoryShowsNoBadgeOrAction() {
        show(SoundProofPrefs(enabled = true, showBadge = true), null)
        rule.onNodeWithTag("soundproof_badge").assertDoesNotExist()
        rule.onNodeWithTag("artist_soundproof").assertDoesNotExist()
    }
}
