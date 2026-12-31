package desktop.data

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Library's search and sort rules, ported from the phone's LibraryFind.kt (#357, #363, #703, #736, #835). */
class LibraryFindTest {
    @Test fun everyWordInAnyOrderWithoutAccentsOrCase() {
        assertTrue(libraryMatches("beyonce", "Beyoncé"))
        assertTrue(libraryMatches("ac dc", "AC/DC"))
        assertTrue(libraryMatches("dc ac", "AC/DC"))
        assertTrue(libraryMatches("  BEYONCE  ", "Beyoncé"))
        assertFalse(libraryMatches("beyonce", "Adele"))
        assertTrue(libraryMatches("!!!", "!!!"))
        assertFalse(libraryMatches("!!", "???"))
        assertEquals(listOf("beyonce"), libraryWords("  Beyoncé!! "))
        assertEquals(emptyList<String>(), libraryWords("!!!"))
    }

    @Test fun namesThatWriteLettersAsDigitsAreFoundByTheirWord() {
        assertTrue(libraryMatches("songformydeath", "SON6FORMYD3ATH"))
        assertTrue(libraryMatches("son6formyd3ath", "SON6FORMYD3ATH"))
        assertFalse(libraryMatches("songformylife", "SON6FORMYD3ATH"))
    }

    @Test fun haystackCarriesSpellingsAndSpacesWithout() {
        val spellings = mapOf("鳥の歌" to "tori no uta")
        val hay = libraryHaystack(listOf("鳥の歌", "Artist"), spellings)
        assertTrue(hay.contains("tori no uta"))
        assertTrue(hay.contains("torinouta"))
        assertTrue(libraryMatches("tori no uta", spellings, arrayOf("鳥の歌")))
        assertTrue(libraryMatches("torinouta", spellings, arrayOf("鳥の歌")))
        assertFalse(libraryMatches("tori no uta", spellings, arrayOf("別の歌")))
    }

    @Test fun songHaystackCacheKeepsUnchangedSongsAndUpdatesChangedOnes() {
        val cache = SongHaystackCache()
        val a = Song("s1", "Glass Hours", listOf(ArtistRef("Lumen Bay")), durationSec = 200)
        val b = Song("s2", "Late Drive", listOf(ArtistRef("Rue Laurel")), durationSec = 180)
        val first = cache.update(listOf(a, b), emptyMap())
        assertTrue(first.getValue("s1").contains("glass hours"))
        assertTrue(first.getValue("s2").contains("late drive"))
        assertEquals("same song, same haystack", first.getValue("s1"), cache.update(listOf(a, b), emptyMap()).getValue("s1"))
        val edited = a.copy(title = "Glass Hours (Live)")
        val second = cache.update(listOf(edited, b), emptyMap())
        assertTrue(second.getValue("s1").contains("glass hours live"))
        assertEquals(first.getValue("s2"), second.getValue("s2"))
    }

    @Test fun albumNamesLeaveOutTheKind() {
        assertEquals(listOf("Some Artist", "2024"), albumNames("Album • Some Artist • 2024", "Single"))
        assertEquals(listOf("Some Artist"), albumNames("Single • Some Artist", "Single"))
        assertEquals(listOf("Some Artist"), albumNames("EP • Some Artist", "Single"))
        assertEquals(listOf("Some Artist"), albumNames("Single • Some Artist", "Single"))
    }

    @Test fun scrollMarksGiveALetterOrTheRowsPlace() {
        assertEquals("B", scrollLetter("beyoncé"))
        assertEquals("A", scrollLetter("  ada"))
        assertEquals(null, scrollLetter("   "))
        val marks = scrollMarks(listOf("album one", null), key = { it ?: "none" }, name = { it?.let { n -> n.substringBefore(' ') } })
        assertEquals("A", marks["album one"])
        assertEquals("2", marks["none"])
    }

    @Test fun artistSortKeySkipsSymbolsAndThe() {
        assertEquals("Band", artistSortKey("The Band"))
        assertEquals("The", artistSortKey("The"))
        assertEquals("NSYNC", artistSortKey("*NSYNC"))
        assertEquals("Mavuthela", artistSortKey(" Mavuthela"))
        assertEquals("!!!", artistSortKey("!!!"))
    }

    @Test fun artistsSortFavoritesFirstThenLocaleName() {
        val sorted = sortArtistsByName(listOf("The Band", "Adele", "*NSYNC"), { it == "Adele" }, { it }, Locale.US)
        assertEquals(listOf("Adele", "The Band", "*NSYNC"), sorted)
    }

    @Test fun nameSortKeyAndAZSkipLeadingSymbols() {
        assertEquals("Song", nameSortKey("  ★ Song"))
        assertEquals("!!!", nameSortKey("!!!"))
        val sorted = sortByNameAZ(listOf("★ Zebra", "Apple", "  banana"), { it }, Locale.US)
        assertEquals(listOf("Apple", "  banana", "★ Zebra"), sorted)
    }
}
