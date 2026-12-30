package com.prism.music.data.lyrics.vocab

/** Desktop stand-in for Android's Japanese vocabulary mining token (`JapaneseWordMiner.kt`). */
data class MinableWord(
    val id: String = "",
    val surface: String = "",
    val dictionaryForm: String = "",
    val reading: String = "",
    val start: Int = 0,
    val end: Int = 0,
)
