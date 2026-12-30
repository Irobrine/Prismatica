package com.prism.music

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.prism.music.ui.components.SearchBackHandler
import com.prism.music.ui.screens.LibTab
import com.prism.music.ui.screens.LibraryPillBackHandler
import com.prism.music.ui.screens.libraryStartPage
import com.prism.music.ui.screens.visibleLibraryTabs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class LibraryAndRootBackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test fun libraryBackGoesToDefaultPillBeforeFallingThrough() {
        val tabs = visibleLibraryTabs(emptySet(), hasTags = false)
        val defaultPage = libraryStartPage(tabs, LibTab.PLAYLISTS.name)
        lateinit var pager: PagerState
        lateinit var scope: CoroutineScope
        var fallbackCalls = 0

        compose.setContent {
            BackHandler { fallbackCalls++ }
            pager = rememberPagerState(initialPage = defaultPage) { tabs.size }
            scope = rememberCoroutineScope()
            LibraryPillBackHandler(pager, defaultPage, reduceMotion = true)
            HorizontalPager(pager, Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize()) }
        }
        compose.waitForIdle()

        compose.runOnUiThread { scope.launch { pager.scrollToPage(2) } }
        compose.waitForIdle()
        assertEquals(2, pager.currentPage)

        // First back returns to default pill (Playlists = 0), without hitting fallback.
        back()
        assertEquals(0, pager.currentPage)
        assertEquals(0, fallbackCalls)

        // Already on default pill: next back falls through.
        back()
        assertEquals(0, pager.currentPage)
        assertEquals(1, fallbackCalls)
    }

    @Test fun libraryBackUsesConfiguredDefaultPill() {
        val tabs = visibleLibraryTabs(emptySet(), hasTags = false)
        val defaultPage = libraryStartPage(tabs, LibTab.ALBUMS.name)
        assertEquals(2, defaultPage)
        lateinit var pager: PagerState
        lateinit var scope: CoroutineScope
        var fallbackCalls = 0

        compose.setContent {
            BackHandler { fallbackCalls++ }
            pager = rememberPagerState(initialPage = defaultPage) { tabs.size }
            scope = rememberCoroutineScope()
            LibraryPillBackHandler(pager, defaultPage, reduceMotion = true)
            HorizontalPager(pager, Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize()) }
        }
        compose.waitForIdle()

        // Switch away to Playlists (0).
        compose.runOnUiThread { scope.launch { pager.scrollToPage(0) } }
        compose.waitForIdle()
        assertEquals(0, pager.currentPage)

        // First back returns to configured default pill (Albums = 2).
        back()
        assertEquals(2, pager.currentPage)
        assertEquals(0, fallbackCalls)

        // Second back falls through.
        back()
        assertEquals(2, pager.currentPage)
        assertEquals(1, fallbackCalls)
    }

    @Test fun searchBackStillRunsBeforeLibraryPillBack() {
        val tabs = visibleLibraryTabs(emptySet(), hasTags = false)
        val defaultPage = libraryStartPage(tabs, LibTab.PLAYLISTS.name)
        lateinit var pager: PagerState
        lateinit var scope: CoroutineScope
        var songQuery by mutableStateOf("needle")
        var fallbackCalls = 0

        compose.setContent {
            BackHandler { fallbackCalls++ }
            pager = rememberPagerState(initialPage = 1) { tabs.size }
            scope = rememberCoroutineScope()
            LibraryPillBackHandler(pager, defaultPage, reduceMotion = true)
            HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
                SearchBackHandler(songQuery, focused = false, enabled = pager.currentPage == page && page == 1) {
                    songQuery = ""
                }
                Box(Modifier.fillMaxSize())
            }
        }
        compose.waitForIdle()
        assertEquals(1, pager.currentPage)

        // 1st back clears unfocused search on Songs without leaving Songs.
        back()
        assertEquals("", songQuery)
        assertEquals(1, pager.currentPage)
        assertEquals(0, fallbackCalls)

        // 2nd back returns to default pill (Playlists = 0).
        back()
        assertEquals(0, pager.currentPage)
        assertEquals(0, fallbackCalls)

        // 3rd back falls through.
        back()
        assertEquals(1, fallbackCalls)
    }

    @Test fun rootBackHandlerWithNavHostPopsLibraryThenNeverExitsApp() {
        val tabs = visibleLibraryTabs(emptySet(), hasTags = false)
        val defaultPage = libraryStartPage(tabs, LibTab.PLAYLISTS.name)
        lateinit var nav: NavHostController
        lateinit var pager: PagerState
        lateinit var scope: CoroutineScope

        compose.setContent {
            BackHandler(enabled = true) {}
            nav = rememberNavController()
            NavHost(nav, startDestination = "home") {
                composable("home") { Box(Modifier.fillMaxSize()) }
                composable("library") {
                    pager = rememberPagerState(initialPage = defaultPage) { tabs.size }
                    scope = rememberCoroutineScope()
                    LibraryPillBackHandler(pager, defaultPage, reduceMotion = true)
                    HorizontalPager(pager, Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize()) }
                }
            }
        }
        compose.waitForIdle()

        // Navigate to Library and switch to Artists pill (3).
        compose.runOnUiThread { nav.navigate("library") }
        compose.waitForIdle()
        compose.runOnUiThread { scope.launch { pager.scrollToPage(3) } }
        compose.waitForIdle()
        assertEquals("library", nav.currentDestination?.route)
        assertEquals(3, pager.currentPage)

        // 1st back: returns to default pill (0), stays on Library.
        back()
        assertEquals("library", nav.currentDestination?.route)
        assertEquals(0, pager.currentPage)
        assertFalse(compose.activity.isFinishing)

        // 2nd back: pops Library back to Home.
        back()
        assertEquals("home", nav.currentDestination?.route)
        assertFalse(compose.activity.isFinishing)

        // 3rd back at root: stays on Home and never exits the app.
        back()
        assertEquals("home", nav.currentDestination?.route)
        assertFalse(compose.activity.isFinishing)
    }
}
