package desktop.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** An artist the listener starred, read from the synced `artist_prefs` preferences. */
data class StarredArtist(val id: String, val name: String = "", val thumbnail: String? = null, val at: Long = 0)

/**
 * The listener's starred artists as this computer has them: `prefs/artist_prefs.json` (the phone's `artist_prefs`
 * SharedPreferences file, its `favorites` value a JSON list of FavoriteArtist, as desktop.data.backup writes and
 * restores it). Safe to call from any thread and with a missing or broken file: it then has no favorites.
 */
class ArtistFavorites(private val file: File) {
    @Volatile private var cached: List<StarredArtist> = emptyList()
    @Volatile private var stamp: Pair<Long, Long>? = null

    @Synchronized
    fun favorites(): List<StarredArtist> {
        val f = file
        if (!f.isFile) {
            stamp = null
            cached = emptyList()
            return cached
        }
        val s = f.lastModified() to f.length()
        if (s == stamp) return cached
        val list = read(f)
        stamp = s
        cached = list
        return list
    }

    /** The starred artists' ids. */
    fun ids(): Set<String> = favorites().mapTo(LinkedHashSet()) { it.id }

    fun isFavorite(id: String): Boolean = favorites().any { it.id == id }

    companion object {
        const val PREFS = "artist_prefs"
        const val KEY = "favorites"

        /** The starred artists' file in [dataDir] (`<data>/prefs/artist_prefs.json`). */
        fun default(dataDir: File): ArtistFavorites = ArtistFavorites(File(File(dataDir, "prefs"), "$PREFS.json"))

        /** Reads the favorites from [file]; empty when it is missing or can't be read. */
        fun read(file: File): List<StarredArtist> =
            runCatching { if (file.isFile) parse(file.readText()) else emptyList() }.getOrDefault(emptyList())

        /** The starred artist ids in [file]. */
        fun ids(file: File): Set<String> = read(file).mapTo(LinkedHashSet()) { it.id }

        /**
         * The favorites in [text]: either the desktop prefs file (`{"favorites": "[...]"}` with the phone's JSON list
         * as text, or a JSON array value), or a bare JSON array. Anything else, and any entry without an id, is skipped.
         */
        internal fun parse(text: String): List<StarredArtist> {
            if (text.isBlank()) return emptyList()
            val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return emptyList()
            return when (root) {
                is JsonArray -> fromArray(root)
                is JsonObject -> when (val value = root[KEY]) {
                    is JsonPrimitive -> if (value.isString) runCatching { Json.parseToJsonElement(value.content) }.getOrNull()?.let { el ->
                        if (el is JsonArray) fromArray(el) else emptyList()
                    } ?: emptyList() else emptyList()
                    is JsonArray -> fromArray(value)
                    else -> emptyList()
                }
                else -> emptyList()
            }
        }

        private fun fromArray(array: JsonArray): List<StarredArtist> {
            val out = ArrayList<StarredArtist>()
            for (el in array) {
                val o = el as? JsonObject ?: continue
                val id = (o["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: continue
                val name = (o["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                val thumb = (o["thumbnail"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val at = (o["at"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                out += StarredArtist(id, name, thumb, at)
            }
            return out.distinctBy { it.id }
        }
    }
}
