package desktop.ui.offline

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.OfflineMode
import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Representative
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import com.prism.music.trp
import desktop.offline.DownloadState
import desktop.offline.LocalLibrary
import desktop.offline.LocalOffline
import desktop.offline.LocalTrack
import desktop.offline.LosslessSync
import desktop.offline.Offline
import desktop.offline.VideoDownloads
import desktop.scan.dedup.LocalDedup
import desktop.ui.collection.TestDedupController
import desktop.ui.components.SongActions
import desktop.ui.screens.InMemoryCollectionPrefs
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

/** Wave 5 Downloads screen parity: counts/kinds/search/sort/saved link, lossless, collections, dedup, selection/actions/share, videos. */
class DownloadsWave5UiTest {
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

    private fun exists(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun textExists(text: String) =
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun top(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top

    @Test fun countsKindsSearchSortSavedLinkAndShare() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("wave5-counts")
            val s1 = OfflineWave5Kit.song("s1", "Beta Song", album = "Album One", albumId = "alb1")
            val s2 = OfflineWave5Kit.song("s2", "alpha song", album = "Album Two", albumId = "alb2")
            val v1 = OfflineWave5Kit.song("v1", "Gamma Video", isVideo = true)
            val q1 = OfflineWave5Kit.song("q1", "Queued Song")
            val f1 = OfflineWave5Kit.song("f1", "Failed Song")
            OfflineWave5Kit.seedDownload(data, s1, addedAt = 1)
            OfflineWave5Kit.seedDownload(data, s2, addedAt = 2)
            OfflineWave5Kit.seedDownload(data, v1, addedAt = 3)
            OfflineWave5Kit.seedDownload(data, q1, state = DownloadState.QUEUED, addedAt = 4)
            OfflineWave5Kit.seedDownload(data, f1, state = DownloadState.FAILED, addedAt = 5)
            OfflineMode.active = true
            val downloads = OfflineWave5Kit.downloadsAt(data, scope, known = { id -> listOf(s1, s2, v1, q1, f1).firstOrNull { it.id == id } })
            OfflineMode.active = false
            opened += downloads
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads).also { opened += it }
            val played = ArrayList<List<String>>()
            val prefs = InMemoryCollectionPrefs()
            val copied = ArrayList<String>()
            var savedClicks = 0
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        DownloadsScreen(
                            downloads = downloads,
                            onPlaySongs = { list, _ -> played += list.map { it.id } },
                            onNavigate = {},
                            onSavedWhilePlaying = { savedClicks++ },
                            prefs = prefs,
                            shareCopyText = { copied += it },
                        )
                    }
                }
            }
            rule.waitUntil(5_000) { exists(DownloadsTags.song("s1")) && exists(DownloadsTags.song("v1")) }
            rule.onNodeWithTag(DownloadsTags.DONE_COUNT).assertExists()
            rule.onNodeWithTag(DownloadsTags.WAITING_COUNT).assertExists()
            rule.onNodeWithTag(DownloadsTags.FAILED_COUNT).assertExists()
            rule.onNodeWithTag(DownloadsTags.waiting("q1")).assertExists()
            rule.onNodeWithTag(DownloadsTags.failed("f1")).assertExists()

            // Kind chips appear for mixed songs/videos and filter.
            rule.waitUntil(5_000) { exists(DownloadsTags.KINDS) }
            rule.onNodeWithTag("downloadKind:VIDEOS").performClick()
            rule.waitForIdle()
            assertTrue(exists(DownloadsTags.song("v1")))
            assertFalse(exists(DownloadsTags.song("s1")))
            rule.onNodeWithTag("downloadKind:SONGS").performClick()
            rule.waitForIdle()
            assertTrue(exists(DownloadsTags.song("s1")))
            assertFalse(exists(DownloadsTags.song("v1")))
            rule.onNodeWithTag("downloadKind:ALL").performClick()
            rule.waitForIdle()

            // Search by every word over title/artist/album.
            rule.onNodeWithTag(DownloadsTags.SEARCH).performTextInput("alpha")
            rule.waitUntil(5_000) { exists(DownloadsTags.song("s2")) && !exists(DownloadsTags.song("s1")) }
            rule.onNodeWithTag(DownloadsTags.SEARCH).performTextReplacement("")
            rule.waitUntil(5_000) { exists(DownloadsTags.song("s1")) }

            // Sort by title persists under the phone's "downloads" key and orders rows.
            rule.onNodeWithTag(DownloadsTags.SORT).performClick()
            rule.onNodeWithTag("collection_sort_title").performClick()
            rule.waitForIdle()
            assertEquals("TITLE", prefs.sortOf("downloads"))
            assertTrue(top(DownloadsTags.song("s2")) < top(DownloadsTags.song("s1")))

            // Saved while playing link calls back.
            rule.onNodeWithTag(DownloadsTags.SAVED_WHILE_PLAYING).performClick()
            rule.waitForIdle()
            assertEquals(1, savedClicks)

            // Share dialog copies the track list; Play actions menu plays all.
            rule.onNodeWithTag(DownloadsTags.SHARE).performClick()
            rule.waitUntil(5_000) { exists("share_dialog") }
            rule.onNodeWithTag("share_copy_tracks").performClick()
            rule.waitForIdle()
            assertTrue(copied.any { it.contains("Beta Song") })
            rule.onNodeWithTag("share_close").performClick()
            rule.onNodeWithTag(DownloadsTags.ACTIONS).performClick()
            rule.waitUntil(5_000) { exists("collection_menu_play") }
            rule.onNodeWithTag("collection_menu_play").performClick()
            rule.waitForIdle()
            assertTrue(played.isNotEmpty() && "v1" in played.last() && "s1" in played.last())
        }
    }

    @Test fun losslessRowsRemoveHidesAndNeverDeletesYourFiles() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("wave5-lossless")
            val flac = File(data, "tune.flac").apply { writeBytes(ByteArray(128) { 3 }) }
            val track = LocalTrack(
                path = flac.path, size = flac.length(), modified = 1_700_000_000L, title = "Made-up Tune",
                artist = "Nobody Real", durationMs = 4_000, mime = "audio/flac", lossless = true,
                sampleRate = 44_100, kbps = 900,
            )
            val local = LocalLibrary(data, scope, watch = false).also { opened += it }
            val settings = AppSettings(lossless = true, losslessLocal = true)
            val manual = OfflineWave5Kit.song("m1", "Manual download")
            val manualFile = OfflineWave5Kit.seedDownload(data, manual, addedAt = 1)!!
            val downloads = OfflineWave5Kit.downloadsAt(data, scope).also { opened += it }
            val sync = LosslessSync(
                data, local, { settings }, scope, downloads = downloads, tracksOf = { listOf(track) },
            ).also { opened += it }
            val syncSong = OfflineWave5Kit.song("sync1", "Made-up Tune")
            sync.lookUpFor = { syncSong }
            runBlocking { sync.sync() }
            assertTrue(syncSong.id in sync.songs.value)
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads, losslessSync = sync).also { opened += it }

            // The phone's delete-all copy names lossless and own files staying.
            val message = deleteAllDownloadsMessage(3, 3 * 1024L * 1024L, losslessCount = 1, ownFileCount = 2)
            assertTrue(message.contains("lossless"))
            assertTrue(message.contains("own song files"))
            assertTrue(message.contains("stay"))

            rule.setContent {
                PrismDesktopTheme(settings = settings) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        DownloadsScreen(downloads, onPlaySongs = { _, _ -> }, onNavigate = {})
                    }
                }
            }
            rule.waitUntil(5_000) { exists(DownloadsTags.song("sync1")) && exists(DownloadsTags.song("m1")) }
            rule.onNodeWithTag(DownloadsTags.OWN_FILES_COUNT).assertExists()

            // Remove on the synced file only hides it; the listener's file stays on disk.
            rule.onNodeWithTag(DownloadsTags.remove("sync1")).performClick()
            rule.waitUntil(5_000) { !exists(DownloadsTags.song("sync1")) }
            assertTrue("the user's file is never deleted", flac.isFile)
            assertTrue("sync1" in sync.hidden.value)

            // Downloading it again unhides it (no fetch).
            downloads.download(syncSong)
            rule.waitUntil(5_000) { exists(DownloadsTags.song("sync1")) }
            assertTrue(flac.isFile)

            // Clear manual removes the real download but keeps synced lossless files.
            rule.onNodeWithTag(DownloadsTags.CLEAR_MANUAL).performClick()
            rule.waitUntil(5_000) { exists(DownloadsTags.CLEAR_MANUAL_YES) }
            rule.onNodeWithTag(DownloadsTags.CLEAR_MANUAL_YES).performClick()
            rule.waitUntil(5_000) { !exists(DownloadsTags.song("m1")) }
            assertFalse(manualFile.isFile)
            assertTrue(exists(DownloadsTags.song("sync1")))
            assertTrue(flac.isFile)

            // Delete all's confirmation says the files stay; confirming hides them without deleting them.
            rule.onNodeWithTag(DownloadsTags.DELETE_ALL).performClick()
            rule.waitUntil(5_000) { exists(DownloadsTags.DELETE_ALL_YES) }
            assertTrue(textExists("stay"))
            rule.onNodeWithTag(DownloadsTags.DELETE_ALL_YES).performClick()
            rule.waitUntil(5_000) { !exists(DownloadsTags.song("sync1")) }
            assertTrue("still on disk after Delete all", flac.isFile)
        }
    }

    @Test fun downloadedCollectionsCardsRenderAndNavigate() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("wave5-collections")
            val s1 = OfflineWave5Kit.song("c1", "One", album = "Made-up Album", albumId = "alb1")
            val s2 = OfflineWave5Kit.song("c2", "Two", album = "Made-up Album", albumId = "alb1")
            OfflineWave5Kit.seedDownload(data, s1, addedAt = 1)
            OfflineWave5Kit.seedDownload(data, s2, addedAt = 2)
            val downloads = OfflineWave5Kit.downloadsAt(data, scope).also { opened += it }
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads).also { opened += it }
            offline.pages.savePage("PLkept", OfflineWave5Kit.page("PLkept", "Kept list", listOf(s1, s2)))
            var navigated: Route? = null
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        DownloadsScreen(downloads, onPlaySongs = { _, _ -> }, onNavigate = { navigated = it })
                    }
                }
            }
            rule.waitUntil(5_000) { exists("downloads_collections") }
            rule.onNodeWithTag("downloads_collections_albums_header").assertExists()
            rule.onNodeWithTag("downloads_collections_playlists_header").assertExists()
            rule.onNodeWithTag("downloads_collection_album_alb1").performClick()
            rule.waitForIdle()
            assertEquals(Route.Album("alb1", "Made-up Album"), navigated)
            rule.onNodeWithTag("downloads_collection_playlist_PLkept").performClick()
            rule.waitForIdle()
            assertEquals(Route.PlaylistPage("PLkept", "Kept list"), navigated)
        }
    }

    @Test fun dedupHidesAlternativesExpandsAndPlayUsesDedupQueue() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("wave5-dedup")
            val s1 = OfflineWave5Kit.song("s1", "Same")
            val s1b = OfflineWave5Kit.song("s1b", "Same video", isVideo = true)
            val s2 = OfflineWave5Kit.song("s2", "Other")
            OfflineWave5Kit.seedDownload(data, s1, addedAt = 2)
            OfflineWave5Kit.seedDownload(data, s1b, addedAt = 1)
            OfflineWave5Kit.seedDownload(data, s2, addedAt = 0)
            val downloads = OfflineWave5Kit.downloadsAt(data, scope).also { opened += it }
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads).also { opened += it }
            val rep = Representative.select(listOf(Candidate("s1", false), Candidate("s1b", true)), setOf("s1", "s1b"))!!
            val alt = if (rep == "s1") "s1b" else "s1"
            val controller = TestDedupController(
                isEnabled = true, initialGroups = listOf(Grouping.Group("g1", setOf("s1", "s1b"))), outdated = true,
            )
            val played = ArrayList<Pair<List<String>, Int>>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline, LocalDedup provides controller) {
                        DownloadsScreen(
                            downloads,
                            onPlaySongs = { list, i -> played += list.map { it.id } to i },
                            onNavigate = {},
                        )
                    }
                }
            }
            rule.waitUntil(5_000) { exists(DownloadsTags.song(rep)) }
            assertFalse(exists(DownloadsTags.song(alt)))
            assertTrue(textExists(tr(R.string.dedup_index_outdated)))
            rule.onNodeWithTag("dedup_expand_g1").performClick()
            rule.waitForIdle()
            assertTrue(exists(DownloadsTags.song(alt)))
            rule.onNodeWithTag("dedup_alternative_$alt").assertExists()
            // An opened alternative plays its exact version in the full visible list.
            rule.onNodeWithTag(DownloadsTags.song(alt)).performClick()
            rule.waitForIdle()
            val visibleOrder = played.last().first
            assertTrue(visibleOrder.containsAll(listOf("s1", "s1b", "s2")))
            assertEquals(visibleOrder.indexOf(alt), played.last().second)
            // Play uses the deduplicated queue: no alternative.
            rule.onNodeWithTag(DownloadsTags.PLAY).performClick()
            rule.waitForIdle()
            assertFalse(alt in played.last().first)
            assertTrue(rep in played.last().first)
            // The sort menu's dedup toggle sets the DOWNLOADS override.
            rule.onNodeWithTag(DownloadsTags.SORT).performClick()
            rule.onNodeWithTag("collection_dedup_toggle").performClick()
            rule.waitForIdle()
            assertEquals(listOf(DedupScope.DOWNLOADS to false), controller.overrideCalls)
        }
    }

    @Test fun selectionBarAndPlayActionsWireCallbacks() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("wave5-selection")
            val s1 = OfflineWave5Kit.song("s1", "One")
            val s2 = OfflineWave5Kit.song("s2", "Two")
            OfflineWave5Kit.seedDownload(data, s1, addedAt = 2)
            OfflineWave5Kit.seedDownload(data, s2, addedAt = 1)
            val downloads = OfflineWave5Kit.downloadsAt(data, scope).also { opened += it }
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads).also { opened += it }
            val next = ArrayList<List<String>>()
            val queue = ArrayList<List<String>>()
            val played = ArrayList<List<String>>()
            val copied = ArrayList<String>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        DownloadsScreen(
                            downloads = downloads,
                            onPlaySongs = { list, _ -> played += list.map { it.id } },
                            onNavigate = {},
                            onPlayNextSongs = { list -> next += list.map { it.id } },
                            onAddToQueueSongs = { list -> queue += list.map { it.id } },
                            songActions = SongActions(enabled = true, signedIn = true, likedIds = setOf("s1")),
                            shareCopyText = { copied += it },
                        )
                    }
                }
            }
            rule.waitUntil(5_000) { exists(DownloadsTags.song("s1")) && exists(DownloadsTags.song("s2")) }
            rule.onNodeWithTag("selection_check_s1").performClick()
            rule.waitUntil(5_000) { exists("selection_bar") }
            rule.onNodeWithTag("selection_play_next").performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("s1")), next)
            assertFalse(exists("selection_bar"))

            rule.onNodeWithTag("selection_check_s2").performClick()
            rule.waitUntil(5_000) { exists("selection_bar") }
            rule.onNodeWithTag("selection_add_queue").performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("s2")), queue)

            // Selection share opens the ShareDialog with the picked songs; copy uses the sink.
            rule.onNodeWithTag("selection_check_s2").performClick()
            rule.waitUntil(5_000) { exists("selection_bar") }
            rule.onNodeWithTag("selection_share").performClick()
            rule.waitUntil(5_000) { exists("share_dialog") }
            rule.onNodeWithTag("share_copy_tracks").performClick()
            rule.waitForIdle()
            assertTrue(copied.any { it.contains("Two") })
            rule.onNodeWithTag("share_close").performClick()

            // Page Play actions play the deduplicated/filtered list.
            rule.onNodeWithTag(DownloadsTags.ACTIONS).performClick()
            rule.waitUntil(5_000) { exists("collection_menu_play") }
            rule.onNodeWithTag("collection_menu_play").performClick()
            rule.waitForIdle()
            assertTrue(played.isNotEmpty() && played.last().containsAll(listOf("s1", "s2")))
        }
    }

    @Test fun videoSectionShowsCountAndDeleteActionRemovesVideosOnly() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("wave5-videos")
            val v1 = OfflineWave5Kit.song("v1", "Made-up Video", isVideo = true)
            OfflineWave5Kit.seedDownload(data, v1, addedAt = 2)
            val pic = OfflineWave5Kit.seedVideo(data, v1, bytes = 4096)
            val downloads = OfflineWave5Kit.downloadsAt(data, scope).also { opened += it }
            val vd = VideoDownloads(data, OkHttpClient(), { null }, scope).also { opened += it }
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads, videoDownloads = vd).also { opened += it }
            assertEquals(DownloadState.DONE, vd.stateOf(v1.id))
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        DownloadsScreen(downloads, onPlaySongs = { _, _ -> }, onNavigate = {})
                    }
                }
            }
            rule.waitUntil(5_000) { exists(DownloadsTags.VIDEOS_HEADER) && exists(DownloadsTags.video("v1")) }
            rule.onNodeWithTag(DownloadsTags.VIDEOS_COUNT).assertExists()
            rule.onNodeWithTag(DownloadsTags.DELETE_VIDEOS).performClick()
            rule.waitUntil(5_000) { exists(DownloadsTags.DELETE_VIDEOS_YES) }
            rule.onNodeWithTag(DownloadsTags.DELETE_VIDEOS_YES).performClick()
            rule.waitUntil(5_000) { !exists(DownloadsTags.video("v1")) && !exists(DownloadsTags.DELETE_VIDEOS) }
            assertEquals(0, vd.completedCount)
            assertFalse(pic.isFile)
            // The song download stays.
            assertTrue(exists(DownloadsTags.song("v1")))
        }
    }
}
