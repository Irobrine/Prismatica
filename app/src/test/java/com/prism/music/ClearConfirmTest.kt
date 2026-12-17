package com.prism.music

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.screens.settings.ClearRow
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** I220 (#757): Downloads & data's Clear rows ask first. Cancel keeps the data; only Clear removes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class ClearConfirmTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @org.junit.After fun close() = made.closeAfterTest()

    private var cleared = 0

    private fun show(delaySeconds: Int = 0) {
        compose.setContent {
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c) {
                    ClearRow(
                        "Clear Smart Downloads",
                        value = "5 MB used",
                        info = null,
                        what = "This removes the songs it saved ahead.",
                        confirmDelaySeconds = delaySeconds,
                    ) { cleared++ }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test fun aTapOpensTheConfirmAndClearsNothingYet() {
        show()
        compose.onNodeWithText("Clear Smart Downloads").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("This removes the songs it saved ahead.").assertExists()
        assertEquals(0, cleared)
    }

    @Test fun cancelKeepsTheData() {
        show()
        compose.onNodeWithText("Clear Smart Downloads").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("This removes the songs it saved ahead.").assertDoesNotExist()
        assertEquals(0, cleared)
    }

    @Test fun confirmClears() {
        show()
        compose.onNodeWithText("Clear Smart Downloads").performClick()
        compose.onNodeWithText("Clear").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("This removes the songs it saved ahead.").assertDoesNotExist()
        assertEquals(1, cleared)
    }

    @Test fun delayedConfirmWaitsFiveSecondsBeforeEnablingClear() {
        show(delaySeconds = 5)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Clear Smart Downloads").performClick()
        repeat(3) {
            compose.mainClock.advanceTimeBy(50L)
            compose.waitForIdle()
        }

        compose.onNodeWithText("This removes the songs it saved ahead.").assertExists()
        compose.onNodeWithText("Clear (5s)").assertIsNotEnabled()
        compose.onNodeWithText("Clear (5s)").performClick()
        repeat(2) {
            compose.mainClock.advanceTimeBy(50L)
            compose.waitForIdle()
        }
        assertEquals(0, cleared)

        compose.mainClock.advanceTimeBy(4_000L)
        compose.waitForIdle()
        compose.onNodeWithText("Clear (1s)").assertIsNotEnabled()
        assertEquals(0, cleared)

        compose.mainClock.advanceTimeBy(1_000L)
        compose.waitForIdle()
        compose.onNodeWithText("Clear").assertIsEnabled()
        compose.onNodeWithText("Clear").performClick()
        repeat(2) {
            compose.mainClock.advanceTimeBy(50L)
            compose.waitForIdle()
        }
        assertEquals(1, cleared)
    }
}
