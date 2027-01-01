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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/**
 * Keeps Pezo alive on Android with a persistent low-priority notification and supervises
 * the embedded Rust `libpezo_core.so` binary strictly on `127.0.0.1:7420`:
 * - Extracts `assets/pezo_self_source.zip` into `filesDir/pezo_core/pezo_source` (preserving any
 *   user/agent-modified files tracked in `.pezo/backups/baseline/`).
 * - Continuously drains stdout/stderr so the OS pipe buffer never fills or deadlocks the core.
 * - Auto-restarts `libpezo_core.so` with exponential backoff if it exits unexpectedly.
 */
class PezoForegroundService : Service() {

    companion object {
        private const val TAG = "PezoForegroundService"
        const val CHANNEL_ID = "pezo_agent_fg_channel"
        const val NOTIFICATION_ID = 7420
        const val ACTION_STOP = "com.pezo.agent.ACTION_STOP_SERVICE"
        const val ACTION_RESTART = "com.pezo.agent.ACTION_RESTART_SERVICE"

        private val _isCoreHealthy = MutableStateFlow(false)
        val isCoreHealthy: StateFlow<Boolean> = _isCoreHealthy.asStateFlow()

        private val _lastCoreError = MutableStateFlow<String?>(null)
        val lastCoreError: StateFlow<String?> = _lastCoreError.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, PezoForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun restart(context: Context) {
            val intent = Intent(context, PezoForegroundService::class.java).apply {
                action = ACTION_RESTART
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var supervisorJob: Job? = null
    @Volatile private var embeddedCoreProcess: Process? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        val notif = buildNotification("Starting Pezo Core on localhost…")
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }.onFailure {
            Log.w(TAG, "Unable to enter foreground: ${it.message}")
        }
        startSupervisor()
        startHeartbeatLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCoreProcess()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                stopCoreProcess()
                startSupervisor()
            }
            else -> {
                if (supervisorJob?.isActive != true) {
                    startSupervisor()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopCoreProcess()
        scope.cancel()
        super.onDestroy()
    }

    private fun startSupervisor() {
        supervisorJob?.cancel()
        supervisorJob = scope.launch {
            val app = application as PezoApp
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val dataDir = File(filesDir, "pezo_core").apply { mkdirs() }
            val selfSourceDir = extractSelfSourceIfNeeded(dataDir)

            val coreBin = File(applicationInfo.nativeLibraryDir, "libpezo_core.so")
            if (!coreBin.isFile || !coreBin.canExecute()) {
                _isCoreHealthy.value = false
                _lastCoreError.value = "libpezo_core.so missing or not executable"
                Log.w(TAG, "Embedded core binary unavailable: ${coreBin.absolutePath}")
                return@launch
            }

            var backoffMs = 1_500L
            while (isActive) {
                try {
                    val pb = ProcessBuilder(coreBin.absolutePath, "serve", "--bind", "127.0.0.1:7420")
                        .directory(dataDir)
                        .redirectErrorStream(true)

                    pb.environment().apply {
                        put("PEZO_BIND_ADDR", "127.0.0.1:7420")
                        put("PEZO_DB_PATH", File(dataDir, "pezo_brain.db").absolutePath)
                        put("PEZO_STATE_PATH", File(dataDir, "state.json").absolutePath)
                        put("PEZO_WORKSPACE_DIR", dataDir.absolutePath)
                        put("PEZO_SELF_SOURCE_DIR", selfSourceDir.absolutePath)
                        put("PEZO_TTS_DEFAULT_VOICE", app.keyStore.getDefaultVoice())
                        for ((k, v) in app.keyStore.exportNonEmptyKeysForLocalSync()) {
                            put(k, v)
                        }
                    }

                    val proc = pb.start()
                    embeddedCoreProcess = proc
                    _lastCoreError.value = null
                    Log.i(TAG, "Spawned Pezo Core on 127.0.0.1:7420")

                    // CRITICAL: Continuously drain stdout/stderr so the pipe buffer never blocks the Rust server!
                    val logJob = scope.launch {
                        runCatching {
                            proc.inputStream.bufferedReader().forEachLine { line ->
                                Log.d(TAG, line.take(300))
                            }
                        }
                    }

                    var healthy = false
                    for (attempt in 1..25) {
                        if (!isActive || !proc.isAlive) break
                        val ok = runCatching { app.api.getHealth().ok }.getOrDefault(false)
                        if (ok) {
                            healthy = true
                            break
                        }
                        delay(300L)
                    }

                    if (healthy) {
                        _isCoreHealthy.value = true
                        backoffMs = 1_500L
                        nm.notify(NOTIFICATION_ID, buildNotification("Pezo Core running locally"))
                    }

                    val exitCode = proc.waitFor()
                    logJob.cancel()
                    embeddedCoreProcess = null
                    _isCoreHealthy.value = false
                    _lastCoreError.value = "Core exited (code $exitCode)"
                    Log.w(TAG, "Pezo Core exited with code $exitCode")
                } catch (e: Exception) {
                    _isCoreHealthy.value = false
                    _lastCoreError.value = e.message ?: e.javaClass.simpleName
                    Log.e(TAG, "Pezo Core supervisor error", e)
                }

                if (!isActive) break
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun extractSelfSourceIfNeeded(dataDir: File): File {
        val selfDir = File(dataDir, "pezo_source").apply { mkdirs() }
        val stampFile = File(selfDir, ".pezo_source.ver")
        val baselineDir = File(dataDir, ".pezo/backups/baseline")
        val pkgInfo = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        val versionStamp = "${pkgInfo?.longVersionCode ?: 8}:${pkgInfo?.versionName ?: "0.7.0"}"

        if (stampFile.isFile && runCatching { stampFile.readText().trim() }.getOrNull() == versionStamp) {
            return selfDir
        }

        runCatching {
            val canonicalRoot = selfDir.canonicalPath + File.separator
            assets.open("pezo_self_source.zip").use { raw ->
                ZipInputStream(BufferedInputStream(raw, 64 * 1024)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val rel = entry.name.replace('\\', '/').trimStart('/')
                            val outFile = File(selfDir, rel)
                            val canonicalOut = outFile.canonicalPath
                            if (canonicalOut.startsWith(canonicalRoot)) {
                                // Preserve any file Pezo itself modified (tracked in baseline backup dir)
                                val hasBaseline = File(baselineDir, rel).isFile
                                if (!hasBaseline || !outFile.isFile) {
                                    outFile.parentFile?.mkdirs()
                                    FileOutputStream(outFile).use { fos ->
                                        zis.copyTo(fos)
                                    }
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
            stampFile.writeText(versionStamp)
            Log.i(TAG, "Extracted pezo_self_source.zip ($versionStamp)")
        }.onFailure {
            Log.w(TAG, "Self-source unpack skipped: ${it.message}")
        }
        return selfDir
    }

    private fun stopCoreProcess() {
        supervisorJob?.cancel()
        supervisorJob = null
        embeddedCoreProcess?.let { proc ->
            runCatching { proc.destroy() }
            runCatching {
                if (proc.isAlive) proc.destroyForcibly()
            }
        }
        embeddedCoreProcess = null
        _isCoreHealthy.value = false
    }

    private fun startHeartbeatLoop() {
        val app = application as PezoApp
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        scope.launch {
            while (isActive) {
                val summary = runCatching {
                    val h = app.api.getHealth()
                    _isCoreHealthy.value = h.ok
                    val pending = if (h.pendingApprovals > 0) " • ${h.pendingApprovals} approval(s)!" else ""
                    "Active • ${h.nodes} memories • ${h.activeSandboxes} MCPs$pending"
                }.getOrElse {
                    _isCoreHealthy.value = false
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
