package desktop.data

import com.prism.music.data.db.PrismDatabase
import com.prism.music.data.db.SongEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The analysis DAO/entities left the schema exactly the phone's (no migration), and Song.toEntity keeps base fields. */
class AnalysisSchemaTest {
    private val phoneSchema = File("../app/schemas/com.prism.music.data.db.PrismDatabase/${PrismDatabase.VERSION}.json")
    private val desktopSchema = File("schemas/com.prism.music.data.db.PrismDatabase/${PrismDatabase.VERSION}.json")

    @Test
    fun analysisTablesAndSchemaMatchThePhone() {
        val phone = Json.parseToJsonElement(phoneSchema.readText()).jsonObject["database"]!!.jsonObject
        val desktop = Json.parseToJsonElement(desktopSchema.readText()).jsonObject["database"]!!.jsonObject
        assertEquals("the new AnalysisDao must not change the schema", emptyList<String>(), SchemaDiff.of(phone, desktop))
        val tables = (phone["entities"] as kotlinx.serialization.json.JsonArray).map { it.jsonObject["tableName"]!!.jsonPrimitive.content }.toSet()
        for (t in listOf("song_analysis", "song_auto_tags", "sleep_votes", "song_signals")) assertTrue("missing $t", t in tables)
        assertEquals(PrismDatabase.VERSION, File("../app/schemas/com.prism.music.data.db.PrismDatabase").listFiles()!!
            .mapNotNull { it.name.removeSuffix(".json").toIntOrNull() }.max())
    }

    @Test
    fun songToEntityPreservesBaseFieldsLikeThePhone() {
        val base = SongEntity(
            id = "s", title = "Title", artistName = "Artist", artistId = "UC1", albumTitle = "Album", albumId = "MPRE1",
            durationSec = 200, thumbnail = "thumb", isVideo = false, liked = true, likedAt = 7, lastPlayed = 9, smartDownload = true,
            primaryArtist = "Artist",
        )
        // A list row leaves out the album and the artist's id: the stored ones stay.
        val slim = Song(id = "s", title = "Title", artists = listOf(ArtistRef("Artist")))
        val kept = slim.toEntity(base)
        assertEquals("UC1", kept.artistId)
        assertEquals("Album", kept.albumTitle)
        assertEquals("MPRE1", kept.albumId)
        assertEquals("thumb", kept.thumbnail)
        assertEquals(200, kept.durationSec)
        assertTrue(kept.liked)

        // A different primary artist mustn't inherit the old artist's link.
        val other = Song(id = "s", title = "Title", artists = listOf(ArtistRef("Someone Else")))
        assertNull(other.toEntity(base).artistId)

        // An album present replaces the old one.
        val withAlbum = Song(id = "s", title = "Title", artists = listOf(ArtistRef("Artist")), album = AlbumRef("New Album", "MPRE2"))
        assertEquals("New Album", withAlbum.toEntity(base).albumTitle)
        assertEquals("MPRE2", withAlbum.toEntity(base).albumId)

        // The artist's own id when known wins.
        val withArtist = Song(id = "s", title = "Title", artists = listOf(ArtistRef("Artist", "UC2")))
        assertEquals("UC2", withArtist.toEntity(base).artistId)
    }
}
