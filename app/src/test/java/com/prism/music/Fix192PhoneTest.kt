package com.prism.music

import android.app.Application
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.navigation.compose.rememberNavController
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.player.MiniPlayerCard
import com.prism.music.ui.screens.BlendScanScreen
import com.prism.music.ui.screens.SettingsScreen
import com.prism.music.ui.screens.StoredSettings
import com.prism.music.ui.screens.WelcomeScreen
import com.prism.music.ui.screens.settings.SettingsPageContent
import com.prism.music.ui.screens.settings.SettingsPageId
import com.prism.music.ui.screens.settings.SettingsTags
import com.prism.music.ui.screens.settings.playerIndex
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalWindowLayout
import com.prism.music.ui.theme.PrismTheme
import com.prism.music.ui.theme.WindowLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 1.9.2's small old faults on the phone, as they're seen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xhdpi", application = Application::class)
class Fix192PhoneTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @org.junit.After fun close() = made.closeAfterTest()

    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    private fun lightStatusBar(): Boolean {
        val window = compose.activity.window
        return WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars
    }

    /** Previous left of Next in Arabic too: the icons aren't mirrored, so a mirrored row points them inward. */
    @Test fun theMiniPlayersSkipArrowsPointOutwardRightToLeft() {
        val settings = AppSettings(miniPrevButton = true, miniSkipButtons = true)
        compose.setContent {
            PrismTheme(settings, artworkColor = null) {
                CompositionLocalProvider(
                    LocalContainer provides c, LocalAppSettings provides settings, LocalLayoutDirection provides LayoutDirection.Rtl,
                ) {
                    MiniPlayerCard(
                        Song("s", "Halo", listOf(ArtistRef("Band", null))), playing = false, position = mutableStateOf(0L), length = { 1000L },
                        onOpen = {}, onPlayPause = {}, onPrevious = {}, onNext = {}, onGesture = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        fun left(id: Int) = compose.onNodeWithContentDescription(text(id), useUnmergedTree = true).fetchSemanticsNode().positionInRoot.x
        assertTrue(left(R.string.widget_previous) < left(R.string.widget_next))
    }

    @Test fun theWidgetsSkipArrowsPointOutwardRightToLeft() {
        listOf(R.layout.widget_prism, R.layout.widget_apple, R.layout.widget_spotify, R.layout.widget_strip, R.layout.widget_ytmusic).forEach { layout ->
            val host = FrameLayout(compose.activity).apply { layoutDirection = View.LAYOUT_DIRECTION_RTL }
            val v = compose.activity.layoutInflater.inflate(layout, host, false)
            host.addView(v)
            compose.runOnUiThread {
                compose.activity.setContentView(host, ViewGroup.LayoutParams(800, 400))
            }
            compose.waitForIdle()
            fun left(id: Int) = IntArray(2).also { v.findViewById<View>(id).getLocationOnScreen(it) }[0]
            val prev = left(R.id.widget_prev)
            val next = left(R.id.widget_next)
            assertTrue("${compose.activity.resources.getResourceEntryName(layout)}: previous at $prev, next at $next", prev < next)
        }
    }

    /** The welcome page is dark in the light theme too: light status bar icons on it. */
    @Test fun theWelcomePageAsksForLightStatusBarIcons() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            PrismTheme(AppSettings(themeMode = ThemeMode.LIGHT), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c) { WelcomeScreen({}, {}, {}) }
            }
        }
        compose.mainClock.advanceTimeBy(500)
        assertEquals(false, lightStatusBar())
    }

    /** Refused for good (Android answers at once, without asking): the button opens Prism's page in its settings. */
    @Test fun allowTheCameraOpensTheSettingsWhenAndroidNoLongerAsks() {
        val refuses = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                dispatchResult(requestCode, false as O)
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = refuses }
        compose.setContent {
            val nav = Navigator(rememberNavController(), {})
            PrismTheme(AppSettings(themeMode = ThemeMode.LIGHT), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav, LocalActivityResultRegistryOwner provides owner) {
                    BlendScanScreen(onCode = {})
                }
            }
        }
        compose.waitForIdle()
        assertEquals("the scan page is dark: light status bar icons", false, lightStatusBar())
        // The page asking by itself never leaves Prism.
        assertEquals(null, shadowOf(compose.activity).nextStartedActivity)
        compose.onNodeWithText(text(R.string.allow_the_camera)).performClick()
        compose.waitForIdle()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(compose.activity).nextStartedActivity?.action)
    }

    /** The find a tap on "warm" (a setting inside the Canvas sheet) really opens Player with. */
    private fun warmFind(): String {
        val entry = playerIndex.first { it.title == text(R.string.canvas_moves_warm) }
        val find = Uri.parse(entry.opens).getQueryParameter("find")!!
        assertTrue(find, find.endsWith("\u001f" + text(R.string.canvas)))
        return find
    }

    private fun sheets() = compose.onAllNodes(hasTestTag(SettingsTags.SHEET)).fetchSemanticsNodes().size

    private fun closeSheet() {
        compose.onNodeWithTag(SettingsTags.SHEET).performTouchInput { swipeDown() }
        compose.waitUntil(10_000) { sheets() == 0 }
    }

    /** The real page with the real find: at Cover, its Canvas sheet open, and only the first time. */
    @Test fun aSearchResultInsideTheCanvasSheetOpensIt() {
        val find = warmFind()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                    StoredSettings { SettingsPageContent(SettingsPageId.PLAYER, 0.dp, find) }
                }
            }
        }
        compose.waitUntil(10_000) { sheets() == 1 }
        compose.onNodeWithText(text(R.string.canvas_loops_from_videos)).assertExists()
        closeSheet()
        compose.onNode(hasText(text(R.string.cover)) and isHeading()).assertIsDisplayed()
        // The page built again from its saved state: the phone turned, or gone elsewhere and back.
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        assertEquals(0, sheets())
    }

    /** Beside the list on a wide window, narrowed and widened again: the page is new, the sheet stays closed. */
    @Test @Config(qualifiers = "w900dp-h915dp-xhdpi") fun turningAWideWindowDoesNotOpenTheSheetAgain() {
        val title = text(R.string.canvas_moves_warm)
        var window by mutableStateOf(WindowLayout(900, 915, false))
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav, LocalWindowLayout provides window) {
                    SettingsScreen(0.dp)
                }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput(title)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(title) and hasSetTextAction().not()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText(title) and hasSetTextAction().not()).performClick()
        compose.waitUntil(10_000) { sheets() == 1 }
        closeSheet()
        // The same result once more: the sheet opens again.
        compose.onNode(hasText(title) and hasSetTextAction().not()).performClick()
        compose.waitUntil(10_000) { sheets() == 1 }
        closeSheet()
        window = WindowLayout(400, 915, false)
        compose.waitForIdle()
        window = WindowLayout(900, 915, false)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        assertEquals(0, sheets())
    }
}
