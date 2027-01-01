package com.pezo.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.ui.MainActivity
import com.pezo.agent.worker.PezoCheckpointWorker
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
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Supervises Pezo's embedded Rust `libpezo_core.so` strictly while explicitly started by the user:
 * - Always returns `START_NOT_STICKY` so Android NEVER auto-restarts Pezo in the background.
 * - Provides Termux-style ongoing notification with Pezo's real icon:
 *   1) Live `PARTIAL_WAKE_LOCK` toggle (`تفعيل قفل منع السكون` ↔ `تحرير قفل منع السكون`), OFF by default.
 *   2) Clean Exit (`خروج`) releasing WakeLock, cancelling timers, stopping core & removing notification.
 * - Runs STM idle-check timer ONLY while this service is actively running.
 */
class PezoForegroundService : Service() {

    companion object {
        private const val TAG = "PezoForegroundService"
        const val CHANNEL_ID = "pezo_agent_fg_channel"
        const val MEDIA_CHANNEL_ID = "pezo_media_playback_channel"
        const val NOTIFICATION_ID = 7420
        const val MEDIA_NOTIFICATION_ID = 7421
        const val WAKELOCK_TAG = "Pezo::AgentWakeLock"

        const val ACTION_STOP = "com.pezo.agent.ACTION_STOP_SERVICE"
        const val ACTION_EXIT = "com.pezo.agent.ACTION_EXIT"
        const val ACTION_TOGGLE_WAKELOCK = "com.pezo.agent.ACTION_TOGGLE_WAKELOCK"
        const val ACTION_RESTART = "com.pezo.agent.ACTION_RESTART_SERVICE"
        const val ACTION_MEDIA_UPDATE = "com.pezo.agent.ACTION_MEDIA_UPDATE"
        const val ACTION_MEDIA_PLAY_PAUSE = "com.pezo.agent.ACTION_MEDIA_PLAY_PAUSE"
        const val ACTION_MEDIA_STOP = "com.pezo.agent.ACTION_MEDIA_STOP"
        const val EXTRA_MEDIA_ACTIVE = "extra_media_active"
        const val EXTRA_MEDIA_PLAYING = "extra_media_playing"
        const val EXTRA_MEDIA_LOADING = "extra_media_loading"
        const val EXTRA_MEDIA_TITLE = "extra_media_title"
        const val EXTRA_MEDIA_VOICE = "extra_media_voice"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _isWakeLockHeld = MutableStateFlow(false)
        val isWakeLockHeld: StateFlow<Boolean> = _isWakeLockHeld.asStateFlow()

        private val _isCoreHealthy = MutableStateFlow(false)
        val isCoreHealthy: StateFlow<Boolean> = _isCoreHealthy.asStateFlow()

        private val _lastCoreError = MutableStateFlow<String?>(null)
        val lastCoreError: StateFlow<String?> = _lastCoreError.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, PezoForegroundService::class.java)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun restart(context: Context) {
            if (!_isRunning.value) return
            val intent = Intent(context, PezoForegroundService::class.java).apply {
                action = ACTION_RESTART
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun updateMediaPlayback(
            context: Context,
            active: Boolean,
            playing: Boolean,
            loading: Boolean,
            title: String,
            voiceLabel: String,
        ) {
            // Never wake the service up just to clear a media notification.
            if (!active && !_isRunning.value) return
            val intent = Intent(context, PezoForegroundService::class.java).apply {
                action = ACTION_MEDIA_UPDATE
                putExtra(EXTRA_MEDIA_ACTIVE, active)
                putExtra(EXTRA_MEDIA_PLAYING, playing)
                putExtra(EXTRA_MEDIA_LOADING, loading)
                putExtra(EXTRA_MEDIA_TITLE, title)
                putExtra(EXTRA_MEDIA_VOICE, voiceLabel)
            }
            runCatching {
                if (active) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var supervisorJob: Job? = null
    private var heartbeatJob: Job? = null
    private var stmIdleTimerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var embeddedCoreProcess: Process? = null
    @Volatile private var exitedCleanly: Boolean = false

    internal var currentBaseStatus: String = "جارٍ تشغيل نواة بيزو محلياً…"
    internal var lastNotification: Notification? = null

    override fun onCreate() {
        super.onCreate()
        exitedCleanly = false
        _isRunning.value = true
        ensureNotificationChannel()
        val notif = buildNotification(currentBaseStatus)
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
        startStmIdleTimerLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        when (intent?.action) {
            ACTION_EXIT, ACTION_STOP -> {
                performCleanExit(nm)
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_WAKELOCK -> {
                toggleWakeLock()
                nm.notify(NOTIFICATION_ID, buildNotification(currentBaseStatus))
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                stopCoreProcess()
                startSupervisor()
            }
            ACTION_MEDIA_UPDATE -> {
                val active = intent.getBooleanExtra(EXTRA_MEDIA_ACTIVE, false)
                if (!active) {
                    nm.cancel(MEDIA_NOTIFICATION_ID)
                } else {
                    val playing = intent.getBooleanExtra(EXTRA_MEDIA_PLAYING, false)
                    val loading = intent.getBooleanExtra(EXTRA_MEDIA_LOADING, false)
                    val title = intent.getStringExtra(EXTRA_MEDIA_TITLE).orEmpty()
                    val voice = intent.getStringExtra(EXTRA_MEDIA_VOICE).orEmpty()
                    nm.notify(MEDIA_NOTIFICATION_ID, buildMediaNotification(title, voice, playing, loading))
                }
            }
            ACTION_MEDIA_PLAY_PAUSE -> {
                (application as? PezoApp)?.voiceController?.togglePauseResume()
            }
            ACTION_MEDIA_STOP -> {
                (application as? PezoApp)?.voiceController?.stopPlayback()
                nm.cancel(MEDIA_NOTIFICATION_ID)
            }
            else -> {
                if (supervisorJob?.isActive != true) {
                    startSupervisor()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Intentionally NO auto-restart logic. User controls lifecycle via Exit or app launch.
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        cancelInternalTimers()
        stopCoreProcess()
        _isRunning.value = false
        scope.cancel()
        super.onDestroy()
    }

    private fun performCleanExit(nm: NotificationManager) {
        if (exitedCleanly) return
        exitedCleanly = true
        runCatching { (application as? PezoApp)?.voiceController?.stopPlayback() }
        nm.cancel(MEDIA_NOTIFICATION_ID)
        nm.cancel(NOTIFICATION_ID)
        releaseWakeLock()
        cancelInternalTimers()
        stopCoreProcess()
        runCatching { PezoCheckpointWorker.cancelAll(this) }
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        _isRunning.value = false
        stopSelf()
    }

    private fun toggleWakeLock() {
        if (_isWakeLockHeld.value || wakeLock?.isHeld == true) {
            releaseWakeLock()
        } else {
            acquireWakeLock()
        }
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                setReferenceCounted(false)
            }.also { wakeLock = it }
            if (!wl.isHeld) {
                wl.acquire()
            }
            _isWakeLockHeld.value = true
        }.onFailure {
            Log.w(TAG, "WakeLock acquire failed: ${it.message}")
            _isWakeLockHeld.value = false
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
        }
        wakeLock = null
        _isWakeLockHeld.value = false
    }

    private fun cancelInternalTimers() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        stmIdleTimerJob?.cancel()
        stmIdleTimerJob = null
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
            while (isActive && !exitedCleanly) {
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

                    val logJob = scope.launch {
                        runCatching {
                            proc.inputStream.bufferedReader().forEachLine { line ->
                                Log.d(TAG, line.take(300))
                            }
                        }
                    }

                    var healthy = false
                    for (attempt in 1..25) {
                        if (!isActive || exitedCleanly || !proc.isAlive) break
                        val ok = runCatching { app.api.getHealth().ok }.getOrDefault(false)
                        if (ok) {
                            healthy = true
                            break
                        }
                        delay(300L)
                    }

                    if (healthy && !exitedCleanly) {
                        _isCoreHealthy.value = true
                        backoffMs = 1_500L
                        currentBaseStatus = "نواة بيزو تعمل محلياً"
                        nm.notify(NOTIFICATION_ID, buildNotification(currentBaseStatus))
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

                if (!isActive || exitedCleanly) break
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
        heartbeatJob?.cancel()
        val app = application as PezoApp
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        heartbeatJob = scope.launch {
            while (isActive && !exitedCleanly) {
                currentBaseStatus = runCatching {
                    val h = app.api.getHealth()
                    _isCoreHealthy.value = h.ok
                    val pending = if (h.pendingApprovals > 0) " • ${h.pendingApprovals} موافقة" else ""
                    "نواة بيزو تعمل محلياً • ${h.nodes} ذاكرة$pending"
                }.getOrElse {
                    _isCoreHealthy.value = false
                    "بانتظار النواة المحلية"
                }
                if (!exitedCleanly) {
                    nm.notify(NOTIFICATION_ID, buildNotification(currentBaseStatus))
                }
                delay(60_000L)
            }
        }
    }

    /** Runs STM idle consolidation check strictly while the user-started service is alive. */
    private fun startStmIdleTimerLoop() {
        stmIdleTimerJob?.cancel()
        val app = application as PezoApp
        stmIdleTimerJob = scope.launch {
            while (isActive && !exitedCleanly) {
                delay(5 * 60_000L)
                if (!isActive || exitedCleanly || !_isCoreHealthy.value) continue
                runCatching {
                    val url = URL("${app.keyStore.getBaseUrl().trimEnd('/')}/memory/stm/idle-check")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 5_000
                        readTimeout = 5_000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                    }
                    conn.outputStream.use { it.write("""{"idle_seconds":300,"session_end":false}""".toByteArray()) }
                    conn.responseCode
                    conn.disconnect()
                }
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

            val mediaCh = NotificationChannel(
                MEDIA_CHANNEL_ID,
                getString(R.string.media_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.media_channel_desc)
                setSound(null, null)
            }
            nm.createNotificationChannel(mediaCh)
        }
    }

    internal fun buildNotification(baseStatus: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val wakeIntent = PendingIntent.getService(
            this,
            10,
            Intent(this, PezoForegroundService::class.java).apply { action = ACTION_TOGGLE_WAKELOCK },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val exitIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PezoForegroundService::class.java).apply { action = ACTION_EXIT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val wlHeld = _isWakeLockHeld.value
        val statusText = if (wlHeld) "$baseStatus (قفل منع السكون مُفعّل)" else baseStatus
        val wakeLabel = if (wlHeld) "تحرير قفل منع السكون" else "تفعيل قفل منع السكون"
        val largeIcon = runCatching { BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher) }.getOrNull()

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pezo_notification)
            .apply { if (largeIcon != null) setLargeIcon(largeIcon) }
            .setContentTitle("بيزو • النواة المحلية")
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(
                if (wlHeld) android.R.drawable.ic_lock_idle_lock else android.R.drawable.ic_lock_lock,
                wakeLabel,
                wakeIntent,
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "خروج", exitIntent)
            .build()
            .also { lastNotification = it }
    }

    private fun buildMediaNotification(
        title: String,
        voiceLabel: String,
        playing: Boolean,
        loading: Boolean,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val playPauseIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, PezoForegroundService::class.java).apply { action = ACTION_MEDIA_PLAY_PAUSE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            4,
            Intent(this, PezoForegroundService::class.java).apply { action = ACTION_MEDIA_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val statusText = when {
            loading -> "جارٍ تجهيز الصوت…"
            playing -> "جارٍ التشغيل • $voiceLabel"
            else -> "متوقف مؤقتاً • $voiceLabel"
        }
        val actionLabel = if (playing) "إيقاف مؤقت" else "تشغيل"
        val actionIcon = if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play

        return NotificationCompat.Builder(this, MEDIA_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pezo_notification)
            .setContentTitle(title.ifBlank { "رد بيزو الصوتي" })
            .setContentText(statusText)
            .setOngoing(playing || loading)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(actionIcon, actionLabel, playPauseIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إيقاف", stopIntent)
            .build()
    }
}
