package desktop.replay

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import com.prism.music.ui.screens.Period
import desktop.replay.ui.ReplayDatesDialog
import desktop.replay.ui.ReplayDatesTags
import desktop.replay.ui.ReplayPage
import desktop.replay.ui.ReplayPageTags
import desktop.replay.ui.replayMonthPeriods
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate

/** Replay's "Other dates" dialog: months, range calendar, future days, single day and the custom chip. */
@OptIn(ExperimentalTestApi::class)
class ReplayDatesUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()
    private var db: desktop.data.DesktopDatabase? = null

    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)

    private fun dialog(months: List<Period> = emptyList(), today: LocalDate = LocalDate.of(2026, 12, 5), onPick: (Period) -> Unit, onDismiss: () -> Unit = {}) {
        rule.setContent { PrismDesktopTheme { ReplayDatesDialog(months, today, initial = null, onPick = onPick, onDismiss = onDismiss) } }
    }

    @Test fun monthsListPicksAMonthPeriod() {
        val march = Period.monthOf(2026, 2)
        val jan = Period.monthOf(2026, 0)
        var picked: Period? = null
        dialog(listOf(Period.monthOf(2026, 10), march, jan), onPick = { picked = it })
        node(ReplayDatesTags.month(march)).performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(march, picked)
    }

    @Test fun singleDayAndFutureDays() {
        val today = LocalDate.of(2026, 12, 5)
        var picked: Period? = null
        dialog(today = today, onPick = { picked = it })
        node(ReplayDatesTags.SHOW).assertIsNotEnabled()
        // A future day does nothing.
        node(ReplayDatesTags.day(today.plusDays(1))).performMouseInput { click(Offset(width / 2f, height / 2f)) }
        rule.waitForIdle()
        node(ReplayDatesTags.SHOW).assertIsNotEnabled()
        assertNull(picked)
        // Today is a single-day stretch.
        node(ReplayDatesTags.day(today)).performClick()
        rule.waitForIdle()
        node(ReplayDatesTags.SHOW).assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(Period.days(today.toEpochDay(), today.toEpochDay()), picked)
    }

    @Test fun rangeSelectionNormalizesAndShows() {
        val today = LocalDate.of(2026, 12, 5)
        val a = LocalDate.of(2026, 12, 1)
        val b = LocalDate.of(2026, 12, 3)
        var picked: Period? = null
        dialog(today = today, onPick = { picked = it })
        // Click the later day first: the range is normalized to the earlier..later days.
        node(ReplayDatesTags.day(b)).performClick()
        node(ReplayDatesTags.day(a)).performClick()
        rule.waitForIdle()
        node(ReplayDatesTags.SHOW).assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(Period.days(a.toEpochDay(), b.toEpochDay()), picked)
    }

    @Test fun otherDatesChipOpensTheDialogAndACustomChipShows() {
        val now = ReplayFixtures.at(2026, 12, 5, 12)
        val d = ReplayFixtures.seeded(tmp.root, until = now).also { db = it }
        val replay = ReplayFixtures.replay(d, tmp.root, now)
        rule.setContent {
            PrismDesktopTheme { ReplayPage(onPlaySongs = { _, _ -> }, onNavigate = {}, replay = replay, storyAutoAdvance = false) }
        }
        rule.waitUntil(10_000) { runCatching { node(ReplayPageTags.HERO).assertExists(); true }.getOrDefault(false) }
        node(ReplayPageTags.OTHER_DATES).performClick()
        rule.waitUntil(10_000) { runCatching { node(ReplayDatesTags.DIALOG).assertExists(); true }.getOrDefault(false) }
        val newest = replayMonthPeriods(runBlocking { replay.stats.monthly(0, replay.now()) }).first()
        rule.waitUntil(10_000) { runCatching { node(ReplayDatesTags.month(newest)).assertExists(); true }.getOrDefault(false) }
        node(ReplayDatesTags.month(newest)).performScrollTo().performClick()
        rule.waitForIdle()
        node(ReplayDatesTags.DIALOG).assertDoesNotExist()
        // The picked month isn't a preset chip: its custom chip is shown.
        node(ReplayPageTags.chip(newest.key)).assertExists()
    }
}
