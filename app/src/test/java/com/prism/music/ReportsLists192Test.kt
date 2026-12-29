package com.prism.music

import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer
import com.prism.music.data.OfflineLibrary
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.ui.components.newPlaylistMessage
import com.prism.music.ui.screens.playArtistTop
import com.prism.music.ui.screens.stillKept
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** The reports of issue #935 about lists. */
@RunWith(RobolectricTestRunner::class)
class ReportsLists192Test {
    private fun page(id: String, owned: Boolean = true, album: Boolean = false) = CollectionPage(
        id, if (album) CollectionKind.ALBUM else CollectionKind.PLAYLIST, "A list", "", thumbnail = null,
        songs = listOf(Song("a", "A"), Song("b", "B")), owned = owned,
    )

    @Test fun aNewPlaylistThatCameShortSaysHowManyAreMissing() {
        assertEquals("9 songs couldn't be added to Mix", newPlaylistMessage("Mix", 50, 59))
        assertEquals("1 song couldn't be added to Mix", newPlaylistMessage("Mix", 58, 59))
        assertEquals("Added to Mix", newPlaylistMessage("Mix", 59, 59))
    }

    @Test fun aDeletedPlaylistHasNoCardUnderDownloads() {
        // Deleted here: kept for 30 days, and no card meanwhile (someone else's playlist too).
        assertFalse(stillKept("VLPLgone", page("PLgone", owned = false), listOf("PLgone"), emptyList()))
        // Deleted before "Recently deleted", or elsewhere: the account no longer lists the listener's own.
        assertFalse(stillKept("PLgone", page("PLgone"), emptyList(), listOf("VLPLhere")))
        assertTrue(stillKept("PLhere", page("PLhere"), emptyList(), listOf("VLPLhere")))
        // A delete lost with the connection: the playlist may still be there, and keeps its card.
        val copy = com.prism.music.data.DeletedPlaylist(id = "PLgone", title = "Gone", songs = emptyList(), deletedAt = 1)
        assertEquals(listOf("PLgone"), com.prism.music.ui.screens.surelyDeleted(listOf(copy)))
        assertEquals(emptyList<String>(), com.prism.music.ui.screens.surelyDeleted(listOf(copy.copy(unsure = true))))
        // Restored: out of "Recently deleted" again.
        assertTrue(stillKept("PLgone", page("PLgone", owned = false), emptyList(), listOf("PLhere")))
        // Signed out or not read yet, albums and Liked songs: nothing to go by.
        assertTrue(stillKept("PLgone", page("PLgone"), emptyList(), emptyList()))
        assertTrue(stillKept("MPREb_x", page("MPREb_x", album = true), emptyList(), listOf("PLhere")))
        assertTrue(stillKept("LM", page("LM"), emptyList(), listOf("PLhere")))
        // Prism's own playlists aren't the account's.
        assertTrue(stillKept("prism:abc", page("prism:abc"), emptyList(), listOf("PLhere")))
    }

    @Test fun anArtistsPlayStartsAtOnceAndTakesTheWholeListWhenItComes() {
        val c = RuntimeEnvironment.getApplication().let { it as PrismApp }.container
        val player = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        c.player.testPlayer = player
        try {
            val all = (1..20).map { Song("top$it", "Top $it") }
            val slow = CompletableDeferred<List<Song>>()
            playArtistTop(c.player, QueueSource(QueueKind.PLAYLIST, "Top songs"), all.take(5), null) { slow.await() }
            waitFor("the five shown") { player.mediaItemCount == 5 }
            slow.complete(all)
            waitFor("the whole list") { player.mediaItemCount == 20 }
            assertEquals(all.map { it.id }, (0 until 20).map { player.getMediaItemAt(it).mediaId })
        } finally {
            c.player.testPlayer = null
            player.release()
        }
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        repeat(600) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("never happened: $what")
    }

    @Test fun aPlaylistRestoredUnderANewIdKeepsItsPage() {
        val offline = OfflineLibrary(RuntimeEnvironment.getApplication())
        offline.savePage("VLPLold", page("PLold"))
        offline.copyPage("PLold", "PLnew")
        assertEquals(2, offline.page("PLnew")?.songs?.size)
        offline.dropPage("PLold")
        assertNull(offline.page("VLPLold"))
    }
}
