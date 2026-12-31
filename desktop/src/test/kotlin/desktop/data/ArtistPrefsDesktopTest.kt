package desktop.data

import android.content.FilePrefsContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The phone's FavoriteArtist wire form, for checking the file the desktop writes. */
@Serializable
private data class PrefsFavorite(val id: String, val name: String, val thumbnail: String? = null, val at: Long = 0)

/** The desktop ArtistPrefs: the phone's `artist_prefs` file, keys, value formats and rules. */
class ArtistPrefsDesktopTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val listSerializer = ListSerializer(PrefsFavorite.serializer())

    private fun newDir(): File = Files.createTempDirectory("artist-prefs-").toFile()
    private fun prefsOf(dir: File): android.content.SharedPreferences =
        FilePrefsContext(File(dir, "prefs")).getSharedPreferences(ArtistPrefs.PREFS_NAME, 0)

    private fun writeFavorites(dir: File, list: List<FavoriteArtist>) {
        val wire = list.map { PrefsFavorite(it.id, it.name, it.thumbnail, it.at) }
        prefsOf(dir).edit().putString(ArtistPrefs.KEY_FAVORITES, json.encodeToString(listSerializer, wire)).apply()
    }

    @Test fun favoritesStarAndUnstarPersistInThePhonesFormat() {
        val dir = newDir()
        val prefs = ArtistPrefs(dir)
        val a = FavoriteArtist("UC_one", "Lumen Bay", "https://example.invalid/a.jpg")
        assertFalse(prefs.isFavorite(a.id))
        prefs.setFavorite(a, true)
        assertTrue(prefs.isFavorite(a.id))
        assertEquals(1, prefs.favorites.value.size)
        assertEquals("Lumen Bay", prefs.favorites.value.single().name)
        assertTrue("setFavorite records when it was starred", prefs.favorites.value.single().at > 0)

        // Kept in <data>/prefs/artist_prefs.json as the phone's "favorites" JSON list.
        val raw = File(dir, "prefs/artist_prefs.json").readText()
        assertTrue(raw.contains("\"favorites\""))
        val stored = json.decodeFromString(listSerializer, prefsOf(dir).getString(ArtistPrefs.KEY_FAVORITES, null)!!)
        assertEquals(listOf("UC_one" to "Lumen Bay"), stored.map { it.id to it.name })

        // A fresh store reads it back.
        val again = ArtistPrefs(dir)
        assertTrue(again.isFavorite("UC_one"))
        assertEquals(a.id, again.favorites.value.single().id)

        // Turning it off removes it; the file follows.
        again.setFavorite(a, false)
        assertFalse(again.isFavorite("UC_one"))
        assertTrue(ArtistPrefs(dir).favorites.value.isEmpty())
    }

    @Test fun starIsLastFirstAndUnstarTakesMany() {
        val dir = newDir()
        val prefs = ArtistPrefs(dir)
        val a = FavoriteArtist("a", "A")
        val b = FavoriteArtist("b", "B")
        val c = FavoriteArtist("c", "C")
        prefs.setFavorite(a, true)
        prefs.star(listOf(b, c, b))
        // The last starred comes first, each id once, older stars after them.
        assertEquals(listOf("b", "c", "a"), prefs.favorites.value.map { it.id })
        prefs.unstar(setOf("a", "c"))
        assertEquals(listOf("b"), prefs.favorites.value.map { it.id })
        prefs.unstar(emptySet())
        assertEquals(listOf("b"), prefs.favorites.value.map { it.id })
        prefs.star(emptyList())
        assertEquals(listOf("b"), prefs.favorites.value.map { it.id })
    }

    @Test fun signaturesAndColorsPersistAndClear() {
        val dir = newDir()
        val prefs = ArtistPrefs(dir)
        assertNull(prefs.signature("UC_one"))
        prefs.setSignature("UC_one", "wave")
        prefs.setColor("UC_one", 0xFF336699.toInt())
        assertEquals("wave", prefs.signature("UC_one"))
        assertEquals(0xFF336699.toInt(), prefs.colors.value["UC_one"])

        val again = ArtistPrefs(dir)
        assertEquals("wave", again.signature("UC_one"))
        assertEquals(0xFF336699.toInt(), again.colors.value["UC_one"])

        again.setSignature("UC_one", null)
        again.setColor("UC_one", null)
        assertNull(again.signature("UC_one"))
        assertNull(again.colors.value["UC_one"])
        val third = ArtistPrefs(dir)
        assertNull(third.signature("UC_one"))
        assertNull(third.colors.value["UC_one"])
        // Removing one artist leaves the other's choices alone.
        third.setSignature("x", "ring")
        third.setColor("y", 123)
        third.setSignature("x", null)
        assertEquals(123, third.colors.value["y"])
    }

    @Test fun corruptAndUnknownValuesAreReadSafely() {
        val dir = newDir()
        val prefs = prefsOf(dir)
        prefs.edit()
            .putString(ArtistPrefs.KEY_FAVORITES, "{not a list")
            .putString(ArtistPrefs.SIG + "a", "dawn")
            .putString(ArtistPrefs.COL + "b", "not a number")
            .putString(ArtistPrefs.COL + "c", "16711680")
            .apply()
        val store = ArtistPrefs(dir)
        assertTrue(store.favorites.value.isEmpty())
        assertEquals("dawn", store.signature("a"))
        assertNull(store.colors.value["b"])
        assertEquals(0x00FF0000, store.colors.value["c"])
    }

    @Test fun phoneStyleFavoritesJsonWithUnknownFieldsReads() {
        val dir = newDir()
        val raw = """[{"id":"UC_1","name":"Mira","thumbnail":"https://example.invalid/m.jpg","at":12345,"extra":true}]"""
        prefsOf(dir).edit().putString(ArtistPrefs.KEY_FAVORITES, raw).apply()
        val store = ArtistPrefs(dir)
        val one = store.favorites.value.single()
        assertEquals("UC_1", one.id)
        assertEquals("Mira", one.name)
        assertEquals(12345L, one.at)
    }

    @Test fun reloadReadsChoicesWrittenByAnotherStore() {
        val dir = newDir()
        val store = ArtistPrefs(dir)
        val other = ArtistPrefs(FilePrefsContext.shared(File(dir, "prefs")))
        other.setFavorite(FavoriteArtist("x", "X"), true)
        other.setSignature("x", "glass")
        other.setColor("x", 42)
        assertFalse(store.isFavorite("x"))
        store.reload()
        assertTrue(store.isFavorite("x"))
        assertEquals("glass", store.signature("x"))
        assertEquals(42, store.colors.value["x"])
    }

    @Test fun broughtInBatchNeedsTenCloseTogether() {
        val base = 1_000_000L
        val manual = FavoriteArtist("m", "M", at = base - 100_000)
        val ten = (0 until 10).map { FavoriteArtist("b$it", "B$it", at = base + it * 100L) }
        assertEquals(ten.map { it.id }, ArtistPrefs.broughtInBatch(listOf(manual) + ten).map { it.id })
        // Nine is under the threshold; a big gap splits runs.
        assertTrue(ArtistPrefs.broughtInBatch(ten.take(9)).isEmpty())
        val split = ten.take(5) + ten.drop(5).map { it.copy(at = it.at + 10_000) }
        assertTrue(ArtistPrefs.broughtInBatch(split).isEmpty())
        // Stars without a time (old data, or hand-added) aren't a brought batch.
        assertTrue(ArtistPrefs.broughtInBatch(ten.map { it.copy(at = 0) }).isEmpty())
    }

    @Test fun repairBroughtStarsWaitsThenRemovesOnlyUnfollowedBatch() {
        val dir = newDir()
        val base = 1_000_000L
        val manual = FavoriteArtist("m", "Manual", at = base - 100_000)
        val batch = (0 until 10).map { FavoriteArtist("b$it", "B$it", at = base + it * 100L) }
        writeFavorites(dir, listOf(manual) + batch)
        val store = ArtistPrefs(dir)
        assertEquals(11, store.favorites.value.size)
        assertFalse(store.starsRepaired)

        // Signed in but subscriptions couldn't be asked: wait, change nothing.
        assertFalse(store.repairBroughtStars(followed = null, signedIn = true))
        assertFalse(store.starsRepaired)
        assertEquals(11, store.favorites.value.size)

        // Followed b0: b0 and the hand-added star stay, the rest of the batch goes.
        assertTrue(store.repairBroughtStars(followed = setOf("b0"), signedIn = true))
        assertTrue(store.starsRepaired)
        assertEquals(setOf("m", "b0"), store.favorites.value.map { it.id }.toSet())
        assertTrue(ArtistPrefs(dir).starsRepaired)
        // Once done, it doesn't run again.
        assertTrue(store.repairBroughtStars(followed = emptySet(), signedIn = true))
        assertEquals(setOf("m", "b0"), store.favorites.value.map { it.id }.toSet())
    }

    @Test fun repairSignedOutDropsTheWholeBatch() {
        val dir = newDir()
        val base = 2_000_000L
        val batch = (0 until 10).map { FavoriteArtist("b$it", "B$it", at = base + it * 50L) }
        writeFavorites(dir, batch)
        val store = ArtistPrefs(dir)
        assertTrue(store.repairBroughtStars(followed = null, signedIn = false))
        assertTrue(store.favorites.value.isEmpty())
        assertTrue(store.starsRepaired)
    }
}
