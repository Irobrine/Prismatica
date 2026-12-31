package desktop.search

import com.prism.music.data.ExplicitFilter
import com.prism.music.data.LibrarySearch
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.ExplicitContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.text.Normalizer
import java.util.concurrent.TimeUnit

/** A song found by a line of its lyrics: [line] as the song has it, [sure] nearly word for word. */
data class LyricHit(val song: Song, val line: String, val score: Float) {
    val sure: Boolean get() = score >= LyricSearch.SURE
}

/** What lyrics mode found in one song: the line to show under it, and how well (0 is best). */
data class SavedLyricMatch(val songId: String, val line: String, val rank: Int)

/** How many songs "From the lyrics" shows in lyrics mode. */
const val LYRICS_MODE_HITS = 10

/**
 * Desktop port of the phone's LyricSearch pure rules: a line typed into Search is recognized when it reads like a
 * line, matched against a song's lines in order and close together, then shown once per song.
 */
object LyricSearch {
    const val MAX_HITS = 3
    private const val LOCAL_ROWS = 300
    const val LOCAL_MIN = 0.8f
    const val GENIUS_MIN = 0.75f
    /** Nearly word for word: shown above the title matches. */
    const val SURE = 0.9f

    /** One hit per song, best match first; songs of one title are one song. */
    fun oneEach(hits: List<LyricHit>): List<LyricHit> =
        hits.sortedByDescending { it.score }.distinctBy { titleKey(it.song.title) }.take(MAX_HITS)

    /** A title as one key, without brackets or punctuation: "Shape of You (Major Lazer Remix)" = "shapeofyou". */
    fun titleKey(title: String): String = key(bare(title))

    /**
     * What Search shows under "From the lyrics": nothing when the line's song is already on the page (by id, or a
     * song of the same title: another upload or a remix of it).
     */
    fun toShow(hits: List<LyricHit>, shownIds: Set<String>, shownTitles: List<String>): List<LyricHit> {
        val titles = shownTitles.map(::titleKey).toSet()
        return if (hits.any { it.song.id in shownIds || titleKey(it.song.title) in titles }) emptyList() else hits
    }

    /** Four words or more, as a line is: "daft punk one more" stays an ordinary search's. */
    fun readsLikeALine(words: List<String>): Boolean = words.size >= 4 && words.sumOf { it.length } >= 14

    /** Lower case, no accents or apostrophes ("driver's" = "drivers"), split into words. */
    fun words(s: String): List<String> = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
        .replace(MARKS, "").replace(APOSTROPHES, "").replace(NOT_WORDS, " ").trim().split(' ').filter { it.isNotBlank() }

    fun key(s: String): String = words(s).joinToString("")

    /** A title without its brackets ("Love Story (Taylor's Version)" -> "Love Story"). */
    fun bare(title: String): String = title.replace(BRACKETS, "").trim().ifBlank { title }

    /**
     * How much of [query] a passage has, in order and close together: the most typed words found in the passage's
     * own order (skipping a word here or there) within a stretch hardly longer than what was typed, as a share of
     * the words typed.
     */
    fun coverage(query: List<String>, passage: List<String>): Float {
        if (query.isEmpty() || passage.isEmpty()) return 0f
        val span = query.size + maxOf(2, query.size / 4)
        if (passage.size <= span) return lcs(query, passage).toFloat() / query.size
        var best = 0
        for (start in 0..passage.size - span) {
            best = maxOf(best, lcs(query, passage.subList(start, start + span)))
            if (best == query.size) break
        }
        return best.toFloat() / query.size
    }

    private fun lcs(a: List<String>, b: List<String>): Int {
        val prev = IntArray(b.size + 1)
        val cur = IntArray(b.size + 1)
        for (x in a) {
            for (j in 1..b.size) cur[j] = if (x == b[j - 1]) prev[j - 1] + 1 else maxOf(prev[j], cur[j - 1])
            cur.copyInto(prev)
        }
        return prev[b.size]
    }

    /** The song's line the typed words best match (a line can run on into the next one), and how well. */
    fun bestLine(query: List<String>, lines: List<String>): Pair<String, Float>? {
        var best: Pair<String, Float>? = null
        var next: List<String>? = null
        for (i in lines.indices) {
            val one = next ?: words(lines[i])
            val after = if (i + 1 < lines.size) words(lines[i + 1]) else null
            next = after
            if (one.isEmpty()) continue
            val two = if (after != null) one + after else one
            val s1 = coverage(query, one)
            val s2 = coverage(query, two)
            val (text, s) = if (s2 > s1 + 0.01f) "${lines[i].trim()} / ${lines[i + 1].trim()}" to s2 else lines[i].trim() to s1
            if (best == null || s > best.second || (s == best.second && text.length < best.first.length)) best = text to s
        }
        return best
    }

    data class GeniusHit(val title: String, val artist: String, val line: String, val score: Float)

    /** Genius's "lyric" answers that really have the line, best first. Its "top hit" can be a film script. */
    fun geniusHits(json: JsonElement, query: List<String>): List<GeniusHit> {
        val sections = ((json as? JsonObject)?.get("response") as? JsonObject)?.get("sections") as? JsonArray ?: return emptyList()
        val hits = sections.filterIsInstance<JsonObject>().filter { str(it, "type") == "lyric" }
            .flatMap { (it["hits"] as? JsonArray).orEmpty() }.filterIsInstance<JsonObject>()
        return hits.mapNotNull { h ->
            if (str(h, "type") != "song") return@mapNotNull null
            val r = h["result"] as? JsonObject ?: return@mapNotNull null
            val title = str(r, "title")?.trim().takeUnless { it.isNullOrBlank() } ?: return@mapNotNull null
            val artist = (str(r, "primary_artist_names") ?: (r["primary_artist"] as? JsonObject)?.let { str(it, "name") })
                ?.trim().takeUnless { it.isNullOrBlank() } ?: return@mapNotNull null
            // Genius's own pages of translations and transcripts aren't songs to play.
            if (artist.startsWith("Genius ", ignoreCase = true) || artist.equals("Movie Scripts", true) || title.contains("(Script)", true)) return@mapNotNull null
            val text = (h["highlights"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                .firstOrNull { str(it, "property") == "lyrics" }?.let { str(it, "value") } ?: return@mapNotNull null
            val lines = text.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("[") && !it.startsWith("(Verse") && !it.startsWith("Lyrics from") }
            val (line, score) = bestLine(query, lines) ?: return@mapNotNull null
            if (score < GENIUS_MIN) null else GeniusHit(title, artist, line, score)
        }.sortedByDescending { it.score }.distinctBy { key(bare(it.title)) + "|" + key(it.artist) }
    }

    private fun str(o: JsonObject, k: String): String? = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private val MARKS = Regex("\\p{Mn}+")
    private val APOSTROPHES = Regex("['’`]")
    private val NOT_WORDS = Regex("[^\\p{L}\\p{N}]+")
    private val BRACKETS = Regex("\\s*[(\\[][^)\\]]*[)\\]]")
}

/**
 * Desktop port of the phone's SavedLyricsSearch matching rules (no phone romanization): saved lyrics searched by
 * library normalization, each word anywhere; the words together rank 0, all in one line or two adjacent lines rank 1,
 * spread over the song rank 2. One match per song, best first.
 */
object SavedLyricsSearch {
    /**
     * One song's saved lyrics, ready for searching: its lines as written, normalized, and normalized without spaces,
     * each as one string with lines separated by '\n'.
     */
    class Doc(val songId: String, val source: String, lines: List<String>) {
        val text: String = lines.joinToString("\n") { it.replace('\n', ' ').trim() }
        val norm: String = lines.joinToString("\n") { LibrarySearch.norm(it) }
        val joined: String = norm.replace(" ", "")
        val lineCount: Int = lines.size

        fun lines(): List<String> = text.split('\n')
    }

    class Query(val text: String, val words: List<String>, val joined: String) {
        companion object {
            fun of(query: String): Query? {
                val q = LibrarySearch.norm(query)
                val words = q.split(' ').filter { it.isNotBlank() }
                val joined = q.replace(" ", "")
                // One letter would be in nearly every song.
                if (joined.codePointCount(0, joined.length) < 2) return null
                return Query(q, words, joined)
            }
        }
    }

    /** Songs whose saved lyrics have [query] (among [among] when given), best first. Each song once. */
    fun find(
        query: String,
        docs: List<Doc>,
        among: Collection<String>? = null,
        limit: Int = 300,
    ): List<SavedLyricMatch> {
        val q = Query.of(query) ?: return emptyList()
        if (among != null && among.isEmpty()) return emptyList()
        val ids = among?.let { it as? Set<String> ?: it.toHashSet() }
        val pool = if (ids == null) docs else docs.filter { it.songId in ids }
        return matchAll(pool, q, limit)
    }

    /** [find]'s matching, for tests: [docs] searched for [query]. */
    fun matchAll(docs: List<Doc>, query: String, limit: Int = 300): List<SavedLyricMatch> =
        Query.of(query)?.let { matchAll(docs, it, limit) }.orEmpty()

    private fun matchAll(docs: List<Doc>, q: Query, limit: Int): List<SavedLyricMatch> {
        val found = ArrayList<SavedLyricMatch>()
        for (d in docs) match(d, q)?.let(found::add)
        return found.sortedBy { it.rank }.take(limit)
    }

    /** The line [at] (an offset in a text whose lines are rows) is in. */
    private fun lineAt(s: String, at: Int): Int {
        var n = 0
        for (i in 0 until at) if (s[i] == '\n') n++
        return n
    }

    fun match(d: Doc, q: Query): SavedLyricMatch? {
        fun phrase(s: String, part: String): Int = s.indexOf(part).let { if (it < 0) -1 else lineAt(s, it) }
        // The words together, as typed: in a line as written, or in a line without spaces.
        val written = phrase(d.norm, q.text).takeIf { it >= 0 } ?: phrase(d.joined, q.joined).takeIf { it >= 0 }
        if (written != null) return SavedLyricMatch(d.songId, d.lines().getOrElse(written) { "" }, 0)
        if (q.words.size < 2) return null
        fun has(k: Int, written: String) = q.words[k] in written
        // Every word somewhere in the song, or it isn't one: most songs stop here, before their lines are split.
        if (!q.words.indices.all { has(it, d.norm) }) return null
        val norm = d.norm.split('\n')
        val lines = d.lines()
        // Every word in one line, or running on into the next.
        for (i in norm.indices) {
            if (q.words.indices.all { has(it, norm[i]) }) return SavedLyricMatch(d.songId, lines.getOrElse(i) { "" }, 1)
            if (i + 1 < norm.size) {
                val two = norm[i] + " " + norm[i + 1]
                if (q.words.indices.all { has(it, two) }) {
                    return SavedLyricMatch(d.songId, "${lines.getOrElse(i) { "" }} / ${lines.getOrElse(i + 1) { "" }}", 1)
                }
            }
        }
        // Spread over the song: the line with the most of them shows.
        val i = norm.indices.maxByOrNull { row -> q.words.indices.count { has(it, norm[row]) } } ?: return null
        return SavedLyricMatch(d.songId, lines.getOrElse(i) { "" }, 2)
    }
}

/** The line each lyric-only match shows under its song, in the order of [matches], none for songs already in [byName]. */
fun lyricExtras(byName: List<Song>, matches: List<SavedLyricMatch>): Map<String, String> {
    if (matches.isEmpty()) return emptyMap()
    val have = byName.mapTo(HashSet()) { it.id }
    return matches.filter { it.songId !in have }.associateTo(LinkedHashMap()) { it.songId to it.line }
}

/**
 * The lyric hits shown in All results: in lyrics mode all of them (saved lyrics any query, plus line hits), each
 * song once; otherwise only line hits, none when the top song's title already fits the query (half its words or
 * more), and none when a hit's song is already among the shown results (as the phone does).
 */
fun lyricsHitsForResults(
    hits: List<LyricHit>,
    query: String,
    topTitle: String?,
    shownIds: Set<String>,
    shownTitles: List<String>,
    lyricsMode: Boolean,
    limit: Int = LYRICS_MODE_HITS,
): List<LyricHit> {
    val distinct = hits.distinctBy { it.song.id }
    if (lyricsMode) return distinct.take(limit)
    val q = LyricSearch.words(query)
    val titleFits = topTitle?.let { t -> LyricSearch.coverage(q, LyricSearch.words(t)) >= 0.5f } == true
    if (titleFits) return emptyList()
    return LyricSearch.toShow(distinct, shownIds, shownTitles).distinctBy { it.song.id }
}

/**
 * Search's lyric search service: line-of-lyrics hits (saved lyrics on this computer and Genius, each found on YouTube
 * Music) and lyrics mode's saved-lyrics hits. Tests implement this interface with a fake; production uses
 * [DesktopLyricsSearchService].
 */
interface LyricsSearchService {
    /** Moves when more saved lyrics can be searched, so a search looks again. */
    val version: StateFlow<Int> get() = ZERO_VERSION

    /** Starts reading saved lyrics in the background (a no-op for fakes). */
    fun warm() {}

    /** Songs whose lyrics have a line the query reads like (four words or more); empty for shorter queries. */
    suspend fun find(query: String): List<LyricHit> = emptyList()

    /** Saved lyrics with the query (among [among] song ids when given), best first. */
    suspend fun saved(query: String, among: Collection<String>? = null, limit: Int = 300): List<SavedLyricMatch> = emptyList()

    /** The songs of [ids] Prism knows (the songs table); used to show saved-lyric hits not among local files. */
    suspend fun songsById(ids: List<String>): List<Song> = emptyList()

    companion object {
        private val ZERO_VERSION: StateFlow<Int> = MutableStateFlow(0)
    }
}

/** Saved-lyrics matches for All results in lyrics mode: files/downloads known here, the rest looked up by id. */
suspend fun resolveSavedLyricHits(
    service: LyricsSearchService,
    query: String,
    known: Map<String, Song>,
    explicit: ExplicitContent? = null,
    limit: Int = LYRICS_MODE_HITS,
): List<LyricHit> {
    val matches = try {
        service.saved(query, limit = limit * 3)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return emptyList()
    }
    if (matches.isEmpty()) return emptyList()
    val ids = matches.map { it.songId }
    val byId = HashMap<String, Song>()
    val missing = ids.filter { it !in known && it !in byId }
    if (missing.isNotEmpty()) {
        val extra = try {
            service.songsById(missing)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        extra.forEach { byId[it.id] = it }
    }
    // Never "sure": what was typed in lyrics mode may as well be a title, whose top card stays first.
    return matches.mapNotNull { m ->
        (known[m.songId] ?: byId[m.songId])?.let { LyricHit(it, m.line, 0.8f - m.rank * 0.05f) }
    }
        .filter { explicit == null || ExplicitFilter.shows(explicit, it.song) }
        .take(limit)
}

/** A saved lyrics row as Search reads it for SQL probes: a song and its stored lyrics text. */
data class LyricsText(val songId: String, val content: String)

/** A saved lyrics row with its rowid, for paging through the table (the phone's LyricsRow shape). */
data class LyricsRow(val row: Long, val songId: String, val source: String, val content: String, val fetchedAt: Long)

/**
 * What Search needs from the lyrics table. The database's LyricsSearchDao (another change) implements these two
 * queries; a small adapter maps its LyricsText/LyricsRow to these or Main passes the queries directly.
 */
interface LyricsSearchDao {
    /** Saved lyrics with [word] in them (LIKE ignores ASCII case). */
    suspend fun containing(word: String, limit: Int): List<LyricsText>

    /** Saved lyrics (and misses, which take a source's lyrics away) after [row], a page at a time, by rowid. */
    suspend fun savedAfter(after: Long, limit: Int): List<LyricsRow>
}

/**
 * Production [LyricsSearchService] on the desktop: local saved lyrics through [dao] with [lines] (the phone's
 * LyricsRepository.textLines), Genius through [http] and YouTube Music through [ytm] (or [youtubeSearch] in tests).
 * Offline (or a failed request) only skips the network parts; cancellation is passed on, and all errors become empty
 * answers so Search never fails because lyrics could not be read.
 */
class DesktopLyricsSearchService(
    http: OkHttpClient,
    private val dao: LyricsSearchDao,
    private val lines: (String) -> List<String>,
    private val youtubeSearch: suspend (query: String) -> List<Song>,
    private val songsByIdLookup: suspend (List<String>) -> List<Song> = { emptyList() },
    private val online: () -> Boolean = { true },
    private val scope: CoroutineScope? = null,
    /** Tests: Genius's JSON body for a query; null uses the HTTP call with [http]. */
    private val geniusSearch: (suspend (query: String) -> String?)? = null,
) : LyricsSearchService {
    /** Production wiring: Genius over [http] and YouTube Music through [ytm]. */
    constructor(
        http: OkHttpClient,
        ytm: YouTubeMusic,
        dao: LyricsSearchDao,
        lines: (String) -> List<String>,
        songsByIdLookup: suspend (List<String>) -> List<Song> = { emptyList() },
        online: () -> Boolean = { true },
        scope: CoroutineScope? = null,
    ) : this(
        http = http,
        dao = dao,
        lines = lines,
        youtubeSearch = { q -> ytm.search(q, SearchFilter.SONGS).items.filterIsInstance<SongItem>().map { it.song } },
        songsByIdLookup = songsByIdLookup,
        online = online,
        scope = scope,
    )

    private val httpClient: OkHttpClient = http.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
    private val savedSource = SavedLyricsSource(dao, lines)

    override val version: StateFlow<Int> get() = savedSource.version

    override fun warm() {
        val s = scope ?: return
        s.launch(Dispatchers.IO) { runCatching { savedSource.load() } }
    }

    override suspend fun find(query: String): List<LyricHit> = coroutineScope {
        val words = LyricSearch.words(query)
        if (!LyricSearch.readsLikeALine(words)) return@coroutineScope emptyList()
        val local = async { attempt { onThisPhone(query, words) } ?: emptyList() }
        val genius = async { if (!online()) emptyList() else attempt { fromGenius(query, words) } ?: emptyList() }
        LyricSearch.oneEach(local.await() + genius.await())
    }

    /** Lyrics saved on this computer: matched in full, on the spot, offline too. */
    private suspend fun onThisPhone(query: String, words: List<String>): List<LyricHit> = withContext(Dispatchers.IO) {
        // The rarest-looking words (the two longest) narrow the table down in SQL first, written as typed. Two, since
        // the saved text has its apostrophes and accents and the typing may not: "drivers" isn't in "driver's".
        val typed = query.lowercase()
        val probes = words.distinct().sortedWith(compareBy({ it !in typed }, { -it.length })).take(2)
        val rows = probes.flatMap { probe ->
            try {
                dao.containing(probe, LOCAL_ROWS)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }.distinctBy { it.songId }
        val best = rows.mapNotNull { r ->
            val text = try {
                lines(r.content)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val (line, score) = LyricSearch.bestLine(words, text) ?: return@mapNotNull null
            if (score < LyricSearch.LOCAL_MIN) null else Triple(r.songId, line, score)
        }.sortedByDescending { it.third }.distinctBy { it.first }.take(LyricSearch.MAX_HITS)
        if (best.isEmpty()) return@withContext emptyList()
        val songs = try {
            songsByIdLookup(best.map { it.first })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }.associateBy { it.id }
        best.mapNotNull { (id, line, score) -> songs[id]?.let { LyricHit(it, line, score) } }
    }

    /** Genius's lyrics index: songs whose lyrics have the line, then the same songs on YouTube Music. */
    private suspend fun fromGenius(query: String, words: List<String>): List<LyricHit> = coroutineScope {
        val body = geniusSearch?.let { attempt { it(query) } } ?: fetchGenius(query) ?: return@coroutineScope emptyList()
        if (body.isBlank() || !online()) return@coroutineScope emptyList()
        val json = try {
            Json.parseToJsonElement(body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@coroutineScope emptyList()
        }
        val found = LyricSearch.geniusHits(json, words)
        found.take(LyricSearch.MAX_HITS).map { g ->
            async { attempt { onYouTube(g) } }
        }.awaitAll().filterNotNull()
    }

    private suspend fun onYouTube(g: LyricSearch.GeniusHit): LyricHit? {
        if (!online()) return null
        val songs = try {
            youtubeSearch("${g.title} ${g.artist}")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val title = LyricSearch.titleKey(g.title)
        val artist = LyricSearch.key(g.artist)
        val song = songs.firstOrNull { s ->
            val t = LyricSearch.titleKey(s.title)
            (t == title || t.startsWith(title) || title.startsWith(t)) &&
                s.artists.any { a -> LyricSearch.key(a.name).let { it.contains(artist) || artist.contains(it) } }
        } ?: return null
        return LyricHit(song, g.line, g.score)
    }

    /** Genius's multi-search JSON over HTTP, cancelled with the coroutine; null offline, on failure or a short body. */
    private suspend fun fetchGenius(query: String): String? {
        if (!online()) return null
        val url = GENIUS_URL.toHttpUrl().newBuilder().addQueryParameter("q", query).build()
        val request = Request.Builder().url(url).header("User-Agent", BROWSER_UA).build()
        return try {
            suspendCancellableCoroutine { cont ->
                val call = httpClient.newCall(request)
                cont.invokeOnCancellation { runCatching { call.cancel() } }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWith(Result.failure<String?>(e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val text = try {
                            response.use { r -> if (r.isSuccessful) r.body.string() else null }
                        } catch (_: Exception) {
                            null
                        }
                        if (cont.isActive) cont.resumeWith(Result.success(text))
                    }
                })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun saved(query: String, among: Collection<String>?, limit: Int): List<SavedLyricMatch> {
        if (SavedLyricsSearch.Query.of(query) == null) return emptyList()
        if (among != null && among.isEmpty()) return emptyList()
        val docs = savedSource.load()
        val pool = if (among == null) docs else {
            val ids = among as? Set<String> ?: among.toHashSet()
            docs.filter { it.songId in ids }
        }
        return SavedLyricsSearch.find(query, pool, limit = limit)
    }

    override suspend fun songsById(ids: List<String>): List<Song> {
        if (ids.isEmpty()) return emptyList()
        return try {
            // The lookup may block on the database (DesktopDatabase.read), so keep it off the caller's thread.
            withContext(Dispatchers.IO) { songsByIdLookup(ids) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private const val GENIUS_URL = "https://genius.com/api/search/multi"
        private const val LOCAL_ROWS = 300
    }
}

/**
 * Saved lyrics read once, a page at a time, and kept as their plain lines: the latest text per song, updated when
 * rows are saved later. A miss (empty content) saved over a source's lyrics takes them away.
 */
private class SavedLyricsSource(
    private val dao: LyricsSearchDao,
    private val lines: (String) -> List<String>,
) {
    private val lock = Mutex()
    private val docs = LinkedHashMap<String, SavedLyricsSearch.Doc>()
    @Volatile private var snapshot: List<SavedLyricsSearch.Doc> = emptyList()
    private var lastRow = 0L
    private var lastRowAt = -1L

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    suspend fun load(): List<SavedLyricsSearch.Doc> = withContext(Dispatchers.IO) {
        lock.withLock {
            var changed = false
            // From the last row itself: replaced, the newest row keeps its rowid.
            var after = (lastRow - 1).coerceAtLeast(0)
            while (true) {
                val rows = try {
                    dao.savedAfter(after, PAGE)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                if (rows.isEmpty()) break
                for (r in rows) {
                    if (r.row == lastRow && r.fetchedAt == lastRowAt) continue
                    changed = true
                    if (r.content.isEmpty()) {
                        // A miss saved over a source's lyrics takes them away.
                        if (docs[r.songId]?.source == r.source) docs.remove(r.songId)
                    } else {
                        val text = try {
                            lines(r.content)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }?.filter { it.isNotBlank() }
                        if (!text.isNullOrEmpty()) {
                            docs.remove(r.songId)
                            docs[r.songId] = SavedLyricsSearch.Doc(r.songId, r.source, text)
                        }
                    }
                }
                val last = rows.last()
                if (last.row >= lastRow) {
                    lastRow = last.row
                    lastRowAt = last.fetchedAt
                }
                val next = last.row
                if (next <= after) break
                after = next
                if (rows.size < PAGE) break
            }
            if (changed || snapshot.size != docs.size) snapshot = docs.values.toList()
            if (changed) _version.value = _version.value + 1
            snapshot
        }
    }

    companion object {
        private const val PAGE = 100
    }
}

/** Saved lyric matches built from already loaded docs (tests and callers with their own in-memory lyrics). */
fun savedLyricMatches(
    lyrics: Map<String, List<String>>,
    query: String,
    among: Collection<String>? = null,
    limit: Int = 300,
): List<SavedLyricMatch> {
    val docs = lyrics.map { (id, lines) -> SavedLyricsSearch.Doc(id, "test", lines) }
    return SavedLyricsSearch.find(query, docs, among, limit)
}
