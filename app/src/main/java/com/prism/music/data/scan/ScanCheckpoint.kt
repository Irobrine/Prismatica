package com.prism.music.data.scan

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import android.util.Log

private const val TAG = "PrismCheckpoint"

/** Whether a scan was moving when Prism stopped. Only [RUNNING] is taken up again by itself. */
enum class ScanState { RUNNING, STOPPED, PAUSED, DONE }

/**
 * One scan's durable restart record. [data] is the scan's own typed snapshot encoded as JSON; keeping it as text lets
 * this small store read the state and owner without knowing every scan's payload.
 */
@Serializable
data class ScanCheckpoint(
    val version: Int = VERSION,
    val kind: String,
    val state: ScanState,
    val owner: String? = null,
    /** Stable for one start/resume/restore, changed by a replacement. A queued Stop is conditional on it. */
    val runId: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val data: String,
) {
    companion object { const val VERSION = 1 }
}

/**
 * Process-death checkpoints for the listener's scans. One atomic file per scan, in the app's private files: a scan writes
 * [ScanState.RUNNING] before its coroutine starts, and writes [ScanState.STOPPED] or [ScanState.PAUSED] before it cancels.
 * A process killed between those calls leaves RUNNING behind, which is exactly the scan to take up again.
 *
 * The files are deliberately small and infrequent. The analysis, loudness, lyrics and fingerprint stores already hold
 * completed work; a checkpoint holds the set and just enough progress to continue without starting over.
 */
class ScanCheckpointStore(private val dir: File) {
    private val lock = Any()
    // Encode defaults too: updatedAt has a clock-based default, and omitting it would invent a new time on every read.
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    init { runCatching { dir.mkdirs() } }

    fun save(kind: String, state: ScanState, data: String, owner: String? = null, runId: String? = null) {
        require(kind.isNotBlank() && kind.none { it == '/' || it == '\\' })
        val file = File(dir, "$kind.json")
        val tmp = File(dir, "$kind.tmp")
        val checkpoint = ScanCheckpoint(kind = kind, state = state, owner = owner, runId = runId, data = data)
        synchronized(lock) {
            // A worker that was already in flight when Stop/finish persisted may reach its next checkpoint write a
            // moment later. The same run must never turn its own terminal record back into RUNNING; a replacement has
            // a new runId and is therefore still free to claim the kind.
            if (state == ScanState.RUNNING) {
                val previous = load(kind)
                if (previous != null && previous.state != ScanState.RUNNING && previous.runId == runId) {
                    return@synchronized
                }
            }
            runCatching { dir.mkdirs() }
            try {
                tmp.writeText(json.encodeToString(ScanCheckpoint.serializer(), checkpoint), Charsets.UTF_8)
                try {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (e: IOException) {
                // A checkpoint only saves work after a process death: one that can't be written (a full disk) costs
                // the scan its restart point, never the scan itself, so it must not throw into the scan's coroutine.
                runCatching { tmp.delete() }
                Log.w(TAG, "couldn't write the $kind checkpoint", e)
            }
        }
    }

    fun load(kind: String): ScanCheckpoint? = synchronized(lock) {
        val file = File(dir, "$kind.json")
        if (!file.isFile) return null
        runCatching { json.decodeFromString(ScanCheckpoint.serializer(), file.readText(Charsets.UTF_8)) }
            .getOrNull()
            ?.takeIf { it.version == ScanCheckpoint.VERSION && it.kind == kind }
    }

    fun clear(kind: String) = synchronized(lock) {
        File(dir, "$kind.json").delete()
        File(dir, "$kind.tmp").delete()
    }

    /** Clears a malformed record only if it is still the run and state whose payload was being read. */
    fun clearIfRun(kind: String, expectedRunId: String?, expectedState: ScanState? = null): Boolean = synchronized(lock) {
        val saved = load(kind)
        if (saved == null || saved.runId != expectedRunId || (expectedState != null && saved.state != expectedState)) false
        else {
            clear(kind)
            true
        }
    }

    /** Keeps the last payload but marks it terminal. FullScan uses this to know a child finished before the parent advanced. */
    fun finish(kind: String): Unit = synchronized(lock) {
        val saved = load(kind) ?: return
        save(kind, ScanState.DONE, saved.data, saved.owner, saved.runId)
    }

    /**
     * Marks the current run terminal only if it is still the run the caller captured. A delayed notification Stop must
     * not overwrite a replacement that started while the caller was waiting for the restore lock.
     */
    fun stopIfRun(kind: String, expectedRunId: String?, state: ScanState): Boolean = synchronized(lock) {
        val saved = load(kind)
        if (saved == null || saved.state != ScanState.RUNNING) false
        else if (saved.runId != expectedRunId) false
        else {
            save(kind, state, saved.data, saved.owner, saved.runId)
            true
        }
    }

    /** The scan kinds with a RUNNING checkpoint. Corrupt, old or stopped records are not work to take up. */
    fun runningKinds(): Set<String> = synchronized(lock) {
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { f -> load(f.name.removeSuffix(".json")) }
            ?.filter { it.state == ScanState.RUNNING }
            ?.map { it.kind }
            ?.toSet()
            .orEmpty()
    }

    companion object {
        const val DIR = "scan_checkpoints"
        const val MEASURE = "measure_songs"
        const val ANALYSE = "analyse_songs"
        const val SMART_MEASURE = "smart_measure"
        const val VIDEOS = "video_walk"
        const val LYRICS = "lyrics"
        const val DEDUP = "dedup"
        const val FULL_SCAN = "full_scan"
        const val OWNER_FULL_SCAN = "full_scan"

        /** A fresh identity for one start or manual resume; process restore keeps the interrupted run's identity. */
        fun newRunId(): String = UUID.randomUUID().toString()
    }
}
