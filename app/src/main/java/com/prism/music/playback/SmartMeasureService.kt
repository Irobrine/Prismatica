package com.prism.music.playback

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.prism.music.R
import com.prism.music.container
import com.prism.music.data.Notifications
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Keeps a smart playlist's one-off "Measure now" walk going, and takes it up again only if it was running. */
class SmartMeasureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    @Volatile private var stopRequested = false
    @Volatile private var stopRunId: String? = null
    private var wake: PowerManager.WakeLock? = null
    /** When [wake] was last taken (elapsed realtime): see [keepAwake]. */
    private var wakeAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val c = applicationContext.container
        createChannel()
        wake = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "prism:smart-measure")
            ?.apply { setReferenceCounted(false) }
        keepAwake()
        startForeground(ID, notification(c.smartMeasure.progress.value))
        scope.launch {
            if (!com.prism.music.data.scan.ScanRestoreCoordinator.restoreKind(
                    applicationContext, ScanCheckpointStore.SMART_MEASURE, startService = false,
                )
            ) {
                stopSelf()
                return@launch
            }
            if (stopRequested) {
                com.prism.music.data.scan.ScanRestoreCoordinator.stopKind(
                    applicationContext, ScanCheckpointStore.SMART_MEASURE, stopRunId,
                )
                stopSelf()
                return@launch
            }
            watcher = scope.launch {
                combine(c.smartMeasure.running, c.smartMeasure.progress) { running, progress -> running to progress }
                    .collect { (running, progress) ->
                        if (!running) {
                            stopSelf()
                            return@collect
                        }
                        keepAwake()
                        NotificationManagerCompat.from(this@SmartMeasureService).notify(ID, notification(progress))
                    }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRunId = com.prism.music.data.scan.ScanRestoreCoordinator.requestStop(
                applicationContext, ScanCheckpointStore.SMART_MEASURE,
            )
            stopRequested = true
            scope.launch {
                com.prism.music.data.scan.ScanRestoreCoordinator.stopKind(
                    applicationContext, ScanCheckpointStore.SMART_MEASURE, stopRunId,
                )
            }
        }
        return START_STICKY
    }

    /**
     * The wake lock is taken for [WAKE_MS] at a time and taken again as the walk reports progress, so a long walk keeps
     * it while one that has stopped moving (or a service left behind) can't keep the phone awake for good.
     */
    private fun keepAwake() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (wakeAt != 0L && now - wakeAt < WAKE_RENEW_MS) return
        wakeAt = now
        wake?.let { runCatching { it.acquire(WAKE_MS) } }
    }

    override fun onDestroy() {
        watcher?.cancel()
        scope.cancel()
        wake?.let { runCatching { if (it.isHeld) it.release() } }
        wake = null
        super.onDestroy()
    }

    private fun notification(progress: Pair<Int, Int>?): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(tr(R.string.measure_now))
        .setContentText(progress?.let { tr(R.string.measuring_n_of_n, it.first, it.second) })
        .setProgress(progress?.second ?: 0, progress?.first ?: 0, progress == null)
        .setOngoing(true)
        .setSilent(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(Notifications.openIntent(this, Notifications.OPEN_DOWNLOADS, 0))
        .addAction(
            0, tr(R.string.stop),
            PendingIntent.getService(
                this, 1, Intent(this, SmartMeasureService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    private fun createChannel() {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManager.IMPORTANCE_LOW)
                .setName(tr(R.string.measure_now)).build(),
        )
    }

    companion object {
        const val ACTION_STOP = "com.prism.music.smart_measure.STOP"
        private const val CHANNEL = "smart_measure"
        private const val ID = 1007

        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, SmartMeasureService::class.java))
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not start smart-measure service", e)
            false
        }

        private const val TAG = "PrismSmartMeasure"
    }
}

/** How long the scan's wake lock lasts without progress, and how often progress renews it. */
private const val WAKE_MS = 10 * 60_000L
private const val WAKE_RENEW_MS = 60_000L
