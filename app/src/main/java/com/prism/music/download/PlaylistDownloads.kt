package com.prism.music.download

import android.content.Context
import android.util.Log
import com.prism.music.AppContainer
import com.prism.music.data.PrismLibrary
import com.prism.music.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Downloading a whole list: which of its songs count (#221) and what keeping it downloaded still has to fetch (#298).
 * Pure, so what decides a playlist's downloads can be tested without a phone.
 */
object PlaylistDownloads {
    /** [id] was marked to skip, itself or (for a video row) the song it comes down as. */
    fun isSkipped(id: String, skipped: Set<String>, standIns: Map<String, String>): Boolean =
        id in skipped || standIns[id]?.let { it in skipped } == true

    /** The songs a list's download means: all but the skipped. */
    fun wanted(songs: List<Song>, skipped: Set<String>, standIns: Map<String, String>): List<Song> =
        if (skipped.isEmpty()) songs else songs.filterNot { isSkipped(it.id, skipped, standIns) }

    /** A list counts as downloaded when every song it wants is here; one with nothing it wants doesn't. */
    fun allDownloaded(songs: List<Song>, skipped: Set<String>, standIns: Map<String, String>, done: (String) -> Boolean): Boolean {
        val want = wanted(songs, skipped, standIns)
        return want.isNotEmpty() && want.all { done(it.id) }
    }

    /**
     * What keeping a list downloaded still has to fetch: its wanted songs with no download of any kind yet. One that
     * failed before is left for Failed downloads ([failed] and failed entries in [known]), so a song YouTube won't serve
     * isn't asked for again each time the list is looked at. Nor is one the listener [deleted] while the list was kept.
     */
    fun toFetch(
        songs: List<Song>, skipped: Set<String>, standIns: Map<String, String>, known: Set<String>, failed: Set<String>,
        deleted: Set<String> = emptySet(),
    ): List<Song> = wanted(songs, skipped, standIns).filter { s ->
        val kept = standIns[s.id] ?: s.id
        !s.isLocal && !s.isRss && !s.isLive && s.id !in known && kept !in known && s.id !in failed && kept !in failed &&
            s.id !in deleted && kept !in deleted
    }

    /** A list's record of what was deleted, once all of the list has been read: what's left the list needn't stay in it. */
    fun stillDeleted(deleted: Set<String>, songs: List<Song>, standIns: Map<String, String>): Set<String> {
        val on = songs.flatMapTo(HashSet()) { listOfNotNull(it.id, standIns[it.id]) }
        return deleted.filterTo(HashSet()) { it in on }
    }

    /** May a kept list be read and fetched now: online, on Wi-Fi if downloads wait for that, and not with Data saver. */
    fun mayFetch(online: Boolean, metered: Boolean, wifiOnly: Boolean, dataSaving: Boolean = false) =
        online && (!metered || !wifiOnly) && !dataSaving

    /** How a playlist is remembered, whichever way it was opened ("VLPL…" or "PL…"). */
    fun keepKey(id: String) = id.removePrefix("VL")

    /** L3 (1.8.8.5, #608): the kept list a song was just added to ([playlistId], either spelling), or null. */
    fun keptFor(playlistId: String, kept: Set<String>): String? = keepKey(playlistId).takeIf { it in kept }

    /** Whether a playlist can be kept: a mix is different every time it's opened. */
    fun canKeep(id: String) = !PrismLibrary.isMix(id) && keepKey(id) != "LM"

    /** A YouTube playlist is read again at most this often by itself, since each read is a request. */
    const val READ_GAP_MS = 60 * 60_000L

    fun readDue(lastRead: Long, now: Long) = now - lastRead >= READ_GAP_MS || lastRead > now
}

/**
 * Songs marked to skip when a whole list downloads (#221), by song id, wherever they're listed: the same song stays
 * skipped in another playlist, and Failed downloads has no playlist to name. A song downloaded by itself still downloads.
 */
class DownloadSkips(context: Context) {
    private val prefs = context.getSharedPreferences("download_skips", Context.MODE_PRIVATE)
    private val _ids = MutableStateFlow<Set<String>>(prefs.all.keys.toSet())
    val ids: StateFlow<Set<String>> = _ids

    fun set(id: String, skip: Boolean) {
        if (skip) prefs.edit().putBoolean(id, true).apply() else prefs.edit().remove(id).apply()
        _ids.value = if (skip) _ids.value + id else _ids.value - id
    }

    fun removeAll(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val editor = prefs.edit()
        ids.forEach(editor::remove)
        editor.apply()
        _ids.value = _ids.value - ids.toSet()
    }
}

/**
 * Playlists kept downloaded (#298, idea and first version by stuntsnakee in PR #304): new songs in a chosen playlist come
 * down by themselves. Following the Wi-Fi-only setting, this doesn't even read the playlist while it would have to wait.
 * Skipped songs ([DownloadSkips]) and failed ones are left alone. Nothing is ever deleted here: a song taken out of the
 * playlist keeps its download. And a download the listener deleted stays deleted: each kept list has a short record of
 * those, in the same prefs as its reads (so it's in backups with Downloads), until the song leaves the list, is
 * downloaded again, or the list stops being kept.
 */
class KeptPlaylists(private val c: AppContainer) {
    private val reads by lazy { c.app.getSharedPreferences("kept_playlists", Context.MODE_PRIVATE) }
    private val deletedLock = Any()
    /** Goes up as every download is deleted: a read that started before that doesn't bring any of them back. */
    @Volatile private var stops = 0

    private fun kept() = c.settings.current.behavior.keptPlaylists

    /**
     * The video → song pairs downloads go by: the ones here already (a video downloaded as its song, #315), and — with
     * "Songs, not videos: Everywhere" — the ones "Update music videos" keeps for the lists. A kept playlist then keeps
     * the song that plays, not the video's own sound.
     */
    private fun standIns(): Map<String, String> {
        val pairs = if (c.player.songsEverywhere()) c.videoListSongs.pairs().mapValues { it.value.id } else emptyMap()
        return if (pairs.isEmpty()) c.downloadStandIns.value else c.downloadStandIns.value + pairs
    }

    /**
     * Checks the kept playlists the phone already has (their session or kept copy, no requests) now: after "Update music
     * videos" kept songs for their videos, so those songs come down without waiting for the next hourly check. A kept
     * playlist whose songs aren't on the phone is left for its next check, which reads it.
     */
    fun checkCached() {
        if (!mayFetch()) return
        c.scope.launch(Dispatchers.IO) {
            for (id in kept()) {
                val songs = if (id.startsWith(PrismLibrary.PREFIX)) c.prismLibrary.list(id)?.songs.orEmpty()
                else c.playlistSongs.cached(id).orEmpty()
                if (songs.isNotEmpty()) runCatching { fetch(id, songs) }
            }
        }
    }

    private fun mayFetch() = PlaylistDownloads.mayFetch(
        c.network.isOnline(), c.network.metered.value, c.settings.current.downloadWifiOnly, c.dataSaving(),
    )

    /** Keeps [id] from now on, starting with what it has now (or stops, leaving its downloads as they are). */
    fun set(id: String, keep: Boolean) {
        val key = PlaylistDownloads.keepKey(id)
        val was = key in kept()
        c.settings.setKeptPlaylist(key, keep)
        if (was != keep) com.prism.music.sync.SyncSignal.changed()
        // Asked to keep it: all of it, what was deleted before included.
        synchronized(deletedLock) { reads.edit().remove(DELETED + key).apply() }
        if (keep) c.scope.launch(Dispatchers.IO) { runCatching { sync(key, now = true) } }
    }

    /** Every download deleted: nothing stays kept, or the next look at each list would fetch all of it again. */
    fun stopAll() {
        stops++
        val lists = kept()
        lists.forEach { c.settings.setKeptPlaylist(it, false) }
        if (lists.isNotEmpty()) com.prism.music.sync.SyncSignal.changed()
        if (lists.isEmpty()) return
        synchronized(deletedLock) {
            val e = reads.edit()
            reads.all.keys.filter { it.startsWith(DELETED) }.forEach(e::remove)
            e.apply()
        }
    }

    /** The listener deleted these downloads: the lists kept now leave them out from here on. */
    fun noteDeleted(ids: Set<String>) {
        val lists = kept()
        if (lists.isEmpty() || ids.isEmpty()) return
        val standIns = c.downloadStandIns.value
        synchronized(deletedLock) {
            val e = reads.edit()
            for (id in lists) {
                // One of Prism's own says what's on it. A YouTube one isn't asked here: its next read drops what isn't.
                val mine = id.startsWith(PrismLibrary.PREFIX)
                if (mine && c.prismLibrary.list(id)?.songs?.any { it.id in ids || standIns[it.id] in ids } != true) continue
                e.putStringSet(DELETED + id, deleted(id) + ids)
            }
            e.apply()
        }
    }

    /** Downloaded again: wanted after all, on every list. */
    fun forgive(ids: Set<String>) {
        if (kept().isEmpty()) return
        synchronized(deletedLock) {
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

    /** While any playlist is kept: each time downloads may run again, on a slow timer, and when a song goes into one of Prism's own. */
    suspend fun watch(): Unit = coroutineScope {
        // Not with Prism's own start, nor before the first song has come in.
        delay(START_WAIT_MS)
        launch {
            combine(c.network.online, c.network.metered, c.settings.flow.map { it.downloadWifiOnly }.distinctUntilChanged()) { on, metered, wifiOnly ->
                PlaylistDownloads.mayFetch(on, metered, wifiOnly) && !c.dataSaving()
            }.distinctUntilChanged().collectLatest { may ->
                if (may) {
                    if (!c.visible.value && !isCharging()) c.visible.first { it }
                    c.quietNetwork()
                    syncAll()
                }
            }
        }
        // The player keeps the process (and this) alive for days on a steady network, where nothing else changes:
        // look again on a timer, since each list is only read once an hour anyway. Off-screen on battery, wait until
        // Prism is visible again instead of polling large playlists overnight.
        launch {
            while (true) {
                delay(PlaylistDownloads.READ_GAP_MS / 2)
                if (!c.visible.value && !isCharging()) c.visible.first { it }
                if (mayFetch()) {
                    c.quietNetwork()
                    runCatching { syncAll() }.onFailure { Log.w(TAG, "kept playlists: couldn't check", it) }
                }
            }
        }
        launch {
            c.prismLibrary.lists.drop(1).collectLatest {
                delay(2_000)
                if (mayFetch()) kept().filter { it.startsWith(PrismLibrary.PREFIX) }.forEach { id -> runCatching { sync(id) } }
            }
        }
    }

    private fun isCharging(): Boolean = runCatching {
        val battery = c.app.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        (battery?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }.getOrDefault(false)

    /** Every kept playlist, those on YouTube only when they haven't been read lately. */
    suspend fun syncAll() = withContext(Dispatchers.IO) {
        if (!mayFetch()) return@withContext
        val since = stops
        for (id in kept()) {
            try { sync(id, since = since) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Next time. */ }
        }
    }

    /**
     * L3 (1.8.8.5, #608): songs just added in Prism to [playlistId]: when it's kept downloaded they come down now, not at
     * its next read (an hour away at the least). Prism's own lists are already watched ([watch]).
     */
    fun added(playlistId: String, songs: List<Song>) {
        val key = PlaylistDownloads.keptFor(playlistId, kept()) ?: return
        if (!mayFetch() || songs.isEmpty()) return
        runCatching { fetch(key, songs) }
    }

    /** The songs an open page (or Library → Songs) has loaded already: no request for the playlist, just what's on it. */
    fun fromPage(id: String, songs: List<Song>) {
        val key = PlaylistDownloads.keepKey(id)
        if (key !in kept() || !mayFetch()) return
        fetch(key, songs)
    }

    private suspend fun sync(id: String, now: Boolean = false, since: Int = stops) {
        if (!mayFetch()) {
            Log.d(TAG, "kept $id: not now, the network waits")
            return
        }
        var whole = true
        var count: Int? = null
        val mine = id.startsWith(PrismLibrary.PREFIX)
        val readAt = System.currentTimeMillis()
        val songs = if (mine) {
            // One of Prism's own, deleted: nothing left to keep.
            val list = c.prismLibrary.list(id)
            if (list == null) set(id, false)
            list?.songs.orEmpty()
        } else {
            if (!now && !PlaylistDownloads.readDue(reads.getLong(id, 0L), readAt)) {
                Log.d(TAG, "kept $id: read not due yet")
                return
            }
            try {
                // As Library → Songs reads it (AppContainer.playlistSongs): the first page, and only the songs added
                // since the copy kept on the phone, when the page shows that's all that changed. Every hour used to
                // read the whole playlist, page after page, for a playlist that hadn't changed.
                val first = c.ytm.playlist(id)
                val kept = c.playlistSongsCache.read(id)
                val read = if (kept == null) com.prism.music.data.readPlaylist(first, c.ytm::playlistPage)
                else com.prism.music.data.refreshPlaylist(
                    first = first,
                    cached = kept,
                    newestPage = c.ytm::playlistPage,
                    readAll = { com.prism.music.data.readPlaylist(first, c.ytm::playlistPage) },
                )
                // One cut short (a page that didn't come, or past the most read) isn't the whole list.
                whole = read.complete && read.songs.size < com.prism.music.data.PlaylistSongs.MAX
                count = read.count
                read.songs
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not marked: a read that didn't come is asked for again at the next check, not in an hour.
                Log.w(TAG, "kept $id: the playlist couldn't be read", e)
                return
            }
        }
        if (since != stops) return
        if (whole && songs.isNotEmpty()) synchronized(deletedLock) {
            val had = deleted(id)
            val left = PlaylistDownloads.stillDeleted(had, songs, c.downloadStandIns.value)
            if (left.size != had.size) reads.edit().putStringSet(DELETED + id, left).apply()
        }
        // The same read is Library → Songs' copy too: no second request when that tab opens.
        if (whole) c.playlistSongs.noteRead(id, songs, count)
        if (!fetch(id, songs)) return
        // Marked only once the read and the check both paid off, so a failure costs a check, not the hour.
        if (!mine) reads.edit().putLong(id, readAt).apply()
        Log.d(TAG, "kept $id: ${songs.size} songs")
    }

    private fun fetch(id: String, songs: List<Song>): Boolean {
        val d = c.downloads
        // What the download list says, not what's been loaded of it yet: a finished song added again would be fetched again.
        val known = d.knownIds()
        if (known == null) {
            Log.d(TAG, "kept $id: the download list isn't read yet")
            return false
        }
        val deleted = synchronized(deletedLock) { deleted(id) }
        val todo = PlaylistDownloads.toFetch(songs, c.downloadSkips.ids.value, standIns(), known, d.failures.value.keys, deleted)
        todo.forEach { song ->
            // "Update music videos" kept this video's song for the lists: the song is what the list keeps (and plays), so
            // it comes down even when the video's own sound was downloaded before.
            val pair = if (c.player.songsEverywhere()) c.videoListSongs.of(song.id) else null
            if (pair != null) {
                d.videoPlaysAs(song.id, pair.id)
                d.download(pair, asIs = true)
            } else d.download(song)
        }
        if (todo.isNotEmpty()) Log.d(TAG, "kept $id: ${todo.size} new")
        return true
    }

    private companion object {
        const val START_WAIT_MS = 20_000L
        /** Before a list's key in the prefs: the ids deleted from it. */
        const val DELETED = "deleted:"
    }
}

/** What the kept playlists' checks say in logcat. */
private const val TAG = "PrismKept"
