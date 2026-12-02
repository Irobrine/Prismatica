package com.prism.music.bridge

import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.LyricPart
import com.prism.music.data.lyrics.LyricWord
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.prefs.LyricsSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/** LYRICS as the PC reads it (docs/pc-bridge.md): kind, offset, lines, words and background words, byte for byte. */
class BridgeLyricsTest {
    private fun read(m: ByteArray): ByteBuffer = ByteBuffer.wrap(m, 5, m.size - 5).slice().order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteBuffer.str() = String(ByteArray(short.toInt() and 0xFFFF).also { get(it) }, Charsets.UTF_8)

    /** Word-synced with backing vocals: every word with its times, the offset as given (negative too). */
    @Test fun wordSyncedLyricsGoWithEveryWord() {
        val lyrics = Lyrics(
            LyricsSource.LRCLIB, true,
            listOf(
                LyricLine(1000, "Hello world", endMs = 2500, words = listOf(LyricWord(1000, 1500, "Hello "), LyricWord(1500, 2500, "world")),
                    background = listOf(LyricWord(2000, 2400, "(ooh)"))),
                LyricLine(3000, "", endMs = 6000, isGap = true),
                LyricLine(6000, "Second voice", endMs = 7000, alignEnd = true),
            ),
        )
        val b = read(BridgeLists.encodeLyrics("song1", lyrics, -250))
        assertEquals("song1", b.str())
        assertEquals(3, b.get().toInt())
        assertEquals(LyricsSource.LRCLIB.label, b.str())
        assertEquals(-250, b.int)
        assertEquals(3, b.short.toInt())
        // Line 1.
        assertEquals(1000, b.int); assertEquals(2500, b.int); assertEquals("Hello world", b.str()); assertEquals(0, b.get().toInt())
        assertEquals(2, b.short.toInt())
        assertEquals(1000, b.int); assertEquals(1500, b.int); assertEquals("Hello ", b.str())
        assertEquals(1500, b.int); assertEquals(2500, b.int); assertEquals("world", b.str())
        assertEquals(1, b.short.toInt())
        assertEquals(2000, b.int); assertEquals(2400, b.int); assertEquals("(ooh)", b.str())
        // The gap, and the second voice's line (flags).
        assertEquals(3000, b.int); assertEquals(6000, b.int); assertEquals("", b.str()); assertEquals(1, b.get().toInt())
        assertEquals(0, b.short.toInt()); assertEquals(0, b.short.toInt())
        assertEquals(6000, b.int); assertEquals(7000, b.int); assertEquals("Second voice", b.str()); assertEquals(2, b.get().toInt())
        assertEquals(0, b.short.toInt()); assertEquals(0, b.short.toInt())
        // No word timed in parts.
        assertEquals(0, b.short.toInt())
        assertEquals(0, b.remaining())
    }

    /** Words timed in parts (Japanese, a character each) follow the lines, by line and word; untimed words don't. */
    @Test fun wordPartsFollowTheLines() {
        val sung = LyricWord(1000, 1600, "恋して", listOf(LyricPart(1000, 1200, 1), LyricPart(1200, 1400, 1), LyricPart(1400, 1600, 1)))
        val lyrics = Lyrics(
            LyricsSource.LRCLIB, true,
            listOf(LyricLine(1000, "君に恋して", endMs = 1600, words = listOf(LyricWord(600, 1000, "君に"), sung),
                background = listOf(LyricWord(1000, 1400, "ああ", listOf(LyricPart(1000, 1200, 1), LyricPart(1200, 1400, 1)))))),
        )
        val b = read(BridgeLists.encodeLyrics("jp", lyrics, 0))
        b.str(); b.get(); b.str(); b.int
        assertEquals(1, b.short.toInt())
        b.int; b.int; b.str(); b.get()
        repeat(b.short.toInt()) { b.int; b.int; b.str() }
        repeat(b.short.toInt()) { b.int; b.int; b.str() }
        assertEquals(2, b.short.toInt())
        assertEquals(0, b.short.toInt()); assertEquals(1, b.short.toInt()); assertEquals(0, b.get().toInt()); assertEquals(3, b.short.toInt())
        for (i in 0 until 3) { assertEquals(1000 + 200 * i, b.int); assertEquals(1200 + 200 * i, b.int); assertEquals(1, b.short.toInt()) }
        assertEquals(0, b.short.toInt()); assertEquals(0, b.short.toInt()); assertEquals(1, b.get().toInt()); assertEquals(2, b.short.toInt())
        repeat(2) { b.int; b.int; b.short }
        assertEquals(0, b.remaining())
    }

    /** LYRICS_EXTRA: the romanized lines with their words, then furigana spans within the text the PC has. */
    @Test fun romanizationAndFurigana() {
        val lines = listOf(LyricLine(1000, "君の名前", endMs = 2000), LyricLine(2000, "la", endMs = 3000))
        val roman = listOf(LyricLine(1000, "kimi no namae", endMs = 2000, words = listOf(LyricWord(1000, 1500, "kimi no "), LyricWord(1500, 2000, "namae"))), null)
        val ruby = listOf(listOf(com.prism.music.data.lyrics.RubySpan(0, 1, "きみ"), com.prism.music.data.lyrics.RubySpan(2, 4, "なまえ"), com.prism.music.data.lyrics.RubySpan(3, 9, "x")), emptyList())
        val b = read(BridgeLists.encodeExtras("jp", lines, com.prism.music.data.prefs.RomanizeMode.UNDER, true, roman, ruby))
        assertEquals("jp", b.str()); assertEquals(1, b.get().toInt()); assertEquals(1, b.get().toInt())
        assertEquals(1, b.short.toInt())
        assertEquals(0, b.short.toInt()); assertEquals("kimi no namae", b.str())
        assertEquals(2, b.short.toInt())
        assertEquals(1000, b.int); assertEquals(1500, b.int); assertEquals("kimi no ", b.str())
        assertEquals(1500, b.int); assertEquals(2000, b.int); assertEquals("namae", b.str())
        assertEquals(0, b.short.toInt())
        // Furigana: line 0's two spans (the one past the text is left out).
        assertEquals(1, b.short.toInt())
        assertEquals(0, b.short.toInt()); assertEquals(2, b.short.toInt())
        assertEquals(0, b.short.toInt()); assertEquals(1, b.short.toInt()); assertEquals("きみ", b.str())
        assertEquals(2, b.short.toInt()); assertEquals(4, b.short.toInt()); assertEquals("なまえ", b.str())
        assertEquals(0, b.short.toInt()) // no translations
        assertEquals(0, b.remaining())
        // Romanization off: no lines, the furigana still.
        val off = read(BridgeLists.encodeExtras("jp", lines, com.prism.music.data.prefs.RomanizeMode.OFF, false, roman, null))
        off.str(); assertEquals(0, off.get().toInt()); off.get(); assertEquals(0, off.short.toInt()); assertEquals(0, off.short.toInt()); assertEquals(0, off.short.toInt()); assertEquals(0, off.remaining())
        // Translations: line by line, after the rest.
        val tr = read(BridgeLists.encodeExtras("jp", lines, com.prism.music.data.prefs.RomanizeMode.OFF, false, null, null, listOf("Your name", null)))
        tr.str(); tr.get(); tr.get(); tr.short; tr.short
        assertEquals(1, tr.short.toInt()); assertEquals(0, tr.short.toInt()); assertEquals("Your name", tr.str()); assertEquals(0, tr.remaining())
    }

    /** Line-synced, plain and none: kinds 2, 1 and 0 (none has no lines). A line without an end says 0. */
    @Test fun kinds() {
        val lines = listOf(LyricLine(500, "One"), LyricLine(1500, "Two"))
        assertEquals(2, read(BridgeLists.encodeLyrics("a", Lyrics(LyricsSource.LRCLIB, true, lines), 0)).let { it.str(); it.get().toInt() })
        assertEquals(1, read(BridgeLists.encodeLyrics("a", Lyrics(LyricsSource.GENIUS, false, lines), 0)).let { it.str(); it.get().toInt() })
        val none = read(BridgeLists.encodeLyrics("a", null, 0))
        none.str(); assertEquals(0, none.get().toInt()); none.str(); none.int
        assertEquals(0, none.short.toInt())
        assertEquals(0, none.short.toInt())
        assertEquals(0, none.remaining())
        val b = read(BridgeLists.encodeLyrics("a", Lyrics(LyricsSource.LRCLIB, true, lines), 0))
        b.str(); b.get(); b.str(); b.int; b.short
        assertEquals(500, b.int); assertEquals("no end: 0", 0, b.int)
    }
}
