package desktop.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.prism.music.Strings
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.theme.AppFonts
import desktop.ui.settings.pages.InstalledFontsDialog
import desktop.ui.settings.pages.InstalledFontsTags
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The desktop's installed-fonts dialog: loading, empty, error, preview list and importing a picked face. */
class InstalledFontsDialogUiTest {
    @get:Rule val rule = createComposeRule()

    private fun bundled(name: String): ByteArray =
        javaClass.classLoader.getResourceAsStream("fonts/$name")!!.use { it.readBytes() }

    @Test
    fun showsLoadingThenEmptyWhenNoFontsAreInstalled() {
        Strings.withLanguage("en") {
            val gate = CompletableDeferred<Unit>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(), systemDark = false) {
                    InstalledFontsDialog(
                        slot = AppFonts.FontSlot.APP,
                        onPicked = {},
                        onDismiss = {},
                        load = { gate.await(); emptyList() },
                    )
                }
            }
            rule.waitUntil(5_000) { rule.onAllNodesWithTag(InstalledFontsTags.LOADING).fetchSemanticsNodes().isNotEmpty() }
            gate.complete(Unit)
            rule.waitUntil(5_000) { rule.onAllNodesWithTag(InstalledFontsTags.EMPTY).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(InstalledFontsTags.EMPTY).assertIsDisplayed()
        }
    }

    @Test
    fun showsErrorWhenTheFontScanFails() {
        Strings.withLanguage("en") {
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(), systemDark = false) {
                    InstalledFontsDialog(
                        slot = AppFonts.FontSlot.LYRICS,
                        onPicked = {},
                        onDismiss = {},
                        load = { error("couldn't read fonts") },
                    )
                }
            }
            rule.waitUntil(5_000) { rule.onAllNodesWithTag(InstalledFontsTags.ERROR).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(InstalledFontsTags.ERROR).assertIsDisplayed()
            rule.onNodeWithTag(InstalledFontsTags.RETRY).assertIsDisplayed()
        }
    }

    @Test
    fun clickingAFontImportsItForTheAppAndCallsBack() {
        Strings.withLanguage("en") {
            val dir = Files.createTempDirectory("prism-installed-font").toFile()
            val context = android.content.Context(dir)
            val source = File(dir, "Outfit-Regular.ttf").apply { writeBytes(bundled("outfit.ttf")) }
            val picked = mutableListOf<String>()
            var open by mutableStateOf(true)
            try {
                rule.setContent {
                    PrismDesktopTheme(settings = AppSettings(), systemDark = false, fontContext = context) {
                        if (open) InstalledFontsDialog(
                            slot = AppFonts.FontSlot.APP,
                            onPicked = { name -> picked += name; open = false },
                            onDismiss = { open = false },
                            load = { listOf(AppFonts.InstalledFont("Outfit", source)) },
                        )
                    }
                }
                rule.waitUntil(5_000) { rule.onAllNodesWithTag(InstalledFontsTags.ROW).fetchSemanticsNodes().isNotEmpty() }
                rule.onNodeWithText("Outfit").assertIsDisplayed()
                rule.onNodeWithText("Outfit").performClick()
                rule.waitUntil(5_000) { picked.isNotEmpty() }
                assertEquals(listOf("Outfit"), picked)
                val imported = AppFonts.customFile(AppFonts.FontSlot.APP)
                assertNotNull("copied into the app's fonts folder", imported)
                assertTrue(imported!!.length() > 1024)
            } finally {
                AppFonts.remove(AppFonts.FontSlot.APP)
                AppFonts.remove(AppFonts.FontSlot.LYRICS)
                dir.deleteRecursively()
            }
        }
    }
}
