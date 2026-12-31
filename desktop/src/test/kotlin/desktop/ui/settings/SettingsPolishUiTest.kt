package desktop.ui.settings

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.prefs.VolumeControl
import com.prism.music.tr
import desktop.test.TestSettings
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Wave 4 polish: the settings root with no page selected and the truthful desktop volume row. */
class SettingsPolishUiTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun settingsRootWithNoPageShowsTheEmptyRootNotLooks() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            rule.setContent {
                val s by repo.flow.collectAsState()
                PrismDesktopTheme(settings = s) {
                    SettingsScreen(prefs = repo, page = null, onPage = {})
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag("settings_root_empty").assertIsDisplayed()
            rule.onNodeWithText(tr(R.string.d_settings_choose_page)).assertIsDisplayed()
            rule.onNodeWithTag(SettingsScreenTags.PAGE_TITLE).assertDoesNotExist()
            // The root sidebar itself is still there (entries can be clicked).
            rule.onNodeWithTag(SettingsScreenTags.ROOT).assertIsDisplayed()
        }
    }

    @Test
    fun volumeRowShowsEffectivePrismChoiceAndExplainsStoredPhoneDefault() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            runBlocking {
                // The volume row shows when the volume bar is not hidden (a fresh phone default hides it).
                repo.setHideVolumeBar(false)
                repo.setAppVolume(0.5f)
                repo.setVolumeControl(VolumeControl.PHONE)
                withTimeout(5_000) {
                    repo.flow.first { !it.hideVolumeBar && it.appVolume == 0.5f && it.volumeControl == VolumeControl.PHONE }
                }
            }
            assertEquals(VolumeControl.PHONE, repo.current.volumeControl)
            assertTrue(tr(R.string.d_volume_control_phone_stored).contains("Prism", ignoreCase = true))
            rule.setContent {
                val s by repo.flow.collectAsState()
                PrismDesktopTheme(settings = s) {
                    SettingsScreen(prefs = repo, page = SettingsPage.PLAYER, onPage = {})
                }
            }
            rule.waitForIdle()
            rule.onNodeWithText(tr(R.string.the_volume_slider_changes)).performScrollTo().assertIsDisplayed()
            rule.onAllNodes(hasText(tr(R.string.prism_s_own_volume)) and hasClickAction())[0].performScrollTo().performClick()
            val deadline = System.currentTimeMillis() + 5_000
            while (repo.current.volumeControl != VolumeControl.PRISM && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(VolumeControl.PRISM, repo.current.volumeControl)
        }
    }
}
