package com.prism.music

import android.net.Uri
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.flow.first
import androidx.compose.ui.test.performClick
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.prism.music.data.local.LocalMusic
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.Routes
import com.prism.music.ui.components.SongActionsSheet
import com.prism.music.ui.screens.localAlbumRoute
import com.prism.music.ui.screens.localArtistRoute
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A file on the phone has the same way to its album and artist as a YouTube song, and the rest of its menu's
 * actions that make sense on the phone: Radio (Prism's own) and leaving it out of the listener's taste.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h2000dp-xhdpi", application = android.app.Application::class)
class LocalSongMenuTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val container by made

    @org.junit.After fun close() = made.closeAfterTest()

    private val song = Song(
        id = "local:7", title = "On the phone", artists = listOf(ArtistRef("The Band")),
        album = AlbumRef("An Album"), durationSec = 200,
    )

    private fun showMenu() {
        container.localMusic.putTracksForTests(
            listOf(
                LocalMusic.Track(
                    song, Uri.parse("content://media/external/audio/media/7"), albumId = 3L,
                    trackNumber = 1, year = 2020, addedAt = 1L, mime = "audio/mpeg", size = 1L,
                ),
            ),
        )
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            CompositionLocalProvider(LocalContainer provides container, LocalNavigator provides nav) {
                PrismTheme(AppSettings(), artworkColor = null) { SongActionsSheet(song) {} }
            }
        }
        compose.waitForIdle()
    }

    @Test fun aFilesMenuOpensItsAlbumAndArtistInLocalFiles() {
        showMenu()
        compose.onNodeWithText("Go to album", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Go to The Band", useUnmergedTree = true).assertExists()
    }

    @Test fun aFilesAlbumAndArtistRouteToTheirLocalPages() {
        showMenu()
        assertEquals("local-album/id%3A3", localAlbumRoute(container, song))
        assertEquals("local-artist/the%20band", localArtistRoute(container, song))
    }

    @Test fun aFileHasRadiosTasteAndTheRestThatWorksOnThePhone() {
        showMenu()
        compose.onNodeWithText("Radio", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Leave out of my taste", useUnmergedTree = true).assertExists()
        // Downloading a file or asking YouTube about it still isn't offered.
        compose.onNodeWithText("Download", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Song credits", useUnmergedTree = true).assertDoesNotExist()
    }

    /** A song row's menu follows Edit this menu's Local files tab: its pins are tiles, its hidden actions go under More. */
    @Test fun aFilesRowMenuFollowsTheLocalFilesTab() {
        container.settings.setMenuTiles(listOf(com.prism.music.data.prefs.MenuAction.ARTIST), local = true)
        container.settings.setMenuShown(com.prism.music.data.prefs.MenuAction.EDIT_METADATA, false, local = true)
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(5_000) {
                container.settings.flow.first { p ->
                    p.view.parts.localMenuTiles == listOf(com.prism.music.data.prefs.MenuAction.ARTIST) &&
                        com.prism.music.data.prefs.MenuAction.EDIT_METADATA in p.view.parts.localMenuHidden
                }
            }
        }
        showMenu()
        // Play next and Add to queue lead; then the pinned artist, once (a tile, not a row too).
        compose.onNodeWithText(tr(R.string.play_next), useUnmergedTree = true).assertExists()
        assertEquals(1, compose.onAllNodesWithText("Go to The Band", useUnmergedTree = true).fetchSemanticsNodes().size)
        // Radio isn't pinned on this tab any more: a row now, still there.
        compose.onNodeWithText("Radio", useUnmergedTree = true).assertExists()
        // Hidden: under More until it's opened.
        compose.onNodeWithText(tr(R.string.edit_metadata), useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText(tr(R.string.more), useUnmergedTree = true).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(tr(R.string.edit_metadata), useUnmergedTree = true).assertExists()
        container.settings.resetMenu()
    }

    /** The menu's routes, as the app registers them, carry a local album's or artist's key to its page. */
    private fun showRoute(route: String) {
        compose.setContent {
            val controller = rememberNavController()
            NavHost(controller, startDestination = "start") {
                composable("start") { Button(onClick = { controller.navigate(route) }) { Text("go") } }
                composable("local-album/{key}", listOf(navArgument("key") { type = NavType.StringType })) {
                    Text("album:${it.arguments?.getString("key")}")
                }
                composable("local-artist/{key}", listOf(navArgument("key") { type = NavType.StringType })) {
                    Text("artist:${it.arguments?.getString("key")}")
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("go").performClick()
        compose.waitForIdle()
    }

    @Test fun aFilesAlbumPageKeepsTheKey() {
        showRoute(Routes.localAlbum("id:3"))
        compose.onNodeWithText("album:id:3").assertExists()
    }

    @Test fun aFilesArtistPageKeepsTheName() {
        showRoute(Routes.localArtist("the band"))
        compose.onNodeWithText("artist:the band").assertExists()
    }
}
