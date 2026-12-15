package com.prism.music

import com.prism.music.data.db.LyricsDao
import com.prism.music.data.db.LyricsEntity
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.lyrics.LyricsRepository
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LyricsSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * A download's lyrics ([LyricsRepository.download]) ask the word-by-word sources with a head start each instead of one
 * after another. What's chosen, and what's saved, stays what asking in turn gave: a later source that answered sooner
 * isn't used while an earlier one has karaoke, and its answer isn't saved either.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LyricsPassDownloadTest {
    private val song = Song("lyricsPass01", "Test Song", listOf(ArtistRef("Test Artist")), durationSec = 60)
    private val texts = listOf(
        "I walked along the river", "the lights were coming on", "and every window glowing", "was singing me a song",
        "so take me where the night goes", "and leave the day behind", "I'll follow every heartbeat", "until the end of time",
    )

    /** Word-timed TTML (each word its own length), a line every 4 s from 10 s. */
    private fun ttml(): String {
        fun s(ms: Long) = "%d.%03d".format(ms / 1000, ms % 1000)
        val ps = texts.mapIndexed { i, t ->
            val start = 10_000L + i * 4_000L
            var at = start
            val ws = t.split(" ").mapIndexed { j, w -> Triple(at, at + 180 + j * 40, w).also { at += 230 + j * 40 } }
            "<p begin=\"${s(start)}\" end=\"${s(at)}\">" + ws.joinToString(" ") { (a, b, w) -> "<span begin=\"${s(a)}\" end=\"${s(b)}\">$w</span>" } + "</p>"
        }.joinToString("")
        return "<tt xmlns=\"http://www.w3.org/ns/ttml\" itunes:timing=\"Word\"><body><div>$ps</div></body></tt>"
    }

    private val appleBody = buildJsonObject { put("ttml", ttml()) }.toString()
    private val unisonBody = buildJsonObject { put("success", true); putJsonObject("data") { put("lyrics", ttml()) } }.toString()

    /** Answers by host: how long it takes, and its body (null: 404). Every host asked is noted. */
    private class Fake(private val routes: Map<String, Pair<Long, String?>>) : Interceptor {
        val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun intercept(chain: Interceptor.Chain): Response {
            val host = chain.request().url.host
            asked += host
            val (ms, body) = routes[host] ?: (0L to null)
            if (ms > 0) Thread.sleep(ms)
            return Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (body == null) 404 else 200).message(if (body == null) "Not Found" else "OK")
                .body((body ?: "").toResponseBody("application/json".toMediaType())).build()
        }
    }

    private class Rows : LyricsDao {
        val rows = ConcurrentHashMap<String, LyricsEntity>()
        override suspend fun get(songId: String, source: String) = rows["$songId|$source"]
        override suspend fun put(e: LyricsEntity) { rows["${e.songId}|${e.source}"] = e }
        override suspend fun clearMisses() {}
        override suspend fun allFor(songId: String) = rows.values.filter { it.songId == songId && it.content.isNotEmpty() }
    }

    private fun repo(fake: Fake, dao: Rows): LyricsRepository {
        val settings = AppSettings(lyrics = com.prism.music.data.prefs.LyricsPrefs(order = listOf(LyricsSource.APPLE, LyricsSource.UNISON)))
        val http = OkHttpClient.Builder().addInterceptor(fake).build()
        return LyricsRepository(http, dao, YouTubeMusic(InnerTube(OkHttpClient(), { settings })), { settings })
    }

    @Test
    fun anEarlierSourcesKaraokeWinsAndALaterAnswerIsNotSaved() = runBlocking {
        // Apple is slow (past the head start), so Unison is asked as well and answers first.
        val fake = Fake(mapOf("api.betterlyrics.org" to (2_000L to appleBody), "unison.boidu.dev" to (0L to unisonBody)))
        val dao = Rows()
        val got = repo(fake, dao).download(song)
        assertEquals(LyricsSource.APPLE, got?.source)
        assertTrue(got!!.wordSynced)
        assertTrue("Unison was asked while Apple was slow: ${fake.asked}", "unison.boidu.dev" in fake.asked)
        assertNotNull(dao.rows["${song.id}|APPLE"])
        // Asking in turn would never have got to Unison: nothing of its answer is kept.
        assertNull(dao.rows["${song.id}|UNISON"])
    }

    @Test
    fun aLaterSourceIsUsedWhenTheEarlierOnesHaveNothing() = runBlocking {
        // Apple has nothing (both its hosts say so, one slowly); Unison has karaoke.
        val fake = Fake(mapOf("api.betterlyrics.org" to (1_500L to null), "unison.boidu.dev" to (0L to unisonBody)))
        val dao = Rows()
        val got = repo(fake, dao).download(song)
        assertEquals(LyricsSource.UNISON, got?.source)
        // Both saved, as asking in turn saved them: Apple's "not found", and Unison's lyrics.
        assertEquals("", dao.rows["${song.id}|APPLE"]?.content)
        assertTrue(dao.rows["${song.id}|UNISON"]?.content.orEmpty().contains("<tt"))
    }
}
