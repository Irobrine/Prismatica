package com.prism.music.data.lyrics.vocab

import android.database.sqlite.SQLiteDatabase
import com.prism.music.data.ModelStore
import com.prism.music.data.lyrics.isKanji
import com.prism.music.data.lyrics.roman.Kana
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.URLEncoder

enum class DictSource { JMDICT_OFFLINE, JISHO_ONLINE }

@Serializable
data class WordExample(
    val japanese: String,
    val english: String,
)

@Serializable
data class WordSense(
    val glosses: List<String>,
    val partsOfSpeech: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val examples: List<WordExample> = emptyList(),
)

@Serializable
data class WordEntry(
    val headword: String,
    val reading: String,
    val romaji: String,
    val otherForms: List<String> = emptyList(),
    val otherReadings: List<String> = emptyList(),
    val isCommon: Boolean = false,
    val jlpt: String? = null,
    val senses: List<WordSense> = emptyList(),
    val source: DictSource = DictSource.JMDICT_OFFLINE,
)

data class WordLookupResult(
    val entries: List<WordEntry>,
    val source: DictSource?,
    val offlineAvailable: Boolean,
)

/**
 * Looks up Japanese word definitions with a focus on contextual reading & POS accuracy.
 * Uses the optionally downloaded offline JMdict (with Tanaka Corpus example sentences) indexed into a fast local
 * SQLite database when available, and falls back seamlessly to Jisho.org's public API when offline data is absent
 * or has no match.
 */
class JapaneseWordDictionary(
    private val models: ModelStore,
    private val http: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val indexLock = Mutex()
    @Volatile private var db: SQLiteDatabase? = null

    private val _indexing = MutableStateFlow(false)
    val indexing: StateFlow<Boolean> = _indexing

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, WordLookupResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WordLookupResult>?) = size > 200
    }

    /** Looks up [word], ranking candidates by exact lemma, contextual reading, POS compatibility, and commonness. */
    suspend fun lookup(word: MinableWord): WordLookupResult = withContext(Dispatchers.IO) {
        val offlineReady = models.ready(ModelStore.Model.JMDICT)
        val cacheKey = "${offlineReady}|${word.lemma}|${word.normalizedForm}|${word.lemmaReading ?: word.reading}|${word.pos}"
        synchronized(cacheLock) { cache[cacheKey] }?.let { return@withContext it }

        val queries = linkedSetOf<String>().apply {
            if (word.lemma.isNotBlank()) add(word.lemma)
            if (word.normalizedForm.isNotBlank()) add(word.normalizedForm)
            if (word.surface.isNotBlank()) add(word.surface)
            val r = word.lemmaReading ?: word.reading
            if (r.isNotBlank() && word.lemma.none(::isKanji)) add(r)
        }

        // 1. Offline JMdict (instant, includes example sentences)
        if (offlineReady) {
            val offlineEntries = runCatching { queryOffline(queries) }.getOrDefault(emptyList())
            if (offlineEntries.isNotEmpty()) {
                val ranked = rankEntries(offlineEntries, word)
                val result = WordLookupResult(ranked, DictSource.JMDICT_OFFLINE, offlineAvailable = true)
                synchronized(cacheLock) { cache[cacheKey] = result }
                return@withContext result
            }
        }

        // 2. Online Jisho API fallback
        val onlineEntries = runCatching {
            var found = queryJisho(word.lemma.ifBlank { word.surface })
            if (found.isEmpty() && word.normalizedForm.isNotBlank() && word.normalizedForm != word.lemma) {
                found = queryJisho(word.normalizedForm)
            }
            found
        }.getOrDefault(emptyList())

        val ranked = rankEntries(onlineEntries, word)
        val result = WordLookupResult(
            entries = ranked,
            source = if (ranked.isNotEmpty()) DictSource.JISHO_ONLINE else null,
            offlineAvailable = offlineReady,
        )
        if (ranked.isNotEmpty()) {
            synchronized(cacheLock) { cache[cacheKey] = result }
        }
        result
    }

    /**
     * Returns common compound words containing [kanji] from the offline JMdict index, or empty if JMdict is not
     * downloaded. Used by [KanjiDictionary] to provide rich offline kanji examples.
     */
    suspend fun examplesForKanji(kanji: Char, limit: Int = 12): List<KanjiExampleWord> = withContext(Dispatchers.IO) {
        if (!models.ready(ModelStore.Model.JMDICT)) return@withContext emptyList()
        val database = ensureOfflineDb() ?: return@withContext emptyList()
        val out = ArrayList<KanjiExampleWord>(limit)
        val sql = """
            SELECT e.headword, e.reading, e.common, e.data
            FROM kanji_examples k
            JOIN entries e ON e.id = k.entry_id
            WHERE k.kanji = ?
            ORDER BY k.is_common DESC, length(e.headword) ASC
            LIMIT ?
        """.trimIndent()
        runCatching {
            database.rawQuery(sql, arrayOf(kanji.toString(), (limit * 2).toString())).use { c ->
                val seen = HashSet<String>()
                while (c.moveToNext() && out.size < limit) {
                    val hw = c.getString(0)
                    val rd = c.getString(1)
                    if (!seen.add("$hw|$rd")) continue
                    val common = c.getInt(2) != 0
                    val entry = runCatching { json.decodeFromString<WordEntry>(c.getString(3)) }.getOrNull() ?: continue
                    val meaning = entry.senses.firstOrNull()?.glosses?.take(3)?.joinToString("; ").orEmpty()
                    if (meaning.isBlank()) continue
                    out += KanjiExampleWord(hw, rd, meaning, common)
                }
            }
        }
        out
    }

    /** Closes any open SQLite handle (e.g. when the user deletes the JMdict model from Settings). */
    fun closeOffline() {
        runCatching { db?.close() }
        db = null
        synchronized(cacheLock) { cache.clear() }
    }

    private suspend fun ensureOfflineDb(): SQLiteDatabase? {
        db?.takeIf { it.isOpen }?.let { return it }
        if (!models.ready(ModelStore.Model.JMDICT)) return null
        return indexLock.withLock {
            db?.takeIf { it.isOpen }?.let { return@withLock it }
            val dir = models.dir(ModelStore.Model.JMDICT)
            val dbFile = File(dir, DB_NAME)
            val marker = File(dir, INDEX_READY)
            if (!marker.isFile || !dbFile.isFile) {
                val jsonFile = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".json") }
                    ?: return@withLock null
                _indexing.value = true
                try {
                    buildOfflineIndex(jsonFile, dbFile, marker)
                    // Delete the large unpacked raw JSON once indexed into compact SQLite
                    runCatching { jsonFile.delete() }
                } finally {
                    _indexing.value = false
                }
            }
            runCatching {
                SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            }.getOrNull()?.also { db = it }
        }
    }

    private fun buildOfflineIndex(jsonFile: File, dbFile: File, marker: File) {
        val tmp = File(dbFile.parentFile, "$DB_NAME.tmp")
        tmp.delete()
        marker.delete()
        val database = SQLiteDatabase.openOrCreateDatabase(tmp, null)
        try {
            database.execSQL("PRAGMA synchronous = OFF")
            database.execSQL("PRAGMA journal_mode = MEMORY")
            database.execSQL("CREATE TABLE entries (id TEXT PRIMARY KEY, common INTEGER NOT NULL, headword TEXT NOT NULL, reading TEXT NOT NULL, data TEXT NOT NULL)")
            database.execSQL("CREATE TABLE terms (term TEXT NOT NULL, entry_id TEXT NOT NULL, is_kanji INTEGER NOT NULL, is_common INTEGER NOT NULL)")
            database.execSQL("CREATE TABLE kanji_examples (kanji TEXT NOT NULL, entry_id TEXT NOT NULL, is_common INTEGER NOT NULL)")

            val insertEntry = database.compileStatement("INSERT OR REPLACE INTO entries (id, common, headword, reading, data) VALUES (?, ?, ?, ?, ?)")
            val insertTerm = database.compileStatement("INSERT INTO terms (term, entry_id, is_kanji, is_common) VALUES (?, ?, ?, ?)")
            val insertKanji = database.compileStatement("INSERT INTO kanji_examples (kanji, entry_id, is_common) VALUES (?, ?, ?)")

            database.beginTransaction()
            try {
                BufferedReader(InputStreamReader(FileInputStream(jsonFile), Charsets.UTF_8), 64 * 1024).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val trimmed = line.trim()
                        if (trimmed.startsWith("{\"id\":")) {
                            val clean = trimmed.removeSuffix(",")
                            val parsed = runCatching { parseJmDictLine(clean) }.getOrNull()
                            if (parsed != null) {
                                val (id, entry, kanjiTerms, kanaTerms) = parsed
                                val commonInt = if (entry.isCommon) 1L else 0L
                                val serialized = json.encodeToString(WordEntry.serializer(), entry)

                                insertEntry.clearBindings()
                                insertEntry.bindString(1, id)
                                insertEntry.bindLong(2, commonInt)
                                insertEntry.bindString(3, entry.headword)
                                insertEntry.bindString(4, entry.reading)
                                insertEntry.bindString(5, serialized)
                                insertEntry.executeInsert()

                                for (kt in kanjiTerms) {
                                    insertTerm.clearBindings()
                                    insertTerm.bindString(1, kt)
                                    insertTerm.bindString(2, id)
                                    insertTerm.bindLong(3, 1L)
                                    insertTerm.bindLong(4, commonInt)
                                    insertTerm.executeInsert()
                                }
                                for (rt in kanaTerms) {
                                    insertTerm.clearBindings()
                                    insertTerm.bindString(1, rt)
                                    insertTerm.bindString(2, id)
                                    insertTerm.bindLong(3, 0L)
                                    insertTerm.bindLong(4, commonInt)
                                    insertTerm.executeInsert()
                                }
                                // Index kanji characters of the primary headword for fast offline kanji example lookups
                                if (entry.headword.length in 1..6) {
                                    val kanjiChars = LinkedHashSet<Char>()
                                    for (ch in entry.headword) {
                                        if (isKanji(ch) && ch != '々' && ch != '〆' && ch != 'ヶ') kanjiChars += ch
                                    }
                                    for (ch in kanjiChars) {
                                        insertKanji.clearBindings()
                                        insertKanji.bindString(1, ch.toString())
                                        insertKanji.bindString(2, id)
                                        insertKanji.bindLong(3, commonInt)
                                        insertKanji.executeInsert()
                                    }
                                }
                            }
                        }
                        line = reader.readLine()
                    }
                }
                database.execSQL("CREATE INDEX idx_terms_term ON terms(term)")
                database.execSQL("CREATE INDEX idx_kanji_ex ON kanji_examples(kanji, is_common DESC)")
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        } finally {
            database.close()
        }
        dbFile.delete()
        if (!tmp.renameTo(dbFile)) {
            tmp.copyTo(dbFile, overwrite = true)
            tmp.delete()
        }
        marker.writeText("v1")
    }

    internal data class ParsedJmDictEntry(
        val id: String,
        val entry: WordEntry,
        val kanjiTerms: List<String>,
        val kanaTerms: List<String>,
    )

    internal fun parseJmDictLine(line: String): ParsedJmDictEntry? {
        val obj = json.parseToJsonElement(line).jsonObject
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val kanjiArr = obj["kanji"]?.jsonArray.orEmpty()
        val kanaArr = obj["kana"]?.jsonArray.orEmpty()
        val senseArr = obj["sense"]?.jsonArray.orEmpty()

        val kanjiTexts = ArrayList<String>(kanjiArr.size)
        var anyCommon = false
        for (k in kanjiArr) {
            val ko = k.jsonObject
            val text = ko["text"]?.jsonPrimitive?.contentOrNull ?: continue
            val tags = ko["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            if (ko["common"]?.jsonPrimitive?.booleanOrNull == true) anyCommon = true
            // Keep search-only kanji for lookup indexing, but list real forms first
            if ("sK" !in tags) kanjiTexts += text
        }
        val allKanjiTerms = kanjiArr.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }.distinct()

        val kanaTexts = ArrayList<String>(kanaArr.size)
        for (r in kanaArr) {
            val ro = r.jsonObject
            val text = ro["text"]?.jsonPrimitive?.contentOrNull ?: continue
            val tags = ro["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            if (ro["common"]?.jsonPrimitive?.booleanOrNull == true) anyCommon = true
            if ("sk" !in tags) kanaTexts += text
        }
        val allKanaTerms = kanaArr.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }.distinct()

        val primaryReading = kanaTexts.firstOrNull() ?: allKanaTerms.firstOrNull() ?: return null
        val primaryHeadword = kanjiTexts.firstOrNull() ?: primaryReading

        val senses = senseArr.mapNotNull { s ->
            val so = s.jsonObject
            val glosses = so["gloss"]?.jsonArray?.mapNotNull {
                it.jsonObject["text"]?.jsonPrimitive?.contentOrNull
            }.orEmpty()
            if (glosses.isEmpty()) return@mapNotNull null
            val pos = so["partOfSpeech"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            val misc = so["misc"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            val field = so["field"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            val examples = so["examples"]?.jsonArray?.take(2)?.mapNotNull { ex ->
                val sentences = ex.jsonObject["sentences"]?.jsonArray.orEmpty()
                val jpn = sentences.firstOrNull { it.jsonObject["lang"]?.jsonPrimitive?.contentOrNull == "jpn" }
                    ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                val eng = sentences.firstOrNull { it.jsonObject["lang"]?.jsonPrimitive?.contentOrNull == "eng" }
                    ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                if (!jpn.isNullOrBlank() && !eng.isNullOrBlank()) WordExample(jpn, eng) else null
            }.orEmpty()
            WordSense(
                glosses = glosses,
                partsOfSpeech = pos.map(::humanizePosTag),
                tags = (misc + field).map(::humanizeMiscTag),
                examples = examples,
            )
        }
        if (senses.isEmpty()) return null

        val entry = WordEntry(
            headword = primaryHeadword,
            reading = primaryReading,
            romaji = Kana.romanize(Kana.toKatakana(primaryReading)).lowercase(),
            otherForms = kanjiTexts.drop(1),
            otherReadings = kanaTexts.drop(1),
            isCommon = anyCommon,
            jlpt = null,
            senses = senses,
            source = DictSource.JMDICT_OFFLINE,
        )
        return ParsedJmDictEntry(id, entry, allKanjiTerms, allKanaTerms)
    }

    private suspend fun queryOffline(queries: Set<String>): List<WordEntry> {
        if (queries.isEmpty()) return emptyList()
        val database = ensureOfflineDb() ?: return emptyList()
        val placeholders = queries.joinToString(",") { "?" }
        val sql = """
            SELECT DISTINCT e.data
            FROM terms t
            JOIN entries e ON e.id = t.entry_id
            WHERE t.term IN ($placeholders)
            ORDER BY t.is_common DESC, t.is_kanji DESC
            LIMIT 24
        """.trimIndent()
        val out = ArrayList<WordEntry>()
        database.rawQuery(sql, queries.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                runCatching { json.decodeFromString<WordEntry>(c.getString(0)) }.getOrNull()?.let { out += it }
            }
        }
        return out
    }

    private fun queryJisho(query: String): List<WordEntry> {
        if (query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://jisho.org/api/v1/search/words?keyword=$encoded")
            .header("User-Agent", "Prismatica/1.8 (Japanese Lyrics Study)")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body.string()
            return parseJishoResponse(body)
        }
    }

    internal fun parseJishoResponse(body: String): List<WordEntry> {
        val root = json.parseToJsonElement(body).jsonObject
        val data = root["data"]?.jsonArray ?: return emptyList()
        return data.take(16).mapNotNull { item ->
            val obj = item.jsonObject
            val japanese = obj["japanese"]?.jsonArray.orEmpty()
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
                WordSense(glosses = glosses, partsOfSpeech = pos, tags = tags)
            }
            if (senses.isEmpty()) return@mapNotNull null

            val displayReading = reading.ifBlank { word }
            WordEntry(
                headword = word.ifBlank { displayReading },
                reading = displayReading,
                romaji = Kana.romanize(Kana.toKatakana(displayReading)).lowercase(),
                otherForms = otherForms,
                otherReadings = otherReadings,
                isCommon = isCommon,
                jlpt = jlpt,
                senses = senses,
                source = DictSource.JISHO_ONLINE,
            )
        }
    }

    companion object {
        private const val DB_NAME = "jmdict_v1.db"
        private const val INDEX_READY = ".indexed_v1"

        /**
         * Ranks candidate [entries] for [word] to maximize definition & reading correctness:
         * exact lemma + contextual reading + compatible POS + commonness always float to the top.
         */
        internal fun rankEntries(entries: List<WordEntry>, word: MinableWord): List<WordEntry> {
            if (entries.size <= 1) return entries
            val targetReading = Kana.toHiragana(word.lemmaReading ?: word.reading)
            val targets = setOf(word.lemma, word.normalizedForm).filter { it.isNotBlank() }.toSet()

            fun score(e: WordEntry): Int {
                var s = 0
                val allForms = listOf(e.headword) + e.otherForms
                val allReadings = (listOf(e.reading) + e.otherReadings).map { Kana.toHiragana(it) }

                // 1. Exact headword / form match against lemma or normalizedForm
                if (e.headword in targets) s += 110
                else if (allForms.any { it in targets }) s += 90
                else if (e.headword == word.surface || word.surface in allForms) s += 40

                // 2. Exact reading match against contextual/lemma reading (critical for homographs!)
                if (targetReading.isNotBlank()) {
                    if (Kana.toHiragana(e.reading) == targetReading) s += 120
                    else if (targetReading in allReadings) s += 95
                }

                // 3. Part-of-speech compatibility with Sudachi/Kuromoji
                if (posMatches(word.pos, e.senses.flatMap { it.partsOfSpeech })) s += 45

                // 4. Common word preference
                if (e.isCommon) s += 30

                // 5. Penalize purely archaic/obsolete entries when modern ones exist
                if (e.senses.isNotEmpty() && e.senses.all { sense ->
                        sense.tags.any { it.contains("archaic", true) || it.contains("obsolete", true) }
                    }
                ) s -= 25

                return s
            }

            return entries.sortedByDescending(::score)
        }

        private fun posMatches(jpPos: String, dictPos: List<String>): Boolean {
            if (dictPos.isEmpty()) return false
            val joined = dictPos.joinToString(" ").lowercase()
            return when (jpPos) {
                "動詞" -> "verb" in joined
                "形容詞" -> "i-adjective" in joined || "adjective" in joined
                "形状詞" -> "na-adjective" in joined || "adjectival noun" in joined
                "名詞", "カスタム名詞" -> "noun" in joined
                "代名詞" -> "pronoun" in joined
                "副詞" -> "adverb" in joined
                "感動詞" -> "interjection" in joined
                "接続詞" -> "conjunction" in joined
                else -> false
            }
        }

        private fun humanizePosTag(tag: String): String = when {
            tag == "n" -> "Noun"
            tag == "vs" -> "Suru verb"
            tag == "v1" -> "Ichidan verb"
            tag.startsWith("v5") -> "Godan verb"
            tag == "vk" -> "Kuru verb"
            tag == "vi" -> "Intransitive"
            tag == "vt" -> "Transitive"
            tag == "adj-i" -> "I-adjective"
            tag == "adj-na" -> "Na-adjective"
            tag == "adj-no" -> "No-adjective"
            tag == "adv" -> "Adverb"
            tag == "exp" -> "Expression"
            tag == "int" -> "Interjection"
            tag == "conj" -> "Conjunction"
            tag == "pn" -> "Pronoun"
            tag == "prt" -> "Particle"
            tag == "ctr" -> "Counter"
            tag == "pref" -> "Prefix"
            tag == "suf" -> "Suffix"
            else -> tag
        }

        private fun humanizeMiscTag(tag: String): String = when (tag) {
            "uk" -> "Usually kana"
            "col" -> "Colloquial"
            "sl" -> "Slang"
            "poet" -> "Poetic"
            "pol" -> "Polite"
            "hon" -> "Honorific"
            "hum" -> "Humble"
            "arch" -> "Archaic"
            "obs" -> "Obsolete"
            "rare" -> "Rare"
            "abbr" -> "Abbreviation"
            "id" -> "Idiom"
            "on-mim" -> "Onomatopoeia"
            "vulg" -> "Vulgar"
            "derog" -> "Derogatory"
            "male" -> "Male term"
            "fem" -> "Female term"
            else -> tag
        }
    }
}
