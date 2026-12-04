package com.prism.music

import com.prism.music.data.enhance.AlignLanguage
import com.prism.music.data.enhance.AlignedUnit
import com.prism.music.data.enhance.LyricsUnits
import com.prism.music.data.lyrics.RubySpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The aligner's units and the words they're shown as, for the scripts the feature claims. */
class LyricsUnitsTest {
    @Test fun englishWordsKeepPunctuationAndSpaces() {
        val text = "Hello, world! It's 2026."
        val units = LyricsUnits.units(text, AlignLanguage.ENGLISH)
        assertEquals(listOf("Hello", "world", "It's", "2026"), units.map { it.clean })
        val timed = units.mapIndexed { i, u -> AlignedUnit(u.clean, u.start, u.end, u.group, i * 500L, i * 500L + 400, u.line) }
        val words = LyricsUnits.buildWords(timed, text)
        assertEquals(text, words.joinToString("") { it.text })
        assertEquals(listOf("Hello, ", "world! ", "It's ", "2026."), words.map { it.text })
    }

    /**
     * For the PC's aligner, a character at a time: the real song's first line had だれかのたいせつ and しふれてみたい as
     * one unit each, spread evenly over one span, and both rushed. The words shown stay the same.
     */
    @Test fun thePcTimesJapaneseACharacterAtATime_InTheSameWords() {
        val text = "だれかのたいせつな頁に少しふれてみたい"
        val ruby = listOf(RubySpan(9, 10, "ページ"), RubySpan(11, 12, "すこ"))
        val units = LyricsUnits.units(text, AlignLanguage.JAPANESE, ruby)
        assertTrue(units.any { it.clean == "だれかのたいせつ" })
        val chars = LyricsUnits.perCharacter(units, AlignLanguage.JAPANESE)
        assertEquals(text.length, chars.size)
        assertEquals(text.map { it.toString() }, chars.map { it.clean })
        assertEquals(units.first().group, chars[0].group) // だ and つ: the same word as before
        assertEquals(units.first().group, chars[7].group)
        assertEquals("ページ", chars[9].spoken) // 頁 read as it's sung
        assertEquals("すこ", chars[11].spoken)
        // Timed a character apiece, the word lights character by character.
        val timed = chars.mapIndexed { i, u -> AlignedUnit(u.clean, u.start, u.end, u.group, 9_400L + i * 190, 9_400L + i * 190 + 180, u.line) }
        val words = LyricsUnits.buildWords(timed, text)
        assertEquals(text, words.joinToString("") { it.text })
        val first = words.first()
        assertEquals(8, first.parts.size)
        assertEquals(9_400L + 7 * 190, first.parts.last().startMs)
        // English stays a word at a time.
        val en = LyricsUnits.units("Hello world", AlignLanguage.ENGLISH)
        assertEquals(en, LyricsUnits.perCharacter(en, AlignLanguage.ENGLISH))
    }

    @Test fun japaneseIsSplitByScriptRun() {
        val text = "今日はいい天気ですね"
        val units = LyricsUnits.units(text, AlignLanguage.JAPANESE)
        assertEquals(listOf("今日", "は", "いい", "天気", "です", "ね"), units.map { it.clean })
        val timed = units.mapIndexed { i, u -> AlignedUnit(u.clean, u.start, u.end, u.group, i * 400L, i * 400L + 350, u.line) }
        val words = LyricsUnits.buildWords(timed, text)
        assertEquals(text, words.joinToString("") { it.text })
    }

    @Test fun aReadingIsWhatTheModelSeesAndTheKanjiWhatIsShown() {
        val text = "轍の道"
        val ruby = listOf(RubySpan(0, 1, "わだち"))
        val units = LyricsUnits.units(text, AlignLanguage.JAPANESE, ruby)
        // Display and offsets are exactly as without readings.
        assertEquals(listOf("轍", "の", "道"), units.map { it.clean })
        assertEquals(listOf(0, 1, 2), units.map { it.start })
        // The model is given what is sung instead.
        assertEquals(listOf("わだち", "の", "道"), units.map { it.spoken })
        // A line with no readings is untouched, unit for unit.
        val plain = LyricsUnits.units(text, AlignLanguage.JAPANESE)
        assertEquals(plain.map { it.clean }, plain.map { it.spoken })
    }

    @Test fun chineseIsTimedByCharacterAndGroupedIntoWords() {
        val text = "今天天气很好"
        val units = LyricsUnits.units(text, AlignLanguage.CHINESE)
        assertEquals(text.toList().map { it.toString() }, units.map { it.clean })
        val timed = units.mapIndexed { i, u -> AlignedUnit(u.clean, u.start, u.end, u.group, i * 200L, i * 200L + 180, u.line) }
        val words = LyricsUnits.buildWords(timed, text)
        assertEquals(text, words.joinToString("") { it.text })
        // ICU or the fallback both group more than one character here; a single-char-per-word result would lose the
        // word-level promise of the feature.
        assertTrue("Chinese words should be grouped: ${words.map { it.text }}", words.size < units.size)
    }

    @Test fun koreanKeepsEojeolAndPunctuation() {
        val text = "오늘 날씨가 정말 좋네요."
        val units = LyricsUnits.units(text, AlignLanguage.KOREAN)
        assertEquals(listOf("오늘", "날씨가", "정말", "좋네요"), units.map { it.clean })
        val timed = units.mapIndexed { i, u -> AlignedUnit(u.clean, u.start, u.end, u.group, i * 500L, i * 500L + 450, u.line) }
        val words = LyricsUnits.buildWords(timed, text)
        assertEquals(text, words.joinToString("") { it.text })
    }

    @Test fun languageComesFromTheScript() {
        assertEquals(AlignLanguage.JAPANESE, AlignLanguage.of("今日はいい天気"))
        assertEquals(AlignLanguage.CHINESE, AlignLanguage.of("今天天气很好"))
        assertEquals(AlignLanguage.KOREAN, AlignLanguage.of("오늘 날씨"))
        assertEquals(AlignLanguage.ENGLISH, AlignLanguage.of("Hello world"))
        assertNotNull(AlignLanguage.of("Mixed 今日 text"))
    }
}
