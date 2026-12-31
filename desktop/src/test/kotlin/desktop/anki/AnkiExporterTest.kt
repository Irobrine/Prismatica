package desktop.anki

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.vocab.MinableWord
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipFile

class AnkiExporterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun bookmark(
        id: String = "君|きみ",
        lemma: String = "君",
        reading: String = "きみ",
        meaning: String = "you",
        jlpt: String? = "N5",
        songTitle: String = "夜に駆ける",
        artist: String = "YOASOBI",
        contextLine: String = "君の名は",
        pitch: String? = "[1] 頭高",
    ) = VocabBookmarkEntity(
        id = id,
        lemma = lemma,
        surface = lemma,
        reading = reading,
        meaning = meaning,
        partOfSpeech = "Noun",
        jlpt = jlpt,
        pitchAccent = pitch,
        contextLine = contextLine,
        songId = "s1",
        songTitle = songTitle,
        songArtist = artist,
    )

    @Test
    fun cardFieldsMatchExporterFields() {
        assertEquals(10, AnkiExporter.FIELDS.size)
        val card = AnkiCardData("君", "きみ", "you", "[1] 頭高", "Noun", "JLPT N5", "君の名は", "夜に駆ける", "YOASOBI", "Album")
        assertEquals(listOf("君", "きみ", "you", "[1] 頭高", "Noun", "JLPT N5", "君の名は", "夜に駆ける", "YOASOBI", "Album"), card.toFieldArray().toList())
        assertEquals(10, card.toFieldArray().size)
    }

    @Test
    fun fromBookmarksMapsFieldsAndStructuredTags() {
        val cards = AnkiExporter.fromBookmarks(listOf(bookmark(), bookmark(id = "a|b", lemma = "a", reading = "b", jlpt = null, songTitle = "", artist = "")))
        assertEquals(2, cards.size)
        val first = cards[0]
        assertEquals("君", first.word)
        assertEquals("きみ", first.reading)
        assertEquals("you", first.meaning)
        assertEquals("[1] 頭高", first.pitchAccent)
        assertEquals("Noun", first.partOfSpeech)
        assertEquals("JLPT N5", first.jlpt)
        assertEquals("君の名は", first.contextLine)
        assertEquals("夜に駆ける", first.songTitle)
        assertEquals("YOASOBI", first.artist)
        assertEquals("", first.album)
        assertEquals(listOf("prismatica", "prismatica::bookmarks", "song::夜に駆ける", "artist::YOASOBI", "jlpt::N5"), first.tags)

        val second = cards[1]
        assertEquals("", second.jlpt)
        assertEquals(listOf("prismatica", "prismatica::bookmarks"), second.tags)
    }

    @Test
    fun formatTsvHasExactHeaderEscapingAndTagsColumn() {
        val deck = "My::Deck\tName"
        val card = AnkiCardData(
            word = "君",
            reading = "き\tみ",
            meaning = "you\nare",
            pitchAccent = "x\ry",
            partOfSpeech = "Noun",
            jlpt = "JLPT N5",
            contextLine = " 君 の\t名 ",
            songTitle = "Song",
            artist = "Artist",
            album = "Album",
            tags = listOf("prismatica", "song::Song", "prismatica"),
        )
        val tsv = AnkiExporter.formatTsv(deck, listOf(card))
        val lines = tsv.split('\n')
        assertEquals("#separator:tab", lines[0])
        assertEquals("#html:false", lines[1])
        assertEquals("#deck:My::Deck Name", lines[2])
        assertEquals("#tags column:11", lines[3])
        val parts = lines[4].split('\t')
        assertEquals(11, parts.size)
        assertEquals("君", parts[0])
        assertEquals("き み", parts[1])
        assertEquals("you are", parts[2])
        assertEquals("x y", parts[3])
        assertEquals("Noun", parts[4])
        assertEquals("JLPT N5", parts[5])
        assertEquals("君 の 名", parts[6])
        assertEquals("Song", parts[7])
        assertEquals("Artist", parts[8])
        assertEquals("Album", parts[9])
        assertEquals("prismatica song::Song", parts[10])
        assertTrue(tsv.endsWith("\n"))
        assertEquals("#deck:Prismatica", AnkiExporter.formatTsv("   ", listOf(card)).split('\n')[2])
    }

    @Test
    fun sanitizeTagAndFilenameMatchPhoneRules() {
        assertEquals("a_b_c", AnkiExporter.sanitizeTag("  a   b\tc  "))
        assertEquals("a_b", AnkiExporter.sanitizeTag("a::b"))
        assertEquals("x".repeat(48), AnkiExporter.sanitizeTag("x".repeat(80)))
        assertEquals("a_b_c", AnkiExporter.sanitizeFilename("a/b:c"))
        assertEquals("prismatica_vocab", AnkiExporter.sanitizeFilename("   /\\:*?\"<>|   "))
        assertEquals("a".repeat(64), AnkiExporter.sanitizeFilename("a".repeat(80)))
        assertEquals("a", AnkiExporter.sanitizeFilename("_a_"))
        assertEquals("prismatica_vocab", AnkiExporter.sanitizeFilename(""))
    }

    @Test
    fun checksumAndGuidMatchSha1Derivation() {
        val sort = "君"
        val sha = MessageDigest.getInstance("SHA-1").digest(sort.toByteArray(Charsets.UTF_8))
        val expected = ((sha[0].toLong() and 0xFF) shl 24) or ((sha[1].toLong() and 0xFF) shl 16) or
            ((sha[2].toLong() and 0xFF) shl 8) or (sha[3].toLong() and 0xFF)
        assertEquals(expected, AnkiExporter.fieldChecksum(sort))
        assertTrue(AnkiExporter.fieldChecksum(sort) in 0..0xFFFFFFFFL)

        val guid = AnkiExporter.stableGuid("deck|君|きみ")
        assertEquals(16, guid.length)
        assertTrue(guid.matches(Regex("[0-9a-f]{16}")))
        assertEquals(guid, AnkiExporter.stableGuid("deck|君|きみ"))
        assertNotEquals(guid, AnkiExporter.stableGuid("deck2|君|きみ"))
    }

    @Test
    fun exportApkgWritesZipWithValidSqliteCollection() {
        val deck = "Prismatica::夜"
        val cards = listOf(
            AnkiCardData("君", "きみ", "you", "[1] 頭高", "Noun", "JLPT N5", "君の名は", "夜に駆ける", "YOASOBI", "Album", listOf("prismatica", "song::夜", "song::夜")),
            AnkiCardData("夜", "よる", "night", "", "Noun", "", "夜に", "夜に駆ける", "YOASOBI", "", listOf("prismatica")),
        )
        val out = File(tmp.newFolder("out"), "deck.apkg")
        val nowMs = 1_700_000_000_000L
        val written = AnkiExporter.exportApkg(deck, cards, out, nowMs)
        assertEquals(out.absoluteFile, written)
        assertTrue(out.isFile)
        assertTrue(out.length() > 0)
        // No temp files left beside the output.
        assertEquals(listOf("deck.apkg"), out.parentFile!!.list()!!.sorted())

        ZipFile(out).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            assertTrue("collection.anki2" in names)
            assertTrue("media" in names)
            val media = zip.getInputStream(zip.getEntry("media")!!).readBytes().decodeToString()
            assertEquals("{}", media)

            val dbFile = File(tmp.newFolder("extract"), "collection.anki2")
            zip.getInputStream(zip.getEntry("collection.anki2")!!).use { input -> dbFile.outputStream().use { input.copyTo(it) } }
            val c = BundledSQLiteDriver().open(dbFile.absolutePath)
            try {
                val tables = c.query("SELECT name FROM sqlite_master WHERE type='table'") { st ->
                    buildList { while (st.step()) add(st.getText(0)) }
                }.toSet()
                assertTrue(tables.containsAll(setOf("col", "notes", "cards", "revlog", "graves")))
                val indexes = c.query("SELECT name FROM sqlite_master WHERE type='index'") { st ->
                    buildList { while (st.step()) add(st.getText(0)) }
                }.toSet()
                assertTrue(indexes.containsAll(setOf("ix_notes_usn", "ix_cards_usn", "ix_revlog_usn", "ix_cards_nid", "ix_cards_sched", "ix_revlog_cid", "ix_notes_csum")))

                val col = c.query("SELECT id, crt, mod, scm, ver, conf, models, decks, dconf, tags FROM col") { st ->
                    assertTrue(st.step())
                    listOf(
                        st.getLong(0), st.getLong(1), st.getLong(2), st.getLong(3), st.getLong(4),
                        st.getText(5), st.getText(6), st.getText(7), st.getText(8), st.getText(9),
                    )
                }
                assertEquals(1L, col[0])
                assertEquals(nowMs / 1000L, col[1])
                assertEquals(nowMs, col[2])
                assertEquals(nowMs, col[3])
                assertEquals(11L, col[4])
                val json = Json { ignoreUnknownKeys = true }
                val conf = json.parseToJsonElement(col[5] as String).jsonObject
                assertEquals(AnkiExporter.DECK_ID, conf["curDeck"]!!.jsonPrimitive.long)
                assertEquals(AnkiExporter.MODEL_ID.toString(), conf["curModel"]!!.jsonPrimitive.content)
                assertEquals(3, conf["nextPos"]!!.jsonPrimitive.int)

                val models = json.parseToJsonElement(col[6] as String).jsonObject
                val model = models[AnkiExporter.MODEL_ID.toString()]!!.jsonObject
                assertEquals(AnkiExporter.MODEL_NAME, model["name"]!!.jsonPrimitive.content)
                assertEquals(AnkiExporter.DECK_ID, model["did"]!!.jsonPrimitive.long)
                val flds = model["flds"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
                assertEquals(AnkiExporter.FIELDS.toList(), flds)
                val tmpl = model["tmpls"]!!.jsonArray.single().jsonObject
                assertEquals("Recognition", tmpl["name"]!!.jsonPrimitive.content)
                assertTrue(tmpl["qfmt"]!!.jsonPrimitive.content.contains("{{Word}}"))
                assertTrue(tmpl["afmt"]!!.jsonPrimitive.content.contains("{{Meaning}}"))
                assertTrue(tmpl["afmt"]!!.jsonPrimitive.content.contains("—"))
                assertTrue(model["css"]!!.jsonPrimitive.content.contains(".card"))

                val decks = json.parseToJsonElement(col[7] as String).jsonObject
                assertNotNull(decks["1"])
                val deckObj = decks[AnkiExporter.DECK_ID.toString()]!!.jsonObject
                assertEquals("Prismatica::夜", deckObj["name"]!!.jsonPrimitive.content)
                assertEquals("Exported from Prismatica", deckObj["desc"]!!.jsonPrimitive.content)

                val dconf = json.parseToJsonElement(col[8] as String).jsonObject
                val dconfObj = dconf["1"]!!.jsonObject
                assertEquals("Default", dconfObj["name"]!!.jsonPrimitive.content)
                assertEquals(20, dconfObj["new"]!!.jsonObject["perDay"]!!.jsonPrimitive.int)
                assertEquals(200, dconfObj["rev"]!!.jsonObject["perDay"]!!.jsonPrimitive.int)
                assertEquals(8, dconfObj["lapse"]!!.jsonObject["leechFails"]!!.jsonPrimitive.int)
                assertTrue(dconfObj["new"]!!.jsonObject["bury"]!!.jsonPrimitive.booleanOrNull == true)
                assertEquals("{}", col[9])

                val notes = c.query("SELECT id, guid, mid, mod, usn, tags, flds, sfld, csum, flags, data FROM notes ORDER BY id") { st ->
                    buildList {
                        while (st.step()) {
                            add(
                                NoteRow(
                                    id = st.getLong(0), guid = st.getText(1), mid = st.getLong(2), mod = st.getLong(3),
                                    usn = st.getLong(4), tags = st.getText(5), flds = st.getText(6), sfld = st.getText(7),
                                    csum = st.getLong(8), flags = st.getLong(9), data = st.getText(10),
                                ),
                            )
                        }
                    }
                }
                assertEquals(2, notes.size)
                val first = notes[0]
                assertEquals(nowMs, first.id)
                assertEquals(AnkiExporter.stableGuid("$deck|君|きみ"), first.guid)
                assertEquals(AnkiExporter.MODEL_ID, first.mid)
                assertEquals(nowMs / 1000L, first.mod)
                assertEquals(-1L, first.usn)
                assertEquals(" prismatica song::夜 ", first.tags)
                assertEquals(cards[0].toFieldArray().joinToString("\u001f"), first.flds)
                assertEquals("君", first.sfld)
                assertEquals(AnkiExporter.fieldChecksum("君"), first.csum)
                assertEquals(0L, first.flags)
                assertEquals("", first.data)
                assertEquals(nowMs + 2, notes[1].id)

                val cardRows = c.query("SELECT id, nid, did, ord, mod, usn, type, queue, due, ivl, factor, reps, lapses, left, odue, odid, flags, data FROM cards ORDER BY id") { st ->
                    buildList {
                        while (st.step()) {
                            add(
                                CardRow(
                                    id = st.getLong(0), nid = st.getLong(1), did = st.getLong(2), ord = st.getLong(3),
                                    mod = st.getLong(4), usn = st.getLong(5), type = st.getLong(6), queue = st.getLong(7),
                                    due = st.getLong(8), ivl = st.getLong(9), factor = st.getLong(10), reps = st.getLong(11),
                                    lapses = st.getLong(12), left = st.getLong(13), odue = st.getLong(14), odid = st.getLong(15),
                                    flags = st.getLong(16), data = st.getText(17),
                                ),
                            )
                        }
                    }
                }
                assertEquals(2, cardRows.size)
                assertEquals(nowMs + 1, cardRows[0].id)
                assertEquals(nowMs, cardRows[0].nid)
                assertEquals(AnkiExporter.DECK_ID, cardRows[0].did)
                assertEquals(0L, cardRows[0].ord)
                assertEquals(0L, cardRows[0].type)
                assertEquals(0L, cardRows[0].queue)
                assertEquals(1L, cardRows[0].due)
                assertEquals(2L, cardRows[1].due)
                assertEquals(-1L, cardRows[0].usn)
                assertEquals("", cardRows[0].data)
            } finally {
                c.close()
            }
        }
    }

    @Test
    fun exportTsvWritesUtf8FileAndErrorPathsAreSafe() {
        val dir = tmp.newFolder("tsv")
        val out = File(dir, "deck.tsv")
        val cards = listOf(AnkiCardData("君", "きみ", "you", tags = listOf("prismatica")))
        val written = AnkiExporter.exportTsv("Deck", cards, out)
        assertEquals(out.absoluteFile, written)
        assertEquals(AnkiExporter.formatTsv("Deck", cards), out.readText(Charsets.UTF_8))
        assertEquals("Deck.tsv", AnkiExporter.defaultFileName("Deck", "tsv"))
        assertEquals("prismatica_vocab.apkg", AnkiExporter.defaultFileName(" ", "apkg"))
        assertEquals(File(out.parentFile, "deck.tsv"), AnkiExporter.ensureExtension(File(out.parentFile, "deck"), "tsv"))
        assertEquals(out, AnkiExporter.ensureExtension(out, "tsv"))

        // A directory target fails cleanly and leaves no temp files.
        val targetDir = tmp.newFolder("wrong")
        try {
            AnkiExporter.exportTsv("Deck", cards, targetDir)
            fail("exportTsv into a directory should fail")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("directory"))
        }
        try {
            AnkiExporter.exportApkg("Deck", cards, targetDir)
            fail("exportApkg into a directory should fail")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("directory"))
        }
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test
    fun fromSongMinesMetadataAndLyricsAndEnriches() = runBlocking {
        val song = Song(
            id = "s1",
            title = "夜に駆ける",
            artists = listOf(ArtistRef("YOASOBI")),
            album = AlbumRef("Album"),
        )
        val lines = listOf(LyricLine(0L, "君の名は"), LyricLine(1000L, "君と夜"))
        val mined = DesktopJapaneseMiner.mineLines(lines)
        val lookups = mutableListOf<String>()
        val dict = object : VocabDictionary {
            override suspend fun lookup(word: MinableWord): VocabLookup {
                lookups += word.lemma
                return when (word.lemma) {
                    "君" -> VocabLookup(
                        entries = listOf(
                            VocabEntry(
                                headword = "君", reading = "きみ", isCommon = true, jlpt = "N5",
                                senses = listOf(VocabSense(glosses = listOf("you", "buddy"), partsOfSpeech = listOf("Noun"))),
                                source = "jisho",
                            ),
                        ),
                        source = "jisho",
                    )
                    else -> VocabLookup()
                }
            }
        }
        val pitch = object : PitchDictionary {
            override suspend fun lookup(headword: String, reading: String): List<PitchAccent> =
                if (headword == "君") listOf(PitchAccent(1, "頭高")) else emptyList()
        }
        val progress = mutableListOf<Pair<Int, Int>>()
        val cards = AnkiExporter.fromSong(song, lines, mined, dict, pitch) { done, total -> progress += done to total }
        assertTrue(cards.isNotEmpty())
        assertTrue(progress.isNotEmpty())
        assertEquals(progress.last().second, cards.size)
        assertTrue("君" in lookups)
        val kimi = cards.first { it.word == "君" }
        assertEquals("きみ", kimi.reading)
        assertEquals("you; buddy", kimi.meaning)
        assertEquals("Noun", kimi.partOfSpeech)
        assertEquals("JLPT N5", kimi.jlpt)
        assertEquals("[1] 頭高", kimi.pitchAccent)
        assertEquals("君の名は", kimi.contextLine)
        assertEquals("夜に駆ける", kimi.songTitle)
        assertEquals("YOASOBI", kimi.artist)
        assertEquals("Album", kimi.album)
        assertTrue(kimi.tags.contains("prismatica"))
        assertTrue(kimi.tags.contains("song::夜に駆ける"))
        assertTrue(kimi.tags.contains("artist::YOASOBI"))
        assertTrue(kimi.tags.contains("album::Album"))
        assertTrue(kimi.tags.contains("source::lyrics"))
        assertTrue(kimi.tags.contains("jlpt::N5"))
        // Metadata kanji are mined too (title line gives source::title).
        val yoru = cards.first { it.word == "夜" }
        assertTrue(yoru.tags.contains("source::title") || yoru.tags.contains("source::lyrics"))
        // Offline / missing lookups still produce cards with the word and source reading.
        val name = cards.first { it.word == "名" }
        assertEquals("", name.meaning)
        assertEquals("", name.reading)
        assertEquals("君の名は", name.contextLine)
    }

    @Test
    fun minerAndDictionaryParsingWorkOffline() {
        assertTrue(DesktopJapaneseMiner.isJapanese("s", listOf(LyricLine(0L, "君の名は")), "夜に駆ける"))
        assertFalse(DesktopJapaneseMiner.isJapanese("s", listOf(LyricLine(0L, "Hello world")), "Song", "Artist"))
        val words = DesktopJapaneseMiner.mineText("君の名はカタカナ")
        assertEquals(listOf("君", "名", "カタカナ"), words.map { it.lemma })
        assertEquals("かたかな", words.last().reading)
        assertTrue(DesktopJapaneseMiner.mineText("hello 123").isEmpty())

        val json = """
            {"data":[{"japanese":[{"word":"君","reading":"きみ"},{"word":"きみ","reading":"きみ"}],
              "is_common":true,"jlpt":["jlpt-n5"],
              "senses":[{"english_definitions":["you","buddy"],"parts_of_speech":["Noun"],"tags":["common"]}]}]}
        """.trimIndent()
        val entries = DesktopVocabDictionary().parseJishoResponse(json)
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals("君", entry.headword)
        assertEquals("きみ", entry.reading)
        assertEquals("N5", entry.jlpt)
        assertTrue(entry.isCommon)
        assertEquals(listOf("you", "buddy"), entry.senses.single().glosses)
        assertEquals(listOf("Noun"), entry.senses.single().partsOfSpeech)
    }

    private data class NoteRow(
        val id: Long, val guid: String, val mid: Long, val mod: Long, val usn: Long, val tags: String,
        val flds: String, val sfld: String, val csum: Long, val flags: Long, val data: String,
    )

    private data class CardRow(
        val id: Long, val nid: Long, val did: Long, val ord: Long, val mod: Long, val usn: Long, val type: Long,
        val queue: Long, val due: Long, val ivl: Long, val factor: Long, val reps: Long, val lapses: Long,
        val left: Long, val odue: Long, val odid: Long, val flags: Long, val data: String,
    )

    private fun <T> SQLiteConnection.query(sql: String, read: (SQLiteStatement) -> T): T {
        val st = prepare(sql)
        try {
            return read(st)
        } finally {
            st.close()
        }
    }

    private val kotlinx.serialization.json.JsonPrimitive.long: Long get() = content.toLong()
}
