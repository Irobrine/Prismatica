package desktop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The desktop's saved language override (`<data>/prefs/language.json`, the phone's `language` preference file). */
class DesktopLanguageTest {
    private fun newDir(): File = Files.createTempDirectory("desktop-language-").toFile()

    @Test fun savePickedAndFollowTheComputer() {
        val dir = newDir()
        assertEquals(DesktopLanguage.PHONE, DesktopLanguage.picked(dir))
        DesktopLanguage.save("de", dir)
        assertEquals("de", DesktopLanguage.picked(dir))
        assertTrue(File(dir, "prefs/language.json").isFile)
        DesktopLanguage.save("  pt-BR  ", dir)
        assertEquals("pt-BR", DesktopLanguage.picked(dir))
        // Following the computer removes the tag.
        DesktopLanguage.save(DesktopLanguage.PHONE, dir)
        assertEquals(DesktopLanguage.PHONE, DesktopLanguage.picked(dir))
    }

    @Test fun applyAtStartPublishesTheSavedTagWhereStringsReadIt() {
        val dir = newDir()
        val published = ArrayList<String>()
        DesktopLanguage.save("ja", dir)
        DesktopLanguage.applyAtStart(dir) { published += it }
        assertEquals(listOf("ja"), published)
        // Following the computer publishes nothing, leaving any launch override alone.
        DesktopLanguage.save(DesktopLanguage.PHONE, dir)
        DesktopLanguage.applyAtStart(dir) { published += it }
        assertEquals(listOf("ja"), published)
    }

    @Test fun choicesListTheComputerFirstThenEveryLanguageByName() {
        val choices = DesktopLanguage.choices()
        assertEquals(DesktopLanguage.PHONE, choices.first().tag)
        assertTrue(choices.first().label.isNotBlank())
        assertTrue(choices.first().second!!.isNotBlank())
        val rest = choices.drop(1)
        assertEquals(DesktopLanguage.available.toSet(), rest.map { it.tag }.toSet())
        assertEquals(DesktopLanguage.available.size, rest.size)
        rest.forEach { assertTrue(it.label.isNotBlank()) }
    }

    @Test fun languageNamesAndCanonicalTags() {
        assertEquals("日本語", DesktopLanguage.nativeName("ja"))
        assertFalse(DesktopLanguage.nativeName("es").isBlank())
        assertTrue(DesktopLanguage.computerLanguageName().isNotBlank())
        assertEquals("pt-BR", DesktopLanguage.canonical("pt_BR"))
        assertEquals("pt-PT", DesktopLanguage.canonical("pt-PT"))
        assertEquals("zh-Hant", DesktopLanguage.canonical("zh-TW"))
        assertEquals("zh-Hans", DesktopLanguage.canonical("zh-CN"))
    }
}
