package desktop.anki

import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.RubySpan
import com.prism.music.data.lyrics.isKanji
import com.prism.music.data.lyrics.roman.Kana
import com.prism.music.data.lyrics.roman.Script
import com.prism.music.data.lyrics.vocab.MinableWord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Desktop Japanese word mining: script-boundary segmentation (kanji runs and katakana words), matching the phone's
 * fallback when neither IPADIC nor SudachiDict is available (desktop/anki, B13). Desktops don't ship the phone's
 * downloaded tokenizer models; online Jisho enrichment supplies readings/definitions where available.
 */
object DesktopJapaneseMiner {
    private val NOUN = "名詞"

    /** Whether a song counts as Japanese: any kana in its title, artist, album or lyric lines (the phone's rule). */
    fun isJapanese(
        @Suppress("UNUSED_PARAMETER") songId: String,
        lines: List<LyricLine>,
        title: String = "",
        artist: String = "",
        album: String = "",
    ): Boolean =
        listOf(title, artist, album).any { Script.KANA in Script.foreignIn(it) } ||
            lines.any { Script.KANA in Script.foreignIn(it.text) }

    /** Whether [text] has kana or kanji (used for song metadata lines). */
    fun hasJapanese(text: String): Boolean =
        Script.foreignIn(text).any { it == Script.KANA || it == Script.HAN }

    /** Mines a song's lines, line for line (same shape as the phone's Romanizer.mineWords). */
    fun mineLines(lines: List<LyricLine>): List<List<MinableWord>> =
        lines.map { line -> if (line.text.isBlank()) emptyList() else mineText(line.text, line.sourceRuby) }

    /**
     * Mines tappable words from [text]. Without a morphological dictionary: kanji runs and katakana runs of two or
     * more characters, matching the phone's fallback segmentation (`JapaneseWordMiner.mineFallback`).
     */
    fun mineText(text: String, sourceRuby: List<RubySpan> = emptyList()): List<MinableWord> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<MinableWord>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                isKanji(c) -> {
                    val start = i
                    while (i < text.length && isKanji(text[i])) i++
                    val surface = text.substring(start, i)
                    val reading = applySourceRuby(text, start, i, sourceRuby)
                    out += word(start, i, surface, surface, reading, if (reading.isNotBlank()) reading else null, NOUN)
                }
                isKatakanaChar(c) || c == 'ー' -> {
                    val start = i
                    while (i < text.length && (isKatakanaChar(text[i]) || text[i] == 'ー')) i++
                    if (i - start >= 2) {
                        val surface = text.substring(start, i)
                        val reading = Kana.toHiragana(surface)
                        out += word(start, i, surface, surface, reading, reading, NOUN)
                    }
                }
                else -> i++
            }
        }
        return out
    }

    private fun word(
        start: Int,
        end: Int,
        surface: String,
        lemma: String,
        reading: String,
        lemmaReading: String?,
        pos: String,
    ) = MinableWord(
        id = "$lemma|${lemmaReading ?: reading}",
        surface = surface,
        dictionaryForm = lemma,
        reading = reading,
        start = start,
        end = end,
        lemma = lemma,
        normalizedForm = lemma,
        lemmaReading = lemmaReading,
        pos = pos,
    )

    private fun applySourceRuby(text: String, start: Int, end: Int, sourceRuby: List<RubySpan>): String {
        if (sourceRuby.isEmpty()) return ""
        val overlapping = sourceRuby.filter { it.start >= start && it.end <= end }
        if (overlapping.isEmpty()) return ""
        if (overlapping.size == 1 && overlapping[0].start == start && overlapping[0].end == end) return overlapping[0].reading
        val sb = StringBuilder()
        var pos = start
        for (span in overlapping.sortedBy { it.start }) {
            if (span.start > pos) {
                val between = text.substring(pos, span.start)
                if (between.any(::isKanji)) return ""
                sb.append(Kana.toHiragana(between))
            }
            sb.append(span.reading)
            pos = span.end
        }
        if (pos < end) {
            val tail = text.substring(pos, end)
            if (tail.any(::isKanji)) return ""
            sb.append(Kana.toHiragana(tail))
        }
        return sb.toString()
    }

    private fun isKatakanaChar(c: Char): Boolean = c.code in 0x30A1..0x30F6
}

/** A dictionary sense prepared for the word sheet and Anki enrichment. */
data class VocabSense(
    val glosses: List<String>,
    val partsOfSpeech: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
)

/** One dictionary entry (headword, reading, senses, JLPT). */
data class VocabEntry(
    val headword: String,
    val reading: String,
    val romaji: String = "",
    val otherForms: List<String> = emptyList(),
    val otherReadings: List<String> = emptyList(),
    val isCommon: Boolean = false,
    val jlpt: String? = null,
    val senses: List<VocabSense> = emptyList(),
    val source: String? = null,
)

data class VocabLookup(
    val entries: List<VocabEntry> = emptyList(),
    val source: String? = null,
)

/** Definition lookup (online Jisho on the desktop; tests and the exporter can pass a fake). */
interface VocabDictionary {
    suspend fun lookup(word: MinableWord): VocabLookup
}

data class PitchAccent(val downstep: Int, val label: String)

/** Pitch accent lookup; the desktop has no bundled Kanjium data yet, so the default answers empty honestly. */
interface PitchDictionary {
    suspend fun lookup(headword: String, reading: String): List<PitchAccent>
}

object NoPitchDictionary : PitchDictionary {
    override suspend fun lookup(headword: String, reading: String): List<PitchAccent> = emptyList()
}

/** No definition lookup: the deterministic default for tests and callers that don't have a dictionary. */
object NoVocabDictionary : VocabDictionary {
    override suspend fun lookup(word: MinableWord): VocabLookup = VocabLookup()
}

/**
 * Jisho.org lookup (the phone's online fallback), with a small cache and a circuit breaker so an offline computer
 * doesn't wait for every word of an export.
 */
class DesktopVocabDictionary(
    private val http: OkHttpClient? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : VocabDictionary {
    private val json = Json { ignoreUnknownKeys = true }
    private val cache = ConcurrentHashMap<String, VocabLookup>()

    @Volatile private var offlineUntil = 0L

    private val client: OkHttpClient by lazy {
        http ?: OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .addInterceptor(com.prism.music.data.OfflineMode.Interceptor())
            .addNetworkInterceptor(com.prism.music.data.OfflineMode.Interceptor())
            .build()
    }

    override suspend fun lookup(word: MinableWord): VocabLookup = withContext(Dispatchers.IO) {
        val queries = linkedSetOf<String>().apply {
            val lemma = word.lemma.ifBlank { word.dictionaryForm }.ifBlank { word.surface }
            if (lemma.isNotBlank()) add(lemma)
            if (word.normalizedForm.isNotBlank()) add(word.normalizedForm)
            if (word.surface.isNotBlank()) add(word.surface)
            val reading = word.lemmaReading ?: word.reading
            if (reading.isNotBlank() && lemma.none(::isKanji)) add(reading)
        }
        if (queries.isEmpty()) return@withContext VocabLookup()
        val cacheKey = queries.joinToString("\u0000")
        cache[cacheKey]?.let { return@withContext it }
        if (nowMs() < offlineUntil) return@withContext VocabLookup()
        for (query in queries.take(2)) {
            val found = runCatching { queryJisho(query) }
            if (found.isFailure) {
                offlineUntil = nowMs() + 30_000L
                return@withContext VocabLookup()
            }
            val entries = rankEntries(found.getOrDefault(emptyList()), word)
            if (entries.isNotEmpty()) {
                val result = VocabLookup(entries, "jisho")
                cache[cacheKey] = result
                return@withContext result
            }
        }
        VocabLookup()
    }

    private fun queryJisho(query: String): List<VocabEntry> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://jisho.org/api/v1/search/words?keyword=$encoded")
            .header("User-Agent", "Prismatica/${com.prism.music.BuildConfig.VERSION_CODE} (Desktop Japanese Lyrics Study)")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            return parseJishoResponse(resp.body?.string().orEmpty())
        }
    }

    internal fun parseJishoResponse(body: String): List<VocabEntry> {
        val root = json.parseToJsonElement(body).jsonObject
        val data = root["data"]?.jsonArray ?: return emptyList()
        return data.take(16).mapNotNull { item ->
            val obj = item.jsonObject
            val japanese: JsonArray = obj["japanese"]?.jsonArray ?: return@mapNotNull null
            if (japanese.isEmpty()) return@mapNotNull null
            val first = japanese[0].jsonObject
            val reading = first["reading"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val word = first["word"]?.jsonPrimitive?.contentOrNull ?: reading
            if (word.isBlank() && reading.isBlank()) return@mapNotNull null

            val otherForms = japanese.drop(1).mapNotNull { it.jsonObject["word"]?.jsonPrimitive?.contentOrNull }.distinct().filter { it != word }
            val otherReadings = japanese.drop(1).mapNotNull { it.jsonObject["reading"]?.jsonPrimitive?.contentOrNull }.distinct().filter { it != reading }
            val isCommon = obj["is_common"]?.jsonPrimitive?.booleanOrNull == true
            val jlpt = obj["jlpt"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull
                ?.removePrefix("jlpt-")?.uppercase()

            val senses = obj["senses"]?.jsonArray.orEmpty().mapNotNull { s ->
                val so = s.jsonObject
                val glosses = so["english_definitions"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                if (glosses.isEmpty()) return@mapNotNull null
                val pos = so["parts_of_speech"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                val tags = so["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                VocabSense(glosses = glosses, partsOfSpeech = pos, tags = tags)
            }
            if (senses.isEmpty()) return@mapNotNull null

            val displayReading = reading.ifBlank { word }
            VocabEntry(
                headword = word.ifBlank { displayReading },
                reading = displayReading,
                romaji = Kana.romanize(Kana.toKatakana(displayReading)).lowercase(),
                otherForms = otherForms,
                otherReadings = otherReadings,
                isCommon = isCommon,
                jlpt = jlpt,
                senses = senses,
                source = "jisho",
            )
        }
    }

    private fun rankEntries(entries: List<VocabEntry>, word: MinableWord): List<VocabEntry> {
        if (entries.size <= 1) return entries
        val targetReading = Kana.toHiragana(word.lemmaReading ?: word.reading)
        val targets = setOf(word.lemma, word.normalizedForm, word.dictionaryForm).filter { it.isNotBlank() }.toSet()
        fun score(e: VocabEntry): Int {
            var s = 0
            val allForms = listOf(e.headword) + e.otherForms
            val allReadings = (listOf(e.reading) + e.otherReadings).map { Kana.toHiragana(it) }
            if (e.headword in targets) s += 110
            else if (allForms.any { it in targets }) s += 90
            else if (e.headword == word.surface || word.surface in allForms) s += 40
            if (targetReading.isNotBlank()) {
                if (Kana.toHiragana(e.reading) == targetReading) s += 120
                else if (targetReading in allReadings) s += 95
            }
            if (e.isCommon) s += 30
            if (e.senses.isNotEmpty() && e.senses.all { sense ->
                    sense.tags.any { it.contains("archaic", true) || it.contains("obsolete", true) }
                }
            ) s -= 25
            return s
        }
        return entries.sortedByDescending(::score)
    }

    companion object {
        val shared: DesktopVocabDictionary by lazy { DesktopVocabDictionary() }
    }
}

/** Whether [word] is in [bookmarkedIds] (same three key variants as the phone's VocabMining.kt). */
fun isWordBookmarked(word: MinableWord, bookmarkedIds: Set<String>): Boolean {
    if (bookmarkedIds.isEmpty()) return false
    if (bookmarkId(word.lemma, word.lemmaReading ?: word.reading) in bookmarkedIds) return true
    if (bookmarkId(word.lemma, word.reading) in bookmarkedIds) return true
    return bookmarkId(word.normalizedForm, word.lemmaReading ?: word.reading) in bookmarkedIds
}
