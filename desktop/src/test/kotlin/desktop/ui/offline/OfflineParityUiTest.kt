package desktop.ui.offline

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.prism.music.Strings
import com.prism.music.data.OfflineMode
import com.prism.music.data.PrismList
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.BehaviorPrefs
import com.prism.music.data.prefs.LibraryView
import com.prism.music.data.prefs.SettingsRepository
import desktop.data.DesktopDatabase
import desktop.data.LibraryData
import desktop.library.OwnLibrary
import desktop.offline.DesktopDownloads
import desktop.offline.DesktopNetwork
import desktop.offline.DownloadEntry
import desktop.offline.DownloadIndex
import desktop.offline.DownloadState
import desktop.offline.FileFetcher
import desktop.offline.KeptPlaylists
import desktop.offline.LocalOffline
import desktop.offline.Offline
import desktop.offline.OfflineCovers
import desktop.offline.SongSource
import desktop.test.TestSettings
import desktop.ui.components.SongActions
import desktop.ui.homelib.FakeSource
import desktop.ui.library.SmartPlaylistScreen
import desktop.ui.screens.LibraryScreen
import desktop.ui.screens.PlaylistScreen
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Wave 2 offline UI parity: Download no longer pins a playlist, the playlist menu's Keep/Stop keeping does, Prism's
 * playlists get Download/Keep, blocked songs can be unblocked and retried, and Library's Downloaded chips filter.
 */
class OfflineParityUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private val opened = ArrayList<AutoCloseable>()

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        OfflineMode.active = false
    }

    @After fun tearDown() {
        OfflineMode.active = false
        opened.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    private fun song(id: String, title: String = "Made-up $id", album: AlbumRef? = null) =
        Song(id, title, listOf(ArtistRef("Nobody Real", null)), album = album, durationSec = 120)

    private fun downloadsAt(data: File, known: (String) -> Song? = { null }): DesktopDownloads =
        DesktopDownloads(
            data,
            FileFetcher(OkHttpClient(), SongSource { _, _ -> error("no network in this test") }, retryPausesMs = listOf(10)),
            scope,
            known = known,
        ).also { opened += it }

    private fun offlineWith(
        data: File,
        downloads: DesktopDownloads,
        repo: SettingsRepository? = null,
        own: OwnLibrary? = null,
    ): Offline {
        val network = DesktopNetwork(scope, probe = { false }, initialOffline = true)
        val covers = OfflineCovers(File(data, "covers"), OkHttpClient())
        val kept = repo?.let {
            val readOwn: (suspend (String) -> Pair<List<Song>, Boolean>?)? = own?.let { lib ->
                { id -> lib.songsOf(id)?.let { s -> s to true } }
            }
            val ownSongs: ((String) -> List<Song>?)? = own?.let { lib ->
                { id -> lib.playlists.list(id)?.songs }
            }
            KeptPlaylists(
                reads = android.content.FilePrefs(File(data, "kept_ui.json")),
                kept = { it.current.behavior.keptPlaylists },
                setKept = it::setKeptPlaylist,
                downloads = downloads,
                readList = { null },
                mayFetch = { true },
                readOwn = readOwn,
                ownSongs = ownSongs,
            )
        }
        return Offline(
            downloads, network, covers, kept = kept, scope = scope, dataDir = data, ownLibrary = own,
            settings = { repo?.current },
        ).also { opened += it }
    }

    @Test fun downloadDoesNotKeepButThePlaylistMenuDoes() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("keepmenu")
            val repo = TestSettings.fresh()
            val downloads = downloadsAt(data)
            downloads.holdOffline(true)
            val offline = offlineWith(data, downloads, repo)
            val one = song("km1", "Made-Up First")
            val source = FakeSource(onPlaylist = { id ->
                CollectionPage(id, CollectionKind.PLAYLIST, "Made-up list", "Someone", thumbnail = null, songs = listOf(one))
            })
            rule.setContent {
                val s by repo.flow.collectAsState()
                PrismDesktopTheme(settings = s) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        PlaylistScreen("PLkeep", "Made-up list", source, onPlaySongs = { _, _ -> }, onNavigate = {})
                    }
                }
            }
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("playlist_download", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            // Download only downloads the songs: it doesn't pin the playlist.
            rule.onNodeWithTag("playlist_download").performClick()
            rule.waitForIdle()
            assertTrue("the song was asked for", downloads.downloads.value.containsKey(one.id))
            assertFalse("Download doesn't keep the playlist", repo.current.behavior.keptPlaylists.contains("PLkeep"))
            // The explicit Keep downloaded action in the playlist's menu does.
            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("playlist_menu_keep").performClick()
            rule.waitUntil(5_000) { repo.current.behavior.keptPlaylists.contains("PLkeep") }
            rule.waitForIdle()
            rule.onNodeWithTag("playlist_kept_state").assertExists()
            // And Stop keeping downloaded takes it back.
            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("playlist_menu_keep").performClick()
            rule.waitUntil(5_000) { !repo.current.behavior.keptPlaylists.contains("PLkeep") }
        }
    }

    @Test fun removingAllDownloadsStopsKeepingTheKeptPlaylist() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("keepremove")
            val folder = File(data, "downloads").apply { mkdirs() }
            val one = song("rm1", "Made-Up Removable")
            val file = File(folder, "rm1.webm").apply { writeBytes(ByteArray(100)) }
            DownloadIndex(File(data, "downloads.json")).put(
                DownloadEntry(one.id, one, DownloadState.DONE, file = file.path, length = 100, bytes = 100),
            )
            val repo = TestSettings.fresh()
            runBlocking { repo.setKeptPlaylist("PLrm", true) }
            val deadline = System.currentTimeMillis() + 5_000
            while (!repo.current.behavior.keptPlaylists.contains("PLrm") && System.currentTimeMillis() < deadline) Thread.sleep(10)
            val downloads = downloadsAt(data)
            val offline = offlineWith(data, downloads, repo)
            val source = FakeSource(onPlaylist = { id ->
                CollectionPage(id, CollectionKind.PLAYLIST, "Made-up list", "Someone", thumbnail = null, songs = listOf(one))
            })
            rule.setContent {
                val s by repo.flow.collectAsState()
                PrismDesktopTheme(settings = s) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        PlaylistScreen("PLrm", "Made-up list", source, onPlaySongs = { _, _ -> }, onNavigate = {})
                    }
                }
            }
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("playlist_download", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("playlist_download").performClick()
            rule.waitUntil(5_000) { downloads.downloads.value.isEmpty() }
            rule.waitUntil(5_000) { "PLrm" !in repo.current.behavior.keptPlaylists }
            assertFalse("Remove downloads stops keeping", repo.current.behavior.keptPlaylists.contains("PLrm"))
        }
    }

    @Test fun prismPlaylistHasDownloadAndKeepAndFetchesFromPage() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("prismkeep")
            val repo = TestSettings.fresh()
            val own = OwnLibrary.none(tmp.newFolder("ownlib"))
            val songs = listOf(song("p1", "Made-Up Prism Song"))
            own.playlists.syncLists(mapOf("prism:drive" to PrismList("prism:drive", "Made-up Prism list", createdAt = 1, updatedAt = 2)))
            own.playlists.syncSongs(mapOf("prism:drive" to songs))
            val downloads = downloadsAt(data)
            downloads.holdOffline(true)
            val offline = offlineWith(data, downloads, repo, own)
            rule.setContent {
                val s by repo.flow.collectAsState()
                PrismDesktopTheme(settings = s) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        SmartPlaylistScreen(
                            listId = "prism:drive", initialTitle = "Made-up Prism list", own = own, currentSongId = null,
                            songActions = SongActions.None, onPlaySongs = { _, _ -> }, onNavigate = {}, onBack = {},
                        )
                    }
                }
            }
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("smart_download", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("smart_download").assertIsDisplayed()
            rule.onNodeWithTag("smart_keep").assertIsDisplayed()
            rule.onNodeWithTag("smart_keep").performClick()
            rule.waitUntil(5_000) { repo.current.behavior.keptPlaylists.contains("prism:drive") }
            // fromPage brings the loaded Prism playlist's songs down (queued while held offline).
            rule.waitUntil(5_000) { downloads.downloads.value.containsKey("p1") }
            rule.onNodeWithTag("smart_keep").performClick()
            rule.waitUntil(5_000) { !repo.current.behavior.keptPlaylists.contains("prism:drive") }
        }
    }

    @Test fun blockedSongsDialogShowsAndUnblocks() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("blockedui")
            val one = song("blocked1", "Made-Up Blocked")
            val downloads = downloadsAt(data) { if (it == one.id) one else null }
            downloads.setSkipped(one.id, true)
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    BlockedDownloadsDialog(downloads) {}
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag("dialog_blocked_downloads").assertExists()
            rule.onNodeWithTag("blocked_song_blocked1").assertIsDisplayed()
            rule.onNodeWithText("Made-Up Blocked").assertIsDisplayed()
            rule.onNodeWithTag("blocked_unblock_blocked1").performClick()
            rule.waitUntil(5_000) { downloads.skips.value.isEmpty() }
            assertFalse(one.id in downloads.skips.value)
        }
    }

    @Test fun libraryDownloadedChipsFilterSongsAlbumsAndPlaylists() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("libchips")
            val folder = File(data, "downloads").apply { mkdirs() }
            val dlSong = song("d1", "Made-Up Downloaded", AlbumRef("Made-up Album", "alb1"))
            val other = song("d2", "Made-Up Other", AlbumRef("Made-up Other Album", "alb2"))
            val file = File(folder, "d1.webm").apply { writeBytes(ByteArray(100)) }
            DownloadIndex(File(data, "downloads.json")).put(
                DownloadEntry(dlSong.id, dlSong, DownloadState.DONE, file = file.path, length = 100, bytes = 100),
            )
            val downloads = downloadsAt(data)
            val net = DesktopNetwork(scope, probe = { false }, initialOffline = true)
            val offline = Offline(downloads, net, OfflineCovers(File(data, "covers"), OkHttpClient()), dataDir = data).also { opened += it }
            val source = FakeSource(library = LibraryData(
                playlists = listOf(PlaylistItem("PLa", "Made-up Kept", "1 song", null), PlaylistItem("PLb", "Made-up Not Kept", "1 song", null)),
                albums = listOf(AlbumItem("alb1", "Made-up Album", "Nobody Real", null), AlbumItem("alb2", "Made-up Other Album", "Nobody Real", null)),
                likedSongs = listOf(dlSong, other),
            ))
            val settings = AppSettings(behavior = BehaviorPrefs(keptPlaylists = setOf("PLa"))).let { st ->
                st.copy(library = st.library.copy(tiles = emptyList(), playlistsFirst = true, view = LibraryView.LIST, views = emptyMap()))
            }
            rule.setContent {
                PrismDesktopTheme(settings = settings) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        LibraryScreen(
                            isLoggedIn = true, musicSource = source, onPlaySongs = { _, _ -> }, onNavigate = {},
                        )
                    }
                }
            }
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("library_tab_songs", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            // Songs: only the downloaded one stays.
            rule.onNodeWithTag("library_tab_songs").performClick()
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("library_downloaded_songs", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("library_downloaded_songs").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("library_song_d1").assertExists()
            assertEquals(0, rule.onAllNodesWithTag("library_song_d2", useUnmergedTree = true).fetchSemanticsNodes().size)
            // Albums: only the album with a downloaded song stays.
            rule.onNodeWithTag("library_tab_albums").performClick()
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("library_downloaded_albums", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("library_downloaded_albums").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("library_albums_item_alb1").assertExists()
            assertEquals(0, rule.onAllNodesWithTag("library_albums_item_alb2", useUnmergedTree = true).fetchSemanticsNodes().size)
            // Playlists: the kept playlist stays, the other doesn't.
            rule.onNodeWithTag("library_tab_playlists").performClick()
            rule.waitUntil(5_000) { rule.onAllNodesWithTag("library_downloaded_playlists", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("library_downloaded_playlists").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("library_playlists_item_PLa").assertExists()
            assertEquals(0, rule.onAllNodesWithTag("library_playlists_item_PLb", useUnmergedTree = true).fetchSemanticsNodes().size)
        }
    }

    @Test fun downloadsScreenOffersBlockedSongsAndMissingLyrics() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("dlsscreen")
            val one = song("ds1", "Made-Up Skipped")
            val downloads = downloadsAt(data) { if (it == one.id) one else null }
            downloads.setSkipped(one.id, true)
            val offline = offlineWith(data, downloads)
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        DownloadsScreen(downloads, onPlaySongs = { _, _ -> }, onNavigate = {})
                    }
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag(DownloadsTags.BLOCKED).assertIsDisplayed()
            rule.onNodeWithTag(DownloadsTags.LYRICS).assertIsDisplayed()
            rule.onNodeWithTag(DownloadsTags.BLOCKED).performClick()
            rule.onNodeWithTag("dialog_blocked_downloads").assertExists()
        }
    }
}
