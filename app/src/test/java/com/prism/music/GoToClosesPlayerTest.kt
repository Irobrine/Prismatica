package com.prism.music

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.Routes
import com.prism.music.ui.components.SongActionsSheet
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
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
 * Navigating via any "Go to …" action (such as from the queue's [SongActionsSheet] inside the player) always closes
 * the player, including when the target page is already the current route underneath the player.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h2000dp-xhdpi", application = android.app.Application::class)
class GoToClosesPlayerTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val container by made

    @After fun close() = made.closeAfterTest()

    private val song = Song(
        id = "yt1",
        title = "Track",
        artists = listOf(ArtistRef("The Artist", id = "UCartist1")),
        album = AlbumRef("The Album", id = "MPREb_album1"),
        durationSec = 180,
    )

    private val episode = Song(
        id = "ep1",
        title = "Episode 1",
        artists = listOf(ArtistRef("The Show")),
        durationSec = 600,
        isEpisode = true,
        podcastId = "MPSP_show1",
    )

    private fun showSheet(
        item: Song,
        startDestination: String = "home",
        onClosePlayer: () -> Unit,
        onRoute: (String) -> Unit,
    ) {
        compose.setContent {
            val controller = rememberNavController()
            val nav = Navigator(controller, openPlayer = {}, closePlayer = onClosePlayer)
            CompositionLocalProvider(LocalContainer provides container, LocalNavigator provides nav) {
                PrismTheme(AppSettings(), artworkColor = null) {
                    NavHost(controller, startDestination = startDestination) {
                        composable("home") { Text("Home") }
                        composable("artist/{id}", listOf(navArgument("id") { type = NavType.StringType })) {
                            val id = it.arguments?.getString("id").orEmpty()
                            onRoute(Routes.artist(id))
                            Text("Artist:$id")
                        }
                        composable("album/{id}", listOf(navArgument("id") { type = NavType.StringType })) {
                            val id = it.arguments?.getString("id").orEmpty()
                            onRoute(Routes.album(id))
                            Text("Album:$id")
                        }
                        composable("podcast/{id}", listOf(navArgument("id") { type = NavType.StringType })) {
                            val id = it.arguments?.getString("id").orEmpty()
                            onRoute(Routes.podcast(id))
                            Text("Podcast:$id")
                        }
                    }
                    SongActionsSheet(item) {}
                }
            }
        }
        compose.waitForIdle()
    }

    @Test fun goToArtistFromSongActionsSheetClosesPlayer() {
        var closed = 0
        var navigated: String? = null
        showSheet(song, onClosePlayer = { closed++ }, onRoute = { navigated = it })
        compose.onNodeWithText(tr(R.string.go_to, "The Artist"), useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals("closing the player runs on Go to artist", 1, closed)
        assertEquals(Routes.artist("UCartist1"), navigated)
    }

    @Test fun goToAlbumFromSongActionsSheetClosesPlayer() {
        var closed = 0
        var navigated: String? = null
        showSheet(song, onClosePlayer = { closed++ }, onRoute = { navigated = it })
        compose.onNodeWithText(tr(R.string.go_to_album), useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals("closing the player runs on Go to album", 1, closed)
        assertEquals(Routes.album("MPREb_album1"), navigated)
    }

    @Test fun goToPodcastFromSongActionsSheetClosesPlayer() {
        var closed = 0
        var navigated: String? = null
        showSheet(episode, onClosePlayer = { closed++ }, onRoute = { navigated = it })
        compose.onNodeWithText(tr(R.string.go_to_podcast), useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals("closing the player runs on Go to podcast", 1, closed)
        assertEquals(Routes.podcast("MPSP_show1"), navigated)
    }

    @Test fun goToSameRouteStillClosesPlayer() {
        var closed = 0
        lateinit var nav: Navigator
        compose.setContent {
            val controller = rememberNavController()
            nav = Navigator(controller, openPlayer = {}, closePlayer = { closed++ })
            NavHost(controller, startDestination = "home") {
                composable("home") { Text("Home") }
                composable("artist/{id}", listOf(navArgument("id") { type = NavType.StringType })) { Text("Artist") }
            }
        }
        compose.waitForIdle()
        compose.runOnUiThread { nav.go(Routes.artist("UCartist1")) }
        compose.waitForIdle()
        assertEquals(1, closed)
        // Tapping "Go to <artist>" again while already on that artist's page underneath the player still closes it.
        compose.runOnUiThread { nav.go(Routes.artist("UCartist1")) }
        compose.waitForIdle()
        assertTrue("closePlayer is called even when already on the target route", closed == 2)
    }
}
