package desktop.ui.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.Strings
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.PlayerButton
import com.prism.music.data.prefs.ThemeMode
import desktop.player.PlayerState
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.screens.FullPlayerView
import desktop.ui.state.FullPlayerTab
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Speed & pitch dialog, the row's Speed button (only with actions), and the episode capsule/menu branch. */
@OptIn(ExperimentalTestApi::class)
class SpeedPitchUiTest {
    @get:Rule val rule = createComposeRule()

    private fun exists(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun speedDialogPresetsClampRoundAndOnlySavesChangedDefaults() {
        Strings.withLanguage("en") {
            var speed by mutableStateOf(1f)
            var pitch by mutableStateOf(0)
            val defaults = mutableListOf<Pair<Float, Int>>()
            rule.setContent {
                PrismDesktopTheme(darkTheme = true) {
                    SpeedPitchDialog(
                        speed, pitch, defaultSpeed = 1f, defaultPitch = 0,
                        onSpeed = { speed = speedStep(it) }, onPitch = { pitch = it },
                        onUseAsDefault = { s, p -> defaults += s to p }, onDismiss = {},
                    )
                }
            }
            rule.waitForIdle()
            assertEquals(1.05f, speedStep(1.03f), 0.001f)
            assertEquals(0.75f, speedStep(0.74f), 0.001f)
            assertEquals(2f, speedStep(4f), 0.001f)
            assertEquals(0.5f, speedStep(0.1f), 0.001f)

            rule.onNodeWithTag(SpeedPitchTags.DEFAULT).assertIsNotEnabled()
            rule.onNodeWithTag(SpeedPitchTags.preset("slowed")).performClick()
            rule.waitForIdle()
            assertEquals(0.85f, speed, 0.001f)
            assertEquals(-3, pitch)
            rule.onNodeWithTag(SpeedPitchTags.SPEED_VALUE).assertTextEquals("0.85×")
            rule.onNodeWithTag(SpeedPitchTags.PITCH_VALUE).assertTextEquals("−3")
            rule.onNodeWithTag(SpeedPitchTags.DEFAULT).performClick()
            rule.waitForIdle()
            assertEquals(listOf(0.85f to -3), defaults)

            rule.onNodeWithTag(SpeedPitchTags.preset("sped_up")).performClick()
            rule.waitForIdle()
            assertEquals(1.25f, speed, 0.001f)
            assertEquals(4, pitch)
            rule.onNodeWithTag(SpeedPitchTags.preset("a_little_faster")).performClick()
            rule.waitForIdle()
            assertEquals(1.1f, speed, 0.001f)
            assertEquals(0, pitch)
            rule.onNodeWithTag(SpeedPitchTags.preset("as_recorded")).performClick()
            rule.waitForIdle()
            assertEquals(1f, speed, 0.001f)
            assertEquals(0, pitch)
            rule.onNodeWithTag(SpeedPitchTags.DEFAULT).assertIsNotEnabled()
        }
    }

    private fun speedSettings() = AppSettings().copy(themeMode = ThemeMode.DARK).let {
        it.copy(player = it.player.copy(buttons = listOf(PlayerButton.SPEED, PlayerButton.QUEUE, PlayerButton.LYRICS)))
    }

    @Test fun theSpeedButtonRendersOnlyWithSpeedActionsAndOpensTheDialog() {
        Strings.withLanguage("en") {
            val s = speedSettings()
            val state = PlayerState(
                queue = listOf(PlayerTestKit.songA), index = 0, playing = false, durationMs = 200_000L,
                musicSpeed = 1.25f, musicPitch = 4,
            )
            var speed by mutableStateOf(1.25f)
            var pitch by mutableStateOf(4)
            var showExtras by mutableStateOf(false)
            val actions = PlayerSpeedActions(
                setMusicSpeed = { speed = it },
                setMusicPitch = { pitch = it },
                setEpisodeSpeed = {},
                setMusicDefaults = { _, _ -> },
                defaults = { 1f to 0 },
            )
            rule.setContent {
                CompositionLocalProvider(LocalDesktopImageLoader provides PlayerTestKit.imageLoader()) {
                    PrismDesktopTheme(settings = s, systemDark = true) {
                        FullPlayerView(
                            state = state.copy(musicSpeed = speed, musicPitch = pitch), liked = false,
                            activeTab = FullPlayerTab.UP_NEXT, onSelectTab = {}, onClose = {},
                            onToggleLike = {}, onToggleShuffle = {}, onPrevious = {}, onTogglePlay = {}, onNext = {},
                            onSeek = {}, onSkipTo = {}, onRemoveAt = {}, onMove = { _, _ -> },
                            playerExtras = if (showExtras) PlayerExtras(speed = actions) else null,
                        )
                    }
                }
            }
            rule.waitForIdle()
            assertFalse("no Speed button without speed actions", exists("full_player_button_speed"))
            showExtras = true
            rule.waitForIdle()
            assertTrue("Speed button shown with speed actions", exists("full_player_button_speed"))
            rule.onNodeWithTag("full_player_button_speed", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            assertTrue(exists(SpeedPitchTags.DIALOG))
            assertEquals(1.25f, speed)
            assertEquals(4, pitch)
        }
    }

    @Test fun episodeCapsuleCyclesSpeedAndQueuesAndMenuCyclesInsteadOfSheet() {
        Strings.withLanguage("en") {
            val episode = Song("ep-1", "Made-up Episode", listOf(ArtistRef("Made-up Host")), durationSec = 300, isEpisode = true)
            var state by mutableStateOf(PlayerState(
                queue = listOf(episode), index = 0, playing = false, durationMs = 300_000L, episodeSpeed = 1f,
            ))
            var tab by mutableStateOf(FullPlayerTab.ABOUT)
            val actions = PlayerSpeedActions(
                setMusicSpeed = {}, setMusicPitch = {}, setEpisodeSpeed = { state = state.copy(episodeSpeed = it) },
            )
            rule.setContent {
                CompositionLocalProvider(LocalDesktopImageLoader provides PlayerTestKit.imageLoader()) {
                    PrismDesktopTheme(settings = AppSettings().copy(themeMode = ThemeMode.DARK), systemDark = true) {
                        FullPlayerView(
                            state = state, liked = false, activeTab = tab, onSelectTab = { tab = it }, onClose = {},
                            onToggleLike = {}, onToggleShuffle = {}, onPrevious = {}, onTogglePlay = {}, onNext = {},
                            onSeek = {}, onSkipTo = {}, onRemoveAt = {}, onMove = { _, _ -> },
                            onAddToPlaylist = {}, playerExtras = PlayerExtras(speed = actions),
                        )
                    }
                }
            }
            rule.waitForIdle()
            assertTrue("episode capsule shown", exists("full_player_episode_capsule"))
            rule.onNodeWithTag("full_player_episode_speed", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            assertEquals(1.25f, state.episodeSpeed)
            rule.onNodeWithTag("full_player_episode_speed", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            assertEquals(1.5f, state.episodeSpeed)
            assertEquals(FullPlayerTab.ABOUT, tab)
            rule.onNodeWithTag("full_player_episode_queue", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            assertEquals("queue opens Up next", FullPlayerTab.UP_NEXT, tab)

            rule.onNodeWithTag("full_player_menu", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            assertFalse("episode menu has no song-only add to playlist", exists("player_menu_add_to_playlist"))
            assertTrue("episode menu has its speed", exists("player_menu_speed_pitch"))
            assertTrue(exists("player_menu_stats"))
            rule.onNodeWithTag("player_menu_speed_pitch", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            assertEquals("the episode menu cycles speed", 1.75f, state.episodeSpeed)
            assertFalse("no Speed & pitch sheet for an episode", exists(SpeedPitchTags.DIALOG))
        }
    }
}
