package desktop.ui.offline

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.OfflineMode
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import desktop.offline.LocalLibrary
import desktop.offline.LocalOffline
import desktop.offline.LocalTrack
import desktop.offline.LosslessSync
import desktop.offline.VideoDownloads
import desktop.offline.DownloadState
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

/** Download actions: stand-ins/keptAs in list and row menus, lossless hide/unhide + save lyrics, and video download/remove. */
class DownloadActionsWave5UiTest {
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

    @Test fun standInCountsVideoRowDownloadedInListButtonAndSongMenu() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("actions-standin")
            val video = OfflineWave5Kit.song("vid1", "Made-up video", isVideo = true)
            val audio = OfflineWave5Kit.song("aud1", "Made-up song")
            OfflineWave5Kit.seedDownload(data, audio, addedAt = 1)
            OfflineWave5Kit.writeStandIns(data, mapOf(video.id to audio.id))
            val downloads = OfflineWave5Kit.downloadsAt(data, scope).also { opened += it }
            assertEquals(mapOf(video.id to audio.id), downloads.standIns.value)
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads).also { opened += it }
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        Column {
                            DownloadListButton(listOf(video), null, "list_download")
                            DownloadMenuItem(video) {}
                            DownloadSkipMenuItem(video) {}
                        }
                    }
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag("list_download").assertExists()
            assertTrue(textExists(tr(R.string.remove_downloads)))
            rule.onNodeWithTag("song_menu_download").assertExists()
            assertTrue(textExists(tr(R.string.remove_download)))
            // Skip follows the stand-in too.
            rule.onNodeWithTag("song_menu_skip").performClick()
            rule.waitForIdle()
            assertTrue(video.id in downloads.skips.value)
            rule.onNodeWithTag("song_menu_skip").performClick()
            rule.waitForIdle()
            assertTrue(downloads.skips.value.isEmpty())

            // Removing the video row removes its stand-in song's download.
            rule.onNodeWithTag("song_menu_download").performClick()
            rule.waitUntil(5_000) { downloads.downloads.value.isEmpty() }
            rule.waitForIdle()
            assertTrue(textExists(tr(R.string.download)))
        }
    }

    @Test fun losslessSongMenuSavesLyricsAndHidesUnhidesWithoutDeletingTheFile() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("actions-lossless")
            val flac = File(data, "tune.flac").apply { writeBytes(ByteArray(128) { 4 }) }
            val track = LocalTrack(
                path = flac.path, size = flac.length(), modified = 1_700_000_000L, title = "Made-up Tune",
                artist = "Nobody Real", durationMs = 4_000, mime = "audio/flac", lossless = true,
                sampleRate = 44_100, kbps = 900,
            )
            val local = LocalLibrary(data, scope, watch = false).also { opened += it }
            val settings = AppSettings(lossless = true, losslessLocal = true)
            val downloads = OfflineWave5Kit.downloadsAt(data, scope).also { opened += it }
            val sync = LosslessSync(
                data, local, { settings }, scope, downloads = downloads, tracksOf = { listOf(track) },
            ).also { opened += it }
            val song = OfflineWave5Kit.song("sync1", "Made-up Tune")
            sync.lookUpFor = { song }
            runBlocking { sync.sync() }
            assertTrue(song.id in sync.songs.value)
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads, losslessSync = sync).also { opened += it }
            rule.setContent {
                PrismDesktopTheme(settings = settings) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        Column { DownloadMenuItem(song) {} }
                    }
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag("song_menu_lyrics_into_file").assertExists()
            rule.onNodeWithTag("song_menu_download").performClick()
            rule.waitUntil(5_000) { song.id !in sync.songs.value && downloads.downloads.value[song.id] == null }
            assertTrue("the user's file is never deleted", flac.isFile)
            rule.waitForIdle()
            // Downloading it again unhides it without fetching.
            rule.onNodeWithTag("song_menu_download").performClick()
            rule.waitUntil(5_000) { song.id in sync.songs.value && downloads.downloads.value[song.id]?.lossless == true }
            assertTrue(flac.isFile)
        }
    }

    @Test fun videoDownloadMenuItemRemovesASavedVideo() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("actions-video")
            val v1 = OfflineWave5Kit.song("vid1", "Made-up Video", isVideo = true)
            val pic = OfflineWave5Kit.seedVideo(data, v1, bytes = 4096)
            val downloads = OfflineWave5Kit.downloadsAt(data, scope).also { opened += it }
            val vd = VideoDownloads(data, OkHttpClient(), { null }, scope).also { opened += it }
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads, videoDownloads = vd).also { opened += it }
            assertEquals(DownloadState.DONE, vd.stateOf(v1.id))
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        Column { DownloadMenuItem(v1) {} }
                    }
                }
            }
            rule.waitUntil(5_000) { exists("song_menu_download_video") }
            assertTrue(textExists(tr(R.string.remove_downloaded_video)))
            rule.onNodeWithTag("song_menu_download_video").performClick()
            rule.waitUntil(5_000) { vd.completedCount == 0 && vd.stateOf(v1.id) == null }
            assertFalse(pic.isFile)
        }
    }
}
