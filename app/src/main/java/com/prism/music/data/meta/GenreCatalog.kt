package com.prism.music.data.meta

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale

/**
 * Pure genre catalog helpers (parsing MusicBrainz's genre list, formatting display names, and searching),
 * kept separate from Android storage and network so they are unit-tested directly.
 */
object GenreCatalogLogic {
    /**
     * Prism's 16 canonical categories first, followed by widely loved MusicBrainz subgenres so the picker
     * is immediately useful offline or before the full MusicBrainz list has been fetched.
     */
    val FEATURED: List<String> = Genres.all

    val BUILTIN_SUBGENRES: List<String> = listOf(
        "Acoustic", "Afrobeat", "Afrobeats", "Alt-Country", "Alternative Metal", "Alternative R&B",
        "Alternative Rock", "Ambient", "Ambient Pop", "Americana", "Art Pop", "Art Rock",
        "Baroque", "Bebop", "Bedroom Pop", "Big Band", "Black Metal", "Bluegrass", "Blues Rock",
        "Boom Bap", "Bossa Nova", "Breakbeat", "Britpop", "Chamber Pop", "Chillwave", "Chiptune",
        "City Pop", "Classic Rock", "Cloud Rap", "Contemporary R&B", "Cool Jazz", "Country Pop",
        "Country Rock", "Dance-Pop", "Dance-Punk", "Dancehall", "Dark Ambient", "Darkwave",
        "Death Metal", "Deathcore", "Deep House", "Disco", "Djent", "Doom Metal", "Downtempo",
        "Dream Pop", "Drill", "Drum and Bass", "Dub", "Dubstep", "EDM", "Electro", "Electropop",
        "Emo", "Experimental", "Film Score", "Flamenco", "Folk Pop", "Folk Rock", "Funk",
        "Future Bass", "Garage Rock", "Glam Rock", "Gospel", "Gothic Rock", "Grime", "Grunge",
        "Hard Bop", "Hard Rock", "Hardcore Punk", "Hardstyle", "Heavy Metal", "House", "Hyperpop",
        "IDM", "Indie Folk", "Indie Pop", "Indie Rock", "Industrial", "Industrial Metal",
        "J-Pop", "J-Rock", "Jazz Fusion", "Jazz Rap", "K-Pop", "Krautrock", "Latin Jazz",
        "Latin Pop", "Lo-Fi", "Lo-Fi Hip Hop", "Lounge", "Math Rock", "Melodic Death Metal",
        "Metalcore", "Minimal Techno", "Motown", "MPB", "Neo-Psychedelia", "Neo-Soul", "New Age",
        "New Wave", "Noise Pop", "Noise Rock", "Nu-Disco", "Nu Metal", "Opera", "Outlaw Country",
        "Phonk", "Pop Punk", "Pop Rap", "Pop Rock", "Post-Hardcore", "Post-Metal", "Post-Punk",
        "Post-Rock", "Power Metal", "Progressive House", "Progressive Metal", "Progressive Rock",
        "Psychedelic Pop", "Psychedelic Rock", "Punk Rock", "Quiet Storm", "R&B", "Reggaeton",
        "Salsa", "Shoegaze", "Singer-Songwriter", "Ska", "Ska Punk", "Sludge Metal", "Smooth Jazz",
        "Soft Rock", "Soul", "Southern Hip Hop", "Southern Rock", "Stoner Rock", "Surf Rock",
        "Swing", "Symphonic Metal", "Synth-Pop", "Synthwave", "Tech House", "Techno",
        "Thrash Metal", "Trance", "Trap", "Trip-Hop", "UK Garage", "Vaporwave", "Video Game Music",
    )

    val BUILTIN_GENRES: List<String> = mergeCatalog(FEATURED, BUILTIN_SUBGENRES)

    private val ACRONYMS = mapOf(
        "r&b" to "R&B",
        "edm" to "EDM",
        "idm" to "IDM",
        "uk" to "UK",
        "us" to "US",
        "mpb" to "MPB",
        "aor" to "AOR",
        "ebm" to "EBM",
        "dj" to "DJ",
        "opm" to "OPM",
        "ccm" to "CCM",
        "dnb" to "DnB",
        "ost" to "OST",
        "nyc" to "NYC",
        "la" to "LA",
        "lo-fi" to "Lo-Fi",
        "hi-nrg" to "Hi-NRG",
        "k-pop" to "K-Pop",
        "j-pop" to "J-Pop",
        "c-pop" to "C-Pop",
        "j-rock" to "J-Rock",
        "k-rock" to "K-Rock",
        "g-funk" to "G-Funk",
        "hip-hop" to "Hip-Hop",
        "trip-hop" to "Trip-Hop",
        "synth-pop" to "Synth-Pop",
        "nu-disco" to "Nu-Disco",
        "neo-soul" to "Neo-Soul",
        "alt-country" to "Alt-Country",
    )

    private val LOWERCASE_WORDS = setOf("and", "of", "the", "in", "on", "for", "to", "a", "an", "de", "la", "del", "en", "y", "e")

    /** Formats a raw MusicBrainz lowercase genre name into a clean display label. */
    fun formatGenreName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val lower = trimmed.lowercase(Locale.ROOT)
        ACRONYMS[lower]?.let { return it }
        val words = trimmed.split(Regex("\\s+"))
        return words.mapIndexed { idx, w ->
            val wl = w.lowercase(Locale.ROOT)
            when {
                ACRONYMS[wl] != null -> ACRONYMS.getValue(wl)
                idx > 0 && wl in LOWERCASE_WORDS -> wl
                '-' in w -> w.split('-').joinToString("-") { part ->
                    val pl = part.lowercase(Locale.ROOT)
                    ACRONYMS[pl] ?: part.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
                }
                else -> w.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            }
        }.joinToString(" ")
    }

    /**
     * Parses MusicBrainz's `/ws/2/genre/all?fmt=txt` response (one genre per line) and merges it with
     * Prism's core categories, deduplicating case-insensitively.
     */
    fun parseMusicBrainzText(body: String): List<String> {
        val parsed = body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map(::formatGenreName)
            .toList()
        return mergeCatalog(FEATURED, parsed)
    }

    /** Merges [primary] (preserving its exact labels) with [extra], deduplicating by normalized key. */
    fun mergeCatalog(primary: List<String>, extra: List<String>): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>(primary.size + extra.size)
        for (g in primary) {
            val k = normKey(g)
            if (k.isNotEmpty() && seen.add(k)) out += g
        }
        val tail = ArrayList<String>()
        for (g in extra) {
            val k = normKey(g)
            if (k.isNotEmpty() && seen.add(k)) tail += g
        }
        tail.sortBy { it.lowercase(Locale.ROOT) }
        out.addAll(tail)
        return out
    }

    /** Normalized comparison key so "Hip-hop", "Hip-Hop", and "hip hop" are recognized as the same genre. */
    fun normKey(genre: String): String = genre.lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9&]+"), " ")
        .trim()

    /**
     * Filters [genres] by [query], ranking exact matches first, then prefix matches, then word-start matches,
     * then substring matches.
     */
    fun filter(genres: List<String>, query: String, limit: Int = 80): List<String> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return genres.take(limit)
        val qNorm = normKey(q)
        data class Match(val genre: String, val rank: Int)
        val matches = ArrayList<Match>()
        for (g in genres) {
            val gl = g.lowercase(Locale.ROOT)
            val gn = normKey(g)
            val rank = when {
                gl == q || gn == qNorm -> 0
                gl.startsWith(q) || gn.startsWith(qNorm) -> 1
                gl.contains(" $q") || gl.contains("-$q") || gn.contains(" $qNorm") -> 2
                gl.contains(q) || gn.contains(qNorm) -> 3
                else -> -1
            }
            if (rank >= 0) matches += Match(g, rank)
        }
        return matches.sortedWith(compareBy<Match> { it.rank }.thenBy { it.genre.length }.thenBy { it.genre.lowercase(Locale.ROOT) })
            .take(limit)
            .map { it.genre }
    }
}

/**
 * Full genre listing backed by MusicBrainz's curated genre API (`https://musicbrainz.org/ws/2/genre/all?fmt=txt`),
 * cached on disk for 30 days and falling back to [GenreCatalogLogic.BUILTIN_GENRES] while offline.
 */
class GenreCatalog(context: Context, private val http: OkHttpClient) {
    data class State(
        val genres: List<String>,
        val fromMusicBrainz: Boolean,
        val loading: Boolean = false,
        val failed: Boolean = false,
    )

    private val prefs = context.getSharedPreferences("genre_catalog", Context.MODE_PRIVATE)
    private val lock = Mutex()

    private val _state = MutableStateFlow(loadInitial())
    val state: StateFlow<State> = _state

    private fun loadInitial(): State {
        val cached = prefs.getString(KEY_LIST, null)
        if (!cached.isNullOrBlank()) {
            val list = cached.lineSequence().filter { it.isNotBlank() }.toList()
            if (list.size > GenreCatalogLogic.FEATURED.size) {
                return State(list, fromMusicBrainz = true)
            }
        }
        return State(GenreCatalogLogic.BUILTIN_GENRES, fromMusicBrainz = false)
    }

    /** Ensures the MusicBrainz genre list has been fetched recently (cached 30 days on disk). */
    suspend fun ensureLoaded(force: Boolean = false) = lock.withLock {
        val fetchedAt = prefs.getLong(KEY_FETCHED_AT, 0L)
        val fresh = _state.value.fromMusicBrainz && (System.currentTimeMillis() - fetchedAt) < CACHE_TTL_MS
        if (!force && fresh) return@withLock
        _state.value = _state.value.copy(loading = true, failed = false)
        val fetched = withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url(MUSICBRAINZ_GENRES_URL)
                    .header("User-Agent", USER_AGENT)
                    .build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) null
                    else res.body.string().takeIf { it.isNotBlank() }?.let(GenreCatalogLogic::parseMusicBrainzText)
                }
            }.getOrNull()
        }
        if (fetched != null && fetched.size > GenreCatalogLogic.FEATURED.size) {
            prefs.edit()
                .putString(KEY_LIST, fetched.joinToString("\n"))
                .putLong(KEY_FETCHED_AT, System.currentTimeMillis())
                .apply()
            _state.value = State(fetched, fromMusicBrainz = true, loading = false, failed = false)
        } else {
            _state.value = _state.value.copy(loading = false, failed = !_state.value.fromMusicBrainz)
        }
    }

    companion object {
        const val MUSICBRAINZ_GENRES_URL = "https://musicbrainz.org/ws/2/genre/all?fmt=txt"
        private const val USER_AGENT = "PrismMusic/1.0 (https://github.com/Irobrine/Prismatica)"
        private const val KEY_LIST = "mb_genres_v1"
        private const val KEY_FETCHED_AT = "mb_genres_fetched_at"
        private const val CACHE_TTL_MS = 30L * 86_400_000L
    }
}
