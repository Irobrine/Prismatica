package desktop.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.AppContainer
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.ui.theme.LocalContainer
import desktop.data.backup.BackupPart
import desktop.data.backup.PhoneBackupException
import desktop.data.backup.PhoneTransferException
import desktop.data.backup.PhoneTransferOutcome
import desktop.data.backup.PhoneTransferProgress
import desktop.test.TestSettings
import desktop.ui.settings.pages.BackupActions
import desktop.ui.settings.pages.BackupTags
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Settings → Backup & about → Backup: picking the parts, saving, restoring (with the file dialogs stood in for). */
@OptIn(ExperimentalTestApi::class)
class BackupUiTest {
    @get:Rule val rule = createComposeRule()

    private val dir: File = Files.createTempDirectory("backup-ui-").toFile()
    private var exported: Pair<File, Set<BackupPart>>? = null
    private var staged: File? = null
    private var restarted = 0

    private fun actions(
        save: File? = File(dir, "picked"),
        open: File? = File(dir, "phone.zip"),
        parts: (File) -> Set<BackupPart> = { setOf(BackupPart.SETTINGS, BackupPart.HISTORY) },
        stage: (File) -> Unit = { staged = it },
        canRelaunch: Boolean = true,
        transfer: (((PhoneTransferProgress) -> Unit) -> PhoneTransferOutcome)? = null,
        io: CoroutineDispatcher = Dispatchers.Unconfined,
    ) = BackupActions(
        export = { f, p -> exported = f to p },
        estimate = { 3L * 1_048_576 },
        partsOf = parts,
        stage = stage,
        restart = { restarted++ },
        canRelaunch = canRelaunch,
        pickSave = { save },
        pickOpen = { open },
        io = io,
        transferFromPhone = transfer,
    )

    private fun show(actions: BackupActions?, repo: SettingsRepository = TestSettings.fresh()) {
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s, systemDark = true) {
                CompositionLocalProvider(LocalContainer provides remember { AppContainer() }) {
                    SettingsScreen(repo, SettingsPage.BACKUP_ABOUT, {}, actions = SettingsActions(backups = actions))
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun backingUpPicksThePartsThenTheFile() {
        show(actions())
        rule.onNodeWithTag(BackupTags.BACK_UP).performScrollTo().performClick()
        rule.onNodeWithTag(BackupTags.PICK_DIALOG).assertIsDisplayed()
        // Every part a computer has is ticked; Accounts out.
        rule.onNodeWithTag(BackupTags.part(BackupPart.ACCOUNTS)).performClick()
        rule.onNodeWithText("About 3 MB.").assertIsDisplayed()
        rule.onNodeWithTag(BackupTags.CHOOSE_WHERE).performClick()
        rule.waitForIdle()
        // ".zip" added to the name picked.
        assertEquals(File(dir, "picked.zip") to setOf(BackupPart.SETTINGS, BackupPart.LIBRARY, BackupPart.HISTORY), exported)
        rule.onNodeWithText("Backed up").assertIsDisplayed()
        rule.onNodeWithTag(BackupTags.OK).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(BackupTags.MESSAGE).assertDoesNotExist()
    }

    @Test fun cancellingTheSaveDialogWritesNothing() {
        show(actions(save = null))
        rule.onNodeWithTag(BackupTags.BACK_UP).performScrollTo().performClick()
        rule.onNodeWithTag(BackupTags.CHOOSE_WHERE).performClick()
        rule.waitForIdle()
        assertNull(exported)
        rule.onNodeWithTag(BackupTags.PICK_DIALOG).assertDoesNotExist()
    }

    @Test fun restoringShowsWhatItHoldsThenRestarts() {
        show(actions())
        rule.onNodeWithTag(BackupTags.RESTORE).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(BackupTags.CONFIRM).assertIsDisplayed()
        rule.onNodeWithText("It holds: Settings & Looks and Listening history & Replay.", substring = true).assertIsDisplayed()
        rule.onNodeWithTag(BackupTags.OK).performClick()
        rule.waitForIdle()
        assertEquals(File(dir, "phone.zip"), staged)
        assertEquals(1, restarted)
    }

    @Test fun aBackupWithOnlyPhoneDownloadsCanBeRestored() {
        show(actions(parts = { setOf(BackupPart.DOWNLOADS) }))
        rule.onNodeWithTag(BackupTags.RESTORE).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(BackupTags.CONFIRM).assertIsDisplayed()
        rule.onNodeWithText("Downloaded songs", substring = true).assertIsDisplayed()
        rule.onNodeWithTag(BackupTags.OK).performClick()
        rule.waitForIdle()
        assertEquals(1, restarted)
    }

    @Test fun whenPrismCantStartItselfItSaysSoFirst() {
        show(actions(canRelaunch = false))
        rule.onNodeWithTag(BackupTags.RESTORE).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(BackupTags.OK).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Prism closes now. Open it again to finish restoring.").assertIsDisplayed()
        assertEquals(0, restarted)
        rule.onNodeWithTag(BackupTags.OK).performClick()
        rule.waitForIdle()
        assertEquals(1, restarted)
    }

    @Test fun aFileThatIsntABackupIsSaidPlainly() {
        show(actions(parts = { throw PhoneBackupException("That file isn't a Prism backup") }))
        rule.onNodeWithTag(BackupTags.RESTORE).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Couldn't restore: That file isn't a Prism backup").assertIsDisplayed()
        assertNull(staged)
        assertEquals(0, restarted)
    }

    @Test fun aRestoreThatFailsToStageDoesntRestart() {
        show(actions(stage = { throw PhoneBackupException("That backup is from a newer Prism; update first") }))
        rule.onNodeWithTag(BackupTags.RESTORE).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(BackupTags.OK).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Couldn't restore: That backup is from a newer Prism; update first").assertIsDisplayed()
        assertEquals(0, restarted)
    }

    @Test fun withoutBackupsTheGroupIsHidden() {
        show(null)
        rule.onNodeWithTag(BackupTags.BACK_UP).assertDoesNotExist()
        assertTrue(true)
    }

    @Test fun transferringFromAPhoneConfirmsThenStagesAndRestarts() {
        show(actions(transfer = { PhoneTransferOutcome.Staged(updated = 2, removed = 0, bytes = 1024) }))
        rule.onNodeWithTag(BackupTags.TRANSFER).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(BackupTags.TRANSFER_ASK).assertIsDisplayed()
        rule.onNodeWithTag(BackupTags.TRANSFER_CONFIRM).performClick()
        rule.waitForIdle()
        assertEquals(1, restarted)
    }

    @Test fun aPhoneThatIsUpToDateSaysSoAndDoesntRestart() {
        show(actions(transfer = { PhoneTransferOutcome.UpToDate }))
        rule.onNodeWithTag(BackupTags.TRANSFER).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(BackupTags.TRANSFER_CONFIRM).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Your phone and this computer are already up to date.").assertIsDisplayed()
        assertEquals(0, restarted)
    }

    @Test fun aPhoneTransferThatFailsIsSaidPlainly() {
        show(actions(transfer = { throw PhoneTransferException("No phone is connected") }))
        rule.onNodeWithTag(BackupTags.TRANSFER).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(BackupTags.TRANSFER_CONFIRM).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Couldn't transfer from your phone: No phone is connected").assertIsDisplayed()
        assertEquals(0, restarted)
    }

    @Test fun aPhoneTransferShowsItsProgressWhileItRuns() {
        val release = CountDownLatch(1)
        show(actions(io = Dispatchers.Default, transfer = { onProgress ->
            onProgress(PhoneTransferProgress(50L * 1_048_576, 100L * 1_048_576, 1, 4, "files/looks/x", false))
            release.await(5, TimeUnit.SECONDS)
            PhoneTransferOutcome.UpToDate
        }))
        rule.onNodeWithTag(BackupTags.TRANSFER).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(BackupTags.TRANSFER_CONFIRM).performClick()
        try {
            rule.waitUntil(5_000) { rule.onAllNodesWithTag(BackupTags.TRANSFER_PROGRESS).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("50 MB of 100 MB (50%)").assertIsDisplayed()
        } finally {
            release.countDown()
        }
        rule.waitForIdle()
    }
}
