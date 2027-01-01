package com.pezo.agent.worker

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Coordinates Android WorkManager jobs for user-enabled scheduled tasks.
 *
 * Strict battery/auto-open safety rule:
 * If the user has ZERO active scheduled tasks, cancelAllWorkByTag(TAG_SCHEDULED_TASK)
 * runs immediately and zero background workers remain queued.
 */
object ScheduledTaskScheduler {
    const val TAG_SCHEDULED_TASK = "pezo_scheduled_task"

    fun uniqueWorkName(taskId: String): String = "pezo_sched_$taskId"

    fun syncAll(context: Context) {
        val appCtx = context.applicationContext
        val wm = runCatching { WorkManager.getInstance(appCtx) }.getOrNull() ?: return
        val all = ScheduledTasksStore.list(appCtx)
        val active = all.filter { it.enabled }

        if (active.isEmpty()) {
            runCatching { wm.cancelAllWorkByTag(TAG_SCHEDULED_TASK) }
            return
        }

        // Cancel any disabled tasks first.
        for (task in all) {
            if (!task.enabled) {
                runCatching { wm.cancelUniqueWork(uniqueWorkName(task.id)) }
            }
        }

        // Enqueue only user-enabled tasks.
        for (task in active) {
            val data = Data.Builder()
                .putString(PezoScheduledTaskWorker.KEY_TASK_ID, task.id)
                .build()

            if (task.scheduleKind.equals("once", ignoreCase = true)) {
                val delayMin = task.intervalMinutes.toLong().coerceAtLeast(1L)
                val req = OneTimeWorkRequestBuilder<PezoScheduledTaskWorker>()
                    .setInitialDelay(delayMin, TimeUnit.MINUTES)
                    .setInputData(data)
                    .addTag(TAG_SCHEDULED_TASK)
                    .build()
                runCatching {
                    wm.enqueueUniqueWork(
                        uniqueWorkName(task.id),
                        ExistingWorkPolicy.REPLACE,
                        req,
                    )
                }
            } else {
                val intervalMin = task.intervalMinutes.toLong().coerceAtLeast(15L)
                val req = PeriodicWorkRequestBuilder<PezoScheduledTaskWorker>(
                    intervalMin,
                    TimeUnit.MINUTES,
                )
                    .setInputData(data)
                    .addTag(TAG_SCHEDULED_TASK)
                    .build()
                runCatching {
                    wm.enqueueUniquePeriodicWork(
                        uniqueWorkName(task.id),
                        ExistingPeriodicWorkPolicy.UPDATE,
                        req,
                    )
                }
            }
        }
    }

    fun cancelTask(context: Context, taskId: String) {
        val appCtx = context.applicationContext
        val wm = runCatching { WorkManager.getInstance(appCtx) }.getOrNull() ?: return
        runCatching { wm.cancelUniqueWork(uniqueWorkName(taskId)) }
    }
}
