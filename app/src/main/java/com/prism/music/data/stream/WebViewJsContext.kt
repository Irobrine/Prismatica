package com.prism.music.data.stream

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.prism.music.R
import com.prism.music.core.CoreLog
import com.prism.music.tr
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * A [JsContext] in an empty page of a WebView nobody sees, for a device whose WebView has no JavaScript sandbox, or whose
 * maker numbers it another way so that androidx.javascriptengine takes it for too old (I515, GitHub #968: Amazon's
 * WebView 152 on a Fire TV has version code 62018832, the library wants 511200000 or more; every song that needed the
 * account was skipped there). The page has no address, loads nothing and can't leave: only the solver's scripts run in it,
 * in WebView's own closed-off process, as in the sandbox.
 */
internal class WebViewJsContext private constructor(private val main: Handler) : JsContext {
    internal var page: WebView? = null
        private set
    private val loaded = CompletableFuture<Unit>()
    /** What's being waited for, to be told when the page's process ends. */
    private val waiting: MutableSet<CompletableFuture<*>> = ConcurrentHashMap.newKeySet()
    @Volatile private var gone = false

    /** On the main thread. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun start(context: Context) {
        if (gone) return
        val web = WebView(context)
        page = web
        web.settings.apply {
            javaScriptEnabled = true
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) { loaded.complete(Unit) }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (request.url.scheme.let { it == "http" || it == "https" }) WebResourceResponse("text/plain", "utf-8", ByteArray(0).inputStream()) else null

            // Answered with true: left to WebView, the whole app would be ended along with the page.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                end(JsContextGoneException("Player JS failed: the page's process ended"))
                return true
            }
        }
        web.loadDataWithBaseURL(null, "<!DOCTYPE html><html><body></body></html>", "text/html", "utf-8", null)
    }

    /** Lets the page go, on the main thread; whoever still waits for it hears [why]. */
    private fun end(why: IOException) {
        gone = true
        page?.let { runCatching { it.destroy() } }
        page = null
        loaded.completeExceptionally(why)
        waiting.toList().forEach { it.completeExceptionally(why) }
    }

    override fun evaluate(script: String, timeoutS: Long, large: Boolean): String {
        if (gone) throw JsContextGoneException("Player JS failed: the page is gone")
        val answer = CompletableFuture<String?>()
        waiting += answer
        try {
            val asked = pageScript(script)
            main.post {
                val web = page
                if (web == null) answer.completeExceptionally(JsContextGoneException("Player JS failed: the page is gone"))
                else runCatching { web.evaluateJavascript(asked) { answer.complete(it) } }.onFailure { answer.completeExceptionally(it) }
            }
            return pageAnswer(await(answer, timeoutS))
        } finally {
            waiting -= answer
        }
    }

    override fun close() {
        gone = true
        main.post { end(JsContextGoneException("Player JS failed: the page is gone")) }
    }

    companion object {
        /** How long the page may take to be there: WebView's first start on a slow TV takes seconds. */
        private const val START_TIMEOUT_S = 30L

        private const val PROBE_TIMEOUT_S = 15L

        /** The newest writing EJS uses (`??=`, since Chromium 85). */
        private const val NEW_ENOUGH = """(function(){try{return Function("var a = null; a ??= 'yes'; return a")()}catch(e){return "no"}})()"""

        /** A page ready for scripts. Blocking, never on the main thread. Throws [StreamException] where there's no WebView, or one too old. */
        fun open(context: Context): WebViewJsContext {
            val main = Handler(Looper.getMainLooper())
            val cx = WebViewJsContext(main)
            main.post {
                try {
                    cx.start(context.applicationContext)
                } catch (e: Throwable) {
                    // Android throws its own MissingWebViewPackageException, and some makers' versions an Error.
                    CoreLog.w("PlayerJsSolver", "No WebView to run the player in: $e")
                    cx.loaded.completeExceptionally(StreamException(tr(R.string.update_webview_to_play), e))
                }
            }
            try {
                await(cx.loaded, START_TIMEOUT_S)
                // A WebView older than Chromium 85, August 2020 (Android 11's own is 83), can't read EJS at all: there the listener is told what helps.
                if (cx.evaluate(NEW_ENOUGH, PROBE_TIMEOUT_S) != "yes") throw StreamException(tr(R.string.update_webview_to_play))
            } catch (e: Exception) {
                cx.close()
                throw e
            }
            return cx
        }

        private fun <T> await(future: CompletableFuture<T>, timeoutS: Long): T = try {
            future.get(timeoutS, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause as? IOException ?: e.cause as? StreamException ?: IOException("Player JS failed: ${e.cause?.message}", e.cause)
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            throw IOException("Player JS failed: $e", e)
        }

        /**
         * [script] so that its result, or what it threw, comes back as JSON: a page answers "null" for a script that
         * threw. Run as the page's own (an indirect eval), so what it defines stays for the next one.
         */
        internal fun pageScript(script: String): String =
            "(function(){try{return JSON.stringify({v:String((0,eval)(${JsonPrimitive(script)}))})}" +
                "catch(e){return JSON.stringify({e:String((e&&e.stack)||e).slice(0,2000)})}})()"

        /** What [pageScript] brought back, which the page hands over as JSON once more. */
        internal fun pageAnswer(raw: String?): String {
            val text = raw?.let { runCatching { Json.parseToJsonElement(it).jsonPrimitive.contentOrNull }.getOrNull() }
                ?: throw IOException("Player JS failed: the page gave no answer")
            val out = Json.parseToJsonElement(text) as JsonObject
            out["e"]?.jsonPrimitive?.contentOrNull?.let { throw JsScriptException("Player JS failed: $it") }
            return out["v"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }
    }
}
