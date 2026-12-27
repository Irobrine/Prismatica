package com.prism.music

import com.prism.music.core.CoreLog
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.innertube.YouTubeRefusedException
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AccountSettings
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * I346: YouTube refuses an internet connection's searches after a number of them. How many requests a search costs, what
 * is asked while they are refused, and what the diagnostics say then. A fake HTTP layer: no network.
 */
class SearchRequestsI346Test {
    private var saved = "SAVED_VISITOR"
    private inner class Account : AccountSettings {
        override val cookie = ""
        override val authUser = 0
        override val visitorData get() = saved
        override val dataSyncId = ""
        override val contentCountry = ""
        override val isLoggedIn = false
    }

    private var refusing = false
    private var time = 1_000L
    private var searches = 0
    private val visitors = mutableListOf<String?>()
    private val lines = java.util.Collections.synchronizedList(mutableListOf<String>())

    private val song = """{"responseContext":{"visitorData":"GIVEN_VISITOR"},"contents":{"musicResponsiveListItemRenderer":{
        "playlistItemData":{"videoId":"s0000000001"},"flexColumns":[
        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Made Up"}]}}},
        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Nobody"}]}}}]}}}"""
    private val sorry = "<html><head><title>Sorry...</title></head><body>unusual traffic, IP address: 203.0.113.7</body></html>"

    private val api = InnerTube(OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val req = chain.request()
        val search = req.url.encodedPath.endsWith("/youtubei/v1/search")
        if (search) synchronized(visitors) { searches++; visitors += req.header("X-Goog-Visitor-Id") }
        val no = search && refusing
        val text = when { no -> sorry; search -> song; else -> """{"INNERTUBE_CLIENT_VERSION":"1.1"}""" }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (no) 403 else 200).message("fake")
            .body(text.toResponseBody((if (no) "text/html" else "application/json").toMediaType())).build()
    }).build(), { Account() }, saveVisitorData = { saved = it }).also { it.clock = { time } }
    private val ytm = YouTubeMusic(api)

    init {
        CoreLog.sink = object : CoreLog.Sink {
            override fun info(tag: String, message: String) {}
            override fun warn(tag: String, message: String, error: Throwable?) {}
            override fun diag(area: String, line: String) { lines += "[$area] $line" }
        }
    }

    @After fun close() { CoreLog.sink = null }

    private suspend fun isRefused(block: suspend () -> Unit) = assertTrue(runCatching { block() }.exceptionOrNull() is YouTubeRefusedException)

    @Test fun aSearchIsAskedOnceHoweverOftenItsLookedAt() = runBlocking {
        ytm.searchTop("mira")
        assertEquals("the page's card and six kinds", 7, searches)
        ytm.searchTop("mira") // back on Search
        ytm.search("mira", SearchFilter.SONGS) // the Songs tab
        assertEquals(7, searches)
        time += YouTubeMusic.KEPT_ANSWER_MS
        ytm.search("mira", SearchFilter.SONGS)
        assertEquals("not for longer than a few minutes", 8, searches)
    }

    @Test fun theTvAndTheCarLeaveOutStreams() = runBlocking {
        ytm.searchTop("mira", live = false)
        assertEquals(6, searches)
    }

    /** Try again, while it lasts, sends one request and not seven. */
    @Test fun afterARefusalOneGoesFirst() = runBlocking {
        refusing = true
        isRefused { ytm.searchTop("mira") }
        val first = searches
        time += 60 * 60_000L // however long after
        isRefused { ytm.searchTop("mira") }
        assertEquals(first + 1, searches)
        refusing = false
        assertEquals("Made Up", ytm.searchTop("mira").sections.first().second.first().title)
        assertEquals("that one counts as the page's card", first + 1 + 7, searches)
    }

    @Test fun aVideoNobodyAskedForIsntSearchedForMeanwhile() = runBlocking {
        val song = Song("s0000000009", "Made Up", listOf(ArtistRef("Nobody")))
        refusing = true
        isRefused { ytm.search("mira", SearchFilter.SONGS) }
        val before = searches
        isRefused { ytm.findMusicVideo(song, byItself = true) }
        isRefused { ytm.otherMusicVideos(song, emptySet()) { false } }
        assertEquals(before, searches)
        isRefused { ytm.findMusicVideo(song) }
        assertEquals("a tap is tried", before + 1, searches)
    }

    @Test fun refusedAgainItWaitsLonger() = runBlocking {
        refusing = true
        suspend fun ask() = isRefused { ytm.search("mira", SearchFilter.SONGS) }
        ask()
        for (minutes in listOf(2, 4, 8, 16, 16)) {
            time += minutes * 60_000L - 1
            assertNotNull("$minutes min", api.refusal("search"))
            time += 1
            assertNull("$minutes min", api.refusal("search"))
            ask()
        }
        refusing = false
        time += 60_000L
        ytm.search("mira", SearchFilter.SONGS)
        refusing = true
        isRefused { ytm.search("other", SearchFilter.SONGS) }
        time += InnerTube.REFUSED_WAIT_MS
        assertNull("from the start after a good answer", api.refusal("search"))
    }

    /** YouTube's page came without a visitor id: each request went out as another nobody. */
    @Test fun withoutAVisitorTheOneYouTubeGivesIsUsed() = runBlocking {
        saved = ""
        ytm.search("one", SearchFilter.SONGS)
        ytm.search("two", SearchFilter.SONGS)
        assertEquals(listOf(null, "GIVEN_VISITOR"), visitors)
        assertEquals("kept for the next start", "GIVEN_VISITOR", saved)
    }

    @Test fun aKnownVisitorStays() = runBlocking {
        repeat(2) { ytm.search("n$it", SearchFilter.SONGS) }
        assertEquals(listOf<String?>("SAVED_VISITOR", "SAVED_VISITOR"), visitors)
        assertEquals("SAVED_VISITOR", saved)
    }

    /** One listener's log says how much was asked before the refusal, and nothing private. */
    @Test fun theLogSaysWhatWasAskedBefore() = runBlocking {
        ytm.searchTop("mira")
        refusing = true
        isRefused { ytm.search("other", SearchFilter.SONGS) }
        val said = lines.single { "refusing" in it }
        assertTrue(said, "HTTP 403, its own page" in said && "without the account" in said && "a visitor id" in said && "client 67" in said)
        assertTrue(said, "search 8 / 8 / 8" in said)
        assertTrue(said, listOf("SAVED_VISITOR", "203.0.113.7", "mira", "other").none { it in said })
        refusing = false
        time += 300_000L
        ytm.search("again", SearchFilter.SONGS)
        assertTrue(lines.toString(), lines.any { "search answered again, 300 s after the first refusal" in it })
    }
}
