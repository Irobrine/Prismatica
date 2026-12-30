package com.prism.music.data.lyrics.vocab

import android.database.sqlite.SQLiteDatabase
import com.prism.music.data.ModelStore
import com.prism.music.data.lyrics.roman.Kana
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader

/**
 * Standard Tokyo Japanese pitch accent classification.
 * - [HEIBAN] (0): Low-High-High... with High trailing particle
 * - [ATAMADAKA] (1): High-Low-Low... with Low trailing particle
 * - [NAKADAKA] (2..N-1): Low-High...High↓Low... with Low trailing particle
 * - [ODAKA] (N): Low-High...High↓ with Low trailing particle
 */
enum class PitchPattern(val jpLabel: String, val enLabel: String) {
    HEIBAN("平板", "Heiban"),
    ATAMADAKA("頭高", "Atamadaka"),
    NAKADAKA("中高", "Nakadaka"),
    ODAKA("尾高", "Odaka"),
}

data class PitchAccentInfo(
    val reading: String,
    val morae: List<String>,
    /** Downstep position (0 = flat/heiban, 1 = drop after 1st mora, ..., N = drop after last mora). */
    val downstep: Int,
    val pattern: PitchPattern,
    /** High (true) or Low (false) pitch for each mora in [morae]. */
    val moraHigh: List<Boolean>,
    /** Pitch of a following particle (e.g. が): true for Heiban, false for all others. */
    val particleHigh: Boolean,
)

/**
 * Offline Kanjium pitch accent dictionary (`ModelStore.Model.PITCH_ACCENT`).
 * Stream-indexes the 3.2 MB `accents.txt` file into a compact SQLite database on first use so lookups are instant.
 */
class PitchAccentDictionary(private val models: ModelStore) {
    private val indexLock = Mutex()
    @Volatile private var db: SQLiteDatabase? = null

    suspend fun lookup(headword: String, reading: String): List<PitchAccentInfo> = withContext(Dispatchers.IO) {
        if (!models.ready(ModelStore.Model.PITCH_ACCENT)) return@withContext emptyList()
        val database = ensureOfflineDb() ?: return@withContext emptyList()
        val hiraReading = Kana.toHiragana(reading)
        if (hiraReading.isBlank()) return@withContext emptyList()

        val downsteps = LinkedHashSet<Int>()
        // 1. Exact (headword, reading) match
        if (headword.isNotBlank()) {
            runCatching {
                database.rawQuery(
                    "SELECT accents FROM pitch WHERE word = ? AND reading = ? LIMIT 4",
                    arrayOf(headword, hiraReading),
                ).use { c ->
                    while (c.moveToNext()) parseAccentNumbers(c.getString(0), downsteps)
                }
            }
        }
        // 2. Reading-only match (for kana words or alternate kanji spellings)
        if (downsteps.isEmpty()) {
            runCatching {
                database.rawQuery(
                    "SELECT accents FROM pitch WHERE word = ? OR reading = ? LIMIT 4",
                    arrayOf(hiraReading, hiraReading),
                ).use { c ->
                    while (c.moveToNext()) parseAccentNumbers(c.getString(0), downsteps)
                }
            }
        }
        downsteps.map { buildPitchInfo(hiraReading, it) }
    }

    fun closeOffline() {
        runCatching { db?.close() }
        db = null
    }

    private suspend fun ensureOfflineDb(): SQLiteDatabase? {
        db?.takeIf { it.isOpen }?.let { return it }
        if (!models.ready(ModelStore.Model.PITCH_ACCENT)) return null
        return indexLock.withLock {
            db?.takeIf { it.isOpen }?.let { return@withLock it }
            val dir = models.dir(ModelStore.Model.PITCH_ACCENT)
            val dbFile = File(dir, DB_NAME)
            val marker = File(dir, INDEX_READY)
            if (!marker.isFile || !dbFile.isFile) {
                val txtFile = File(dir, ModelStore.Model.PITCH_ACCENT.file)
                if (!txtFile.isFile) return@withLock null
                buildIndex(txtFile, dbFile, marker)
                runCatching { txtFile.delete() }
            }
            runCatching {
                SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            }.getOrNull()?.also { db = it }
        }
    }

    private fun buildIndex(txtFile: File, dbFile: File, marker: File) {
        val tmp = File(dbFile.parentFile, "$DB_NAME.tmp")
        tmp.delete()
        marker.delete()
        val database = SQLiteDatabase.openOrCreateDatabase(tmp, null)
        try {
            database.execSQL("PRAGMA synchronous = OFF")
            database.execSQL("PRAGMA journal_mode = MEMORY")
            database.execSQL("CREATE TABLE pitch (word TEXT NOT NULL, reading TEXT NOT NULL, accents TEXT NOT NULL)")
            val insert = database.compileStatement("INSERT INTO pitch (word, reading, accents) VALUES (?, ?, ?)")
            database.beginTransaction()
            try {
                BufferedReader(InputStreamReader(FileInputStream(txtFile), Charsets.UTF_8), 64 * 1024).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val parsed = parseKanjiumLine(line)
                        if (parsed != null) {
                            insert.clearBindings()
                            insert.bindString(1, parsed.first)
                            insert.bindString(2, parsed.second)
                            insert.bindString(3, parsed.third)
                            insert.executeInsert()
                        }
                        line = reader.readLine()
                    }
                }
                database.execSQL("CREATE INDEX idx_pitch_wr ON pitch(word, reading)")
                database.execSQL("CREATE INDEX idx_pitch_r ON pitch(reading)")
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

    companion object {
        private const val DB_NAME = "pitch_v1.db"
        private const val INDEX_READY = ".indexed_v1"

        private val SMALL_YOOON = setOf(
            'ゃ', 'ゅ', 'ょ', 'ぁ', 'ぃ', 'ぅ', 'ぇ', 'ぉ', 'ゎ',
            'ャ', 'ュ', 'ョ', 'ァ', 'ィ', 'ゥ', 'ェ', 'ォ', 'ヮ',
        )

        /** Parses a Kanjium `accents.txt` line (`word\treading\taccents`) into `(word, hiraganaReading, accents)`. */
        internal fun parseKanjiumLine(line: String): Triple<String, String, String>? {
            val parts = line.split('\t')
            if (parts.size < 3) return null
            val word = parts[0].trim()
            val reading = parts[1].trim().ifBlank { word }
            val accents = parts[2].trim()
            if (word.isEmpty() || accents.isEmpty()) return null
            return Triple(word, Kana.toHiragana(reading), accents)
        }

        private fun parseAccentNumbers(raw: String, out: MutableSet<Int>) {
            for (token in raw.split(',')) {
                // Kanjium sometimes encodes "(1)2" for compound pitch; extract the final integer downstep
                val cleaned = token.substringAfterLast(')').trim()
                cleaned.toIntOrNull()?.takeIf { it >= 0 }?.let { out += it }
            }
        }

        /**
         * Splits a Japanese kana reading into morae (combining small ゃ/ゅ/ょ/ぁ/ぃ/ぅ/ぇ/ぉ with the preceding kana,
         * while keeping small っ/ッ, long vowel ー, and ん/ン as their own morae).
         * Example: "きょう" -> ["きょ", "う"], "がっこう" -> ["が", "っ", "こ", "う"].
         */
        internal fun splitMorae(reading: String): List<String> {
            val out = ArrayList<String>(reading.length)
            var i = 0
            while (i < reading.length) {
                val c = reading[i]
                if (i + 1 < reading.length && reading[i + 1] in SMALL_YOOON) {
                    out += reading.substring(i, i + 2)
                    i += 2
                } else {
                    out += c.toString()
                    i++
                }
            }
            return out
        }

        /** Builds a full [PitchAccentInfo] contour from [reading] and Tokyo downstep [downstep]. */
        internal fun buildPitchInfo(reading: String, downstep: Int): PitchAccentInfo {
            val morae = splitMorae(reading)
            val n = morae.size
            val clamped = downstep.coerceIn(0, n)
            val pattern = when {
                clamped == 0 -> PitchPattern.HEIBAN
                clamped == 1 -> PitchPattern.ATAMADAKA
                clamped >= n -> PitchPattern.ODAKA
                else -> PitchPattern.NAKADAKA
            }
            val moraHigh = List(n) { idx ->
                when (clamped) {
                    0 -> idx > 0
                    1 -> idx == 0
                    else -> idx in 1 until clamped
                }
            }
            return PitchAccentInfo(
                reading = reading,
                morae = morae,
                downstep = clamped,
                pattern = pattern,
                moraHigh = moraHigh,
                particleHigh = clamped == 0,
            )
        }
    }
}
