package com.pezo.agent.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pezo.agent.PezoApp
import com.pezo.agent.service.PezoForegroundService
import com.pezo.agent.sync.BrainSyncManager

/**
 * Legacy checkpoint sync worker retained only to safely drain/cancel any previously
 * scheduled periodic work from v0.7. Never starts or revives `PezoForegroundService`.
 */
class PezoCheckpointWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    companion object {
        const val UNIQUE_WORK_NAME = "pezo_checkpoint_sync_15m"

        fun cancelAll(context: Context) {
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .cancelUniqueWork(UNIQUE_WORK_NAME)
            }
        }
    }

    override suspend fun doWork(): Result {
        // Strict no-auto-start policy: never wake or start Pezo in the background.
        if (!PezoForegroundService.isRunning.value) {
            return Result.success()
        }
        val app = applicationContext as? PezoApp ?: return Result.success()
        runCatching {
            BrainSyncManager(applicationContext, app.api).snapshotFromCore()
        }
        return Result.success()
    }
}
