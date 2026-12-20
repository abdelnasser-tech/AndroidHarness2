package com.androidharness.app.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.androidharness.app.HarnessApp
import java.util.concurrent.TimeUnit

/**
 * Periodic background provider model catalog refresh. Silent: no
 * notifications, failures only update the per-provider sync status shown
 * on the Providers screen, with backoff so a broken or rate-limited
 * endpoint is not hammered.
 */
object ModelAutoRefreshScheduler {
    const val WORK_NAME = "model-auto-refresh"

    fun schedule(context: Context, enabled: Boolean, intervalHours: Int) {
        runCatching {
            val manager = WorkManager.getInstance(context)
            if (!enabled) {
                manager.cancelUniqueWork(WORK_NAME)
                return
            }
            manager.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<ModelAutoRefreshWorker>(
                    intervalHours.coerceIn(1, 24).toLong(), TimeUnit.HOURS,
                ).setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                ).build(),
            )
        }
    }
}

class ModelAutoRefreshWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? HarnessApp ?: return Result.failure()
        // Staleness and backoff gates live in the repository; a failed
        // provider keeps its last known catalog and retries after backoff,
        // so the worker itself never needs WorkManager retries.
        runCatching { app.container.providers.refreshAllStaleCatalogs() }
        return Result.success()
    }
}
