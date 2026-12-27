package com.prism.music

import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.Parser
import com.prism.music.data.prefs.AppSettings
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/**
 * #939: "zh" alone is answered by YouTube in Simplified Chinese, so a Traditional Chinese phone's Home, playlists and
 * artist names were mixed. The language goes with its kind; [InnerTube.pageLanguage] is "language-country" as sent.
 */
class YouTubeLanguageTest {
    private val before = Locale.getDefault()
    @After fun back() = Locale.setDefault(before)

    private fun sent(tag: String): String {
        Locale.setDefault(Locale.forLanguageTag(tag))
        return InnerTube(OkHttpClient(), { AppSettings(contentCountry = "US") }).pageLanguage.removeSuffix("-US")
    }

    @Test fun chineseGoesByScriptThenRegion() {
        assertEquals("zh-TW", sent("zh-TW"))
        assertEquals("zh-TW", sent("zh-Hant"))
        assertEquals("zh-TW", sent("zh-Hant-CN"))
        assertEquals("zh-HK", sent("zh-Hant-HK"))
        assertEquals("zh-HK", sent("zh-MO"))
        assertEquals("zh-CN", sent("zh-CN"))
        assertEquals("zh-CN", sent("zh"))
        assertEquals("zh-CN", sent("zh-Hans-TW"))
        assertEquals("zh-CN", sent("zh-SG"))
    }

    @Test fun portugueseOfPortugalIsNotBrazils() {
        assertEquals("pt-PT", sent("pt-PT"))
        assertEquals("pt-PT", sent("pt-AO"))
        assertEquals("pt", sent("pt-BR"))
        assertEquals("pt", sent("pt"))
    }

    @Test fun otherLanguagesGoAsTheyDid() {
        assertEquals("de", sent("de-AT"))
        assertEquals("es", sent("es-MX"))
        assertEquals("en", sent("en-GB"))
    }

    /** The words YouTube writes in those two, for what an item is: read back into English as the others are. */
    @Test fun theirKindWordsAreRead() {
        assertEquals("EP • 周杰倫", Parser.canonical("迷你專輯 • 周杰倫"))
        assertEquals("Playlist • Ana", Parser.canonical("Lista de reprodução • Ana"))
    }
}
