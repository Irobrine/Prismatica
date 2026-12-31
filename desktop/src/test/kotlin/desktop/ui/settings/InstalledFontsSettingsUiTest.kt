package desktop.ui.settings

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.tr
import com.prism.music.ui.theme.IconStyle
import desktop.test.TestSettings
import desktop.ui.theme.PrismDesktopTheme
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files

/** Installed Windows fonts are offered on Text & icons and Lyrics & Sing beside the file picker. */
class InstalledFontsSettingsUiTest {
    @get:Rule val rule = createComposeRule()

    @After fun resetIconStyle() {
        IconStyle.load(android.content.FilePrefsContext(Files.createTempDirectory("icon-style-reset").toFile()))
    }

    private fun show(page: SettingsPage) {
        val repo = TestSettings.fresh()
        val iconPrefs = android.content.FilePrefsContext(TestSettings.newDir())
        IconStyle.load(iconPrefs)
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s, systemDark = false) {
                SettingsScreen(prefs = repo, page = page, onPage = {}, actions = SettingsActions(iconPrefs = iconPrefs))
            }
        }
        rule.waitForIdle()
    }

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun textIconsOffersInstalledFontsForTheApp() {
        Strings.withLanguage("en") {
            show(SettingsPage.TEXT_ICONS)
            assertTrue("installed fonts row", shown(tr(R.string.installed_fonts)))
            assertTrue("file picker kept", shown(tr(R.string.use_a_font_from_your_phone)))
            rule.onNodeWithText(tr(R.string.installed_fonts)).performScrollTo()
        }
    }

    @Test
    fun lyricsSingOffersInstalledFontsForLyrics() {
        Strings.withLanguage("en") {
            show(SettingsPage.LYRICS_SING)
            assertTrue("installed lyrics font row", shown(tr(R.string.installed_fonts_for_lyrics)))
            assertTrue("file picker kept", shown(tr(R.string.ls_pick_a_lyrics_font_file)))
            rule.onNodeWithText(tr(R.string.installed_fonts_for_lyrics)).performScrollTo()
        }
    }
}
