package com.prism.music.download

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
import com.prism.music.R
import com.prism.music.container
import com.prism.music.data.Notifications
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanRestoreCoordinator
import com.prism.music.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Downloads' "Get missing lyrics" with Prism out of sight, the way [com.prism.music.playback.MeasureService] keeps
 * "Measure songs now" going: a silent notification with how many songs it has got through, and a Stop. When the pass
 * ends, finished or stopped, the service goes with it.
 */
class LyricsService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    @Volatile private var stopRequested = false
    @Volatile private var stopRunId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val downloads = applicationContext.container.downloads
        createChannel()
        // Within the seconds Android allows: said from the first moment, its count once the pass has one.
        startForeground(ID, notification(downloads.lyricsPass.value))
        scope.launch {
            if (!ScanRestoreCoordinator.restoreKind(applicationContext, ScanCheckpointStore.LYRICS, startService = false)) {
                stopSelf()
                return@launch
            }
            if (stopRequested) {
                ScanRestoreCoordinator.stopKind(applicationContext, ScanCheckpointStore.LYRICS, stopRunId)
                stopSelf()
                return@launch
            }
            watcher = scope.launch {
                combine(downloads.lyricsRunning, downloads.lyricsPass) { running, pass -> running to pass }
                    .collect { (running, pass) ->
                        if (!running) {
                            stopSelf()
                            return@collect
                        }
                        NotificationManagerCompat.from(this@LyricsService).notify(ID, notification(pass))
                    }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The notification's Stop: the pass stops, and the watcher above puts the service away with it.
        if (intent?.action == ACTION_STOP) {
            stopRunId = ScanRestoreCoordinator.requestStop(applicationContext, ScanCheckpointStore.LYRICS)
            stopRequested = true
            scope.launch { ScanRestoreCoordinator.stopKind(applicationContext, ScanCheckpointStore.LYRICS, stopRunId) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        watcher?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(pass: Pair<Int, Int>?): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(tr(R.string.get_missing_lyrics))
        .setContentText(pass?.let { tr(R.string.imp_matching_n_of_n, it.first, it.second) } ?: tr(R.string.getting_ready))
        .setProgress(pass?.second ?: 0, pass?.first ?: 0, pass == null)
        .setOngoing(true)
        .setSilent(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        // A tap lands where the pass was started: the Downloads menu.
        .setContentIntent(Notifications.openIntent(this, Notifications.OPEN_DOWNLOADS, 2))
        .addAction(
            0, tr(R.string.stop),
            PendingIntent.getService(
                this, 1, Intent(this, LyricsService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    /** The channel the pass's notification lives in: silent, so fetching lyrics says nothing aloud. */
    private fun createChannel() {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(tr(R.string.get_missing_lyrics)).build(),
        )
    }

    companion object {
        const val ACTION_STOP = "com.prism.music.lyrics.STOP"
        private const val CHANNEL = "download_lyrics"
        private const val ID = 1004

        /** Starts the service that shows the pass ([Downloads.backfillLyrics], started already). Harmless twice. */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, LyricsService::class.java))
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not start lyrics service", e)
            false
        }

        private const val TAG = "PrismLyrics"
    }
}
