package desktop.ui.homelib.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.prism.music.R
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LibraryView
import com.prism.music.tr
import desktop.data.DatabaseHistory
import desktop.data.DesktopDatabase
import desktop.data.LibraryData
import desktop.data.LibraryOrder
import desktop.data.Played
import desktop.data.SongsFrom
import desktop.ui.screens.downloadCounts
import desktop.library.OwnLibrary
import desktop.offline.DownloadInfo
import desktop.offline.DownloadState
import desktop.ui.homelib.FakeListening
import desktop.ui.homelib.FakeSource
import desktop.ui.homelib.HomeLibKit
import desktop.ui.homelib.HomeLibKit.song
import desktop.ui.screens.FolderScreen
import desktop.ui.screens.LibraryScreen
import desktop.ui.screens.loadFolderSongs
import desktop.ui.screens.playlistIdIn
import desktop.ui.screens.shownQueue
import desktop.ui.screens.songsFromLabel
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The Library parity UI: downloads tab, per-tab search/sort/persistence, folders, history removal and dialogs. */
@OptIn(ExperimentalTestApi::class)
class LibraryNewUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private fun exists(tag: String, unmerged: Boolean = true) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = unmerged).fetchSemanticsNodes().isNotEmpty()
    private fun gone(tag: String) = assertFalse("$tag should be gone", exists(tag))
    private fun top(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top

    private fun setLibrary(
        settings: AppSettings = AppSettings(),
        data: LibraryData = LibraryData(),
        listening: FakeListening = FakeListening(),
        order: LibraryOrder = LibraryOrder.inMemory(),
        ownLibrary: OwnLibrary? = null,
        history: desktop.data.HistoryData? = null,
        onNavigate: (Route) -> Unit = {},
        onPlaySongs: (List<Song>, Int) -> Unit = { _, _ -> },
        onShuffleSongs: ((List<Song>) -> Unit)? = null,
        favoriteArtists: Set<String> = emptySet(),
    ) {
        rule.setContent {
            PrismDesktopTheme(settings = settings, systemDark = false) {
                LibraryScreen(
                    isLoggedIn = true,
                    musicSource = FakeSource(library = data),
                    onPlaySongs = onPlaySongs,
                    onShuffleSongs = onShuffleSongs,
                    onNavigate = onNavigate,
                    listening = listening,
                    ownLibrary = ownLibrary,
                    libraryOrder = order,
                    historyData = history,
                    favoriteArtists = favoriteArtists,
                )
            }
        }
        rule.waitForIdle()
    }

    // ------------------------------------------------------------------ Download helpers and tab

    @Test fun downloadSummaryCountsAndTopTwentyRows() {
        fun info(id: String, state: DownloadState, smart: Boolean = false) =
            DownloadInfo(song(0).copy(id = id), state, percent = 50f, bytes = if (state == DownloadState.DONE) 1_048_576L else 0L, addedAt = 1L, smart = smart)
        val all = listOf(
            info("d1", DownloadState.DONE),
            info("d2", DownloadState.QUEUED),
            info("d3", DownloadState.DOWNLOADING),
            info("d4", DownloadState.FAILED),
            info("d5", DownloadState.DONE, smart = true),
        )
        val counts = downloadCounts(all, waitingForNetwork = false)
        assertEquals(2, counts.completed)
        assertEquals(2_097_152L, counts.bytes)
        assertEquals(3, counts.active)
        assertEquals(2, counts.running) // queued + downloading
        assertEquals(1, counts.failed)
        assertEquals(0, counts.waiting)
        assertEquals(1, downloadCounts(all, waitingForNetwork = true).waiting)
        assertEquals(1, downloadCounts(all, waitingForNetwork = true).running)

        val many = (1..25).map { info("q$it", DownloadState.QUEUED) } + listOf(info("moving", DownloadState.DOWNLOADING))
        val shown = shownQueue(many)
        assertEquals(20, shown.size)
        assertEquals("the moving one first", "moving", shown.first().song.id)
    }

    @Test fun downloadsTabOpensWithItsSummaryAndCallback() {
        val routes = mutableListOf<Route>()
        val order = LibraryOrder.inMemory()
        setLibrary(
            settings = HomeLibKit.settings { copy(library = library.copy(startTab = "DOWNLOADS")) },
            order = order,
            onNavigate = { routes += it },
        )
        rule.waitForIdle()
        assertTrue(exists("library_downloads_summary"))
        rule.onNodeWithTag("library_downloads_open").performClick()
        rule.waitForIdle()
        assertEquals(Route.Downloads, routes.last())
    }

    @Test fun lastUsedStartTabOpensThere() {
        setLibrary(settings = HomeLibKit.settings { copy(library = library.copy(startTab = "LAST", lastTab = "DOWNLOADS")) })
        assertTrue(exists("library_downloads_summary"))
    }

    // ------------------------------------------------------------------ Playlists

    private val playlists = listOf(
        PlaylistItem("p1", "Alpha", "Playlist • 2 songs", null, owned = true),
        PlaylistItem("p2", "Beta", "Playlist • 1 song", null),
        PlaylistItem("p3", "Gamma", "Playlist • 3 songs", null, owned = true),
    )
    private val playlists8 = (1..8).map { PlaylistItem("pl$it", "Made-up list $it", "Playlist", null) }

    @Test fun playlistSearchSortRearrangePinAndHidePersist() {
        val order = LibraryOrder.inMemory()
        setLibrary(data = LibraryData(playlists = playlists8), order = order)
        rule.onNodeWithTag("library_search_playlists").performTextInput("list 7")
        rule.waitForIdle()
        assertTrue(exists("library_playlists_item_pl7"))
        gone("library_playlists_item_pl1")
        rule.onNodeWithTag("library_search_playlists_clear").performClick()
        rule.waitForIdle()
        assertTrue(exists("library_playlists_item_pl1"))

        rule.onNodeWithTag("playlistSortBar_title").performClick()
        rule.waitForIdle()
        assertEquals("TITLE", order.playlistSort.value)
    }

    @Test fun rearrangePinsHiddenAndKindChips() {
        val order = LibraryOrder.inMemory()
        setLibrary(data = LibraryData(playlists = listOf(
            playlists[0],
            playlists[1],
            playlists[2],
        )), order = order)
        // Two kinds exist (Yours and Saved): the kind chips show and filter.
        assertTrue(exists("playlistKind:ALL"))
        rule.onNodeWithTag("playlistKind:YOURS").performClick()
        rule.waitForIdle()
        assertTrue(exists("library_playlists_item_p1"))
        gone("library_playlists_item_p2")
        assertEquals("YOURS", order.sortOf(desktop.ui.screens.PlaylistKind.KEY))
        rule.onNodeWithTag("playlistKind:ALL").performClick()
        rule.waitForIdle()

        // Rearrange: saves the order shown and moves a row with the arrows.
        rule.onNodeWithTag("library_rearrange").performClick()
        rule.waitForIdle()
        assertTrue(exists("rearrange_p1"))
        rule.onNodeWithTag("rearrange_down_p1").performClick()
        rule.waitForIdle()
        assertEquals(listOf("p2", "p1", "p3"), order.playlistOrder.value)
        assertEquals("CUSTOM", order.playlistSort.value)
        rule.onNodeWithTag("library_rearrange").performClick()
        rule.waitForIdle()

        // Pin and hide from a playlist's menu.
        rule.onNodeWithTag("library_playlists_item_p1_menu").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("playlist_action_pin").performClick()
        rule.waitForIdle()
        assertTrue(order.pinned.value.contains("p1"))
        rule.onNodeWithTag("library_playlists_item_p1_menu").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("playlist_action_hide").performClick()
        rule.waitForIdle()
        assertTrue(order.hiddenPlaylists.value.contains("p1"))
        gone("library_playlists_item_p1")
    }

    @Test fun openPlaylistLinkDialogValidatesAndOpens() {
        val routes = mutableListOf<Route>()
        setLibrary(data = LibraryData(playlists = playlists.take(2)), onNavigate = { routes += it })
        rule.onNodeWithTag("library_open_link").performClick()
        rule.waitForIdle()
        assertTrue(exists("dialog_playlist_link"))
        rule.onNodeWithTag("playlist_link_input").performTextClearance()
        rule.onNodeWithTag("playlist_link_input").performTextInput("not a playlist")
        rule.waitForIdle()
        assertTrue(exists("playlist_link_error"))
        rule.onNodeWithTag("playlist_link_open").assertIsDisplayed()
        rule.onNodeWithTag("playlist_link_input").performTextClearance()
        rule.onNodeWithTag("playlist_link_input").performTextInput("https://music.youtube.com/playlist?list=PLabc123")
        rule.waitForIdle()
        gone("playlist_link_error")
        rule.onNodeWithTag("playlist_link_open").performClick()
        rule.waitForIdle()
        val route = routes.last() as Route.PlaylistPage
        assertEquals("PLabc123", route.id)
    }

    @Test fun playlistIdInReadsYouTubeLinksAndSongsFromLabelSummarises() {
        assertEquals("PLabc_123", playlistIdIn("https://music.youtube.com/playlist?list=PLabc_123&si=x"))
        assertEquals("PLxyz", playlistIdIn("https://youtu.be/abc?list=PLxyz"))
        assertEquals(null, playlistIdIn("https://music.youtube.com/watch?v=abc"))
        assertEquals(null, playlistIdIn("not a url"))
        assertEquals(tr(R.string.liked_songs), songsFromLabel(SongsFrom()))
        val label = songsFromLabel(SongsFrom(listOf(SongsFrom.Source.Liked, SongsFrom.Source.Downloads, SongsFrom.Source.Playlist("a"), SongsFrom.Source.Playlist("b"))))
        assertTrue(label.contains(tr(R.string.liked_songs)))
        assertTrue(label.contains(tr(R.string.downloads)))
    }

    // ------------------------------------------------------------------ Songs

    @Test fun songsSearchSortAndSongsFromPersist() {
        val order = LibraryOrder.inMemory()
        val liked = listOf(song(1, title = "Glass Hours"), song(2, title = "Late Drive"), song(3, title = "Tidewater"))
        setLibrary(
            settings = HomeLibKit.settings { copy(library = library.copy(startTab = "SONGS")) },
            data = LibraryData(playlists = playlists, likedSongs = liked),
            order = order,
        )
        rule.waitForIdle()
        assertTrue(exists("library_song_s1"))
        rule.onNodeWithTag("library_search_songs").performTextInput("late drive")
        rule.waitForIdle()
        assertTrue(exists("library_song_s2"))
        gone("library_song_s1")
        rule.onNodeWithTag("library_search_songs_clear").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("library_song_sort_title").performClick()
        rule.waitForIdle()
        assertEquals("TITLE", order.sortOf("library:songs"))

        rule.onNodeWithTag("songsFrom").performClick()
        rule.waitForIdle()
        assertTrue(exists("songsFromSheet"))
        rule.onNodeWithTag("from:downloads").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("fromDone").performClick()
        rule.waitForIdle()
        gone("songsFromSheet")
        val saved = order.sortOf(SongsFrom.KEY)
        assertNotNull(saved)
        assertTrue(saved!!.contains("downloads"))
    }

    // ------------------------------------------------------------------ Albums and artists

    @Test fun albumsSortKindChipsAndPinnedFirst() {
        val order = LibraryOrder.inMemory()
        val data = LibraryData(
            albums = listOf(
                AlbumItem("albA", "Zebra Album", "Album • Lumen Bay", null),
                AlbumItem("albS", "Single One", "Single • Lumen Bay", null),
            ),
        )
        setLibrary(settings = HomeLibKit.settings { copy(library = library.copy(startTab = "ALBUMS")) }, data = data, order = order)
        rule.waitForIdle()
        assertTrue(exists("albumKind:ALBUMS"))
        assertTrue(exists("albumKind:SINGLES"))
        rule.onNodeWithTag("albumKind:SINGLES").performClick()
        rule.waitForIdle()
        assertTrue(exists("library_albums_item_albS"))
        gone("library_albums_item_albA")
        assertEquals("SINGLES", order.sortOf("library:albums:kind"))

        rule.onNodeWithTag("albumKind:ALL").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("library_album_sort_title").performClick()
        rule.waitForIdle()
        assertEquals("TITLE", order.sortOf("library:albums"))
        assertTrue("Single One sorts before Zebra Album", top("library_albums_item_albS") < top("library_albums_item_albA"))
    }

    @Test fun artistsSortByNameFavoritesFirstAndPersist() {
        val order = LibraryOrder.inMemory()
        val data = LibraryData(artists = listOf(
            ArtistItem("arBand", "The Band", "Artist", null),
            ArtistItem("arAdele", "Adele", "Artist", null),
        ))
        setLibrary(
            settings = HomeLibKit.settings { copy(library = library.copy(startTab = "ARTISTS")) },
            data = data,
            order = order,
            favoriteArtists = setOf("arBand"),
        )
        rule.waitForIdle()
        rule.onNodeWithTag("library_artist_sort_name").performClick()
        rule.waitForIdle()
        assertEquals("NAME", order.sortOf("library:artists"))
        // A favorite leads even ahead of an alphabetically earlier name.
        assertTrue(top("library_artists_item_arBand") < top("library_artists_item_arAdele"))
    }

    // ------------------------------------------------------------------ Folders

    @Test fun folderScreenPlaysShufflesRenamesAndTakesApart() {
        val own = OwnLibrary(tmp.newFolder("own"), null)
        val a = song(1, title = "Folder One")
        val b = song(2, title = "Folder Two")
        val listId = own.playlists.create("Made-up list", listOf(a, b))
        val folderId = own.playlists.createFolder("Roads", listId)
        val item = own.playlists.list(listId)!!.item()
        val played = mutableListOf<List<Song>>()
        var renamed: Pair<String, String>? = null
        var deleted = false
        rule.setContent {
            PrismDesktopTheme {
                FolderScreen(
                    id = folderId,
                    folders = own.playlists.folders.value,
                    playlists = listOf(item),
                    onBack = {},
                    onOpenPlaylist = {},
                    onPlaySongs = { songs, _ -> played += songs },
                    onShuffleSongs = { songs -> played += songs },
                    ownLibrary = own,
                    loadSongs = { pid -> if (pid == listId) listOf(a, b, a) else null },
                    onRenameFolder = { id, name -> renamed = id to name },
                    onDeleteFolder = { deleted = true },
                    onMoveOut = {},
                )
            }
        }
        rule.waitForIdle()
        assertTrue(exists("folder_playlists"))
        assertTrue(exists("folder_playlist_$listId"))
        assertTrue(exists("folder_take_out_$listId"))
        rule.onNodeWithTag("folderPlay").performClick()
        rule.waitUntil(5_000) { played.isNotEmpty() }
        rule.waitForIdle()
        assertEquals("folder order, each song once", listOf(a, b), played.first())
        rule.onNodeWithTag("folderShuffle").performClick()
        rule.waitUntil(5_000) { played.size >= 2 }
        rule.waitForIdle()
        assertEquals(listOf(a, b), played[1])

        rule.onNodeWithTag("folder_rename").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("folder_name_input").performTextClearance()
        rule.onNodeWithTag("folder_name_input").performTextInput("New name")
        rule.onNodeWithTag("folder_name_save").performClick()
        rule.waitForIdle()
        assertEquals(folderId to "New name", renamed)

        rule.onNodeWithTag("folder_delete").performClick()
        rule.waitForIdle()
        assertTrue(deleted)
    }

    @Test fun loadFolderSongsDedupsAndCaps() = runBlocking {
        val playlists = listOf(PlaylistItem("p1", "A", "", null), PlaylistItem("p2", "B", "", null))
        val a = song(1); val b = song(2); val c = song(3)
        val loaded = loadFolderSongs(playlists, max = 2) { id -> if (id == "p1") listOf(a, a, b) else listOf(b, c) }
        assertEquals(listOf(a, b), loaded)
    }

    @Test fun libraryFolderTileOpensFolderInsideLibrary() {
        val own = OwnLibrary(tmp.newFolder("own2"), null)
        val a = song(1)
        val listId = own.playlists.create("Made-up list", listOf(a))
        val folderId = own.playlists.createFolder("Roads", listId)
        val played = mutableListOf<List<Song>>()
        setLibrary(data = LibraryData(playlists = listOf(own.playlists.list(listId)!!.item())), ownLibrary = own, onPlaySongs = { songs, _ -> played += songs })
        rule.waitForIdle()
        assertTrue(exists("folder:$folderId"))
        rule.onNodeWithTag("folder:$folderId").performClick()
        rule.waitForIdle()
        assertTrue(exists("screen_folder"))
        rule.onNodeWithTag("folderPlay").performClick()
        rule.waitUntil(5_000) { played.isNotEmpty() }
        assertEquals(listOf(a), played.first())
        rule.onNodeWithTag("folder_back").performClick()
        rule.waitForIdle()
        assertTrue(exists("library_playlists"))
    }

    // ------------------------------------------------------------------ History

    @Test fun historyRemovesPlaysWithUndoAndSearch() {
        val db = DesktopDatabase.open(File(tmp.newFolder("histdb"), "prism.db"))
        try {
            val songs = (1..8).map { song(it) }
            runBlocking {
                db.write { d ->
                    songs.forEach { s -> d.songs().upsert(s.toEntity().copy(lastPlayed = 1_000)) }
                    songs.forEachIndexed { i, s -> d.plays().insert(PlayEventEntity(songId = s.id, timestamp = 1_000L * (i + 1), playedMs = 60_000)) }
                }
            }
            setLibrary(
                settings = HomeLibKit.settings { copy(library = library.copy(startTab = "HISTORY")) },
                data = LibraryData(playlists = playlists.take(1)),
                history = DatabaseHistory(db),
            )
            rule.waitUntil(5_000) { exists("library_history_0") }
            // 8 plays on one day, newest first: s8 at row 0.
            assertTrue(exists("song_menu_s8"))

            // Remove the newest play (s8): its row goes and the Undo bar shows.
            rule.onNodeWithTag("song_menu_s8", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("history_remove_0").performClick()
            rule.waitUntil(5_000) { exists("library_history_undo") }
            rule.waitUntil(5_000) { !exists("song_menu_s8") }

            // Undo brings the same play back.
            rule.onNodeWithTag("library_history_undo").performClick()
            rule.waitUntil(5_000) { exists("song_menu_s8") }
            gone("library_history_undo")

            // Search full history by name: only the matching song's row remains.
            rule.onNodeWithTag("library_search_history").performTextInput("song 1")
            rule.waitUntil(5_000) { exists("library_history_0") && !exists("song_menu_s8") }
            rule.onNodeWithTag("library_search_history").performTextInput("zzz")
            rule.waitUntil(5_000) { exists("library_history_none") }
        } finally {
            db.close()
        }
    }

    @Test fun historyShowMoreLoadsThreeHundredAtATime() {
        val db = DesktopDatabase.open(File(tmp.newFolder("histmore"), "prism.db"))
        try {
            val songs = (1..301).map { song(it, title = "History song $it") }
            runBlocking {
                db.write { d ->
                    songs.chunked(100).forEach { part -> d.songs().upsertAll(part.map { it.toEntity().copy(lastPlayed = 1_000) }) }
                    songs.forEachIndexed { i, s -> d.plays().insert(PlayEventEntity(songId = s.id, timestamp = 1_000L + i, playedMs = 60_000)) }
                }
            }
            setLibrary(
                settings = HomeLibKit.settings { copy(library = library.copy(startTab = "HISTORY")) },
                data = LibraryData(playlists = playlists.take(1)),
                history = DatabaseHistory(db),
            )
            rule.waitUntil(5_000) { exists("library_history_0") }
            // 300 shown first: the last song (newest) is row 0, the show more button sits after them.
            rule.onNodeWithTag("library_history").performScrollToIndex(302)
            rule.waitForIdle()
            rule.onNodeWithTag("library_history_show_more").performClick()
            rule.waitUntil(5_000) { !exists("library_history_show_more") }
            rule.waitForIdle()
            // Now 301 rows: the 301st (row index 300) is there, where the button was.
            rule.onNodeWithTag("library_history").performScrollToIndex(302)
            rule.waitForIdle()
            assertTrue(exists("library_history_300"))
        } finally {
            db.close()
        }
    }
}
