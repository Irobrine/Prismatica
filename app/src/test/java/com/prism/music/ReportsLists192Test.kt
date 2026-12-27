package com.prism.music

import com.prism.music.data.OfflineLibrary
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.ui.screens.stillKept
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** The reports of issue #935 about lists. */
@RunWith(RobolectricTestRunner::class)
class ReportsLists192Test {
    private fun page(id: String, owned: Boolean = true, album: Boolean = false) = CollectionPage(
        id, if (album) CollectionKind.ALBUM else CollectionKind.PLAYLIST, "A list", "", thumbnail = null,
        songs = listOf(Song("a", "A"), Song("b", "B")), owned = owned,
    )

    @Test fun aDeletedPlaylistHasNoCardUnderDownloads() {
        // Deleted here: kept for 30 days, and no card meanwhile (someone else's playlist too).
        assertFalse(stillKept("VLPLgone", page("PLgone", owned = false), listOf("PLgone"), emptyList()))
        // Deleted before "Recently deleted", or elsewhere: the account no longer lists the listener's own.
        assertFalse(stillKept("PLgone", page("PLgone"), emptyList(), listOf("VLPLhere")))
        assertTrue(stillKept("PLhere", page("PLhere"), emptyList(), listOf("VLPLhere")))
        // Restored: out of "Recently deleted" again.
        assertTrue(stillKept("PLgone", page("PLgone", owned = false), emptyList(), listOf("PLhere")))
        // Signed out or not read yet, albums and Liked songs: nothing to go by.
        assertTrue(stillKept("PLgone", page("PLgone"), emptyList(), emptyList()))
        assertTrue(stillKept("MPREb_x", page("MPREb_x", album = true), emptyList(), listOf("PLhere")))
        assertTrue(stillKept("LM", page("LM"), emptyList(), listOf("PLhere")))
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
