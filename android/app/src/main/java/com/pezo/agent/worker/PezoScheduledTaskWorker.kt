package com.pezo.agent.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.service.PezoForegroundService
import com.pezo.agent.ui.MainActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Executes a single user-enabled scheduled task via Android WorkManager.
 *
 * CRITICAL SAFETY INVARIANT:
 * This worker NEVER calls `PezoForegroundService.start(...)`.
 * If the user has 0 active tasks or the task is disabled, it exits immediately.
 */
class PezoScheduledTaskWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    companion object {
        const val KEY_TASK_ID = "task_id"
        const val CHANNEL_SCHEDULED_TASKS = "pezo_scheduled_tasks"
    }

    override suspend fun doWork(): Result {
        // Strict guard: never run when 0 active tasks exist.
        val active = ScheduledTasksStore.activeTasks(applicationContext)
        if (active.isEmpty()) {
            return Result.success()
        }

        val taskId = inputData.getString(KEY_TASK_ID)?.trim().orEmpty()
        val task = active.firstOrNull { it.id == taskId } ?: return Result.success()
        if (!task.enabled) return Result.success()

        val nowStamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val summary = if (PezoForegroundService.isRunning.value) {
            val app = applicationContext as? PezoApp
            val remote = if (app != null) {
                runCatching { app.api.runScheduledTask(task.id) }.getOrNull()
            } else {
                null
            }
            remote?.second?.takeIf { it.isNotBlank() }
                ?: "تم تجهيز المهمة المجدولة «${task.title}» للتنفيذ الفوري."
        } else {
            "تذكير مهمة مجدولة: اضغط لفتح بيزو وتنفيذ «${task.title}»."
        }

        ScheduledTasksStore.recordRun(applicationContext, task.id, summary, nowStamp)
        postResultNotification(task.id, task.title, task.prompt, summary)

        if (task.scheduleKind.equals("once", ignoreCase = true)) {
            ScheduledTasksStore.setEnabled(applicationContext, task.id, false)
            ScheduledTaskScheduler.syncAll(applicationContext)
        }
        return Result.success()
    }

    private fun postResultNotification(
        taskId: String,
        title: String,
        prompt: String,
        summary: String,
    ) {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_SCHEDULED_TASKS,
                "مهام بيزو المجدولة",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "إشعارات المهام التي فعّلها المستخدم يدوياً فقط"
            }
            nm.createNotificationChannel(ch)
        }

        val openIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_PREFILL_PROMPT, prompt)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pending = PendingIntent.getActivity(
            applicationContext,
            taskId.hashCode(),
            openIntent,
            flags,
        )

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_SCHEDULED_TASKS)
            .setSmallIcon(R.drawable.ic_pezo_notification)
            .setContentTitle("بيزو • $title")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        runCatching { nm.notify(taskId.hashCode() and 0x7FFFFFFF, notification) }
    }
}
