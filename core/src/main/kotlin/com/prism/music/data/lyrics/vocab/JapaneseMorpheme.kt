package com.prism.music.data.lyrics.vocab

/**
 * A single morphological token from SudachiDict or Kuromoji IPADIC, carrying both its in-context surface/reading
 * and its dictionary/normalized base form for accurate dictionary lookup.
 */
data class JapaneseMorpheme(
    val surface: String,
    val start: Int,
    val end: Int,
    val dictionaryForm: String,
    val normalizedForm: String,
    /** Contextual reading in hiragana. */
    val reading: String,
    val pos1: String,
    val pos2: String = "",
    val conjugationType: String = "",
    val conjugationForm: String = "",
)
