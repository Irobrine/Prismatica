package desktop.ui.theme

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.R
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.tr
import com.prism.music.ui.screens.settings.SettingsTags
import com.prism.music.ui.theme.IconFill
import com.prism.music.ui.theme.IconPack
import com.prism.music.ui.theme.IconStyle
import com.prism.music.ui.theme.IconWeight
import desktop.test.TestSettings
import desktop.ui.chrome.ChromeIcons
import desktop.ui.settings.SettingsActions
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.SettingsScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files

/** Text & icons' own fonts and icon style: fill, weight with rounded ends, likes as stars, all applying at once. */
class ThemeTextIconsUiTest {
    @get:Rule val rule = createComposeRule()

    @After fun resetIconStyle() {
        IconStyle.load(android.content.FilePrefsContext(Files.createTempDirectory("icon-style-reset").toFile()))
    }

    private fun show(repo: SettingsRepository, page: SettingsPage, actions: SettingsActions) {
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s, systemDark = false) {
                SettingsScreen(prefs = repo, page = page, onPage = {}, actions = actions)
            }
        }
        rule.waitForIdle()
    }

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun iconStyleRowsApplyAndPersistAndLikeBecomesAStar() {
        val repo = TestSettings.fresh()
        val iconPrefs = android.content.FilePrefsContext(TestSettings.newDir())
        IconStyle.load(iconPrefs)
        show(repo, SettingsPage.TEXT_ICONS, SettingsActions(iconPrefs = iconPrefs))
        assertTrue("fill row", shown(tr(R.string.icon_style)))
        assertTrue("weight row", shown(tr(R.string.icon_weight)))
        assertTrue("likes as stars row", shown(tr(R.string.likes_as_stars)))

        // Likes as stars: turns on at once and saves it.
        rule.onNode(isToggleable() and hasText(tr(R.string.likes_as_stars))).performScrollTo().performClick()
        assertTrue(IconStyle.likeStar)
        assertTrue(IconStyle.savedLikeStar(iconPrefs))
        assertEquals("Star", ChromeIcons.Heart.name)

        // Fill: FILLED is the third card.
        rule.onNodeWithText(tr(R.string.icon_style)).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag(SettingsTags.SHEET_OPTION)[2].performClick()
        assertEquals(IconFill.FILLED, IconStyle.fill)
        assertEquals(IconFill.FILLED, IconStyle.savedFill(iconPrefs))
        assertNotSame(
            com.prism.music.ui.theme.PrismIcons.named("Home", false, IconPack.PRISM, fill = IconFill.FILLED),
            com.prism.music.ui.theme.PrismIcons.named("Home", false, IconPack.PRISM, fill = IconFill.OUTLINE),
        )

        // Icon weight: the first line is Thin, rounded ends.
        rule.onNodeWithText(tr(R.string.icon_weight)).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag(SettingsTags.SHEET_OPTION)[0].performClick()
        assertEquals(IconWeight.THIN, IconStyle.weight)
        assertEquals(true, IconStyle.rounded)
        assertEquals(IconWeight.THIN, IconStyle.saved(iconPrefs).first)
    }

    @Test
    fun customFontRowsAreOfferedOnTextAndLyricsPages() {
        val repo = TestSettings.fresh()
        val iconPrefs = android.content.FilePrefsContext(TestSettings.newDir())
        IconStyle.load(iconPrefs)
        show(repo, SettingsPage.TEXT_ICONS, SettingsActions(iconPrefs = iconPrefs))
        assertTrue("app font file row", shown(tr(R.string.use_a_font_from_your_phone)))
    }

    @Test
    fun lyricsFontFileRowIsOffered() {
        val repo = TestSettings.fresh()
        val iconPrefs = android.content.FilePrefsContext(TestSettings.newDir())
        IconStyle.load(iconPrefs)
        show(repo, SettingsPage.LYRICS_SING, SettingsActions(iconPrefs = iconPrefs))
        assertTrue("lyrics font file row", shown(tr(R.string.ls_pick_a_lyrics_font_file)))
    }
}
