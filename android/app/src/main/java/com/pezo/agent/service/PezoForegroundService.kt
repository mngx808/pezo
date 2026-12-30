package com.pezo.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Keeps Pezo alive on Android with a persistent low-priority notification so Android does not
 * kill the agent. If a bundled Rust `libpezo_core.so` binary is packaged in `nativeLibraryDir`,
 * launches it strictly on `127.0.0.1:7420` with scoped environment keys from Android Keystore.
 */
class PezoForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "pezo_agent_fg_channel"
        const val NOTIFICATION_ID = 7420
        const val ACTION_STOP = "com.pezo.agent.ACTION_STOP_SERVICE"

        fun start(context: Context) {
            val intent = Intent(context, PezoForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var embeddedCoreProcess: Process? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        val notif = buildNotification("Starting Pezo Core on localhost…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        startEmbeddedCoreIfPresent()
        startHeartbeatLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        embeddedCoreProcess?.destroy()
        embeddedCoreProcess = null
        super.onDestroy()
    }

    private fun startEmbeddedCoreIfPresent() {
        val app = application as PezoApp
        val coreBin = File(applicationInfo.nativeLibraryDir, "libpezo_core.so")
        if (!coreBin.isFile || !coreBin.canExecute()) {
            return
        }
        runCatching {
            val dataDir = File(filesDir, "pezo_core").apply { mkdirs() }
            val pb = ProcessBuilder(coreBin.absolutePath, "serve", "--bind", "127.0.0.1:7420")
                .directory(dataDir)
                .redirectErrorStream(true)
            pb.environment().apply {
                put("PEZO_BIND_ADDR", "127.0.0.1:7420")
                put("PEZO_DB_PATH", File(dataDir, "pezo_brain.db").absolutePath)
                put("PEZO_STATE_PATH", File(dataDir, "state.json").absolutePath)
                put("PEZO_WORKSPACE_DIR", dataDir.absolutePath)
                for ((k, v) in app.keyStore.exportNonEmptyKeysForLocalSync()) {
                    put(k, v)
                }
            }
            embeddedCoreProcess = pb.start()
        }
    }

    private fun startHeartbeatLoop() {
        val app = application as PezoApp
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        scope.launch {
            while (isActive) {
                val summary = runCatching {
                    val h = app.api.getHealth()
                    val pending = if (h.pendingApprovals > 0) " • ${h.pendingApprovals} approval(s)!" else ""
                    "Active • ${h.nodes} memories • ${h.activeSandboxes} MCPs$pending"
                }.getOrElse {
                    "Standby • Waiting for localhost core (${app.keyStore.getBaseUrl()})"
                }
                nm.notify(NOTIFICATION_ID, buildNotification(summary))
                delay(60_000L)
            }
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notif_channel_desc)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PezoForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Pezo Autonomous Agent")
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }
}
