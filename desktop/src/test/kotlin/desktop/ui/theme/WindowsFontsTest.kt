package desktop.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Windows' installed fonts: reading %WINDIR%\Fonts, the per-user folder and the registry, filtered and deduped. */
class WindowsFontsTest {
    private fun bundled(name: String): ByteArray =
        javaClass.classLoader.getResourceAsStream("fonts/$name")!!.use { it.readBytes() }

    private fun tempDir(): File = Files.createTempDirectory("prism-win-fonts").toFile().apply { deleteOnExit() }

    private fun copyFont(name: String, dir: File, to: String): File =
        File(dir, to).apply { parentFile?.mkdirs(); writeBytes(bundled(name)) }

    @Test
    fun installedFindsReadableTtfAndOtfOnePerFamilyPreferringRegularUpright() {
        val dir = tempDir()
        val extra = tempDir()
        try {
            copyFont("outfit.ttf", dir, "Outfit-Regular.ttf")
            copyFont("manrope.ttf", dir, "Manrope-Regular.ttf")
            copyFont("fraunces.ttf", dir, "Fraunces-Regular.ttf")
            // Same family: the regular face (weight 400) must win over the bold (weight 800).
            val regular = copyFont("opendyslexic_regular.otf", dir, "OpenDyslexic-Regular.otf")
            copyFont("opendyslexic_bold.otf", dir, "OpenDyslexic-Bold.otf")
            // Collections and junk are never listed.
            copyFont("outfit.ttf", dir, "Family.ttc")
            copyFont("outfit.ttf", dir, "Family.otc")
            File(dir, "Broken.ttf").apply { writeBytes(ByteArray(4096) { 0x42.toByte() }) }
            copyFont("outfit.ttf", dir, "NotAFont.txt")
            // A font named only by the (injected) registry, outside the scanned folders.
            val fromRegistry = copyFont("urbanist.ttf", extra, "Urbanist-Regular.ttf")

            val fonts = WindowsFonts.installed(
                directories = listOf(dir, File(dir, "missing")),
                registryFiles = { listOf(fromRegistry, File(extra, "missing.ttf")) },
            )

            assertEquals(
                listOf("Fraunces", "Manrope", "OpenDyslexic", "Outfit", "Urbanist"),
                fonts.map { it.name },
            )
            assertEquals("regular face preferred", regular.canonicalPath, fonts.first { it.name == "OpenDyslexic" }.file.canonicalPath)
            assertTrue("registry font included", fonts.any { it.name == "Urbanist" })
            assertFalse("ttc/otc skipped", fonts.any { it.name == "Family" })
            assertTrue("sorted by name", fonts.map { it.name.lowercase() } == fonts.map { it.name.lowercase() }.sorted())
        } finally {
            dir.deleteRecursively()
            extra.deleteRecursively()
        }
    }

    @Test
    fun faceReaderRejectsNonFontsAndReadsWeightAndSlant() {
        val dir = tempDir()
        try {
            val outfit = copyFont("outfit.ttf", dir, "Outfit.ttf")
            val face = WindowsFonts.readFontFace(outfit)
            assertNotNull(face)
            assertEquals("Outfit", face!!.family)
            assertEquals(100, face.weight) // variable font's OS/2 default weight
            assertFalse(face.italic)

            val bold = copyFont("opendyslexic_bold.otf", dir, "OpenDyslexic-Bold.otf")
            val boldFace = WindowsFonts.readFontFace(bold)!!
            assertEquals("OpenDyslexic", boldFace.family)
            assertEquals(800, boldFace.weight)
            assertFalse(boldFace.italic)

            val ttc = copyFont("outfit.ttf", dir, "Collection.ttc")
            assertNull("collections are skipped by extension", WindowsFonts.readFontFace(ttc))
            val broken = File(dir, "Broken.otf").apply { writeBytes(ByteArray(2048) { 7.toByte() }) }
            assertNull(WindowsFonts.readFontFace(broken))
            val tiny = File(dir, "Tiny.ttf").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            assertNull(WindowsFonts.readFontFace(tiny))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dedupePrefersRegularUprightOverItalicAndBold() {
        val dir = tempDir()
        try {
            val regular = copyFont("outfit.ttf", dir, "Fam-Regular.ttf")
            val bold = copyFont("outfit.ttf", dir, "Fam-Bold.ttf")
            val italic = copyFont("outfit.ttf", dir, "Fam-Italic.ttf")
            val faces = mapOf(
                regular.name to WindowsFonts.Face(regular, "Fam", 400, italic = false),
                bold.name to WindowsFonts.Face(bold, "Fam", 700, italic = false),
                italic.name to WindowsFonts.Face(italic, "Fam", 400, italic = true),
            )
            val fonts = WindowsFonts.installed(
                directories = listOf(dir), registryFiles = { emptyList() }, readFace = { faces[it.name] },
            )
            assertEquals(1, fonts.size)
            assertEquals(regular.canonicalPath, fonts.single().file.canonicalPath)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun emptyFoldersAndNonFontFilesYieldAnEmptyList() {
        val dir = tempDir()
        try {
            File(dir, "notes.txt").writeText("not a font")
            assertTrue(WindowsFonts.installed(directories = listOf(dir, File(dir, "nope")), registryFiles = { emptyList() }).isEmpty())
            assertTrue(WindowsFonts.defaultDirectories().isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
