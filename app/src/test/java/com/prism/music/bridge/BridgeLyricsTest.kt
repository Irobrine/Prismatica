package com.prism.music.bridge

import com.prism.music.data.lyrics.LyricLine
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
        assertEquals(0, b.remaining())
    }

    /** Line-synced, plain and none: kinds 2, 1 and 0 (none has no lines). A line without an end says 0. */
    @Test fun kinds() {
        val lines = listOf(LyricLine(500, "One"), LyricLine(1500, "Two"))
        assertEquals(2, read(BridgeLists.encodeLyrics("a", Lyrics(LyricsSource.LRCLIB, true, lines), 0)).let { it.str(); it.get().toInt() })
        assertEquals(1, read(BridgeLists.encodeLyrics("a", Lyrics(LyricsSource.GENIUS, false, lines), 0)).let { it.str(); it.get().toInt() })
        val none = read(BridgeLists.encodeLyrics("a", null, 0))
        none.str(); assertEquals(0, none.get().toInt()); none.str(); none.int
        assertEquals(0, none.short.toInt())
        assertEquals(0, none.remaining())
        val b = read(BridgeLists.encodeLyrics("a", Lyrics(LyricsSource.LRCLIB, true, lines), 0))
        b.str(); b.get(); b.str(); b.int; b.short
        assertEquals(500, b.int); assertEquals("no end: 0", 0, b.int)
    }
}
