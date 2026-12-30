package desktop.ui.layout

import android.content.FilePrefs
import com.prism.music.R
import com.prism.music.tr
import desktop.test.TestSettings
import desktop.ui.tour.DesktopCoach
import desktop.ui.tour.DesktopCoachTags
import desktop.ui.tour.DesktopTourStore
import org.junit.After
import org.junit.Test
import java.io.File

/** O3: the first-run tour's Skip button doesn't lie over Home's shortcut hint. */
class TourSkipUiTest {
    @After fun tearDown() = DesktopCoach.skip()

    private fun check(language: String?) = inLanguage(language) {
        for ((w, h) in listOf(1600 to 1000, 1200 to 760, 1100 to 820, 1000 to 700, 640 to 800)) {
            DesktopCoach.skip()
            val store = DesktopTourStore(FilePrefs(File(TestSettings.newDir(), "tour.json")), currentVersion = "1.9.2")
            shellWindow(w, h, tour = store).use {
                it.waitFor { it.tag(DesktopCoachTags.SKIP) != null }
                it.picture(File(shots, "tour-$w-${language ?: "en"}.png"))
                val hint = it.text(tr(R.string.d_home_shortcuts_hint))
                it.apart(it.tag(DesktopCoachTags.SKIP)!!, hint, "Skip and the hint")
                it.reads(tr(R.string.d_home_shortcuts_hint), lines = 2)
            }
        }
    }

    @Test fun english() = check(null)

    @Test fun german() = check("de")
}
