package desktop.ui.lyrics

import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.roman.Script
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #941: Windows romanizes as the phone does (the phone's own Romanizer). Google is answered here, never reached. */
class DesktopRomanizerTest {
    private var asked = 0
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        asked++
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("""[[[null,null,null,"nǐ hǎo"]]]""".toResponseBody("application/json".toMediaType())).build()
    }.build()
    private val engine = DesktopRomanizer.engine(http, null, CoroutineScope(SupervisorJob()))

    @Test fun chineseGetsPinyinFromGoogle() = runBlocking {
        val lines = listOf(LyricLine(0, "你好"))
        assertTrue(DesktopRomanizer.canRomanize(lines))
        assertEquals("nǐ hǎo", engine.romanize("zh", lines, emptySet()).single()?.text)
        assertEquals(1, asked)
    }

    @Test fun japaneseKanjiAreReadHereWithoutGoogle() = runBlocking {
        val roman = engine.romanize("ja", listOf(LyricLine(0, "君の名は")), emptySet()).single()!!.text
        assertEquals("kimi no na wa", roman)
        assertTrue(Script.foreignIn(roman).isEmpty())
        assertEquals(0, asked)
    }
}
