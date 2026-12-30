package desktop.ui.layout

import com.prism.music.R
import com.prism.music.tr
import desktop.ui.blend.BlendTags
import desktop.ui.state.Route
import org.junit.Test
import java.io.File

/** W1: the "Your code" card's "What you share" is a whole, readable link at every width. */
class BlendCodeCardUiTest {
    private val sizes = listOf(1600 to 1000, 1200 to 760, 1100 to 820, 1000 to 700, 640 to 800)

    private fun check(language: String?) = inLanguage(language) {
        for ((w, h) in sizes) shellWindow(w, h, Route.Blend).use { it ->
            it.waitFor { it.tag(BlendTags.QR) != null }
            it.picture(File(shots, "blend-$w-${language ?: "en"}.png"))
            val link = tr(R.string.what_you_share)
            it.reads(link, lines = 1)
            it.reads(tr(R.string.d_blend_copy_code), lines = 1)
            // The page scrolls: a low window may hold the link below its foot, so only its sides are asked.
            it.insideAcross(it.text(link), "\"$link\"")
            val button = it.tag(BlendTags.COPY_CODE)!!
            it.apart(it.text(link), button, "the link and the button")
            it.apart(it.tag(BlendTags.QR)!!, it.tag(BlendTags.NAME_INPUT)!!, "the QR code and the name box")
            it.apart(it.tag(BlendTags.QR)!!, button, "the QR code and the button")
        }
    }

    @Test fun english() = check(null)

    @Test fun german() = check("de")
}
