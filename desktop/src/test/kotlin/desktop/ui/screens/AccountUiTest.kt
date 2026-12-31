package desktop.ui.screens

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.trp
import desktop.data.PrismAccount
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO

/** The desktop Prism Account screen: making one, stats, library copy, clearing kept copies and removing it. */
class AccountUiTest {
    @get:Rule val rule = createComposeRule()

    private fun newDir(): File = Files.createTempDirectory("account-ui-").toFile()

    private fun png(dir: File): File {
        val img = BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color.RED
            g.fillRect(0, 0, 400, 300)
        } finally {
            g.dispose()
        }
        return File(dir, "pick.png").also { ImageIO.write(img, "png", it) }
    }

    @Test fun onboardingMakesAnAccountWithThePickedAvatar() {
        val dir = newDir()
        val account = PrismAccount(dir)
        var done = 0
        val messages = ArrayList<String>()
        rule.setContent {
            PrismDesktopTheme {
                PrismAccountScreen(
                    account = account, onboarding = true, onDone = { done++ },
                    onMessage = { messages += it },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(AccountTags.NAME).performTextInput("Luna")
        rule.onNodeWithTag(AccountTags.avatar("ring")).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(AccountTags.SAVE).performClick()
        rule.waitUntil(5_000) { done == 1 && account.profile.value?.name == "Luna" && account.profile.value?.avatar == "ring" }
        assertTrue(messages.contains(tr(R.string.your_prism_account_is_ready)))
        assertEquals(0L, account.profile.value?.picture)
    }

    @Test fun onboardingSkipFinishesWithoutAnAccount() {
        val dir = newDir()
        val account = PrismAccount(dir)
        var done = 0
        rule.setContent {
            PrismDesktopTheme {
                PrismAccountScreen(account = account, onboarding = true, onDone = { done++ }, onMessage = {})
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(AccountTags.SKIP).performClick()
        rule.waitUntil(5_000) { done == 1 }
        assertNull(account.profile.value)
    }

    @Test fun aPicturePickedBeforeTheAccountIsMadeWaitsAndIsApplied() {
        val dir = newDir()
        val account = PrismAccount(dir)
        val pick = png(dir)
        var done = 0
        rule.setContent {
            PrismDesktopTheme {
                PrismAccountScreen(
                    account = account, onboarding = true, onDone = { done++ },
                    pickPicture = { pick }, onMessage = {},
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(AccountTags.PICTURE).performClick()
        rule.waitForIdle()
        assertFalse("no account yet, so nothing saved", account.pictureFile.exists())
        rule.onNodeWithTag(AccountTags.NAME).performTextInput("Photo Fan")
        rule.onNodeWithTag(AccountTags.SAVE).performClick()
        rule.waitUntil(10_000) { done == 1 && account.profile.value?.name == "Photo Fan" && account.pictureFile.isFile }
        rule.waitForIdle()
        val saved = ImageIO.read(account.pictureFile)
        assertEquals(300, saved.width)
        assertEquals(300, saved.height)
    }

    @Test fun existingAccountShowsStatsBringsOverClearsCopiesAndDeletes() {
        val dir = newDir()
        val account = PrismAccount(dir)
        account.create("Sam")
        var done = 0
        var removedCopies = 0
        var deleted = 0
        val messages = ArrayList<String>()
        val result = PrismAccount.Brought(2, 1, 3, 0)
        rule.setContent {
            PrismDesktopTheme {
                PrismAccountScreen(
                    account = account, onboarding = false, onDone = { done++ },
                    stats = AccountStats(likedSongs = 3, playlists = 4, savedAlbums = 5, starredArtists = 6),
                    keptCopies = 2,
                    onBringOver = { progress -> progress(tr(R.string.starting)); result },
                    onClearKeptCopies = { removedCopies = 2; 2 },
                    onDelete = { account.delete(); deleted++ },
                    pickPicture = { null },
                    onMessage = { messages += it },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(AccountTags.STATS).performScrollTo().assertIsDisplayed()

        rule.onNodeWithTag(AccountTags.BRING).performScrollTo().performClick()
        rule.waitUntil(5_000) { messages.any { it == broughtText(result) } }
        rule.waitForIdle()

        rule.onNodeWithTag(AccountTags.CLEAR_COPIES).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(AccountTags.CLEAR_COPIES_CONFIRM).performClick()
        val cleared = tr(R.string.cleared_kept_copies, trp(R.plurals.n_playlists, 2))
        rule.waitUntil(5_000) { removedCopies == 2 && messages.any { it == cleared } }
        rule.waitForIdle()

        rule.onNodeWithTag(AccountTags.REMOVE).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(AccountTags.REMOVE_CANCEL).performClick()
        rule.waitForIdle()
        assertTrue(account.profile.value != null)

        rule.onNodeWithTag(AccountTags.REMOVE).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(AccountTags.REMOVE_CONFIRM).performClick()
        rule.waitUntil(5_000) { deleted == 1 && done == 1 && account.profile.value == null }
    }

    @Test fun profilePictureShowsAnAvatarOrAnInitial() {
        val dir = newDir()
        val account = PrismAccount(dir)
        account.create("Mira")
        account.setAvatar("aurora")
        rule.setContent { PrismDesktopTheme { ProfilePicture(account, Modifier.size(64.dp)) } }
        rule.waitForIdle()
        // Draws without throwing for a Prism avatar; then the initial-only profile draws fine too.
        rule.runOnIdle { account.clearPicture() }
        rule.waitForIdle()
        assertEquals("Mira", account.profile.value!!.name)
    }
}
