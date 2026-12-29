package com.prism.music.family

import com.prism.family.FamilyDoor
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.ui.floating.FloatingLyricsRules

/**
 * A song's whole lyrics as the family door hands them over ([FamilyDoor.LINES] and [FamilyDoor.LINE_TIMES]; [times] null: these
 * have none). With times, the entry at any moment is what [FloatingLyricsRules.shownAt] shows then, an empty one for its break.
 */
internal data class DoorWords(val lines: List<String>, val times: List<Long>?) {
    companion object {
        /** [shift]: added to the place in the song to get the lyrics' time. Null: no words in them, or too many. */
        fun of(lyrics: Lyrics, shift: Long): DoorWords? {
            val words = if (lyrics.synced && FloatingLyricsRules.follows(lyrics.lines)) timed(lyrics.lines, shift) else plain(lyrics.lines)
            return words.takeIf { w -> w.lines.any { it.isNotEmpty() } && w.lines.size <= FamilyDoor.MAX_LINES && w.lines.sumOf { it.length } <= FamilyDoor.MAX_LETTERS }
        }

        private fun wordsOf(line: LyricLine) = if (line.isGap) "" else line.text.trim()

        private fun plain(all: List<LyricLine>): DoorWords {
            val lines = ArrayList<String>()
            for (line in all) wordsOf(line).let { if (it.isNotEmpty() || lines.lastOrNull()?.isNotEmpty() == true) lines += it }
            if (lines.lastOrNull()?.isEmpty() == true) lines.removeAt(lines.lastIndex)
            return DoorWords(lines, null)
        }

        private fun timed(all: List<LyricLine>, shift: Long): DoorWords {
            val lines = ArrayList<String>()
            val times = ArrayList<Long>()
            fun add(text: String, ms: Long) {
                // One break is enough, however it was written down.
                if (text.isEmpty() && lines.lastOrNull()?.isEmpty() == true) return
                lines += text
                times += ms - shift
            }
            // Without a time a line is never sung. One written down too late begins with the line before it, as it does on screen.
            val placed = all.filter { it.timeMs >= 0 }
            val starts = placed.runningFold(0L) { last, line -> maxOf(last, line.timeMs) }.drop(1)
            for ((i, line) in placed.withIndex()) {
                val text = wordsOf(line)
                add(text, starts[i])
                if (text.isEmpty() || line.endMs <= 0) continue
                val over = maxOf(line.endMs + FloatingLyricsRules.LINE_HOLD_MS, starts[i])
                if (i == placed.lastIndex || starts[i + 1] > over) add("", over)
            }
            return DoorWords(lines, times)
        }
    }
}
