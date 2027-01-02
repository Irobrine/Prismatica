package desktop.data

import android.content.MemoryPrefs
import com.prism.music.data.PinnedSongs
import com.prism.music.data.PlaylistFolder
import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupViews
import com.prism.music.data.dedup.DisplayRow
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Quality
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import desktop.ui.components.SelectionPlan
import desktop.ui.screens.AlbumKind
import desktop.ui.screens.albumKindInForce
import desktop.ui.screens.albumsRecentlyAdded
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The phone's `library_order` preferences on the desktop, and its order/pin/first-seen rules. */
class LibraryOrderTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun orderKeysMatchThePhones() {
        val prefs = MemoryPrefs()
        val order = LibraryOrder(prefs)
        order.setSort("library:songs", "TITLE")
        assertEquals("TITLE", prefs.getString("sort:library:songs", null))
        assertEquals("TITLE", LibraryOrder(prefs).sortOf("library:songs"))
        order.setSort("library:albums:kind", "SINGLES")
        assertEquals("SINGLES", prefs.getString("sort:library:albums:kind", null))
        order.setSort("library:songs:from", "v2|liked")
        assertEquals("v2|liked", prefs.getString("sort:library:songs:from", null))
        order.setSort("library:songs", null)
        assertEquals(null, prefs.getString("sort:library:songs", null))

        order.setPlaylistOrder(listOf("PLb", "PLa"))
        assertEquals("PLb\nPLa", prefs.getString("playlists", null))
        assertEquals(listOf("PLb", "PLa"), order.playlistOrder.value)
        assertEquals(listOf("PLb", "PLa"), LibraryOrder(prefs).playlistOrder.value)

        order.setPlaylistSort("TITLE")
        assertEquals("TITLE", prefs.getString("playlist_sort", null))
        assertEquals("TITLE", order.playlistSort.value)

        order.setPinned(LibraryOrder.folderPin("folder:1"), true)
        order.setPinned("PLb", true)
        assertEquals(listOf("PLb", "folder:folder:1"), order.pinned.value)
        order.setPinned("PLb", false)
        assertEquals(listOf("folder:folder:1"), order.pinned.value)

        order.setHidden("VLPLsecret", true)
        assertEquals("PLsecret", prefs.getString("hidden_playlists", null))
        assertEquals(setOf("PLsecret"), order.hiddenPlaylists.value)
        order.setHidden("PLsecret", false)
        assertTrue(order.hiddenPlaylists.value.isEmpty())
    }

    @Test fun albumFirstSeenNotesOnceAndForgets() {
        val prefs = MemoryPrefs()
        val order = LibraryOrder(prefs)
        order.noteAlbumsSeen(listOf("a", "b"), now = 100)
        assertEquals(mapOf("a" to 100L, "b" to 100L), order.albumFirstSeen.value)
        order.noteAlbumsSeen(listOf("b", "c"), now = 200)
        assertEquals(mapOf("a" to 100L, "b" to 100L, "c" to 200L), order.albumFirstSeen.value)
        assertEquals(mapOf("a" to 100L, "b" to 100L, "c" to 200L), LibraryOrder(prefs).albumFirstSeen.value)
        order.forgetAlbum("a")
        assertEquals(mapOf("b" to 100L, "c" to 200L), order.albumFirstSeen.value)
        assertEquals("b\t100\nc\t200", prefs.getString("albums:first_seen", null))
        assertEquals(mapOf("b" to 100L, "c" to 200L), AlbumFirstSeen.decode(prefs.getString("albums:first_seen", null)))
    }

    @Test fun openUsesPrefsLibraryOrderJson() {
        val order = LibraryOrder.open(tmp.root)
        order.setSort("library:albums", "ADDED")
        val file = java.io.File(tmp.root, "prefs/library_order.json")
        assertTrue(file.isFile)
        assertEquals("ADDED", LibraryOrder.open(tmp.root).sortOf("library:albums"))
    }

    @Test fun shownOfHiddenInOrderAndPinnedFirst() {
        val list = listOf(
            PlaylistItem("PLa", "A", "", null),
            PlaylistItem("VLPLb", "B", "", null),
            PlaylistItem("PLc", "C", "", null),
        )
        assertEquals(listOf("PLa", "PLc"), LibraryOrder.shownOf(list, setOf("PLb")).map { it.id })
        assertEquals(listOf("VLPLb"), LibraryOrder.shownOf(list, setOf("PLb"), onlyHidden = true).map { it.id })
        assertEquals(list, LibraryOrder.shownOf(list, emptySet()))
        assertEquals(emptyList<PlaylistItem>(), LibraryOrder.shownOf(list, emptySet(), onlyHidden = true))

        // Unplaced new ones lead in their order, then the placed ones in the saved order.
        assertEquals(listOf("VLPLb", "PLa", "PLc"), LibraryOrder.inOrder(list, listOf("PLa", "PLb", "PLc")).map { it.id })

        val pinned = LibraryOrder.pinnedFirst(list, listOf("PLb", "PLc"))
        assertEquals(listOf("VLPLb", "PLc", "PLa"), pinned.map { it.id })
    }

    @Test fun pinnedFoldersLeadNewestPinFirst() {
        val folders = listOf(
            PlaylistFolder("folder:a", "A", emptyList(), 1),
            PlaylistFolder("folder:b", "B", emptyList(), 2),
            PlaylistFolder("folder:c", "C", emptyList(), 3),
        )
        val (top, rest) = LibraryOrder.pinnedFolders(folders, listOf(LibraryOrder.folderPin("folder:b"), LibraryOrder.folderPin("folder:c")))
        assertEquals(listOf("folder:b", "folder:c"), top.map { it.id })
        assertEquals(listOf("folder:a"), rest.map { it.id })
    }

    @Test fun albumsRecentlyAddedUsesSavedThenSeen() {
        val albums = listOf(
            AlbumItem("a", "A", "", null),
            AlbumItem("b", "B", "", null),
            AlbumItem("c", "C", "", null),
        )
        val sorted = albumsRecentlyAdded(albums, saved = mapOf("b" to 50L), seen = mapOf("a" to 10L, "b" to 99L, "c" to 20L))
        assertEquals(listOf("b", "c", "a"), sorted.map { it.id })
    }

    @Test fun albumKindFilterLeavesSingleKindAlone() {
        val single = AlbumItem("s", "S", "Single • X", null)
        val album = AlbumItem("a", "A", "Album • X", null)
        assertEquals(AlbumKind.ALL, albumKindInForce(AlbumKind.SINGLES, setOf(true)))
        val kinds = setOf(AlbumKind.ALBUMS.shows(album), AlbumKind.ALBUMS.shows(single))
        assertEquals(AlbumKind.SINGLES, albumKindInForce(AlbumKind.SINGLES, kinds))
        assertFalse(AlbumKind.ALBUMS.shows(single))
        assertTrue(AlbumKind.ALBUMS.shows(album))
        assertTrue(AlbumKind.ALL.shows(single))
        assertTrue(AlbumKind.ALL.shows(album))
    }

    @Test fun pinnedSongsPersistInLibraryOrderAndMatchAndroidFormat() {
        val prefs = MemoryPrefs()
        val order = LibraryOrder(prefs)
        val s1 = Song("s1", "First", artists = listOf(ArtistRef("Artist 1")))
        val s2 = Song("s2", "Second", artists = listOf(ArtistRef("Artist 2")), isVideo = true)
        val local = Song("${Song.LOCAL_PREFIX}9", "Local File")
        val episode = Song("ep1", "Podcast Episode", isEpisode = true)
        val live = Song("live1", "Live Stream", isLive = true)

        order.setSongPinned(s1, true)
        order.setSongPinned(s2, true)
        order.setSongPinned(local, true)
        order.setSongPinned(episode, true)
        order.setSongPinned(live, true)

        assertEquals(listOf("local:9", "s2", "s1"), order.pinnedSongs.value.map { it.id })
        assertTrue(order.isSongPinned("s1"))
        assertFalse(order.isSongPinned("ep1"))

        // Stored under the shared key and readable by a fresh LibraryOrder instance.
        val raw = prefs.getString(PinnedSongs.KEY, null)
        assertEquals(listOf("local:9", "s2", "s1"), PinnedSongs.decode(raw).map { it.id })
        assertEquals(listOf("local:9", "s2", "s1"), LibraryOrder(prefs).pinnedSongs.value.map { it.id })

        // Toggle unpins an already-pinned song.
        order.toggleSongPinned(s2)
        assertEquals(listOf("local:9", "s1"), order.pinnedSongs.value.map { it.id })

        // Batch pin/unpin via SelectionPlan.pin.
        val (pinThem, toPin) = SelectionPlan.pin(listOf(s1, s2, episode), order.pinnedSongs.value.map { it.id }.toSet())
        assertTrue(pinThem)
        assertEquals(listOf("s2"), toPin.map { it.id })
        order.setSongsPinned(toPin, pinThem)
        assertEquals(listOf("s2", "local:9", "s1"), order.pinnedSongs.value.map { it.id })

        val (unpinThem, toUnpin) = SelectionPlan.pin(listOf(s1, s2, episode), order.pinnedSongs.value.map { it.id }.toSet())
        assertFalse(unpinThem)
        assertEquals(listOf("s1", "s2"), toUnpin.map { it.id })
        order.setSongsPinned(toUnpin, unpinThem)
        assertEquals(listOf("local:9"), order.pinnedSongs.value.map { it.id })
    }

    @Test fun desktopDedupViewsPreferPinnedSongWithoutAlteringDedupPins() {
        val group = Grouping.Group("g1", setOf("a", "b"))
        val candidates = listOf(
            Candidate("a", isVideo = false, quality = Quality(formatRank = 5), pinned = true),
            Candidate("b", isVideo = false, quality = Quality(formatRank = 4), pinned = false),
        )
        val views = DedupViews(listOf(group), candidates, enabled = true, preferred = listOf("b"))
        val rows = views.rows(listOf("b", "c", "a"))
        assertEquals(2, rows.size)
        val first = rows[0] as DisplayRow.Group
        assertEquals("b", first.representative)
        assertEquals(listOf("a"), first.alternatives)
        assertEquals(listOf("b", "c"), views.queue(listOf("b", "c", "a")))
    }
}
