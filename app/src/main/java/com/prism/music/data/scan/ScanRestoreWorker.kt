package com.prism.music.data.scan

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Boot/update fallback for scans that were running when the process ended. Ordinary process death is handled by sticky services. */
class ScanRestoreWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = if (ScanRestoreCoordinator.restoreAll(applicationContext)) {
        Result.success()
    } else {
        // Android may refuse a foreground-service start while booting or just after an update. Keep the RUNNING
        // checkpoint and try again; the next app launch also calls the coordinator.
        Result.retry()
    }

    companion object {
        private const val NAME = "restore_running_scans"

        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<ScanRestoreWorker>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
