package desktop.ui.offline

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.Strings
import com.prism.music.data.OfflineMode
import com.prism.music.data.prefs.AppSettings
import desktop.offline.KeptKind
import desktop.offline.LocalOffline
import desktop.offline.LocalTrack
import desktop.ui.components.SongActions
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Saved while playing screen: list/empty/info/play/shuffle/remove, cache eviction only. */
class SavedWhilePlayingUiTest {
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

    @Test fun savedWhilePlayingListsPlaysShufflesShowsInfoAndRemovesOnlyTheCacheFile() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("saved-ui")
            val cached = OfflineWave5Kit.song("c1", "Cached Song")
            val downloaded = OfflineWave5Kit.song("d1", "Downloaded Song")
            val cacheFile = OfflineWave5Kit.seedDownload(data, cached, bytes = 512, kind = KeptKind.CACHE)!!
            val downloadFile = OfflineWave5Kit.seedDownload(data, downloaded, bytes = 512, addedAt = 1)!!
            val downloads = OfflineWave5Kit.downloadsAt(data, scope).also { opened += it }
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads).also { opened += it }
            val played = ArrayList<Pair<List<String>, Int>>()
            val shuffled = ArrayList<List<String>>()
            val navigated = ArrayList<Route>()
            var backs = 0
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        SavedWhilePlayingScreen(
                            offline = offline,
                            onPlaySongs = { list, i -> played += list.map { it.id } to i },
                            onShuffleSongs = { list -> shuffled += list.map { it.id } },
                            onNavigate = { navigated += it },
                            onBack = { backs++ },
                            songActions = SongActions(enabled = true, signedIn = true, likedIds = emptySet()),
                        )
                    }
                }
            }
            rule.waitUntil(5_000) { exists(SavedWhilePlayingTags.song("c1")) }
            // Only cached songs are listed; downloaded songs stay in Downloads.
            assertFalse(exists(SavedWhilePlayingTags.song("d1")))
            rule.onNodeWithTag(SavedWhilePlayingTags.COUNT).assertExists()
            rule.onNodeWithTag(SavedWhilePlayingTags.TITLE).assertIsDisplayed()

            rule.onNodeWithTag(SavedWhilePlayingTags.INFO_TOGGLE).performClick()
            rule.waitForIdle()
            rule.onNodeWithTag(SavedWhilePlayingTags.INFO_TEXT).assertExists()
            rule.onNodeWithTag(SavedWhilePlayingTags.INFO_TOGGLE).performClick()
            rule.waitForIdle()
            assertFalse(exists(SavedWhilePlayingTags.INFO_TEXT))

            rule.onNodeWithTag(SavedWhilePlayingTags.PLAY).performClick()
            rule.waitForIdle()
            assertEquals(listOf("c1"), played.last().first)
            assertEquals(0, played.last().second)
            rule.onNodeWithTag(SavedWhilePlayingTags.SHUFFLE).performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("c1")), shuffled)

            rule.onNodeWithTag(SavedWhilePlayingTags.BACK).performClick()
            rule.waitForIdle()
            assertEquals(1, backs)

            // Remove lets go of the cache entry's file; a downloaded file is never touched.
            rule.onNodeWithTag(SavedWhilePlayingTags.remove("c1")).performClick()
            rule.waitUntil(5_000) { !exists(SavedWhilePlayingTags.song("c1")) }
            rule.waitUntil(5_000) { !cacheFile.exists() }
            assertFalse("c1" in downloads.cached.value)
            assertTrue("downloaded file stays", downloadFile.isFile)
            assertTrue(downloads.hasFile(downloaded.id))
            rule.waitUntil(5_000) { exists(SavedWhilePlayingTags.EMPTY) }
            rule.onNodeWithTag(SavedWhilePlayingTags.EMPTY).assertExists()
        }
    }

    @Test fun emptyStateAndLocalOfflineDefault() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("saved-empty")
            val downloads = OfflineWave5Kit.downloadsAt(data, scope).also { opened += it }
            val offline = OfflineWave5Kit.offlineAt(data, scope, downloads).also { opened += it }
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        SavedWhilePlayingScreen()
                    }
                }
            }
            rule.waitUntil(5_000) { exists(SavedWhilePlayingTags.EMPTY) }
            rule.onNodeWithTag(SavedWhilePlayingTags.EMPTY).assertIsDisplayed()
            assertFalse(exists(SavedWhilePlayingTags.PLAY))
            assertFalse(exists(SavedWhilePlayingTags.SHUFFLE))
            assertFalse(exists(SavedWhilePlayingTags.BACK))
        }
    }
}
