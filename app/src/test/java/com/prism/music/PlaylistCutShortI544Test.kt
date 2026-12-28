package com.prism.music

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.CollectionContent
import com.prism.music.ui.screens.CollectionType
import com.prism.music.ui.screens.LiveCollection
import com.prism.music.ui.screens.playlistTotal
import com.prism.music.ui.theme.PrismTheme
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * I544 (#976): a playlist of 3,694 songs stopped at 666 without a word after one page failed twice. A page that fails is
 * asked for again after 1, 3 and 8 s; still failing, the page says how far it got and Try again goes on from there.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi", application = android.app.Application::class)
class PlaylistCutShortI544Test {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val container by made

    @org.junit.After fun close() = made.closeAfterTest()

    private fun song(i: Int) = Song("vid%08d".format(i), "Song $i")

    /** Pages 2 to 9, one song each; [fails] says whether this ask of page 7 fails. */
    private inner class Pages(var fails: (Int) -> Boolean) {
        val asked = mutableListOf<Int>()
        val times = mutableListOf<Long>()
        var clock: () -> Long = { 0L }
        val load: suspend (String) -> YouTubeMusic.PlaylistChunk = { token ->
            val n = token.toInt()
            asked += n
            if (n == 7) {
                times += clock()
                if (fails(asked.count { it == 7 })) throw IOException("refused")
            }
            YouTubeMusic.PlaylistChunk(listOf(song(n)), if (n < 9) "${n + 1}" else null, emptyMap())
        }
    }

    private val first = CollectionPage("PLlong", CollectionKind.PLAYLIST, "Long", "", "3,694 songs", thumbnail = null, songs = listOf(song(1)), continuation = "2")
    private val whole = (1..9).map { song(it).id }

    @Test
    fun aPageThatFailsTwiceIsAskedForAgainAndTheListEndsWhole() = runTest {
        val pages = Pages { it <= 2 }.also { it.clock = { currentTime } }
        val live = LiveCollection(first, CoroutineScope(StandardTestDispatcher(testScheduler)), pages.load)
        advanceUntilIdle()
        assertEquals(whole, live.songs.value.map { it.id })
        assertFalse(live.stalled.value)
        assertFalse(live.cutShort)
        assertEquals("after 1 s, then 3 s", listOf(1_000L, 3_000L), pages.times.zipWithNext { a, b -> b - a })
    }

    @Test
    fun failingThroughoutStopsAfterFourTriesAndTryAgainGoesOnFromThere() = runTest {
        var broken = true
        val pages = Pages { broken }.also { it.clock = { currentTime } }
        val live = LiveCollection(first, CoroutineScope(StandardTestDispatcher(testScheduler)), pages.load)
        advanceUntilIdle()
        assertTrue(live.stalled.value)
        assertTrue(live.cutShort)
        assertFalse(live.loadingMore.value)
        assertEquals("songs loaded stay", whole.take(6), live.songs.value.map { it.id })
        assertEquals(listOf(1_000L, 3_000L, 8_000L), pages.times.zipWithNext { a, b -> b - a })
        assertEquals(listOf(2, 3, 4, 5, 6, 7, 7, 7, 7), pages.asked)

        broken = false
        pages.asked.clear()
        live.tryAgain()
        live.tryAgain()
        advanceUntilIdle()
        assertEquals("from page 7 on, once each", listOf(7, 8, 9), pages.asked)
        assertEquals(whole, live.songs.value.map { it.id })
        assertFalse(live.stalled.value)
        assertFalse(live.cutShort)
    }

    @Test
    fun offlineAsksOnceMoreAndNoFurther() = runTest {
        val pages = Pages { true }
        val live = LiveCollection(first, CoroutineScope(StandardTestDispatcher(testScheduler)), pages.load, online = { false })
        advanceUntilIdle()
        assertEquals(2, pages.asked.count { it == 7 })
        assertTrue(live.stalled.value)
    }

    @Test
    fun aPageLeftIsNotAskedForAgainUnlessAQueueWaitsForIt() = runTest {
        val left = Pages { true }
        val gone = LiveCollection(first, CoroutineScope(StandardTestDispatcher(testScheduler)), left.load)
        gone.onScreen = false
        advanceUntilIdle()
        assertEquals(1, left.asked.count { it == 7 })

        val played = Pages { it <= 2 }
        val queued = LiveCollection(first, CoroutineScope(StandardTestDispatcher(testScheduler)), played.load)
        queued.restAfter(queued.songs.value)
        queued.onScreen = false
        advanceUntilIdle()
        assertEquals(whole, queued.songs.value.map { it.id })
        assertNull(queued.restAfter(queued.songs.value))
    }

    @Test
    fun theSongCountIsReadInAnyLanguage() {
        assertEquals(3694, playlistTotal("3,694 songs • 10+ hours"))
        assertEquals(3694, playlistTotal("1.2M views • 3,694 songs • 2 days, 3 hours"))
        assertEquals(3694, playlistTotal("3.694 Titel · 3 Stunden, 12 Minuten"))
        assertEquals(12, playlistTotal("12 songs"))
        assertNull(playlistTotal(""))
    }

    @Test
    fun thePageSaysHowFarItGotAndOffersTryAgain() {
        goOnline()
        var broken = true
        val pages = Pages { broken }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val live = LiveCollection(first, scope, pages.load, retryDelayMs = 0L)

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
            compose.onNodeWithTag("cutShort").assertExists()
            compose.onNodeWithText("6 of 3694 songs").assertExists()
            broken = false
            compose.onNodeWithText("Try again").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("cutShort").assertDoesNotExist()
            assertEquals(whole, live.songs.value.map { it.id })
        } finally {

            scope.cancel()
        }
    }

    private fun goOnline() {
        val cm = RuntimeEnvironment.getApplication().getSystemService(android.net.ConnectivityManager::class.java)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        org.robolectric.Shadows.shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        org.robolectric.Shadows.shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        assertTrue(container.network.isOnline())
    }
}
