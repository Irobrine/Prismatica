package desktop.data

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Library → Songs' "From" choice (the phone's SongsFrom.kt). */
class SongsFromTest {
    private fun song(id: String) = Song(id, "Song $id", listOf(ArtistRef("Artist $id")), durationSec = 180)

    @Test fun defaultIsLikedOnly() {
        val from = SongsFrom.decode(null)
        assertTrue(from.isDefault)
        assertTrue(from.liked)
        assertFalse(from.downloads)
        assertEquals(SongsFrom(), SongsFrom.decode("garbage"))
        assertEquals(SongsFrom(), SongsFrom.decode("v2|"))
        assertEquals(SongsFrom(), SongsFrom.decode("v2|nothing"))
    }

    @Test fun encodeDecodeRoundTripsEverySourceInOrder() {
        val from = SongsFrom(listOf(SongsFrom.Source.Playlist("PLb"), SongsFrom.Source.Downloads, SongsFrom.Source.Liked, SongsFrom.Source.Playlist("PLa")))
        val back = SongsFrom.decode(from.encode())
        assertEquals(from, back)
        assertTrue(SongsFrom.KEY == "library:songs:from")
        assertEquals("v2|p:PLb,downloads,liked,p:PLa", from.encode())
    }

    @Test fun decodeReadsLegacyLikedAndPlaylistIds() {
        val legacy = SongsFrom.decode("liked|PL1,PL2")
        assertEquals(listOf(SongsFrom.Source.Liked, SongsFrom.Source.Playlist("PL1"), SongsFrom.Source.Playlist("PL2")), legacy.sources)
        val none = SongsFrom.decode("none|")
        assertTrue(none.isDefault)
    }

    @Test fun mergeUsesChosenOrderAndShowsEachSongOnce() {
        val a = song("a"); val b = song("b"); val c = song("c"); val d = song("d")
        val from = SongsFrom(listOf(SongsFrom.Source.Playlist("PL1"), SongsFrom.Source.Liked, SongsFrom.Source.Playlist("PL2")))
        val merged = SongsFrom.merge(
            liked = listOf(b, c),
            lists = listOf(listOf(a, b), listOf(c, d)),
            from = from,
        )
        assertEquals(listOf(a, b, c, d), merged)
    }

    @Test fun timedMergeTakesTheLatestAddedTimeAcrossSources() {
        val a = song("a"); val b = song("b")
        val from = SongsFrom(listOf(SongsFrom.Source.Liked, SongsFrom.Source.Playlist("PL1")))
        val merged = SongsFrom.mergeTimed(
            liked = listOf(a, b),
            lists = listOf(listOf(b)),
            from = from,
            likedAt = mapOf("a" to 10L, "b" to 20L),
            playlistAt = mapOf("PL1" to mapOf("b" to 50L)),
        )
        assertEquals(listOf(a, b), merged.songs)
        assertEquals(50L, merged.addedAt["b"])
        assertEquals(10L, merged.addedAt["a"])
    }

    @Test fun onlyInDropsMissingPlaylistsAndKeepsVLMatches() {
        val from = SongsFrom(listOf(SongsFrom.Source.Liked, SongsFrom.Source.Playlist("PL1"), SongsFrom.Source.Playlist("PLgone")))
        val pruned = from.onlyIn(setOf("VLPL1"))
        assertEquals(listOf(SongsFrom.Source.Liked, SongsFrom.Source.Playlist("PL1")), pruned.sources)
        val noneLeft = SongsFrom(listOf(SongsFrom.Source.Playlist("PLgone"))).onlyIn(emptySet())
        assertTrue(noneLeft.isDefault)
    }

    @Test fun prunedToSaveWaitsForASyncWithLists() {
        val from = SongsFrom(listOf(SongsFrom.Source.Playlist("PLgone")))
        assertNull(SongsFrom.prunedToSave(from, setOf("PL1"), synced = false))
        assertNull(SongsFrom.prunedToSave(from, emptySet(), synced = true))
        assertEquals(SongsFrom(), SongsFrom.prunedToSave(from, setOf("PL1"), synced = true))
        assertNull(SongsFrom.prunedToSave(from, setOf("PLgone"), synced = true))
    }
}
