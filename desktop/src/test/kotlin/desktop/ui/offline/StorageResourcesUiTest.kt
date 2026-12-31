package desktop.ui.offline

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import desktop.offline.StemCategory
import desktop.offline.StorageCategory
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Resource management UI: six categories, 5s countdown, Clear dialogs, stems sub-sheet and honest disabled states. */
class StorageResourcesUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private fun write(data: File, path: String, size: Int) =
        File(data, path).apply { parentFile?.mkdirs(); writeBytes(ByteArray(size) { 1 }) }

    private fun exists(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun textExists(text: String, substring: Boolean = true) =
        rule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitCountdownDone(confirmTag: String, seconds: Int) {
        rule.waitUntil(4_000) {
            !textExists(tr(R.string.rm_clear_in_seconds, seconds), substring = false)
        }
        rule.waitForIdle()
    }

    @Test fun defaultCountdownIsFiveSecondsAndClearIsDisabledUntilDone() {
        Strings.withLanguage("en") {
            assertEquals(5, RESOURCE_CLEAR_DELAY_SECONDS)
            assertEquals("0 B", storageBytesText(0))
            assertEquals("2.0 KB", storageBytesText(2048))
            assertEquals("1.0 MB", storageBytesText(1024L * 1024L))
            val data = tmp.newFolder("rm-five")
            val model = write(data, "models/yamnet/model.onnx", 2048)
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    ResourceManagementGroup(offline = null, dataDir = data)
                }
            }
            rule.waitUntil(5_000) { exists(StorageResourcesTags.row(StorageCategory.MODELS_AND_DICTIONARIES)) && textExists(tr(R.string.tap_to_clear, "2.0 KB")) }
            rule.onNodeWithTag(StorageResourcesTags.row(StorageCategory.MODELS_AND_DICTIONARIES)).performClick()
            rule.waitUntil(5_000) { exists(StorageResourcesTags.dialog(StorageCategory.MODELS_AND_DICTIONARIES)) }
            val confirm = StorageResourcesTags.clear(StorageCategory.MODELS_AND_DICTIONARIES)
            rule.onNodeWithTag(confirm).assertIsNotEnabled()
            assertTrue(textExists(tr(R.string.rm_clear_in_seconds, 5), substring = false))
            rule.onNodeWithTag("storage_resources_clear_cancel").performClick()
            rule.waitForIdle()
            assertFalse(exists(StorageResourcesTags.dialog(StorageCategory.MODELS_AND_DICTIONARIES)))
            assertTrue("cancelling keeps the files", model.isFile)
        }
    }

    @Test fun categoriesMeasureAndStemsSheetClearsOneStemAndLeavesOthers() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("rm-categories")
            val model = write(data, "models/yamnet/model.onnx", 2048)
            val stemFull = write(data, "sing/stems/a.pcm", 1024)
            val stemQuick = write(data, "sing/stems-quick/q.pcm", 512)
            val cover = write(data, "canvas/saved/cover.mp4", 64)
            val cache = write(data, "cache/covers/c.bin", 100)
            val messages = ArrayList<String>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    ResourceManagementGroup(
                        offline = null,
                        dataDir = data,
                        confirmDelaySeconds = 1,
                        onMessage = { messages += it },
                    )
                }
            }
            rule.waitUntil(5_000) { exists(StorageResourcesTags.STORAGE_USED) && textExists("3.7 KB") }
            StorageCategory.entries.forEach { category ->
                assertTrue("row for $category", exists(StorageResourcesTags.row(category)))
            }
            assertFalse(exists(StorageResourcesTags.UNAVAILABLE))
            rule.onNodeWithTag(StorageResourcesTags.STORAGE_USED).assertExists()
            assertTrue(textExists(tr(R.string.rm_storage_used)))

            // Clear Models & dictionaries after the 1s countdown.
            rule.onNodeWithTag(StorageResourcesTags.row(StorageCategory.MODELS_AND_DICTIONARIES)).performClick()
            rule.waitUntil(5_000) { exists(StorageResourcesTags.dialog(StorageCategory.MODELS_AND_DICTIONARIES)) }
            val confirm = StorageResourcesTags.clear(StorageCategory.MODELS_AND_DICTIONARIES)
            rule.onNodeWithTag(confirm).assertIsNotEnabled()
            rule.waitUntil(4_000) { textExists(tr(R.string.clear), substring = false) }
            rule.waitForIdle()
            rule.onNodeWithTag(confirm).performClick()
            rule.waitUntil(5_000) { !model.exists() }
            rule.waitUntil(5_000) { textExists(tr(R.string.rm_empty)) }
            rule.waitUntil(5_000) { messages.isNotEmpty() }
            assertTrue("other categories are untouched", stemFull.isFile && stemQuick.isFile && cover.isFile && cache.isFile)

            // Vocals & stems sub-sheet: five stores plus Clear all.
            rule.onNodeWithTag(StorageResourcesTags.STEMS_ROW).performClick()
            rule.waitUntil(5_000) { exists(StorageResourcesTags.STEMS_SHEET) }
            StemCategory.entries.forEach { stem ->
                assertTrue("stem row for $stem", exists(StorageResourcesTags.stemRow(stem)))
            }
            assertTrue(exists(StorageResourcesTags.CLEAR_ALL))
            val seconds = 1
            rule.onNodeWithTag(StorageResourcesTags.stemRow(StemCategory.SING_QUICK)).performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            rule.waitUntil(5_000) { exists(StorageResourcesTags.stemDialog(StemCategory.SING_QUICK)) }
            waitCountdownDone(StorageResourcesTags.stemClear(StemCategory.SING_QUICK), seconds)
            rule.onNodeWithTag(StorageResourcesTags.stemClear(StemCategory.SING_QUICK)).performClick()
            rule.waitUntil(5_000) { !stemQuick.exists() }
            assertTrue("the other stem store stays", stemFull.isFile)
            rule.onNodeWithTag("desktop:sheet:close").performClick()
            rule.waitForIdle()
            assertFalse(exists(StorageResourcesTags.STEMS_SHEET))
        }
    }

    @Test fun withoutStorageResourcesRowsAreDisabledAndHonest() {
        Strings.withLanguage("en") {
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    ResourceManagementGroup(offline = null, dataDir = null)
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag(StorageResourcesTags.ROOT).assertExists()
            rule.onNodeWithTag(StorageResourcesTags.UNAVAILABLE).assertExists()
            rule.onNodeWithTag(StorageResourcesTags.STORAGE_USED).assertExists()
            StorageCategory.entries.forEach { category ->
                assertTrue("disabled row for $category", exists(StorageResourcesTags.row(category)))
            }
            // A disabled row cannot open a Clear dialog.
            rule.onNodeWithTag(StorageResourcesTags.row(StorageCategory.DOWNLOADS)).performClick()
            rule.waitForIdle()
            assertFalse(exists(StorageResourcesTags.dialog(StorageCategory.DOWNLOADS)))
        }
    }
}
