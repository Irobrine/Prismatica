package desktop.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.OfflineMode
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.DownloadQuality
import com.prism.music.tr
import com.prism.music.trp
import desktop.canvas.DesktopCanvasStore
import desktop.library.OwnLibrary
import desktop.offline.DesktopDownloads
import desktop.offline.DesktopNetwork
import desktop.offline.FileFetcher
import desktop.offline.KeptPlaylists
import desktop.offline.LocalLibrary
import desktop.offline.LocalOffline
import desktop.offline.LyricsToFiles
import desktop.offline.Offline
import desktop.offline.OfflineCovers
import desktop.offline.SongSource
import desktop.test.TestSettings
import desktop.ui.offline.LocalFilesTags
import desktop.ui.offline.StorageResourcesTags
import desktop.ui.settings.pages.DownloadsDataPage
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies the Offline mode, Download quality, download on stream, songs ahead and kept playlists rows on Desktop
 * Settings -> Downloads & data: rows display, toggle/pick updates settings, desktop wording uses computer (not phone),
 * Settings search indexes both rows, and Reset this page restores defaults but leaves kept playlists alone.
 */
class DownloadsDataSettingsUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        OfflineMode.active = false
    }

    @Test
    fun offlineModeAndDownloadQualityRowsWorkAndReset() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            rule.setContent {
                val s by repo.flow.collectAsState()
                var page by remember { mutableStateOf(SettingsPage.DOWNLOADS_DATA) }
                PrismDesktopTheme(settings = s) {
                    SettingsScreen(prefs = repo, page = page, onPage = { page = it })
                }
            }
            rule.waitForIdle()

            // Both rows are shown on Downloads & data.
            rule.onNodeWithText("Offline mode").assertIsDisplayed()
            rule.onNodeWithText("Download quality").assertIsDisplayed()

            // Offline mode info uses computer wording, not phone.
            val info = tr(R.string.offline_mode_info)
            assertTrue("expected computer wording in '$info'", "computer" in info.lowercase())
            assertFalse("must not say phone in '$info'", "phone" in info.lowercase())

            // Toggle Offline mode on.
            rule.onNodeWithText("Offline mode").performClick()
            val deadline = System.currentTimeMillis() + 3_000
            while (!repo.current.behavior.offlineMode && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue(repo.current.behavior.offlineMode)

            // Pick a Download quality choice.
            rule.onNodeWithText("Download quality").performClick()
            rule.waitForIdle()
            rule.onNodeWithText(DownloadQuality.LOW.label).performClick()
            val qDeadline = System.currentTimeMillis() + 3_000
            while (repo.current.behavior.downloadQuality != DownloadQuality.LOW && System.currentTimeMillis() < qDeadline) Thread.sleep(20)
            assertEquals(DownloadQuality.LOW, repo.current.behavior.downloadQuality)

            // Settings search finds both rows on Downloads & data.
            val offlineHits = SettingsSearch.find("Offline mode")
            assertTrue("expected Offline mode in search", offlineHits.any { it.page == SettingsPage.DOWNLOADS_DATA && it.title == "Offline mode" })
            val qualityHits = SettingsSearch.find("Download quality")
            assertTrue("expected Download quality in search", qualityHits.any { it.page == SettingsPage.DOWNLOADS_DATA && it.title == "Download quality" })

            // Reset this page restores both settings to their defaults.
            runBlocking { resetKeys(repo, DownloadsDataPage.keys) }
            val rDeadline = System.currentTimeMillis() + 3_000
            while ((repo.current.behavior.offlineMode || repo.current.behavior.downloadQuality != DownloadQuality.SAME_AS_STREAMING) && System.currentTimeMillis() < rDeadline) {
                Thread.sleep(20)
            }
            assertFalse(repo.current.behavior.offlineMode)
            assertEquals(DownloadQuality.SAME_AS_STREAMING, repo.current.behavior.downloadQuality)
        }
    }

    @Test
    fun downloadOnStreamSongsAheadAndKeptPlaylistsWorkAndKeptIsNotReset() {
        Strings.withLanguage("en") {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val repo = TestSettings.fresh()
            val data = tmp.newFolder("data")
            val own = OwnLibrary.none(tmp.newFolder("own"))
            val song = Song("ks1", "Made-up Song", listOf(ArtistRef("Nobody Real", null)), durationSec = 120)
            val prismId = own.playlists.create("Made-up Prism List", listOf(song))
            val downloads = DesktopDownloads(
                data, FileFetcher(OkHttpClient(), SongSource { _, _ -> error("no network in this test") }), scope,
            )
            downloads.holdOffline(true)
            val network = DesktopNetwork(scope, probe = { false }, initialOffline = true)
            val covers = OfflineCovers(File(data, "covers"), OkHttpClient())
            val kept = KeptPlaylists(
                reads = android.content.FilePrefs(File(data, "kept_settings.json")),
                kept = { repo.current.behavior.keptPlaylists },
                setKept = repo::setKeptPlaylist,
                downloads = downloads,
                readList = { null },
                mayFetch = { true },
                readOwn = { id -> own.songsOf(id)?.let { it to true } },
                ownSongs = { id -> own.playlists.list(id)?.songs },
            )
            val offline = Offline(
                downloads, network, covers, kept = kept, scope = scope, dataDir = data, ownLibrary = own,
                settings = { repo.current },
            )
            val account = listOf(PlaylistItem("PLacc", "Made-up Account List", "2 songs", null))
            var openedDownloads = 0
            try {
                rule.setContent {
                    val s by repo.flow.collectAsState()
                    var page by remember { mutableStateOf(SettingsPage.DOWNLOADS_DATA) }
                    PrismDesktopTheme(settings = s) {
                        CompositionLocalProvider(LocalOffline provides offline) {
                            SettingsScreen(
                                prefs = repo, page = page, onPage = { page = it },
                                actions = SettingsActions(
                                    openDownloads = { openedDownloads++ },
                                    accountPlaylists = { account },
                                ),
                            )
                        }
                    }
                }
                rule.waitForIdle()
                // Download songs when you play them.
                rule.onNode(isToggleable() and hasText("Download songs when you play them")).performScrollTo().performClick()
                rule.waitUntil(5_000) { repo.current.behavior.downloadOnStream }
                // Download songs ahead: choose 2.
                rule.onNodeWithText("Download songs ahead").performScrollTo().assertIsDisplayed()
                rule.onNode(hasText("2") and hasAnyAncestor(hasTestTag("downloads_songs_ahead"))).performScrollTo().performClick()
                rule.waitUntil(5_000) { repo.current.behavior.downloadQueueAhead == 2 }
                // Manage downloads link.
                rule.onNodeWithText("Manage downloads").performScrollTo().performClick()
                assertEquals(1, openedDownloads)
                // Keep playlists downloaded: row starts None chosen; sheet lists account and Prism playlists.
                rule.onNodeWithText("Keep playlists downloaded").performScrollTo().assertIsDisplayed()
                rule.onNodeWithText(tr(R.string.none_chosen)).assertIsDisplayed()
                rule.onNodeWithText("Keep playlists downloaded").performClick()
                rule.waitUntil(5_000) {
                    rule.onAllNodesWithTag("kept_playlist_PLacc", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                        rule.onAllNodesWithTag("kept_playlist_$prismId", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                rule.onNodeWithTag("kept_playlist_toggle_PLacc").performClick()
                rule.waitUntil(5_000) { repo.current.behavior.keptPlaylists.contains("PLacc") }
                rule.onNodeWithTag("kept_playlist_$prismId").performClick()
                rule.waitUntil(5_000) { repo.current.behavior.keptPlaylists.contains(prismId) }
                rule.onNodeWithTag("desktop:sheet:close").performClick()
                rule.waitUntil(5_000) { repo.current.behavior.keptPlaylists.size == 2 }
                rule.waitForIdle()
                rule.onNodeWithText(trp(R.plurals.n_playlists_kept, 2)).performScrollTo().assertIsDisplayed()
                // Reset this page resets the rows but leaves the kept playlists alone (phone note).
                runBlocking { resetKeys(repo, DownloadsDataPage.keys) }
                rule.waitUntil(5_000) { !repo.current.behavior.downloadOnStream && repo.current.behavior.downloadQueueAhead == 0 }
                assertEquals(setOf("PLacc", prismId), repo.current.behavior.keptPlaylists)
            } finally {
                offline.close()
                scope.cancel()
            }
        }
    }

    @Test
    fun wave5DownloadsRowsLinksKeysAndReset() {
        Strings.withLanguage("en") {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val repo = TestSettings.fresh()
            val data = tmp.newFolder("data-wave5")
            val own = OwnLibrary.none(tmp.newFolder("own-wave5"))
            val downloads = DesktopDownloads(
                data, FileFetcher(OkHttpClient(), SongSource { _, _ -> error("no network in this test") }), scope,
            )
            downloads.holdOffline(true)
            val network = DesktopNetwork(scope, probe = { false }, initialOffline = true)
            val covers = OfflineCovers(File(data, "covers"), OkHttpClient())
            val local = LocalLibrary(data, scope).also { it.start() }
            val canvas = DesktopCanvasStore(data, settings = { repo.current }, scope = scope)
            val offline = Offline(
                downloads, network, covers, scope = scope, dataDir = data, ownLibrary = own,
                local = local, settings = { repo.current },
            )
            offline.canvasStore = canvas
            val lyricsToFiles = LyricsToFiles(lyricsOf = { _, _ -> null }, settings = { repo.current })
            var savedWhilePlaying = 0
            try {
                rule.setContent {
                    val s by repo.flow.collectAsState()
                    var page by remember { mutableStateOf(SettingsPage.DOWNLOADS_DATA) }
                    PrismDesktopTheme(settings = s) {
                        CompositionLocalProvider(LocalOffline provides offline) {
                            SettingsScreen(
                                prefs = repo, page = page, onPage = { page = it },
                                actions = SettingsActions(
                                    openSavedWhilePlaying = { savedWhilePlaying++ },
                                    lyricsToFiles = lyricsToFiles,
                                ),
                            )
                        }
                    }
                }
                rule.waitForIdle()
                // Saved while playing link.
                rule.onNodeWithText(tr(R.string.saved_while_playing)).performScrollTo().performClick()
                assertEquals(1, savedWhilePlaying)
                // Download videos when you play them.
                rule.onNode(isToggleable() and hasText(tr(R.string.download_videos_when_you_play_them)))
                    .performScrollTo().performClick()
                rule.waitUntil(5_000) { repo.current.behavior.downloadVideoOnStream }
                // Save with downloads (on by default, switched off) and the stored covers' Clear rows.
                rule.onNode(isToggleable() and hasText(tr(R.string.save_with_downloads))).performScrollTo().performClick()
                rule.waitUntil(5_000) { !repo.current.behavior.canvas.withDownloads }
                rule.onNodeWithText(tr(R.string.saved_animated_covers)).performScrollTo().assertIsDisplayed()
                rule.onNodeWithText(tr(R.string.recently_played_covers)).performScrollTo().assertIsDisplayed()
                // Folders and sections sheets.
                rule.onNodeWithText(tr(R.string.folders_in_local_files)).performScrollTo().performClick()
                rule.onNodeWithTag(LocalFilesTags.FOLDERS_SHEET).assertIsDisplayed()
                rule.onNodeWithTag("desktop:sheet:close").performClick()
                rule.waitForIdle()
                rule.onNodeWithText(tr(R.string.dd_sections_in_local_files)).performScrollTo().performClick()
                rule.onNodeWithTag(LocalFilesTags.SECTIONS_SHEET).assertIsDisplayed()
                rule.onNodeWithTag("desktop:sheet:close").performClick()
                rule.waitForIdle()
                // Batch save lyrics row is present when LyricsToFiles and Local files are wired.
                rule.onNodeWithTag("settings_save_lyrics_into_files").performScrollTo().assertIsDisplayed()
                // Resource management group (StorageResourcesUi) is wired with Storage used and its clear rows.
                rule.onNodeWithTag(StorageResourcesTags.STORAGE_USED).performScrollTo().assertIsDisplayed()
                rule.onNodeWithTag(StorageResourcesTags.row(desktop.offline.StorageCategory.DOWNLOADS)).assertExists()
                // Reset this page resets all new keys too (canvas default on, video download default off).
                runBlocking { resetKeys(repo, DownloadsDataPage.keys) }
                rule.waitUntil(5_000) {
                    !repo.current.behavior.downloadVideoOnStream && repo.current.behavior.canvas.withDownloads
                }
            } finally {
                offline.close()
                scope.cancel()
            }
        }
    }
}
