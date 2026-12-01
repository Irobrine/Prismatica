package com.prism.music.data

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.playback.BackupService
import com.prism.music.tr
import com.prism.music.ui.screens.settings.SettingsPageId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A backup or a restore, run on the app's scope with [BackupService] keeping Prism up, as the scans are: it goes on with
 * the screen left or Prism out of sight, says how far it is on its row and in a notification with a Stop, and a backup
 * that fails says "Backup errored" there until the next one. One at a time.
 *
 * A restore that's staged while Prism is out of sight doesn't pull Prism to the front: it waits, with a notification,
 * and Prism restarts into it the next time it comes up ([restartPending]).
 */
class BackupJob(private val c: AppContainer) {
    enum class Kind { BACKUP, RESTORE }

    /** How far the one under way is: bytes [done] of [total] (0: not known yet). */
    data class Progress(val kind: Kind, val done: Long, val total: Long)

    /** The last one that failed (not one that was stopped), and why: shown on its row until another starts. */
    data class Failure(val kind: Kind, val message: String)

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress
    private val _failed = MutableStateFlow<Failure?>(null)
    val failed: StateFlow<Failure?> = _failed
    private val _restartPending = MutableStateFlow(false)
    /** A restore is staged and waits for Prism to come into sight to restart into it. */
    val restartPending: StateFlow<Boolean> = _restartPending

    @Volatile private var job: Job? = null

    init {
        c.app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (_restartPending.value) c.backup.restartNow()
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    val running: Boolean get() = _progress.value != null

    /**
     * Backs up [parts] to [uri] ([password] seals it). A file that isn't written whole is deleted, so it's never
     * mistaken for a backup. [onDone] hears how it went (on the main thread), whether or not its screen is still there.
     */
    fun backUp(uri: Uri, parts: Set<BackupPart>, password: CharArray?, onDone: (Boolean) -> Unit = {}): Boolean =
        start(Kind.BACKUP, onDone) { report ->
            try {
                c.backup.export(uri, parts, password, report)
            } catch (t: Throwable) {
                withContext(NonCancellable) { deletePartial(uri) }
                throw t
            }
            null
        }

    /** Checks and stages the backup at [uri], then restarts Prism into it ([Backup.stage]). */
    fun restore(uri: Uri, password: CharArray?): Boolean =
        start(Kind.RESTORE) { report -> c.backup.stage(uri, password, report); null }

    /**
     * Runs [work] as a [kind], when nothing else is: false when one already is. [work] gets the progress to report and
     * answers what to say when it's done (null: the usual "Backed up").
     */
    fun start(kind: Kind, onDone: (Boolean) -> Unit = {}, work: suspend (report: (Long, Long) -> Unit) -> String?): Boolean {
        synchronized(this) {
            if (_progress.value != null) return false
            _failed.value = null
            _progress.value = Progress(kind, 0, 0)
        }
        job = c.scope.launch(Dispatchers.IO) {
            var shown = Progress(kind, 0, 0)
            val report: (Long, Long) -> Unit = { done, total ->
                // Often enough to move (every 0.5 %, or 8 MB with no size known), not on every 64 KB block.
                val step = if (total > 0) maxOf(total / 200, 1L) else 8L shl 20
                if (total != shown.total || done - shown.done >= step || done >= total && total > 0 && done != shown.done) {
                    shown = Progress(kind, done, total)
                    _progress.value = shown
                }
            }
            val result = try {
                Result.success(work(report))
            } catch (t: Throwable) {
                Result.failure(t)
            }
            withContext(NonCancellable + Dispatchers.Main) {
                _progress.value = null
                job = null
                finished(kind, result)
                onDone(result.isSuccess)
            }
        }
        BackupService.start(c.app)
        return true
    }

    /** Stops the one under way; a backup's file goes, a restore's staging goes, and nothing is restarted. */
    fun stop() {
        job?.cancel()
    }

    private fun finished(kind: Kind, result: Result<String?>) {
        val app = c.app
        val e = result.exceptionOrNull()
        when {
            e is CancellationException -> say(tr(if (kind == Kind.BACKUP) R.string.backup_stopped else R.string.restore_stopped))
            e != null -> {
                val why = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                _failed.value = Failure(kind, why)
                val title = tr(if (kind == Kind.BACKUP) R.string.backup_errored else R.string.restore_from_a_backup)
                val text = if (kind == Kind.BACKUP) why else tr(R.string.couldn_t_restore, why)
                say(if (kind == Kind.BACKUP) tr(R.string.backup_errored_detail, why) else text)
                ensureChannel()
                Notifications.post(app, CHANNEL, RESULT_ID, title, text, link())
            }
            kind == Kind.BACKUP -> {
                val text = result.getOrNull() ?: tr(R.string.backed_up)
                say(text)
                if (!inSight()) {
                    ensureChannel()
                    Notifications.post(app, CHANNEL, RESULT_ID, tr(R.string.backed_up), text, link())
                }
            }
            // Staged: in sight, Prism restarts into it now; out of sight, the next time it comes up.
            inSight() -> c.backup.restartNow()
            else -> {
                _restartPending.value = true
                ensureChannel()
                Notifications.post(app, CHANNEL, RESULT_ID, tr(R.string.restore_from_a_backup), tr(R.string.restore_ready), null)
            }
        }
    }

    private fun say(text: String) = Toast.makeText(c.app, text, Toast.LENGTH_LONG).show()

    private fun inSight(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun deletePartial(uri: Uri) {
        runCatching {
            when (uri.scheme) {
                "file" -> uri.path?.let { java.io.File(it).delete() }
                else -> if (!runCatching { android.provider.DocumentsContract.deleteDocument(c.app.contentResolver, uri) }.getOrDefault(false)) {
                    c.app.contentResolver.delete(uri, null, null)
                }
            }
        }
    }

    private fun ensureChannel() = ensureChannel(c.app)

    companion object {
        const val CHANNEL = "backup"
        /** The notice a backup or restore leaves when it's over (its progress is [BackupService]'s). */
        private const val RESULT_ID = 1010

        fun ensureChannel(context: android.content.Context) {
            NotificationManagerCompat.from(context).createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW).setName(tr(R.string.backup)).build(),
            )
        }

        /** Settings → Backup & about's Backup group, where the rows say how it's going. */
        fun link() = Notifications.settingsLink(SettingsPageId.BACKUP_ABOUT.key, tr(R.string.backup))

        /** A size as the backup dialog shows it ("1.2 GB", "340 MB"). */
        fun sizeText(bytes: Long): String = when {
            bytes >= 1_073_741_824L -> tr(R.string.t_1f_gb).format(bytes / 1_073_741_824.0)
            else -> tr(R.string.t_0f_mb).format(maxOf(bytes, 1_048_576L) / 1_048_576.0)
        }

        /** What one under way says on its row and in its notification: "Backing up 1.2 GB of 15.8 GB…". */
        fun progressText(p: Progress): String = when (p.kind) {
            Kind.BACKUP -> if (p.total > 0) tr(R.string.backing_up_n_of_n, sizeText(p.done), sizeText(p.total)) else tr(R.string.backing_up)
            Kind.RESTORE -> if (p.total > 0) tr(R.string.restoring_n_of_n, sizeText(p.done), sizeText(p.total)) else tr(R.string.restoring)
        }
    }
}
