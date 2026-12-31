package desktop.ui.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.tr
import desktop.offline.DesktopDownloads
import desktop.offline.DesktopNetwork
import desktop.offline.FileFetcher
import desktop.offline.LocalOffline
import desktop.offline.Offline
import desktop.offline.OfflineCovers
import desktop.offline.SongSource
import desktop.player.PlayerState
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.screens.FullPlayerView
import desktop.ui.state.FullPlayerTab
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Full player's ⋯ menu: Download / Remove download for non-local downloadable songs, absent for local/feed/live. */
@OptIn(ExperimentalTestApi::class)
class PlayerDownloadActionUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private val opened = ArrayList<AutoCloseable>()

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    private fun song(id: String, title: String = "Made-up $id") =
        Song(id, title, listOf(ArtistRef("Nobody Real", null)), durationSec = 120)

    private fun newOffline(): Pair<DesktopDownloads, Offline> {
        val data: File = tmp.newFolder("dl")
        val downloads = DesktopDownloads(
            data,
            FileFetcher(OkHttpClient(), SongSource { _, _ -> error("no network in this test") }, retryPausesMs = listOf(10)),
            scope,
        ).also { opened += it }
        downloads.holdOffline(true)
        val offline = Offline(
            downloads,
            DesktopNetwork(scope, probe = { false }, initialOffline = true),
            OfflineCovers(File(data, "covers"), OkHttpClient()),
            scope = scope,
            dataDir = data,
        ).also { opened += it }
        return downloads to offline
    }

    private fun show(song: Song, offline: Offline) {
        val s = AppSettings().copy(themeMode = ThemeMode.DARK)
        val state = PlayerState(
            queue = listOf(song), index = 0, playing = false, positionMs = 0, durationMs = 200_000L, volume = 0f,
        )
        rule.setContent {
            CompositionLocalProvider(
                LocalDesktopImageLoader provides PlayerTestKit.imageLoader(),
                LocalOffline provides offline,
            ) {
                PrismDesktopTheme(settings = s, systemDark = true) {
                    FullPlayerView(
                        state = state, liked = false, activeTab = FullPlayerTab.UP_NEXT, onSelectTab = {}, onClose = {},
                        onToggleLike = {}, onToggleShuffle = {}, onPrevious = {}, onTogglePlay = {}, onNext = {},
                        onSeek = {}, onSkipTo = {}, onRemoveAt = {}, onMove = { _, _ -> },
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun exists(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitUntil(what: String, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!check() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(what, check())
    }

    @Test fun playerMenuDownloadsAndRemovesTheCurrentSong() {
        Strings.withLanguage("en") {
            val (downloads, offline) = newOffline()
            val current = song("dl-player-song")
            show(current, offline)
            rule.onNodeWithTag("full_player_menu").performClick()
            rule.waitForIdle()
            assertTrue(exists("player_menu_tile_download"))
            rule.onNodeWithTag("player_menu_tile_download", useUnmergedTree = true).performClick()
            waitUntil("download queued") { current.id in downloads.downloads.value }
            rule.waitForIdle()
            rule.onNodeWithTag("full_player_menu").performClick()
            rule.waitForIdle()
            rule.waitUntil(5_000) {
                rule.onAllNodesWithText(tr(R.string.remove_download), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithTag("player_menu_tile_download", useUnmergedTree = true).assertExists()
            // The action's word follows the state: Remove download once it's here or on its way.
            rule.onNodeWithTag("player_menu_tile_download", useUnmergedTree = true).performClick()
            waitUntil("download removed") { current.id !in downloads.downloads.value }
        }
    }

    @Test fun localFilesHaveNoDownloadInThePlayerMenu() {
        Strings.withLanguage("en") {
            val (_, offline) = newOffline()
            show(song("local:1"), offline)
            rule.onNodeWithTag("full_player_menu").performClick()
            rule.waitForIdle()
            assertFalse(exists("player_menu_tile_download"))
            assertFalse(exists("player_menu_download"))
        }
    }

    @Test fun feedEpisodesLiveStreamsHaveNoDownloadInThePlayerMenu() {
        Strings.withLanguage("en") {
            val (_, offline) = newOffline()
            show(song("rss:ep1").copy(isEpisode = true), offline)
            rule.onNodeWithTag("full_player_menu").performClick()
            rule.waitForIdle()
            assertFalse(exists("player_menu_tile_download"))
            assertFalse(exists("player_menu_download"))
        }
    }

    @Test fun liveStreamsHaveNoDownloadInThePlayerMenu() {
        Strings.withLanguage("en") {
            val (_, offline) = newOffline()
            show(song("live-station").copy(isLive = true), offline)
            rule.onNodeWithTag("full_player_menu").performClick()
            rule.waitForIdle()
            assertFalse(exists("player_menu_tile_download"))
            assertFalse(exists("player_menu_download"))
        }
    }
}
