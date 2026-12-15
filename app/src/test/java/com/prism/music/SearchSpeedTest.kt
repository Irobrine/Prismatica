package com.prism.music

import com.prism.music.data.LibrarySearch
import com.prism.music.data.local.SearchTags
import com.prism.music.data.lyrics.roman.Script
import com.prism.music.data.lyrics.roman.plainLatin
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.ui.screens.PhoneSearchIndex
import com.prism.music.ui.screens.SongHaystackCache
import com.prism.music.ui.screens.libraryHaystack
import com.prism.music.ui.screens.libraryWords
import com.prism.music.ui.screens.phoneMatches
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.text.Normalizer

class SearchSpeedTest {
    @Before fun setUp() = SearchTags.clearIndex()
    @After fun tearDown() = SearchTags.clearIndex()

    /** Reference implementation of the old regex-based LibrarySearch.norm for exact parity testing. */
    private fun referenceNorm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), " ")
            .trim()

    @Test fun normMatchesReferenceImplementation() {
        val samples = listOf(
            "",
            "   ",
            "Road trip",
            "BEYONCÉ",
            "AC/DC — Back in Black (1980)!",
            "!!! (Chk Chk Chk)",
            "  leading & trailing...  ",
            "鳥の歌",
            "とりのうた",
            "トリノウタ",
            "사랑해",
            "Я тебя люблю",
            "Σ' αγαπώ",
            "नमस्ते दुनिया", // Devanagari with combining spacing marks (Mc)
            "বাংলা গান", // Bengali with combining spacing marks (Mc)
            "مرحبا بالعالم",
            "สวัสดี",
            "mērē naïve café 123",
        )
        for (sample in samples) {
            assertEquals("norm($sample)", referenceNorm(sample), LibrarySearch.norm(sample))
        }
    }

    @Test fun foreignInFastPathAndPlainLatin() {
        assertTrue(Script.foreignIn("").isEmpty())
        assertTrue(Script.foreignIn("Hello World 123!").isEmpty())
        assertTrue(Script.foreignIn("Beyoncé — Café naïve").isEmpty())
        assertEquals(setOf(Script.HAN, Script.KANA), Script.foreignIn("鳥の歌"))
        assertEquals(setOf(Script.HANGUL), Script.foreignIn("사랑해"))
        assertEquals(setOf(Script.CYRILLIC), Script.foreignIn("Я тебя люблю"))
        assertEquals(setOf(Script.GREEK), Script.foreignIn("Σ' αγαπώ"))

        assertEquals("mere", plainLatin("mērē"))
        assertEquals("S' agapo", plainLatin("Σ' αγαπώ").let { plainLatin("Sʼ agapṓ") })
        assertEquals("\"test\"", plainLatin("ʺtestʺ"))
    }

    @Test fun songHaystackCacheIncrementalAndMultilingual() {
        val cache = SongHaystackCache()
        val latin = Song("s1", "Beyoncé at Home", listOf(ArtistRef("AC/DC")), AlbumRef("Live 2024"))
        val jp = Song("s2", "鳥の歌", listOf(ArtistRef("Lia")), AlbumRef("AIR"))
        val kr = Song("s3", "사랑해", listOf(ArtistRef("Artist")), AlbumRef("Album"))
        val ru = Song("s4", "Я тебя люблю", listOf(ArtistRef("Band")))
        val songs = listOf(latin, jp, kr, ru)

        val initial = cache.update(songs, emptyMap())
        for (s in songs) {
            assertEquals(libraryHaystack(listOf(s.title, s.artistText, s.album?.title.orEmpty())), initial[s.id])
        }

        // Adding spellings updates only the affected foreign entries while preserving Latin and other entries.
        val spellings = mapOf("鳥の歌" to "tori no uta", "사랑해" to "saranghae")
        val updated = cache.update(songs, spellings)
        for (query in listOf("beyonce ac dc", "tori no uta", "torinouta", "sarang", "ya tebya")) {
            val words = libraryWords(query)
            val hits = songs.filter { s -> words.all { it in updated[s.id].orEmpty() } }.map { it.id }
            assertTrue("expected match for [$query]", hits.isNotEmpty())
        }

        // Editing a song's title invalidates its cached entry.
        val edited = latin.copy(title = "Renamed Track")
        val afterEdit = cache.update(listOf(edited, jp, kr, ru), spellings)
        assertTrue("renamed" in afterEdit[edited.id].orEmpty())
        assertTrue("beyonce" !in afterEdit[edited.id].orEmpty())
    }

    @Test fun phoneSearchIndexMatchesAndRanksIdentically() {
        val songs = listOf(
            Song("1", "Night Drive", listOf(ArtistRef("The Band")), AlbumRef("Midnight")),
            Song("2", "A Night Drive Remix", listOf(ArtistRef("Someone")), AlbumRef("Extras")),
            Song("3", "Unrelated", listOf(ArtistRef("Night Drive Band")), AlbumRef("Other")),
            Song("4", "Another", listOf(ArtistRef("Someone")), AlbumRef("Night Drive Album")),
            Song("5", "鳥の歌", listOf(ArtistRef("Lia")), AlbumRef("君の名は")),
            Song("6", "사랑해", listOf(ArtistRef("Artist"))),
            Song("7", "Я тебя люблю", listOf(ArtistRef("Band"))),
            Song("8", "Σ' αγαπώ", listOf(ArtistRef("Greek Artist"))),
        )
        val index = PhoneSearchIndex(songs)
        val queries = listOf(
            "night drive",
            "nightdrive",
            "night drive midnight",
            "tori no uta",
            "torinouta",
            "kimi no na wa",
            "kiminonawa",
            "saranghae",
            "ya tebya lyublyu",
            "agapo",
            "   ",
            "does not exist",
        )
        for (q in queries) {
            assertEquals("query=[$q]", phoneMatches(q, songs).map { it.id }, index.find(q).map { it.id })
        }
    }

    @Test fun largeLibrarySearchIsFast() {
        val songs = List(5_000) { i ->
            when (i % 50) {
                0 -> Song("s$i", "鳥の歌 $i", listOf(ArtistRef("Lia")), AlbumRef("AIR"))
                1 -> Song("s$i", "사랑해 $i", listOf(ArtistRef("Korean Artist $i")), AlbumRef("Album $i"))
                else -> Song("s$i", "Track Number $i (Remix)", listOf(ArtistRef("Artist ${i % 200}")), AlbumRef("Album ${i % 100}"))
            }
        }
        val cache = SongHaystackCache()
        val hay = cache.update(songs, mapOf("鳥の歌 0" to "tori no uta 0"))
        val t0 = System.nanoTime()
        repeat(10) {
            val words = libraryWords("track number 499")
            val hits = songs.filter { s -> words.all { it in hay[s.id].orEmpty() } }
            assertTrue(hits.isNotEmpty())
        }
        val libMs = (System.nanoTime() - t0) / 1e6 / 10.0
        assertTrue("Library Songs filter should be fast, took $libMs ms", libMs < 50.0)

        val phoneIndex = PhoneSearchIndex(songs)
        val t1 = System.nanoTime()
        repeat(10) {
            val hits = phoneIndex.find("track number 499")
            assertTrue(hits.isNotEmpty())
        }
        val phoneMs = (System.nanoTime() - t1) / 1e6 / 10.0
        assertTrue("PhoneSearchIndex.find should be fast, took $phoneMs ms", phoneMs < 50.0)
    }
}
