package com.prism.music.data.scan

import android.content.Context
import android.util.Log
import com.prism.music.container
import com.prism.music.download.LyricsService
import com.prism.music.playback.AnalysisService
import com.prism.music.playback.DedupScanService
import com.prism.music.playback.FullScanService
import com.prism.music.playback.MeasureService
import com.prism.music.playback.SmartMeasureService
import com.prism.music.playback.VideoMatchService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Takes up scan checkpoints that were genuinely RUNNING when the process ended. Stopped and paused records are ignored. */
object ScanRestoreCoordinator {
    private val mutex = Mutex()
    private const val TAG = "PrismScanRestore"

    /** Restores every independent running scan. A FullScan owns its child steps, so those are not started a second time. */
    suspend fun restoreAll(context: Context): Boolean {
        val store = context.container.scanCheckpoints
        val running = store.runningKinds()
        if (running.isEmpty()) return true
        var ok = true
        if (ScanCheckpointStore.FULL_SCAN in running) {
            ok = restoreKind(context, ScanCheckpointStore.FULL_SCAN, startService = true) && ok
        }
        for (kind in running - ScanCheckpointStore.FULL_SCAN) {
            if (store.load(kind)?.owner == ScanCheckpointStore.OWNER_FULL_SCAN) continue
            ok = restoreKind(context, kind, startService = true) && ok
        }
        // Nothing independent left to restore is success, not a reason for WorkManager to retry. A refused service
        // start leaves its RUNNING record behind, so that still returns false. An orphaned FullScan child is never
        // started without its parent and must not make the worker retry forever either.
        val left = store.runningKinds()
        return ok || left.none { it == ScanCheckpointStore.FULL_SCAN || store.load(it)?.owner != ScanCheckpointStore.OWNER_FULL_SCAN }
    }

    /**
     * Restores one kind. A foreground service calls this with [startService] false when Android recreates it; startup and
     * the boot/update worker call it with true so the notification and wake lock come back too.
     */
    suspend fun restoreKind(context: Context, kind: String, startService: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val c = context.container
            val checkpoint = c.scanCheckpoints.load(kind) ?: return@withLock false
            if (checkpoint.state != ScanState.RUNNING) return@withLock false
            // A child belongs to Scan a set of songs. Its parent is the only thing allowed to take it up.
            if (kind != ScanCheckpointStore.FULL_SCAN && checkpoint.owner == ScanCheckpointStore.OWNER_FULL_SCAN) return@withLock false

            val active = when (kind) {
                ScanCheckpointStore.MEASURE -> c.measureSongs.restoreInterrupted() || c.measureSongs.running.value
                ScanCheckpointStore.ANALYSE -> c.analyseSongs.restoreInterrupted() || c.analyseSongs.running.value
                ScanCheckpointStore.SMART_MEASURE -> c.smartMeasure.restoreInterrupted() || c.smartMeasure.running.value
                ScanCheckpointStore.VIDEOS -> c.videoWalk.restoreInterrupted() || c.videoWalk.running.value
                ScanCheckpointStore.LYRICS -> c.downloads.restoreInterruptedLyrics() || c.downloads.lyricsRunning.value
                ScanCheckpointStore.DEDUP -> c.dedup.scanner.restoreInterrupted() || c.dedup.scanner.running.value
                ScanCheckpointStore.FULL_SCAN -> c.fullScan.restoreInterrupted() || c.fullScan.running.value
                else -> false
            }
            if (!active) {
                Log.i(TAG, "$kind had no work left")
                return@withLock false
            }
            Log.i(TAG, "restored $kind")
            if (!startService) return@withLock true
            startService(context, kind)
        }
    }

    /**
     * Persists a notification Stop before returning from the main-thread callback. If the process dies while the
     * coroutine cancellation is still queued, the durable record already says stopped/paused and cannot restart itself.
     */
    fun requestStop(context: Context, kind: String): String? {
        val store = context.container.scanCheckpoints
        val checkpoint = store.load(kind) ?: return null
        store.stopIfRun(
            kind, checkpoint.runId,
            if (kind == ScanCheckpointStore.LYRICS) ScanState.PAUSED else ScanState.STOPPED,
        )
        // Cancel in memory before returning too: a worker already in flight must not start another item while the
        // asynchronous stopKind call is waiting for the coordinator lock.
        stopRunner(context, kind, checkpoint.runId)
        return checkpoint.runId
    }

    /** A notification Stop tied to the run whose button was pressed, even while restoration waits for the lock. */
    suspend fun stopKind(
        context: Context,
        kind: String,
        expectedRunId: String?,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val c = context.container
            val checkpoint = c.scanCheckpoints.load(kind) ?: return@withLock
            if (checkpoint.runId != expectedRunId) return@withLock
            if (checkpoint.state == ScanState.RUNNING) {
                c.scanCheckpoints.stopIfRun(
                    kind, expectedRunId,
                    if (kind == ScanCheckpointStore.LYRICS) ScanState.PAUSED else ScanState.STOPPED,
                )
            }
            stopRunner(context, kind, expectedRunId)
        }
    }

    private fun stopRunner(context: Context, kind: String, expectedRunId: String?) {
        val c = context.container
        when (kind) {
            ScanCheckpointStore.MEASURE -> c.measureSongs.stop(expectedRunId, requireMatch = true)
            ScanCheckpointStore.ANALYSE -> c.analyseSongs.stop(expectedRunId, requireMatch = true)
            ScanCheckpointStore.SMART_MEASURE -> c.smartMeasure.stop(expectedRunId, requireMatch = true)
            ScanCheckpointStore.VIDEOS -> c.videoWalk.stop(expectedRunId, requireMatch = true)
            ScanCheckpointStore.LYRICS -> c.downloads.stopLyrics(expectedRunId, requireMatch = true)
            ScanCheckpointStore.DEDUP -> c.dedup.scanner.stop(expectedRunId, requireMatch = true)
            ScanCheckpointStore.FULL_SCAN -> c.fullScan.stop(expectedRunId, requireMatch = true)
            else -> Unit
        }
    }

    private fun startService(context: Context, kind: String): Boolean = when (kind) {
        ScanCheckpointStore.MEASURE -> MeasureService.start(context)
        ScanCheckpointStore.ANALYSE -> AnalysisService.start(context)
        ScanCheckpointStore.SMART_MEASURE -> SmartMeasureService.start(context)
        ScanCheckpointStore.VIDEOS -> VideoMatchService.start(context)
        ScanCheckpointStore.LYRICS -> LyricsService.start(context)
        ScanCheckpointStore.DEDUP -> DedupScanService.start(context)
        ScanCheckpointStore.FULL_SCAN -> FullScanService.start(context)
        else -> false
    }
}
