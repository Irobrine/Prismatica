package com.prism.music.playback

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.container
import com.prism.music.data.Notifications
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanRestoreCoordinator
import com.prism.music.tr
import com.prism.music.ui.screens.settings.SettingsPageId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keeps "Update music videos" going with Prism out of sight (the same shape as [MeasureService]): a foreground service
 * of the declared `dataSync` type and a partial wake lock, so a whole library's videos are matched without the listener
 * holding the app open. It says how many of how many it has looked at, with a Stop, and goes away with the walk.
 */
class VideoMatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private var watcher: Job? = null
    @Volatile private var stopRequested = false
    @Volatile private var stopRunId: String? = null
    private var wake: android.os.PowerManager.WakeLock? = null
    /** When [wake] was last taken (elapsed realtime): see [keepAwake]. */
    private var wakeAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val c: AppContainer = applicationContext.container
        createChannel()
        wake = getSystemService(android.os.PowerManager::class.java)
            ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "prism:video-match")
            ?.apply { setReferenceCounted(false) }
        keepAwake()
        startForeground(ID, notification(c.videoWalk.progress.value))
        scope.launch {
            if (!ScanRestoreCoordinator.restoreKind(applicationContext, ScanCheckpointStore.VIDEOS, startService = false)) {
                stopSelf()
                return@launch
            }
            if (stopRequested) {
                ScanRestoreCoordinator.stopKind(applicationContext, ScanCheckpointStore.VIDEOS, stopRunId)
                stopSelf()
                return@launch
            }
            watcher = scope.launch {
                combine(c.videoWalk.running, c.videoWalk.progress) { running, progress -> running to progress }
                    .collect { (running, progress) ->
                        // Finished, stopped from the row or from here: there's nothing left to keep Prism up for.
                        if (!running) {
                            stopSelf()
                            return@collect
                        }
                        keepAwake()
                        NotificationManagerCompat.from(this@VideoMatchService).notify(ID, notification(progress))
                    }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRunId = ScanRestoreCoordinator.requestStop(applicationContext, ScanCheckpointStore.VIDEOS)
            stopRequested = true
            scope.launch { ScanRestoreCoordinator.stopKind(applicationContext, ScanCheckpointStore.VIDEOS, stopRunId) }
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
        .setContentTitle(tr(R.string.update_music_videos))
        .setContentText(progress?.let { tr(R.string.matching_videos_n_of_n, it.first, it.second) })
        .setProgress(progress?.second ?: 0, progress?.first ?: 0, progress == null)
        .setOngoing(true)
        .setSilent(true)
        .setOnlyAlertOnce(true)
        // A tap lands on the row that started it, Downloads & storage's Music videos group.
        .setContentIntent(Notifications.openIntent(this, videoMatchLink(), 0))
        .addAction(
            0, tr(R.string.stop),
            PendingIntent.getService(
                this, 1, Intent(this, VideoMatchService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    private fun videoMatchLink() = Notifications.settingsLink(SettingsPageId.SCANS.key, tr(R.string.music_videos_label))

    /** The channel the walk's notification lives in: silent, so matching says nothing aloud. */
    private fun createChannel() {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(tr(R.string.update_music_videos)).build(),
        )
    }

    companion object {
        const val ACTION_STOP = "com.prism.music.video_match.STOP"
        private const val CHANNEL = "video_match"
        private const val ID = 1005

        /**
         * Starts the service that keeps the walk going — the walk itself is
         * [com.prism.music.data.VideoWalk]'s, started already. Harmless with one running: the service watches the same
         * walk.
         */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, VideoMatchService::class.java))
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not start video-match service", e)
            false
        }

        private const val TAG = "PrismVideoMatch"
    }
}

/** How long the scan's wake lock lasts without progress, and how often progress renews it. */
private const val WAKE_MS = 10 * 60_000L
private const val WAKE_RENEW_MS = 60_000L
