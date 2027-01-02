package desktop.anki

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.vocab.MinableWord
import com.prism.music.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A single Japanese vocabulary card prepared for a desktop Anki `.apkg` package or `.tsv` file.
 * The ten fields, order, templates, CSS and default model name match the phone's AnkiExporter, so decks exported on
 * either side are interchangeable. (The phone's direct AnkiDroid ContentProvider export is deliberately not carried
 * over to the desktop.)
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
 * Desktop Japanese vocabulary exporter (B13, Choice 13 C):
 * 1. Universal Anki Package (`.apkg`) - `collection.anki2` SQLite (schema v11, bundled SQLite, no JDBC/Android
 *    SQLite) + `media` JSON in a zip, compatible with Anki Desktop, AnkiDroid and AnkiMobile.
 * 2. Universal TSV (`.tsv`) - UTF-8 tab-separated file with Anki 2.1.54+ header directives (`#separator:tab`,
 *    `#deck:`, `#tags column:11`).
 * Files are written through a temporary file beside the target and an atomic move, never leaving half a file.
 */
object AnkiExporter {
    private const val FIELD_SEPARATOR = "\u001f"
    private const val DEFAULT_DECK = "Prismatica"

    const val MODEL_NAME = "Prismatica Japanese"
    const val MODEL_ID = 1700000000001L
    const val DECK_ID = 1700000000002L
    const val SCHEMA_VERSION = 11
    const val COLLECTION_ENTRY = "collection.anki2"
    const val MEDIA_ENTRY = "media"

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

    /** Converts saved [bookmarks] into [AnkiCardData] entries with structured Anki tags (the phone's mapping). */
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

    /**
     * Collects unique Japanese words from a song's lyrics, title, artist name(s) and album title and enriches them
     * with definitions, POS and JLPT from [dictionary] and pitch from [pitchDict] when available. Missing lookups
     * still produce a card with the word/reading/context so an export works offline.
     */
    suspend fun fromSong(
        song: Song,
        lines: List<LyricLine>,
        minedLyrics: List<List<MinableWord>>,
        dictionary: VocabDictionary = NoVocabDictionary,
        pitchDict: PitchDictionary = NoPitchDictionary,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<AnkiCardData> {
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

        // 1. Words from song metadata (title, artist, album) when they contain Japanese text.
        val albumTitle = song.album?.title.orEmpty()
        val metaLines = buildList {
            if (song.title.isNotBlank() && DesktopJapaneseMiner.hasJapanese(song.title)) {
                add(Triple(song.title, "Title: ${song.title}", "title"))
            }
            if (song.artistText.isNotBlank() && DesktopJapaneseMiner.hasJapanese(song.artistText)) {
                add(Triple(song.artistText, "Artist: ${song.artistText}", "artist"))
            }
            if (albumTitle.isNotBlank() && DesktopJapaneseMiner.hasJapanese(albumTitle)) {
                add(Triple(albumTitle, "Album: $albumTitle", "album"))
            }
        }
        metaLines.forEach { (text, context, tag) ->
            addWords(DesktopJapaneseMiner.mineText(text), context, tag)
        }

        // 2. Words from all lyric lines.
        minedLyrics.forEachIndexed { idx, words ->
            val lineText = lines.getOrNull(idx)?.text.orEmpty()
            addWords(words, lineText, "lyrics")
        }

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
            val lookup = runCatching { dictionary.lookup(w) }.getOrNull() ?: VocabLookup()
            val top = lookup.entries.firstOrNull()
            val headword = top?.headword ?: w.lemma.ifBlank { w.surface }
            val reading = top?.reading ?: w.lemmaReading ?: w.reading
            val senses = top?.senses.orEmpty().filter { it.glosses.isNotEmpty() }.take(5)
            val firstPos = senses.firstOrNull()?.partsOfSpeech?.firstOrNull()
            val meaning = if (senses.isEmpty()) {
                ""
            } else if (senses.size == 1) {
                senses.first().glosses.take(6).joinToString("; ")
            } else {
                senses.mapIndexed { idx, s ->
                    val pos = s.partsOfSpeech.firstOrNull()?.takeIf { it.isNotBlank() && it != firstPos }
                    val gloss = s.glosses.take(5).joinToString("; ")
                    if (pos != null) "${idx + 1}. $gloss ($pos)" else "${idx + 1}. $gloss"
                }.joinToString("\n")
            }
            val pos = top?.senses?.flatMap { it.partsOfSpeech }?.filter { it.isNotBlank() }?.distinct()?.take(3)?.joinToString(", ")
                .orEmpty().ifBlank { w.pos }
            val jlpt = top?.jlpt?.let { "JLPT N${it.removePrefix("N")}" }.orEmpty()
            val pitch = runCatching { pitchDict.lookup(headword, reading) }.getOrDefault(emptyList())
                .map { "[${it.downstep}] ${it.label}" }.distinct().take(2).joinToString(" / ")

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
        return out
    }

    /** The suggested file name for a deck (`sanitizeFilename(deck)` + extension). */
    fun defaultFileName(deckName: String, extension: String): String {
        val safeDeck = deckName.trim()
        return "${sanitizeFilename(safeDeck)}.${extension.trim().trimStart('.')}"
    }

    /** Ensures [file] has the [extension] (e.g. ".apkg"), adding it when the picker omitted it. */
    fun ensureExtension(file: File, extension: String): File {
        val ext = extension.trim().trimStart('.')
        if (file.name.endsWith(".$ext", ignoreCase = true)) return file
        return File(file.parentFile, "${file.name}.$ext")
    }

    /**
     * Writes a standards-compliant universal Anki Package (`.apkg`) to [target] atomically. Contains
     * `collection.anki2` (SQLite, schema v11) and `media` (`{}`).
     */
    fun exportApkg(
        deckName: String,
        cards: List<AnkiCardData>,
        target: File,
        nowMs: Long = System.currentTimeMillis(),
    ): File {
        val safeDeck = deckName.trim().ifBlank { DEFAULT_DECK }
        val outFile = target.absoluteFile
        if (outFile.isDirectory) throw IOException("Target is a directory: ${outFile.path}")
        val parent = outFile.parentFile ?: throw IOException("Target has no parent folder: ${outFile.path}")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("Couldn't create ${parent.path}")
        val tempDb = File.createTempFile("prism-anki-", ".anki2", parent)
        val tempZip = File.createTempFile("prism-export-", ".tmp", parent)
        try {
            tempDb.delete()
            buildAnki2Database(tempDb, safeDeck, cards, nowMs)
            FileOutputStream(tempZip).use { fos ->
                ZipOutputStream(BufferedOutputStream(KeepOpenOutputStream(fos))).use { zip ->
                    zip.putNextEntry(ZipEntry(COLLECTION_ENTRY))
                    FileInputStream(tempDb).use { it.copyTo(zip) }
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry(MEDIA_ENTRY))
                    zip.write("{}".toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                fos.flush()
                fos.fd.sync()
            }
            moveAtomic(tempZip, outFile)
            return outFile
        } finally {
            deleteTemp(tempDb)
            tempZip.delete()
            for (suffix in listOf("-wal", "-shm", "-journal")) {
                File(tempDb.path + suffix).delete()
            }
        }
    }

    /** Phone-named helper: writes `.apkg` to [target], wrapping failures in a [Result]. */
    fun exportApkgFile(deckName: String, cards: List<AnkiCardData>, target: File): Result<File> =
        runCatching { exportApkg(deckName, cards, target) }

    /** Phone-named helper: writes `.tsv` to [target], wrapping failures in a [Result]. */
    fun exportTsvFile(deckName: String, cards: List<AnkiCardData>, target: File): Result<File> =
        runCatching { exportTsv(deckName, cards, target) }

    /** Writes the universal UTF-8 TSV to [target] atomically. */
    fun exportTsv(
        deckName: String,
        cards: List<AnkiCardData>,
        target: File,
    ): File {
        val safeDeck = deckName.trim().ifBlank { DEFAULT_DECK }
        val outFile = target.absoluteFile
        if (outFile.isDirectory) throw IOException("Target is a directory: ${outFile.path}")
        val parent = outFile.parentFile ?: throw IOException("Target has no parent folder: ${outFile.path}")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("Couldn't create ${parent.path}")
        val temp = File.createTempFile("prism-export-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { out ->
                out.write(formatTsv(safeDeck, cards).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            moveAtomic(temp, outFile)
            return outFile
        } finally {
            temp.delete()
        }
    }

    /**
     * Builds a valid Anki 2.0/2.1 SQLite database (`collection.anki2`, schema v11) at [dbFile] using the bundled
     * SQLite driver (no JDBC, no Android SQLite).
     */
    fun buildAnki2Database(
        dbFile: File,
        deckName: String,
        cards: List<AnkiCardData>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        dbFile.absoluteFile.parentFile?.mkdirs()
        deleteTemp(dbFile)
        val nowSec = nowMs / 1000L
        val modelId = MODEL_ID
        val deckId = DECK_ID
        val db = BundledSQLiteDriver().open(dbFile.absolutePath)
        try {
            db.prepare("PRAGMA journal_mode=DELETE").use { it.step() }
            db.prepare("PRAGMA synchronous=OFF").use { it.step() }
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
                        put("did", JsonNull)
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

            db.execSQL("BEGIN IMMEDIATE")
            try {
                db.insertRow(
                    "col",
                    "id" to 1L,
                    "crt" to nowSec,
                    "mod" to nowMs,
                    "scm" to nowMs,
                    "ver" to SCHEMA_VERSION.toLong(),
                    "dty" to 0L,
                    "usn" to 0L,
                    "ls" to 0L,
                    "conf" to confJson,
                    "models" to modelsJson,
                    "decks" to decksJson,
                    "dconf" to dconfJson,
                    "tags" to JsonObject(emptyMap()).toString(),
                )

                cards.forEachIndexed { idx, card ->
                    val noteId = nowMs + idx * 2L
                    val cardId = noteId + 1L
                    val fieldsJoined = card.toFieldArray().joinToString(FIELD_SEPARATOR)
                    val tagsStr = card.tags.distinct().takeIf { it.isNotEmpty() }
                        ?.joinToString(" ", prefix = " ", postfix = " ").orEmpty()
                    val guid = stableGuid("$deckName|${card.word}|${card.reading}")
                    val csum = fieldChecksum(card.word)

                    db.insertRow(
                        "notes",
                        "id" to noteId,
                        "guid" to guid,
                        "mid" to modelId,
                        "mod" to nowSec,
                        "usn" to -1L,
                        "tags" to tagsStr,
                        "flds" to fieldsJoined,
                        "sfld" to card.word,
                        "csum" to csum,
                        "flags" to 0L,
                        "data" to "",
                    )
                    db.insertRow(
                        "cards",
                        "id" to cardId,
                        "nid" to noteId,
                        "did" to deckId,
                        "ord" to 0L,
                        "mod" to nowSec,
                        "usn" to -1L,
                        "type" to 0L,
                        "queue" to 0L,
                        "due" to (idx + 1).toLong(),
                        "ivl" to 0L,
                        "factor" to 0L,
                        "reps" to 0L,
                        "lapses" to 0L,
                        "left" to 0L,
                        "odue" to 0L,
                        "odid" to 0L,
                        "flags" to 0L,
                        "data" to "",
                    )
                }

                db.execSQL("CREATE INDEX ix_notes_usn ON notes (usn)")
                db.execSQL("CREATE INDEX ix_cards_usn ON cards (usn)")
                db.execSQL("CREATE INDEX ix_revlog_usn ON revlog (usn)")
                db.execSQL("CREATE INDEX ix_cards_nid ON cards (nid)")
                db.execSQL("CREATE INDEX ix_cards_sched ON cards (did, queue, due)")
                db.execSQL("CREATE INDEX ix_revlog_cid ON revlog (cid)")
                db.execSQL("CREATE INDEX ix_notes_csum ON notes (csum)")
                db.execSQL("COMMIT")
            } catch (e: Throwable) {
                runCatching { db.execSQL("ROLLBACK") }
                throw e
            }
        } finally {
            db.close()
        }
    }

    /** Formats [cards] as a universal UTF-8 TSV with Anki 2.1.54+ auto-import header directives (the phone's exact format). */
    fun formatTsv(deckName: String, cards: List<AnkiCardData>): String {
        fun clean(s: String): String = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
        return buildString {
            append("#separator:tab\n")
            append("#html:false\n")
            append("#deck:").append(clean(deckName.ifBlank { DEFAULT_DECK })).append('\n')
            append("#tags column:11\n")
            for (c in cards) {
                for (f in c.toFieldArray()) append(clean(f)).append('\t')
                append(c.tags.distinct().joinToString(" ")).append('\n')
            }
        }
    }

    /** Anki tags cannot hold whitespace or `::` nesting separators; matches the phone's sanitizeTag. */
    fun sanitizeTag(raw: String): String =
        raw.trim().replace(Regex("\\s+"), "_").replace("::", "_").take(48)

    /** A safe file name for a deck; matches the phone's sanitizeFilename. */
    fun sanitizeFilename(raw: String): String =
        raw.trim().replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_').ifBlank { "prismatica_vocab" }.take(64)

    /** Anki's 32-bit unsigned integer checksum: first 8 hex digits of SHA-1 of the sort field. */
    fun fieldChecksum(sortField: String): Long {
        val sha1 = MessageDigest.getInstance("SHA-1").digest(sortField.toByteArray(Charsets.UTF_8))
        return ((sha1[0].toLong() and 0xFF) shl 24) or
            ((sha1[1].toLong() and 0xFF) shl 16) or
            ((sha1[2].toLong() and 0xFF) shl 8) or
            (sha1[3].toLong() and 0xFF)
    }

    /** Stable note GUID: first 8 bytes of SHA-1 of `deck|word|reading`, lower-case hex (16 chars). */
    fun stableGuid(seed: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1").digest(seed.toByteArray(Charsets.UTF_8))
        return sha1.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun SQLiteConnection.insertRow(table: String, vararg values: Pair<String, Any?>) {
        val cols = values.joinToString(",") { it.first }
        val marks = values.joinToString(",") { "?" }
        prepare("INSERT INTO $table ($cols) VALUES ($marks)").use { st ->
            values.forEachIndexed { index, (_, value) ->
                val i = index + 1
                when (value) {
                    null -> st.bindNull(i)
                    is Long -> st.bindLong(i, value)
                    is Int -> st.bindLong(i, value.toLong())
                    is Boolean -> st.bindLong(i, if (value) 1L else 0L)
                    is Double -> st.bindDouble(i, value)
                    is Float -> st.bindDouble(i, value.toDouble())
                    else -> st.bindText(i, value.toString())
                }
            }
            st.step()
        }
    }

    private fun deleteTemp(file: File) {
        runCatching { file.delete() }
        for (suffix in listOf("-wal", "-shm", "-journal")) runCatching { File(file.path + suffix).delete() }
    }

    private fun moveAtomic(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Couldn't write ${to.path}: ${e.message}", e)
        }
    }

    private class KeepOpenOutputStream(out: OutputStream) : FilterOutputStream(out) {
        override fun close() {
            flush()
        }
    }
}
