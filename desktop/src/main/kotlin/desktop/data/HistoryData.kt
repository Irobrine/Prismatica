package desktop.data

import com.prism.music.R
import com.prism.music.data.HistorySearch
import com.prism.music.data.db.HistoryRow
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.PlayedSongNames
import com.prism.music.data.db.PrismDatabase
import com.prism.music.data.db.SongEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.Song
import com.prism.music.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Library → History's data: this computer's plays from the database ([DatabaseHistory]: live flows, full-history
 * search through the shared [HistorySearch], and removal/undo in one transaction), or, where the run has no database,
 * the plays [ListeningData] holds ([ListeningHistory], read-only). [of] picks the first, else the fallback.
 */
interface HistoryData {
    /** What a removal took: the plays as stored, and each song's "last played" before it (for Undo). */
    class Removed(val events: List<PlayEventEntity>, val lastPlayed: Map<String, Long>) {
        val count get() = events.size
    }

    /** Whether plays can be removed here (a database); the fallback only lists them. */
    val canRemove: Boolean get() = false

    /** The latest [limit] plays of at least [minMs], newest first, live as plays are added or removed. */
    fun rows(limit: Int, minMs: Long = 0): Flow<List<HistoryRow>>

    /** The matching songs' plays from the whole of History, newest first, up to [limit]. */
    suspend fun search(query: String, limit: Int, minMs: Long = 0): List<HistoryRow>

    /** Every distinct song in History (or every matching song when [query] is non-blank), newest play first. */
    suspend fun allSongs(query: String, minMs: Long = 0): List<Song>

    /** Takes the plays [ids] out, keeping them for Undo; null when none was there. */
    suspend fun remove(ids: Collection<Long>): Removed? = null

    /** Takes every play of [songId] out, keeping them for Undo; null when none was there. */
    suspend fun removeAllOfSong(songId: String): Removed? = null

    /** Undo: the same plays back (same ids) and each song's "last played" unless it was played since. */
    suspend fun restore(removed: Removed) {}

    companion object {
        /** [history] when the run has one, else the [listening] plays as a read-only history. */
        fun of(history: HistoryData?, listening: ListeningData): HistoryData = history ?: ListeningHistory(listening)

        val None: HistoryData = ListeningHistory(ListeningData.None)
    }
}

/** Convenience alias for [HistoryData.Removed], matching the phone's HistoryRemoval.Removed. */
typealias HistoryRemoved = HistoryData.Removed

/**
 * This computer's plays in [database] (`play_events`), the phone's History: live rows, search and transactional undo.
 * [onRemoved] and [onRestored] run after the database transaction has finished (never inside its lock), as the phone's
 * HistoryRemoval tells sync: plays removed here go on the other devices too, and Undo writes them again.
 */
class DatabaseHistory(
    private val database: DesktopDatabase,
    private val onRemoved: (List<PlayEventEntity>) -> Unit = {},
    private val onRestored: (List<PlayEventEntity>, Map<String, SongEntity>) -> Unit = { _, _ -> },
) : HistoryData {
    override val canRemove: Boolean get() = true

    override fun rows(limit: Int, minMs: Long): Flow<List<HistoryRow>> =
        database.live { db -> db.plays().historyFlow(limit, minMs) }

    override suspend fun search(query: String, limit: Int, minMs: Long): List<HistoryRow> = withContext(Dispatchers.IO) {
        database.read { db ->
            val dao = db.plays()
            if (query.isBlank()) dao.historyFlow(limit, minMs).first()
            else {
                val ids = HistorySearch.match(HistorySearch.Index(dao.playedSongNames(minMs)), query)
                if (ids.isEmpty()) emptyList() else HistorySearch.rows(dao, ids, limit, minMs)
            }
        }
    }

    override suspend fun allSongs(query: String, minMs: Long): List<Song> = withContext(Dispatchers.IO) {
        database.read { db -> HistorySearch.allSongs(db.plays(), query, minMs) }
    }

    override suspend fun remove(ids: Collection<Long>): HistoryData.Removed? {
        if (ids.isEmpty()) return null
        val list = ids.distinct()
        val removed = withContext(Dispatchers.IO) {
            runCatching { database.write { db -> removeInDb(db, list) } }.getOrNull()
        }
        if (removed != null) runCatching { onRemoved(removed.events) }
        return removed
    }

    override suspend fun removeAllOfSong(songId: String): HistoryData.Removed? {
        val removed = withContext(Dispatchers.IO) {
            runCatching {
                database.write { db ->
                    val ids = db.plays().idsOfSong(songId)
                    if (ids.isEmpty()) null else removeInDb(db, ids)
                }
            }.getOrNull()
        }
        if (removed != null) runCatching { onRemoved(removed.events) }
        return removed
    }

    private suspend fun removeInDb(db: PrismDatabase, list: List<Long>): HistoryData.Removed? {
        val plays = db.plays()
        val events = list.chunked(CHUNK).flatMap { plays.byIds(it) }
        if (events.isEmpty()) return null
        if (list.size == 1) plays.deleteById(list[0]) else list.chunked(CHUNK).forEach { plays.deleteByIds(it) }
        val before = HashMap<String, Long>()
        for ((songId, gone) in events.groupBy { it.songId }) {
            val song = db.songs().get(songId) ?: continue
            before[songId] = song.lastPlayed
            // "Last played" is written as a song starts, its play as it ends: a later time is a later start.
            if (song.lastPlayed > gone.maxOf { it.timestamp }) continue
            db.songs().touch(songId, plays.lastPlayOf(songId) ?: 0L)
        }
        return HistoryData.Removed(events, before)
    }

    override suspend fun restore(removed: HistoryData.Removed) {
        withContext(Dispatchers.IO) {
            database.write { db ->
                db.plays().reinsert(removed.events)
                for ((songId, at) in removed.lastPlayed) {
                    val now = db.songs().get(songId)?.lastPlayed ?: continue
                    if (at > now) db.songs().touch(songId, at)
                }
            }
        }
        runCatching {
            val songs = withContext(Dispatchers.IO) {
                database.read { db ->
                    removed.events.map { it.songId }.distinct().chunked(CHUNK).flatMap { db.songs().getAll(it) }.associateBy { it.id }
                }
            }
            onRestored(removed.events, songs)
        }
    }

    private companion object {
        const val CHUNK = 500
    }
}

/** [ListeningData]'s plays shown as History where this run has no database (read-only: removal returns null). */
class ListeningHistory(private val listening: ListeningData) : HistoryData {
    private suspend fun plays(minMs: Long): List<HistoryRow> =
        runCatching { listening.plays(minMs) }.getOrDefault(emptyList())
            .sortedByDescending { it.at }
            .mapIndexed { i, p -> HistoryRow(playedAt = p.at, playedFor = p.ms, song = p.song.toEntity(), eventId = -(i + 1L)) }

    override fun rows(limit: Int, minMs: Long): Flow<List<HistoryRow>> = flow {
        emit(playRows(limit, minMs))
    }

    private suspend fun playRows(limit: Int, minMs: Long): List<HistoryRow> = plays(minMs).take(limit)

    override suspend fun search(query: String, limit: Int, minMs: Long): List<HistoryRow> = withContext(Dispatchers.IO) {
        val rows = plays(minMs)
        if (query.isBlank()) return@withContext rows.take(limit)
        val ids = HistorySearch.match(HistorySearch.Index(namesOf(rows.map { it.song.toSong() })), query).toHashSet()
        if (ids.isEmpty()) emptyList() else rows.filter { it.song.id in ids }.take(limit)
    }

    override suspend fun allSongs(query: String, minMs: Long): List<Song> = withContext(Dispatchers.IO) {
        val songs = plays(minMs).map { it.song.toSong() }.distinctBy { it.id }
        if (query.isBlank()) songs
        else {
            val ids = HistorySearch.match(HistorySearch.Index(namesOf(songs)), query).toHashSet()
            songs.filter { it.id in ids }
        }
    }

    private fun namesOf(songs: List<Song>): List<PlayedSongNames> =
        songs.map { PlayedSongNames(it.id, it.title, it.artistText, it.album?.title) }
}

/** One row of History: a play, or a run of plays of the same song one after another. */
data class HistoryEntry(val song: Song, val at: Long, val times: Int, val ids: List<Long> = emptyList())

/** The start of the day before [day] by the calendar: a day is 23 or 25 hours when the clocks change. */
fun dayBefore(day: Long): Long = Calendar.getInstance().apply {
    timeInMillis = day
    add(Calendar.DAY_OF_YEAR, -1)
}.timeInMillis

/** Local midnight of the day [at] falls on. */
internal fun dayStart(at: Long): Long = Calendar.getInstance().apply {
    timeInMillis = at
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

private fun historyDatePattern(locale: Locale): String {
    val raw = tr(R.string.eeedmmmyyyy)
    val normalized = raw.replace("EEEdMMMyyyy", "EEE, MMM d, yyyy").let { if (it == raw && !it.any { c -> !c.isLetter() }) "EEE, MMM d, yyyy" else it }
    return normalized.ifBlank { "EEE, MMM d, yyyy" }
}

/**
 * Plays under day headings (Today, Yesterday, the weekday, then the date), repeats in a row folded into one (the
 * phone's historyByDay). [rows] are newest first.
 */
fun historyByDay(rows: List<HistoryRow>, now: Long = System.currentTimeMillis()): List<Pair<String, List<HistoryEntry>>> {
    val calendar = Calendar.getInstance()
    fun startOf(at: Long): Long = calendar.apply {
        timeInMillis = at
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val entries = mutableListOf<HistoryEntry>()
    for (r in rows) {
        val last = entries.lastOrNull()
        if (last != null && last.song.id == r.song.id && startOf(last.at) == startOf(r.playedAt)) {
            entries[entries.lastIndex] = last.copy(times = last.times + 1, ids = last.ids + r.eventId)
        } else {
            entries += HistoryEntry(r.song.toSong(), r.playedAt, 1, listOf(r.eventId))
        }
    }
    val locale = Locale.getDefault()
    val today = startOf(now)
    val yesterday = dayBefore(today)
    val dayMs = 86_400_000L
    val dateFormat = runCatching { SimpleDateFormat(historyDatePattern(locale), locale) }.getOrElse { SimpleDateFormat("EEE, MMM d, yyyy", locale) }
    val weekday = SimpleDateFormat("EEEE", locale)
    return entries.groupBy { startOf(it.at) }.map { (day, list) ->
        val title = when {
            day >= today -> tr(R.string.today)
            day >= yesterday -> tr(R.string.yesterday)
            day > today - 7 * dayMs -> weekday.format(Date(day))
            else -> dateFormat.format(Date(day))
        }
        title to list
    }
}
