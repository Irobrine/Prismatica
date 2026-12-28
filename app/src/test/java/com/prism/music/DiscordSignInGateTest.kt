package com.prism.music

import androidx.test.core.app.ApplicationProvider
import com.prism.music.playback.DiscordPresence
import com.prism.music.playback.DiscordSignInGate
import com.prism.music.playback.DiscordSignInGate.Verdict
import com.prism.music.ui.screens.DISCORD_FORGET_PAGE
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * I545 (#974): Discord's sign-in page closed by itself and ended at "Not connected". The page still held the old session
 * of a saved account, Prism took it for a new sign-in, and Discord refused it. Made-up tokens only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DiscordSignInGateTest {
    private val asked = mutableListOf<String>()

    private fun gate(answer: (String) -> Boolean?) = DiscordSignInGate { asked += it; answer(it) }

    @Test fun anOldSessionIsRefusedOnceAndTheNewOneSignsIn() = runBlocking {
        val gate = gate { it == "made-up-new" }
        assertEquals(Verdict.REFUSED, gate.offer("made-up-old"))
        // The page is read every second: the same one again neither closes it nor asks Discord again.
        assertEquals(Verdict.WAIT, gate.offer("made-up-old"))
        assertEquals(Verdict.WAIT, gate.offer("made-up-old"))
        assertEquals(Verdict.SIGN_IN, gate.offer("made-up-new"))
        assertEquals(listOf("made-up-old", "made-up-new"), asked)
    }

    @Test fun aGoodSessionSignsInAfterOneCheck() = runBlocking {
        assertEquals(Verdict.SIGN_IN, gate { true }.offer("made-up-good"))
        assertEquals(listOf("made-up-good"), asked)
    }

    @Test fun noAnswerSignsInAsBefore() = runBlocking {
        assertEquals(Verdict.SIGN_IN, gate { null }.offer("made-up-unsure"))
    }

    @Test fun oneSessionIsAskedAboutAtATime() = runBlocking {
        val answer = CompletableDeferred<Boolean>()
        val gate = DiscordSignInGate { asked += it; answer.await() }
        val first = async(start = CoroutineStart.UNDISPATCHED) { gate.offer("made-up-one") }
        assertEquals(Verdict.WAIT, gate.offer("made-up-one"))
        assertEquals(Verdict.WAIT, gate.offer("made-up-two"))
        answer.complete(true)
        assertEquals(Verdict.SIGN_IN, first.await())
        assertEquals(listOf("made-up-one"), asked)
    }

    private fun presence(apiBase: String) = DiscordPresence(
        ApplicationProvider.getApplicationContext<android.app.Application>(), OkHttpClient(), CoroutineScope(Dispatchers.IO),
        apiBase = apiBase, box = DiscordTokenSealTest.PlainBox,
    )

    /** What [DiscordPresence.accepts] makes of an answer with [code] and [body], from a server on this computer. */
    private fun answered(code: Int, body: String): Boolean? {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var seen: String? = null
        server.createContext("/users/@me") { x ->
            seen = x.requestHeaders.getFirst("Authorization") + " / " + x.requestHeaders.getFirst("User-Agent")
            val bytes = body.toByteArray()
            x.sendResponseHeaders(code, bytes.size.toLong())
            x.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val got = runBlocking { presence("http://127.0.0.1:${server.address.port}").accepts("made-up-token", "the page's browser") }
            assertEquals("sent as the page sends it", "made-up-token / the page's browser", seen)
            return got
        } finally {
            server.stop(0)
        }
    }

    @Test fun discordsAnswerIsReadRight() {
        assertEquals(true, answered(200, """{"id":"1"}"""))
        assertEquals(false, answered(401, """{"message": "401: Unauthorized", "code": 0}"""))
        assertEquals(false, answered(403, """{"message": "no", "code": 40002}"""))
        assertNull(answered(403, "<html>Blocked by your network</html>"))
        assertNull(answered(429, """{"message": "slow down"}"""))
        assertNull(answered(503, ""))
    }

    @Test fun offlineIsNoAnswer() {
        val port = ServerSocket(0).use { it.localPort }
        assertNull(runBlocking { presence("http://127.0.0.1:$port").accepts("made-up-token", null) })
    }

    /** The page leaves only through the gate, and a refusal clears discord.com's storage without touching cookies. */
    @Test fun theSignInPageAsksFirst() {
        val src = File("src/main/java/com/prism/music/ui/screens/LoginScreen.kt").readText()
        assertTrue("when (gate.offer(token))" in src)
        assertTrue("if (!token.isNullOrBlank()) finish(token)" !in src)
        assertTrue("localStorage.clear()" in DISCORD_FORGET_PAGE)
        assertTrue("cookie" !in DISCORD_FORGET_PAGE.lowercase())
        // Shorter than this counts as a page that came back empty.
        assertTrue(DISCORD_FORGET_PAGE.length - "<html></html>".length > 200)
    }
}
