package desktop.ui.lyrics

import com.prism.music.data.ModelStore
import com.prism.music.data.db.RomanizedDao
import com.prism.music.data.db.RomanizedEntity
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.Romanizer
import com.prism.music.data.lyrics.roman.Japanese
import com.prism.music.data.lyrics.roman.Script
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap

/**
 * The computer's romanizing is the phone's own ([Romanizer], #941): Japanese with kanji from the packed dictionary,
 * Korean, Cyrillic and Greek here; Chinese (pinyin) and the other scripts from Google Translate, sent only their text.
 */
object DesktopRomanizer {
    /** [dao] keeps what was spelled out; without a database, for as long as Prism runs. */
    fun engine(http: OkHttpClient, dao: RomanizedDao?, scope: CoroutineScope): Romanizer =
        Romanizer(http, dao ?: MemoryDao(), ModelStore(), scope, bundledJapanese = { Japanese.bundled() })

    /** True if any non-gap line is in a script other than Latin letters. */
    fun canRomanize(lines: List<LyricLine>): Boolean = lines.any { !it.isGap && Script.foreignIn(it.text).isNotEmpty() }

    private class MemoryDao : RomanizedDao {
        private val kept = ConcurrentHashMap<String, RomanizedEntity>()
        override suspend fun get(key: String) = kept[key]
        override suspend fun put(e: RomanizedEntity) { kept[e.key] = e }
    }
}
