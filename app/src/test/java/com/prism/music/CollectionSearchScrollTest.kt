package com.prism.music

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import com.prism.music.data.SongsFrom
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.CollectionContent
import com.prism.music.ui.screens.CollectionType
import com.prism.music.ui.screens.LiveCollection
import com.prism.music.ui.screens.SongsFromSheet
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 1.8.9 Batch C Compose UI tests:
 * - I78: tapping a playlist's search box scrolls it to the top of the screen.
 * - I97 (#666): SongsFromSheet with stale ids shows none picked and saves count 0.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi", application = android.app.Application::class)
class CollectionSearchScrollTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val container by made

    @After fun close() = made.closeAfterTest()

    @Test
    fun tappingPlaylistSearchMovesItToTheTop() {
        val songs = (1..40).map { Song("vid%08d".format(it), "Song $it") }
        val page = CollectionPage("PLtest", CollectionKind.PLAYLIST, "My Playlist", "40 songs", thumbnail = null, songs = songs)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val live = LiveCollection(page, scope, null)
        try {
            compose.setContent {
                val nav = Navigator(rememberNavController(), openPlayer = {})
                CompositionLocalProvider(LocalContainer provides container, LocalNavigator provides nav) {
                    PrismTheme(AppSettings(), artworkColor = null) {
                        CollectionContent(CollectionType.PLAYLIST, live, initialGenre = null, bottomPadding = 0.dp) {}
                    }
                }
            }
            compose.waitForIdle()
            val beforeTop = compose.onNodeWithTag("collectionSearch", useUnmergedTree = true).getBoundsInRoot().top
            compose.onNodeWithTag("collectionSearch", useUnmergedTree = true).performClick()
            compose.waitForIdle()
            val afterTop = compose.onNodeWithTag("collectionSearch", useUnmergedTree = true).getBoundsInRoot().top
            assertTrue("search box moved up toward the top (before=$beforeTop, after=$afterTop)", afterTop < beforeTop)
            assertTrue("search box sits near the top bar (after=$afterTop)", afterTop <= 140.dp)
        } finally {
            scope.cancel()
        }
    }

    /** Offline, as a test's phone is to begin with, no song of a playlist plays. Before the container is made. */
    private fun goOnline() {
        val cm = RuntimeEnvironment.getApplication().getSystemService(android.net.ConnectivityManager::class.java)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        org.robolectric.Shadows.shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        org.robolectric.Shadows.shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        assertTrue(container.network.isOnline())
    }

    /** I517 (#952): a song found by typing in a playlist's search box plays on into the playlist, not only the matches. */
    @Test
    fun aSongFoundBySearchPlaysOnIntoThePlaylist() {
        goOnline()
        val songs = listOf("Amber", "Blue", "Coral", "Blue Sky", "Dune").mapIndexed { i, t -> Song("vid%08d".format(i), t) }
        val page = CollectionPage("PLtest", CollectionKind.PLAYLIST, "My Playlist", "5 songs", thumbnail = null, songs = songs)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        player.setShuffleOrder(com.prism.music.playback.HistoryShuffleOrder(IntArray(0)) { player.currentMediaItemIndex })
        container.player.testPlayer = player
        try {
            compose.setContent {
                val nav = Navigator(rememberNavController(), openPlayer = {})
                CompositionLocalProvider(LocalContainer provides container, LocalNavigator provides nav) {
                    PrismTheme(AppSettings(), artworkColor = null) {
                        CollectionContent(CollectionType.PLAYLIST, LiveCollection(page, scope, null), initialGenre = null, bottomPadding = 0.dp) {}
                    }
                }
            }
            compose.waitForIdle()
            compose.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput("sky")
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Coral").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithText("Blue Sky").performClick()
            compose.waitUntil(5_000) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); player.mediaItemCount > 0 }
            assertEquals(songs.map { it.id }, (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId })
            assertEquals("the song tapped is the one that plays", "vid00000003", player.currentMediaItem?.mediaId)
            // 1.9.2's check: the keyboard stayed up over the player.
            compose.onNode(androidx.compose.ui.test.hasSetTextAction()).assertIsNotFocused()
        } finally {
            container.player.testPlayer = null
            player.release()
            scope.cancel()
        }
    }

    /** I519 (#954): the downloads row changes from day to day, and holds still within one. */
    @Test
    fun theUnplayedDownloadsRowChangesEveryDay() {
        val songs = (1..200).map { Song("vid%08d".format(it), "Song $it") }
        val row = { day: Long, of: List<Song> -> com.prism.music.ui.screens.OwnSections.ofToday(of, day).map { it.id } }
        val monday = row(20_000, songs)
        assertEquals(40, monday.toSet().size)
        assertEquals("the same all day", monday, row(20_000, songs))
        assertEquals("one played leaves the others where they are", monday.drop(1), row(20_000, songs.filter { it.id != monday[0] }).take(39))
        assertTrue("another day, other songs", row(20_001, songs).count { it in monday } < 20)
        assertEquals("a short list shows whole", 3, row(20_001, songs.take(3)).size)
    }

    @Test
    fun songsFromPickerWithStaleIdsSavesZeroPickedPlaylists() {
        val stale = SongsFrom(liked = true, playlists = listOf("PLgone1", "PLgone2", "PLgone3", "PLgone4"))
        val playlists = listOf(PlaylistItem("PLreal1", "Gym", "", null), PlaylistItem("PLreal2", "Road", "", null))
        var saved: SongsFrom? = null
        compose.setContent {
            PrismTheme(AppSettings(), artworkColor = null) {
                SongsFromSheet(stale, playlists, onDismiss = {}) { saved = it }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("fromDone", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(SongsFrom(liked = true, playlists = emptyList()), saved)
    }
}
