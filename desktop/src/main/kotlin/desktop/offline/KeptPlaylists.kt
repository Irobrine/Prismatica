package desktop.offline

import android.content.SharedPreferences
import com.prism.music.data.PrismLibrary
import com.prism.music.data.model.Song
import com.prism.music.download.PlaylistDownloads
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Playlists kept downloaded (B23, the phone's KeptPlaylists, #298): new songs in a playlist downloaded with Download come
 * down by themselves, at most once an hour per YouTube playlist ([PlaylistDownloads.readDue]). Prism's own playlists are
 * read from this computer, with no hourly wait and no read time kept. Skipped and failed songs are left alone; nothing
 * is ever deleted here; and a download the listener deleted stays deleted (each kept list has a short record of those, in
 * the phone's "kept_playlists" prefs, under "deleted:<id>") until the song leaves the list, is downloaded again, or the
 * list stops being kept. The list of kept playlists is the phone's setting (`kept_playlists`).
 */
class KeptPlaylists(
    private val reads: SharedPreferences,
    private val kept: () -> Set<String>,
    private val setKept: (key: String, keep: Boolean) -> Unit,
    private val downloads: DesktopDownloads,
    /** A playlist's songs, and whether that is all of it; null when it can't be read. */
    private val readList: suspend (String) -> Pair<List<Song>, Boolean>?,
    private val mayFetch: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    /** One of Prism's own playlists' songs ([desktop.library.OwnLibrary.songsOf]); null when not here or not available. */
    private val readOwn: (suspend (String) -> Pair<List<Song>, Boolean>?)? = null,
    /** What one of Prism's own playlists holds now, without working out smart rules (used when a song is deleted). */
    private val ownSongs: ((String) -> List<Song>?)? = null,
) {
    private val lock = Any()
    /** Goes up as every download is deleted: a read that started before that doesn't bring any of them back. */
    private val stops = AtomicInteger(0)

    init {
        downloads.onDeletedByListener = ::noteDeleted
        downloads.onAsked = ::forgive
        downloads.onStopAll = ::stopAll
    }

    /** Keeps [id] from now on (its songs come down with [sync]), or stops, leaving its downloads as they are. */
    fun set(id: String, keep: Boolean) {
        val key = PlaylistDownloads.keepKey(id)
        val was = key in kept()
        setKept(key, keep)
        if (was != keep) com.prism.music.sync.SyncSignal.changed()
        // Asked to keep it: all of it, what was deleted before included.
        synchronized(lock) { reads.edit().remove(DELETED + key).remove(key).apply() }
    }

    fun isKept(id: String) = PlaylistDownloads.keepKey(id) in kept()

    /** Every download deleted: nothing stays kept, or the next look at each list would fetch all of it again. */
    fun stopAll() {
        stops.incrementAndGet()
        val lists = kept()
        lists.forEach { setKept(it, false) }
        if (lists.isNotEmpty()) com.prism.music.sync.SyncSignal.changed()
        synchronized(lock) {
            val e = reads.edit()
            reads.all.keys.filter { it.startsWith(DELETED) }.forEach(e::remove)
            e.apply()
        }
    }

    /** The listener deleted these downloads: the lists kept now leave them out from here on. */
    fun noteDeleted(ids: Set<String>) {
        val lists = kept()
        if (lists.isEmpty() || ids.isEmpty()) return
        val since = stops.get()
        synchronized(lock) {
            if (since != stops.get() || kept().isEmpty()) return
            val e = reads.edit()
            for (id in lists) {
                // One of Prism's own says what's on it. A YouTube one isn't asked here: its next read drops what isn't.
                if (PrismLibrary.isPrismList(id)) {
                    val on = runCatching { ownSongs?.invoke(id)?.any { it.id in ids } == true }.getOrDefault(false)
                    if (!on) continue
                }
                e.putStringSet(DELETED + id, deleted(id) + ids)
            }
            e.apply()
        }
    }

    /** Downloaded again: wanted after all, on every list. */
    fun forgive(ids: Set<String>) {
        if (kept().isEmpty()) return
        val since = stops.get()
        synchronized(lock) {
            if (since != stops.get() || kept().isEmpty()) return
            val e = reads.edit()
            for (key in reads.all.keys) {
                if (!key.startsWith(DELETED)) continue
                val had = reads.getStringSet(key, null).orEmpty()
                if (had.any { it in ids }) e.putStringSet(key, had - ids)
            }
            e.apply()
        }
    }

    private fun deleted(id: String): Set<String> = reads.getStringSet(DELETED + id, null).orEmpty()

    /** Every kept playlist not read lately. */
    suspend fun syncAll() {
        if (!mayFetch()) return
        val since = stops.get()
        for (id in kept()) {
            try { sync(id, since = since) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Next time. */ }
        }
    }

    /** Prism's own kept playlists, looked at now (their lists changed): no hourly wait for them. */
    suspend fun syncPrismLists() {
        if (!mayFetch()) return
        val since = stops.get()
        for (id in kept()) {
            if (!PrismLibrary.isPrismList(id)) continue
            try { sync(id, since = since) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Next time. */ }
        }
    }

    /**
     * Reads [id] (a YouTube playlist when due, or [force]; one of Prism's own always) and fetches what it has that isn't
     * here yet. A read that fails or comes back empty isn't marked with a read time, so it is asked for at the next check
     * rather than in an hour; a Prism playlist that's gone stops being kept.
     */
    suspend fun sync(id: String, force: Boolean = false, since: Int = stops.get()) {
        if (!mayFetch()) return
        if (since != stops.get()) return
        val key = PlaylistDownloads.keepKey(id)
        val time = now()
        val mine = PrismLibrary.isPrismList(key)
        val read: Pair<List<Song>, Boolean>
        if (mine) {
            val reader = readOwn ?: return
            val own = try { reader(key) } catch (e: CancellationException) { throw e } catch (_: Exception) { return }
            if (own == null) {
                // One of Prism's own, deleted: nothing left to keep.
                if (since == stops.get()) set(key, false)
                return
            }
            read = own
        } else {
            if (!force && !PlaylistDownloads.readDue(reads.getLong(key, 0L), time)) return
            val listed = try { readList(key) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (listed == null) return
            read = listed
        }
        if (since != stops.get()) return
        val (songs, whole) = read
        if (whole && songs.isNotEmpty()) synchronized(lock) {
            if (since == stops.get()) {
                val had = deleted(key)
                val left = PlaylistDownloads.stillDeleted(had, songs, emptyMap())
                if (left.size != had.size) reads.edit().putStringSet(DELETED + key, left).apply()
            }
        }
        val fetched = try { fetch(key, songs, since) } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        if (!fetched || since != stops.get()) return
        // Marked only once the read and the check both paid off, so a failure costs a check, not the hour. Prism's own
        // playlists are read from this computer, so they keep no read time.
        if (!mine) synchronized(lock) {
            if (since == stops.get()) reads.edit().putLong(key, time).apply()
        }
    }

    /** L3 (the phone's KeptPlaylists.added): songs just added in Prism to [playlistId] come down now when it's kept. */
    fun added(playlistId: String, songs: List<Song>) {
        val since = stops.get()
        val key = PlaylistDownloads.keptFor(playlistId, kept()) ?: return
        if (!mayFetch() || songs.isEmpty() || since != stops.get()) return
        runCatching { fetch(key, songs, since) }
    }

    /** The songs an open page has loaded already: no read of the playlist, just what's on it. */
    fun fromPage(id: String, songs: List<Song>) {
        val since = stops.get()
        val key = PlaylistDownloads.keepKey(id)
        if (key !in kept() || !mayFetch() || since != stops.get()) return
        runCatching { fetch(key, songs, since) }
    }

    /** Queues what [songs] still needs; false when a delete-all happened during the read or the queueing. */
    private fun fetch(id: String, songs: List<Song>, since: Int = stops.get()): Boolean {
        if (since != stops.get()) return false
        val deleted = synchronized(lock) {
            if (since != stops.get()) return false
            deleted(id)
        }
        val todo = PlaylistDownloads.toFetch(
            songs, downloads.skips.value, emptyMap(), downloads.knownIds(), downloads.failedIds(), deleted,
        )
        if (since != stops.get()) return false
        if (todo.isEmpty()) return true
        downloads.downloadMany(todo)
        // stopAll may have landed while downloadMany was queueing them (Delete all / clear manual downloads removed
        // the list's entries meanwhile): take back everything this fetch just queued.
        if (since != stops.get()) {
            runCatching { downloads.removeMany(todo.map { it.id }.toSet(), byListener = false) }
            return false
        }
        return true
    }

    companion object {
        const val PREFS = "kept_playlists"
        private const val DELETED = "deleted:"
    }
}
