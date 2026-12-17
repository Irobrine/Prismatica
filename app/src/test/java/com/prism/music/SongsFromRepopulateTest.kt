package com.prism.music

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.data.SongsFrom
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.screens.SongsFromSheet
import com.prism.music.ui.theme.PrismTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Songs from picker can repopulate a YouTube playlist's added times, after confirming, and leaves Prism's alone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi", application = android.app.Application::class)
class SongsFromRepopulateTest {
    @get:Rule val compose = createComposeRule()

    @Test fun youtubePlaylistsConfirmBeforeRepopulatingAndPrismListsHaveNoButton() {
        val playlists = listOf(
            PlaylistItem("VLPLtube", "Tube Mix", "12 songs", null),
            PlaylistItem("prism:mine", "Mine", "3 songs", null),
        )
        val repopulated = mutableListOf<String>()
        compose.setContent {
            Sheet(SongsFrom(liked = true, playlists = listOf("prism:mine")), playlists) { repopulated += it }
        }
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithTag("fromRepopulate:VLPLtube").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithTag("fromRepopulate:prism:mine").fetchSemanticsNodes().isEmpty())
        val tickedBefore = compose.onAllNodes(androidx.compose.ui.test.isToggleable()).fetchSemanticsNodes().size

        compose.onNodeWithTag("fromRepopulate:VLPLtube").performClick()
        compose.waitForIdle()
        assertEquals("the action doesn't tick the row", tickedBefore, compose.onAllNodes(androidx.compose.ui.test.isToggleable()).fetchSemanticsNodes().size)
        assertTrue("confirmation is shown", compose.onAllNodesWithTag("confirmRepopulateTimes").fetchSemanticsNodes().isNotEmpty())
        assertTrue("nothing is repopulated before confirming", repopulated.isEmpty())

        compose.onNodeWithTag("confirmRepopulateTimes").performClick()
        compose.waitForIdle()
        assertEquals(listOf("VLPLtube"), repopulated)
    }

    @Composable
    private fun Sheet(current: SongsFrom, playlists: List<PlaylistItem>, onRepopulate: (String) -> Unit) {
        PrismTheme(AppSettings(), artworkColor = null) {
            SongsFromSheet(
                current = current,
                playlists = playlists,
                onDismiss = {},
                onRepopulate = onRepopulate,
                onDone = {},
            )
        }
    }
}
