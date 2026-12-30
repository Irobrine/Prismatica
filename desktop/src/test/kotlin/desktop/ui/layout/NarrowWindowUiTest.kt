package desktop.ui.layout

import com.prism.music.R
import com.prism.music.data.looks.BuiltInLooks
import com.prism.music.data.looks.Seasons
import com.prism.music.tr
import desktop.ui.blend.BlendTags
import desktop.ui.settings.DesktopWords
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.pages.CommunityTags
import desktop.ui.state.Route
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** W2: a narrow window (640 × 800) breaks no word into letters. */
class NarrowWindowUiTest {
    @After fun reset() { Seasons.clock = null }

    private fun blend(language: String?) = inLanguage(language) {
        for ((w, h) in listOf(640 to 800, 700 to 800)) shellWindow(w, h, Route.Blend).use {
            it.waitFor { it.tag(BlendTags.QR) != null }
            it.picture(File(shots, "narrow-blend-$w-${language ?: "en"}.png"))
            it.reads(tr(R.string.make_the_blend), lines = 1)
            it.reads(tr(R.string.paste_a_code).let { s -> s }, lines = 2)
            it.reads(tr(R.string.your_code_let_a_friend_scan), lines = 3)
            val code = it.laid(it.tag(BlendTags.QR)!!)
            val paste = it.laid(it.tag(BlendTags.PASTE_INPUT)!!)
            assertTrue("the two cards go under each other: $code, $paste", paste.top > code.bottom)
            assertTrue("the name box is wide enough to read", it.laid(it.tag(BlendTags.NAME_INPUT)!!).width >= 200f)
            it.apart(it.tag(BlendTags.PASTE_CLIPBOARD)!!, it.tag(BlendTags.MAKE_BLEND)!!, "the two paste buttons")
        }
    }

    private fun looks(language: String?) = inLanguage(language) {
        Seasons.clock = Clock.fixed(LocalDate.of(2026, 12, 29).atTime(12, 0).toInstant(ZoneOffset.UTC), ZoneId.of("UTC"))
        for ((w, h) in listOf(640 to 800, 700 to 800, 900 to 800, 1200 to 760)) shellWindow(w, h, Route.Settings(SettingsPage.LOOKS.key)).use {
            it.waitFor { it.tag(CommunityTags.SEASON) != null }
            it.picture(File(shots, "narrow-looks-$w-${language ?: "en"}.png"))
            it.reads(tr(R.string.for_the_season, BuiltInLooks.of("holiday")!!.name), lines = 3)
            it.reads(DesktopWords.COPY_LOOK_CODE, lines = 2)
            it.reads(tr(R.string.save_as_a_look), lines = 2)
            it.reads(tr(R.string.use_it), lines = 1)
            it.reads(tr(R.string.season_info), lines = 8)
        }
    }

    @Test fun blendInEnglish() = blend(null)

    @Test fun blendInGerman() = blend("de")

    @Test fun looksInEnglish() = looks(null)

    @Test fun looksInGerman() = looks("de")
}
