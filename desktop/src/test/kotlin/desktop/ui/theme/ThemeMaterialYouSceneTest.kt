package desktop.ui.theme

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.DesignLanguage
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.ui.components.LocalFrosted
import com.prism.music.ui.theme.Backdrop
import com.prism.music.ui.theme.BackdropScreen
import com.prism.music.ui.theme.LocalHazeState
import desktop.ui.shared.DesktopScreenBackdrop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Material You's flat page surfaces: no frosted pages/glass copying, and solid pages keep its tonal roles. */
class ThemeMaterialYouSceneTest {
    @get:Rule val rule = createComposeRule()

    private fun settings(design: DesignLanguage, backdrops: Map<String, String> = emptyMap()) =
        AppSettings().copy(
            themeMode = ThemeMode.LIGHT, liquidGlass = true, frostedGlass = false, frostedPages = true,
            backdrops = backdrops,
            shapes = AppSettings().shapes.copy(design = design),
        )

    @Test
    fun materialYouDisablesFrostedPagesAndGlassSourcing() {
        val backdrops = mapOf(BackdropScreen.HOME.name to Backdrop.AURORA.name)
        val state = mutableStateOf(settings(DesignLanguage.PRISM, backdrops))
        var frosted = false
        var haze = false
        rule.setContent {
            PrismDesktopTheme(settings = state.value, systemDark = false) {
                DesktopScreenBackdrop(BackdropScreen.HOME, Modifier.fillMaxSize()) {
                    frosted = LocalFrosted.current
                    haze = LocalHazeState.current != null
                }
            }
        }
        rule.waitForIdle()
        assertTrue("Prism draws its frosted page panels over a background", frosted)
        assertTrue("Prism's glass copies the page background", haze)

        state.value = settings(DesignLanguage.MATERIAL_YOU, backdrops)
        rule.waitForIdle()
        assertFalse("Material You's pages are flat, never frosted", frosted)
        assertFalse("Material You has no glass copying the page", haze)
    }

    @Test
    fun solidColorPageKeepsMaterialYouRoles() {
        val solid = 0xFF102030.toInt()
        val s = settings(DesignLanguage.MATERIAL_YOU, mapOf(BackdropScreen.HOME.name to Backdrop.colorValue(solid)))
        var colors: PrismDesktopColors? = null
        var scheme: androidx.compose.material3.ColorScheme? = null
        var contentInk: Color? = null
        rule.setContent {
            PrismDesktopTheme(settings = s, systemDark = false) {
                DesktopScreenBackdrop(BackdropScreen.HOME, Modifier.fillMaxSize()) {
                    colors = PrismDesktopTheme.colors
                    scheme = MaterialTheme.colorScheme
                    contentInk = androidx.compose.material3.LocalContentColor.current
                }
            }
        }
        rule.waitForIdle()
        val c = colors!!
        val sc = scheme!!
        assertEquals(Color(solid), sc.background)
        // Still Material You: roles (not Prism's translucent ink) and the page's readable ink.
        assertEquals(sc.onSurfaceVariant, c.navText)
        assertEquals(sc.secondaryContainer, c.chipActiveBg)
        assertEquals(sc.onSecondaryContainer, c.chipActiveText)
        assertEquals(sc.primary, c.likeActive)
        assertEquals(sc.onBackground, contentInk)
        assertNotNull(c.material)
    }
}
