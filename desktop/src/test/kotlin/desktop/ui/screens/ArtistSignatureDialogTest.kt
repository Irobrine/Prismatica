package desktop.ui.screens

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import desktop.ui.components.desktopArtistAudience
import desktop.ui.components.desktopArtistFor
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** ArtistSignatureDialog: automatic + every style, samples, selected check and onPick(null|key). */
class ArtistSignatureDialogTest {
    @get:Rule val rule = createComposeRule()

    private fun show(selected: String?, onPick: (String?) -> Unit) {
        rule.setContent {
            PrismDesktopTheme(settings = AppSettings(), systemDark = false) {
                ArtistSignatureDialog(
                    artistId = "UC1",
                    name = "Lumen Bay",
                    genre = "Pop",
                    subscribers = "5M subscribers",
                    selected = selected,
                    onPick = onPick,
                    onDismiss = {},
                )
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun autoIsSelectedByDefaultAndPickingAStyleReportsItsKey() {
        Strings.withLanguage("en") {
            val picked = mutableListOf<String?>()
            show(null) { picked += it }
            rule.onNodeWithTag(ArtistSignatureTags.DIALOG).assertIsDisplayed()
            rule.onNodeWithText(tr(R.string.signature)).assertIsDisplayed()
            val auto = desktopArtistFor("UC1", "Pop", desktopArtistAudience("5M subscribers"))
            rule.onNodeWithText(tr(R.string.automatic, auto.label), substring = true, ignoreCase = true).assertIsDisplayed()
            rule.onNodeWithTag(ArtistSignatureTags.AUTO).assertIsSelected()
            // Standard is the first style in ArtistTypography.all and visible beside Automatic.
            rule.onNodeWithTag(ArtistSignatureTags.style("standard")).performClick()
            assertEquals(listOf("standard"), picked)
        }
    }

    @Test
    fun selectedStyleIsMarkedAndClickingReportsItsKey() {
        Strings.withLanguage("en") {
            val picked = mutableListOf<String?>()
            show("serif") { picked += it }
            rule.onNodeWithTag(ArtistSignatureTags.LIST).performScrollToNode(hasTestTag(ArtistSignatureTags.style("serif")))
            rule.onNodeWithTag(ArtistSignatureTags.style("serif")).assertIsSelected()
            rule.onNodeWithTag(ArtistSignatureTags.style("serif")).performClick()
            assertEquals(listOf("serif"), picked)
        }
    }
}
