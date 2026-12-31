package desktop.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.theme.LocalContainer
import desktop.test.TestSettings
import desktop.ui.settings.SettingsActions
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.SettingsScreen
import desktop.ui.settings.pages.Loudness
import desktop.ui.settings.pages.SoundQualityTags
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Sound & quality's normalization rows: the plain captions and LUFS levels, and "Measure songs now" leading to
 * Scans → Loudness when the Scans page is available (hidden otherwise).
 */
@OptIn(ExperimentalTestApi::class)
class NormalizationSoundQualityUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun loudnessCaptionsArePlainAndTheLufsLevelsAreShown() {
        val detail = Loudness.detail(-14)
        assertFalse("no leading comma/space: '$detail'", detail.startsWith(",") || detail.startsWith(" "))
        val expected = tr(R.string.like_spotify_and_youtube).trimStart { !it.isLetterOrDigit() }.replaceFirstChar { it.uppercase() }
        assertEquals("detail is the plain caption: $detail", expected, detail)
        assertEquals(tr(R.string.as_each_song_was_mastered), Loudness.detail(Loudness.OFF))
        assertEquals("", Loudness.detail(-19))
        val levels = Loudness.levels()
        assertTrue("levels list LUFS figures: $levels", levels.contains("-14 LUFS") && levels.contains("-23 LUFS") && levels.contains("-8 LUFS"))
    }

    private fun show(actions: SettingsActions) {
        val repo = TestSettings.fresh()
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s, systemDark = true) {
                CompositionLocalProvider(LocalContainer provides remember { AppContainer() }) {
                    SettingsScreen(repo, SettingsPage.SOUND_QUALITY, {}, actions = actions)
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun measureSongsNowOpensScansLoudnessWhenAvailable() {
        val opened = ArrayList<String?>()
        show(SettingsActions(openScans = { opened += it }))
        rule.onNodeWithTag(SoundQualityTags.MEASURE_NOW).performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(listOf(tr(R.string.loudness)), opened)
    }

    @Test fun measureSongsNowIsHiddenWithoutAScansPage() {
        show(SettingsActions())
        rule.onNodeWithTag(SoundQualityTags.MEASURE_NOW).assertDoesNotExist()
    }
}
