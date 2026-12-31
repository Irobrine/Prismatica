package desktop.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.FontChoice
import com.prism.music.ui.theme.AppFonts
import com.prism.music.ui.theme.ArtistTypography
import com.prism.music.ui.theme.SignatureEffect
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Desktop artist signatures: bundled typeface mapping, genre resolution and drawing through PrismDesktopTheme. */
class DesktopSignatureTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun everyStyleMapsToABundledDesktopTypeface() {
        for (type in ArtistTypography.all) {
            val mapped = desktopArtistType(type)
            assertEquals(type.key, mapped.key)
            assertEquals(type.label, mapped.label)
            assertEquals(type.weight, mapped.weight)
            assertEquals(type.caps, mapped.caps)
            assertEquals(type.tracking, mapped.tracking, 0f)
            assertEquals(type.size, mapped.size, 0f)
            assertEquals(type.lineHeight, mapped.lineHeight, 0f)
            assertEquals(type.effect, mapped.effect)
            assertTrue("${type.key} keeps italic", mapped.italic == type.italic || type.key == "autograph")
        }
        assertEquals(AppFonts.family(FontChoice.SERIF), desktopArtistTypeFor("serif")!!.family)
        assertEquals(AppFonts.family(FontChoice.ROUNDED), desktopArtistTypeFor("rounded")!!.family)
        assertEquals(AppFonts.family(FontChoice.MONO), desktopArtistTypeFor("typewriter")!!.family)
        assertEquals(AppFonts.family(FontChoice.PRISM), desktopArtistTypeFor("standard")!!.family)
        assertEquals(SignatureEffect.OUTLINE, desktopArtistTypeFor("outline")!!.effect)
        assertEquals(SignatureEffect.GLOW, desktopArtistTypeFor("neon")!!.effect)
        assertEquals(SignatureEffect.GRADIENT, desktopArtistTypeFor("gradient")!!.effect)
        assertNull(desktopArtistTypeFor("no-such-style"))
    }

    @Test
    fun artistForFollowsChosenGenreAndAudienceRules() {
        val chosen = desktopArtistFor("UC1", "Rock", 500_000_000L, chosen = "serif")
        assertEquals("serif", chosen.key)
        assertEquals(AppFonts.family(FontChoice.SERIF), chosen.family)
        assertEquals("standard", desktopArtistFor("UC1", "Rock", 100L).key)
        // A headliner without a pick gets one of the genre's styles, mapped for desktop.
        val headliner = desktopArtistFor("UC-headliner", "Pop", 5_000_000L)
        val phonePick = ArtistTypography.forArtist("UC-headliner", "Pop", 5_000_000L)
        assertEquals(phonePick.key, headliner.key)
        assertEquals(desktopArtistType(phonePick), headliner)
        assertEquals(5_000_000L, desktopArtistAudience("5M subscribers"))
    }

    @Test
    fun genreResolutionReturnsTheLookupOrNullOnFailureAndTimeout() {
        runBlocking {
            assertEquals("Rock", resolveArtistGenre("Lumen Bay") { "Rock" })
            assertNull(resolveArtistGenre("Lumen Bay") { error("offline") })
            assertNull(resolveArtistGenre("Lumen Bay", null))
            val started = System.nanoTime()
            assertNull(resolveArtistGenre("Lumen Bay") { delay(4_000); "Pop" })
            val ms = (System.nanoTime() - started) / 1_000_000
            assertTrue("times out near 1.5 s (was $ms ms)", ms in 1_000..8_000)
        }
    }

    @Test
    fun signatureAndSamplesDrawTheirName() {
        val styles = ArtistTypography.all.take(5).map(::desktopArtistType)
        rule.setContent {
            PrismDesktopTheme(settings = AppSettings(), systemDark = false) {
                Column {
                    DesktopArtistSignature("Lumen Bay", desktopArtistTypeFor("standard")!!, ready = true)
                    styles.forEach { DesktopSignatureSample("Lumen Bay", it) }
                }
            }
        }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText("Lumen Bay", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        // A caps style samples its name in capitals.
        val condensed = desktopArtistTypeFor("condensed")!!
        assertTrue(condensed.caps)
        assertFalse(desktopArtistTypeFor("standard")!!.caps)
    }
}
