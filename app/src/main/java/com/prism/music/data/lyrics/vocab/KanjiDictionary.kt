package com.prism.music.data.lyrics.vocab

import android.database.sqlite.SQLiteDatabase
import com.prism.music.data.ModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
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

enum class KanjiSource { KANJIDIC2_OFFLINE, KANJIAPI_ONLINE }

@Serializable
data class KanjiExampleWord(
    val word: String,
    val reading: String,
    val meaning: String,
    val isCommon: Boolean = false,
)

@Serializable
data class KanjiInfo(
    val kanji: String,
    val meanings: List<String> = emptyList(),
    val onReadings: List<String> = emptyList(),
    val kunReadings: List<String> = emptyList(),
    val nanori: List<String> = emptyList(),
    val strokeCount: Int? = null,
    val grade: Int? = null,
    val jlpt: Int? = null,
    val frequency: Int? = null,
    val radicalNumber: Int? = null,
    val radicalGlyph: String? = null,
    val heisigKeyword: String? = null,
    val examples: List<KanjiExampleWord> = emptyList(),
    val source: KanjiSource = KanjiSource.KANJIDIC2_OFFLINE,
)

/**
 * Looks up individual kanji details (meanings, on'yomi, kun'yomi, nanori, strokes, grade, JLPT, frequency,
 * radical, and example compound words). Uses the optionally downloaded offline KANJIDIC2 (plus offline JMdict
 * for example words when downloaded) and falls back seamlessly to KanjiAPI.dev when offline data is absent.
 */
class KanjiDictionary(
    private val models: ModelStore,
    private val http: OkHttpClient,
    private val wordDict: JapaneseWordDictionary,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val indexLock = Mutex()
    @Volatile private var db: SQLiteDatabase? = null

    private val _indexing = MutableStateFlow(false)
    val indexing: StateFlow<Boolean> = _indexing

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, KanjiInfo>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KanjiInfo>?) = size > 200
    }

    suspend fun lookup(kanji: Char): KanjiInfo? = withContext(Dispatchers.IO) {
        val offlineReady = models.ready(ModelStore.Model.KANJIDIC2)
        val jmdictReady = models.ready(ModelStore.Model.JMDICT)
        val cacheKey = "$offlineReady|$jmdictReady|$kanji"
        synchronized(cacheLock) { cache[cacheKey] }?.let { return@withContext it }

        var info: KanjiInfo? = if (offlineReady) {
            runCatching { queryOffline(kanji) }.getOrNull()
        } else null

        if (info != null) {
            // Attach example words: offline JMdict first, else KanjiAPI words endpoint
            val examples = wordDict.examplesForKanji(kanji, limit = 12).ifEmpty {
                runCatching { queryKanjiApiWords(kanji, limit = 12) }.getOrDefault(emptyList())
            }
            info = info.copy(examples = examples)
        } else {
            // Online fallback via KanjiAPI.dev
            val online = runCatching { queryKanjiApi(kanji) }.getOrNull()
            if (online != null) {
                val examples = wordDict.examplesForKanji(kanji, limit = 12).ifEmpty {
                    runCatching { queryKanjiApiWords(kanji, limit = 12) }.getOrDefault(emptyList())
                }
                info = online.copy(examples = examples)
            }
        }

        if (info != null) {
            synchronized(cacheLock) { cache[cacheKey] = info }
        }
        info
    }

    fun closeOffline() {
        runCatching { db?.close() }
        db = null
        synchronized(cacheLock) { cache.clear() }
    }

    private suspend fun ensureOfflineDb(): SQLiteDatabase? {
        db?.takeIf { it.isOpen }?.let { return it }
        if (!models.ready(ModelStore.Model.KANJIDIC2)) return null
        return indexLock.withLock {
            db?.takeIf { it.isOpen }?.let { return@withLock it }
            val dir = models.dir(ModelStore.Model.KANJIDIC2)
            val dbFile = File(dir, DB_NAME)
            val marker = File(dir, INDEX_READY)
            if (!marker.isFile || !dbFile.isFile) {
                val jsonFile = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".json") }
                    ?: return@withLock null
                _indexing.value = true
                try {
                    buildOfflineIndex(jsonFile, dbFile, marker)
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
            database.execSQL("CREATE TABLE kanji (literal TEXT PRIMARY KEY, data TEXT NOT NULL)")
            val insert = database.compileStatement("INSERT OR REPLACE INTO kanji (literal, data) VALUES (?, ?)")

            database.beginTransaction()
            try {
                BufferedReader(InputStreamReader(FileInputStream(jsonFile), Charsets.UTF_8), 64 * 1024).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val trimmed = line.trim()
                        if (trimmed.startsWith("{\"literal\":")) {
                            val clean = trimmed.removeSuffix(",")
                            val parsed = runCatching { parseKanjidicLine(clean) }.getOrNull()
                            if (parsed != null) {
                                insert.clearBindings()
                                insert.bindString(1, parsed.kanji)
                                insert.bindString(2, json.encodeToString(KanjiInfo.serializer(), parsed))
                                insert.executeInsert()
                            }
                        }
                        line = reader.readLine()
                    }
                }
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

    internal fun parseKanjidicLine(line: String): KanjiInfo? {
        val obj = json.parseToJsonElement(line).jsonObject
        val literal = obj["literal"]?.jsonPrimitive?.contentOrNull ?: return null
        val misc = obj["misc"]?.jsonObject
        val strokeCount = misc?.get("strokeCounts")?.jsonArray?.firstOrNull()?.jsonPrimitive?.intOrNull
        val grade = misc?.get("grade")?.jsonPrimitive?.intOrNull
        val jlptOld = misc?.get("jlptLevel")?.jsonPrimitive?.intOrNull
        // KANJIDIC2 uses the old 4-level JLPT (1..4); map to modern N1..N5 approximation cleanly
        val jlpt = when (jlptOld) {
            4 -> 5
            3 -> 4
            2 -> 2
            1 -> 1
            else -> null
        }
        val frequency = misc?.get("frequency")?.jsonPrimitive?.intOrNull

        val radicalNum = obj["radicals"]?.jsonArray
            ?.firstOrNull { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "classical" }
            ?.jsonObject?.get("value")?.jsonPrimitive?.intOrNull

        val rm = obj["readingMeaning"]?.jsonObject
        val groups = rm?.get("groups")?.jsonArray.orEmpty()
        val onReadings = ArrayList<String>()
        val kunReadings = ArrayList<String>()
        val meanings = ArrayList<String>()
        for (g in groups) {
            val go = g.jsonObject
            for (r in go["readings"]?.jsonArray.orEmpty()) {
                val ro = r.jsonObject
                val v = ro["value"]?.jsonPrimitive?.contentOrNull ?: continue
                when (ro["type"]?.jsonPrimitive?.contentOrNull) {
                    "ja_on" -> onReadings += v
                    "ja_kun" -> kunReadings += v
                }
            }
            for (m in go["meanings"]?.jsonArray.orEmpty()) {
                val mo = m.jsonObject
                if (mo["lang"]?.jsonPrimitive?.contentOrNull == "en") {
                    mo["value"]?.jsonPrimitive?.contentOrNull?.let { meanings += it }
                }
            }
        }
        val nanori = rm?.get("nanori")?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()

        return KanjiInfo(
            kanji = literal,
            meanings = meanings,
            onReadings = onReadings,
            kunReadings = kunReadings,
            nanori = nanori,
            strokeCount = strokeCount,
            grade = grade,
            jlpt = jlpt,
            frequency = frequency,
            radicalNumber = radicalNum,
            radicalGlyph = radicalNum?.let { KANGXI_RADICALS.getOrNull(it - 1)?.toString() },
            source = KanjiSource.KANJIDIC2_OFFLINE,
        )
    }

    private suspend fun queryOffline(kanji: Char): KanjiInfo? {
        val database = ensureOfflineDb() ?: return null
        database.rawQuery("SELECT data FROM kanji WHERE literal = ?", arrayOf(kanji.toString())).use { c ->
            if (c.moveToFirst()) {
                return runCatching { json.decodeFromString<KanjiInfo>(c.getString(0)) }.getOrNull()
            }
        }
        return null
    }

    private fun queryKanjiApi(kanji: Char): KanjiInfo? {
        val encoded = URLEncoder.encode(kanji.toString(), "UTF-8")
        val req = Request.Builder()
            .url("https://kanjiapi.dev/v1/kanji/$encoded")
            .header("User-Agent", "Prismatica/1.8 (Japanese Lyrics Study)")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            return parseKanjiApiResponse(resp.body.string())
        }
    }

    internal fun parseKanjiApiResponse(body: String): KanjiInfo? {
        val obj = json.parseToJsonElement(body).jsonObject
        val kanji = obj["kanji"]?.jsonPrimitive?.contentOrNull ?: return null
        return KanjiInfo(
            kanji = kanji,
            meanings = obj["meanings"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            onReadings = obj["on_readings"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            kunReadings = obj["kun_readings"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            nanori = obj["name_readings"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            strokeCount = obj["stroke_count"]?.jsonPrimitive?.intOrNull,
            grade = obj["grade"]?.jsonPrimitive?.intOrNull,
            jlpt = obj["jlpt"]?.jsonPrimitive?.intOrNull,
            frequency = obj["freq_mainichi_shinbun"]?.jsonPrimitive?.intOrNull,
            heisigKeyword = obj["heisig_en"]?.jsonPrimitive?.contentOrNull,
            source = KanjiSource.KANJIAPI_ONLINE,
        )
    }

    private fun queryKanjiApiWords(kanji: Char, limit: Int): List<KanjiExampleWord> {
        val encoded = URLEncoder.encode(kanji.toString(), "UTF-8")
        val req = Request.Builder()
            .url("https://kanjiapi.dev/v1/words/$encoded")
            .header("User-Agent", "Prismatica/1.8 (Japanese Lyrics Study)")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            return parseKanjiApiWords(resp.body.string(), limit)
        }
    }

    internal fun parseKanjiApiWords(body: String, limit: Int = 12): List<KanjiExampleWord> {
        val arr = json.parseToJsonElement(body).jsonArray
        val candidates = ArrayList<KanjiExampleWord>()
        val seen = HashSet<String>()
        for (item in arr) {
            val obj = item.jsonObject
            val variants = obj["variants"]?.jsonArray.orEmpty()
            val primary = variants.firstOrNull { v ->
                v.jsonObject["priorities"]?.jsonArray?.isNotEmpty() == true
            }?.jsonObject ?: variants.firstOrNull()?.jsonObject ?: continue

            val written = primary["written"]?.jsonPrimitive?.contentOrNull ?: continue
            val pronounced = primary["pronounced"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val isCommon = primary["priorities"]?.jsonArray?.isNotEmpty() == true
            val glosses = obj["meanings"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("glosses")?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            if (glosses.isEmpty()) continue
            if (!seen.add("$written|$pronounced")) continue
            candidates += KanjiExampleWord(
                word = written,
                reading = pronounced,
                meaning = glosses.take(3).joinToString("; "),
                isCommon = isCommon,
            )
        }
        return candidates
            .sortedWith(compareByDescending<KanjiExampleWord> { it.isCommon }.thenBy { it.word.length })
            .take(limit)
    }

    companion object {
        private const val DB_NAME = "kanjidic2_v1.db"
        private const val INDEX_READY = ".indexed_v1"

        /** The 214 classical Kangxi radicals (1-indexed via `KANGXI_RADICALS[num - 1]`). */
        private const val KANGXI_RADICALS =
            "一丨丶丿乙亅二亠人儿入八冂冖冫几凵刀力勹匕匚匸十卜卩厂厶又" +
                "口囗土士夂夊夕大女子宀寸小尢尸屮山巛工己巾干幺广廴廾弋弓彐彡彳" +
                "心戈戶手支攴文斗斤方无日曰月木欠止歹殳毋比毛氏气水火爪父爻爿片牙牛犬" +
                "玄玉瓜瓦甘生用田疋疒癶白皮皿目矛矢石示禸禾穴立" +
                "竹米糸缶网羊羽老而耒耳聿肉臣自至臼舌舛舟艮色艸虍虫血行衣襾" +
                "見角言谷豆豕豸貝赤走足身車辛辰辵邑酉釆里" +
                "金長門阜隶隹雨青非面革韋韭音頁風飛食首香" +
                "馬骨高髟鬥鬯鬲鬼魚鳥鹵鹿麥麻黃黍黑黹黽鼎鼓鼠鼻齊齒龍龜龠"
    }
}
