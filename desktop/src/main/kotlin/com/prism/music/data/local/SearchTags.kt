package com.prism.music.data.local

import com.prism.music.data.model.Song

/**
 * Desktop stand-in for Android's `SearchTags` (Japanese/CJK Latin reading tags used by `HistorySearch` & `LibraryFind`).
 * Returns empty tags when no phone dictionary is loaded so pure-Kotlin shared search compiles and runs cleanly.
 */
object SearchTags {
    @Volatile var readerVersion: Int = 0
        private set

    fun forText(text: String): List<String> = emptyList()
    fun forTitle(title: String): List<String> = emptyList()
    fun textFor(song: Song, titleTags: List<String> = emptyList(), artistTags: List<String> = emptyList(), albumTags: List<String> = emptyList()): String =
        buildString {
            append(song.title)
            if (song.artistText.isNotBlank()) append(' ').append(song.artistText)
            song.album?.title?.takeIf { it.isNotBlank() }?.let { append(' ').append(it) }
            for (t in titleTags) append(' ').append(t)
            for (t in artistTags) append(' ').append(t)
            for (t in albumTags) append(' ').append(t)
        }
}
