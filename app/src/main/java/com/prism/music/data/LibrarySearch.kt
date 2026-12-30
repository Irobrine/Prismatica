package com.prism.music.data

import com.prism.music.data.db.RomanizedDao
import com.prism.music.data.db.RomanizedEntity
import com.prism.music.data.lyrics.roman.Script
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/** What a library search can be narrowed to (1.8.3). */
enum class LibKind { SONG, PLAYLIST, TAG, ARTIST, ALBUM }

/**
 * A library search's filters: one kind (null: every kind), and for songs, liked / downloaded / a file on this phone
 * (all that are on must hold). A song filter on leaves only songs.
 */
data class LibFilter(val kind: LibKind? = null, val liked: Boolean = false, val downloaded: Boolean = false, val onPhone: Boolean = false) {
    val songFlags get() = liked || downloaded || onPhone
    fun allows(k: LibKind) = (kind == null || kind == k) && (!songFlags || k == LibKind.SONG)
}

/** One thing in the library to find: what it is, the names it goes by, and (a song) where it is. */
class LibEntry(
    val kind: LibKind,
    val item: BrowseItem,
    val names: List<String>,
    val liked: Boolean = false,
    val downloaded: Boolean = false,
    val onPhone: Boolean = false,
)

/**
 * Searching your library (1.8.3): songs (liked, downloaded, files on the phone, in your playlists, tagged), playlists,
 * tags, artists and albums, each word typed anywhere in a name, without minding capitals or accents, and in Latin
 * letters for titles in other scripts (#363) once [TitleSpellings] has spelled them.
 */
object LibrarySearch {
    /** Lower case, accents off, punctuation as spaces ("Beyoncé" → "beyonce", "AC/DC" → "ac dc"). */
    fun norm(s: String): String {
        var ascii = true
        for (i in 0 until s.length) {
            if (s[i].code >= 0x80) { ascii = false; break }
        }
        val out = StringBuilder(s.length)
        if (ascii) {
            var space = false
            for (i in 0 until s.length) {
                val c = s[i]
                when (c) {
                    in 'a'..'z', in '0'..'9' -> {
                        if (space && out.isNotEmpty()) out.append(' ')
                        space = false
                        out.append(c)
                    }
                    in 'A'..'Z' -> {
                        if (space && out.isNotEmpty()) out.append(' ')
                        space = false
                        out.append((c.code + 32).toChar())
                    }
                    else -> space = true
                }
            }
            return out.toString()
        }
        // Marks that stay (Hindi's and Bengali's vowel signs) are part of the word, not a gap in it.
        val d = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        var space = false
        var i = 0
        while (i < d.length) {
            val cp = d.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            if (type == Character.NON_SPACING_MARK.toInt()) continue
            if (Character.isLetter(cp) ||
                type == Character.DECIMAL_DIGIT_NUMBER.toInt() ||
                type == Character.LETTER_NUMBER.toInt() ||
                type == Character.OTHER_NUMBER.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt()
            ) {
                if (space && out.isNotEmpty()) out.append(' ')
                space = false
                out.appendCodePoint(cp)
            } else {
                space = true
            }
        }
        return out.toString()
    }

    /** Digits with a letter on both sides: written for a letter. */
    private val DIGIT_IN_A_WORD = Regex("(?<=\\p{L})[0-9]+(?=\\p{L})")
    private val DIGIT_LETTERS = mapOf('0' to 'o', '1' to 'i', '3' to 'e', '4' to 'a', '5' to 's', '6' to 'g', '7' to 't', '8' to 'b', '9' to 'g')

    /**
     * The word a [norm]ed name spells when it writes letters as digits ("son6formyd3ath", #835), else null: only names
     * with a digit inside a word, so real numbers ("1999", "7 rings", "24K") match as they always did.
     */
    fun lettered(normed: String): String? = if (!DIGIT_IN_A_WORD.containsMatchIn(normed)) null
    else DIGIT_IN_A_WORD.replace(normed) { m -> m.value.map { DIGIT_LETTERS[it] ?: it }.joinToString("") }

    /**
     * The library's songs as entries, each once: [liked], [downloaded] and [files] say where a song is; [others] are
     * songs that are the listener's some other way (in a playlist, tagged).
     */
    fun songEntries(liked: List<Song>, downloaded: List<Song>, files: List<Song>, others: List<Song>): List<LibEntry> {
        val likedIds = liked.mapTo(HashSet()) { it.id }
        val downIds = downloaded.mapTo(HashSet()) { it.id }
        val fileIds = files.mapTo(HashSet()) { it.id }
        val seen = HashSet<String>()
        return (liked + downloaded + files + others).filter { seen.add(it.id) }.map { s ->
            LibEntry(
                LibKind.SONG, SongItem(s), listOfNotNull(s.title, s.artistText, s.album?.title),
                liked = s.id in likedIds, downloaded = s.id in downIds, onPhone = s.id in fileIds || s.id.startsWith(Song.LOCAL_PREFIX),
            )
        }
    }

    /** An index of [entries] to search as one types, with [spellings] (a name → its Latin spelling) in it too. */
    class Index(val entries: List<LibEntry>, internal val spellings: Map<String, String>) {
        internal val titles = Array(entries.size) { norm(spelled(entries[it].names.first())) }
        internal val hays = Array(entries.size) { i -> entries[i].names.joinToString(" ") { norm(spelled(it)) } }
        // The same without its spaces, so "torinouta" finds "鳥の歌" and "acdc" finds "AC/DC" as search on the phone does.
        internal val haysJoined = Array(hays.size) { hays[it].replace(" ", "") }
        /** The same names with their digits read as letters (#835), for the few that write them so. */
        internal val lettered = Array(entries.size) { lettered(hays[it]) }

        private fun spelled(name: String) =
            spellings[name]?.let { "$name $it ${norm(it).replace(" ", "")}" } ?: name
    }

    /**
     * What [query] finds in [index] with [filter], grouped by kind (songs first) and in each, names that start with
     * it first, then those it's all in the title of, then the rest; at most [limit].
     */
    fun find(index: Index, query: String, filter: LibFilter, limit: Int = 500): List<LibEntry> {
        val q = norm(query)
        val words = q.split(' ').filter { it.isNotBlank() }
        val joined = q.replace(" ", "")
        val hits = ArrayList<Pair<Int, Int>>()
        for (i in index.entries.indices) {
            val e = index.entries[i]
            if (!filter.allows(e.kind)) continue
            if (filter.liked && !e.liked || filter.downloaded && !e.downloaded || filter.onPhone && !e.onPhone) continue
            val rank = when {
                // Nothing typed (filters alone): everything they let through.
                words.isEmpty() -> if (query.isBlank()) 2 else if (e.names.any {
                    it.contains(query.trim(), ignoreCase = true) ||
                        index.spellings[it]?.contains(query.trim(), ignoreCase = true) == true
                }) 1 else null
                !words.all { it in index.hays[i] } && (joined.isEmpty() || joined !in index.haysJoined[i]) -> {
                    val lettered = index.lettered[i]
                    if (lettered != null && words.all { it in lettered || it in index.hays[i] }) 2 else null
                }
                index.titles[i].startsWith(q) -> 0
                words.all { it in index.titles[i] } -> 1
                else -> 2
            } ?: continue
            hits += i to rank
        }
        return hits.sortedWith(compareBy<Pair<Int, Int>> { index.entries[it.first].kind.ordinal }.thenBy { it.second })
            .take(limit).map { index.entries[it.first] }
    }

    /**
     * Lyrics mode: [found] with the songs of [entries] whose lyrics matched ([lyricIds], best first) and [filter] lets
     * through, after the songs found by name and before the other kinds. Returns the list and the songs it added.
     */
    fun withLyrics(found: List<LibEntry>, entries: List<LibEntry>, filter: LibFilter, lyricIds: List<String>): Pair<List<LibEntry>, Set<String>> {
        if (lyricIds.isEmpty() || !filter.allows(LibKind.SONG)) return found to emptySet()
        val have = found.mapTo(HashSet()) { it.item.id }
        val songs = entries.filter { it.kind == LibKind.SONG }.associateBy { it.item.id }
        val extra = lyricIds.mapNotNull { id ->
            songs[id]?.takeIf { e -> e.item.id !in have && !(filter.liked && !e.liked || filter.downloaded && !e.downloaded || filter.onPhone && !e.onPhone) }
        }
        if (extra.isEmpty()) return found to emptySet()
        val at = found.indexOfLast { it.kind == LibKind.SONG } + 1
        return (found.take(at) + extra + found.drop(at)) to extra.mapTo(HashSet()) { it.item.id }
    }
}

/**
 * Titles in other scripts spelled in Latin letters for searching (#363), with the phone's engines ([spell]): worked out
 * in the background in small batches when a search wants them (never at start-up), and kept in the `romanized` table so
 * each title is spelled once. [japaneseKey]: the dictionary that can read kanji now (a title spelled without one is
 * spelled again once it's there, or when a different dictionary is used).
 */
class TitleSpellings(
    private val dao: RomanizedDao,
    private val scope: CoroutineScope,
    private val japaneseKey: () -> String,
    private val spell: suspend (String) -> String?,
) {
    private val _known = MutableStateFlow<Map<String, String>>(emptyMap())
    /** A title → its Latin spelling, for those spelled so far. */
    val known: StateFlow<Map<String, String>> = _known
    private val asked: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val queue = ConcurrentLinkedQueue<String>()
    @Volatile private var job: Job? = null

    private fun key(text: String) = "title:$VERSION:${japaneseKey()}:$text"

    /** Spells those of [titles] in other scripts not spelled yet, in the background. */
    fun want(titles: Collection<String>) {
        titles.forEach { t -> if (Script.foreignIn(t).isNotEmpty() && asked.add(key(t))) queue += t }
        if (queue.isEmpty() || job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            val found = HashMap<String, String>()
            var n = 0
            while (true) {
                val text = queue.poll() ?: break
                val k = key(text)
                val spelled = runCatching { dao.get(k) }.getOrNull()?.content ?: (runCatching { spell(text) }.getOrNull() ?: "").also {
                    // "" too: a title no engine here can spell isn't tried again.
                    runCatching { dao.put(RomanizedEntity(k, it, System.currentTimeMillis())) }
                }
                if (spelled.isNotBlank()) found[text] = spelled
                if (++n % BATCH == 0) {
                    if (found.isNotEmpty()) { _known.value = _known.value + found; found.clear() }
                    delay(PAUSE_MS)
                }
            }
            if (found.isNotEmpty()) _known.value = _known.value + found
        }.also { j ->
            // Titles queued after the loop found it empty, but while the job still counted as active, would wait for the
            // next search: once it's done, it starts again for them (not after a cancel: the scope is closing).
            j.invokeOnCompletion { cause -> if (cause == null && queue.isNotEmpty()) want(emptyList()) }
        }
    }

    companion object {
        const val VERSION = 1
        const val BATCH = 40
        const val PAUSE_MS = 30L
    }
}
