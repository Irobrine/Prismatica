package com.prism.music

import com.prism.music.data.stream.JsScriptException
import com.prism.music.data.stream.WebViewJsContext
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** I515: what a WebView page hands back for a script ([WebViewJsContext]); the page itself is WebViewPageTest's, on a device. */
class WebViewJsAnswerTest {
    /** As WebView hands a script's string result over: JSON of the JSON the script made. */
    private fun handed(json: String) = JsonPrimitive(json).toString()

    @Test fun aResultComesBackAsItWas() {
        assertEquals("ok", WebViewJsContext.pageAnswer(handed("""{"v":"ok"}""")))
        assertEquals("a \"b\"\n\\", WebViewJsContext.pageAnswer(handed("""{"v":"a \"b\"\n\\"}""")))
        assertEquals("", WebViewJsContext.pageAnswer(handed("""{"v":""}""")))
    }

    @Test fun whatAScriptThrewIsAScriptsFailure() {
        val e = assertThrows(JsScriptException::class.java) { WebViewJsContext.pageAnswer(handed("""{"e":"TypeError: x is not a function"}""")) }
        assertEquals("Player JS failed: TypeError: x is not a function", e.message)
    }

    @Test fun noAnswerIsAPlainFailure() {
        for (none in listOf(null, "null", "", "{")) {
            val e = assertThrows(IOException::class.java) { WebViewJsContext.pageAnswer(none) }
            assertTrue("$none", e !is JsScriptException)
        }
    }

    @Test fun theScriptGoesInAsOneText() {
        val asked = WebViewJsContext.pageScript("var a = \"x\";\n'' + a")
        assertTrue(asked, "(0,eval)(\"var a = \\\"x\\\";\\n'' + a\")" in asked)
    }
}
