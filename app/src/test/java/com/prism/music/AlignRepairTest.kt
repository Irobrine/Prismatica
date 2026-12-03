package com.prism.music

import com.prism.music.data.enhance.AlignRepair
import com.prism.music.data.enhance.AlignedUnit
import com.prism.music.data.lyrics.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The whole-song alignment's repairs (docs/pc-bridge.md, "Lyrics enhancement on the PC"). */
class AlignRepairTest {
    private fun u(text: String, start: Long, end: Long, line: Int) = AlignedUnit(text, 0, text.length, 0, start, end, line)

    /** 20 ms frames: voice from [from] to [to] ms. */
    private fun voice(totalMs: Long, vararg spans: LongRange): BooleanArray =
        BooleanArray((totalMs / 20).toInt()) { f -> spans.any { f * 20L in it } }

    @Test
    fun regroup_movesALinesFirstCharacter_LeftBehindAcrossABreak() {
        // 誰にも言わないで, as the aligner placed it on the real song: 誰 at the end of the line before, 21 s of break.
        val units = listOf(
            u("解凍", 52_160, 52_560, 9),
            u("誰", 52_720, 52_720, 10), u("に", 73_680, 73_840, 10), u("も", 73_840, 74_080, 10), u("言わ", 74_080, 74_320, 10),
        )
        val voiced = voice(80_000, 50_000L..53_000L, 73_500L..75_000L)
        val out = AlignRepair.regroup(units, voiced)
        val dare = out[1]
        assertEquals(73_680L, dare.endMs)
        assertEquals(73_680L - 150, dare.startMs) // it had no length: a character's worth
        assertEquals(units.drop(2), out.drop(2))
        assertEquals(units[0], out[0]) // another line: untouched
    }

    @Test
    fun regroup_movesALinesLastCharacters_Back() {
        val units = listOf(
            u("天使", 114_640, 115_680, 3), u("に", 115_680, 115_900, 3), u("なっ", 115_900, 116_200, 3), u("ちゃう", 116_200, 116_800, 3),
            u("な", 137_840, 138_000, 3),
        )
        val out = AlignRepair.regroup(units, voice(140_000, 114_000L..117_000L, 137_000L..139_000L))
        assertEquals(116_800L, out.last().startMs)
        assertEquals(116_800L + 160, out.last().endMs)
    }

    @Test
    fun regroup_leavesAGapWithVoiceInIt() {
        // A long held note between two words is a gap in the units, not silence.
        val units = listOf(u("ah", 10_000, 10_200, 0), u("oh", 13_000, 13_300, 0))
        assertEquals(units, AlignRepair.regroup(units, voice(20_000, 9_000L..14_000L)))
        // And a short gap is never touched, voice or not.
        val short = listOf(u("a", 10_000, 10_200, 0), u("b", 11_500, 11_700, 0))
        assertEquals(short, AlignRepair.regroup(short, voice(20_000)))
    }

    @Test
    fun regroup_withoutKnowingTheVoice_stillCloses_aLongGap() {
        val units = listOf(u("a", 1_000, 1_100, 0), u("b", 9_000, 9_200, 0), u("c", 9_200, 9_400, 0))
        val out = AlignRepair.regroup(units, null)
        assertEquals(9_000L, out[0].endMs)
    }

    @Test
    fun anchor_movesFarLinesOntoTheirTimes_PlusTheSongsOffset() {
        // The lyrics run 300 ms ahead of this recording everywhere; line 2 was placed 2 s early.
        val lines = listOf(LyricLine(10_000, "a b"), LyricLine(20_000, "c d"), LyricLine(30_000, "e f"), LyricLine(40_000, "g h"))
        val units = listOf(
            u("a", 10_300, 10_500, 0), u("b", 10_500, 10_900, 0),
            u("c", 20_250, 20_500, 1), u("d", 20_500, 20_800, 1),
            u("e", 28_300, 28_600, 2), u("f", 28_600, 29_000, 2),
            u("g", 40_400, 40_600, 3), u("h", 40_600, 40_700, 3),
        )
        val out = AlignRepair.anchor(units, lines)
        // Line 2 starts at its time plus the median offset (+300), its words keep their spacing.
        assertEquals(30_300L, out[4].startMs)
        assertEquals(30_600L, out[4].endMs)
        assertEquals(30_600L, out[5].startMs)
        assertEquals(31_000L, out[5].endMs)
        // The others are within 300 ms of theirs: untouched.
        assertEquals(units.take(4) + units.drop(6), out.take(4) + out.drop(6))
    }

    @Test
    fun anchor_leavesPlainLyricsAlone() {
        val lines = listOf(LyricLine(-1, "a"), LyricLine(-1, "b"))
        val units = listOf(u("a", 5_000, 5_200, 0), u("b", 50_000, 50_300, 1))
        assertEquals(units, AlignRepair.anchor(units, lines))
    }

    @Test
    fun voiced_findsTheVoice_ButNotAClick() {
        val audio = FloatArray(16_000) // one second
        for (i in 4_800 until 9_600) audio[i] = if (i % 2 == 0) 0.3f else -0.3f // 300-600 ms: a voice
        for (i in 12_800 until 13_100) audio[i] = 0.5f // 800 ms: a 19 ms click
        val v = AlignRepair.voiced(audio)
        assertEquals(50, v.size)
        assertTrue((15 until 30).all { v[it] })
        assertFalse(v[40])
        assertFalse(v[5])
    }
}
