package com.prism.music.data.lyrics.vocab

import com.prism.music.data.lyrics.RubySpan
import com.prism.music.data.lyrics.isKanji
import com.prism.music.data.lyrics.roman.Kana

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

/** A single grammatical piece in a conjugated Japanese word (e.g. 忘れ [忘れる: stem] + られ [potential/passive] + なかっ [negative] + た [past]). */
data class MorphemeStep(
    val surface: String,
    val lemma: String,
    val role: String,
)

/**
 * A tappable, minable Japanese word span in a lyric line.
 * [start] (inclusive) and [end] (exclusive) are character offsets into the displayed lyric line text.
 */
data class MinableWord(
    val start: Int,
    val end: Int,
    /** Exact text as written in the lyric line (may be inflected, e.g. 食べられなかった). */
    val surface: String,
    /** Dictionary / lemma form for lookup (e.g. 食べる). */
    val lemma: String,
    /** Normalized form from Sudachi (e.g. 分かる for わかる), or [lemma] when unavailable. */
    val normalizedForm: String,
    /** Contextual reading of [surface] in hiragana (honoring source furigana when present). */
    val reading: String,
    /** Estimated hiragana reading of [lemma], used to disambiguate homographs in JMdict/Jisho. */
    val lemmaReading: String?,
    /** Primary Japanese part-of-speech tag (e.g. 名詞, 動詞, 形容詞, 形状詞, 副詞). */
    val pos: String,
    /** Optional human-readable conjugation note when [surface] differs from [lemma]. */
    val conjugation: String? = null,
    /** Step-by-step morpheme breakdown for conjugated words and suru-verbs. */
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

/**
 * Extracts cohesive, accurate [MinableWord] spans from a Japanese lyric line.
 *
 * When a morphological analyzer (SudachiDict or Kuromoji IPADIC) is available, this groups inflected verb/adjective
 * stems and suru-verb nouns with their attached auxiliaries while keeping the exact dictionary lemma, normalized form,
 * step-by-step grammar breakdown, and contextual reading. When no analyzer is downloaded yet, it falls back to
 * script-boundary segmentation so words remain tappable for online lookup.
 */
object JapaneseWordMiner {

    private val CONTENT_POS = setOf(
        "名詞", "代名詞", "動詞", "形容詞", "形状詞", "副詞", "連体詞", "接続詞", "感動詞", "カスタム名詞",
    )

    private val SKIP_POS2 = setOf(
        "非自立", "非自立可能", "接尾", "接尾辞", "数", "数詞",
    )

    private val INFLECTABLE_POS = setOf("動詞", "形容詞", "形状詞")

    private val SURU_NOUN_POS2 = setOf("サ変接続", "サ変可能")

    /**
     * Mines tappable words from [text].
     * [morphemes] are from Sudachi or Kuromoji (empty if neither dictionary is downloaded).
     * [sourceRuby] are explicit source furigana spans (e.g. KuGou `宇宙(そら)`), which override dictionary readings.
     */
    fun mine(
        text: String,
        morphemes: List<JapaneseMorpheme>,
        sourceRuby: List<RubySpan> = emptyList(),
    ): List<MinableWord> {
        if (text.isBlank()) return emptyList()
        if (morphemes.isEmpty()) return mineFallback(text, sourceRuby)

        val out = ArrayList<MinableWord>()
        var i = 0
        while (i < morphemes.size) {
            val m = morphemes[i]
            if (m.start < 0 || m.end > text.length || m.start >= m.end) {
                i++
                continue
            }
            val surface = text.substring(m.start, m.end)
            if (!isMinableToken(m, surface)) {
                i++
                continue
            }

            // Group inflected verbs, adjectives, and suru-verb nouns (e.g. 約束 + し + た -> 約束した, 愛 + し + て + る -> 愛してる)
            // with immediately following auxiliaries / conjunctive particles.
            var end = m.end
            val readingBuilder = StringBuilder(m.reading.ifBlank { Kana.toHiragana(surface) })
            val attached = ArrayList<JapaneseMorpheme>()
            val isSuruVerb = isSuruVerbStart(m, morphemes.getOrNull(i + 1), text.length)
            if (m.pos1 in INFLECTABLE_POS || isSuruVerb) {
                var j = i + 1
                if (isSuruVerb) {
                    val suru = morphemes[j]
                    end = suru.end
                    val suruSurface = text.substring(suru.start, suru.end)
                    readingBuilder.append(suru.reading.ifBlank { Kana.toHiragana(suruSurface) })
                    attached += suru
                    j++
                }
                while (j < morphemes.size) {
                    val next = morphemes[j]
                    if (next.start != end || next.end > text.length) break
                    if (!attachesToInflection(next)) break
                    end = next.end
                    val nextSurface = text.substring(next.start, next.end)
                    readingBuilder.append(next.reading.ifBlank { Kana.toHiragana(nextSurface) })
                    attached += next
                    j++
                }
                i = j
            } else {
                i++
            }

            val fullSurface = text.substring(m.start, end)
            val lemma = m.dictionaryForm.takeIf { it.isNotBlank() && it != "*" } ?: m.surface
            val normalized = m.normalizedForm.takeIf { it.isNotBlank() && it != "*" } ?: lemma
            val rawContextual = readingBuilder.toString()
            val contextualReading = applySourceRuby(text, m.start, end, rawContextual, sourceRuby)

            val baseReading = applySourceRuby(
                text, m.start, m.end,
                m.reading.ifBlank { Kana.toHiragana(m.surface) },
                sourceRuby,
            )
            val lemmaReading = inferLemmaReading(m.surface, baseReading, lemma)
            val conjugation = if (fullSurface != lemma) describeConjugation(m, attached, isSuruVerb) else null
            val breakdown = if (attached.isNotEmpty()) buildBreakdown(m, attached) else emptyList()

            out += MinableWord(
                start = m.start,
                end = end,
                surface = fullSurface,
                lemma = lemma,
                normalizedForm = normalized,
                reading = contextualReading,
                lemmaReading = lemmaReading,
                pos = if (isSuruVerb) "動詞" else m.pos1,
                conjugation = conjugation,
                breakdown = breakdown,
            )
        }
        return out
    }

    private fun isSuruVerbStart(m: JapaneseMorpheme, next: JapaneseMorpheme?, textLength: Int): Boolean {
        if (next == null || next.start != m.end || next.end > textLength) return false
        if (m.pos1 != "名詞" || m.pos2 !in SURU_NOUN_POS2) return false
        return next.pos1 == "動詞" && (next.dictionaryForm == "する" || next.dictionaryForm == "為る")
    }

    private fun isMinableToken(m: JapaneseMorpheme, surface: String): Boolean {
        if (surface.isBlank()) return false
        if (surface.none { isJapaneseChar(it) }) return false
        if (m.pos1 !in CONTENT_POS) return false
        if (m.pos2 in SKIP_POS2 && surface.none(::isKanji)) return false
        // Skip single hiragana characters that are not kanji (usually particles/auxiliaries misclassified or noise)
        if (surface.length == 1 && isHiraganaChar(surface[0])) return false
        return true
    }

    private fun attachesToInflection(next: JapaneseMorpheme): Boolean {
        if (next.pos1 == "助動詞") return true
        if (next.pos1 == "助詞" && next.pos2 == "接続助詞" && next.surface in setOf("て", "で", "ちゃ", "じゃ", "ば")) return true
        if (next.pos1 == "動詞" && (next.pos2 == "接尾" || next.pos2 == "接尾辞") &&
            next.dictionaryForm in setOf("られる", "れる", "させる", "せる", "ちゃう", "じゃう")
        ) return true
        if (next.pos1 == "動詞" && (next.pos2 == "非自立" || next.pos2 == "非自立可能") &&
            next.dictionaryForm in setOf("いる", "居る", "てる", "しまう", "仕舞う", "おく", "置く", "みる", "見る", "くる", "来る", "いく", "行く")
        ) return true
        return false
    }

    /**
     * Infers the hiragana reading of [lemma] given the inflected [surface] and its contextual [reading].
     * Example: surface="泣い", reading="ない", lemma="泣く" -> "なく".
     * Example: surface="美しかっ", reading="うつくしかっ", lemma="美しい" -> "うつくしい".
     */
    internal fun inferLemmaReading(surface: String, reading: String, lemma: String): String? {
        val hiraganaReading = Kana.toHiragana(reading)
        if (hiraganaReading.isBlank()) return null
        if (surface == lemma) return hiraganaReading
        // Pure kana lemma: its reading is itself in hiragana
        if (lemma.none(::isKanji)) return Kana.toHiragana(lemma)

        // Find longest common prefix between surface and lemma (typically the kanji stem)
        var commonPrefix = 0
        val minLen = minOf(surface.length, lemma.length)
        while (commonPrefix < minLen && surface[commonPrefix] == lemma[commonPrefix]) {
            commonPrefix++
        }
        if (commonPrefix == 0) return null

        val surfaceSuffix = Kana.toHiragana(surface.substring(commonPrefix))
        val lemmaSuffix = Kana.toHiragana(lemma.substring(commonPrefix))
        // If the inflected suffix matches the end of the reading, swap it for the lemma's okurigana suffix
        return if (surfaceSuffix.isEmpty()) {
            hiraganaReading + lemmaSuffix
        } else if (hiraganaReading.endsWith(surfaceSuffix)) {
            hiraganaReading.dropLast(surfaceSuffix.length) + lemmaSuffix
        } else {
            null
        }
    }

    private fun applySourceRuby(
        lineText: String,
        wordStart: Int,
        wordEnd: Int,
        fallbackReading: String,
        sourceRuby: List<RubySpan>,
    ): String {
        if (sourceRuby.isEmpty()) return fallbackReading
        val overlapping = sourceRuby.filter { it.start >= wordStart && it.end <= wordEnd }
        if (overlapping.isEmpty()) return fallbackReading
        // If the source furigana covers the entire word, use it directly
        if (overlapping.size == 1 && overlapping[0].start == wordStart && overlapping[0].end == wordEnd) {
            return overlapping[0].reading
        }
        // Otherwise rebuild reading by splicing source furigana over kanji runs and keeping kana characters
        val sb = StringBuilder()
        var pos = wordStart
        for (span in overlapping.sortedBy { it.start }) {
            if (span.start > pos) {
                val between = lineText.substring(pos, span.start)
                if (between.any(::isKanji)) return fallbackReading
                sb.append(Kana.toHiragana(between))
            }
            sb.append(span.reading)
            pos = span.end
        }
        if (pos < wordEnd) {
            val tail = lineText.substring(pos, wordEnd)
            if (tail.any(::isKanji)) return fallbackReading
            sb.append(Kana.toHiragana(tail))
        }
        return sb.toString().ifBlank { fallbackReading }
    }

    private fun describeConjugation(base: JapaneseMorpheme, attached: List<JapaneseMorpheme>, isSuruVerb: Boolean): String? {
        val parts = ArrayList<String>()
        if (isSuruVerb) parts += "suru verb"
        val allSurfaces = attached.map { it.dictionaryForm.ifBlank { it.surface } }
        if (allSurfaces.any { it in setOf("られる", "れる") }) parts += "passive/potential"
        if (allSurfaces.any { it in setOf("させる", "せる") }) parts += "causative"
        if (allSurfaces.any { it in setOf("たい", "たがる") }) parts += "desiderative (-tai)"
        if (allSurfaces.any { it in setOf("ます") }) parts += "polite"
        if (allSurfaces.any { it in setOf("ない", "ぬ", "ん", "ず") }) parts += "negative"
        if (allSurfaces.any { it in setOf("た", "だ") }) parts += "past"
        if (allSurfaces.any { it in setOf("ちゃう", "じゃう") }) parts += "casual completive (-chau)"
        if (attached.any { it.surface in setOf("て", "で") }) {
            if (allSurfaces.any { it in setOf("いる", "居る", "てる") }) parts += "progressive (-te iru)"
            else if (allSurfaces.any { it in setOf("しまう", "仕舞う") }) parts += "completive (-te shimau)"
            else parts += "te-form"
        }
        if (parts.isEmpty() && base.conjugationForm.isNotBlank() && base.conjugationForm != "*") {
            return base.conjugationForm
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun buildBreakdown(base: JapaneseMorpheme, attached: List<JapaneseMorpheme>): List<MorphemeStep> {
        val out = ArrayList<MorphemeStep>(1 + attached.size)
        val baseLemma = base.dictionaryForm.takeIf { it.isNotBlank() && it != "*" } ?: base.surface
        out += MorphemeStep(base.surface, baseLemma, if (base.pos1 == "名詞") "noun stem" else "stem")
        for (a in attached) {
            val aLemma = a.dictionaryForm.takeIf { it.isNotBlank() && it != "*" } ?: a.surface
            val role = when (aLemma) {
                "する", "為る" -> "do (suru)"
                "られる", "れる" -> "potential/passive"
                "させる", "せる" -> "causative"
                "たい", "たがる" -> "want to (-tai)"
                "ます" -> "polite"
                "ない", "ぬ", "ん", "ず" -> "negative"
                "た", "だ" -> "past"
                "て", "で" -> "te-form"
                "ば" -> "conditional (-ba)"
                "いる", "居る", "てる" -> "progressive"
                "しまう", "仕舞う", "ちゃう", "じゃう" -> "completive"
                "おく", "置く" -> "in advance (-te oku)"
                "みる", "見る" -> "try (-te miru)"
                "くる", "来る" -> "come to (-te kuru)"
                "いく", "行く" -> "go on (-te iku)"
                "う", "よう" -> "volitional"
                "そう", "らしい", "みたい" -> "seems like"
                else -> a.pos1.ifBlank { "suffix" }
            }
            out += MorphemeStep(a.surface, aLemma, role)
        }
        return out
    }

    /**
     * Heuristic fallback segmentation when neither SudachiDict nor Kuromoji IPADIC is downloaded:
     * extracts kanji runs (plus trailing hiragana okurigana up to 2 chars if short) and katakana words.
     */
    internal fun mineFallback(text: String, sourceRuby: List<RubySpan> = emptyList()): List<MinableWord> {
        val out = ArrayList<MinableWord>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                isKanji(c) -> {
                    val start = i
                    while (i < text.length && isKanji(text[i])) i++
                    val surface = text.substring(start, i)
                    val reading = applySourceRuby(text, start, i, "", sourceRuby)
                    out += MinableWord(
                        start = start,
                        end = i,
                        surface = surface,
                        lemma = surface,
                        normalizedForm = surface,
                        reading = reading,
                        lemmaReading = reading.takeIf { it.isNotBlank() },
                        pos = "名詞",
                    )
                }
                isKatakanaChar(c) || c == 'ー' -> {
                    val start = i
                    while (i < text.length && (isKatakanaChar(text[i]) || text[i] == 'ー')) i++
                    if (i - start >= 2) {
                        val surface = text.substring(start, i)
                        val reading = Kana.toHiragana(surface)
                        out += MinableWord(
                            start = start,
                            end = i,
                            surface = surface,
                            lemma = surface,
                            normalizedForm = surface,
                            reading = reading,
                            lemmaReading = reading,
                            pos = "名詞",
                        )
                    }
                }
                else -> i++
            }
        }
        return out
    }

    private fun isHiraganaChar(c: Char): Boolean = c.code in 0x3041..0x3096

    private fun isKatakanaChar(c: Char): Boolean = c.code in 0x30A1..0x30F6

    private fun isJapaneseChar(c: Char): Boolean =
        Kana.isKana(c) || isKanji(c) || c == 'ー' || c == '々'
}
