package desktop.scan

import android.content.SharedPreferences
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.lyrics.LyricsRepository
import com.prism.music.data.model.Song
import com.prism.music.data.scan.LyricsScanSnapshot
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.scanJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The lyrics lookup the pass needs, as the shared `LyricsRepository` gives it. Split out as an interface so the
 * desktop tests can feed a fake instead of reaching the network.
 */
interface LyricsProvider {
    /** How good the lyrics saved for [song] are: 0 none, 1 plain, 2 line-synced, 3 word-by-word. */
    suspend fun savedLevel(song: Song): Int

    /** Every song's saved level in one read, handing over the cache's answers in batches. */
    suspend fun savedLevels(songs: List<Song>, fresh: Boolean, found: (Map<String, Int>) -> Unit = {}): Map<String, Int>

    /** Looks up and saves the best lyrics for [song]. */
    suspend fun download(song: Song): Lyrics?

    /** The level of [l]: word-by-word 3, line-synced 2, plain 1, none 0. */
    fun level(l: Lyrics?): Int
}

class RepoLyricsProvider(private val repo: LyricsRepository) : LyricsProvider {
    override suspend fun savedLevel(song: Song): Int = repo.savedLevel(song)
    override suspend fun savedLevels(songs: List<Song>, fresh: Boolean, found: (Map<String, Int>) -> Unit): Map<String, Int> =
        repo.savedLevels(songs, fresh = fresh, found = found)
    override suspend fun download(song: Song): Lyrics? = repo.download(song)
    override fun level(l: Lyrics?): Int = repo.level(l)
}

/**
 * "Get missing lyrics" on the desktop: the phone's backfill pass over the downloads and the music files in the
 * computer's folders, adapted from `Downloads.kt`'s lyrics pass (no Android foreground service, no mobile-data rule:
 * the desktop is unmetered, and Offline mode/being offline stops it).
 *
 * The pass looks each song up only when its best saved lyrics are below word-by-word (level 3) and it hasn't been looked
 * up in the last three days (kept in the phone's `download_lyrics` prefs, so a backup carries it). A forced pass from
 * the row ("Get missing lyrics") skips the wait; a FullScan step asks with `retryWait = true` so a re-run only asks
 * about what is new. The listener's pass is stopped part-way by [stopLyrics], keeps its count and carries on from the
 * songs it hadn't got to ([backfillLyrics] again); a process death leaves a RUNNING checkpoint
 * ([ScanCheckpointStore.LYRICS], [LyricsScanSnapshot]) that [restoreInterrupted] takes up. Romanized readings are not
 * part of this desktop pass (the desktop romanizer works from the displayed lyrics as they are shown).
 */
class LyricsPass(
    private val scope: CoroutineScope,
    private val lyrics: LyricsProvider,
    /** The phone's `download_lyrics` prefs file: song id -> last look-up time (millis). */
    private val tries: SharedPreferences,
    private val checkpoints: ScanCheckpointStore? = null,
    private val online: () -> Boolean = { true },
    private val offlineMode: () -> Boolean = { false },
    /** The songs the automatic pass walks: completed downloads and the computer's own music files. */
    private val songs: () -> List<Song> = { emptyList() },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val gate = Semaphore(LISTENER_WIDTH + 1)

    private val _lyricsPass = MutableStateFlow<Pair<Int, Int>?>(null)
    /** The forced pass's count (done of total), kept when stopped part-way. Null when there's none. */
    val lyricsPass: StateFlow<Pair<Int, Int>?> = _lyricsPass

    private val _lyricsRunning = MutableStateFlow(false)
    /** A forced pass ("Get missing lyrics", a FullScan step) is moving now. */
    val lyricsRunning: StateFlow<Boolean> = _lyricsRunning

    private val _lyricsPaused = MutableStateFlow(false)
    /** A Get missing lyrics pass was stopped part-way: [lyricsPass] keeps its count, and the next one carries on. */
    val lyricsPaused: StateFlow<Boolean> = _lyricsPaused

    private var lyricsJob: Job? = null
    private var lyricsStop: AtomicBoolean? = null
    private var lyricsRunId: String? = null
    private var lyricsTotal = 0
    private val lyricsLeft = LinkedHashMap<String, Song>()
    private var lyricsSkipWait = true
    @Volatile private var lyricsPassSongs: List<Song>? = null
    @Volatile private var lyricsGentle = false
    /** Whether [lyricsStop] is a forced pass with a durable record, and which orchestration owns that record. */
    @Volatile private var lyricsCheckpointed = false
    @Volatile private var lyricsOwner: String? = null

    /**
     * The level of lyrics [song] has saved when it's due a look for better ones, or null when it isn't.
     * [skipWait] is the phone's `force`: no three-day wait (Get missing lyrics, and a Scan a set of songs new run).
     */
    private suspend fun lyricsDue(song: Song, skipWait: Boolean, known: Int? = null): Int? {
        val have = known ?: runCatching { lyrics.savedLevel(song) }.getOrDefault(0)
        if (have >= 3 || !online()) return null
        val last = tries.getLong(song.id, 0L)
        if (!skipWait && now() - last < WAIT_MS) return null
        return have
    }

    private suspend fun fetchLyrics(song: Song, have: Int) {
        gate.acquire()
        try {
            val attempt = runCatching { lyrics.download(song) }
            attempt.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            // Stamped only after the attempt finished: a cancelled lookup isn't held off for three days.
            tries.edit().putLong(song.id, now()).apply()
        } finally {
            gate.release()
        }
    }

    fun backfillLyrics(
        force: Boolean = false,
        songs: List<Song>? = null,
        /** Kept for the phone's signature; the desktop has no foreground service to start. */
        @Suppress("UNUSED_PARAMETER") service: Boolean = true,
        retryWait: Boolean = false,
        owner: String? = null,
        runId: String? = null,
        gentle: Boolean = false,
    ): Unit = synchronized(lock) {
        if (offlineMode()) return
        // The automatic pass leaves the listener's alone, running or stopped part-way.
        if (!force && (_lyricsRunning.value || _lyricsPaused.value)) return
        val previous = lyricsJob
        lyricsStop?.set(true)
        val stop = AtomicBoolean(false)
        lyricsStop = stop
        if (force) lyricsRunId = runId ?: ScanCheckpointStore.newRunId()
        // A stopped pass of the listener's is carried on, not started over.
        val resume = force && songs == null && _lyricsPaused.value && lyricsLeft.isNotEmpty()
        // A carried-on pass keeps the wait its start had; a new one takes the one asked for.
        val skipWait = if (resume) lyricsSkipWait else force && !retryWait
        if (force && !resume) lyricsSkipWait = skipWait
        if (force && !resume) lyricsGentle = gentle
        if (force) {
            lyricsCheckpointed = true
            lyricsOwner = owner
            if (resume) {
                // Keep the interrupted work restorable while the carried-on pass waits for the previous job to end.
                saveCheckpoint(stop, ScanState.RUNNING)
            } else {
                // A new forced pass supersedes the old one before its replacement starts looking at songs. Keep a
                // RUNNING marker from this point too: its service may be recreated before the local due-check finishes.
                val initial = songs?.distinctBy { it.id } ?: passSongs()
                lyricsPassSongs = songs
                lyricsTotal = initial.size
                lyricsLeft.clear()
                initial.forEach { lyricsLeft[it.id] = it }
                saveCheckpoint(stop, ScanState.RUNNING)
            }
        }
        _lyricsPaused.value = false
        if (force) _lyricsRunning.value = true
        lyricsJob = scope.launch(Dispatchers.IO) {
            // Not cancelled: the song it's on is saved first, then it stops (its stop flag is set above).
            previous?.join()
            val self = kotlin.coroutines.coroutineContext[Job]
            try {
                if (!stop.get()) lyricsPassBody(force, resume, stop, songs, skipWait)
            } finally {
                // A pass that another took over from leaves the state to that one.
                synchronized(lock) { if (lyricsJob === self) _lyricsRunning.value = false }
            }
        }
    }

    /** Takes up a standalone forced pass the process left running. */
    suspend fun restoreInterrupted(expectedOwner: String? = null, expectedRunId: String? = null): Boolean {
        val candidate = checkpoints?.load(ScanCheckpointStore.LYRICS)
            ?.takeIf {
                it.state == ScanState.RUNNING && it.owner == expectedOwner &&
                    (expectedRunId == null || it.runId == expectedRunId)
            } ?: return false
        synchronized(lock) {
            // A pass already moving is handled by its owner (or by FullScan's running-child check), never hydrated twice.
            if (_lyricsRunning.value) return false
            // Re-read under the pass lock: a replacement may have started or finished since the candidate was read.
            val checkpoint = checkpoints?.load(ScanCheckpointStore.LYRICS) ?: return false
            if (checkpoint.state != ScanState.RUNNING || checkpoint.owner != expectedOwner ||
                checkpoint.runId != candidate.runId
            ) return false
            val snapshot = runCatching {
                scanJson.decodeFromString(LyricsScanSnapshot.serializer(), checkpoint.data)
            }.getOrNull()?.takeIf { it.left.isNotEmpty() && it.total >= it.left.size }
            if (snapshot == null) {
                checkpoints?.clearIfRun(ScanCheckpointStore.LYRICS, checkpoint.runId, ScanState.RUNNING)
                return false
            }
            lyricsLeft.clear()
            snapshot.left.distinctBy { it.id }.forEach { lyricsLeft[it.id] = it }
            lyricsTotal = snapshot.total
            lyricsSkipWait = snapshot.skipWait
            lyricsPassSongs = snapshot.songs
            lyricsGentle = snapshot.gentle
            lyricsCheckpointed = true
            lyricsOwner = checkpoint.owner
            _lyricsPass.value = (snapshot.total - lyricsLeft.size) to snapshot.total
            _lyricsPaused.value = true
            // Offline (or in Offline mode): keep the checkpoint RUNNING and the count paused for when the network returns;
            // don't claim a running restore that didn't start.
            if (offlineMode() || !online()) return false
            // Start while still holding the pass lock, so no replacement can slip between hydration and this resume.
            // Legacy records have no identity yet; the resumed RUNNING save persists the one assigned to them.
            val runId = checkpoint.runId ?: ScanCheckpointStore.newRunId()
            backfillLyrics(force = true, service = false, owner = checkpoint.owner, runId = runId)
            return _lyricsRunning.value
        }
    }

    /** Writes only the current forced pass's record: a replaced job must not pause or clear its successor's checkpoint. */
    private fun saveCheckpoint(stop: AtomicBoolean, state: ScanState) {
        val store = checkpoints ?: return
        if (lyricsStop !== stop || !lyricsCheckpointed) return
        val snapshot = LyricsScanSnapshot(lyricsLeft.values.toList(), lyricsTotal, lyricsSkipWait, lyricsPassSongs, lyricsGentle)
        store.save(
            ScanCheckpointStore.LYRICS, state, scanJson.encodeToString(LyricsScanSnapshot.serializer(), snapshot), lyricsOwner,
            lyricsRunId,
        )
    }

    private fun finishCheckpoint() {
        if (!lyricsCheckpointed) return
        checkpoints?.finish(ScanCheckpointStore.LYRICS)
    }

    /**
     * Stops the listener's lyrics pass where it is: the song it's on is still saved, every song it got keeps its lyrics,
     * and its count stays for the next "Get missing lyrics" to carry on from. A delayed [expectedRunId] Stop leaves a
     * replacement pass untouched.
     */
    fun stopLyrics(expectedRunId: String? = null, requireMatch: Boolean = false): Unit = synchronized(lock) {
        if ((requireMatch || expectedRunId != null) && lyricsRunId != expectedRunId) return
        if (!_lyricsRunning.value) return
        val stop = lyricsStop
        // Persist the listener's stop before flags or cancellation: a process death from here on must not auto-resume it.
        if (stop != null) saveCheckpoint(stop, ScanState.PAUSED)
        stop?.set(true)
        _lyricsRunning.value = false
        // During the prepass the count isn't published yet, but the remaining songs are already known.
        _lyricsPaused.value = _lyricsPass.value != null || lyricsLeft.isNotEmpty()
    }

    /**
     * Forgets a keep-up's pass that FullScan stopped (Keep sets scanned): unlike the listener's, it isn't left to carry
     * on from, so "Get missing lyrics" doesn't say it stopped part-way. The keep-up itself is tried again later. Only the
     * pass [expectedRunId] names, and only once it has stopped.
     */
    internal fun dropStoppedLyrics(expectedRunId: String): Unit = synchronized(lock) {
        if (lyricsRunId != expectedRunId || _lyricsRunning.value) return
        // The song still in hand saves its lyrics; with no current stop its end leaves no paused count behind.
        lyricsStop?.set(true)
        lyricsStop = null
        _lyricsPaused.value = false
        _lyricsPass.value = null
        lyricsLeft.clear()
        lyricsPassSongs = null
        lyricsGentle = false
        lyricsCheckpointed = false
        lyricsOwner = null
        lyricsRunId = null
        checkpoints?.clearIfRun(ScanCheckpointStore.LYRICS, expectedRunId)
    }

    /** [song] as a step of a lyrics pass: with the saved lyrics' level when its lyrics are due a look, else null. */
    private suspend fun passItem(song: Song, skipWait: Boolean, known: Int? = null): Pair<Song, Int>? {
        val have = lyricsDue(song, skipWait, known) ?: return null
        return song to have
    }

    /** The songs a lyrics pass goes through: the downloads and the computer's music files, each once. */
    private fun passSongs(): List<Song> = songs().distinctBy { it.id }

    /**
     * The ids of [songs] a lyrics pass that waits between looks ("Scan a set of songs"'s) would work on now: lyrics due
     * a look. None while offline (there's nothing a pass could do).
     */
    suspend fun lyricsLeft(songs: List<Song>): List<String> {
        if (!online()) return emptyList()
        val t = now()
        return songs.distinctBy { it.id }.filter { s ->
            val have = runCatching { lyrics.savedLevel(s) }.getOrDefault(0)
            have < 3 && t - tries.getLong(s.id, 0L) >= WAIT_MS
        }.map { it.id }
    }

    /** [look] at each of [items], [width] at a time, keeping their order; null answers are left out. */
    private suspend fun <T, R : Any> inOrder(items: List<T>, width: Int, look: suspend (T) -> R?): List<R> {
        if (width <= 1 || items.size < 2) return items.mapNotNull { look(it) }
        val out = arrayOfNulls<Any>(items.size)
        val next = AtomicInteger()
        coroutineScope {
            repeat(width.coerceAtMost(items.size)) {
                launch(Dispatchers.IO) {
                    while (true) {
                        val i = next.getAndIncrement()
                        if (i >= items.size) break
                        out[i] = look(items[i])
                    }
                }
            }
        }
        @Suppress("UNCHECKED_CAST")
        return out.filterNotNull() as List<R>
    }

    private suspend fun lyricsPassBody(
        force: Boolean, resume: Boolean, stop: AtomicBoolean, songs: List<Song>? = null, skipWait: Boolean = force,
    ) {
        val lookWidth = if (force) PRE_PASS_WIDTH else 1
        val (todo, total) = try {
            if (resume) {
                // The songs the stopped pass hadn't got to, less any that have found karaoke since.
                inOrder(synchronized(lock) { lyricsLeft.values.toList() }, lookWidth) { s ->
                    if (stop.get()) null else passItem(s, skipWait)
                } to lyricsTotal
            } else {
                if (!online()) return
                val list = songs?.distinctBy { it.id } ?: passSongs()
                // What's saved already, first (this reads cached levels in one pass).
                val have = lyrics.savedLevels(list, fresh = force) { }
                if (stop.get()) return
                val items = inOrder(list, lookWidth) { s -> if (stop.get()) null else passItem(s, skipWait, have[s.id]) }
                items to items.size
            }
        } catch (e: CancellationException) {
            throw e
        }
        if (stop.get()) return
        if (todo.isEmpty()) {
            synchronized(lock) {
                if (lyricsStop !== stop) return
                _lyricsPass.value = null
                if (force) {
                    finishCheckpoint()
                    lyricsLeft.clear()
                    lyricsPassSongs = null
                    lyricsCheckpointed = false
                    lyricsOwner = null
                    lyricsRunId = null
                }
            }
            return
        }
        var done = total - todo.size
        synchronized(lock) {
            if (lyricsStop !== stop) return
            if (force) {
                lyricsTotal = total
                lyricsLeft.clear()
                todo.forEach { (s, _) -> lyricsLeft[s.id] = s }
                // The remaining set is known and only local reads have happened so far: persist it before any worker
                // can ask a lyrics service. A restart re-checks these songs against the lyrics saved since this write.
                saveCheckpoint(stop, ScanState.RUNNING)
            }
            _lyricsPass.value = done to total
        }
        // A few songs at a time for the listener's own pass and a keep-up's; the automatic one goes one by one.
        passWorkers(todo, if (force) LISTENER_WIDTH else 1, go = { !stop.get() && online() }) { (song, have) ->
            // Not cancellable from outside: a Stop lands after the songs under way have their lyrics saved; only then
            // is each counted.
            runCatching { fetchLyrics(song, have) }
                .exceptionOrNull()?.let { if (it is CancellationException) throw it }
            synchronized(lock) {
                done++
                // A pass another has taken over from doesn't write over the newer one's count or remaining list.
                if (lyricsStop === stop) {
                    if (force) lyricsLeft.remove(song.id)
                    _lyricsPass.value = done to total
                }
            }
        }
        synchronized(lock) {
            if (lyricsStop !== stop) return
            if (done >= total) {
                // Every song got to: nothing to carry on.
                _lyricsPass.value = null
                _lyricsPaused.value = false
                if (force) {
                    finishCheckpoint()
                    lyricsLeft.clear()
                    lyricsPassSongs = null
                    lyricsCheckpointed = false
                    lyricsOwner = null
                    lyricsRunId = null
                }
            } else if (force) {
                // The listener's pass stopped part-way (Stop, or the network going): its count stays, to carry on from.
                // Save before exposing the paused state, so a process death from here on cannot auto-resume it.
                saveCheckpoint(stop, ScanState.PAUSED)
                _lyricsPaused.value = true
            } else {
                // An automatic pass cut short leaves no count behind.
                _lyricsPass.value = null
            }
        }
    }

    /** [work]s through [items] with up to [width] at once, each worker taking the next item in order when it's free. */
    private suspend fun <T> passWorkers(items: List<T>, width: Int, go: () -> Boolean, work: suspend (T) -> Unit) = coroutineScope {
        val next = AtomicInteger()
        repeat(width.coerceIn(1, items.size.coerceAtLeast(1))) {
            launch {
                while (go()) {
                    val i = next.getAndIncrement()
                    if (i >= items.size) break
                    work(items[i])
                }
            }
        }
    }

    private companion object {
        /** How long a song looked up without finding its best lyrics waits before it's asked again. */
        const val WAIT_MS = 3 * 86_400_000L
        /** How many songs the listener's pass looks up at once. */
        const val LISTENER_WIDTH = 3
        /** How many songs are checked for being due at once before the pass starts fetching. */
        const val PRE_PASS_WIDTH = 6
    }
}
