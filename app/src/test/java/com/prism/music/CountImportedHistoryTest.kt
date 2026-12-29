package com.prism.music

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.prism.music.data.imports.HistoryImporter
import com.prism.music.data.imports.ImportSource
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.screens.CountThisHistory
import com.prism.music.ui.screens.uncounted
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * I500 (1.9.2): after a history import nothing said that Replay and Rewind count it only once "Count history from" is
 * set, so it looked stuck or lost. It's said at the end of the import now, with the switch there; still off by itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp", application = Application::class)
class CountImportedHistoryTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @After fun close() = made.closeAfterTest()

    private fun stats(stored: Int, alreadyThere: Int = 0) =
        HistoryImporter.Stats(read = stored + alreadyThere, stored = stored, alreadyThere = alreadyThere, prismsOwn = 0, songs = 1, newSongs = 1)

    @Test fun onlyAHistoryThatIsNotCountedIsAskedAbout() {
        assertEquals(ImportSource.SPOTIFY, uncounted(stats(12), ImportSource.SPOTIFY, emptySet()))
        assertEquals(ImportSource.SPOTIFY, uncounted(stats(0, alreadyThere = 12), ImportSource.SPOTIFY, emptySet()))
        assertNull(uncounted(stats(12), ImportSource.SPOTIFY, setOf(ImportSource.SPOTIFY)))
        assertNull("nothing came", uncounted(stats(0), ImportSource.SPOTIFY, emptySet()))
        assertNull("it failed", uncounted(null, ImportSource.SPOTIFY, emptySet()))
    }

    @Test fun theSwitchIsRightThereAndOffUntilTurnedOn() {
        var counted by mutableStateOf(false)
        compose.setContent {
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c) {
                    CountThisHistory(ImportSource.SPOTIFY, counted) { counted = it }
                }
            }
        }
        compose.onNodeWithText(c.app.getString(R.string.imp_count_history_info)).assertIsDisplayed()
        assertEquals(false, counted)
        compose.onNodeWithText(c.app.getString(R.string.imp_count_history_from)).performClick()
        compose.waitForIdle()
        assertEquals(true, counted)
    }
}
