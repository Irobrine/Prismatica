package desktop.replay

import com.prism.music.data.db.MonthTotal
import com.prism.music.data.model.Song
import com.prism.music.ui.screens.Period
import com.prism.music.ui.screens.replayDaySelectable
import desktop.replay.ui.replayDateRange
import desktop.replay.ui.replayMonthPeriods
import desktop.replay.ui.replayStoryStartMs
import desktop.replay.ui.storyBestPartStart
import desktop.data.extras.OwnBestParts
import android.content.FilePrefs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

/** Replay's date helpers: future days, day ranges, months and the story audio's start point. */
class ReplayDatesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun futureDaysAreNotSelectableAndTodayIs() {
        val today = LocalDate.of(2026, 12, 5)
        val todayUtc = today.toEpochDay() * 86_400_000L
        assertTrue(replayDaySelectable(todayUtc, today))
        assertTrue(replayDaySelectable(today.minusDays(1).toEpochDay() * 86_400_000L, today))
        assertFalse(replayDaySelectable(today.plusDays(1).toEpochDay() * 86_400_000L, today))
        assertFalse(replayDaySelectable(today.plusMonths(2).toEpochDay() * 86_400_000L, today))
    }

    @Test fun dayRangeIsEpochDaysAndSingleDayIsAllowed() {
        val a = LocalDate.of(2026, 11, 10)
        val b = LocalDate.of(2026, 11, 12)
        val single = replayDateRange(a)
        assertEquals(Period.days(a.toEpochDay(), a.toEpochDay()), single)
        assertEquals(Period.Kind.DAYS, single.kind)
        assertEquals(a.toEpochDay(), single.fromDay)
        assertEquals(a.toEpochDay(), single.toDay)
        val range = replayDateRange(a, b)
        assertEquals(Period.days(a.toEpochDay(), b.toEpochDay()), range)
        assertEquals(a.toEpochDay(), range.fromDay)
        assertEquals(b.toEpochDay(), range.toDay)
        // Parsing the key back gives the same stretch.
        assertEquals(range, Period.of(range.key))
    }

    @Test fun monthsComeNewestFirstFromMonthlyTotals() {
        val months = listOf(MonthTotal("2026-01", 1_000), MonthTotal("2026-11", 2_000), MonthTotal("2025-12", 500))
        assertEquals(
            listOf(Period.monthOf(2026, 10), Period.monthOf(2026, 0), Period.monthOf(2025, 11)),
            replayMonthPeriods(months),
        )
    }

    @Test fun storyStartPrefersBestPartAndFallsBackToAThirdOfLongSongs() {
        val longSong = Song("s", "Long", durationSec = 200)
        val shortSong = Song("t", "Short", durationSec = 60)
        assertEquals(66_000L, replayStoryStartMs(longSong, null))
        assertEquals(0L, replayStoryStartMs(shortSong, null))
        assertEquals(12_345L, replayStoryStartMs(longSong, 12_345L))
        // The fallback is clamped to 30..80 seconds for longer songs.
        assertEquals(30_000L, replayStoryStartMs(Song("a", "A", durationSec = 91), null))
        assertEquals(80_000L, replayStoryStartMs(Song("b", "B", durationSec = 300), null))
    }

    @Test fun ownBestPartIsUsedWhenThereIsNoChorus() = runBlocking {
        val parts = OwnBestParts(FilePrefs(File(tmp.root, "best.json")))
        val song = Song("s", "Song", durationSec = 200)
        assertNull(storyBestPartStart(song, parts, lines = { null }))
        parts.set("s", 42_000L)
        assertEquals(42_000L, storyBestPartStart(song, parts, lines = { null }))
        assertNull(storyBestPartStart(song, null, lines = { null }))
    }
}
