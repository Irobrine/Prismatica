package desktop.ui.screens

import android.content.FilePrefsContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.data.foryou.Excluded
import com.prism.music.data.foryou.Exclusions
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Settings → Exclusions on the desktop: the three sections, their empty states and Bring back. */
class ExclusionsUiTest {
    @get:Rule val rule = createComposeRule()

    private fun newExclusions(): Exclusions =
        Exclusions(FilePrefsContext.shared(File(Files.createTempDirectory("exclusions-ui-").toFile(), "prefs")))

    @Test fun sectionsShowItemsAndBringBackRemovesThem() {
        val exclusions = newExclusions()
        exclusions.setArtist(Excluded("ar1", "Loud Artist"), true)
        exclusions.setPlaylist(Excluded("pl1", "Sleep Sounds"), true)
        exclusions.setSong(Excluded("sg1", "Noisy Song"), true)
        var back = 0
        rule.setContent { PrismDesktopTheme { ExclusionsPage(exclusions, onBack = { back++ }) } }
        rule.waitForIdle()

        rule.onNodeWithTag(ExclusionsTags.SCREEN).assertIsDisplayed()
        rule.onNodeWithTag(ExclusionsTags.section("artists")).assertIsDisplayed()
        rule.onNodeWithTag(ExclusionsTags.row("artists", "ar1")).assertIsDisplayed()
        rule.onNodeWithTag(ExclusionsTags.row("playlists", "pl1")).assertIsDisplayed()
        rule.onNodeWithTag(ExclusionsTags.row("songs", "sg1")).assertIsDisplayed()

        rule.onNodeWithTag(ExclusionsTags.bringBack("artists", "ar1")).performClick()
        rule.waitUntil(5_000) { exclusions.artists.value.isEmpty() }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag(ExclusionsTags.empty("artists")).fetchSemanticsNodes().isNotEmpty())

        rule.onNodeWithTag(ExclusionsTags.bringBack("playlists", "pl1")).performScrollTo().performClick()
        rule.waitUntil(5_000) { exclusions.playlists.value.isEmpty() }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag(ExclusionsTags.empty("playlists")).fetchSemanticsNodes().isNotEmpty())

        rule.onNodeWithTag(ExclusionsTags.bringBack("songs", "sg1")).performScrollTo().performClick()
        rule.waitUntil(5_000) { exclusions.songs.value.isEmpty() }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag(ExclusionsTags.empty("songs")).fetchSemanticsNodes().isNotEmpty())

        rule.onNodeWithTag(ExclusionsTags.BACK).performClick()
        assertEquals(1, back)
    }

    @Test fun emptySectionsShowNone() {
        val exclusions = newExclusions()
        rule.setContent { PrismDesktopTheme { ExclusionsPage(exclusions) } }
        rule.waitForIdle()
        listOf("artists", "playlists", "songs").forEach { key ->
            assertTrue(key, rule.onAllNodesWithTag(ExclusionsTags.empty(key)).fetchSemanticsNodes().isNotEmpty())
        }
        // Without onBack no back button is drawn.
        assertTrue(rule.onAllNodesWithTag(ExclusionsTags.BACK).fetchSemanticsNodes().isEmpty())
    }
}
