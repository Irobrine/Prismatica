package com.prism.music.family

import com.prism.family.FamilyDoor
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.prefs.LyricsSource
import com.prism.music.ui.floating.FloatingLyricsRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A song's whole lyrics for the family door ([DoorWords]). */
@RunWith(RobolectricTestRunner::class)
class DoorWordsTest {
    private fun words(lines: List<LyricLine>, synced: Boolean = true, shift: Long = 0) = DoorWords.of(Lyrics(LyricsSource.LRCLIB, synced, lines), shift)
    private fun line(at: Long, text: String, end: Long = -1) = LyricLine(at, text, end)
    private fun gap(at: Long, end: Long = -1) = LyricLine(at, "", end, isGap = true)

    private val songs = mapOf(
        "starts only" to listOf(line(1_000, "One"), line(4_000, " Two "), line(9_000, "Three")),
        "with ends" to listOf(line(0, "One", 2_000), line(3_000, "Two", 4_000), line(9_000, "Three", 11_000)),
        "breaks written down" to listOf(gap(0, 5_000), line(5_000, "One", 7_000), gap(7_000, 12_000), line(12_000, "Two"), line(14_000, " "), line(16_000, "Three")),
        "two at once" to listOf(line(1_000, "One"), line(1_000, "Uno"), line(5_000, "Two", 6_000), line(5_000, "Dos", 6_000)),
        "one out of order" to listOf(line(1_000, "One"), line(8_000, "Late"), line(5_000, "Early", 5_500), line(12_000, "Last", 13_000)),
        "an end before its start" to listOf(line(5_000, "One", 1_000), line(9_000, "Two", 9_100)),
        "some without a time" to listOf(line(-1, "Never"), line(2_000, "One"), line(-1, "Nor this"), line(6_000, "Two")),
        "one line" to listOf(line(3_000, "Only", 5_000)),
    )

    /** What someone who shows them all has at a moment is what someone who shows the one line has. */
    @Test fun atEveryMomentTheyAreTheLineBeingSung() {
        for ((name, lines) in songs) for (shift in listOf(0L, 1_300L, -2_500L)) {
            val all = words(lines, shift = shift)!!
            val times = all.times!!
            assertEquals(name, all.lines.size, times.size)
            assertEquals("$name: never falling", times.sorted(), times)
            for (at in -4_000L..20_000L step 50) {
                val line = FloatingLyricsRules.shownAt(lines, at + shift)!!.line.takeIf { it != FloatingLyricsRules.BREAK }.orEmpty()
                assertEquals("$name, shift $shift, at $at", line, all.lines.getOrNull(times.indexOfLast { it <= at }).orEmpty())
            }
        }
    }

    @Test fun noWordIsLostAndOneBreakIsEnough() {
        assertEquals(listOf("One", "Uno", "Two", "Dos", ""), words(songs.getValue("two at once"))!!.lines)
        val breaks = words(songs.getValue("breaks written down"))!!
        assertEquals(listOf("", "One", "", "Two", "", "Three"), breaks.lines)
        assertEquals(listOf(0L, 5_000, 7_000, 12_000, 14_000, 16_000), breaks.times)
        // The lyrics' start, moved by the shift, can lie before the song's.
        assertEquals(-1_500L, words(songs.getValue("with ends"), shift = 1_500)!!.times!!.first())
    }

    @Test fun withoutTimesOnlyTheWords() {
        val plain = listOf("", "One", "", "", " Two ", "").map { line(-1, it) }
        assertEquals(DoorWords(listOf("One", "", "Two"), null), words(plain, synced = false))
        // "Synced", but all at one moment: these follow nothing.
        assertEquals(DoorWords(listOf("One", "Two"), null), words(listOf(line(7_000, "One"), line(7_000, "Two"))))
    }

    @Test fun nothingToShowOrTooMuchIsLeftOut() {
        assertNull(words(emptyList()))
        assertNull(words(listOf(gap(0), line(3_000, " "))))
        val most = List(FamilyDoor.MAX_LINES) { line(it * 1_000L, "La") }
        assertEquals(FamilyDoor.MAX_LINES, words(most)!!.lines.size)
        assertNull(words(most + line(9_000_000, "La")))
        val half = "a".repeat(FamilyDoor.MAX_LETTERS / 2)
        assertTrue(words(listOf(line(0, half), line(1, half))) != null)
        assertNull(words(listOf(line(0, half), line(1, half), line(2, "a"))))
    }
}
