package com.prism.music

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.SettingsIndex
import com.prism.music.ui.screens.settings.SettingsRootContent
import com.prism.music.ui.screens.settings.SettingsSearchOverlay
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Settings search owns Back while its query is present; the overlay clears before it closes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class SettingsSearchBackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val container by made
    @After fun close() = made.closeAfterTest()

    private val settings = AppSettings(themeMode = ThemeMode.LIGHT, reduceMotion = true)
    private val query = "playback"
    private lateinit var unfocusRequester: FocusRequester

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun unfocus() {
        compose.runOnUiThread { unfocusRequester.requestFocus() }
        compose.waitForIdle()
    }

    private fun show(content: @Composable () -> Unit) {
        // No app container or network: only the search index and the real Settings composables.
        Strings.resources = RuntimeEnvironment.getApplication().resources
        SettingsIndex.prepare()
        compose.setContent {
            unfocusRequester = remember { FocusRequester() }
            val navigator = Navigator(rememberNavController(), openPlayer = {})
            CompositionLocalProvider(LocalContainer provides container, LocalNavigator provides navigator) {
                PrismTheme(settings, artworkColor = null) {
                    Box(Modifier.size(1.dp).focusRequester(unfocusRequester).focusable())
                    content()
                }
            }
        }
        compose.waitForIdle()
    }

    private fun typeQueryAndUnfocus() {
        compose.onNode(hasSetTextAction()).performTextInput(query)
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertTextEquals(query)
        unfocus()
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
    }

    @Test fun overlayFirstBackClearsQueryAndSecondBackCloses() {
        var closes = 0
        show { SettingsSearchOverlay(0.dp) { closes++ } }

        typeQueryAndUnfocus()
        back()

        assertEquals("the first Back only clears search", 0, closes)
        compose.onNode(hasSetTextAction()).assertTextEquals("")
        compose.onNode(hasSetTextAction()).assertIsNotFocused()

        back()
        assertEquals("the next Back closes the overlay", 1, closes)
    }

    @Test fun overlayEmptyQueryBackClosesOnceUnfocused() {
        var closes = 0
        show { SettingsSearchOverlay(0.dp) { closes++ } }

        // An empty but focused field has no owner handler; deselection models putting the keyboard away first.
        unfocus()
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
        back()

        assertEquals(1, closes)
    }

    @Test fun rootBackClearsQueryBeforeTheFallback() {
        var fallbackCalls = 0
        show {
            // Registered first: the root's owner handler, registered outside its LazyColumn, must cover this.
            BackHandler { fallbackCalls++ }
            SettingsRootContent(
                bottomPadding = 0.dp,
                settings = settings,
                dark = false,
                showBack = false,
                selected = null,
                account = {},
                onPerformance = {},
                onOpen = { _, _ -> },
                onRoute = {},
            )
        }

        typeQueryAndUnfocus()
        back()

        assertEquals(0, fallbackCalls)
        compose.onNode(hasSetTextAction()).assertTextEquals("")
        compose.onNode(hasSetTextAction()).assertIsNotFocused()

        back()
        assertEquals("only the second Back reaches the older fallback", 1, fallbackCalls)
    }
}
