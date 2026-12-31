package desktop.data

import android.content.Context
import com.prism.music.sync.SyncSignal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/** The wire form of [FavoriteArtist] (the phone's @Serializable data class, field for field). */
@Serializable
internal data class FavoriteWire(val id: String, val name: String, val thumbnail: String? = null, val at: Long = 0)

/**
 * What the listener chose about artists, on this computer: the ones they starred, the signature style picked for an
 * artist's name and the color picked for their page. Kept in the phone's `artist_prefs` preference file (as JSON text in
 * `<data>/prefs/artist_prefs.json`, the desktop's android.content.FilePrefs), with the phone's keys and value formats so
 * a backup or sync moves them between the two as they are:
 *
 * - `favorites`: a JSON list of [FavoriteArtist] (id, name, thumbnail?, at)
 * - `sig:<artist id>`: the signature style key (string)
 * - `col:<artist id>`: the page's color (int on the phone; text in the desktop's preference file)
 * - `stars_repaired_182`: whether the one-time repair of a too-large brought-over batch ran (boolean)
 */
class ArtistPrefs(context: Context) {
    constructor(dataDir: File) : this(DesktopSettings.prefsContext(dataDir))

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val listSerializer = ListSerializer(FavoriteWire.serializer())

    /** The listener's starred artists, newest first, as the phone keeps them. */
    val favorites = MutableStateFlow(readFavorites())

    /** Artist id -> signature style key. */
    val signatures = MutableStateFlow(readSignatures())

    /** Artist id -> their page's color; unset = the photo's. */
    val colors = MutableStateFlow(readColors())

    /** Re-reads the saved choices (after sync or a restored backup wrote the file). */
    fun reload() {
        favorites.value = readFavorites()
        signatures.value = readSignatures()
        colors.value = readColors()
    }

    private fun readFavorites(): List<FavoriteArtist> =
        prefs.getString(KEY_FAVORITES, null)?.let { text ->
            runCatching { json.decodeFromString(listSerializer, text) }.getOrNull()
        }?.filter { it.id.isNotBlank() }?.map { FavoriteArtist(it.id, it.name, it.thumbnail, it.at) } ?: emptyList()

    private fun wire(list: List<FavoriteArtist>): List<FavoriteWire> =
        list.map { FavoriteWire(it.id, it.name, it.thumbnail, it.at) }

    private fun saveFavorites(list: List<FavoriteArtist>) {
        favorites.value = list
        prefs.edit().putString(KEY_FAVORITES, json.encodeToString(listSerializer, wire(list))).apply()
    }

    private fun readSignatures(): Map<String, String> =
        prefs.all.filterKeys { it.startsWith(SIG) }.mapNotNull { (k, v) ->
            val value = (v as? String) ?: return@mapNotNull null
            k.removePrefix(SIG) to value
        }.toMap()

    private fun readColors(): Map<String, Int> =
        prefs.all.filterKeys { it.startsWith(COL) }.mapNotNull { (k, v) ->
            val value = when (v) {
                is Number -> v.toInt()
                is String -> v.toIntOrNull()
                else -> null
            } ?: return@mapNotNull null
            k.removePrefix(COL) to value
        }.toMap()

    fun isFavorite(id: String): Boolean = favorites.value.any { it.id == id }

    fun setFavorite(artist: FavoriteArtist, on: Boolean) {
        val rest = favorites.value.filterNot { it.id == artist.id }
        val next = if (on) listOf(artist.copy(at = System.currentTimeMillis())) + rest else rest
        saveFavorites(next)
        SyncSignal.changed()
    }

    /** Stars [artists] in one go, the last one first (as when they're starred one by one). */
    fun star(artists: List<FavoriteArtist>) {
        if (artists.isEmpty()) return
        val now = System.currentTimeMillis()
        val ids = artists.mapTo(HashSet()) { it.id }
        val next = artists.asReversed().distinctBy { it.id }.map { it.copy(at = now) } +
            favorites.value.filterNot { it.id in ids }
        saveFavorites(next)
        SyncSignal.changed()
    }

    /** Takes [ids] off the starred list in one go. */
    fun unstar(ids: Set<String>) {
        if (ids.isEmpty()) return
        val next = favorites.value.filterNot { it.id in ids }
        saveFavorites(next)
        SyncSignal.changed()
    }

    /**
     * GitHub #182 (1.7.7.1): bringing the YouTube Music library over starred every artist of every library song (~1,000
     * for one listener), not only the ones the account follows. Once, the stars that came in such a batch are taken off
     * unless [followed] (the account's subscriptions; null when they can't be had, e.g. signed out) has them; stars
     * given by hand stay. False when it has to wait (the subscriptions couldn't be asked); true once done.
     */
    val starsRepaired: Boolean get() = prefs.getBoolean(KEY_REPAIRED, false)

    fun repairBroughtStars(followed: Set<String>?, signedIn: Boolean): Boolean {
        if (prefs.getBoolean(KEY_REPAIRED, false)) return true
        if (signedIn && followed == null) return false
        val batch = broughtInBatch(favorites.value)
        unstar(batch.map { it.id }.filterTo(HashSet()) { followed == null || it !in followed })
        prefs.edit().putBoolean(KEY_REPAIRED, true).apply()
        return true
    }

    /** Null means Prism picks (by genre and audience). */
    fun signature(id: String): String? = signatures.value[id]

    fun setSignature(id: String, key: String?) {
        signatures.value = if (key == null) signatures.value - id else signatures.value + (id to key)
        prefs.edit().apply {
            if (key == null) remove(SIG + id) else putString(SIG + id, key)
        }.apply()
    }

    fun setColor(id: String, color: Int?) {
        colors.value = if (color == null) colors.value - id else colors.value + (id to color)
        prefs.edit().apply {
            if (color == null) remove(COL + id) else putInt(COL + id, color)
        }.apply()
    }

    companion object {
        const val PREFS_NAME = "artist_prefs"
        const val KEY_FAVORITES = "favorites"
        const val KEY_REPAIRED = "stars_repaired_182"
        const val SIG = "sig:"
        const val COL = "col:"

        /**
         * Stars that arrived as a batch: [MIN_BATCH] or more, each within [BATCH_GAP_MS] of the one before (bringing the
         * library over stars them milliseconds apart; a listener starring by hand never does ten in a row that fast).
         */
        internal fun broughtInBatch(list: List<FavoriteArtist>): List<FavoriteArtist> {
            val sorted = list.filter { it.at > 0 }.sortedBy { it.at }
            val out = ArrayList<FavoriteArtist>()
            var run = ArrayList<FavoriteArtist>()
            for (a in sorted) {
                if (run.isNotEmpty() && a.at - run.last().at > BATCH_GAP_MS) {
                    if (run.size >= MIN_BATCH) out += run
                    run = ArrayList()
                }
                run += a
            }
            if (run.size >= MIN_BATCH) out += run
            return out
        }

        internal const val MIN_BATCH = 10
        internal const val BATCH_GAP_MS = 5_000L
    }
}
