package desktop.ui.layout

import com.prism.music.R
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import com.prism.music.ui.player.LyricCardChoice
import com.prism.music.ui.player.LyricCardContent
import com.prism.music.ui.player.LyricCardShape
import desktop.lyrics.ui.LyricCardDialog
import desktop.lyrics.ui.LyricCardTags
import desktop.test.TestSettings
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** O1: with the Story shape, Save and Copy are whole without scrolling. */
class LyricCardFitUiTest {
    private fun check(language: String?) = inLanguage(language) {
        for ((w, h) in listOf(1100 to 820, 1200 to 760, 900 to 640, 640 to 500)) {
            val choice = LyricCardChoice(android.content.FilePrefsContext(TestSettings.newDir())).apply { pick(LyricCardShape.STORY) }
            Drawn(w, h) {
                PrismDesktopTheme(settings = AppSettings()) {
                    LyricCardDialog(LyricCardContent(listOf("A made-up line to sing"), "Made-up Song", "Made-up Artist", null), choice, {}, {}, cover = { null })
                }
            }.use {
                it.waitFor { it.tag(LyricCardTags.CARD) != null }
                it.picture(File(shots, "lyric-card-$w-$h-${language ?: "en"}.png"))
                for (tag in listOf(LyricCardTags.SAVE, LyricCardTags.COPY, LyricCardTags.CARD)) it.whole(it.tag(tag)!!, tag)
                it.reads(tr(R.string.d_share_save), lines = 1)
                it.reads(tr(R.string.d_share_copy), lines = 1)
                val card = it.laid(it.tag(LyricCardTags.CARD)!!)
                assertTrue("the card still shows at $w x $h: $card", card.height >= if (h >= 640) 180f else 60f)
                it.apart(it.tag(LyricCardTags.SAVE)!!, it.tag(LyricCardTags.COPY)!!, "Save and Copy")
                it.apart(it.tag(LyricCardTags.CARD)!!, it.tag(LyricCardTags.SAVE)!!, "the card and Save")
            }
        }
    }

    @Test fun english() = check(null)

    @Test fun german() = check("de")
}
