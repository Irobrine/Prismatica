package desktop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Reading starred artists from the synced `prefs/artist_prefs.json`, safely. */
class ArtistFavoritesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun readsTheDesktopPrefsFileWithThePhonesJsonListAsText() {
        val f = File(tmp.root, "prefs/artist_prefs.json").apply {
            parentFile.mkdirs()
            writeText("""{"favorites":"[{\"id\":\"UC1\",\"name\":\"Artist One\",\"at\":5},{\"id\":\"UC2\",\"name\":\"Artist Two\"}]"}""")
        }
        val fav = ArtistFavorites(f)
        assertEquals(listOf("UC1", "UC2"), fav.favorites().map { it.id })
        assertEquals("Artist One", fav.favorites()[0].name)
        assertEquals(5L, fav.favorites()[0].at)
        assertEquals(setOf("UC1", "UC2"), fav.ids())
        assertTrue(fav.isFavorite("UC1"))
        assertFalse(fav.isFavorite("UC9"))
    }

    @Test fun readsAnArrayValueOrABareArrayAndSkipsBadEntries() {
        val f = File(tmp.root, "a.json").apply { writeText("""{"favorites":[{"id":"UC3","name":"Three"},{"name":"No id"},"bad",{"id":""}]}""") }
        assertEquals(listOf("UC3"), ArtistFavorites.read(f).map { it.id })
        val bare = File(tmp.root, "b.json").apply { writeText("""[{"id":"UC4"},{"id":"UC4","name":"Again"}]""") }
        assertEquals(listOf("UC4"), ArtistFavorites.read(bare).map { it.id })
        assertEquals(setOf("UC4"), ArtistFavorites.ids(bare))
    }

    @Test fun aMissingOrBrokenFileHasNoFavoritesAndUpdatesWhenRewritten() {
        val f = File(tmp.root, "missing.json")
        val fav = ArtistFavorites(f)
        assertTrue(fav.favorites().isEmpty())
        f.writeText("not json")
        assertTrue(fav.favorites().isEmpty())
        f.writeText("""{"favorites":"[{\"id\":\"UC5\"}]"}""")
        assertEquals(setOf("UC5"), fav.ids())
        f.writeText("""{"favorites":"[]"}""")
        assertTrue(fav.ids().isEmpty())
    }

    @Test fun defaultUsesTheSyncedPrefsFolder() {
        val dir = tmp.newFolder("data")
        File(dir, "prefs").mkdirs()
        File(dir, "prefs/artist_prefs.json").writeText("""{"favorites":"[{\"id\":\"UC6\"}]"}""")
        assertEquals(setOf("UC6"), ArtistFavorites.default(dir).ids())
    }
}
