package com.prism.music.playback

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.prism.music.R
import com.prism.music.container
import com.prism.music.data.BackupJob
import com.prism.music.data.Notifications
import com.prism.music.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps a backup or restore ([BackupJob]) going with Prism out of sight, as [MeasureService] keeps a scan: Prism stays
 * up while it runs, a silent notification says how far it is ("Backing up 1.2 GB of 15.8 GB…") with a Stop, and the
 * service goes when the backup or restore is over.
 */
class BackupService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Keeps the processor awake while it runs: a service alone doesn't, and a locked phone would sleep on it. */
    private var wake: android.os.PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val job = applicationContext.container.backupJob
        BackupJob.ensureChannel(this)
        wake = getSystemService(android.os.PowerManager::class.java)
            ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "prism:backup")
            ?.apply { setReferenceCounted(false); runCatching { acquire() } }
        // Within the seconds Android allows: said from the first moment.
        startForeground(ID, notification(job.progress.value))
        scope.launch {
            job.progress.collect { p ->
                // Over (done, failed or stopped): nothing left to keep Prism up for.
                if (p == null) {
                    stopSelf()
                    return@collect
                }
                NotificationManagerCompat.from(this@BackupService).notify(ID, notification(p))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) applicationContext.container.backupJob.stop()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wake?.let { runCatching { if (it.isHeld) it.release() } }
        wake = null
        super.onDestroy()
    }

    private fun notification(p: BackupJob.Progress?): Notification {
        val restore = p?.kind == BackupJob.Kind.RESTORE
        return NotificationCompat.Builder(this, BackupJob.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tr(if (restore) R.string.restore_from_a_backup else R.string.back_up))
            .setContentText(p?.let { BackupJob.progressText(it) })
            .setProgress(
                if (p != null && p.total > 0) 1000 else 0,
                if (p != null && p.total > 0) (p.done * 1000 / p.total).toInt().coerceIn(0, 1000) else 0,
                p == null || p.total <= 0,
            )
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            // A tap lands on the rows that started it: Backup & about's Backup group.
            .setContentIntent(Notifications.openIntent(this, BackupJob.link(), 9))
            .addAction(
                0, tr(R.string.stop),
                PendingIntent.getService(
                    this, 1, Intent(this, BackupService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.prism.music.backup.STOP"
        private const val ID = 1009

        /** Starts the service that keeps [BackupJob]'s backup or restore going; harmless with one running. */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, BackupService::class.java))
            true
        } catch (e: Exception) {
            Log.w("PrismBackup", "could not start backup service", e)
            false
        }
    }
}
