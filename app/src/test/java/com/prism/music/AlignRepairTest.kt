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

    /** The first line of the real song, as the PC timed it, with its voice: sung 9.4–11.1 s, a pause, 12.0–15.05 s. */
    private val firstLine = listOf(
        u("だ", 9_280, 9_280, 0), u("れ", 9_520, 9_680, 0), u("か", 9_680, 9_840, 0), u("の", 9_840, 10_000, 0),
        u("な", 10_720, 11_040, 0), u("頁", 11_040, 11_040, 0), u("に", 12_480, 12_640, 0), u("少", 12_640, 12_800, 0),
        u("し", 12_960, 13_120, 0), u("ふ", 13_120, 13_120, 0), u("れ", 13_280, 13_520, 0), u("い", 14_720, 15_000, 0),
        u("夜", 15_360, 15_680, 1),
    )
    private val sung = voice(20_000, 9_400L..11_100L, 12_000L..15_050L, 15_400L..16_000L)
    // A breath in the pause: voice, but not loud.
    private val sungWithBreath = voice(20_000, 9_400L..11_100L, 11_650L..11_850L, 12_000L..15_050L, 15_400L..16_000L)

    @Test
    fun fill_movesAWordWithNoLength_ToWhereTheVoiceComesBack() {
        val out = AlignRepair.fill(firstLine, sungWithBreath, sung)
        val page = out[5]
        assertEquals(12_000L, page.startMs) // not at the end of the phrase before, nor on the breath
        assertEquals(12_480L, page.endMs) // and on to に, the voice carrying on
    }

    @Test
    fun fill_carriesEachWordOnToTheNext_WhileTheVoiceDoes() {
        val out = AlignRepair.fill(firstLine, sung, sung)
        // の ends where the model ended it (な is next here, 720 ms on, voice all along): carried to な's start.
        assertEquals(10_720L, out[3].endMs)
        // し ends at ふ's start; ふ, which had no length, is given one up to れ.
        assertEquals(13_120L, out[8].endMs)
        assertEquals(13_280L, out[9].endMs)
        // だ had no length and the voice only starts with れ: a character's worth, not carried.
        assertEquals(9_280L + 150, out[0].endMs)
        // No word is left without a length.
        assertTrue(out.all { it.endMs > it.startMs })
    }

    @Test
    fun fill_holdsALinesLastWord_WhileTheVoiceGoesOn() {
        val out = AlignRepair.fill(firstLine, sung, sung)
        // い ended at 15.0 s; the voice goes on to 15.05.
        assertEquals(15_060L, out[11].endMs)
        // Never into the next line's first word.
        val held = AlignRepair.fill(firstLine, voice(20_000, 9_400L..16_000L), null)
        assertEquals(15_360L, held[11].endMs)
    }

    @Test
    fun fill_withoutTheVoice_onlyGivesLengthsToWordsWithNone() {
        val out = AlignRepair.fill(firstLine, null, null)
        assertEquals(11_040L, out[5].startMs)
        assertEquals(11_040L + 150, out[5].endMs)
        assertEquals(firstLine[1], out[1])
    }

    @Test
    fun untangle_sharesOutWordsPiledOntoOneInstant_WithTheWordThatTookTheirTime() {
        // 日に日に近づく as the PC timed it: に stretched over the second 日に, which piled onto 近's start.
        val line = listOf(
            u("日", 22_640, 22_800, 0), u("に", 22_800, 23_200, 0), u("日", 23_360, 23_360, 0), u("に", 23_360, 23_360, 0),
            u("近", 23_360, 23_680, 0), u("づ", 23_680, 23_840, 0), u("く", 23_840, 23_920, 0),
        )
        val sure = FloatArray(line.size) { 0.5f }
        val out = AlignRepair.untangle(line, sure, voice(30_000, 22_700L..25_800L))
        // に, 日, に and 近 share 22.80–23.68 s evenly, a syllable each.
        assertEquals(listOf(22_800L, 23_020L, 23_240L, 23_460L), out.subList(1, 5).map { it.startMs })
        assertEquals(23_680L, out[4].endMs)
        assertEquals(line[0], out[0])
        assertEquals(line.drop(5), out.drop(5))
    }

    @Test
    fun untangle_spreadsALineTheModelGuessedAbout_AlongTheVoice() {
        // 天使になっちゃう気がした: certainty 0.00–0.03 throughout, half of it piled on one instant. The voice: 138.4–
        // 140.0 s, a pause, 140.4–142.0 s; the next line at 142.3 s.
        val text = "天使になっちゃう気がした"
        val line = text.mapIndexed { k, c -> u(c.toString(), 138_400L + minOf(k, 4) * 190, 138_400L + minOf(k, 4) * 190, 0) } +
            listOf(u("次", 142_300, 142_500, 1))
        val certainty = FloatArray(line.size) { if (it < text.length) 0.02f else 0.6f }
        val voiced = voice(150_000, 138_400L until 140_000L, 140_400L until 142_000L, 142_300L until 143_000L)
        val out = AlignRepair.untangle(line, certainty, voiced)
        val spread = out.take(text.length)
        assertEquals(138_400L, spread.first().startMs)
        assertEquals(142_000L, spread.last().endMs) // up to where the voice stops before the next line
        assertTrue(spread.zipWithNext().all { (a, b) -> b.startMs >= a.endMs && a.endMs > a.startMs })
        // Nothing is placed in the pause.
        assertTrue(spread.none { it.startMs in 140_020L until 140_400L })
        assertEquals(line.last(), out.last())
    }

    @Test
    fun untangle_spreadsADoubtfulStretch_BetweenTheSureWordsAroundIt() {
        // 正解は How low?Hey Hello?分からない: the model was sure of 正解 and of ない, not of what's between.
        val line = listOf(
            u("正", 150_960, 151_360, 0), u("解", 151_360, 151_600, 0), u("は", 151_600, 152_000, 0),
            u("How", 152_640, 152_640, 0), u("low", 152_640, 152_720, 0), u("Hey", 153_040, 153_040, 0),
            u("Hello", 153_360, 153_840, 0), u("分", 153_840, 153_840, 0), u("か", 153_840, 153_840, 0),
            u("ら", 154_400, 154_400, 0), u("な", 154_400, 154_640, 0), u("い", 154_640, 154_640, 0),
        )
        val certainty = floatArrayOf(0.28f, 0.18f, 0.06f, 0.03f, 0.05f, 0.04f, 0.05f, 0.03f, 0.10f, 0.07f, 0.19f, 0.46f)
        val out = AlignRepair.untangle(line, certainty, voice(160_000, 150_000L..155_000L))
        // は … ら share 151.60–154.40 s by syllables (Hello two, the rest one each: nine).
        assertEquals(151_600L, out[2].startMs)
        assertEquals(154_400L, out[9].endMs)
        val hello = out[6].endMs - out[6].startMs
        val how = out[3].endMs - out[3].startMs
        assertTrue("Hello ($hello ms) twice How ($how ms)", hello in (how * 2 - 40)..(how * 2 + 40))
        assertEquals(line.take(2), out.take(2))
        assertEquals(line.drop(10), out.drop(10))
    }

    @Test
    fun untangle_leavesTheFirstLineAsItWas() {
        // Words with no length but not piled on the next (だ, 頁, ふ) are fill's: moved to the voice, given lengths.
        assertEquals(firstLine, AlignRepair.untangle(firstLine, FloatArray(firstLine.size) { 0.4f }, sung))
        assertEquals(firstLine, AlignRepair.untangle(firstLine, null, sung))
    }

    @Test
    fun pickByLine_takesTheWrittenKanji_WhereTheReadingLeftTheModelGuessing() {
        // 春風で with the dictionary's しゅんぷう (the model lost, 2 s early), and 揺れる花 that the reading served well.
        val byReading = listOf(u("春", 15_820, 15_820, 0), u("風", 15_820, 15_900, 0), u("で", 17_500, 18_540, 0), u("揺", 18_700, 19_180, 1), u("れ", 19_260, 19_420, 1))
        val asWritten = listOf(u("春", 17_500, 17_820, 0), u("風", 17_820, 18_200, 0), u("で", 18_200, 18_600, 0), u("揺", 18_300, 18_400, 1), u("れ", 18_400, 18_500, 1))
        val (units, cert) = AlignRepair.pickByLine(
            byReading, floatArrayOf(0.07f, 0.09f, 0.09f, 0.13f, 0.29f),
            asWritten, floatArrayOf(0.40f, 0.48f, 0.30f, 0.10f, 0.20f),
        )
        assertEquals(asWritten.take(3), units.take(3))
        assertEquals(byReading.drop(3), units.drop(3)) // surer by reading: kept
        assertEquals(0.48f, cert[1])
        assertEquals(0.29f, cert[4])
        // Barely surer as written is not enough to switch.
        val (close, _) = AlignRepair.pickByLine(byReading.take(1), floatArrayOf(0.30f), asWritten.take(1), floatArrayOf(0.33f))
        assertEquals(byReading.take(1), close)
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
