package desktop.scan.analysis

import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.SongPairSnapshot
import com.prism.music.data.scan.SongsScanSnapshot
import com.prism.music.data.scan.scanJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Where an "Analyse now" walk is: at rest, running, stopped part-way (count kept), or finished. */
enum class AnalysisStatus { IDLE, RUNNING, STOPPED, DONE }

/**
 * The desktop "Analyse now" walk (the phone's `MeasureSongs` under its analysis name, `AppContainer.analyseSongs`):
 * songs whose sound analysis is missing or old are walked [width] at a time through [measure], one checkpoint per walk
 * ([ScanCheckpointStore.ANALYSE] / [SongsScanSnapshot], the phone's format).
 *
 * [measure] is wired in Main to `SongScanner.measure(..., analyse = true)` or a desktop decoder. It is called as
 * `measure(form, song, sourceSongId, network, analyse = true)`; a failure is reported in [couldnt] rather than ending the
 * walk. On a computer `online()` is the unmetered/online check (Offline mode is always offline); there is no separate
 * cellular allowance because a computer is never metered.
 *
 * [progress] is done of all, while running and after a stop (kept for [resume]); [status] says which. [analysedCount] is
 * the store's live count of analysed songs, [reviewCount] the DAO's live count of tags waiting for review.
 */
class AnalysisScanService(
    private val scope: CoroutineScope,
    private val store: AnalysisStore,
    /** The scan itself: form, song it plays for, network allowed, analyse = true (the scanner reads descriptors/tags). */
    private val measure: suspend (form: String, song: String, sourceSongId: String?, network: Boolean, analyse: Boolean) -> Unit,
    /** The recording a song plays as; the song's own id on the desktop until a form resolver is wired. */
    private val formOf: (String) -> String = { it },
    /** The phone's playsAtOneLevel(): Normalize or Albums as they are is on. */
    private val playsAtOneLevel: () -> Boolean = { false },
    /** Whether [form] has a normalization figure the player can use ([SongScanner.normalizationReady]). */
    private val normalizationReady: (String) -> Boolean = { false },
    /** Whether the pair is done: current analysis for form and song, and its normalization figure when playing at one level. */
    private val measured: (form: String, song: String) -> Boolean = { form, song ->
        !store.needs(form) && !store.needs(song) && (!playsAtOneLevel() || normalizationReady(form))
    },
    /** How many songs the walk may analyse at once. */
    private val width: () -> Int = { 2 },
    /** Whether the computer may fetch a song it doesn't have (online and not in Offline mode). */
    private val online: () -> Boolean = { !com.prism.music.data.OfflineMode.active },
    /** Songs kept from being analysed ("Don't analyse"). */
    private val skipped: (String) -> Boolean = { false },
    private val skip: (Collection<String>) -> Unit = {},
    private val unskipAll: () -> Unit = {},
    private val forgetFailed: (Collection<String>) -> Unit = {},
    private val checkpoints: ScanCheckpointStore? = null,
    private val checkpointKind: String = ScanCheckpointStore.ANALYSE,
    /** Music playing or loading: a gentle walk runs one song at a time while true. */
    private val playing: Flow<Boolean> = flowOf(false),
    private val reviewCountFlow: Flow<Int> = flowOf(0),
) {
    val progress = MutableStateFlow<Pair<Int, Int>?>(null)
    val running = MutableStateFlow(false)
    val underWay = MutableStateFlow(0)
    val couldnt = MutableStateFlow<List<Pair<String, String>>?>(null)
    val status = MutableStateFlow(AnalysisStatus.IDLE)

    /** Live number of songs analysed (the store's count). */
    val analysedCount: StateFlow<Int> get() = store.count

    /** Live number of suggested tags waiting for review. */
    val reviewCount: StateFlow<Int> = reviewCountFlow.stateIn(scope, SharingStarted.Eagerly, 0)

    private val lifecycle = Any()
    private var job: Job? = null
    private val activeThreads = ConcurrentHashMap.newKeySet<Thread>()
    private val cancelledJobs = ArrayList<Job>()
    private var walk = 0
    private var walkSet: List<Pair<String, String>> = emptyList()
    private var network = true
    private var cellular = false
    private var owner: String? = null
    private var runId: String? = null
    private var gentle = false

    /** Whether the walk may fetch songs not on this computer: online (a computer is never metered; `cellular` is ignored). */
    @Suppress("UNUSED_PARAMETER")
    fun network(cellular: Boolean = false): Boolean = online()

    private fun saveCheckpoint(state: ScanState) {
        val store = checkpoints ?: return
        val snapshot = SongsScanSnapshot(walkSet.map { SongPairSnapshot(it.first, it.second) }, cellular, gentle)
        store.save(checkpointKind, state, scanJson.encodeToString(SongsScanSnapshot.serializer(), snapshot), owner, runId)
    }

    private fun clearCheckpoint() { checkpoints?.clear(checkpointKind) }
    private fun finishCheckpoint() { checkpoints?.finish(checkpointKind) }

    /**
     * The pairs a walk over [songIds] would analyse: each song's [formOf] with the song it plays for, once per form,
     * leaving out what's current already ([measured]) and what's kept from being analysed ([skipped]).
     */
    fun pending(songIds: List<String>): List<Pair<String, String>> =
        songIds.map { formOf(it) to it }
            .groupBy { it.first }
            .map { (_, same) -> same.firstOrNull { !measured(it.first, it.second) } ?: same.first() }
            .filter { !measured(it.first, it.second) && !skipped(it.first) && !skipped(it.second) }

    /** How many of [songIds] are left out of [pending] because they're kept from being analysed, once per form. */
    fun kept(songIds: List<String>): Int =
        songIds.map { formOf(it) to it }.distinctBy { it.first }.count { skipped(it.first) || skipped(it.second) }

    /** Keeps a song the walk couldn't analyse from being tried again, and takes it out of [couldnt]. */
    fun skipFailed(form: String, song: String) {
        forgetFailed(listOf(form, song))
        skip(listOf(form, song))
        couldnt.value = couldnt.value?.filterNot { it.first == form || it.second == song }?.takeIf { it.isNotEmpty() }
    }

    /** Lets every song kept from being analysed be analysed again. */
    fun scanAgain() = unskipAll()

    /** Analyses one song for the daily job (network false: downloaded/local songs only); failures are the caller's. */
    internal suspend fun analyseOne(form: String, song: String, network: Boolean) {
        measure(form, song, song.takeIf { it != form }, network, true)
    }

    /**
     * Walks [pairs] on [network] (whether songs not on this computer may be fetched), [width] at a time. A walk already
     * running is stopped first so two walks never interleave their counts.
     */
    fun start(
        pairs: List<Pair<String, String>>,
        network: Boolean,
        cellular: Boolean = false,
        owner: String? = null,
        runId: String? = null,
        gentle: Boolean = false,
    ): Unit = synchronized(lifecycle) {
        cancelCurrentLocked()
        couldnt.value = null
        walkSet = pairs
        this.network = network
        this.cellular = cellular
        this.owner = owner
        this.gentle = gentle
        this.runId = runId ?: ScanCheckpointStore.newRunId()
        if (pairs.isEmpty()) {
            ++walk
            job = null
            progress.value = null
            running.value = false
            underWay.value = 0
            status.value = AnalysisStatus.IDLE
            clearCheckpoint()
            return@synchronized
        }
        forgetFailed(pairs.flatMap { listOf(it.first, it.second) })
        walk(pairs, done = 0)
    }

    /** Carries on with the set a stop left part-analysed: only what isn't current is walked, count kept. */
    fun resume(owner: String? = null, runId: String? = null): Unit = synchronized(lifecycle) {
        if (running.value) return@synchronized
        this.owner = owner
        gentle = gentle && owner == ScanCheckpointStore.OWNER_FULL_SCAN
        this.runId = runId ?: ScanCheckpointStore.newRunId()
        couldnt.value = null
        val left = walkSet.filter { !measured(it.first, it.second) && !skipped(it.first) && !skipped(it.second) }
        if (left.isEmpty()) {
            progress.value = null
            underWay.value = 0
            status.value = AnalysisStatus.DONE
            clearCheckpoint()
            return@synchronized
        }
        forgetFailed(left.flatMap { listOf(it.first, it.second) })
        walk(left, done = walkSet.size - left.size)
    }

    /**
     * Takes up only a walk the process left [ScanState.RUNNING], never one the listener stopped or paused. Returns true
     * when a walk was restored and started.
     */
    fun restoreInterrupted(expectedOwner: String? = null, expectedRunId: String? = null): Boolean = synchronized(lifecycle) {
        if (running.value || job?.isActive == true) return@synchronized false
        val store = checkpoints ?: return@synchronized false
        val checkpoint = store.load(checkpointKind)?.takeIf {
            it.state == ScanState.RUNNING && it.owner == expectedOwner &&
                (expectedRunId == null || it.runId == expectedRunId)
        } ?: return@synchronized false
        val snapshot = runCatching { scanJson.decodeFromString(SongsScanSnapshot.serializer(), checkpoint.data) }.getOrNull()
        if (snapshot == null) {
            store.clear(checkpointKind)
            return@synchronized false
        }
        walkSet = snapshot.pairs.map { it.form to it.song }
        cellular = snapshot.cellular
        gentle = snapshot.gentle
        owner = checkpoint.owner
        this.runId = checkpoint.runId ?: ScanCheckpointStore.newRunId()
        network = network(cellular)
        couldnt.value = null
        val left = walkSet.filter { !measured(it.first, it.second) && !skipped(it.first) && !skipped(it.second) }
        if (left.isEmpty()) {
            progress.value = null
            status.value = AnalysisStatus.IDLE
            store.clear(checkpointKind)
            return@synchronized false
        }
        forgetFailed(left.flatMap { listOf(it.first, it.second) })
        walk(left, done = walkSet.size - left.size)
        true
    }

    /** Cancels the walk under way and interrupts its blocking scans (holding [lifecycle]). */
    private fun cancelCurrentLocked() {
        job?.let { current ->
            if (!current.isCompleted) cancelledJobs += current
            current.cancel()
        }
        job = null
        interruptActive()
    }

    private fun interruptActive() {
        activeThreads.forEach { runCatching { it.interrupt() } }
    }

    private fun walk(items: List<Pair<String, String>>, done: Int): Unit = synchronized(lifecycle) {
        // Claim this walk before touching its checkpoint, so a replaced walk's finally cannot finish it.
        val mine = ++walk
        saveCheckpoint(ScanState.RUNNING)
        val total = walkSet.size
        val useNetwork = network
        val easy = gentle
        underWay.value = 0
        running.value = true
        status.value = AnalysisStatus.RUNNING
        val prior = cancelledJobs.toList()
        cancelledJobs.clear()
        job = scope.launch(Dispatchers.IO) {
            prior.forEach { runCatching { it.join() } }
            var finished = false
            var at = -1
            fun note(step: Int): Unit = synchronized(lifecycle) {
                if (mine != walk || step <= at) return@synchronized
                at = step
                progress.value = step to total
            }
            note(done)
            try {
                val counted = AtomicInteger()
                val next = AtomicInteger()
                val workers = width().coerceIn(1, items.size.coerceAtLeast(1))
                val exhausted = MutableStateFlow(false)
                coroutineScope {
                    repeat(workers) { workerIndex ->
                        launch {
                            while (true) {
                                if (easy && workerIndex > 0) {
                                    combine(playing, exhausted) { p, e -> !p || e }.first { it }
                                }
                                val i = synchronized(lifecycle) {
                                    if (mine != walk || !isActive) return@launch
                                    val idx = next.getAndIncrement()
                                    if (idx < items.size) underWay.value = underWay.value + 1
                                    idx
                                }
                                if (i >= items.size) {
                                    exhausted.value = true
                                    return@launch
                                }
                                val (form, song) = items[i]
                                val worker = Thread.currentThread()
                                activeThreads.add(worker)
                                try {
                                    if (mine != walk || !isActive || worker.isInterrupted) {
                                        throw CancellationException("analysis stopped")
                                    }
                                    val ex = runCatching { measure(form, song, song.takeIf { it != form }, useNetwork, true) }
                                        .exceptionOrNull()
                                    if (ex is CancellationException) throw ex
                                    if (ex is InterruptedException) throw CancellationException("analysis stopped", ex)
                                    if (mine != walk || !isActive || worker.isInterrupted) {
                                        throw CancellationException("analysis stopped")
                                    }
                                } finally {
                                    activeThreads.remove(worker)
                                    Thread.interrupted()
                                    synchronized(lifecycle) {
                                        if (mine == walk) underWay.value = (underWay.value - 1).coerceAtLeast(0)
                                    }
                                }
                                synchronized(lifecycle) {
                                    if (mine != walk || !isActive) return@launch
                                    note(done + counted.incrementAndGet())
                                }
                            }
                        }
                    }
                }
                finished = true
            } finally {
                synchronized(lifecycle) {
                    if (mine == walk) {
                        if (finished && isActive) {
                            progress.value = null
                            couldnt.value = items.filter { !measured(it.first, it.second) }.takeIf { it.isNotEmpty() }
                            finishCheckpoint()
                            status.value = AnalysisStatus.DONE
                        }
                        running.value = false
                        job = null
                    }
                }
            }
        }
    }

    /** Stops the walk where it is: nothing more is analysed, and its count is kept for [resume]. */
    fun stop(expectedRunId: String? = null, requireMatch: Boolean = false): Unit = synchronized(lifecycle) {
        if ((requireMatch || expectedRunId != null) && expectedRunId != runId) return@synchronized
        val current = job ?: return@synchronized
        if (!current.isActive) return@synchronized
        saveCheckpoint(ScanState.STOPPED)
        walk++
        if (!current.isCompleted) cancelledJobs += current
        current.cancel()
        job = null
        running.value = false
        underWay.value = 0
        status.value = AnalysisStatus.STOPPED
        interruptActive()
    }
}
