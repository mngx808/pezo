package com.pezo.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.pezo.agent.worker.PezoCheckpointWorker

/**
 * Re-schedules the 15-minute WorkManager checkpoint job after device reboot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            PezoCheckpointWorker.schedulePeriodic(context)
        }
    }
}
