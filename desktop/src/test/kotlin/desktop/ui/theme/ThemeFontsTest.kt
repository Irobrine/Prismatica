package desktop.ui.theme

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.font.FontFamily
import com.prism.music.FONT_FILES
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.FontChoice
import com.prism.music.ui.theme.AppFonts
import com.prism.music.ui.theme.LocalLyricsFont
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files

/** The listener's own app and lyrics fonts: imported into the data folder, initialised and resolved by the theme. */
class ThemeFontsTest {
    @get:Rule val rule = createComposeRule()

    private fun bundledFont(): ByteArray {
        val name = FONT_FILES.firstOrNull { it.contains("outfit", ignoreCase = true) } ?: FONT_FILES.first()
        return javaClass.classLoader.getResourceAsStream("fonts/$name")!!.use { it.readBytes() }
    }

    @Test
    fun customFontsImportAndResolveThroughTheTheme() {
        val dir = Files.createTempDirectory("prism-fonts").toFile()
        val context = android.content.Context(dir)
        try {
            AppFonts.init(context)
            val source = java.io.File(dir, "picked.ttf").apply { writeBytes(bundledFont()) }
            val appName = AppFonts.import(context, android.net.Uri.fromFile(source), AppFonts.FontSlot.APP)
            assertTrue(appName.isNotBlank())
            assertTrue(AppFonts.available(FontChoice.CUSTOM))
            assertNotNull(AppFonts.custom(AppFonts.FontSlot.APP))
            assertNotEquals(FontFamily.Default, AppFonts.family(FontChoice.CUSTOM))
            // The app font's own typography picks the imported family too.
            val custom = AppFonts.family(FontChoice.CUSTOM)
            val app = AppSettings().copy(fontChoice = FontChoice.CUSTOM)
            assertEquals(custom, desktopTypography(app).bodyLarge.fontFamily)

            // Removing the file puts the choice back to unavailable and the default family.
            AppFonts.remove(AppFonts.FontSlot.APP)
            assertFalse(AppFonts.available(FontChoice.CUSTOM))
            assertEquals(FontFamily.Default, AppFonts.family(FontChoice.CUSTOM))

            // A lyrics font file, resolved by PrismDesktopTheme from the data-folder context (Main passes it).
            val lyricsName = AppFonts.import(context, android.net.Uri.fromFile(source), AppFonts.FontSlot.LYRICS)
            assertTrue(lyricsName.isNotBlank())
            val s = AppSettings().let { it.copy(lyrics = it.lyrics.copy(font = FontChoice.CUSTOM.name)) }
            var lyricsFont: FontFamily? = null
            rule.setContent {
                PrismDesktopTheme(settings = s, systemDark = false, fontContext = context) {
                    lyricsFont = LocalLyricsFont.current
                }
            }
            rule.waitForIdle()
            assertNotNull(lyricsFont)
            assertEquals(AppFonts.custom(AppFonts.FontSlot.LYRICS), lyricsFont)
        } finally {
            AppFonts.remove(AppFonts.FontSlot.APP)
            AppFonts.remove(AppFonts.FontSlot.LYRICS)
            dir.deleteRecursively()
        }
    }
}
