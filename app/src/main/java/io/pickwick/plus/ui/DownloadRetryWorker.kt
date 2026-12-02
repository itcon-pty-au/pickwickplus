package io.pickwick.plus.ui

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.pickwick.plus.data.DownloadStore

/**
 * Whether a recorded download failure is worth retrying without the user
 * asking. Default-yes with a permanent-failure exclude list: the transient
 * shapes (timeouts, resets, expired URLs) are endless, while the permanent
 * ones are few and known — a geo-blocked or removed video will not come back,
 * and a ReCaptcha means the retry itself makes things worse.
 */
internal fun isTransientDownloadError(error: String?): Boolean {
    val lower = error?.lowercase() ?: return true
    return listOf("recaptcha", "not available", "unavailable", "private", "age")
        .none { it in lower }
}

/**
 * Re-queues downloads the network took down, once connectivity is back
 * (TODO D.1's "not done" item). Scheduled by [DownloadService] on a transient
 * failure; also run directly on app open ([DownloadService.resumeInterrupted])
 * — WorkManager survives process death, but a dataSync foreground service
 * generally may not start from the deep background, so app-open is the
 * reliable recovery moment after a kill.
 */
class DownloadRetryWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        DownloadService.resumeInterrupted(applicationContext)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "download-auto-retry"

        /**
         * One pending retry at a time, replacing rather than stacking: a burst
         * of failures collapses into a single sweep. The delay lets a flapping
         * link settle instead of retrying into the same outage.
         */
        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<DownloadRetryWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setInitialDelay(30, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
