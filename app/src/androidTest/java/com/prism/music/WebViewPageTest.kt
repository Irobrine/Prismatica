package com.prism.music

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.prism.music.data.stream.AndroidJsEngine
import com.prism.music.data.stream.JsContextGoneException
import com.prism.music.data.stream.JsScriptException
import com.prism.music.data.stream.PlayerJsSolver
import com.prism.music.data.stream.WebViewJsContext
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * I515 (GitHub #968): on a Fire TV the library takes Amazon's WebView for one without a JavaScript sandbox, so every song
 * that needed the account was skipped. There a page of WebView itself runs the player; here it's asked for outright.
 */
class WebViewPageTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun engine() = AndroidJsEngine(context, sandboxHere = { false })

    private fun webView() = android.webkit.WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.')?.toIntOrNull() ?: 0

    /** Android 11's own WebView (83) can't read the solver's scripts: said as what helps, not as a broken song. */
    @Test fun aWebViewTooOldSaysWhatHelps() {
        assumeTrue(webView() in 1..84)
        val e = assertThrows(com.prism.music.data.stream.StreamException::class.java) { engine().open() }
        assertEquals("Update Android System WebView to play this song", e.message)
    }

    private fun onMain(block: () -> Unit) {
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { block(); done.countDown() }
        assertTrue(done.await(10, TimeUnit.SECONDS))
    }

    @Test fun whatOneScriptDefinesTheNextOneUses() {
        assumeTrue(webView() >= 85)
        val cx = engine().open()
        try {
            assertEquals("42", cx.evaluate("var six = 6; function by(n) { return six * n; } '' + by(7)", 15))
            assertEquals("48", cx.evaluate("'' + by(8)", 15))
            assertEquals("quotes, lines and other letters", "\"a\"\n\u2028 é 日", cx.evaluate("'\"a\"\\n\\u2028 é 日'", 15))
            val long = "x".repeat(4_000_000)
            assertEquals("a script and an answer of 4 MB", long, cx.evaluate("'$long'", 30, large = true))
        } finally { cx.close() }
    }

    @Test fun aScriptThatThrowsLeavesThePageGood() {
        assumeTrue(webView() >= 85)
        val cx = engine().open()
        try {
            val e = assertThrows(JsScriptException::class.java) { cx.evaluate("null.nothing", 15) }
            assertTrue(e.message!!, "TypeError" in e.message!!)
            assertEquals("1", cx.evaluate("'1'", 15))
        } finally { cx.close() }
    }

    @Test fun thePageLoadsNothingAndCantLeave() {
        assumeTrue(webView() >= 85)
        val cx = engine().open()
        try {
            cx.evaluate("var stays = 'here'; var got = ''; var i = new Image(); i.onerror = function () { got = 'nothing' }; i.src = 'https://www.youtube.com/favicon.ico'; location.href = 'https://www.youtube.com/'; ''", 15)
            SystemClock.sleep(3_000)
            assertEquals("here, nothing", cx.evaluate("stays + ', ' + got", 15))
        } finally { cx.close() }
    }

    /** Android ends the page's process when it wants the memory: the app goes on, and the next page works. */
    @Test fun aPageWhoseProcessEndsSaysSoAndTheAppGoesOn() {
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        assumeTrue(webView() >= 85)
        val cx = engine().open() as WebViewJsContext
        assertEquals("1", cx.evaluate("'1'", 15))
        onMain { cx.page!!.webViewRenderProcess!!.terminate() }
        assertThrows(JsContextGoneException::class.java) { cx.evaluate("while (true) {}", 15) }
        assertThrows(JsContextGoneException::class.java) { cx.evaluate("'1'", 15) }
        cx.close()
        val next = engine().open()
        try { assertEquals("2", next.evaluate("'2'", 15)) } finally { next.close() }
    }

    /** YouTube's player today gives the same answers in the page as in the sandbox. */
    @Live @Test fun thePlayerAnswersAsInTheSandbox() {
        assumeTrue(webView() >= 85)
        val http = OkHttpClient()
        val sig = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".repeat(2).take(106)
        val sandbox = PlayerJsSolver(http, AndroidJsEngine(context))
        val page = PlayerJsSolver(http, engine())
        try {
            val id = sandbox.currentPlayer().first
            val asked = sandbox.solve(id, sig, "ZdZIqFPQK-Ty8wId")
            val t = SystemClock.elapsedRealtime()
            assertEquals(asked, page.solve(id, sig, "ZdZIqFPQK-Ty8wId"))
            val first = SystemClock.elapsedRealtime() - t
            page.solve(id, sig, "ZdZIqFPQK-Ty8wJd")
            Log.i("PrismPage", "in a page: first $first ms, next ${SystemClock.elapsedRealtime() - t - first} ms")
            assertNotEquals(sig, asked.first)
        } finally { sandbox.close(); page.close() }
    }
}
