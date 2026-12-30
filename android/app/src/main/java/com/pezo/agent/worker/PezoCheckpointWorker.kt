package com.pezo.agent.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pezo.agent.PezoApp
import com.pezo.agent.service.PezoForegroundService
import com.pezo.agent.sync.BrainSyncManager
import java.util.concurrent.TimeUnit

/**
 * Periodic 15-minute WorkManager job ensuring background survival and syncing
 * `pezo_brain.db` + `state.json` checkpoints locally with zero cloud minutes burned.
 */
class PezoCheckpointWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val UNIQUE_WORK_NAME = "pezo_checkpoint_sync_15m"

        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<PezoCheckpointWorker>(15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as? PezoApp ?: return Result.success()

        // Ensure foreground service stays alive if the OS reclaimed it.
        runCatching { PezoForegroundService.start(applicationContext) }

        // Pull latest WAL-checkpointed pezo_brain.db + state.json snapshot from localhost core.
        val synced = runCatching {
            BrainSyncManager(applicationContext, app.api).snapshotFromCore()
        }

        return if (synced.isSuccess) Result.success() else Result.retry()
    }
}
