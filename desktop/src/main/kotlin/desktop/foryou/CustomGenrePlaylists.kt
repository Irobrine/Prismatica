package desktop.foryou

import android.content.FilePrefsContext
import android.content.SharedPreferences
import com.prism.music.R
import com.prism.music.data.foryou.MixMaker
import com.prism.music.data.meta.Genres
import com.prism.music.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import kotlin.math.abs

/**
 * Desktop port of the phone's data/foryou/CustomGenrePlaylists.kt. A listener-configured genre playlist in "Made for
 * you": any number, each targeting one or more genres from the MusicBrainz / Prism catalog.
 *
 * Stored in the phone's own preferences file (`prefs/custom_genre_playlists.json` on the desktop, key `list`, the same
 * JSON array of [CustomGenrePlaylist]). Pure helpers live in [CustomGenreLogic] so they are tested without storage.
 */
@Serializable
data class CustomGenrePlaylist(
    val id: String = newId(),
    val genres: List<String>,
    /** Optional custom name; blank uses an automatic title derived from [genres]. */
    val title: String = "",
    /** Optional custom cover accent color (ARGB); 0 picks a deterministic color from [genres]. */
    val color: Int = 0,
    /** Share of new discoveries (0.0 = library only, 0.5 = balanced, 0.85 = mostly new). */
    val freshShare: Double = 0.5,
) {
    val mixId: String get() = com.prism.music.data.foryou.MadeForYou.customGenre(id)

    fun resolvedTitle(formatSingle: (String) -> String = { tr(R.string.genre_mix_default, it) }): String =
        title.trim().ifEmpty { CustomGenreLogic.defaultTitle(genres, formatSingle) }

    fun resolvedColor(): Int = if (color != 0) color else CustomGenreLogic.defaultColor(genres)

    companion object {
        fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(10)
    }
}

/** Pure helpers for custom genre playlists (titles, colors, recipes, and genre matching). */
object CustomGenreLogic {
    val PALETTE: List<Int> = listOf(
        0xFFE0533D,
        0xFF3D7BE0,
        0xFF8E44AD,
        0xFF27AE60,
        0xFFD4A017,
        0xFFD6336C,
        0xFF00897B,
        0xFF5C6BC0,
        0xFFE67E22,
        0xFF455A64,
    ).map { it.toInt() }

    /** Automatic title when the user leaves the name blank. */
    fun defaultTitle(genres: List<String>, formatSingle: (String) -> String = { tr(R.string.genre_mix_default, it) }): String {
        val clean = genres.map { it.trim() }.filter { it.isNotEmpty() }
        return when (clean.size) {
            0 -> formatSingle(tr(R.string.genre_playlists_customize))
            1 -> formatSingle(clean[0])
            2 -> "${clean[0]} & ${clean[1]}"
            else -> "${clean[0]}, ${clean[1]} +${clean.size - 2}"
        }
    }

    /** Deterministic cover accent color from the selected genres. */
    fun defaultColor(genres: List<String>): Int {
        val key = genres.joinToString("|") { GenreCatalogLogic.normKey(it) }
        return PALETTE[abs(key.hashCode()) % PALETTE.size]
    }

    /** Mix recipe for a custom genre playlist. */
    fun recipe(playlist: CustomGenrePlaylist): MixMaker.Recipe = MixMaker.Recipe(
        id = playlist.mixId,
        size = 40,
        freshShare = playlist.freshShare.coerceIn(0.0, 1.0),
        seeds = 3,
        perArtist = 4,
    )

    private val coreByNorm: Map<String, String> = Genres.all.associateBy { GenreCatalogLogic.normKey(it) }

    /**
     * Splits [selectedGenres] into:
     * - [directCore]: Prism's 16 broad categories that were directly selected (e.g. "Jazz", "Rock", "Hip-Hop").
     * - [subgenres]: More specific MusicBrainz genres (e.g. "Shoegaze", "Synthwave", "Bossa Nova").
     */
    data class GenreSelection(
        val directCore: Set<String>,
        val subgenres: List<String>,
    ) {
        /** Broad Prism categories that encompass [subgenres], used as a fallback for library-only matching. */
        val fallbackCore: Set<String> get() = subgenres.mapNotNull { Genres.normalize(it) }.toSet()
        val hasSubgenres: Boolean get() = subgenres.isNotEmpty()
    }

    fun classify(selectedGenres: List<String>): GenreSelection {
        val core = LinkedHashSet<String>()
        val sub = ArrayList<String>()
        for (raw in selectedGenres) {
            val g = raw.trim()
            if (g.isEmpty()) continue
            val direct = coreByNorm[GenreCatalogLogic.normKey(g)]
            if (direct != null) core += direct else sub += g
        }
        return GenreSelection(core, sub)
    }
}

/**
 * Persistent store for the listener's customizable genre playlists in "Made for you", with the phone's prefs file and
 * key (`custom_genre_playlists`, `list`). Writes are immediate and whole-file atomic through the desktop FilePrefs.
 */
class CustomGenrePlaylists(private val prefs: SharedPreferences) {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(CustomGenrePlaylist.serializer())

    private fun load(): List<CustomGenrePlaylist> =
        prefs.getString(KEY_LIST, null)
            ?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }
            ?: emptyList()

    private val _playlists = MutableStateFlow(load())
    val playlists: StateFlow<List<CustomGenrePlaylist>> = _playlists.asStateFlow()

    fun reload() {
        _playlists.value = load()
    }

    fun byId(id: String): CustomGenrePlaylist? = _playlists.value.firstOrNull { it.id == id }

    fun byMixId(mixId: String): CustomGenrePlaylist? =
        if (com.prism.music.data.foryou.MadeForYou.isCustomGenre(mixId)) {
            byId(mixId.removePrefix(com.prism.music.data.foryou.MadeForYou.CUSTOM_GENRE_PREFIX))
        } else null

    /** Adds a new playlist or updates an existing one with the same [CustomGenrePlaylist.id]. */
    fun save(playlist: CustomGenrePlaylist): CustomGenrePlaylist {
        val cleaned = playlist.copy(
            genres = playlist.genres.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { GenreCatalogLogic.normKey(it) },
            title = playlist.title.trim(),
            freshShare = playlist.freshShare.coerceIn(0.0, 1.0),
        )
        require(cleaned.genres.isNotEmpty()) { tr(R.string.genre_playlists_pick_genres) }
        val current = _playlists.value.toMutableList()
        val idx = current.indexOfFirst { it.id == cleaned.id }
        if (idx >= 0) current[idx] = cleaned else current += cleaned
        persist(current)
        return cleaned
    }

    fun delete(id: String) {
        val next = _playlists.value.filterNot { it.id == id }
        if (next.size != _playlists.value.size) persist(next)
    }

    fun move(id: String, delta: Int) {
        val current = _playlists.value.toMutableList()
        val i = current.indexOfFirst { it.id == id }
        if (i < 0) return
        val j = (i + delta).coerceIn(0, current.lastIndex)
        if (i == j) return
        val item = current.removeAt(i)
        current.add(j, item)
        persist(current)
    }

    private fun persist(list: List<CustomGenrePlaylist>) {
        _playlists.value = list
        prefs.edit().putString(KEY_LIST, json.encodeToString(serializer, list)).apply()
    }

    companion object {
        const val PREFS_NAME = "custom_genre_playlists"
        const val KEY_LIST = "list"

        /** The store over the phone-compatible prefs file in `<dataDir>/prefs/custom_genre_playlists.json`. */
        fun open(dataDir: File): CustomGenrePlaylists =
            CustomGenrePlaylists(FilePrefsContext.shared(File(dataDir, "prefs")).getSharedPreferences(PREFS_NAME, 0))
    }
}
