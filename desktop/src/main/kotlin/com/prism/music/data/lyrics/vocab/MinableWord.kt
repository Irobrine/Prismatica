package com.prism.music.data.lyrics.vocab

import com.prism.music.data.lyrics.isKanji

/** A single grammatical piece in a conjugated Japanese word (e.g. stem + auxiliary). */
data class MorphemeStep(
    val surface: String,
    val lemma: String,
    val role: String,
)

/**
 * Desktop stand-in for Android's Japanese vocabulary mining token (`JapaneseWordMiner.kt`), kept compatible with the
 * original desktop stub (`id`, `dictionaryForm`) and the phone's fields (`lemma`, `normalizedForm`, `lemmaReading`, `pos`).
 */
data class MinableWord(
    val id: String = "",
    val surface: String = "",
    val dictionaryForm: String = "",
    val reading: String = "",
    val start: Int = 0,
    val end: Int = 0,
    val lemma: String = dictionaryForm.ifBlank { surface },
    val normalizedForm: String = dictionaryForm.ifBlank { surface },
    val lemmaReading: String? = reading.takeIf { it.isNotBlank() },
    val pos: String = "",
    val conjugation: String? = null,
    val breakdown: List<MorphemeStep> = emptyList(),
) {
    /** Distinct kanji characters appearing in [lemma] or [surface], in order of appearance. */
    val kanjiList: List<Char>
        get() {
            val source = if (lemma.any(::isKanji)) lemma else surface
            val seen = LinkedHashSet<Char>()
            for (c in source) {
                if (isKanji(c) && c != '々' && c != '〆' && c != 'ヶ') seen += c
            }
            return seen.toList()
        }
}
