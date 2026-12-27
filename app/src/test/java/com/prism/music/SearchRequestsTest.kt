package com.prism.music

import android.app.Application
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.prism.music.data.AccountList
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.screens.LibraryScreen
import com.prism.music.ui.screens.SearchScreen
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

/** A YouTube that counts searches: [answer] is what each gets, null for Google's own "Sorry..." page. No network. */
internal class CountingNet(private val answer: () -> String?) {
    private val searched = AtomicInteger()
    private val suggested = AtomicInteger()
    val searches get() = searched.get()
    val suggestions get() = suggested.get()

    val interceptor = Interceptor { chain ->
        val req = chain.request()
        val path = req.url.encodedPath
        val search = path.endsWith("/youtubei/v1/search")
        if (search) searched.incrementAndGet()
        if (path.endsWith("get_search_suggestions")) suggested.incrementAndGet()
        val text = when { search -> answer(); path.contains("/youtubei/") -> "{}"; else -> "<html></html>" }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (text == null) 403 else 200).message("fake")
            .body((text ?: SORRY).toResponseBody((if (text == null) "text/html" else "application/json").toMediaType())).build()
    }

    companion object {
        private const val SORRY = "<html><head><title>Sorry...</title></head><body>unusual traffic from your computer network</body></html>"
        val SONGS = """{"contents":{"x":[${PlaylistEditsTest.row("s0000000001")}]}}"""
    }
}

/**
 * I346: YouTube refuses an internet connection's searches after a number of them, and Prism Music asked for seven at each
 * pause of the typing, though the results only show once it's over.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h800dp", application = Application::class)
@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
class SearchRequestsTest : WidePagesHarness() {
    private val net = CountingNet { CountingNet.SONGS }.also { TestHooks.network = it.interceptor }

    @After fun off() { TestHooks.network = null }

    /** Until [ok], with the clock moving and the main thread getting its turn (what was read elsewhere comes back there). */
    private fun soon(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!ok()) {
            org.junit.Assert.assertTrue("never: $what (${net.suggestions} suggestions, ${net.searches} searches)", System.currentTimeMillis() < end)
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            Thread.sleep(50)
        }
    }

    /** Offline, as a test's phone is to begin with, Search opens on "On this phone" and asks YouTube nothing. */
    private fun online() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        org.robolectric.Shadows.shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        org.robolectric.Shadows.shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        org.junit.Assert.assertTrue(c.network.isOnline())
    }

    /** A hardware keyboard's Enter searches as the on-screen key does. */
    @Test fun enterOnAKeyboardSearches() {
        online()
        show { SearchScreen(0.dp) }
        compose.onNode(hasSetTextAction()).performTextInput("mira")
        soon("suggestions") { net.suggestions > 0 }
        compose.onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        soon("the search and its kinds") { net.searches >= 7 }
        soon("the results") { compose.onAllNodes(hasText("Song s0000000001")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun typingSearchesOnceItsSent() {
        online()
        show { SearchScreen(0.dp) }
        listOf("m", "i", "r", "a").forEachIndexed { i, letter ->
            compose.onNode(hasSetTextAction()).performTextInput(letter)
            // Each letter's own ask before the next: the first also reads the listener's artists, slowly on a busy
            // computer, and a letter typed meanwhile takes its place.
            soon("suggestions for letter ${i + 1}") { net.suggestions > i }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        Thread.sleep(300)
        assertEquals("searches while typing", 0, net.searches)
        assertEquals("one ask for suggestions a letter", 4, net.suggestions)
        compose.onNode(hasSetTextAction()).performImeAction()
        soon("the search and its kinds") { net.searches >= 7 }
        soon("the results") { compose.onAllNodes(hasText("Song s0000000001")).fetchSemanticsNodes().isNotEmpty() }
        Thread.sleep(500)
        assertEquals("one search: the page's card, and each kind once", 7, net.searches)
        // The Songs chip shows what was just asked for.
        compose.onAllNodes(hasText(tr(R.string.songs)))[0].performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        Thread.sleep(300)
        assertEquals(7, net.searches)
    }

    /** I493: signed in, with albums that couldn't be read, the tab said "Nothing here yet". */
    @Test fun aLibraryThatCouldntBeReadSaysWhy() {
        c.library.unread.value = mapOf(AccountList.ALBUMS to "Couldn't read it")
        val albums = AppSettings(cookie = "SAPISID=made-up; __Secure-3PAPISID=made-up").let { it.copy(library = it.library.copy(startTab = "ALBUMS")) }
        show(settings = albums) { LibraryScreen(0.dp) }
        waitForText("Couldn't read it")
        waitForText(tr(R.string.try_again))
    }
}
