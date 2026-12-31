package desktop.ui.state

import com.prism.music.Strings
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.NavTab
import com.prism.music.ui.theme.BackdropScreen
import desktop.player.QueueSource
import desktop.ui.albumSource
import desktop.ui.artistSource
import desktop.ui.chrome.isTabSelected
import desktop.ui.librarySource
import desktop.ui.playlistSource
import desktop.ui.shared.backdropScreenOf
import desktop.ui.tapSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The new Wave 5 routes have backdrop, sidebar-selection and onboarding rules that don't fall through. */
class ShellRoutesTest {
    @Test
    fun newRoutesMapToTheRightBackdrops() {
        assertEquals(BackdropScreen.HOME, backdropScreenOf(Route.NewReleases))
        assertEquals(BackdropScreen.HOME, backdropScreenOf(Route.GenrePlaylists()))
        assertEquals(BackdropScreen.SEARCH, backdropScreenOf(Route.Moods))
        assertEquals(BackdropScreen.SEARCH, backdropScreenOf(Route.Feed))
        assertEquals(BackdropScreen.LIBRARY, backdropScreenOf(Route.Folder("f1", "Trip")))
        assertEquals(BackdropScreen.LIBRARY, backdropScreenOf(Route.SavedWhilePlaying))
        assertEquals(BackdropScreen.SETTINGS, backdropScreenOf(Route.PrismAccount(false)))
        assertEquals(BackdropScreen.SETTINGS, backdropScreenOf(Route.PickArtists(false)))
        assertEquals(BackdropScreen.SETTINGS, backdropScreenOf(Route.Exclusions))
        assertEquals(BackdropScreen.SETTINGS, backdropScreenOf(Route.SoundProof))
        assertEquals(BackdropScreen.SETTINGS, backdropScreenOf(Route.Setup))
        assertEquals(BackdropScreen.SETTINGS, backdropScreenOf(Route.Welcome))
        // Routes that draw their own page colours still return null explicitly.
        assertNull(backdropScreenOf(Route.Album("a")))
        assertNull(backdropScreenOf(Route.Artist("a")))
        assertNull(backdropScreenOf(Route.PlaylistPage("p")))
        assertNull(backdropScreenOf(Route.Mix("m")))
        // Every route is handled without throwing.
        val all = listOf(
            Route.Home, Route.Explore, Route.Library, Route.Replay, Route.Uploads, Route.Search("q"),
            Route.Album("a"), Route.Artist("a"), Route.PlaylistPage("p"), Route.Mood("m"), Route.Mix("x"),
            Route.Podcasts, Route.Podcast("p"), Route.SmartPlaylist("s"), Route.TagPage("t"), Route.About,
            Route.SignIn, Route.Settings(), Route.Blend, Route.BlendDetail("w"), Route.Guide, Route.Downloads,
            Route.LocalFiles, Route.Folder("f"), Route.Moods, Route.SavedWhilePlaying, Route.PrismAccount(),
            Route.Setup, Route.Welcome, Route.PickArtists(), Route.Exclusions, Route.Feed, Route.NewReleases,
            Route.GenrePlaylists(), Route.SoundProof,
        )
        all.forEach { backdropScreenOf(it) }
    }

    @Test
    fun sidebarSelectionCoversNewRoutes() {
        assertTrue(isTabSelected(NavTab.HOME, Route.NewReleases))
        assertTrue(isTabSelected(NavTab.HOME, Route.GenrePlaylists()))
        assertTrue(isTabSelected(NavTab.SEARCH, Route.Moods))
        assertTrue(isTabSelected(NavTab.SEARCH, Route.Feed))
        assertTrue(isTabSelected(NavTab.LIBRARY, Route.Folder("f")))
        assertTrue(isTabSelected(NavTab.LIBRARY, Route.SavedWhilePlaying))
        assertTrue(isTabSelected(NavTab.SETTINGS, Route.SoundProof))
        assertTrue(isTabSelected(NavTab.SETTINGS, Route.Exclusions))
        assertTrue(isTabSelected(NavTab.SETTINGS, Route.PrismAccount(onboarding = false)))
        assertTrue(isTabSelected(NavTab.SETTINGS, Route.PickArtists(onboarding = false)))
        // Onboarding pages don't select a sidebar tab.
        assertFalse(isTabSelected(NavTab.SETTINGS, Route.PrismAccount(onboarding = true)))
        assertFalse(isTabSelected(NavTab.SETTINGS, Route.PickArtists(onboarding = true)))
        assertFalse(isTabSelected(NavTab.HOME, Route.Feed))
    }

    @Test
    fun queueSourcesCarryTheirTitlesAndSeeds() {
        Strings.withLanguage("en") {
            assertEquals(QueueSource.Kind.ALBUM, albumSource("a1", "Signals").kind)
            assertEquals("Signals", albumSource("a1", "Signals").title)
            assertEquals("a1", albumSource("a1", "Signals").originId)
            assertEquals(QueueSource.Kind.PLAYLIST, playlistSource("p1", "Trip").kind)
            assertEquals("Trip", playlistSource("p1", "Trip").title)
            assertEquals("p1", playlistSource("p1", "Trip").originId)
            assertEquals(QueueSource.Kind.OTHER, artistSource("ar1", "Lumen Bay").kind)
            assertEquals("Lumen Bay", artistSource("ar1", "Lumen Bay").title)
            assertEquals(QueueSource.Kind.LIBRARY, librarySource().kind)
            assertEquals("Library", librarySource().title)
            val single = tapSource(listOf(Song("s1", "One")))
            assertEquals(QueueSource.Kind.SINGLE, single.kind)
            assertEquals("s1", single.id)
            assertEquals("s1", single.seedId)
            assertEquals("Autoplay", single.title)
            val list = playlistSource("p1", "Trip")
            assertEquals(list, tapSource(listOf(Song("s1", "One"), Song("s2", "Two")), list))
        }
    }

    @Test
    fun onboardingRoutesAreRecognised() {
        assertTrue(Route.Setup.isOnboardingRoute())
        assertTrue(Route.Welcome.isOnboardingRoute())
        assertTrue(Route.PrismAccount(onboarding = true).isOnboardingRoute())
        assertTrue(Route.PickArtists(onboarding = true).isOnboardingRoute())
        assertFalse(Route.PrismAccount(onboarding = false).isOnboardingRoute())
        assertFalse(Route.PickArtists(onboarding = false).isOnboardingRoute())
        assertFalse(Route.Home.isOnboardingRoute())
        // Settings defaults don't need a stored desktop route name.
        val s = AppSettings()
        assertEquals("setup", desktop.app.DesktopFirstRun.SETUP_ROUTE)
        assertEquals("welcome", desktop.app.DesktopFirstRun.WELCOME_ROUTE)
        assertFalse(s.onboarded)
    }
}
