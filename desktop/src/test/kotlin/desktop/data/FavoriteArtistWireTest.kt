package desktop.data

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The desktop FavoriteArtist matches the phone's @Serializable model and artist_prefs JSON wire form. */
class FavoriteArtistWireTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Test fun defaultsAndNamedAtMatchThePhone() {
        val plain = FavoriteArtist("UC_one", "Lumen Bay")
        assertEquals("UC_one", plain.id)
        assertEquals("Lumen Bay", plain.name)
        assertNull(plain.thumbnail)
        assertEquals(0L, plain.at)
        assertEquals(1234L, FavoriteArtist("UC_two", "Mira", "https://example.invalid/m.jpg", at = 1234L).at)
    }

    @Test fun serializesAsThePhonesFavoritesJsonList() {
        val list = listOf(
            FavoriteArtist("UC_one", "Lumen Bay", "https://example.invalid/a.jpg", at = 12345L),
            FavoriteArtist("UC_two", "Mira"),
        )
        val encoded = json.encodeToString(ListSerializer(FavoriteArtist.serializer()), list)
        val decoded = json.decodeFromString(ListSerializer(FavoriteArtist.serializer()), encoded)
        assertEquals(list, decoded)

        // The phone's JSON with unknown fields still reads into FavoriteArtist.
        val phone = """[{"id":"UC_1","name":"Mira","thumbnail":"https://example.invalid/m.jpg","at":12345,"extra":true}]"""
        val one = json.decodeFromString(ListSerializer(FavoriteArtist.serializer()), phone).single()
        assertEquals(FavoriteArtist("UC_1", "Mira", "https://example.invalid/m.jpg", 12345L), one)
    }
}
