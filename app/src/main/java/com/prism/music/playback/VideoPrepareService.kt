package com.prism.music.playback

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.container
import com.prism.music.data.Notifications
import com.prism.music.tr
import com.prism.music.ui.screens.settings.SettingsPageId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keeps "Prepare music videos" going with Prism out of sight (the same shape as [MeasureService]): a foreground service
 * of the declared `dataSync` type and a partial wake lock, so a whole catalogue's videos are got ready without the
 * listener holding the app open. It says how many of how many it has looked at, with a Stop, and goes away with the walk.
 */
class VideoPrepareService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private var watcher: Job? = null
    private var wake: android.os.PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val c: AppContainer = applicationContext.container
        createChannel()
        wake = getSystemService(android.os.PowerManager::class.java)
            ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "prism:video-prepare")
            ?.apply { setReferenceCounted(false); runCatching { acquire() } }
        startForeground(ID, notification(c.videoPrepareWalk.progress.value))
        watcher = scope.launch {
            combine(c.videoPrepareWalk.running, c.videoPrepareWalk.progress) { running, progress -> running to progress }
                .collect { (running, progress) ->
                    // Finished, stopped from the row or from here: there's nothing left to keep Prism up for.
                    if (!running) {
                        stopSelf()
                        return@collect
                    }
                    NotificationManagerCompat.from(this@VideoPrepareService).notify(ID, notification(progress))
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) applicationContext.container.videoPrepareWalk.stop()
        return START_NOT_STICKY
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
        .setContentTitle(tr(R.string.prepare_library_videos))
        .setContentText(progress?.let { tr(R.string.preparing_videos_n_of_n, it.first, it.second) })
        .setProgress(progress?.second ?: 0, progress?.first ?: 0, progress == null)
        .setOngoing(true)
        .setSilent(true)
        .setOnlyAlertOnce(true)
        // A tap lands on the row that started it, Downloads & storage's Music videos group.
        .setContentIntent(Notifications.openIntent(this, videoPrepareLink(), 0))
        .addAction(
            0, tr(R.string.stop),
            PendingIntent.getService(
                this, 1, Intent(this, VideoPrepareService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    private fun videoPrepareLink() = Notifications.settingsLink(SettingsPageId.DOWNLOADS_DATA.key, tr(R.string.music_videos))

    /** The channel the walk's notification lives in: silent, so getting videos ready says nothing aloud. */
    private fun createChannel() {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(tr(R.string.prepare_library_videos)).build(),
        )
    }

    companion object {
        const val ACTION_STOP = "com.prism.music.video_prepare.STOP"
        private const val CHANNEL = "video_prepare"
        private const val ID = 1006

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, VideoPrepareService::class.java)) }
        }
    }
}
