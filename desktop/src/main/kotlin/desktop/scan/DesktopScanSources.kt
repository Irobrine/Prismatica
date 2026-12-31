package desktop.scan

import com.prism.music.data.SmartQuery
import com.prism.music.data.openHelper
import com.prism.music.data.model.Song
import desktop.data.DesktopDatabase
import androidx.sqlite.db.SimpleSQLiteQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The desktop's song sets for the scans, read from the library database (the phone's `SmartQuery.KNOWN` and song rows):
 * Library = liked, played or tagged songs; songs by id for the measure/analyse walks' form resolution and failure names.
 */
object DesktopScanSources {
    /** The Library set's song ids: the phone's SmartQuery.KNOWN (liked, played or tagged), in the database's order. */
    suspend fun libraryIds(database: DesktopDatabase?): List<String> {
        val db = database ?: return emptyList()
        return withContext(Dispatchers.IO) {
            runCatching {
                db.read { r ->
                    val q = SmartQuery.KNOWN.replace("SELECT s.*", "SELECT s.id")
                    r.openHelper.readableDatabase.query(SimpleSQLiteQuery(q)).use { c ->
                        buildList { while (c.moveToNext()) add(c.getString(0)) }
                    }
                }
            }.getOrDefault(emptyList())
        }
    }

    /** Songs by id from the database's `songs` table, in the order asked for (ids without a row omitted). */
    suspend fun songsByIds(database: DesktopDatabase?, ids: List<String>): List<Song> {
        val db = database ?: return emptyList()
        if (ids.isEmpty()) return emptyList()
        return withContext(Dispatchers.IO) {
            val out = LinkedHashMap<String, Song>()
            ids.chunked(500).forEach { chunk ->
                runCatching { db.read { r -> r.songs().getAll(chunk) } }.getOrNull()?.forEach { out[it.id] = it.toSong() }
            }
            ids.mapNotNull { out[it] }
        }
    }

    /** The Library set's songs (the phone's `songsOf(LIBRARY)`: known ids read in chunks of 500). */
    suspend fun librarySongs(database: DesktopDatabase?): List<Song> =
        songsByIds(database, libraryIds(database))
}
