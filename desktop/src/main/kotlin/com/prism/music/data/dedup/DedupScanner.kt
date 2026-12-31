package com.prism.music.data.dedup

import com.prism.music.data.scan.DedupScanSnapshot
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.scanJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The manual "Find duplicate songs" walk, the desktop port of the phone's walk: nothing runs at startup or when the
 * setting changes; a press starts a walk, a stop keeps the count, and pressing again resumes the same set from where it
 * stopped instead of starting a new set with a smaller total and a reset counter.
 *
 * Only unindexed, stale or failed files are decoded; the rest are read from the persistent cache. A file that cannot be
 * decoded is marked failed, skipped, and the walk carries on.
 */
class DedupScanner(
    private val scope: CoroutineScope,
    private val store: DedupStore,
    /** The files in the scope of the scan (local files and downloads), as (stable file key, stable song/form id, path). */
    private val files: suspend () -> List<FileRef>,
    /** Decodes one file and makes its fingerprint. Implemented with desktop decoders and ShazamSignature. */
    private val fingerprintOf: suspend (FileRef) -> AudioFingerprint,
    /** Called with freshly computed automatic statements after the walk. */
    private val onAutomatic: suspend (List<Relation>) -> Unit,
    /** A file that already had a fingerprint changed on disk: manual decisions involving it need a warning. */
    private val onFileChanged: suspend (FileRef) -> Unit = {},
    /**
     * How many files are fingerprinted at once; the desktop uses [fingerprintWorkers]. [fingerprintOf],
     * [onFileChanged] and the store are then called from that many coroutines together.
     */
    private val workers: Int = 1,
    /** The heap's room to grow, asked before each file starts beside others ([heapHeadroom]; a stand-in in tests). */
    private val headroom: () -> Long = { heapHeadroom() },
    /** Durable restart records for this manual walk; completed fingerprints remain in [store]. */
    private val checkpoints: ScanCheckpointStore? = null,
    private val checkpointKind: String? = null,
    /**
     * Cancellation-aware form of [fingerprintOf]: every call is handed a check of the walk that started it, so a
     * blocking decode stops as soon as a newer press or Stop takes over that walk.
     */
    private val fingerprintCancellable: (suspend (FileRef, () -> Boolean) -> AudioFingerprint)? = null,
) {
    data class FileRef(
        /** Stable identity of the file: the local song id (path-derived) or `download:<id>`. */
        val key: String,
        val songId: String,
        /** On the desktop a file path (local library or finished download). */
        val uri: String,
        val sizeBytes: Long,
        val modifiedMs: Long,
        val durationMs: Long,
    )

    /** Files processed of files to process, while a walk runs. Null when none is under way. */
    val progress = MutableStateFlow<Pair<Int, Int>?>(null)
    val running = MutableStateFlow(false)
    /** New files appeared since the last scan: they stay visible, with an "index out of date" hint. */
    val indexOutdated = MutableStateFlow(false)

    /** Serializes starts, stops, restores and the state/checkpoint part of a walk's finalization. */
    private val lifecycleLock = Any()
    private var job: Job? = null
    /** Read by every worker of a walk, on their own threads, to see whether a newer press has taken over. */
    @Volatile private var walk = 0
    /** The current walk's own cancellation flag: a newer walk or Stop marks the old one before starting/returning. */
    @Volatile private var walkToken: AtomicBoolean = AtomicBoolean(true)
    /** The set the current (or stopped) walk was over; kept so a second press continues it, not a new set. */
    @Volatile private var walkSet: List<FileRef> = emptyList()
    /** The files when [walkSet] was taken: one added or removed since means the next press starts afresh. */
    @Volatile private var walkFiles: Set<String> = emptySet()
    /** Files processed in that walk; kept when it is stopped. */
    @Volatile private var done = 0
    /** Whether the current walk finished. Only a finished walk's set is thrown away by the next press. */
    @Volatile private var finished = false
    /** Keys of cached files whose size or mtime changed since the last scan. */
    private var changed = emptySet<String>()
    /** The orchestration that started this walk, so a FullScan child is not restored on its own. */
    @Volatile private var owner: String? = null
    /** Identity of the current walk: a delayed Stop may cancel only the walk whose id it captured. */
    private var runId: String? = null

    private suspend fun remaining(set: List<FileRef>): List<FileRef> = needed(set).todo

    /** Called holding [lifecycleLock]; [mine] keeps an old coroutine from touching its replacement's record. */
    private fun saveCheckpoint(mine: Int, state: ScanState) {
        if (mine != walk) return
        val store = checkpoints ?: return
        val kind = checkpointKind ?: return
        if (walkFiles.isEmpty()) {
            store.clear(kind)
            return
        }
        val snapshot = DedupScanSnapshot(walkFiles)
        store.save(kind, state, scanJson.encodeToString(DedupScanSnapshot.serializer(), snapshot), owner, runId)
    }

    private fun finishCheckpoint(mine: Int) {
        if (mine != walk) return
        val store = checkpoints ?: return
        val kind = checkpointKind ?: return
        store.finish(kind)
    }

    /** What a scan of [set] would do, and whether the index doesn't match it (the "new files" hint). */
    private data class Need(val todo: List<FileRef>, val newFiles: Boolean)

    private suspend fun needed(set: List<FileRef>): Need = withContext(Dispatchers.IO) {
        val cached = store.fingerprintMetas().associateBy { it.key }
        val excluded = store.exclusions()
        val changedKeys = set.filter { ref ->
            ref.key !in excluded && cached[ref.key]?.let { row -> row.sizeBytes != ref.sizeBytes || row.modifiedMs != ref.modifiedMs } ?: false
        }.map { it.key }.toSet()
        changed = changedKeys
        // Each cached row carries its own algorithm version. Comparing against a separate "last completed walk"
        // marker would make every finished file look stale again while a walk is stopped, resetting progress to zero
        // on the next press. The row's version is the authoritative check (and still forces a re-scan after a change).
        val todo = set.filter { ref ->
            ref.key !in excluded && cached[ref.key]?.let { row ->
                row.version != AudioFingerprint.VERSION || row.state != "ok" || row.sizeBytes != ref.sizeBytes || row.modifiedMs != ref.modifiedMs
            } ?: true
        }
        // The hint means the index doesn't match the files: a file it has never seen, or one that changed since. A row
        // that failed is not new — the file was seen, and the next scan retries it — so it must not hold the hint on for
        // the life of the install; a file the listener set aside is not the index's to cover either.
        Need(todo, set.any { it.key !in cached && it.key !in excluded } || changedKeys.isNotEmpty())
    }

    /** Files that need a fingerprint now: no cache, a changed size/mtime, an old algorithm, or a previous failure. */
    suspend fun pending(): List<FileRef> = pending(files())

    private suspend fun pending(current: List<FileRef>): List<FileRef> {
        val need = needed(current)
        // A new file is not hidden: it shows at once, and the hint says a scan would group it.
        indexOutdated.value = need.newFiles
        store.setMeta(DedupStore.META_INDEX_OUTDATED, need.newFiles.toString())
        return need.todo
    }

    /**
     * Starts a walk, or resumes the one a previous press stopped. A stopped walk keeps its count and its total, so
     * pressing "Find duplicate songs now" again carries on from where it left off rather than showing a fresh count
     * over only the files that are left.
     *
     * The set is only carried on while the files are the ones it was taken over: a file added or removed since would be
     * left out while the walk's end marked the index up to date, so a changed set starts over.
     */
    fun start(owner: String? = null, runId: String? = null) {
        synchronized(lifecycleLock) {
            this.owner = owner
            this.runId = runId ?: ScanCheckpointStore.newRunId()
            startLocked(restoredKeys = null)
        }
    }

    /** Called holding [lifecycleLock]. */
    private fun startLocked(restoredKeys: Set<String>?) {
        val previousToken = walkToken
        val mine = ++walk
        previousToken.set(true)
        val token = AtomicBoolean(false)
        walkToken = token
        job?.cancel()
        job = null
        if (restoredKeys == null && checkpoints != null && checkpointKind != null) {
            // Claim the new run before the asynchronous due-check too. A stop or process death during that check must
            // have a record; an empty payload is deliberately discarded by restore as "nothing known".
            val snapshot = DedupScanSnapshot(walkFiles)
            checkpoints.save(
                checkpointKind, ScanState.RUNNING,
                scanJson.encodeToString(DedupScanSnapshot.serializer(), snapshot), owner, runId,
            )
        }
        // Set this before launching so any observer of the scan's start sees the walk as running at once.
        running.value = true
        scope.launch(Dispatchers.IO) {
            try {
                // Old-format blobs are large; drop them once, at the start of a walk, before new ones are written.
                store.dropOldVersions()
                val current = files()
                val currentKeys = current.map { it.key }.toSet()
                val continuing = synchronized(lifecycleLock) {
                    if (mine != walk) return@launch
                    if (restoredKeys != null) {
                        // The checkpoint has keys, not FileRefs. Use today's refs for those keys so changed files are
                        // stale again; a changed file set takes the ordinary fresh-pending path below.
                        walkFiles = restoredKeys
                        walkSet = if (currentKeys == restoredKeys) current else emptyList()
                        currentKeys == restoredKeys && walkSet.isNotEmpty()
                    } else {
                        !finished && walkSet.isNotEmpty() && currentKeys == walkFiles
                    }
                }
                val todo = if (continuing) {
                    val keys = synchronized(lifecycleLock) {
                        if (mine != walk) return@launch
                        walkSet.map { it.key }.toSet()
                    }
                    // The refs as they are now, not as they were when the walk stopped: a file re-encoded meanwhile is
                    // walked again rather than counted as done by its old size.
                    remaining(current.filter { it.key in keys })
                } else {
                    pending(current)
                }
                if (todo.isEmpty()) {
                    if (continuing) {
                        // Stopped after its last file (or the rest was scanned some other way): finish it, so the count
                        // clears and the next press takes a new set. Its grouping may never have run, hence the compare.
                        recompute()
                    }
                    synchronized(lifecycleLock) { if (mine != walk) return@launch }
                    if (continuing) {
                        store.setMeta(DedupStore.META_ALGORITHM, AudioFingerprint.VERSION.toString())
                        store.setMeta(DedupStore.META_INDEX_OUTDATED, "false")
                    }
                    synchronized(lifecycleLock) {
                        if (mine != walk) return@launch
                        if (continuing) {
                            indexOutdated.value = false
                            finished = true
                            progress.value = null
                        } else {
                            walkSet = emptyList(); walkFiles = emptySet(); done = 0; finished = true; progress.value = null
                        }
                        finishCheckpoint(mine)
                    }
                    return@launch
                }
                val total = synchronized(lifecycleLock) {
                    if (mine != walk) return@launch
                    if (!continuing) {
                        walkSet = todo; walkFiles = currentKeys; done = 0; finished = false
                    }
                    val size = walkSet.size
                    if (continuing) done = size - todo.size
                    // The generation, original file-key set and its durable record change under the same lock.
                    saveCheckpoint(mine, ScanState.RUNNING)
                    progress.value = done to size
                    size
                }
                val walkJob = coroutineContext.job
                // Files are handed out in order, up to [workers] at once. Each is counted when its own fingerprint is
                // stored, so the count only moves forward, and a stop leaves every unfinished file for the next press
                // to find again through [remaining].
                val finishedOne = Channel<Unit>(Channel.UNLIMITED)
                coroutineScope {
                    var inFlight = 0
                    for (ref in todo) {
                        if (mine != walk || !isActive) throw CancellationException()
                        // A free worker, and room in memory for one more file; one file always runs, however tight it is.
                        while (inFlight >= workers || (inFlight > 0 && !roomForAnother(inFlight))) {
                            finishedOne.receive()
                            inFlight--
                        }
                        if (mine != walk || !isActive) throw CancellationException()
                        inFlight++
                        launch {
                            try {
                                walkOne(ref, mine, total, token)
                            } catch (e: CancellationException) {
                                // A stop seen by the fingerprinter ends the whole walk; on its own it would only end
                                // this worker and the others would carry on.
                                walkJob.cancel(e)
                                throw e
                            } finally {
                                finishedOne.trySend(Unit)
                            }
                        }
                    }
                }
                if (mine == walk) {
                    recompute()
                    val originalKeys = synchronized(lifecycleLock) {
                        if (mine != walk) return@launch
                        walkFiles
                    }
                    // A file added or removed while the walk ran isn't in it: the index it just built no longer covers
                    // the files, so the hint stays on instead of saying everything is indexed.
                    val outdated = files().map { it.key }.toSet() != originalKeys
                    synchronized(lifecycleLock) { if (mine != walk) return@launch }
                    store.setMeta(DedupStore.META_ALGORITHM, AudioFingerprint.VERSION.toString())
                    store.setMeta(DedupStore.META_INDEX_OUTDATED, outdated.toString())
                    synchronized(lifecycleLock) {
                        if (mine != walk) return@launch
                        indexOutdated.value = outdated
                        finished = true
                        progress.value = null
                        finishCheckpoint(mine)
                    }
                }
            } finally {
                synchronized(lifecycleLock) {
                    if (mine == walk) {
                        running.value = false
                        job = null
                        // A stop keeps [progress] and [walkSet] for the next press to resume.
                    }
                }
            }
        }.also { job = it }
    }

    /** Fingerprints one file of the walk, stores the result, and counts it. */
    private suspend fun walkOne(ref: FileRef, mine: Int, total: Int, token: AtomicBoolean) {
        val cancelled: () -> Boolean = { token.get() || mine != walk }
        if (cancelled()) throw CancellationException()
        if (ref.key in changed) onFileChanged(ref)
        if (cancelled()) throw CancellationException()
        currentCoroutineContext().ensureActive()
        val fp = try {
            val withCancel = fingerprintCancellable
            if (withCancel != null) withCancel(ref, cancelled) else fingerprintOf(ref)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (cancelled()) throw CancellationException()
            currentCoroutineContext().ensureActive()
            // Keep the file visible and unindexed; the next scan tries it again.
            store.putFingerprint(
                ref.key,
                AudioFingerprint(AudioFingerprint.VERSION, ref.durationMs, 16_000, LongArray(0)),
                ref.sizeBytes, ref.modifiedMs, System.currentTimeMillis(), error = e.message ?: "could not decode",
            )
            carriedOne(mine, token, total)
            return
        }
        // A newer start or Stop may have taken over while this file was decoding: never store its stale result.
        if (cancelled()) throw CancellationException()
        currentCoroutineContext().ensureActive()
        store.putFingerprint(ref.key, fp, ref.sizeBytes, ref.modifiedMs, System.currentTimeMillis())
        carriedOne(mine, token, total)
    }

    /** Counts one finished file, only for the walk that is still current. */
    private fun carriedOne(mine: Int, token: AtomicBoolean, total: Int) {
        // The count and what is shown move together, and an old worker cannot count into its replacement's walk.
        synchronized(lifecycleLock) {
            if (mine != walk || token.get()) return
            done++
            progress.value = done to total
        }
    }

    /** Whether the heap has room for one more file beside the [running] ones. Asked only before a file starts. */
    private fun roomForAnother(running: Int): Boolean =
        headroom() > HEAP_RESERVE_BYTES + HEAP_PER_WORKER_BYTES * (running + 1)

    /** Takes up only a running walk with [expectedOwner] and, when given, [expectedRunId]. */
    fun restoreInterrupted(expectedOwner: String? = null, expectedRunId: String? = null): Boolean = synchronized(lifecycleLock) {
        if (running.value) return@synchronized false
        val store = checkpoints ?: return@synchronized false
        val kind = checkpointKind ?: return@synchronized false
        val saved = store.load(kind) ?: return@synchronized false
        if (saved.state != ScanState.RUNNING || saved.owner != expectedOwner ||
            (expectedRunId != null && saved.runId != expectedRunId)) return@synchronized false
        // An empty file-key set is the valid marker written before a fresh scan's asynchronous due-check. Restore it
        // by running that due-check again; only an undecodable payload is malformed.
        val snapshot = runCatching {
            scanJson.decodeFromString(DedupScanSnapshot.serializer(), saved.data)
        }.getOrNull() ?: run {
            store.clearIfRun(kind, saved.runId, ScanState.RUNNING)
            return@synchronized false
        }
        finished = false
        owner = saved.owner
        runId = saved.runId ?: ScanCheckpointStore.newRunId()
        startLocked(restoredKeys = snapshot.fileKeys)
        true
    }

    /** Skips a walk part-way. Its count and total stay on screen, and a later press resumes the same set. */
    fun stop(expectedRunId: String? = null, requireMatch: Boolean = false) = synchronized(lifecycleLock) {
        if ((requireMatch || expectedRunId != null) && expectedRunId != runId) return@synchronized
        if (!running.value) return@synchronized
        // Write the stop before cancellation, and invalidate this generation before its finalizer can run.
        saveCheckpoint(walk, ScanState.STOPPED)
        walk++
        walkToken.set(true)
        job?.cancel()
        job = null
        running.value = false
    }

    /** Compares cached fingerprints and hands the automatic statements to the caller for persistence. */
    private suspend fun recompute() = withContext(Dispatchers.IO) {
        // Read the small rows first, then each blob one at a time: loading every fingerprint at once was the OOM.
        val all = store.fingerprintMetas()
        val refs = files().associateBy { it.key }
        // A file that was deleted (or removed from the scope) leaves no fingerprint behind, whatever its state or
        // algorithm version: a failed row of a deleted file must not keep counting in failedCount either.
        all.filter { it.key !in refs }.forEach { store.forget(it.key) }
        val metas = all.filter { it.key in refs && it.state == "ok" && it.version == AudioFingerprint.VERSION }
        // Each fingerprint is kept as its index ([Matcher.Index]), made as it is read: the same size as its landmarks,
        // and the fingerprint itself is let go. A song with two files is compared once, by the first that has landmarks.
        val distinct = ArrayList<Pair<String, Matcher.Index>>()
        val seen = HashSet<String>()
        for (meta in metas) {
            val songId = refs[meta.key]?.songId ?: continue
            if (songId in seen) continue
            // One row whose blob won't decode (a write cut short, a damaged database) is skipped, as it always was:
            // a single bad row must not take the whole walk — and the app — down with it.
            val fp = try {
                store.fingerprint(meta.key)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: continue
            if (fp.size > 0) {
                distinct += songId to Matcher.index(fp)
                seen += songId
            }
        }
        onAutomatic(relate(distinct))
    }

    companion object {
        /**
         * How many files a walk fingerprints at once: every core but one, at least two and at most six. Decoding and
         * fingerprinting a file is CPU work for one thread; the listener started the scan and is waiting on it.
         */
        fun fingerprintWorkers(): Int = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(2, 6)

        /** The heap a walk leaves free for the rest of the app before it starts one more file. */
        const val HEAP_RESERVE_BYTES = 64L * 1024 * 1024

        /** About what one file's decode and fingerprint hold at once (its stretches of PCM, resampled, and peaks). */
        const val HEAP_PER_WORKER_BYTES = 12L * 1024 * 1024

        /** How much more the heap can still grow to: its limit less what is in use now. */
        fun heapHeadroom(): Long = Runtime.getRuntime().let { it.maxMemory() - (it.totalMemory() - it.freeMemory()) }

        /**
         * Every pair of [indexed] fingerprints, compared once (i before j, in [indexed]'s order), and the pairs that are at
         * least borderline as automatic statements, in that order. The rows are shared out among every core but one;
         * each thread keeps one [Matcher.Scratch], and the rows' statements are put back together in order afterwards,
         * so the result is the same as comparing the pairs one after another.
         */
        internal suspend fun relate(
            indexed: List<Pair<String, Matcher.Index>>,
            threads: Int = (Runtime.getRuntime().availableProcessors() - 2).coerceAtLeast(1),
        ): List<Relation> {
            val n = indexed.size
            if (n < 2) return emptyList()
            val rows = arrayOfNulls<List<Relation>>(n)
            val next = AtomicInteger(0)
            // Threads of its own (IO's pool grows for them), not Default's: Default is the app's own for its flows and
            // lists, and a long comparison on all but one of its threads left the rest of Prism waiting behind it.
            val pool = Dispatchers.IO.limitedParallelism(threads.coerceAtLeast(1))
            coroutineScope {
                repeat(threads.coerceIn(1, n)) {
                    launch(pool) {
                        atNormalPriority {
                            val scratch = Matcher.Scratch()
                            // Rows are taken one at a time: an early row has far more pairs than a late one, so fixed
                            // slices would leave one thread with most of the work.
                            while (true) {
                                val i = next.getAndIncrement()
                                if (i >= n - 1) break
                                ensureActive()
                                val (aId, a) = indexed[i]
                                val found = ArrayList<Relation>(0)
                                for (j in i + 1 until n) {
                                    val (bId, b) = indexed[j]
                                    val votes = Matcher.relatedVotes(a, b, scratch)
                                    if (votes > 0) {
                                        found += Relation(aId, bId, RelationSource.AUTO, votes.toDouble(), at = System.currentTimeMillis())
                                    }
                                }
                                rows[i] = found
                            }
                        }
                    }
                }
            }
            val fresh = ArrayList<Relation>()
            for (row in rows) if (row != null) fresh += row
            return fresh
        }

        /**
         * Runs [block] on this thread at normal priority, then puts the thread's priority back. A shared pool thread
         * may have been left lowered by background work elsewhere, and this is work the listener is waiting on.
         * [block] must not suspend, or it could finish on another thread.
         */
        internal inline fun <T> atNormalPriority(block: () -> T): T {
            val thread = Thread.currentThread()
            val before = thread.priority
            if (before != Thread.NORM_PRIORITY) runCatching { thread.priority = Thread.NORM_PRIORITY }
            try {
                return block()
            } finally {
                if (before != Thread.NORM_PRIORITY) runCatching { thread.priority = before }
            }
        }
    }
}
