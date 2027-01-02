package com.prism.music

import com.prism.music.data.ModelStore
import com.prism.music.data.lyrics.RubySpan
import com.prism.music.data.lyrics.roman.Japanese
import com.prism.music.data.lyrics.vocab.DictSource
import com.prism.music.data.lyrics.vocab.JapaneseMorpheme
import com.prism.music.data.lyrics.vocab.JapaneseWordDictionary
import com.prism.music.data.lyrics.vocab.JapaneseWordMiner
import com.prism.music.data.lyrics.vocab.KanjiDictionary
import com.prism.music.data.lyrics.vocab.MinableWord
import com.prism.music.data.lyrics.vocab.WordEntry
import com.prism.music.data.lyrics.vocab.WordSense
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class)
class JapaneseVocabMiningTest {

    @Test
    fun kuromojiTokenizesAndGroupsConjugatedVerbsAccurately() {
        val reader = Japanese.bundled()
        val line = "君の名前を忘れられなかった"
        val morphemes = reader.tokenizeForMining(line)
        val mined = JapaneseWordMiner.mine(line, morphemes)

        // Particles like の and を should not be standalone minable words
        assertFalse(mined.any { it.surface == "の" || it.surface == "を" })

        val kimi = mined.firstOrNull { it.surface == "君" }
        assertNotNull("Expected 君 to be mined", kimi)
        assertEquals("きみ", kimi!!.reading)
        assertEquals(listOf('君'), kimi.kanjiList)

        val namae = mined.firstOrNull { it.surface == "名前" }
        assertNotNull("Expected 名前 to be mined", namae)
        assertEquals("なまえ", namae!!.reading)
        assertEquals(listOf('名', '前'), namae.kanjiList)

        // Conjugated verb 忘れられなかった should be grouped as one tappable word with lemma 忘れる
        val verb = mined.firstOrNull { it.lemma == "忘れる" }
        assertNotNull("Expected conjugated verb 忘れる in $mined", verb)
        assertEquals("忘れられなかった", verb!!.surface)
        assertEquals("わすれる", verb.lemmaReading)
        assertTrue(verb.conjugation.orEmpty().contains("negative"))
        assertTrue(verb.conjugation.orEmpty().contains("past"))
    }

    @Test
    fun sourceFuriganaOverridesContextualReading() {
        val line = "宇宙を見上げて"
        val morphemes = listOf(
            JapaneseMorpheme("宇宙", 0, 2, "宇宙", "宇宙", "うちゅう", "名詞"),
            JapaneseMorpheme("を", 2, 3, "を", "を", "を", "助詞"),
            JapaneseMorpheme("見上げ", 3, 6, "見上げる", "見上げる", "みあげ", "動詞"),
            JapaneseMorpheme("て", 6, 7, "て", "て", "て", "助詞", "接続助詞"),
        )
        // KuGou-style gikun: 宇宙 sung as そら
        val sourceRuby = listOf(RubySpan(0, 2, "そら"))
        val mined = JapaneseWordMiner.mine(line, morphemes, sourceRuby)

        val sora = mined.first { it.surface == "宇宙" }
        assertEquals("そら", sora.reading)
        assertEquals("そら", sora.lemmaReading)

        val miageru = mined.first { it.lemma == "見上げる" }
        assertEquals("見上げて", miageru.surface)
        assertEquals("みあげる", miageru.lemmaReading)
    }

    @Test
    fun fallbackMinerExtractsKanjiAndKatakanaWithoutDictionary() {
        val line = "夜空のメロディーが響く"
        val mined = JapaneseWordMiner.mine(line, emptyList())
        assertTrue(mined.any { it.surface == "夜空" })
        assertTrue(mined.any { it.surface == "メロディー" && it.reading == "めろでぃー" })
        assertTrue(mined.any { it.surface == "響" })
    }

    @Test
    fun rankEntriesDisambiguatesHomographsByContextualReadingAndPos() {
        val soraWord = MinableWord(
            start = 0, end = 1, surface = "空", lemma = "空", normalizedForm = "空",
            reading = "そら", lemmaReading = "そら", pos = "名詞",
        )
        val karaEntry = WordEntry(
            headword = "空", reading = "から", romaji = "kara", isCommon = true,
            senses = listOf(WordSense(listOf("emptiness", "empty"), listOf("Noun", "No-adjective"))),
            source = DictSource.JMDICT_OFFLINE,
        )
        val soraEntry = WordEntry(
            headword = "空", reading = "そら", romaji = "sora", isCommon = true,
            senses = listOf(WordSense(listOf("sky", "the air", "the heavens"), listOf("Noun"))),
            source = DictSource.JMDICT_OFFLINE,
        )
        val archaicEntry = WordEntry(
            headword = "空", reading = "うつろ", romaji = "utsuro", isCommon = false,
            senses = listOf(WordSense(listOf("hollow"), listOf("Noun"), listOf("Archaic"))),
            source = DictSource.JMDICT_OFFLINE,
        )

        val ranked = JapaneseWordDictionary.rankEntries(listOf(karaEntry, archaicEntry, soraEntry), soraWord)
        assertEquals("そら", ranked.first().reading)
        assertEquals("sky", ranked.first().senses.first().glosses.first())
    }

    @Test
    fun inferLemmaReadingHandlesGodanIchidanAndIAdjectives() {
        assertEquals("なく", JapaneseWordMiner.inferLemmaReading("泣い", "ない", "泣く"))
        assertEquals("たべる", JapaneseWordMiner.inferLemmaReading("食べ", "たべ", "食べる"))
        assertEquals("うつくしい", JapaneseWordMiner.inferLemmaReading("美しかっ", "うつくしかっ", "美しい"))
        assertEquals("ゆめ", JapaneseWordMiner.inferLemmaReading("夢", "ゆめ", "夢"))
    }

    @Test
    fun parseJmDictAndKanjidicAndOnlineApis() {
        val dummyStore = ModelStore(androidx.test.core.app.ApplicationProvider.getApplicationContext(), OkHttpClient())
        val wordDict = JapaneseWordDictionary(dummyStore, OkHttpClient())
        val kanjiDict = KanjiDictionary(dummyStore, OkHttpClient(), wordDict)

        val jmLine = """
            {"id":"1358280","kanji":[{"common":true,"text":"食べる","tags":[]}],"kana":[{"common":true,"text":"たべる","tags":[],"appliesToKanji":["*"]}],"sense":[{"partOfSpeech":["v1","vt"],"appliesToKanji":["*"],"appliesToKana":["*"],"misc":[],"field":[],"gloss":[{"lang":"eng","text":"to eat"}],"examples":[{"sentences":[{"lang":"jpn","text":"ご飯を食べる。"},{"lang":"eng","text":"I eat rice."}]}]}]}
        """.trimIndent()
        val parsedWord = wordDict.parseJmDictLine(jmLine)
        assertNotNull(parsedWord)
        assertEquals("食べる", parsedWord!!.entry.headword)
        assertEquals("たべる", parsedWord.entry.reading)
        assertEquals("taberu", parsedWord.entry.romaji)
        assertTrue(parsedWord.entry.isCommon)
        assertEquals("to eat", parsedWord.entry.senses.first().glosses.first())
        assertEquals("ご飯を食べる。", parsedWord.entry.senses.first().examples.first().japanese)

        val kanjiLine = """
            {"literal":"夢","radicals":[{"type":"classical","value":36}],"misc":{"grade":5,"strokeCounts":[13],"frequency":943,"jlptLevel":2},"readingMeaning":{"groups":[{"readings":[{"type":"ja_on","value":"ム"},{"type":"ja_kun","value":"ゆめ"}],"meanings":[{"lang":"en","value":"dream"},{"lang":"en","value":"vision"}]}],"nanori":["ゆ"]}}
        """.trimIndent()
        val parsedKanji = kanjiDict.parseKanjidicLine(kanjiLine)
        assertNotNull(parsedKanji)
        assertEquals("夢", parsedKanji!!.kanji)
        assertEquals(13, parsedKanji.strokeCount)
        assertEquals(5, parsedKanji.grade)
        assertEquals(943, parsedKanji.frequency)
        assertEquals("夕", parsedKanji.radicalGlyph)
        assertEquals(listOf("ム"), parsedKanji.onReadings)
        assertEquals(listOf("ゆめ"), parsedKanji.kunReadings)
        assertEquals(listOf("ゆ"), parsedKanji.nanori)
        assertEquals(listOf("dream", "vision"), parsedKanji.meanings)
    }

    @Test
    fun pitchAccentSplitsMoraeAndClassifiesPatternsAccurately() {
        assertEquals(listOf("きょ", "う"), com.prism.music.data.lyrics.vocab.PitchAccentDictionary.splitMorae("きょう"))
        assertEquals(listOf("が", "っ", "こ", "う"), com.prism.music.data.lyrics.vocab.PitchAccentDictionary.splitMorae("がっこう"))
        assertEquals(listOf("しゃ", "し", "ん"), com.prism.music.data.lyrics.vocab.PitchAccentDictionary.splitMorae("しゃしん"))

        // Heiban [0]: さくら (L H H + H particle)
        val heiban = com.prism.music.data.lyrics.vocab.PitchAccentDictionary.buildPitchInfo("さくら", 0)
        assertEquals(com.prism.music.data.lyrics.vocab.PitchPattern.HEIBAN, heiban.pattern)
        assertEquals(listOf(false, true, true), heiban.moraHigh)
        assertTrue(heiban.particleHigh)

        // Atamadaka [1]: そら (H L + L particle)
        val atamadaka = com.prism.music.data.lyrics.vocab.PitchAccentDictionary.buildPitchInfo("そら", 1)
        assertEquals(com.prism.music.data.lyrics.vocab.PitchPattern.ATAMADAKA, atamadaka.pattern)
        assertEquals(listOf(true, false), atamadaka.moraHigh)
        assertFalse(atamadaka.particleHigh)

        // Nakadaka [2]: たべる (L H L + L particle)
        val nakadaka = com.prism.music.data.lyrics.vocab.PitchAccentDictionary.buildPitchInfo("たべる", 2)
        assertEquals(com.prism.music.data.lyrics.vocab.PitchPattern.NAKADAKA, nakadaka.pattern)
        assertEquals(listOf(false, true, false), nakadaka.moraHigh)
        assertFalse(nakadaka.particleHigh)

        // Odaka [3]: こころ / はなし (L H H + L particle)
        val odaka = com.prism.music.data.lyrics.vocab.PitchAccentDictionary.buildPitchInfo("はなし", 3)
        assertEquals(com.prism.music.data.lyrics.vocab.PitchPattern.ODAKA, odaka.pattern)
        assertEquals(listOf(false, true, true), odaka.moraHigh)
        assertFalse(odaka.particleHigh)

        // Kanjium line parser
        val parsed = com.prism.music.data.lyrics.vocab.PitchAccentDictionary.parseKanjiumLine("食べる\tたべる\t2")
        assertEquals(Triple("食べる", "たべる", "2"), parsed)
    }

    @Test
    fun suruVerbCompoundingAndGrammarBreakdown() {
        val reader = Japanese.bundled()
        val line = "君と約束した"
        val mined = JapaneseWordMiner.mine(line, reader.tokenizeForMining(line))
        val yakusoku = mined.firstOrNull { it.lemma == "約束" }
        assertNotNull("Expected 約束 suru-verb in $mined", yakusoku)
        assertEquals("約束した", yakusoku!!.surface)
        assertEquals("やくそく", yakusoku.lemmaReading)
        assertTrue(yakusoku.breakdown.size >= 3)
        assertEquals("noun stem", yakusoku.breakdown[0].role)
        assertEquals("do (suru)", yakusoku.breakdown[1].role)
        assertEquals("past", yakusoku.breakdown[2].role)
    }

    @Test
    fun srsGradingAndAnkiTsvExport() {
        val now = 1_700_000_000_000L
        val card = com.prism.music.data.db.VocabBookmarkEntity(
            id = "食べる|たべる",
            lemma = "食べる",
            surface = "食べた",
            reading = "たべる",
            meaning = "to eat",
            partOfSpeech = "Ichidan verb",
            jlpt = "N5",
            pitchAccent = "[2] 中高",
            contextLine = "ご飯を食べた",
            songId = "s1",
            songTitle = "Yoru ni Kakeru",
            songArtist = "YOASOBI",
        )
        val good1 = com.prism.music.data.db.VocabBookmarkEntity.graded(card, grade = 1, nowMs = now)
        assertEquals(com.prism.music.data.db.VocabBookmarkEntity.MASTERY_REVIEWING, good1.mastery)
        assertEquals(1, good1.reviewCount)
        assertTrue(good1.nextReviewAt > now)

        val mastered = com.prism.music.data.db.VocabBookmarkEntity.graded(good1, grade = 2, nowMs = now)
        assertTrue(mastered.isMastered)

        val again = com.prism.music.data.db.VocabBookmarkEntity.graded(mastered, grade = 0, nowMs = now)
        assertEquals(com.prism.music.data.db.VocabBookmarkEntity.MASTERY_LEARNING, again.mastery)
        assertEquals(0, again.reviewCount)

        val tsv = com.prism.music.data.db.VocabBookmarkEntity.toAnkiTsv(listOf(card))
        assertEquals("食べる\tたべる\tto eat\t[2] 中高\tIchidan verb\tJLPT N5\tご飯を食べた\tYoru ni Kakeru - YOASOBI\n", tsv)
    }

    @Test
    fun ankiExporterBuildsValidApkgAndTsv() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val cards = listOf(
            com.prism.music.data.lyrics.vocab.AnkiCardData(
                word = "夜空",
                reading = "よぞら",
                meaning = "night sky",
                pitchAccent = "[1] 頭高",
                partOfSpeech = "Noun",
                jlpt = "JLPT N3",
                contextLine = "夜空を見上げて",
                songTitle = "夜に駆ける",
                artist = "YOASOBI",
                album = "THE BOOK",
                tags = listOf("prismatica", "song::夜に駆ける", "artist::YOASOBI", "album::THE_BOOK", "source::lyrics"),
            ),
            com.prism.music.data.lyrics.vocab.AnkiCardData(
                word = "夢",
                reading = "ゆめ",
                meaning = "dream",
                pitchAccent = "[2] 尾高",
                partOfSpeech = "Noun",
                jlpt = "JLPT N3",
                contextLine = "Title: 夢の中で",
                songTitle = "夢の中で",
                artist = "米津玄師",
                album = "STRAY SHEEP",
                tags = listOf("prismatica", "source::title"),
            ),
        )

        // 1. Universal TSV with Anki 2.1.54+ auto-import directives
        val tsv = com.prism.music.data.lyrics.vocab.AnkiExporter.formatTsv("Prismatica::夜に駆ける", cards)
        assertTrue(tsv.startsWith("#separator:tab\n#html:false\n#deck:Prismatica::夜に駆ける\n#tags column:11\n"))
        assertTrue(tsv.contains("夜空\tよぞら\tnight sky\t[1] 頭高\tNoun\tJLPT N3\t夜空を見上げて\t夜に駆ける\tYOASOBI\tTHE BOOK\tprismatica song::夜に駆ける artist::YOASOBI album::THE_BOOK source::lyrics"))

        // 2. Universal .apkg package (zip containing collection.anki2 SQLite + media JSON)
        val apkg = kotlinx.coroutines.runBlocking {
            com.prism.music.data.lyrics.vocab.AnkiExporter.exportApkgFile(ctx, "Prismatica::夜に駆ける", cards).getOrThrow()
        }
        assertTrue(apkg.isFile && apkg.length() > 0)
        java.util.zip.ZipFile(apkg).use { zip ->
            val mediaEntry = zip.getEntry("media")
            assertNotNull("Expected media entry in .apkg", mediaEntry)
            assertEquals("{}", zip.getInputStream(mediaEntry).bufferedReader().readText())

            val colEntry = zip.getEntry("collection.anki2")
            assertNotNull("Expected collection.anki2 entry in .apkg", colEntry)
            val tmpDb = java.io.File(ctx.cacheDir, "verify_anki2.db")
            try {
                zip.getInputStream(colEntry).use { input -> tmpDb.outputStream().use { input.copyTo(it) } }
                android.database.sqlite.SQLiteDatabase.openDatabase(tmpDb.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT ver, models, decks FROM col", null).use { c ->
                        assertTrue(c.moveToFirst())
                        assertEquals(11, c.getInt(0))
                        assertTrue(c.getString(1).contains("Prismatica Japanese"))
                        assertTrue(c.getString(2).contains("Prismatica::夜に駆ける"))
                    }
                    db.rawQuery("SELECT COUNT(*) FROM notes", null).use { c ->
                        assertTrue(c.moveToFirst())
                        assertEquals(2, c.getInt(0))
                    }
                    db.rawQuery("SELECT COUNT(*) FROM cards", null).use { c ->
                        assertTrue(c.moveToFirst())
                        assertEquals(2, c.getInt(0))
                    }
                }
            } finally {
                tmpDb.delete()
            }
        }
    }

    @Test
    fun vocabUnderlineAnchorsToBaselineAndAvoidsNextRowFurigana() {
        val fontPx = 48f
        val baseline = 150f
        // Expanded by furigana room (+48px below the row) so lineBottom sits far below the characters.
        val lineBottom = baseline + 64f
        val stroke = 4f
        val minGap = 4f
        val topOffset = 20f
        val y = com.prism.music.ui.player.vocabUnderlineY(baseline, lineBottom, fontPx, stroke, minGap, topOffset)
        val expectedGap = fontPx * 0.14f
        assertEquals(baseline + expectedGap + topOffset, y, 0.01f)

        // Next wrapped row starts lineHeight (~112px) below this row's top; its furigana sits above its baseline (1.12 * fontPx,
        // reading height ~0.45 * fontPx * 0.85). The underline must stay well above that furigana.
        val rowHeight = 112f + 48f
        val nextRowBaseline = baseline + rowHeight
        val nextFuriganaTop = (48f + nextRowBaseline - fontPx * 1.12f - (fontPx * 0.45f * 0.85f) / 2f)
        assertTrue("underline ($y) should not clip next row's furigana ($nextFuriganaTop)", y < nextFuriganaTop)
    }

    @Test
    fun vocabUnderlineSeparatesAdjacentWordsVisibly() {
        val fontPx = 48f
        val stroke = 4f
        val minInset = 6f
        val first = com.prism.music.ui.player.vocabUnderlineHorizontalBounds(0f, 48f, fontPx, stroke, minInset)
        val second = com.prism.music.ui.player.vocabUnderlineHorizontalBounds(48f, 96f, fontPx, stroke, minInset)
        assertNotNull(first)
        assertNotNull(second)
        val visualLeftEnd = first!!.second + stroke / 2f
        val visualRightStart = second!!.first - stroke / 2f
        val visibleGap = visualRightStart - visualLeftEnd
        assertTrue("adjacent word underlines should be visibly separated (gap=$visibleGap)", visibleGap >= 2f * minInset)

        val narrow = com.prism.music.ui.player.vocabUnderlineHorizontalBounds(0f, 16f, fontPx, stroke, minInset)
        assertNotNull("narrow single-character word keeps a valid underline", narrow)
        assertTrue(narrow!!.first < narrow.second)
    }

    @Test
    fun comprehensiveMeaningAndPosFormatting() {
        val entry = com.prism.music.data.lyrics.vocab.WordEntry(
            headword = "見上げる",
            reading = "みあげる",
            romaji = "miageru",
            otherForms = listOf("見上げる", "見上げます", "見上げ"),
            senses = listOf(
                com.prism.music.data.lyrics.vocab.WordSense(
                    glosses = listOf("to look up at", "to look up to", "to respect"),
                    partsOfSpeech = listOf("Godan verb", "Ichidan verb"),
                ),
                com.prism.music.data.lyrics.vocab.WordSense(
                    glosses = listOf("to admire"),
                    partsOfSpeech = listOf("Verb"),
                    examples = listOf(com.prism.music.data.lyrics.vocab.WordExample("空を見上げる", "look up at the sky")),
                ),
            ),
        )
        val meaning = com.prism.music.data.lyrics.vocab.AnkiExporter.formatComprehensiveMeaning(entry)
        assertTrue(meaning.contains("1. to look up at; to look up to; to respect"))
        assertTrue(meaning.contains("2. to admire (Verb)"))
        assertTrue(meaning.contains("Ex: 空を見上げる — look up at the sky"))
        assertTrue(meaning.contains("Also: 見上げます、見上げ"))
        assertEquals("Godan verb, Ichidan verb, Verb", com.prism.music.data.lyrics.vocab.AnkiExporter.formatPartsOfSpeech(entry, "fallback"))
    }

    @Test
    fun ankiDroidExportUpdatesTemplateAndAssignsDeck() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        org.robolectric.Shadows.shadowOf(android.app.Application::class.java.cast(ctx)).grantPermissions(com.prism.music.data.lyrics.vocab.AnkiExporter.ANKIDROID_PERMISSION)

        val templateUpdates = mutableListOf<Pair<android.net.Uri, Map<String, Any?>>>()
        val bulkUris = mutableListOf<android.net.Uri>()
        val cardUpdates = mutableListOf<Pair<android.net.Uri, Map<String, Any?>>>()
        var failBulk = false

        val provider = object : android.content.ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun query(
                uri: android.net.Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?,
            ): android.database.Cursor {
                val cols = projection?.map { it }?.toTypedArray() ?: arrayOf("_id", "name")
                val rows = when {
                    uri.path == "/decks" -> listOf(arrayOf<Any>(100L, "Prismatica::夜に駆ける"))
                    uri.path == "/models" -> listOf(arrayOf<Any>(200L, "Prismatica Japanese"))
                    uri.path?.endsWith("/cards") == true -> listOf(arrayOf<Any>("0"))
                    else -> emptyList()
                }
                val matrix = android.database.MatrixCursor(cols)
                rows.forEach { matrix.addRow(it) }
                return matrix
            }
            override fun getType(uri: android.net.Uri): String? = null
            override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? {
                return when {
                    uri.path == "/decks" -> android.net.Uri.withAppendedPath(uri, "100")
                    uri.path == "/models" -> android.net.Uri.withAppendedPath(uri, "200")
                    uri.path == "/notes" -> android.net.Uri.withAppendedPath(uri, "300")
                    else -> null
                }
            }
            override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(
                uri: android.net.Uri,
                values: android.content.ContentValues?,
                selection: String?,
                selectionArgs: Array<out String>?,
            ): Int {
                val map = values?.keySet()?.associateWith { values.get(it) }.orEmpty()
                if (uri.path?.contains("/templates/") == true) templateUpdates += uri to map
                else if (uri.path?.contains("/cards/") == true) cardUpdates += uri to map
                return 1
            }
            override fun bulkInsert(uri: android.net.Uri, values: Array<android.content.ContentValues>): Int {
                bulkUris += uri
                return if (failBulk) 0 else values.size
            }
        }
        val providerInfo = android.content.pm.ProviderInfo().apply {
            packageName = "com.ichi2.anki"
            name = "CardContentProvider"
            authority = "com.ichi2.anki.flashcards"
            exported = true
            applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = "com.ichi2.anki" }
        }
        org.robolectric.Shadows.shadowOf(ctx.packageManager).addOrUpdateProvider(providerInfo)
        provider.attachInfo(ctx, providerInfo)
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("com.ichi2.anki.flashcards", provider)

        val card = com.prism.music.data.lyrics.vocab.AnkiCardData(
            word = "君", reading = "きみ", meaning = "you", pitchAccent = "[1] 頭高", partOfSpeech = "Noun", jlpt = "JLPT N5",
            contextLine = "君の名は", songTitle = "夜に駆ける", artist = "YOASOBI", album = "",
            tags = listOf("prismatica"),
        )

        // 1. Provider Spec v2 path: bulkInsert on notes?deckId=<deckId>.
        val installed = ctx.packageManager.resolveContentProvider("com.ichi2.anki.flashcards", 0)
        assertNotNull("AnkiDroid provider resolved", installed)
        val res1 = kotlinx.coroutines.runBlocking {
            com.prism.music.data.lyrics.vocab.AnkiExporter.exportToAnkiDroid(ctx, "Prismatica::夜に駆ける", listOf(card))
        }
        assertTrue("export result: $res1", res1.isSuccess)
        assertEquals(1, res1.getOrThrow())
        assertEquals(1, bulkUris.size)
        assertEquals("100", bulkUris.first().getQueryParameter("deckId"))
        assertTrue("existing model template is repaired", templateUpdates.any { it.first.path?.contains("200/templates/0") == true })
        val tmplMap = templateUpdates.first { it.first.path?.contains("200/templates/0") == true }.second
        assertEquals("Recognition", tmplMap["card_template_name"])
        assertTrue((tmplMap["answer_format"] as String).contains("{{Meaning}}"))
        assertFalse((tmplMap["answer_format"] as String).contains("\\n\\n"))
        assertFalse((tmplMap["question_format"] as String).contains("\\n"))

        // 2. Provider Spec v1 fallback: insert per note, update notes/{id}/cards/{ord} with deck_id.
        failBulk = true
        val res2 = kotlinx.coroutines.runBlocking {
            com.prism.music.data.lyrics.vocab.AnkiExporter.exportToAnkiDroid(ctx, "Prismatica::夜に駆ける", listOf(card))
        }
        assertTrue(res2.isSuccess)
        assertEquals(1, res2.getOrThrow())
        assertTrue("fallback updates cards/0 with target deck_id", cardUpdates.any { it.first.path?.endsWith("/cards/0") == true && it.second["deck_id"] == 100L })
    }
}
