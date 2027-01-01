package com.pezo.agent.worker

import android.util.Log
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.pezo.agent.api.ScheduledTaskItem
import com.pezo.agent.service.PezoForegroundService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScheduledTasksSafetyTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        val config = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        ScheduledTasksStore.saveAll(context, emptyList())
    }

    @Test
    fun zeroActiveTasksSchedulesZeroWorkersAndNeverStartsService() {
        ScheduledTaskScheduler.syncAll(context)
        val wm = WorkManager.getInstance(context)
        val infos = wm.getWorkInfosByTag(ScheduledTaskScheduler.TAG_SCHEDULED_TASK).get()
        val live = infos.count { !it.state.isFinished }
        assertEquals("0 active tasks must yield 0 live WorkManager jobs", 0, live)
        assertFalse("PezoForegroundService must never wake when 0 tasks are active", PezoForegroundService.isRunning.value)
    }

    @Test
    fun enablingAndDisablingTaskTransitionsWorkersCleanlyWithoutWakingService() {
        val task = ScheduledTaskItem(
            id = "sched_daily_test",
            title = "ملخص يومي",
            prompt = "/تلخيص آخر الأخبار",
            scheduleKind = "interval",
            intervalMinutes = 1440L,
            enabled = true,
        )
        ScheduledTasksStore.upsert(context, task)
        ScheduledTaskScheduler.syncAll(context)

        val wm = WorkManager.getInstance(context)
        val afterEnable = wm.getWorkInfosByTag(ScheduledTaskScheduler.TAG_SCHEDULED_TASK).get()
        assertEquals(
            "1 enabled task must schedule exactly 1 live worker",
            1,
            afterEnable.count { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING },
        )
        assertFalse(PezoForegroundService.isRunning.value)

        ScheduledTasksStore.setEnabled(context, task.id, false)
        ScheduledTaskScheduler.syncAll(context)
        val afterDisable = wm.getWorkInfosByTag(ScheduledTaskScheduler.TAG_SCHEDULED_TASK).get()
        assertEquals(
            "Disabling the last task must cancel all active workers back to 0",
            0,
            afterDisable.count { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING },
        )
        assertFalse(PezoForegroundService.isRunning.value)
    }

    @Test
    fun workerReturnsSuccessImmediatelyWithoutStartingServiceWhenNoActiveTasks() = runBlocking {
        val worker = TestListenableWorkerBuilder<PezoScheduledTaskWorker>(context).build()
        val res = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), res)
        assertFalse(PezoForegroundService.isRunning.value)
    }
}
