package com.prism.music.data

import com.prism.music.data.model.Song
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.VideoScanSnapshot
import com.prism.music.data.scan.scanJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A walk over the music videos of a catalogue: what "Update music videos" runs (Settings → Downloads & storage → Music
 * videos), the same shape as [com.prism.music.data.MeasureSongs]: it runs only when asked, a press starts a walk over the
 * set that was picked, a tap while it runs stops it with its count kept, and the next tap carries on from there.
 *
 * [progress] is the walk's own count — videos looked at of videos to look at — so the row and the notification say the
 * work actually being done. [look] does one video's work: find its song (kept for the lists, which also happens as songs
 * are found while scrolling or playing) and get its sound ready. A video that fails (no network, a video YouTube won't
 * serve) is counted and the walk carries on; the next press asks again.
 *
 * Only one walk runs at a time: a start (from the row, Scan a set of songs or the daily preparation) or a resume takes the
 * place of the walk already running, which stops looking at once. A walk may look at a few videos at a time ([start]'s
 * width): each one is mostly waiting on the network, so a walk the listener started goes faster that way, while the daily
 * one stays at one.
 */
class VideoWalk(
    private val scope: CoroutineScope,
    /** What to do with one music video. */
    private val look: suspend (Song) -> Unit,
    /** After a walk runs through its whole set (not one stopped part-way): what its pairs mean elsewhere. */
    private val finished: () -> Unit = {},
    /** Durable restart records for listener and FullScan walks; automatic one-at-a-time walks leave none. */
    private val checkpoints: ScanCheckpointStore? = null,
    private val checkpointKind: String? = null,
    /**
     * A gentle walk's work on one video (Keep sets scanned): its song found and kept, without getting its sound ready —
     * a stream address expires within hours, and a keep-up runs whether or not the video is played soon.
     */
    private val match: suspend (Song) -> Unit = look,
    /** A gentle walk's wait before each video: returns once no music is playing or loading. */
    private val quiet: suspend () -> Unit = {},
) {
    companion object {
        /** How many videos a walk the listener started looks at at once (the daily preparation's looks at one). */
        const val LISTENER_WIDTH = 3
    }

    /** Videos looked at of videos to look at: while a walk runs, and after a stop (for [resume]). Null when none is. */
    val progress = MutableStateFlow<Pair<Int, Int>?>(null)
    val running = MutableStateFlow(false)

    /** Guards the walk's own state below: starts and stops come from the main thread, counts from the walk's workers. */
    private val lock = Any()
    private var job: Job? = null
    /** Which run is the current one: a stopped or replaced run's steps and end are not its to show. */
    @Volatile private var walk = 0
    /** The set a stopped walk was over, kept so a second tap carries on with it rather than starting a new set. */
    private var targets: List<Song> = emptyList()
    /**
     * The ids of [targets] looked at; kept when the walk is stopped. A set rather than a count, since a walk looking at a
     * few videos at once finishes them out of order: a resume looks at exactly the ones not in it.
     */
    private var done: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** How many videos at once the current set is walked with, kept for [resume]. */
    private var width = 1
    /** Who started this set, kept across a stop and written in the checkpoint envelope. */
    private var owner: String? = null
    /** Identity of the current walk: a delayed Stop may cancel only the walk whose id it captured. */
    private var runId: String? = null
    /** Listener walks and FullScan's own walk survive the process; the player's and daily walk do not. */
    private var listener = false
    /** A keep-up's walk: one video at a time, only matched ([match]), none started while music plays ([quiet]). */
    private var gentle = false

    /**
     * Whether the current set (running, or stopped part-way) is the listener's ([LISTENER_WIDTH]) or FullScan's, not the
     * daily automatic one: Prism's own run leaves a listener's walk alone, but not a stopped run of its own.
     */
    val listeners: Boolean get() = synchronized(lock) { listener }

    /** The music videos [videos] holds, each once: the walk's own set. */
    private fun videosOf(videos: List<Song>): List<Song> = videos
        .filter { it.isVideo && !it.isLive && !it.isEpisode && !it.isLocal && !it.isRss }
        .distinctBy { it.id }

    /**
     * Starts a walk over [videos], from its first video, looking at [width] of them at a time. Any walk already running
     * stops and this one takes its place. [gentle]: a keep-up's walk, one video at a time.
     */
    fun start(videos: List<Song>, width: Int = 1, owner: String? = null, runId: String? = null, gentle: Boolean = false) {
        synchronized(lock) {
            targets = videosOf(videos)
            // A new set of its own: a replaced walk's last step can't land in this one's count.
            done = ConcurrentHashMap.newKeySet()
            this.gentle = gentle
            this.width = if (gentle) 1 else width.coerceAtLeast(1)
            this.owner = owner
            this.runId = runId ?: ScanCheckpointStore.newRunId()
            listener = this.width > 1 || owner == ScanCheckpointStore.OWNER_FULL_SCAN
            go()
        }
    }

    /**
     * Carries on a stopped walk with the videos it hadn't looked at, as many at a time as it was started with; does nothing
     * when there's none (or it finished).
     */
    fun resume(owner: String? = null, runId: String? = null) {
        synchronized(lock) {
            // A manual resume is a new owner decision, even when it carries on a stopped FullScan set.
            this.owner = owner
            this.runId = runId ?: ScanCheckpointStore.newRunId()
            listener = width > 1 || owner == ScanCheckpointStore.OWNER_FULL_SCAN
            gentle = gentle && owner == ScanCheckpointStore.OWNER_FULL_SCAN
            if (targets.isEmpty() || done.size >= targets.size) {
                targets = emptyList()
                done = ConcurrentHashMap.newKeySet()
                progress.value = null
                finishCheckpoint()
                return
            }
            go()
        }
    }

    /** Takes up only a running walk with [expectedOwner] and, when given, [expectedRunId]. */
    fun restoreInterrupted(expectedOwner: String? = null, expectedRunId: String? = null): Boolean = synchronized(lock) {
        if (running.value) return@synchronized false
        val store = checkpoints ?: return@synchronized false
        val kind = checkpointKind ?: return@synchronized false
        val saved = store.load(kind) ?: return@synchronized false
        if (saved.state != ScanState.RUNNING || saved.owner != expectedOwner ||
            (expectedRunId != null && saved.runId != expectedRunId)) return@synchronized false
        val snapshot = runCatching {
            scanJson.decodeFromString(VideoScanSnapshot.serializer(), saved.data)
        }.getOrNull()?.takeIf { it.targets.isNotEmpty() && it.width > 0 } ?: run {
            store.clear(kind)
            return@synchronized false
        }
        targets = snapshot.targets
        done = ConcurrentHashMap.newKeySet<String>().apply { addAll(snapshot.done) }
        width = snapshot.width
        listener = snapshot.listener
        gentle = snapshot.gentle
        owner = saved.owner
        runId = saved.runId ?: ScanCheckpointStore.newRunId()
        go()
    }

    /** Stops the walk, keeping its count so [resume] carries on rather than starting over. */
    fun stop(expectedRunId: String? = null, requireMatch: Boolean = false) {
        synchronized(lock) {
            if ((requireMatch || expectedRunId != null) && expectedRunId != runId) return
            // The durable stop is written before cancellation: death from here on must not restart this walk.
            if (targets.isNotEmpty()) saveCheckpoint(ScanState.STOPPED)
            walk++
            job?.cancel()
            job = null
            running.value = false
        }
    }

    /** Called holding [lock]. An automatic walk replaces any restart record with no record of its own. */
    private fun saveCheckpoint(state: ScanState) {
        val store = checkpoints ?: return
        val kind = checkpointKind ?: return
        if (!listener || targets.isEmpty()) {
            store.clear(kind)
            return
        }
        val snapshot = VideoScanSnapshot(targets, done.toSet(), width, listener, gentle)
        store.save(kind, state, scanJson.encodeToString(VideoScanSnapshot.serializer(), snapshot), owner, runId)
    }

    private fun clearCheckpoint() {
        val store = checkpoints ?: return
        val kind = checkpointKind ?: return
        store.clear(kind)
    }

    /** Keeps the last payload and owner as DONE so FullScan can tell a finished child from a missing one. */
    private fun finishCheckpoint() {
        val store = checkpoints ?: return
        val kind = checkpointKind ?: return
        store.finish(kind)
    }

    /** Runs the current set's videos not looked at yet, in place of any walk running. Called holding [lock]. */
    private fun go(): Boolean {
        // Only one walk at a time: the one running stops here, and its workers see they're no longer the current walk.
        val mine = ++walk
        job?.cancel()
        job = null
        val list = targets
        if (list.isEmpty()) {
            running.value = false
            progress.value = null
            finishCheckpoint()
            return false
        }
        val seen = done
        val left = list.filter { it.id !in seen }
        if (left.isEmpty()) {
            targets = emptyList()
            done = ConcurrentHashMap.newKeySet()
            running.value = false
            progress.value = null
            finishCheckpoint()
            return false
        }
        // Save before launching: a process death from here on leaves a RUNNING record to take up again.
        saveCheckpoint(ScanState.RUNNING)
        // Set before launching, so a foreground service started by the same tap sees the walk as running at once.
        running.value = true
        progress.value = seen.size to list.size
        val easy = gentle
        val workers = if (easy) 1 else width.coerceIn(1, left.size)
        job = scope.launch(Dispatchers.IO) {
            try {
                // Each worker takes the next video when it's free, so the set's order holds; a video is counted only when
                // its look has finished, so the count never runs ahead of the work done.
                val next = AtomicInteger()
                coroutineScope {
                    repeat(workers) {
                        launch {
                            while (true) {
                                // Stopped (or taken over) part-way: nothing more is looked at.
                                if (walk != mine || !isActive) return@launch
                                val i = next.getAndIncrement()
                                if (i >= left.size) return@launch
                                val video = left[i]
                                try {
                                    if (easy) {
                                        quiet()
                                        match(video)
                                    } else {
                                        look(video)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    // A video that couldn't be looked at is counted, not walked again: the next press asks again.
                                }
                                synchronized(lock) {
                                    // Stopped during it: not counted, and a [resume] takes it up again.
                                    if (walk != mine) return@launch
                                    seen += video.id
                                    progress.value = seen.size to list.size
                                    // One atomic write per finished video: death may redo only the looks still in flight.
                                    saveCheckpoint(ScanState.RUNNING)
                                }
                            }
                        }
                    }
                }
                // Finished: the count clears, so the row rests and the next tap opens the set picker again.
                val whole = synchronized(lock) {
                    if (walk == mine) {
                        targets = emptyList()
                        done = ConcurrentHashMap.newKeySet()
                        progress.value = null
                        finishCheckpoint()
                    }
                    walk == mine
                }
                if (whole) finished()
            } finally {
                synchronized(lock) {
                    if (walk == mine) {
                        running.value = false
                        job = null
                    }
                }
            }
        }
        return true
    }
}
