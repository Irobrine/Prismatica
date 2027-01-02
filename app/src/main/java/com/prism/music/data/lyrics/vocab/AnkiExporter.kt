package com.prism.music.data.lyrics.vocab

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.Romanizer
import com.prism.music.data.lyrics.roman.Script
import com.prism.music.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A single Japanese vocabulary card prepared for export to AnkiDroid API, `.apkg` package, or `.tsv` file.
 */
data class AnkiCardData(
    val word: String,
    val reading: String,
    val meaning: String,
    val pitchAccent: String = "",
    val partOfSpeech: String = "",
    val jlpt: String = "",
    val contextLine: String = "",
    val songTitle: String = "",
    val artist: String = "",
    val album: String = "",
    val tags: List<String> = emptyList(),
) {
    /** The 10 ordered Anki note fields matching [AnkiExporter.FIELDS]. */
    fun toFieldArray(): Array<String> = arrayOf(
        word, reading, meaning, pitchAccent, partOfSpeech, jlpt, contextLine, songTitle, artist, album,
    )
}

/**
 * Exports mined Japanese vocabulary to:
 * 1. **AnkiDroid directly** via AnkiDroid's `FlashCardsContract` ContentProvider API (`com.ichi2.anki.flashcards`).
 * 2. **Universal Anki Package (`.apkg`)** — standards-compliant `collection.anki2` SQLite + `media` zip compatible
 *    with AnkiDroid, Anki Desktop, and AnkiMobile (iOS).
 * 3. **Universal TSV (`.tsv`)** — UTF-8 tab-separated file with Anki 2.1.54+ header directives (`#separator:tab`,
 *    `#deck:`, `#tags column:11`) compatible with Anki, JPDB, Excel, and Google Sheets.
 */
object AnkiExporter {
    const val ANKIDROID_PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE"
    private const val ANKIDROID_AUTHORITY = "com.ichi2.anki.flashcards"
    private val DECKS_URI: Uri = Uri.parse("content://$ANKIDROID_AUTHORITY/decks")
    private val MODELS_URI: Uri = Uri.parse("content://$ANKIDROID_AUTHORITY/models")
    private val NOTES_URI: Uri = Uri.parse("content://$ANKIDROID_AUTHORITY/notes")

    private const val MODEL_NAME = "Prismatica Japanese"
    private const val FIELD_SEPARATOR = "\u001f"

    val FIELDS = arrayOf(
        "Word", "Reading", "Meaning", "Pitch", "PartOfSpeech", "JLPT", "Lyric", "Song", "Artist", "Album",
    )

    private const val CARD_Q_FMT = """
<div class="word">{{Word}}</div>
{{#Lyric}}<div class="context">{{Lyric}}</div>{{/Lyric}}
"""

    private const val CARD_A_FMT = """
{{FrontSide}}
<hr id="answer">
<div class="reading">{{#Reading}}<span>{{Reading}}</span>{{/Reading}} {{#Pitch}}<span class="badge pitch">{{Pitch}}</span>{{/Pitch}}</div>
{{#Meaning}}<div class="meaning">{{Meaning}}</div>{{/Meaning}}
<div class="meta">
  {{#PartOfSpeech}}<span class="badge">{{PartOfSpeech}}</span>{{/PartOfSpeech}}
  {{#JLPT}}<span class="badge jlpt">{{JLPT}}</span>{{/JLPT}}
</div>
{{#Song}}<div class="song">♪ {{Song}}{{#Artist}} — {{Artist}}{{/Artist}}{{#Album}} ({{Album}}){{/Album}}</div>{{/Song}}
"""

    private const val CARD_CSS = """
.card { font-family: "Hiragino Kaku Gothic ProN", "Noto Sans JP", sans-serif; font-size: 18px; text-align: center; color: #eaeaea; background-color: #18181b; padding: 16px; }
.word { font-size: 38px; font-weight: 700; margin-bottom: 10px; }
.context { font-size: 16px; color: #a1a1aa; margin-bottom: 12px; }
.reading { font-size: 24px; color: #93c5fd; margin-bottom: 10px; }
.meaning { font-size: 18px; margin: 12px auto; max-width: 440px; line-height: 1.5; text-align: left; white-space: pre-line; padding: 10px 14px; border-radius: 12px; background: rgba(255,255,255,0.06); }
.meta { margin-bottom: 10px; }
.badge { display: inline-block; font-size: 12px; padding: 2px 8px; border-radius: 8px; background: #27272a; color: #d4d4d8; margin: 2px; }
.badge.pitch { background: #3b2f4a; color: #d8b4fe; }
.badge.jlpt { background: #1e3a5f; color: #93c5fd; }
.song { font-size: 13px; color: #71717a; margin-top: 8px; }
"""

    /** Rich multi-sense definition block including readings notes, example sentences, and alternate forms. */
    internal fun formatComprehensiveMeaning(entry: WordEntry): String {
        val senses = entry.senses.filter { it.glosses.isNotEmpty() }.take(5)
        if (senses.isEmpty()) return ""
        val firstPos = senses.first().partsOfSpeech.firstOrNull()
        val lines = if (senses.size == 1) {
            listOf(senses.first().glosses.take(6).joinToString("; "))
        } else {
            senses.mapIndexed { idx, s ->
                val pos = s.partsOfSpeech.firstOrNull()?.takeIf { it.isNotBlank() && it != firstPos }
                val gloss = s.glosses.take(5).joinToString("; ")
                if (pos != null) "${idx + 1}. $gloss ($pos)" else "${idx + 1}. $gloss"
            }
        }
        val sb = StringBuilder(lines.joinToString("\n"))
        val example = senses.firstNotNullOfOrNull { it.examples.firstOrNull { ex -> ex.japanese.isNotBlank() || ex.english.isNotBlank() } }
        if (example != null) {
            sb.append("\nEx: ")
            if (example.japanese.isNotBlank()) sb.append(example.japanese)
            if (example.japanese.isNotBlank() && example.english.isNotBlank()) sb.append(" — ")
            if (example.english.isNotBlank()) sb.append(example.english)
        }
        val others = entry.otherForms.filter { it.isNotBlank() && it != entry.headword }.distinct().take(3)
        if (others.isNotEmpty()) {
            sb.append("\nAlso: ").append(others.joinToString("、"))
        }
        return sb.toString()
    }

    internal fun formatPartsOfSpeech(entry: WordEntry, fallback: String): String {
        val all = entry.senses.flatMap { it.partsOfSpeech }.filter { it.isNotBlank() }.distinct().take(3)
        return all.joinToString(", ").ifBlank { fallback }
    }

    internal fun formatPitchAccents(pitches: List<PitchAccentInfo>): String =
        pitches.map { "[${it.downstep}] ${it.pattern.jpLabel}" }.distinct().take(2).joinToString(" / ")

    /** Whether AnkiDroid's ContentProvider API is installed and visible on this device. */
    fun isAnkiDroidInstalled(context: Context): Boolean =
        context.packageManager.resolveContentProvider(ANKIDROID_AUTHORITY, 0) != null

    /** Whether the app currently holds AnkiDroid's `READ_WRITE_DATABASE` runtime permission. */
    fun hasAnkiDroidPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, ANKIDROID_PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Converts saved [bookmarks] into [AnkiCardData] entries with structured Anki tags. */
    fun fromBookmarks(bookmarks: List<VocabBookmarkEntity>): List<AnkiCardData> = bookmarks.map { bm ->
        val tags = buildList {
            add("prismatica")
            add("prismatica::bookmarks")
            if (bm.songTitle.isNotBlank()) add("song::${sanitizeTag(bm.songTitle)}")
            if (bm.songArtist.isNotBlank()) add("artist::${sanitizeTag(bm.songArtist)}")
            bm.jlpt?.takeIf { it.isNotBlank() }?.let { add("jlpt::${sanitizeTag(it)}") }
        }
        AnkiCardData(
            word = bm.lemma,
            reading = bm.reading,
            meaning = bm.meaning,
            pitchAccent = bm.pitchAccent.orEmpty(),
            partOfSpeech = bm.partOfSpeech,
            jlpt = bm.jlpt?.let { "JLPT N${it.removePrefix("N")}" }.orEmpty(),
            contextLine = bm.contextLine,
            songTitle = bm.songTitle,
            artist = bm.songArtist,
            album = "",
            tags = tags,
        )
    }

    /** Enriches saved [bookmarks] with full dictionary definitions, readings, POS, JLPT, pitch, and examples when available. */
    suspend fun fromBookmarksEnriched(
        bookmarks: List<VocabBookmarkEntity>,
        wordDict: JapaneseWordDictionary,
        pitchDict: PitchAccentDictionary,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<AnkiCardData> = withContext(Dispatchers.IO) {
        val total = bookmarks.size
        bookmarks.mapIndexed { i, bm ->
            onProgress(i + 1, total)
            val seedWord = MinableWord(
                start = 0,
                end = bm.lemma.length.coerceAtLeast(1),
                surface = bm.surface.ifBlank { bm.lemma },
                lemma = bm.lemma,
                normalizedForm = bm.lemma,
                reading = bm.reading,
                lemmaReading = bm.reading.takeIf { it.isNotBlank() },
                pos = bm.partOfSpeech,
            )
            val lookup = runCatching { wordDict.lookup(seedWord) }.getOrNull()
            val top = lookup?.entries?.firstOrNull()
            val meaning = top?.let(::formatComprehensiveMeaning).orEmpty().ifBlank { bm.meaning }
            val pos = top?.let { formatPartsOfSpeech(it, bm.partOfSpeech) }.orEmpty().ifBlank { bm.partOfSpeech }
            val jlptRaw = top?.jlpt ?: bm.jlpt
            val jlpt = jlptRaw?.takeIf { it.isNotBlank() }?.let { "JLPT N${it.removePrefix("N")}" }.orEmpty()
            val pitches = runCatching { pitchDict.lookup(bm.lemma, bm.reading) }.getOrDefault(emptyList())
            val pitch = formatPitchAccents(pitches).ifBlank { bm.pitchAccent.orEmpty() }
            val tags = buildList {
                add("prismatica")
                add("prismatica::bookmarks")
                if (bm.songTitle.isNotBlank()) add("song::${sanitizeTag(bm.songTitle)}")
                if (bm.songArtist.isNotBlank()) add("artist::${sanitizeTag(bm.songArtist)}")
                jlptRaw?.takeIf { it.isNotBlank() }?.let { add("jlpt::${sanitizeTag(it)}") }
            }
            AnkiCardData(
                word = bm.lemma,
                reading = bm.reading,
                meaning = meaning,
                pitchAccent = pitch,
                partOfSpeech = pos,
                jlpt = jlpt,
                contextLine = bm.contextLine,
                songTitle = bm.songTitle,
                artist = bm.songArtist,
                album = "",
                tags = tags,
            )
        }
    }

    /**
     * Collects all unique Japanese words from a song's **lyrics, title, artist name(s), and album title**,
     * and enriches them with definitions, POS, JLPT, and pitch accent from the configured offline/online dictionaries.
     */
    suspend fun fromSong(
        song: Song,
        lines: List<LyricLine>,
        minedLyrics: List<List<MinableWord>>,
        romanizer: Romanizer,
        wordDict: JapaneseWordDictionary,
        pitchDict: PitchAccentDictionary,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<AnkiCardData> = withContext(Dispatchers.IO) {
        data class Seed(
            val word: MinableWord,
            val contextLine: String,
            val sources: MutableSet<String>,
        )

        val unique = LinkedHashMap<String, Seed>()
        fun addWords(words: List<MinableWord>, context: String, sourceTag: String) {
            for (w in words) {
                val key = "${w.lemma}|${w.lemmaReading ?: w.reading}"
                val prev = unique[key]
                if (prev == null) unique[key] = Seed(w, context, linkedSetOf(sourceTag))
                else prev.sources += sourceTag
            }
        }

        // 1. Words from song metadata (title, artist, album) when they contain Japanese text
        val metaLines = buildList {
            if (song.title.isNotBlank() && Script.foreignIn(song.title).any { it == Script.KANA || it == Script.HAN }) {
                add(Triple(song.title, "Title: ${song.title}", "title"))
            }
            if (song.artistText.isNotBlank() && Script.foreignIn(song.artistText).any { it == Script.KANA || it == Script.HAN }) {
                add(Triple(song.artistText, "Artist: ${song.artistText}", "artist"))
            }
            val albumTitle = song.album?.title.orEmpty()
            if (albumTitle.isNotBlank() && Script.foreignIn(albumTitle).any { it == Script.KANA || it == Script.HAN }) {
                add(Triple(albumTitle, "Album: $albumTitle", "album"))
            }
        }
        if (metaLines.isNotEmpty()) {
            val minedMeta = runCatching {
                romanizer.mineWords(metaLines.map { LyricLine(0L, it.first) })
            }.getOrDefault(emptyList())
            metaLines.forEachIndexed { idx, (_, ctx, tag) ->
                addWords(minedMeta.getOrNull(idx).orEmpty(), ctx, tag)
            }
        }

        // 2. Words from all lyric lines
        minedLyrics.forEachIndexed { idx, words ->
            val lineText = lines.getOrNull(idx)?.text.orEmpty()
            addWords(words, lineText, "lyrics")
        }

        val albumTitle = song.album?.title.orEmpty()
        val baseTags = buildList {
            add("prismatica")
            if (song.title.isNotBlank()) add("song::${sanitizeTag(song.title)}")
            if (song.artistText.isNotBlank()) add("artist::${sanitizeTag(song.artistText)}")
            if (albumTitle.isNotBlank()) add("album::${sanitizeTag(albumTitle)}")
        }

        val seeds = unique.values.toList()
        val total = seeds.size
        val out = ArrayList<AnkiCardData>(total)
        seeds.forEachIndexed { i, seed ->
            onProgress(i + 1, total)
            val w = seed.word
            val lookup = runCatching { wordDict.lookup(w) }.getOrNull()
            val top = lookup?.entries?.firstOrNull()
            val headword = top?.headword ?: w.lemma.ifBlank { w.surface }
            val reading = top?.reading ?: w.lemmaReading ?: w.reading
            val meaning = top?.let(::formatComprehensiveMeaning).orEmpty()
            val pos = top?.let { formatPartsOfSpeech(it, w.pos) } ?: w.pos
            val jlpt = top?.jlpt?.let { "JLPT N${it.removePrefix("N")}" }.orEmpty()
            val pitch = runCatching { pitchDict.lookup(headword, reading) }.getOrDefault(emptyList())
                .let(::formatPitchAccents)

            val tags = buildList {
                addAll(baseTags)
                seed.sources.forEach { add("source::$it") }
                top?.jlpt?.let { add("jlpt::${sanitizeTag(it)}") }
            }
            out += AnkiCardData(
                word = headword,
                reading = reading,
                meaning = meaning,
                pitchAccent = pitch,
                partOfSpeech = pos,
                jlpt = jlpt,
                contextLine = seed.contextLine,
                songTitle = song.title,
                artist = song.artistText,
                album = albumTitle,
                tags = tags,
            )
        }
        out
    }

    /**
     * Inserts [cards] directly into AnkiDroid via its ContentProvider API, creating [deckName] and the
     * `"Prismatica Japanese"` note type if they don't exist yet. Returns the number of notes added.
     */
    suspend fun exportToAnkiDroid(
        context: Context,
        deckName: String,
        cards: List<AnkiCardData>,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            require(isAnkiDroidInstalled(context)) { "AnkiDroid is not installed" }
            require(hasAnkiDroidPermission(context)) { "AnkiDroid permission not granted" }
            val cr = context.contentResolver
            val safeDeck = deckName.trim().ifBlank { "Prismatica" }

            // 1. Find or create target deck
            val deckId = findOrCreateAnkiDroidDeck(cr, safeDeck)
                ?: error("Could not access or create AnkiDroid deck")

            // 2. Find or create Prismatica Japanese note model
            val modelId = findOrCreateAnkiDroidModel(cr, deckId)
                ?: error("Could not access or create AnkiDroid note model")

            // 3. Insert notes and assign cards to the chosen deck.
            // Provider Spec v2 supports bulkInsert on notes?deckId=<deckId> so cards are created in deckId directly.
            val valuesArr = Array(cards.size) { i ->
                val card = cards[i]
                ContentValues().apply {
                    put("mid", modelId)
                    put("flds", card.toFieldArray().joinToString(FIELD_SEPARATOR))
                    put("tags", card.tags.distinct().joinToString(" "))
                }
            }
            val bulkUri = NOTES_URI.buildUpon().appendQueryParameter("deckId", deckId.toString()).build()
            val bulkAdded = runCatching { cr.bulkInsert(bulkUri, valuesArr) }.getOrDefault(-1)
            if (bulkAdded > 0) return@runCatching bulkAdded

            // Fallback for Provider Spec v1: insert each note and move its cards via notes/{noteId}/cards/{ord}.
            var added = 0
            for (values in valuesArr) {
                val noteUri = cr.insert(NOTES_URI, values) ?: continue
                added++
                val cardsUri = Uri.withAppendedPath(noteUri, "cards")
                val ords = ArrayList<String>()
                runCatching {
                    cr.query(cardsUri, arrayOf("ord"), null, null, null)?.use { c ->
                        while (c.moveToNext()) ords += c.getString(0)
                    }
                }
                val targets = ords.ifEmpty { listOf("0") }
                for (ord in targets) {
                    val cardUri = Uri.withAppendedPath(cardsUri, ord)
                    val cardValues = ContentValues().apply { put("deck_id", deckId) }
                    cr.update(cardUri, cardValues, null, null)
                }
            }
            added
        }
    }

    private fun findOrCreateAnkiDroidDeck(cr: android.content.ContentResolver, deckName: String): Long? {
        cr.query(DECKS_URI, arrayOf("deck_id", "deck_name"), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1)?.trim().equals(deckName, ignoreCase = true)) return c.getLong(0)
            }
        }
        val values = ContentValues().apply { put("deck_name", deckName) }
        return cr.insert(DECKS_URI, values)?.lastPathSegment?.toLongOrNull()
    }

    private fun updateAnkiDroidModelTemplate(cr: android.content.ContentResolver, modelId: Long) {
        // FlashCardsContract.CardTemplate uses card_template_name, question_format, and answer_format.
        val templateUri = Uri.withAppendedPath(MODELS_URI, "$modelId/templates/0")
        val tmplValues = ContentValues().apply {
            put("card_template_name", "Recognition")
            put("question_format", CARD_Q_FMT.trim())
            put("answer_format", CARD_A_FMT.trim())
        }
        cr.update(templateUri, tmplValues, null, null)
        runCatching {
            val modelUri = Uri.withAppendedPath(MODELS_URI, modelId.toString())
            cr.update(modelUri, ContentValues().apply { put("css", CARD_CSS.trim()) }, null, null)
        }
    }

    private fun findOrCreateAnkiDroidModel(cr: android.content.ContentResolver, defaultDeckId: Long): Long? {
        cr.query(MODELS_URI, arrayOf("_id", "name"), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == MODEL_NAME) {
                    val existingId = c.getLong(0)
                    // Repair template/CSS in case an earlier version left AnkiDroid's dummy template.
                    runCatching { updateAnkiDroidModelTemplate(cr, existingId) }
                    return existingId
                }
            }
        }
        val values = ContentValues().apply {
            put("name", MODEL_NAME)
            put("field_names", FIELDS.joinToString(FIELD_SEPARATOR))
            put("num_cards", 1)
            put("css", CARD_CSS.trim())
            put("deck_id", defaultDeckId)
            put("sort_field_index", 0)
            put("type", 0)
        }
        val modelUri = cr.insert(MODELS_URI, values) ?: return null
        val modelId = modelUri.lastPathSegment?.toLongOrNull() ?: return null
        runCatching { updateAnkiDroidModelTemplate(cr, modelId) }
        return modelId
    }

    /**
     * Generates a standards-compliant universal Anki Package (`.apkg`) file in `cacheDir/share/` containing
     * `collection.anki2` (SQLite) and `media` (`{}`). Compatible with AnkiDroid, Anki Desktop, and AnkiMobile.
     */
    suspend fun exportApkgFile(
        context: Context,
        deckName: String,
        cards: List<AnkiCardData>,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val shareDir = File(context.cacheDir, "share").apply { mkdirs() }
            val safeDeck = deckName.trim().ifBlank { "Prismatica" }
            val outFile = File(shareDir, "${sanitizeFilename(safeDeck)}.apkg")
            val tempDb = File(shareDir, "collection_${System.currentTimeMillis()}.anki2")
            try {
                buildAnki2Database(tempDb, safeDeck, cards)
                ZipOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { zip ->
                    zip.putNextEntry(ZipEntry("collection.anki2"))
                    FileInputStream(tempDb).use { it.copyTo(zip) }
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry("media"))
                    zip.write("{}".toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                outFile
            } finally {
                tempDb.delete()
            }
        }
    }

    /** Builds a valid Anki 2.0/2.1 SQLite database (`collection.anki2`, schema v11) at [dbFile]. */
    internal fun buildAnki2Database(dbFile: File, deckName: String, cards: List<AnkiCardData>) {
        dbFile.delete()
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val modelId = 1700000000001L
        val deckId = 1700000000002L

        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            db.execSQL(
                """CREATE TABLE col (
                    id integer primary key, crt integer not null, mod integer not null, scm integer not null,
                    ver integer not null, dty integer not null, usn integer not null, ls integer not null,
                    conf text not null, models text not null, decks text not null, dconf text not null, tags text not null
                )""".trimIndent(),
            )
            db.execSQL(
                """CREATE TABLE notes (
                    id integer primary key, guid text not null, mid integer not null, mod integer not null,
                    usn integer not null, tags text not null, flds text not null, sfld text not null,
                    csum integer not null, flags integer not null, data text not null
                )""".trimIndent(),
            )
            db.execSQL(
                """CREATE TABLE cards (
                    id integer primary key, nid integer not null, did integer not null, ord integer not null,
                    mod integer not null, usn integer not null, type integer not null, queue integer not null,
                    due integer not null, ivl integer not null, factor integer not null, reps integer not null,
                    lapses integer not null, left integer not null, odue integer not null, odid integer not null,
                    flags integer not null, data text not null
                )""".trimIndent(),
            )
            db.execSQL(
                """CREATE TABLE revlog (
                    id integer primary key, cid integer not null, usn integer not null, ease integer not null,
                    ivl integer not null, lastIvl integer not null, factor integer not null, time integer not null, type integer not null
                )""".trimIndent(),
            )
            db.execSQL("CREATE TABLE graves (usn integer not null, oid integer not null, type integer not null)")

            val confJson = buildJsonObject {
                put("activeDecks", buildJsonArray { add(JsonPrimitive(deckId)) })
                put("curDeck", deckId)
                put("newSpread", 0)
                put("collapseTime", 1200)
                put("timeLim", 0)
                put("estTimes", true)
                put("dueCounts", true)
                put("curModel", modelId.toString())
                put("nextPos", cards.size + 1)
                put("sortType", "noteFld")
                put("sortBackwards", false)
                put("addToCur", true)
            }.toString()

            val fldsJson = buildJsonArray {
                FIELDS.forEachIndexed { idx, name ->
                    add(
                        buildJsonObject {
                            put("name", name)
                            put("ord", idx)
                            put("sticky", false)
                            put("rtl", false)
                            put("font", "Arial")
                            put("size", 20)
                            put("media", JsonArray(emptyList()))
                        },
                    )
                }
            }

            val tmplsJson = buildJsonArray {
                add(
                    buildJsonObject {
                        put("name", "Recognition")
                        put("ord", 0)
                        put("qfmt", CARD_Q_FMT.trim())
                        put("afmt", CARD_A_FMT.trim())
                        put("bqfmt", "")
                        put("bafmt", "")
                        put("did", JsonPrimitive(null as String?))
                    },
                )
            }

            val modelsJson = buildJsonObject {
                put(
                    modelId.toString(),
                    buildJsonObject {
                        put("id", modelId)
                        put("name", MODEL_NAME)
                        put("type", 0)
                        put("mod", nowSec)
                        put("usn", -1)
                        put("sortf", 0)
                        put("did", deckId)
                        put("tmpls", tmplsJson)
                        put("flds", fldsJson)
                        put("css", CARD_CSS.trim())
                        put("latexPre", "")
                        put("latexPost", "")
                        put("tags", JsonArray(emptyList()))
                        put("vers", JsonArray(emptyList()))
                    },
                )
            }.toString()

            val decksJson = buildJsonObject {
                put(
                    "1",
                    buildJsonObject {
                        put("id", 1)
                        put("name", "Default")
                        put("mod", nowSec)
                        put("usn", -1)
                        put("lrnToday", buildJsonArray { add(JsonPrimitive(0)); add(JsonPrimitive(0)) })
                        put("revToday", buildJsonArray { add(JsonPrimitive(0)); add(JsonPrimitive(0)) })
                        put("newToday", buildJsonArray { add(JsonPrimitive(0)); add(JsonPrimitive(0)) })
                        put("timeToday", buildJsonArray { add(JsonPrimitive(0)); add(JsonPrimitive(0)) })
                        put("collapsed", false)
                        put("desc", "")
                        put("dyn", 0)
                        put("conf", 1)
                        put("extendNew", 10)
                        put("extendRev", 50)
                    },
                )
                put(
                    deckId.toString(),
                    buildJsonObject {
                        put("id", deckId)
                        put("name", deckName)
                        put("mod", nowSec)
                        put("usn", -1)
                        put("lrnToday", buildJsonArray { add(JsonPrimitive(0)); add(JsonPrimitive(0)) })
                        put("revToday", buildJsonArray { add(JsonPrimitive(0)); add(JsonPrimitive(0)) })
                        put("newToday", buildJsonArray { add(JsonPrimitive(0)); add(JsonPrimitive(0)) })
                        put("timeToday", buildJsonArray { add(JsonPrimitive(0)); add(JsonPrimitive(0)) })
                        put("collapsed", false)
                        put("desc", "Exported from Prismatica")
                        put("dyn", 0)
                        put("conf", 1)
                        put("extendNew", 10)
                        put("extendRev", 50)
                    },
                )
            }.toString()

            val dconfJson = buildJsonObject {
                put(
                    "1",
                    buildJsonObject {
                        put("id", 1)
                        put("name", "Default")
                        put("mod", 0)
                        put("usn", 0)
                        put("maxTaken", 60)
                        put("autoplay", true)
                        put("timer", 0)
                        put("replayq", true)
                        put("new", buildJsonObject {
                            put("bury", true)
                            put("delays", buildJsonArray { add(JsonPrimitive(1)); add(JsonPrimitive(10)) })
                            put("initialFactor", 2500)
                            put("ints", buildJsonArray { add(JsonPrimitive(1)); add(JsonPrimitive(4)); add(JsonPrimitive(7)) })
                            put("order", 1)
                            put("perDay", 20)
                        })
                        put("rev", buildJsonObject {
                            put("bury", true)
                            put("ease4", 1.3)
                            put("fuzz", 0.05)
                            put("ivlFct", 1.0)
                            put("maxIvl", 36500)
                            put("perDay", 200)
                        })
                        put("lapse", buildJsonObject {
                            put("delays", buildJsonArray { add(JsonPrimitive(10)) })
                            put("leechAction", 0)
                            put("leechFails", 8)
                            put("minInt", 1)
                            put("mult", 0.0)
                        })
                    },
                )
            }.toString()

            db.beginTransaction()
            try {
                val colValues = ContentValues().apply {
                    put("id", 1)
                    put("crt", nowSec)
                    put("mod", nowMs)
                    put("scm", nowMs)
                    put("ver", 11)
                    put("dty", 0)
                    put("usn", 0)
                    put("ls", 0)
                    put("conf", confJson)
                    put("models", modelsJson)
                    put("decks", decksJson)
                    put("dconf", dconfJson)
                    put("tags", JsonObject(emptyMap()).toString())
                }
                db.insertOrThrow("col", null, colValues)

                cards.forEachIndexed { idx, card ->
                    val noteId = nowMs + idx * 2L
                    val cardId = noteId + 1L
                    val fieldsJoined = card.toFieldArray().joinToString(FIELD_SEPARATOR)
                    val tagsStr = card.tags.distinct().takeIf { it.isNotEmpty() }
                        ?.joinToString(" ", prefix = " ", postfix = " ").orEmpty()
                    val guid = stableGuid("$deckName|${card.word}|${card.reading}")
                    val csum = fieldChecksum(card.word)

                    val noteValues = ContentValues().apply {
                        put("id", noteId)
                        put("guid", guid)
                        put("mid", modelId)
                        put("mod", nowSec)
                        put("usn", -1)
                        put("tags", tagsStr)
                        put("flds", fieldsJoined)
                        put("sfld", card.word)
                        put("csum", csum)
                        put("flags", 0)
                        put("data", "")
                    }
                    db.insertOrThrow("notes", null, noteValues)

                    val cardValues = ContentValues().apply {
                        put("id", cardId)
                        put("nid", noteId)
                        put("did", deckId)
                        put("ord", 0)
                        put("mod", nowSec)
                        put("usn", -1)
                        put("type", 0)
                        put("queue", 0)
                        put("due", idx + 1)
                        put("ivl", 0)
                        put("factor", 0)
                        put("reps", 0)
                        put("lapses", 0)
                        put("left", 0)
                        put("odue", 0)
                        put("odid", 0)
                        put("flags", 0)
                        put("data", "")
                    }
                    db.insertOrThrow("cards", null, cardValues)
                }

                db.execSQL("CREATE INDEX ix_notes_usn ON notes (usn)")
                db.execSQL("CREATE INDEX ix_cards_usn ON cards (usn)")
                db.execSQL("CREATE INDEX ix_revlog_usn ON revlog (usn)")
                db.execSQL("CREATE INDEX ix_cards_nid ON cards (nid)")
                db.execSQL("CREATE INDEX ix_cards_sched ON cards (did, queue, due)")
                db.execSQL("CREATE INDEX ix_revlog_cid ON revlog (cid)")
                db.execSQL("CREATE INDEX ix_notes_csum ON notes (csum)")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            db.close()
        }
    }

    /** Formats [cards] as a universal UTF-8 TSV string with Anki 2.1.54+ auto-import header directives. */
    fun formatTsv(deckName: String, cards: List<AnkiCardData>): String {
        fun clean(s: String): String = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
        return buildString {
            append("#separator:tab\n")
            append("#html:false\n")
            append("#deck:").append(clean(deckName.ifBlank { "Prismatica" })).append('\n')
            append("#tags column:11\n")
            for (c in cards) {
                for (f in c.toFieldArray()) append(clean(f)).append('\t')
                append(c.tags.distinct().joinToString(" ")).append('\n')
            }
        }
    }

    /** Writes a universal `.tsv` file to `cacheDir/share/` ready to share or import into Anki / spreadsheets. */
    suspend fun exportTsvFile(
        context: Context,
        deckName: String,
        cards: List<AnkiCardData>,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val shareDir = File(context.cacheDir, "share").apply { mkdirs() }
            val safeDeck = deckName.trim().ifBlank { "Prismatica" }
            val outFile = File(shareDir, "${sanitizeFilename(safeDeck)}.tsv")
            outFile.writeText(formatTsv(safeDeck, cards), Charsets.UTF_8)
            outFile
        }
    }

    /** Shares an exported `.apkg` or `.tsv` file via Android's [FileProvider] and system share sheet. */
    fun shareExportFile(context: Context, file: File, mimeType: String, chooserTitle: String) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.share", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, chooserTitle))
    }

    internal fun sanitizeTag(raw: String): String =
        raw.trim().replace(Regex("\\s+"), "_").replace("::", "_").take(48)

    internal fun sanitizeFilename(raw: String): String =
        raw.trim().replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_').ifBlank { "prismatica_vocab" }.take(64)

    /** Anki's 32-bit unsigned integer checksum: first 8 hex digits of SHA-1 of the sort field. */
    internal fun fieldChecksum(sortField: String): Long {
        val sha1 = MessageDigest.getInstance("SHA-1").digest(sortField.toByteArray(Charsets.UTF_8))
        return ((sha1[0].toLong() and 0xFF) shl 24) or
            ((sha1[1].toLong() and 0xFF) shl 16) or
            ((sha1[2].toLong() and 0xFF) shl 8) or
            (sha1[3].toLong() and 0xFF)
    }

    private fun stableGuid(seed: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1").digest(seed.toByteArray(Charsets.UTF_8))
        return sha1.take(8).joinToString("") { "%02x".format(it) }
    }
}
