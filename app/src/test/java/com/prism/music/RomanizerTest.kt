package com.prism.music

import com.prism.music.data.ModelStore
import com.prism.music.data.db.RomanizedDao
import com.prism.music.data.db.RomanizedEntity
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.LyricWord
import com.prism.music.data.lyrics.Romanizer
import com.prism.music.data.lyrics.RubySpan
import com.prism.music.data.lyrics.roman.Japanese
import com.prism.music.data.lyrics.roman.Script
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** The romanizer: engines picked per line, karaoke timings kept, results kept; Google's part is live. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RomanizerTest {
    private val http = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
    private val saved = HashMap<String, RomanizedEntity>()
    private val dao = object : RomanizedDao {
        override suspend fun get(key: String) = saved[key]
        override suspend fun put(e: RomanizedEntity) { saved[e.key] = e }
        override suspend fun inRange(from: String, until: String, limit: Int) =
            saved.values.filter { it.key >= from && it.key < until }.sortedByDescending { it.fetchedAt }.take(limit)
    }
    private val romanizer = Romanizer(http, dao, ModelStore(RuntimeEnvironment.getApplication(), http), CoroutineScope(Dispatchers.Default))

    private fun w(start: Long, end: Long, text: String) = LyricWord(start, end, text)

    @Test
    fun whatThePlayerShowsIsKeptLineByLineForLyricsModeEvenWhenALineIsMissing() = runBlocking {
        val told = ArrayList<String>()
        romanizer.onShown = { told += it }
        // Offline, no dictionary: the kana line is spelled, the kanji line isn't (the full entry isn't saved).
        val shown = romanizer.romanize("song3", listOf(LyricLine(0, "こんにちは"), LyricLine(1, "会いたい")), emptySet(), network = false)
        assertEquals("konnichiha", shown[0]?.text)
        kotlinx.coroutines.withTimeout(5_000) { while (saved["shown:song3"] == null || told.isEmpty()) kotlinx.coroutines.delay(20) }
        assertEquals(listOf("song3"), told)
        // Found by the line's text, whatever lyrics search has (here: the lines in another order, one more).
        assertEquals(listOf("会itai", "konnichiha", null), romanizer.spellLyricsForSearch("song3", listOf("会いたい", "こんにちは！", "Hello")))
    }

    @Test
    fun lyricsModeSpellsAsThePlayerShowedTheSongElseWhatThePhoneCanRead() = runBlocking {
        // The player showed this song romanized (Google's spelling): one entry per line it spelled, nulls for the rest.
        saved["song1|7|none|whole|j||123"] = RomanizedEntity("song1|7|none|whole|j||123", """[null,{"t":"kimi no na wa"},null]""", 5)
        // Another song's entry, with an id that starts the same, isn't this one's.
        saved["song10|7|none|whole|j||1"] = RomanizedEntity("song10|7|none|whole|j||1", """[{"t":"wrong"}]""", 9)
        assertEquals(listOf(null, "kimi no na wa", null), romanizer.spellLyricsForSearch("song1", listOf("Intro", "君の名は", "Outro")))
        // Not shown yet, and no dictionary here: the kana are spelled, the kanji wait (never read as Chinese).
        assertEquals(listOf("君no名ha"), romanizer.spellLyricsForSearch("song2", listOf("君の名は")))
        // Lines that don't line up with what was shown (the player showed another source's lyrics) are read on the phone,
        // and the player's spelled lines follow them, to be found by themselves.
        assertEquals(listOf("君no名ha", "君no名ha", "kimi no na wa"), romanizer.spellLyricsForSearch("song1", listOf("君の名は", "君の名は")))
    }

    @Test
    fun koreanKaraokeKeepsItsTimings() = runBlocking {
        val line = LyricLine(1_000, "사랑해 같이", 3_000, words = listOf(w(1_000, 2_000, "사랑해 "), w(2_000, 3_000, "같이")))
        val r = romanizer.romanize("k", listOf(line, LyricLine(4_000, "Hello there")), skip = emptySet(), network = false)
        val k = r[0]!!
        assertEquals("saranghae gachi", k.text)
        assertEquals(listOf("saranghae ", "gachi"), k.words.map { it.text })
        assertEquals(listOf(1_000L, 2_000L), k.words.map { it.startMs })
        // A line already in Latin letters needs nothing.
        assertNull(r[1])
        // Kept for next time (and, line by line, for lyrics mode).
        assertEquals(1, saved.keys.count { !it.startsWith("shown:") })
    }

    @Test
    fun thePhonesOwnScriptIsLeftAlone() = runBlocking {
        val r = romanizer.romanize("k2", listOf(LyricLine(0, "사랑해")), skip = Script.native("ko"), network = false)
        assertNull(r[0])
    }

    /**
     * #256: with Google out of reach and no Japanese dictionary, Android's transliterator spelled a Japanese song's
     * kanji as Chinese (pinyin, "xīn の zàng") and kept it. A Japanese line now waits for a proper spelling instead.
     */
    @Test
    fun aJapaneseSongIsNeverSpelledAsChinese() = runBlocking {
        val r = romanizer.romanize("ja-offline", listOf(LyricLine(0, "心の臓を鳴らす")), skip = emptySet(), network = false)
        assertNull("left for a proper spelling, not pinyin: ${r[0]?.text}", r[0])
        assertTrue("not kept, so it's asked for again", saved.isEmpty())
    }

    @org.junit.experimental.categories.Category(LiveNetwork::class)
    @Test
    fun googleSpellsOutJapaneseWholly() = runBlocking {
        val r = romanizer.romanize("ja-live", listOf(LyricLine(0, "心の臓を鳴らす"), LyricLine(2_000, "風の中でも")), skip = emptySet(), network = true)
        println("[live] " + r.map { it?.text })
        for (line in r) {
            assertNotNull(line)
            assertTrue("no kanji or kana left: ${line!!.text}", Script.foreignIn(line.text).isEmpty())
        }
    }

    /** The split setting reaches both views: 20分 has two ruby spans and the same pieces that spell にじゅっぷん. */
    @Test
    fun splitCountersReachBothViews() = runBlocking {
        val ja = Romanizer(
            http, dao, ModelStore(RuntimeEnvironment.getApplication(), http), CoroutineScope(Dispatchers.Default),
            japaneseForTests = Japanese.bundled(), furiganaParts = { true },
        )
        val line = LyricLine(0, "20分")
        assertEquals(listOf(RubySpan(0, 2, "にじゅっ"), RubySpan(2, 3, "ぷん")), ja.furigana(listOf(line))?.single())
        assertEquals("nijuppun", ja.romanize("parts", listOf(line), skip = emptySet(), network = false, title = "か")[0]?.text)
        // A line with no kanji still gets its number+counter reading.
        assertEquals(
            listOf(RubySpan(0, 2, "にじゅっ"), RubySpan(2, 4, "ぷん")),
            ja.furigana(listOf(LyricLine(0, "20ふん")))?.single(),
        )
    }

    /** A source's own reading wins over the dictionary in both views: 食(しょく) is shokuberu, not taberu. */
    @Test
    fun sourceRubyIsSpelledAndShown() = runBlocking {
        val ja = Romanizer(
            http, dao, ModelStore(RuntimeEnvironment.getApplication(), http), CoroutineScope(Dispatchers.Default),
            japaneseForTests = Japanese.bundled(),
        )
        val line = LyricLine(0, "食べる", sourceRuby = listOf(RubySpan(0, 1, "しょく")))
        val r = ja.romanize("source", listOf(line), skip = emptySet(), network = false)
        assertEquals("shokuberu", r[0]?.text)
        assertEquals(listOf(RubySpan(0, 1, "しょく")), ja.furigana(listOf(line))?.single())
    }

    @Test
    fun spreadFollowsTheOriginalTiming() {
        // Two words of 4 letters over 0–1 s and 1–3 s: the second half of the letters is sung in the last 2 s.
        val words = listOf(w(0, 1_000, "abcd"), w(1_000, 3_000, "efgh"))
        val spread = Romanizer.spread("one two", words)
        assertEquals(2, spread.size)
        assertEquals(0L, spread[0].startMs)
        assertTrue(spread[1].startMs in 1_000..1_400)
        assertEquals(3_000L, spread[1].endMs)
    }

    /** The romaji moves only as far as its Japanese does: a line-timed line is not handed timings it doesn't have. */
    @Test
    fun romajiMovesOnlyWhereTheJapaneseDoes() {
        val moving = LyricLine(0, "君の", words = listOf(w(0, 400, "君"), w(400, 800, "の")))
        val spelled = romanizer.rebuild(moving, Romanizer.Stored("kimi no", listOf("ki", "mi")))
        assertEquals(listOf("ki", "mi"), spelled.words.map { it.text })
        assertEquals(listOf(0L, 400L), spelled.words.map { it.startMs })

        // Every word at one instant: the line is timed as a whole, so the romaji stays one line with it instead of
        // sweeping over timings the alignment never gave.
        val still = LyricLine(3_000, "君の", words = listOf(w(3_000, 3_000, "君"), w(3_000, 3_000, "の")))
        val whole = romanizer.rebuild(still, Romanizer.Stored("kimi no", listOf("ki", "mi")))
        assertEquals("kimi no", whole.text)
        assertTrue(whole.words.isEmpty())
    }

    @org.junit.experimental.categories.Category(LiveNetwork::class)
    @Test
    fun googleSpellsOutChineseAndHindi() = runBlocking {
        val lines = listOf(
            LyricLine(0, "我爱你"), LyricLine(2_000, "月亮代表我的心"),
            LyricLine(4_000, "मेरे सपनों की रानी"),
        )
        val r = romanizer.romanize("live", lines, skip = emptySet(), network = true)
        println("[live] " + r.map { it?.text })
        assertNotNull(r[0]); assertNotNull(r[1]); assertNotNull(r[2])
        assertTrue(r[0]!!.text.lowercase().contains("ài") || r[0]!!.text.lowercase().contains("ai"))
        assertTrue(r[2]!!.text.lowercase().contains("sapn"))
    }
}
