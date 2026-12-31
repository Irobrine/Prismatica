package desktop.scan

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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Settings -> Scans' "Measure songs now" (and "Analyse now"): a set of the listener's songs walked through the
 * whole-song scan one song after another - two at once where the computer can spare them ([width]) - so that they play
 * at their own level from the first play (and, for the analysis, so their sound has been heard before it is needed).
 * Desktop adaptation of the phone's `MeasureSongs`, with the scan itself injected ([measure]) so it runs on the
 * desktop's decoder-backed `SongScanner` and tests can supply a fake.
 *
 * Each song is measured as the recording that actually plays ([formOf]: the version picked for it, a file on the
 * computer), the id its figure is filed under, and [sourceSongId] is the song it plays for: where the scan may find that
 * recording's audio when the form's own copy isn't here. Songs already measured with the current scan ([measured]) aren't
 * walked again, so [pending] is the real remaining work, which is what the page counts before a tap.
 *
 * [progress]: done of all, while a walk runs and after one is stopped part-way - [running] says which. A stop keeps the
 * count ([stop]), and [resume] carries on with the same set from where it stopped: what's been measured isn't walked
 * again, so a second tap never starts the work over. Null when no walk is under way, or when the last one measured
 * everything.
 *
 * A song the walk walked but couldn't measure (a stream that can't play, no network for it) is still work: [couldnt]
 * says which, so the page tells the listener instead of finishing as if they had all been done. A song that can't be
 * measured at all can be kept from being scanned ([skipFailed]): it leaves the count and the report, and [scanAgain]
 * brings it back.
 */
class MeasureSongs(
    private val scope: CoroutineScope,
    /** The scan itself: the form to measure, the song it plays for (when that's another id), and whether to use the network. */
    private val measure: suspend (formId: String, sourceSongId: String?, network: Boolean) -> Unit,
    /**
     * Whether the pair is done: the form's figure is from the current scan, or - for the analysis, where [songId] is
     * [formId]'s song - both the form's and the song's analyses are current. The song's own matters because a song can
     * play as another recording's form (a version picked for it): that form being analysed says nothing about the song's
     * own analysis, which is the one its page shows.
     */
    private val measured: (formId: String, songId: String) -> Boolean,
    /** The recording a song plays as. */
    private val formOf: (songId: String) -> String,
    /**
     * How many songs the walk may measure at once: 1, or 2 where the computer can spare them. Read when a walk starts.
     */
    private val width: () -> Int = { 1 },
    /** Whether the network may be used now: on the desktop it is online and not in Offline mode (never metered). */
    private val unmetered: () -> Boolean,
    /** Whether [id] (a form, or a song) is kept from being scanned: not work. */
    private val skipped: (String) -> Boolean = { false },
    /** Keeps a form and the song it plays for from being scanned again. */
    private val skip: (Collection<String>) -> Unit = {},
    /** Lets every song kept from being scanned be scanned again. */
    private val unskipAll: () -> Unit = {},
    /** Clears the scanner's failure wait for explicit retries and skips. */
    private val forgetFailed: (Collection<String>) -> Unit = {},
    /** Durable process-death record; absent for callers that don't need one. */
    private val checkpoints: ScanCheckpointStore? = null,
    private val checkpointKind: String? = null,
    /** Whether music is currently playing or loading: a gentle walk (Keep sets scanned) runs 1 song at a time while true. */
    private val playing: Flow<Boolean> = flowOf(false),
) : WalkWork {
    override val progress = MutableStateFlow<Pair<Int, Int>?>(null)

    /** Whether a walk is moving [progress] now: a stopped one keeps its count still, for [resume] to carry on. */
    override val running = MutableStateFlow(false)

    /**
     * Songs the walk has in hand now (being measured, not yet counted): several long songs at once can take a minute
     * before the first is done and [progress] moves, so this says the walk is working meanwhile.
     */
    override val underWay = MutableStateFlow(0)

    /**
     * The last walk's songs it walked but couldn't measure (a scan that failed, no network for a stream), as form to song:
     * what the page says it couldn't measure. Null when there are none (or a walk is under way).
     */
    override val couldnt = MutableStateFlow<List<Pair<String, String>>?>(null)

    /** Serializes walk replacement, checkpoint transitions and the old walk's final writes. */
    private val lifecycle = Any()
    private var job: Job? = null
    /** Workers currently inside a blocking [measure] call, interrupted on a stop/replacement. */
    private val activeThreads = ConcurrentHashMap.newKeySet<Thread>()
    /** Cancelled walks whose workers may still be unwinding; a new walk waits for them so old and new never overlap. */
    private val cancelledJobs = ArrayList<Job>()
    /** Which walk is the current one: an older walk's last step and end are not its to show ([start]). */
    private var walk = 0
    /** The set the last walk was of, and the network it was given: a stop keeps both, so [resume] carries on with them. */
    private var walkSet: List<Pair<String, String>> = emptyList()
    private var network = true
    /** The scan that owns this checkpoint across a stop or process restart (the phone's cellular flag stays false). */
    private var cellular = false
    private var owner: String? = null
    /** Identity of the current walk: a delayed Stop may cancel only the walk whose id it captured. */
    private var runId: String? = null
    /**
     * A keep-up's walk (Settings -> Scans -> Keep sets scanned): 1 song at a time while music plays ([playing]),
     * expanding back to full [width] when music stops.
     */
    private var gentle = false

    /**
     * Whether a walk now may fetch songs not on the computer from the network: an unmetered network, or [cellular]
     * (the phone's setting; always false on the desktop, where a computer is unmetered) allowing it.
     */
    override fun network(cellular: Boolean): Boolean = unmetered() || cellular

    /** Called holding [lifecycle], so a generation check and its checkpoint write cannot be interleaved. */
    private fun saveCheckpoint(state: ScanState) {
        val store = checkpoints ?: return
        val kind = checkpointKind ?: return
        val snapshot = SongsScanSnapshot(walkSet.map { SongPairSnapshot(it.first, it.second) }, cellular, gentle)
        store.save(kind, state, scanJson.encodeToString(SongsScanSnapshot.serializer(), snapshot), owner, runId)
    }

    private fun clearCheckpoint() {
        val kind = checkpointKind ?: return
        checkpoints?.clear(kind)
    }

    private fun finishCheckpoint() {
        val kind = checkpointKind ?: return
        checkpoints?.finish(kind)
    }

    /**
     * The pairs a walk over [songIds] would measure: each song's [formOf] with the song it plays for, once per form (two
     * songs that play as one recording are one scan of it), leaving out what's measured already ([measured]) and what's
     * kept from being scanned ([skipped]).
     */
    override fun pending(songIds: List<String>): List<Pair<String, String>> =
        songIds.map { formOf(it) to it }
            // One scan per form, but the song it's walked for is one that's still to do: two songs can play as the same
            // recording, and the scan writes the row of the song it's told about.
            .groupBy { it.first }
            .map { (_, same) -> same.firstOrNull { !measured(it.first, it.second) } ?: same.first() }
            .filter { !measured(it.first, it.second) && !skipped(it.first) && !skipped(it.second) }

    /** How many of [songIds] are left out of [pending] because they're kept from being scanned, once per form. */
    override fun kept(songIds: List<String>): Int =
        songIds.map { formOf(it) to it }.distinctBy { it.first }.count { skipped(it.first) || skipped(it.second) }

    /**
     * Keeps a song the walk couldn't measure from being scanned again: [form] and the song it plays for ([skipped]), so it
     * leaves the count and [couldnt] - the listener chose not to have it tried every time. [scanAgain] undoes it.
     */
    override fun skipFailed(form: String, song: String) {
        forgetFailed(listOf(form, song))
        skip(listOf(form, song))
        couldnt.value = couldnt.value?.filterNot { it.first == form }?.takeIf { it.isNotEmpty() }
    }

    /** Lets every song kept from being scanned be scanned again ([skipFailed]): the work is back for the next walk. */
    override fun scanAgain() = unskipAll()

    /**
     * Walks [pairs] ([pending]'s, as form to song) on [network] (whether songs not on the computer are fetched), one
     * song at a time (or two, where [width] says the computer can spare them): the count the page shows must be of one
     * walk.
     *
     * A walk already running is stopped first, so two taps never leave two walks interleaving their counts - and a set
     * started this way sets aside whatever a stopped one was part-way through. [gentle]: a keep-up's walk ([playing]).
     */
    override fun start(
        pairs: List<Pair<String, String>>,
        network: Boolean,
        cellular: Boolean,
        owner: String?,
        runId: String?,
        gentle: Boolean,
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
            // Invalidate the old walk before clearing: its finally must not clear a newer walk's record.
            ++walk
            job = null
            progress.value = null
            running.value = false
            underWay.value = 0
            clearCheckpoint()
            return@synchronized
        }
        // An explicit walk (Try again, a set started again) bypasses any recent failure wait.
        forgetFailed(pairs.flatMap { listOf(it.first, it.second) })
        walk(pairs, done = 0)
    }

    /**
     * Carries on with the set a stop left part-measured ([stop]): only what isn't measured is walked, and the count runs
     * on from where it stopped instead of starting again. Nothing left - everything measured meanwhile, by a play or
     * another walk - means the row is done.
     */
    override fun resume(owner: String?, runId: String?): Unit = synchronized(lifecycle) {
        if (running.value) return@synchronized
        // A manual resume is the listener's own walk again, not a FullScan child still owned by that scan.
        this.owner = owner
        gentle = gentle && owner == ScanCheckpointStore.OWNER_FULL_SCAN
        this.runId = runId ?: ScanCheckpointStore.newRunId()
        couldnt.value = null
        val left = walkSet.filter { !measured(it.first, it.second) && !skipped(it.first) && !skipped(it.second) }
        if (left.isEmpty()) {
            progress.value = null
            underWay.value = 0
            clearCheckpoint()
            return@synchronized
        }
        forgetFailed(left.flatMap { listOf(it.first, it.second) })
        walk(left, done = walkSet.size - left.size)
    }

    /**
     * Takes up only a walk the process left [ScanState.RUNNING], never one the listener stopped or paused. FullScan passes
     * [ScanCheckpointStore.OWNER_FULL_SCAN]; the standalone coordinator's null default takes only an independently owned walk.
     */
    override fun restoreInterrupted(expectedOwner: String?, expectedRunId: String?): Boolean = synchronized(lifecycle) {
        if (running.value || job?.isActive == true) return@synchronized false
        val store = checkpoints ?: return@synchronized false
        val kind = checkpointKind ?: return@synchronized false
        val checkpoint = store.load(kind)?.takeIf {
            it.state == ScanState.RUNNING && it.owner == expectedOwner &&
                (expectedRunId == null || it.runId == expectedRunId)
        } ?: return@synchronized false
        val snapshot = runCatching { scanJson.decodeFromString(SongsScanSnapshot.serializer(), checkpoint.data) }.getOrNull()
        if (snapshot == null) {
            store.clear(kind)
            return@synchronized false
        }
        walkSet = snapshot.pairs.map { it.form to it.song }
        cellular = snapshot.cellular
        gentle = snapshot.gentle
        owner = checkpoint.owner
        runId = checkpoint.runId ?: ScanCheckpointStore.newRunId()
        network = network(cellular)
        couldnt.value = null
        val left = walkSet.filter { !measured(it.first, it.second) && !skipped(it.first) && !skipped(it.second) }
        if (left.isEmpty()) {
            progress.value = null
            store.clear(kind)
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
        // Claim this walk before touching its checkpoint, so the replaced walk's finally cannot finish it.
        val mine = ++walk
        saveCheckpoint(ScanState.RUNNING)
        val total = walkSet.size
        val useNetwork = network
        val easy = gentle
        underWay.value = 0
        running.value = true
        val prior = cancelledJobs.toList()
        cancelledJobs.clear()
        job = scope.launch(Dispatchers.IO) {
            // Never overlap an old stopping walk's decoders with this one.
            prior.forEach { runCatching { it.join() } }
            var finished = false
            // This walk's to show, only while it is the current one: a newer start cancels it, and the count is then the
            // newer walk's (this one's last step landing on it would take the newer one's place). Two scans finishing at
            // once can land in either order, so the count only ever moves forward.
            var at = -1
            fun note(step: Int): Unit = synchronized(lifecycle) {
                if (mine != walk || step <= at) return@synchronized
                at = step
                progress.value = step to total
            }
            note(done)
            try {
                // Two songs at once where the computer can spare them ([width]): one decodes while the other is analysed,
                // and the walk's own scans share the processor instead of queueing on one. Their order is still the set's
                // (each worker takes the next song when it's free), and the count is still songs walked: one is counted
                // only when its scan has finished.
                val counted = java.util.concurrent.atomic.AtomicInteger()
                val next = java.util.concurrent.atomic.AtomicInteger()
                val workers = width().coerceIn(1, items.size.coerceAtLeast(1))
                val exhausted = MutableStateFlow(false)
                coroutineScope {
                    repeat(workers) { workerIndex ->
                        launch {
                            while (true) {
                                // A keep-up's walk runs 1 song at a time while music plays, and expands back to full
                                // width once it stops. Wait before claiming an index so paused workers never hold one.
                                if (easy && workerIndex > 0) {
                                    combine(playing, exhausted) { p, e -> !p || e }.first { it }
                                }
                                // Stopped (or taken over) part-way: nothing more is measured.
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
                                        throw CancellationException("measure stopped")
                                    }
                                    val ex = runCatching { measure(form, song.takeIf { it != form }, useNetwork) }
                                        .exceptionOrNull()
                                    if (ex is CancellationException) throw ex
                                    if (ex is InterruptedException) throw CancellationException("measure stopped", ex)
                                    if (mine != walk || !isActive || worker.isInterrupted) {
                                        throw CancellationException("measure stopped")
                                    }
                                } finally {
                                    activeThreads.remove(worker)
                                    Thread.interrupted()
                                    synchronized(lifecycle) {
                                        if (mine == walk) underWay.value = (underWay.value - 1).coerceAtLeast(0)
                                    }
                                }
                                // Stopped during it: that song wasn't measured, and a [resume] takes it up again - no step
                                // is counted for it, so the count never runs ahead of the work done.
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
                // The generation check and every last write are one lifecycle transaction: a replacement cannot slip
                // between them and have its checkpoint or progress finished by this walk.
                synchronized(lifecycle) {
                    if (mine == walk) {
                        // Everything walked and measured: the row asks for a set again. A stop leaves the count where it
                        // got to, for [resume] to carry on from. Songs walked but left unmeasured are said instead.
                        if (finished && isActive) {
                            progress.value = null
                            couldnt.value = items.filter { !measured(it.first, it.second) }.takeIf { it.isNotEmpty() }
                            finishCheckpoint()
                        }
                        running.value = false
                        job = null
                    }
                }
            }
        }
    }

    /** Stops the walk where it is: nothing more is measured, and its count is kept for [resume]. */
    override fun stop(expectedRunId: String?, requireMatch: Boolean): Unit = synchronized(lifecycle) {
        if ((requireMatch || expectedRunId != null) && expectedRunId != runId) return@synchronized
        val current = job ?: return@synchronized
        if (!current.isActive) return@synchronized
        // Persist the listener's stop and invalidate this walk before cancellation; neither its workers nor its finally
        // may overwrite the stop or a replacement that follows.
        saveCheckpoint(ScanState.STOPPED)
        walk++
        if (!current.isCompleted) cancelledJobs += current
        current.cancel()
        job = null
        running.value = false
        underWay.value = 0
        // Blocking decoders check interruption between chunks and stop without storing anything.
        interruptActive()
    }
}
