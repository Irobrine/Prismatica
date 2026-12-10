package com.prism.music.data

import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.data.scan.FullScanSnapshot
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.scanJson
import com.prism.music.tr
import com.prism.music.ui.screens.settings.MeasureScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch

/**
 * Settings' "Scan a set of songs" (once "Scan everything": renamed, as the duplicate check joins only for sets of files):
 * the scans, one after another, over one catalogue the listener picks (the four sets "Measure songs now" lists,
 * [MeasureScope]). Each step is the scan's own walk, started the way its own row starts
 * it, and the next begins once it has ended; what a step finds already done it leaves out, as its own row would.
 *
 * The order ([Step]) is the one where each scan's results feed the next:
 *  1. [Step.VIDEOS] "Update music videos": a music video's song decides which recording plays for it, and so what the
 *     later steps fetch lyrics for and measure.
 *  2. [Step.LYRICS] "Get missing lyrics" (with romanized lines): network only and light, done while the network steps
 *     are together and before the long decoding ones.
 *  3. [Step.ANALYSE] "Analyse now": one decode per song gives its sound analysis *and* its normalization figure.
 *  4. [Step.MEASURE] "Measure songs now" (Normalize on): only what the analysis didn't leave measured, so no song is
 *     decoded twice — measuring first would decode every song once for loudness and again for the analysis.
 *  5. [Step.DUPLICATES] "Find duplicate songs now" (Downloaded and On this phone, with duplicates on): fingerprints the
 *     files; it changes nothing the other scans use, so it waits for them.
 *
 * Lyrics enhancement's word-by-word sync is left out: it is a batch of its own (Settings → Lyrics & Sing).
 *
 * The network steps are left out with no connection: there is nothing they could do. The walks keep their own counts,
 * so their rows show each step as it runs. [FullScanService][com.prism.music.playback.FullScanService] keeps the whole
 * chain going with Prism out of sight; a stop stops the step under way and keeps the place, and the next tap carries on
 * from that step.
 *
 * A keep-up ([keepUp], Settings → Scans → Keep sets scanned) is the same chain over only the songs that joined a set
 * since it was scanned through ([KeptScans]), gently: one song at a time while music plays (expanding back to full
 * width when it isn't), and music videos only matched to their songs. It is Prism's own doing, so the listener's scans
 * win: it never starts beside one, it gives up when one starts, and a stop forgets it rather than leaving it to carry
 * on (it's tried again later).
 */
class FullScan(private val c: AppContainer, private val scope: CoroutineScope) {
    enum class Step {
        VIDEOS, LYRICS, ANALYSE, MEASURE, DUPLICATES;

        /** The step's name: its own row's. */
        val title: String get() = when (this) {
            VIDEOS -> tr(R.string.update_music_videos)
            LYRICS -> tr(R.string.get_missing_lyrics)
            ANALYSE -> tr(R.string.analysis_now)
            MEASURE -> tr(R.string.measure_songs_now)
            DUPLICATES -> tr(R.string.dedup_scan_now)
        }

        /** The durable record belonging to this step. */
        val checkpointKind: String get() = when (this) {
            VIDEOS -> ScanCheckpointStore.VIDEOS
            LYRICS -> ScanCheckpointStore.LYRICS
            ANALYSE -> ScanCheckpointStore.ANALYSE
            MEASURE -> ScanCheckpointStore.MEASURE
            DUPLICATES -> ScanCheckpointStore.DEDUP
        }
    }

    /** Where a scan is: the step (1-based, of [count]) and that step's own count, when it has one yet. */
    data class State(
        val set: MeasureScope, val step: Step, val index: Int, val count: Int, val progress: Pair<Int, Int>?,
        /** Songs the step has in hand and not yet counted (the analysis' and measuring's several at once). */
        val underWay: Int = 0,
        /** A keep-up's ([keepUp]): the row and the notification say whose set is kept scanned. */
        val keepUp: Boolean = false,
    )

    private val _state = MutableStateFlow<State?>(null)
    /** The scan under way, or the one a stop left part-way ([running] says which). Null when none is. */
    val state: StateFlow<State?> = _state
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    private var job: Job? = null
    /** Serializes a replacement with the old run's last state/checkpoint writes. */
    private val lifecycle = Any()
    @Volatile private var run = 0
    /** This parent execution's identity; every child checkpoint and conditional stop uses the same one. */
    @Volatile private var runId: String? = null
    /** The steps of the scan a stop left part-way, and the one it stopped on: [resume] carries on from it. */
    @Volatile private var steps: List<Step> = emptyList()
    @Volatile private var at = 0
    @Volatile private var set: MeasureScope? = null
    /** The listener's mobile-data choice when this scan started, kept across stop/resume and process death. */
    @Volatile private var cellular = false
    /** This run is a keep-up ([keepUp]) over [only], the songs that joined [set] since it was scanned through. */
    @Volatile private var keepUp = false
    @Volatile private var only: List<String> = emptyList()
    /**
     * A whole scan's set as it started (read once it's under way): what its end marks as scanned ([KeptScans.mark]).
     * Songs that join while it runs aren't among them, so a keep-up still takes them up.
     */
    @Volatile private var startIds: List<String>? = null
    /** Set when the listener's own scan took a keep-up's step over: the keep-up gives up instead of following theirs. */
    @Volatile private var overtaken = false
    /**
     * Set when a step couldn't do its work (no network for it): a whole scan doesn't mark its set as scanned through, and
     * a keep-up's songs aren't added to the set's snapshot, so the next keep-up takes them up again.
     */
    @Volatile private var incomplete = false

    /** Whether a keep-up ([keepUp]) is under way. */
    val keepingUp: Boolean get() = keepUp && _running.value

    /** The steps a scan of [set] runs now: those that apply to it, in their order. */
    fun stepsFor(set: MeasureScope): List<Step> = Step.entries.filter { step ->
        when (step) {
            Step.MEASURE -> c.settings.current.normalize
            Step.DUPLICATES -> (set == MeasureScope.DOWNLOADED || set == MeasureScope.PHONE) && c.settings.current.behavior.dedup.enabled
            else -> true
        }
    }

    /**
     * How many of [set]'s songs a scan would work on now: lyrics due a look (or readings to work out), an analysis to
     * make, or (with Normalize on) a loudness figure to measure — what the picker says is left, so a finished scan reads
     * as finished. Music videos aren't counted: their step gets each one's sound address again on every run.
     */
    suspend fun left(set: MeasureScope, lyricsDue: MutableMap<Song, Boolean> = java.util.concurrent.ConcurrentHashMap()): Int {
        val ids = set.ids(c)
        val out = HashSet<String>()
        c.analysis.load()
        c.analyseSongs.pending(ids).mapTo(out) { it.second }
        if (c.settings.current.normalize) c.measureSongs.pending(ids).mapTo(out) { it.second }
        // The lyrics' own, of the songs not counted already (none while offline: that step is skipped then). Each song
        // is looked at once for all the sets ([lyricsDue], shared by the picker: Liked songs are in the Library too),
        // a few at once, as each look is a couple of database reads. Shared by the song as the set has it, not its id
        // alone: a download keeps its own copy of the song (its title, artists, length), and its lyrics are looked up
        // by those; the Library's answer for its own row once came from the download's, and stayed "left" for good.
        val songs = songsOf(set)
        val unknown = songs.filter { it.id !in out && it !in lyricsDue }
        kotlinx.coroutines.coroutineScope {
            unknown.chunked(((unknown.size + 3) / 4).coerceAtLeast(1)).map { chunk ->
                async(Dispatchers.IO) {
                    val due = c.downloads.lyricsLeft(chunk).toHashSet()
                    chunk.forEach { lyricsDue[it] = it.id in due }
                }
            }.awaitAll()
        }
        songs.forEach { if (lyricsDue[it] == true) out += it.id }
        return out.size
    }

    /** Starts a scan of [set] from its first step; one under way (or stopped part-way) is set aside. */
    fun start(set: MeasureScope): Unit = synchronized(lifecycle) {
        // Invalidate the old run before stopping it: its finally must not clear or hide the replacement's record.
        run++
        val keptUp = keepUp && _running.value
        val oldStep = steps.getOrNull(at)
        val oldRunId = runId
        stopStep()
        job?.cancel()
        // A keep-up set aside leaves no stopped count in its step's row.
        if (keptUp && oldStep != null && oldRunId != null) dropChild(oldStep, oldRunId)
        runId = ScanCheckpointStore.newRunId()
        this.set = set
        steps = stepsFor(set)
        at = 0
        cellular = c.settings.current.mixTempoOnCellular
        keepUp = false
        only = emptyList()
        startIds = null
        if (steps.isEmpty()) {
            _state.value = null
            _running.value = false
            clearCheckpoint()
            return
        }
        saveCheckpoint(ScanState.RUNNING)
        go(fresh = true, restoring = false)
    }

    /**
     * Starts a keep-up of [set] (Keep sets scanned): its steps over [only], the songs that joined it since it was scanned
     * through, gently. Refused (false) while any scan is under way or stopped part-way, or a scan of the listener's is:
     * theirs come first, and the keep-up is asked for again later.
     */
    fun keepUp(set: MeasureScope, only: List<String>): Boolean = synchronized(lifecycle) {
        if (only.isEmpty() || _running.value || _state.value != null || listenerBusy()) return false
        run++
        runId = ScanCheckpointStore.newRunId()
        this.set = set
        steps = stepsFor(set)
        at = 0
        cellular = c.settings.current.mixTempoOnCellular
        keepUp = true
        this.only = only.distinct()
        startIds = null
        if (steps.isEmpty()) {
            forget()
            return false
        }
        saveCheckpoint(ScanState.RUNNING)
        go(fresh = true, restoring = false)
        true
    }

    /**
     * Whether a scan of the listener's is under way or stopped part-way, which a keep-up leaves alone: each row's own
     * (a stopped one carries on from its count, which a keep-up's step would set aside) and the duplicate check's.
     */
    fun listenerBusy(): Boolean = listenerBusy(parentRunId = null)

    /** [listenerBusy], leaving out the children whose record is [parentRunId]'s (a keep-up's own). */
    private fun listenerBusy(parentRunId: String?): Boolean = Step.entries.any { step ->
        (childRunning(step) || stoppedPartWay(step)) && (parentRunId == null || !childIsMine(step, parentRunId))
    }

    /** Whether [step]'s own row holds a walk stopped part-way, to carry on from. */
    private fun stoppedPartWay(step: Step): Boolean = when (step) {
        Step.VIDEOS -> c.videoWalk.progress.value != null && !c.videoWalk.running.value
        Step.LYRICS -> c.downloads.lyricsPaused.value
        Step.ANALYSE -> c.analyseSongs.progress.value != null && !c.analyseSongs.running.value
        Step.MEASURE -> c.measureSongs.progress.value != null && !c.measureSongs.running.value
        Step.DUPLICATES -> false
    }

    /** Back at rest with nothing kept: a keep-up's end when it can't finish (stopped, or the listener's scan came first). */
    private fun forget() {
        _state.value = null
        set = null
        steps = emptyList()
        at = 0
        cellular = false
        keepUp = false
        only = emptyList()
        startIds = null
        overtaken = false
        incomplete = false
        _running.value = false
        clearCheckpoint()
    }

    /** What a run that went through every step leaves: a whole scan's set marked, or a keep-up's songs added to it. */
    private fun scannedThrough(set: MeasureScope) {
        runCatching {
            // A step skipped for want of a network left work undone: neither marks anything.
            if (incomplete) return@runCatching
            if (keepUp) c.keptScans.keptUp(set, only) else startIds?.let { c.keptScans.mark(set, it) }
        }
    }

    /** Carries on a scan a stop left part-way, from the step it stopped on. */
    fun resume(): Unit = synchronized(lifecycle) {
        if (_running.value) return
        // A keep-up isn't carried on by hand (its stop forgets it); one somehow left is dropped.
        if (keepUp) {
            forget()
            return
        }
        if (set == null || at >= steps.size) {
            _state.value = null
            clearCheckpoint()
            return
        }
        // A manual resume is a replacement execution: a delayed Stop from the stopped run must not reach its child.
        runId = ScanCheckpointStore.newRunId()
        saveCheckpoint(ScanState.RUNNING)
        go(fresh = false, restoring = false)
    }

    /** Takes up only a FullScan the process left [ScanState.RUNNING], never one the listener stopped or paused. */
    fun restoreInterrupted(): Boolean = synchronized(lifecycle) {
        if (_running.value) return false
        val checkpoint = c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)
            ?.takeIf { it.state == ScanState.RUNNING } ?: return false
        val snapshot = runCatching {
            scanJson.decodeFromString(FullScanSnapshot.serializer(), checkpoint.data)
        }.getOrNull()
        val restoredSet = snapshot?.let { runCatching { MeasureScope.valueOf(it.scope) }.getOrNull() }
        val restoredSteps = snapshot?.steps?.map { name -> runCatching { Step.valueOf(name) }.getOrNull() }
        val restoredAt = snapshot?.at
        if (restoredSet == null || restoredSteps.isNullOrEmpty() || restoredSteps.any { it == null } ||
            restoredAt == null || restoredAt !in restoredSteps.indices || (snapshot.keepUp && snapshot.only.isEmpty())
        ) {
            c.scanCheckpoints.clear(ScanCheckpointStore.FULL_SCAN)
            return false
        }
        val restoredRunId = checkpoint.runId ?: ScanCheckpointStore.newRunId()
        runId = restoredRunId
        set = restoredSet
        steps = restoredSteps.filterNotNull()
        at = restoredAt
        cellular = snapshot.cellular
        keepUp = snapshot.keepUp
        only = snapshot.only
        startIds = snapshot.ids
        overtaken = false
        incomplete = false
        // Old records predate run identities. Give the parent one now, before even a terminal-child skip can finish it.
        if (checkpoint.runId == null) saveCheckpoint(ScanState.RUNNING)
        // A child may have finished just before the process died, while the parent still named that step. Skip every
        // such terminal child and persist the advanced place before starting anything else.
        while (at < steps.size && shouldSkipChild(steps[at], restoring = true, parentRunId = restoredRunId)) {
            at++
            if (at < steps.size) saveCheckpoint(ScanState.RUNNING)
        }
        if (at >= steps.size) {
            scannedThrough(restoredSet)
            finishCheckpoint()
            _state.value = null
            this@FullScan.set = null
            steps = emptyList()
            at = 0
            cellular = false
            keepUp = false
            only = emptyList()
            startIds = null
            _running.value = false
            return false
        }
        saveCheckpoint(ScanState.RUNNING)
        go(fresh = false, restoring = true)
        return true
    }

    /** Stops this execution: the step under way stops (its own count is kept), and the next [resume] carries on from it. */
    fun stop(expectedRunId: String? = null, requireMatch: Boolean = false): Unit = synchronized(lifecycle) {
        if ((requireMatch || expectedRunId != null) && expectedRunId != runId) return
        if (!_running.value) return
        if (keepUp) {
            // A keep-up isn't left stopped part-way, holding the row and the picker: it's forgotten, its child's count
            // too, and asked for again on the next change to its set or the next start.
            val parentRunId = runId
            val step = steps.getOrNull(at)
            clearCheckpoint()
            run++
            job?.cancel()
            stopStep()
            if (step != null && parentRunId != null) dropChild(step, parentRunId)
            forget()
            return
        }
        // Persist the listener's stop before cancelling the orchestration or its child.
        saveCheckpoint(ScanState.STOPPED)
        run++
        job?.cancel()
        stopStep()
        _running.value = false
    }

    private fun saveCheckpoint(state: ScanState) {
        val scope = set ?: return
        if (steps.isEmpty() || at !in steps.indices) {
            clearCheckpoint()
            return
        }
        val snapshot = FullScanSnapshot(
            scope.name, steps.map { it.name }, at, cellular = cellular, keepUp = keepUp, only = only, ids = startIds,
        )
        c.scanCheckpoints.save(
            ScanCheckpointStore.FULL_SCAN, state, scanJson.encodeToString(FullScanSnapshot.serializer(), snapshot),
            runId = runId,
        )
    }

    private fun clearCheckpoint() = c.scanCheckpoints.clear(ScanCheckpointStore.FULL_SCAN)
    private fun finishCheckpoint() = c.scanCheckpoints.finish(ScanCheckpointStore.FULL_SCAN)

    /** Terminal children of this FullScan execution are skipped on process restore, but never on a manual resume. */
    private fun shouldSkipChild(step: Step, restoring: Boolean, parentRunId: String): Boolean {
        val checkpoint = c.scanCheckpoints.load(step.checkpointKind) ?: return false
        if (checkpoint.owner != ScanCheckpointStore.OWNER_FULL_SCAN || checkpoint.runId != parentRunId) return false
        return checkpoint.state == ScanState.DONE ||
            (restoring && (checkpoint.state == ScanState.STOPPED || checkpoint.state == ScanState.PAUSED))
    }

    /** A child already moving may be followed only when its durable record belongs to this FullScan execution. */
    private fun ownsRunningChild(step: Step, parentRunId: String): Boolean {
        val checkpoint = c.scanCheckpoints.load(step.checkpointKind) ?: return false
        if (checkpoint.state != ScanState.RUNNING || checkpoint.owner != ScanCheckpointStore.OWNER_FULL_SCAN ||
            checkpoint.runId != parentRunId
        ) return false
        return childRunning(step)
    }

    private fun childRunning(step: Step): Boolean = when (step) {
        Step.VIDEOS -> c.videoWalk.running.value
        Step.LYRICS -> c.downloads.lyricsRunning.value
        Step.ANALYSE -> c.analyseSongs.running.value
        Step.MEASURE -> c.measureSongs.running.value
        Step.DUPLICATES -> c.dedup.scanner.running.value
    }

    private fun stopStep() {
        if (!_running.value) return
        when (steps.getOrNull(at)) {
            Step.VIDEOS -> c.videoWalk.stop(expectedRunId = runId, requireMatch = true)
            Step.LYRICS -> c.downloads.stopLyrics(expectedRunId = runId, requireMatch = true)
            Step.ANALYSE -> c.analyseSongs.stop(expectedRunId = runId, requireMatch = true)
            Step.MEASURE -> c.measureSongs.stop(expectedRunId = runId, requireMatch = true)
            Step.DUPLICATES -> c.dedup.scanner.stop(expectedRunId = runId, requireMatch = true)
            null -> Unit
        }
    }

    /**
     * Forgets what a keep-up's stopped [step] left in its own row (a count to carry on from), while that record is still
     * the keep-up's ([parentRunId]): the listener didn't start it, so their row shouldn't offer to carry it on.
     */
    private fun dropChild(step: Step, parentRunId: String) {
        if (!childIsMine(step, parentRunId)) return
        when (step) {
            Step.VIDEOS -> if (stoppedPartWay(step)) c.videoWalk.start(emptyList())
            // Whether or not it has said it stopped yet: the song in hand may still be finishing.
            Step.LYRICS -> c.downloads.dropStoppedLyrics(parentRunId)
            Step.ANALYSE -> if (stoppedPartWay(step)) c.analyseSongs.start(emptyList(), network = false)
            Step.MEASURE -> if (stoppedPartWay(step)) c.measureSongs.start(emptyList(), network = false)
            // Its count isn't shown once stopped, and what it fingerprinted is kept.
            Step.DUPLICATES -> Unit
        }
    }

    /**
     * Whether the listener's own scan has taken a keep-up's [step] over (its child's record is no longer this run's), or
     * started beside it: the keep-up gives up ([overtaken]) rather than follow theirs or start its next step over it.
     */
    private fun lostToListener(step: Step, parentRunId: String): Boolean {
        if (!keepUp) return false
        val record = c.scanCheckpoints.load(step.checkpointKind)
        val mine = record != null && record.owner == ScanCheckpointStore.OWNER_FULL_SCAN && record.runId == parentRunId
        if (mine && Step.entries.none { it != step && childRunning(it) }) return false
        overtaken = true
        return true
    }

    private fun go(fresh: Boolean, restoring: Boolean): Unit = synchronized(lifecycle) {
        val set = set ?: return
        if (steps.isEmpty() || at !in steps.indices) {
            _running.value = false
            clearCheckpoint()
            return
        }
        val parentRunId = runId ?: return@synchronized
        val mine = ++run
        val keeping = keepUp
        overtaken = false
        // A step skipped earlier in this run still counts after a stop and a resume.
        if (fresh) incomplete = false
        // Set before launching, so the foreground service started by the same tap sees the scan as running at once.
        _running.value = true
        if (!fresh) _state.value = State(set, steps[at], at + 1, steps.size, null, keepUp = keeping)
        job = scope.launch(Dispatchers.IO) {
            var finished = false
            try {
                // A scan of the phone's files restored with no screen up: they aren't read until something asks, and an
                // unread set looks empty to every step.
                if (set == MeasureScope.PHONE) c.localMusic.ensureScanned()
                // A whole scan's set as it starts, for its end to mark as scanned (the first step's place saves it).
                if (fresh && !keeping) {
                    val ids = runCatching { set.ids(c).distinct() }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
                    synchronized(lifecycle) { if (mine == run) startIds = ids }
                }
                // Only a manual resume carries on the stopped child's in-memory state. Process restoration is driven by
                // the child's durable record and the parent's saved place.
                var carryOn = !fresh && !restoring
                while (true) {
                    val next = synchronized(lifecycle) {
                        if (mine != run) return@launch
                        if (at >= steps.size) {
                            finished = true
                            return@launch
                        }
                        val step = steps[at]
                        // A keep-up starts no step over a scan of the listener's (one it already has under way, taken up
                        // after the process restarted, is its own).
                        if (keeping && listenerBusy(parentRunId)) {
                            overtaken = true
                            return@launch
                        }
                        if (!fresh && shouldSkipChild(step, restoring, parentRunId)) {
                            carryOn = false
                            at++
                            if (at >= steps.size) {
                                finished = true
                                return@launch
                            }
                            // The skipped child is terminal; persist the next place before any later child starts.
                            saveCheckpoint(ScanState.RUNNING)
                            null
                        } else {
                            // Move the durable place before this step starts: death during step N must restore N, not step 1.
                            saveCheckpoint(ScanState.RUNNING)
                            _state.value = State(set, step, at + 1, steps.size, null, keepUp = keeping)
                            Triple(step, carryOn, restoring)
                        }
                    } ?: continue
                    val (step, resuming, processRestore) = next
                    carryOn = false
                    runCatching {
                        runStep(step, set, resuming, processRestore, parentRunId) { p, underWay ->
                            synchronized(lifecycle) {
                                if (mine == run) _state.value = State(set, step, at + 1, steps.size, p, underWay, keeping)
                            }
                        }
                    }.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                    // Stopped during it: the place is kept, for [resume] to take this step up again.
                    synchronized(lifecycle) {
                        if (mine != run) return@launch
                        // The listener's scan took the keep-up's step over: theirs runs on, and the keep-up gives up.
                        if (keeping && overtaken) return@launch
                        // A step of its own left stopped part-way (the lyrics pass stops when the network goes).
                        if (keeping && stoppedPartWay(step) && childIsMine(step, parentRunId)) incomplete = true
                        at++
                    }
                }
            } finally {
                // Every step done: the row rests, and the next tap asks for a catalogue again. The lifecycle lock keeps
                // a replacement from superseding this run between the generation check and these last writes.
                synchronized(lifecycle) {
                    if (mine == run) {
                        // A keep-up leaves no step of its own stopped part-way (the lyrics pass stops when the
                        // network goes) for the listener's rows to offer to carry on.
                        if (keeping && (finished || overtaken)) steps.forEach { dropChild(it, parentRunId) }
                        if (finished) {
                            scannedThrough(set)
                            _state.value = null
                            this@FullScan.set = null
                            steps = emptyList()
                            at = 0
                            cellular = false
                            keepUp = false
                            only = emptyList()
                            startIds = null
                            incomplete = false
                            finishCheckpoint()
                        } else if (keeping && overtaken) {
                            forget()
                        }
                        _running.value = false
                    }
                }
            }
        }
    }

    /** Whether [step]'s child record is this run's, as after a process restart that left it under way. */
    private fun childIsMine(step: Step, parentRunId: String): Boolean =
        c.scanCheckpoints.load(step.checkpointKind)
            ?.let { it.owner == ScanCheckpointStore.OWNER_FULL_SCAN && it.runId == parentRunId } == true

    /** Runs [step] over [set] and returns once it has ended, telling [show] its count as it goes. */
    private suspend fun runStep(
        step: Step, set: MeasureScope, resuming: Boolean, restoring: Boolean, parentRunId: String,
        show: (Pair<Int, Int>?, Int) -> Unit,
    ) {
        if ((resuming || restoring) && shouldSkipChild(step, restoring, parentRunId)) return
        val mayResume = resuming || restoring
        when (step) {
            Step.VIDEOS -> {
                val restored = mayResume && c.videoWalk.restoreInterrupted(
                    expectedOwner = ScanCheckpointStore.OWNER_FULL_SCAN, expectedRunId = parentRunId,
                )
                if (restored) {
                    follow(c.videoWalk.running, c.videoWalk.progress, show, step, parentRunId)
                    return
                }
                if (mayResume && ownsRunningChild(step, parentRunId)) {
                    follow(c.videoWalk.running, c.videoWalk.progress, show, step, parentRunId)
                    return
                }
                if (!c.network.isOnline()) {
                    incomplete = true
                    return
                }
                if (resuming && c.videoWalk.progress.value != null) {
                    c.videoWalk.resume(owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = parentRunId)
                } else {
                    val all = VideoScope.valueOf(set.name).videos(c)
                    // A keep-up's: only the new songs that are music videos, each only matched.
                    val videos = if (keepUp) only.toHashSet().let { new -> all.filter { it.id in new } } else all
                    if (videos.isEmpty()) return
                    c.videoWalk.start(
                        videos, VideoWalk.LISTENER_WIDTH, owner = ScanCheckpointStore.OWNER_FULL_SCAN,
                        runId = parentRunId, gentle = keepUp,
                    )
                }
                follow(c.videoWalk.running, c.videoWalk.progress, show, step, parentRunId)
            }
            Step.LYRICS -> {
                val restored = mayResume && c.downloads.restoreInterruptedLyrics(
                    expectedOwner = ScanCheckpointStore.OWNER_FULL_SCAN, expectedRunId = parentRunId,
                )
                if (restored) {
                    follow(c.downloads.lyricsRunning, c.downloads.lyricsPass, show, step, parentRunId)
                    return
                }
                if (mayResume && ownsRunningChild(step, parentRunId)) {
                    follow(c.downloads.lyricsRunning, c.downloads.lyricsPass, show, step, parentRunId)
                    return
                }
                if (!c.network.isOnline()) {
                    incomplete = true
                    return
                }
                if (resuming && c.downloads.lyricsPaused.value) {
                    // The stopped pass carries on with the songs it hadn't got to.
                    c.downloads.backfillLyrics(
                        force = true, service = false, owner = ScanCheckpointStore.OWNER_FULL_SCAN,
                        runId = parentRunId,
                    )
                } else {
                    val all = songsOf(set)
                    val songs = if (keepUp) only.toHashSet().let { new -> all.filter { it.id in new } } else all
                    if (songs.isEmpty()) return
                    // Songs looked up in the last few days are left out, as the automatic pass leaves them: a scan run
                    // again over the same set only asks for what's new (Get missing lyrics itself asks for them all).
                    // A keep-up's is as wide, but waits while music plays.
                    c.downloads.backfillLyrics(
                        force = true, songs = songs, service = false, retryWait = true,
                        owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = parentRunId, gentle = keepUp,
                    )
                }
                follow(c.downloads.lyricsRunning, c.downloads.lyricsPass, show, step, parentRunId)
            }
            Step.ANALYSE -> {
                // The analysis counts what's analysed from what it keeps in memory: read first, as its own row does.
                c.analysis.load()
                walk(step, c.analyseSongs, set, resuming, restoring, parentRunId, show)
            }
            Step.MEASURE -> walk(step, c.measureSongs, set, resuming, restoring, parentRunId, show)
            Step.DUPLICATES -> {
                val restored = mayResume && c.dedup.scanner.restoreInterrupted(
                    expectedOwner = ScanCheckpointStore.OWNER_FULL_SCAN, expectedRunId = parentRunId,
                )
                if (restored) {
                    follow(c.dedup.scanner.running, c.dedup.scanner.progress, show, step, parentRunId)
                    return
                }
                if (mayResume && ownsRunningChild(step, parentRunId)) {
                    follow(c.dedup.scanner.running, c.dedup.scanner.progress, show, step, parentRunId)
                    return
                }
                c.dedup.scanner.start(owner = ScanCheckpointStore.OWNER_FULL_SCAN, runId = parentRunId)
                follow(c.dedup.scanner.running, c.dedup.scanner.progress, show, step, parentRunId)
            }
        }
    }

    /** "Analyse now" or "Measure songs now" over [set]: only what's left, on the network its own row would use. */
    private suspend fun walk(
        step: Step, work: MeasureSongs, set: MeasureScope, resuming: Boolean, restoring: Boolean, parentRunId: String,
        show: (Pair<Int, Int>?, Int) -> Unit,
    ) {
        val mayResume = resuming || restoring
        val restored = mayResume && work.restoreInterrupted(
            expectedOwner = ScanCheckpointStore.OWNER_FULL_SCAN, expectedRunId = parentRunId,
        )
        var usedNetwork = work.network(cellular)
        if (!restored && !(mayResume && ownsRunningChild(step, parentRunId))) {
            // A keep-up's: only the new songs, one at a time while music plays and full width when it isn't.
            val pairs = work.pending(if (keepUp) only else set.ids(c))
            if (pairs.isEmpty()) return
            usedNetwork = work.network(cellular)
            work.start(
                pairs, usedNetwork, cellular = cellular, owner = ScanCheckpointStore.OWNER_FULL_SCAN,
                runId = parentRunId, gentle = keepUp,
            )
        }
        // With the songs under way: several long ones at once can be a minute before the first is counted.
        combine(work.running, work.progress, work.underWay) { r, p, u -> Triple(r, p, u) }
            .takeWhile { it.first && !lostToListener(step, parentRunId) }.collect { (_, p, u) -> show(p, u) }
        // On mobile data without cellular scanning allowed, streams not on the phone couldn't be fetched: leave the
        // run incomplete so neither a whole scan marks the set nor a keep-up snapshots unscanned songs.
        if (!usedNetwork && !work.couldnt.value.isNullOrEmpty()) incomplete = true
    }

    /**
     * Waits for a walk to end ([running] false), passing its count on as it moves; a keep-up's stops waiting once the
     * listener's scan has taken it over ([lostToListener]).
     */
    private suspend fun follow(
        running: Flow<Boolean>, progress: Flow<Pair<Int, Int>?>, show: (Pair<Int, Int>?, Int) -> Unit,
        step: Step, parentRunId: String,
    ) {
        combine(running, progress) { r, p -> r to p }
            .takeWhile { it.first && !lostToListener(step, parentRunId) }.collect { show(it.second, 0) }
    }

    /** [set]'s songs themselves (the lyrics pass needs more than ids). */
    private suspend fun songsOf(set: MeasureScope): List<Song> = when (set) {
        // Room's IN list takes a few hundred at a time, as elsewhere in Prism.
        MeasureScope.LIBRARY -> c.smart.knownIds().chunked(500).flatMap { c.db.songs().getAll(it) }.map { it.toSong() }
        MeasureScope.DOWNLOADED -> c.downloads.completedSongs()
        // A scan restored with no screen up: the phone's files aren't read until something asks.
        MeasureScope.PHONE -> c.localMusic.also { it.ensureScanned() }.tracks.value.map { it.song }
        MeasureScope.LIKED -> c.db.songs().liked().map { it.toSong() }
    }.distinctBy { it.id }
}
