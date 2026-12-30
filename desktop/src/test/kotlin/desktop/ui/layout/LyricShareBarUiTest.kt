package desktop.ui.layout

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import com.prism.music.ui.player.LyricShare
import com.prism.music.ui.player.LyricShareBar
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Test
import java.io.File

/** O2: "1 of 5 lines" stays on one line, however narrow the lyrics are. */
class LyricShareBarUiTest {
    private fun check(language: String?) = inLanguage(language) {
        for (width in listOf(280, 330, 420, 600)) Drawn(width, 200) {
            PrismDesktopTheme(settings = AppSettings()) { Box(Modifier.width(width.dp)) { LyricShareBar(1, onShare = {}, onCancel = {}) } }
        }.use {
            it.frames()
            it.picture(File(shots, "share-bar-$width-${language ?: "en"}.png"))
            val count = tr(R.string.lyric_share_count, 1, LyricShare.MAX_LINES)
            it.reads(count, lines = 1)
            for (tag in listOf("lyric_pick_share", "lyric_pick_copy", "lyric_pick_cancel")) {
                it.whole(it.tag(tag)!!, tag)
                it.apart(it.text(count), it.tag(tag)!!, "the count and $tag")
            }
            for (label in listOf(R.string.lyric_share_button, R.string.copy, R.string.cancel)) it.reads(tr(label), lines = 1)
        }
    }

    @Test fun english() = check(null)

    @Test fun german() = check("de")
}
