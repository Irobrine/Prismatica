package com.prism.music

import com.prism.music.data.foryou.CustomGenreLogic
import com.prism.music.data.foryou.CustomGenrePlaylist
import com.prism.music.data.foryou.CustomGenrePlaylists
import com.prism.music.data.foryou.ForYou
import com.prism.music.data.foryou.MadeForYou
import com.prism.music.data.meta.GenreCatalogLogic
import com.prism.music.data.meta.Genres
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CustomGenrePlaylistsTest {

    @Test
    fun musicBrainzParsingFormatsAndDeduplicatesWithCoreGenres() {
        val sample = """
            shoegaze
            drum and bass
            lo-fi hip hop
            r&b
            uk garage
            k-pop
            jazz
            hip-hop
            synthwave
            bossa nova
        """.trimIndent()
        val parsed = GenreCatalogLogic.parseMusicBrainzText(sample)

        // All Prism core categories are preserved at the front.
        assertTrue(parsed.take(Genres.all.size).containsAll(Genres.all))
        // MusicBrainz genres are formatted cleanly.
        assertTrue("Shoegaze" in parsed)
        assertTrue("Drum and Bass" in parsed)
        assertTrue("Lo-Fi Hip Hop" in parsed)
        assertTrue("R&B" in parsed)
        assertTrue("UK Garage" in parsed)
        assertTrue("K-Pop" in parsed)
        assertTrue("Synthwave" in parsed)
        assertTrue("Bossa Nova" in parsed)
        // Duplicates with Prism's core genres ("Jazz", "Hip-hop") are deduplicated.
        assertEquals(1, parsed.count { GenreCatalogLogic.normKey(it) == "jazz" })
        assertEquals(1, parsed.count { GenreCatalogLogic.normKey(it) == "hip hop" })
    }

    @Test
    fun catalogFilterRanksExactThenPrefixThenWordThenSubstring() {
        val catalog = listOf("Electropop", "Pop", "Pop Rock", "Dream Pop", "Synth-Pop", "K-Pop")
        val results = GenreCatalogLogic.filter(catalog, "pop")
        assertEquals("Pop", results[0])
        assertEquals("Pop Rock", results[1])
        assertTrue(results.indexOf("Dream Pop") < results.indexOf("Electropop"))
    }

    @Test
    fun defaultTitleAndClassificationWorkForCoreAndSubgenres() {
        assertEquals("Jazz mix", CustomGenreLogic.defaultTitle(listOf("Jazz")))
        assertEquals("Shoegaze & Dream Pop", CustomGenreLogic.defaultTitle(listOf("Shoegaze", "Dream Pop")))
        assertEquals("Jazz, Blues +2", CustomGenreLogic.defaultTitle(listOf("Jazz", "Blues", "Funk", "Soul")))

        val sel = CustomGenreLogic.classify(listOf("Jazz", "Shoegaze", "Metalcore"))
        assertEquals(setOf("Jazz"), sel.directCore)
        assertEquals(listOf("Shoegaze", "Metalcore"), sel.subgenres)
        assertTrue("Indie & alternative" in sel.fallbackCore)
        assertTrue("Metal" in sel.fallbackCore)
    }

    @Test
    fun customGenreMixIdsAreRecognizedAsMadeForYou() {
        val pl = CustomGenrePlaylist(id = "abc123", genres = listOf("Synthwave"))
        assertEquals("cgenre:abc123", pl.mixId)
        assertTrue(MadeForYou.isCustomGenre(pl.mixId))
        assertTrue(ForYou.isMixId(pl.mixId))
        assertTrue(MadeForYou.isMadeForYouPlaylist(pl.mixId))
        assertFalse(MadeForYou.isCustomGenre("daily:1"))
    }

    @Test
    fun storeSupportsAnyNumberOfPlaylistsPersistEditAndDelete() {
        val app = RuntimeEnvironment.getApplication()
        val store = CustomGenrePlaylists(app)

        // Create 15 playlists to verify there is no artificial cap.
        val created = (1..15).map { i ->
            store.save(CustomGenrePlaylist(genres = listOf("Genre $i"), title = "Custom $i", freshShare = 0.5))
        }
        assertEquals(15, store.playlists.value.size)

        // Reload from SharedPreferences into a fresh instance.
        val reloaded = CustomGenrePlaylists(app)
        assertEquals(15, reloaded.playlists.value.size)
        assertEquals("Custom 15", reloaded.byId(created.last().id)?.title)
        assertNotNull(reloaded.byMixId(created.first().mixId))

        // Edit in place.
        val first = created.first()
        reloaded.save(first.copy(genres = listOf("Shoegaze", "Dream Pop"), title = "Hazy Nights", freshShare = 0.85))
        assertEquals(15, reloaded.playlists.value.size)
        assertEquals("Hazy Nights", reloaded.byId(first.id)?.title)
        assertEquals(listOf("Shoegaze", "Dream Pop"), reloaded.byId(first.id)?.genres)

        // Delete.
        reloaded.delete(first.id)
        assertEquals(14, reloaded.playlists.value.size)
        assertNull(reloaded.byId(first.id))
    }
}
