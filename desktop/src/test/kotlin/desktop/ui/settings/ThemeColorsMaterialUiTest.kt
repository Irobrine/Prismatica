package desktop.ui.settings

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.R
import com.prism.music.data.looks.LookStore
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ColorSource
import com.prism.music.data.prefs.DesignLanguage
import com.prism.music.data.prefs.MaterialPalette
import com.prism.music.data.prefs.SchemeFamily
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.tr
import com.prism.music.ui.screens.settings.SettingsTags
import desktop.test.TestSettings
import desktop.ui.settings.pages.LooksTags
import desktop.ui.settings.pages.ThemeColorsPage
import desktop.ui.settings.pages.themeColorsValue
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Theme & colors' branch controls: color schemes, design language, Material You palette, reset and summaries. */
class ThemeColorsMaterialUiTest {
    @get:Rule val rule = createComposeRule()

    private fun SettingsRepository.flush() = runBlocking { editNow { } }
    private fun SettingsRepository.readsBack(ok: (AppSettings) -> Boolean) = runBlocking { withTimeout(5_000) { flow.first(ok) } }
    private fun SettingsRepository.awaitStored(vararg keys: String) = runBlocking {
        withTimeout(5_000) {
            prefsNow.first { p -> keys.all { k -> p.asMap().keys.any { it.name == k } } }
        }
    }

    private fun show(repo: SettingsRepository, start: SettingsPage, looks: LookStore? = null, actions: SettingsActions = SettingsActions()) {
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s, systemDark = false) {
                SettingsScreen(prefs = repo, page = start, onPage = {}, looks = looks, actions = actions)
            }
        }
        rule.waitForIdle()
    }

    private fun hasTextOnPage(text: String): Boolean =
        rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun themeColorsShowsSchemeDesignPaletteAndWritesKeys() {
        val repo = TestSettings.fresh()
        val mocha = SchemeFamily.CATPPUCCIN.forMode(true, "mocha")!!
        val frappe = SchemeFamily.CATPPUCCIN.forMode(true, "frappe")!!
        repo.setThemeMode(ThemeMode.DARK)
        repo.flush()
        repo.awaitStored("theme_mode")
        repo.readsBack { it.themeMode == ThemeMode.DARK }
        show(repo, SettingsPage.THEME_COLORS)
        assertTrue("Color scheme row", hasTextOnPage(tr(R.string.color_scheme)))
        assertTrue("Design language row", hasTextOnPage(tr(R.string.design_language)))
        assertTrue("Prism's light group before Material You", hasTextOnPage(tr(R.string.the_light)))

        // Color scheme: Catppuccin is the second family in SchemeFamily.entries.
        rule.onNodeWithText(tr(R.string.color_scheme)).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag(SettingsTags.SHEET_OPTION)[1].performClick()
        rule.waitUntil(5_000) { repo.flow.value.shapes.scheme == SchemeFamily.CATPPUCCIN }
        rule.waitForIdle()
        val afterScheme = repo.readsBack { it.shapes.scheme == SchemeFamily.CATPPUCCIN && it.shapes.schemeVariant.isNotBlank() }
        assertEquals("mocha", afterScheme.shapes.schemeVariant)
        assertEquals(mocha.accent.toInt(), afterScheme.accent)
        assertEquals(ColorSource.CUSTOM, afterScheme.colorSource)
        assertEquals(0, afterScheme.accentLight)
        assertEquals(ThemeMode.DARK, afterScheme.themeMode)

        // Variant row (dark variants of Catppuccin): pick Frappé.
        rule.onAllNodes(hasText("Frappé") and hasClickAction())[0].performScrollTo().performClick()
        rule.waitUntil(5_000) { repo.flow.value.shapes.schemeVariant == "frappe" }
        rule.waitForIdle()
        assertEquals(frappe.accent.toInt(), repo.readsBack { it.shapes.schemeVariant == "frappe" }.accent)

        // Design language: Material You.
        rule.onAllNodes(hasText(tr(R.string.material_you)) and hasClickAction())[0].performScrollTo().performClick()
        rule.waitUntil(5_000) { repo.flow.value.shapes.design == DesignLanguage.MATERIAL_YOU }
        rule.waitForIdle()
        assertEquals(DesignLanguage.MATERIAL_YOU, repo.readsBack { it.shapes.design == DesignLanguage.MATERIAL_YOU }.shapes.design)

        // Material You shows Palette and hides Prism's light, glass and page-tint controls; Contrast stays.
        assertTrue("Palette row under Material You", hasTextOnPage(tr(R.string.palette)))
        assertTrue("The light hidden under Material You", !hasTextOnPage(tr(R.string.tl_preset)))
        assertTrue("Glass hidden under Material You", !hasTextOnPage(tr(R.string.tl_glass_also_on)))
        assertTrue("Page background hidden under Material You", !hasTextOnPage(tr(R.string.page_background)))
        assertTrue("Contrast stays under Material You", hasTextOnPage(tr(R.string.text_contrast)))

        // Palette: TONAL_SPOT is first, VIBRANT second.
        rule.onNodeWithText(tr(R.string.palette)).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onAllNodesWithTag(SettingsTags.SHEET_OPTION)[1].performClick()
        rule.waitUntil(5_000) { repo.flow.value.shapes.palette == MaterialPalette.VIBRANT }
        rule.waitForIdle()
        assertEquals(MaterialPalette.VIBRANT, repo.readsBack { it.shapes.palette == MaterialPalette.VIBRANT }.shapes.palette)
    }

    @Test
    fun resetThisPageListsAndResetsNewThemingKeys() {
        val repo = TestSettings.fresh()
        val mocha = SchemeFamily.CATPPUCCIN.forMode(true, "mocha")!!
        repo.setThemeMode(ThemeMode.DARK)
        repo.setScheme(SchemeFamily.CATPPUCCIN, mocha)
        repo.setDesignLanguage(DesignLanguage.MATERIAL_YOU)
        repo.setMaterialPalette(MaterialPalette.VIBRANT)
        repo.flush()
        repo.awaitStored("scheme_family", "design_language", "material_palette")
        repo.readsBack { it.shapes.design == DesignLanguage.MATERIAL_YOU && it.shapes.scheme == SchemeFamily.CATPPUCCIN }
        show(repo, SettingsPage.THEME_COLORS)
        rule.onNodeWithTag(SettingsScreenTags.RESET).performClick()
        rule.waitForIdle()
        assertTrue(
            "reset dialog lists Color scheme",
            rule.onAllNodes(hasText("· " + tr(R.string.color_scheme), substring = true)).fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "reset dialog lists Design language",
            rule.onAllNodes(hasText("· " + tr(R.string.design_language), substring = true)).fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "reset dialog lists Palette",
            rule.onAllNodes(hasText("· " + tr(R.string.palette), substring = true)).fetchSemanticsNodes().isNotEmpty(),
        )
        rule.onNodeWithTag(SettingsScreenTags.RESET_CONFIRM).performClick()
        rule.waitUntil(5_000) {
            repo.flow.value.shapes.scheme == SchemeFamily.PRISM &&
                repo.flow.value.shapes.design == DesignLanguage.PRISM &&
                repo.flow.value.shapes.palette == MaterialPalette.TONAL_SPOT
        }
        rule.waitForIdle()
        val back = repo.readsBack { it.shapes.scheme == SchemeFamily.PRISM && it.shapes.design == DesignLanguage.PRISM }
        assertTrue("variant reset", back.shapes.schemeVariant.isBlank())
        assertEquals(MaterialPalette.TONAL_SPOT, back.shapes.palette)
    }

    @Test
    fun rootSummaryAndSearchFindNewRows() {
        val repo = TestSettings.fresh()
        val mocha = SchemeFamily.CATPPUCCIN.forMode(true, "mocha")!!
        repo.setThemeMode(ThemeMode.DARK)
        repo.setPureBlack(true)
        repo.setScheme(SchemeFamily.CATPPUCCIN, mocha)
        repo.setDesignLanguage(DesignLanguage.MATERIAL_YOU)
        repo.setMaterialPalette(MaterialPalette.VIBRANT)
        repo.flush()
        val s = repo.readsBack { it.shapes.design == DesignLanguage.MATERIAL_YOU && it.shapes.scheme == SchemeFamily.CATPPUCCIN && it.pureBlack }
        val line = themeColorsValue(s, true)
        assertTrue("scheme in root line: $line", line.contains("Catppuccin · Mocha"))
        assertTrue("design language in root line: $line", line.contains(tr(R.string.material_you)))
        assertTrue("theme in root line: $line", line.contains(tr(R.string.black)))
        assertEquals(line, ThemeColorsPage.value(s))
        assertTrue(SettingsSearch.find("color scheme").any { it.page == SettingsPage.THEME_COLORS })
        assertTrue(SettingsSearch.find("design language").any { it.page == SettingsPage.THEME_COLORS })
        assertTrue(SettingsSearch.find("palette").any { it.page == SettingsPage.THEME_COLORS })
    }

    @Test
    fun performanceNoteAppearsAndTurnsPerformanceModeOff() {
        val repo = TestSettings.fresh()
        repo.setPerformanceMode(true)
        repo.flush()
        repo.awaitStored("performance_mode")
        repo.readsBack { it.performanceMode }
        show(repo, SettingsPage.THEME_COLORS)
        assertTrue("performance note shown", hasTextOnPage(tr(R.string.performance_mode_is_on)))
        rule.onNode(isToggleable() and hasText(tr(R.string.performance_mode_is_on))).performScrollTo().performClick()
        rule.waitUntil(5_000) { !repo.flow.value.performanceMode }
        assertEquals(false, repo.readsBack { !it.performanceMode }.performanceMode)
    }

    @Test
    fun builtInMaterialYouLookAppliesMaterialYou() {
        val repo = TestSettings.fresh()
        val looks = LookStore(android.content.FilePrefsContext(TestSettings.newDir()), repo, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        show(repo, SettingsPage.LOOKS, looks)
        rule.onNodeWithTag(LooksTags.card("material-you")).performScrollTo().performClick()
        rule.waitUntil(10_000) {
            repo.flow.value.shapes.design == DesignLanguage.MATERIAL_YOU && repo.flow.value.colorSource == ColorSource.DYNAMIC
        }
        val s = repo.readsBack { it.shapes.design == DesignLanguage.MATERIAL_YOU && it.colorSource == ColorSource.DYNAMIC }
        assertEquals(MaterialPalette.TONAL_SPOT, s.shapes.palette)
    }
}
