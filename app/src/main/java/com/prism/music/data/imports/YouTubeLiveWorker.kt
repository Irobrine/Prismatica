package com.prism.music.data.imports

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.prism.music.container
import java.util.concurrent.TimeUnit

/**
 * YouTube Music (live)'s job (1.8.1): every few hours, on any network, one read of the History page ([YouTubeLive]).
 * Data saver on mobile data pauses it for Wi-Fi. Only while signed in and turned on: otherwise it cancels itself, and
 * nothing is asked.
 */
class YouTubeLiveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val c = applicationContext.container
        if (c.network.isOfflineMode()) return Result.success()
        val prefs = applicationContext.getSharedPreferences(YouTubeLive.PREFS, Context.MODE_PRIVATE)
        if (!c.settings.current.isLoggedIn || !YouTubeLive.isOn(prefs)) { cancel(applicationContext); return Result.success() }
        // Data saver on mobile data pauses this background read; it runs once Wi-Fi is back.
        if (c.dataSaving()) {
            resumeWhenUnmetered(applicationContext)
            return Result.success()
        }
        c.imports.runYouTubeLive()
        return Result.success()
    }

    /** The app's [YouTubeLive.Jobs]. */
    class Jobs(private val context: Context) : YouTubeLive.Jobs {
        override fun schedule() = schedule(context)
        override fun cancel() = cancel(context)
    }

    companion object {
        private const val NAME = "youtube_live"
        private const val RESUME = "youtube_live_resume"
        const val HOURS = 3L

        /** Runs the paused read once an unmetered network is back. */
        private fun resumeWhenUnmetered(context: Context) {
            val net = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                RESUME, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<YouTubeLiveWorker>().setConstraints(net).build(),
            )
        }

        /**
         * Every few hours on any network (Data saver on mobile data waits for Wi-Fi), not while the battery is low. UPDATE,
         * not KEEP: a job scheduled by an earlier version takes the battery rule too, keeping its place in the schedule.
         */
        fun schedule(context: Context) {
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                NAME, ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<YouTubeLiveWorker>(HOURS, TimeUnit.HOURS).setConstraints(constraints).build(),
            )
        }

        fun cancel(context: Context) { WorkManager.getInstance(context).cancelUniqueWork(NAME) }

        fun workName() = NAME
    }
}
