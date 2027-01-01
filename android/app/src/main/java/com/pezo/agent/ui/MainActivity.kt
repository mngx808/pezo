package com.pezo.agent.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.GravityCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.api.ChatAttachmentPayload
import com.pezo.agent.api.ChatProgressSnapshot
import com.pezo.agent.api.ChatSessionItem
import com.pezo.agent.api.ConsolidationReportItem
import com.pezo.agent.api.CustomProviderItem
import com.pezo.agent.api.McpServerItem
import com.pezo.agent.api.PulseModelItem
import com.pezo.agent.api.PulseScanReport
import com.pezo.agent.api.SelfFileDiffItem
import com.pezo.agent.api.SlashCommandItem
import com.pezo.agent.api.UiConfigItem
import com.pezo.agent.api.UiNavigationActionItem
import com.pezo.agent.api.WebSearchItem
import com.pezo.agent.databinding.ActivityMainBinding
import com.pezo.agent.service.PezoForegroundService
import com.pezo.agent.voice.AndroidSpeechTranscriber
import com.pezo.agent.voice.PezoVoiceCatalog
import com.pezo.agent.voice.TtsPhase
import com.pezo.agent.voice.VoiceController
import com.pezo.agent.worker.PezoCheckpointWorker
import com.pezo.agent.worker.ScheduledTaskScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PREFILL_PROMPT = "prefill_prompt"
        const val MAX_LOCAL_CONTEXT_TOKENS = 16_000
    }

    internal lateinit var binding: ActivityMainBinding
    internal lateinit var adapter: ChatAdapter
    internal val artifactStore = SessionArtifactStore()
    internal var currentThemeColors: PezoThemeColors = PezoThemeEngine.resolve(UiConfigItem(), isSystemNight = false)
    private var editingMessageIndex: Int? = null
    private lateinit var voiceController: VoiceController
    private lateinit var speechTranscriber: AndroidSpeechTranscriber

    private val app get() = application as PezoApp

    private var currentMode: PezoMode = PezoMode.CHAT
    private var currentSessionId: String = ""
    private var archiveExpanded: Boolean = false
    private var sessionSearchJob: Job? = null
    private var startupSyncJob: Job? = null
    private var lastSeenKeysRevision: Long = 0L

    // Phase 3: Live Execution Step Bar + Instant Stop state
    internal var isTurnActive = false
    private var activeChatJob: Job? = null
    private var stepPollJob: Job? = null
    private var activeTurnId: String? = null
    private var liveStepsExpanded = false
    private var lastProgressSnapshot: ChatProgressSnapshot? = null

    // Phase 3: Camera temp URI & /slash quick commands
    private var pendingCameraUri: android.net.Uri? = null
    internal var slashCommands: List<SlashCommandItem> = defaultSlashCommands()

    private var lastPulseReport: PulseScanReport? = null
    internal val stagedAttachments = ArrayList<ChatAttachmentPayload>()

    // Live dictation & voice clip state
    private var isVoiceBarActive = false
    private var activeVoiceMode = "live_dictation"
    private var isVoicePaused = false
    private var dictationSessionId = 0
    private var originalDraft = ""
    private var committedDictation = ""
    private var currentPartialDictation = ""
    private var recordingStartMs = 0L
    private var pausedAccumMs = 0L
    private var pauseStartedMs = 0L
    private var recTimerJob: Job? = null
    private var ampJob: Job? = null

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startOrToggleVoiceInput()
            } else {
                Toast.makeText(
                    this,
                    "إذن الميكروفون مطلوب للإدخال الصوتي",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val takePhotoLauncher =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
            val uri = pendingCameraUri
            pendingCameraUri = null
            if (success && uri != null) {
                stageUriAttachment(uri, "image")
            }
        }

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) stageUriAttachment(uri, "image")
        }

    private val pickDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) stageUriAttachment(uri, "document")
        }

    private val pickFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) stageUriAttachment(uri, "file")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySafeSystemBarInsets(
            binding.topBarContainer,
            binding.composerContainer,
            binding.drawerPanel,
        )

        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        voiceController = app.voiceController
        voiceController.onPlaybackChanged = { msgId, playing ->
            if (::adapter.isInitialized) {
                val loading = voiceController.playbackState.value.phase == com.pezo.agent.voice.TtsPhase.LOADING
                adapter.setTtsState(if (playing || loading) msgId else null, loading = loading)
            }
        }

        speechTranscriber = AndroidSpeechTranscriber(
            context = this,
            mode = AndroidSpeechTranscriber.Mode.DICTATION,
            language = { app.keyStore.getDictationLanguage() },
        )
        currentMode = PezoMode.fromId(app.keyStore.getSelectedMode())
        lastSeenKeysRevision = app.keyStore.getKeysRevision()

        currentSessionId = app.keyStore.getActiveSessionId() ?: UUID.randomUUID().toString().also {
            app.keyStore.setActiveSessionId(it)
        }

        setupChatList()
        applyUiConfig(PezoThemeEngine.loadCachedConfig(app.keyStore))
        setupAudioPlayerBar()
        setupClickListeners()
        applyModeUi(currentMode)
        renderDrawerModePills()
        refreshBottomModelPills()
        updateArtifactsPill()
        updateContextMeter(0, 0)
        requestNotificationPermissionIfNeeded()

        // Strict no-auto-start policy: cancel any legacy v0.7 periodic worker;
        // sync user scheduled tasks (guarantees 0 background workers when 0 tasks are active).
        runCatching {
            PezoCheckpointWorker.cancelAll(this)
            ScheduledTaskScheduler.syncAll(this)
            PezoForegroundService.start(this)
        }

        showWelcomeOrRestoreSession()
        handleIncomingIntent(intent)
        awaitCoreStartupAndSync()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    @Suppress("DEPRECATION")
    internal fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val prefill = intent.getStringExtra(EXTRA_PREFILL_PROMPT)?.trim().orEmpty()
        if (prefill.isNotEmpty()) {
            stageSharedText(prefill)
            intent.removeExtra(EXTRA_PREFILL_PROMPT)
        }
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                val combined = listOf(subject, text).filter { it.isNotEmpty() }.joinToString("\n")
                if (combined.isNotEmpty()) {
                    stageSharedText(combined)
                }
                val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (streamUri != null) {
                    stageUriAttachment(streamUri, detectAttachmentKind(intent.type, streamUri))
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                uris?.take(5)?.forEach { uri ->
                    stageUriAttachment(uri, detectAttachmentKind(intent.type, uri))
                }
            }
        }
    }

    private fun detectAttachmentKind(mime: String?, uri: android.net.Uri): String {
        val resolved = (mime ?: contentResolver.getType(uri)).orEmpty().lowercase()
        val path = uri.toString().lowercase()
        return when {
            resolved.startsWith("image/") || path.endsWith(".jpg") || path.endsWith(".png") || path.endsWith(".webp") -> "image"
            resolved == "application/pdf" || path.endsWith(".pdf") || path.endsWith(".docx") -> "document"
            else -> "file"
        }
    }

    internal fun stageSharedText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val existing = binding.etPrompt.text?.toString().orEmpty().trim()
        val next = if (existing.isEmpty()) clean else "$existing\n\n$clean"
        binding.etPrompt.setText(next)
        binding.etPrompt.setSelection(next.length)
    }

    internal fun stageAttachmentPayload(payload: ChatAttachmentPayload) {
        stagedAttachments.add(payload)
        renderStagedAttachments()
    }

    override fun onResume() {
        super.onResume()
        applyUiConfig(PezoThemeEngine.loadCachedConfig(app.keyStore))
        refreshBottomModelPills()
        val rev = app.keyStore.getKeysRevision()
        if (rev != lastSeenKeysRevision) {
            lastSeenKeysRevision = rev
            lifecycleScope.launch {
                val keys = app.keyStore.exportNonEmptyKeysForLocalSync()
                if (keys.isNotEmpty()) {
                    runCatching { app.api.syncKeysToCore(keys) }
                }
                if (app.keyStore.hasAnyLlmKey()) {
                    runModelPulse(force = true)
                }
                refreshHealthAndActiveMcps()
            }
        } else {
            refreshHealthAndActiveMcps()
        }
        refreshDrawerSessions()
        refreshSlashCommandsFromCore()
        syncAndApplyUiConfig()
    }

    override fun onDestroy() {
        stepPollJob?.cancel()
        activeChatJob?.cancel()
        stopRecordingJobs()
        speechTranscriber.cancelTranscriptionSession()
        voiceController.onPlaybackChanged = null
        startupSyncJob?.cancel()
        super.onDestroy()
    }

    private fun awaitCoreStartupAndSync() {
        startupSyncJob?.cancel()
        startupSyncJob = lifecycleScope.launch {
            var healthy = false
            for (attempt in 0 until 20) {
                val ok = runCatching { app.api.getHealth().ok }.getOrDefault(false)
                if (ok) {
                    healthy = true
                    break
                }
                delay(350L)
            }
            if (!healthy) return@launch
            val keys = app.keyStore.exportNonEmptyKeysForLocalSync()
            if (keys.isNotEmpty()) {
                runCatching { app.api.syncKeysToCore(keys) }
            }
            syncCustomProvidersToCore()
            restoreSessionMessagesIfNeeded()
            refreshHealthAndActiveMcps()
            refreshDrawerSessions()
            refreshSlashCommandsFromCore()
            refreshSessionContextMeter()
            syncAndApplyUiConfig()
            if (app.keyStore.hasAnyLlmKey()) {
                runModelPulse(force = true)
            }
        }
    }

    private fun showWelcomeOrRestoreSession() {
        appendAgentMessage(
            text = "أهلاً بك! أنا بيزو (Pezo v0.8.0).\n• مرفقات `+` الكاملة (كاميرا، صور مصغرة لموديلات الرؤية، PDF، وكود/نص) + استقبال **مشاركة إلى بيزو** وتصدير الـ Artifacts إلى `Downloads/Pezo/`.\n• شريط خطوات تنفيذ حي مع زر **إيقاف فوري (Stop)**، وإدارة متعددة للمحادثات مع عداد استخدام السياق وزر **ضغط السياق**.\n• أوامر `/slash` السريعة، المهام المجدولة الآمنة عبر `WorkManager`، النسخ الاحتياطي المحلي (بدون مفاتيح API)، وفاحص التحديثات.",
            modelMeta = "Pezo Core v0.8.0 • جاهز",
            mode = currentMode,
        )
        lifecycleScope.launch {
            restoreSessionMessagesIfNeeded()
        }
    }

    private suspend fun restoreSessionMessagesIfNeeded() {
        val savedMsgs = runCatching { app.api.getSessionMessages(currentSessionId) }
            .getOrDefault(emptyList())
        if (savedMsgs.isNotEmpty()) {
            val mapped = savedMsgs.map { m ->
                ChatMessageItem(
                    id = m.id,
                    sender = if (m.role == "user") "You" else "Pezo",
                    text = m.content,
                    isAgent = m.role != "user",
                    thinking = m.thinking,
                    modelMeta = m.modelMeta,
                    attachments = m.attachments,
                    toolsUsed = m.toolsUsed,
                    mode = currentMode,
                )
            }
            artifactStore.clear()
            mapped.forEach { artifactStore.collectFromMessage(it) }
            updateArtifactsPill()
            adapter.replaceAll(mapped)
            binding.rvChat.scrollToPosition(mapped.lastIndex)
        }
    }

    private fun setupChatList() {
        adapter = ChatAdapter(
            onReadAloud = { msg -> speakReply(msg) },
            onApprove = { id -> handleApproval(id, true) },
            onReject = { id -> handleApproval(id, false) },
            onUndoConsolidation = { batchId -> handleUndoConsolidation(batchId) },
            onExecutePlanInTasks = { plan -> executePlanInTasks(plan) },
            onEditResend = { msg, pos -> beginEditMessage(msg, pos) },
            onRegenerate = { msg, pos -> regenerateReply(msg, pos) },
            onOpenLink = { url -> openInternalBrowser(url) },
            onRollbackFile = { path -> handleRollbackFile(path) },
        )
        binding.rvChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvChat.adapter = adapter
        binding.rvChat.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val canScrollDown = recyclerView.canScrollVertically(1)
                binding.fabScrollBottom.visibility = if (canScrollDown) View.VISIBLE else View.GONE
            }
        })
    }

    internal fun updateArtifactsPill() {
        binding.btnArtifactsPill.text = "📚 ${artifactStore.totalCount}"
    }

    private fun openInternalBrowser(url: String) {
        if (BrowserActivity.isBlockedUrl(url)) {
            Toast.makeText(this, "تم حظر رابط غير آمن: $url", Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(
            Intent(this, BrowserActivity::class.java)
                .putExtra(BrowserActivity.EXTRA_INITIAL_URL, url),
        )
    }

    private fun beginEditMessage(msg: ChatMessageItem, pos: Int) {
        editingMessageIndex = pos
        binding.llEditingBanner.visibility = View.VISIBLE
        binding.etPrompt.setText(msg.text)
        binding.etPrompt.setSelection(msg.text.length)
        binding.etPrompt.requestFocus()
    }

    private fun cancelEditMode() {
        editingMessageIndex = null
        binding.llEditingBanner.visibility = View.GONE
    }

    private fun regenerateReply(msg: ChatMessageItem, pos: Int) {
        val snap = adapter.snapshot()
        val prevUserIdx = (pos - 1 downTo 0).firstOrNull { !snap[it].isAgent }
        if (prevUserIdx == null) {
            Toast.makeText(this, "لا توجد رسالة مستخدم سابقة لإعادة التوليد", Toast.LENGTH_SHORT).show()
            return
        }
        val promptText = snap[prevUserIdx].text
        adapter.trimFrom(pos)
        sendPrompt(promptText, appendUserBubble = false)
    }

    private fun handleRollbackFile(path: String?) {
        lifecycleScope.launch {
            runCatching { app.api.rollbackSelfDev(path) }
                .onSuccess { res ->
                    Toast.makeText(
                        this@MainActivity,
                        "↩️ تم التراجع عن ${res.restoredCount} ملف بنجاح",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                .onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        "فشل التراجع: ${err.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
        }
    }

    private fun setupClickListeners() {
        // Top Bar
        binding.btnOpenDrawer.setOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.START)
            refreshDrawerSessions()
        }
        binding.btnTopModeCycle.setOnClickListener {
            val modes = PezoMode.entries
            val next = modes[(modes.indexOf(currentMode) + 1) % modes.size]
            selectMode(next)
            Toast.makeText(this, "الوضع: ${next.arLabel} (${next.label})", Toast.LENGTH_SHORT).show()
        }
        binding.btnArtifactsPill.setOnClickListener {
            hideOverlays()
            ArtifactsBottomSheet(
                store = artifactStore,
                colors = currentThemeColors,
                onOpenLink = { url -> openInternalBrowser(url) },
                onRollbackFile = { path -> handleRollbackFile(path) },
            ).show(supportFragmentManager, "artifacts_sheet")
        }
        binding.fabScrollBottom.setOnClickListener {
            if (adapter.itemCount > 0) {
                binding.rvChat.smoothScrollToPosition(adapter.itemCount - 1)
            }
            binding.fabScrollBottom.visibility = View.GONE
        }
        binding.btnCancelEdit.setOnClickListener { cancelEditMode() }
        binding.btnCompressContext.setOnClickListener { compressCurrentSession() }
        binding.llLiveStepHeader.setOnClickListener { toggleLiveStepsExpanded() }
        binding.btnOpenBrain.setOnClickListener {
            startActivity(
                Intent(this, NeuralBrainActivity::class.java)
                    .putExtra(NeuralBrainActivity.EXTRA_INITIAL_TAB, NeuralBrainActivity.TAB_GRAPH),
            )
        }
        binding.btnApiKeys.setOnClickListener {
            startActivity(Intent(this, ApiKeysSettingsActivity::class.java))
        }

        // Bottom Composer Tier 1 Pills
        binding.btnBottomModelPill.setOnClickListener { toggleRisingModelPopover() }
        binding.btnBottomDifficultyPill.setOnClickListener { toggleRisingModelPopover() }
        binding.btnCloseRisingPopover.setOnClickListener {
            binding.risingModelPopover.visibility = View.GONE
        }
        binding.btnRefreshPulse.setOnClickListener { runModelPulse(force = true) }

        binding.btnToolsDrawer.setOnClickListener {
            hideOverlays()
            McpDrawerBottomSheet {
                refreshHealthAndActiveMcps()
            }.show(supportFragmentManager, "mcp_drawer")
        }
        binding.btnQuickAppearance.setOnClickListener {
            startActivity(Intent(this, AppearanceStudioActivity::class.java))
        }

        // Multimodal Attach Tray
        binding.btnAttachToggle.setOnClickListener {
            binding.risingModelPopover.visibility = View.GONE
            binding.slashCommandPopover.visibility = View.GONE
            binding.attachTray.visibility =
                if (binding.attachTray.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        binding.btnAttachCamera.setOnClickListener {
            binding.attachTray.visibility = View.GONE
            launchCameraCapture()
        }
        binding.btnAttachImage.setOnClickListener {
            binding.attachTray.visibility = View.GONE
            pickImageLauncher.launch(arrayOf("image/*"))
        }
        binding.btnAttachPdf.setOnClickListener {
            binding.attachTray.visibility = View.GONE
            pickDocumentLauncher.launch(
                arrayOf(
                    "application/pdf",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                ),
            )
        }
        binding.btnAttachFile.setOnClickListener {
            binding.attachTray.visibility = View.GONE
            pickFileLauncher.launch(arrayOf("*/*"))
        }
        binding.btnAttachUrl.setOnClickListener {
            binding.attachTray.visibility = View.GONE
            showAttachUrlDialog()
        }

        // Quick /slash autocomplete watcher
        binding.etPrompt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateSlashSuggestions(s?.toString().orEmpty())
            }
        })

        // Composer Send / Instant Stop & Mic + Recording Bar Controls
        binding.btnSend.setOnClickListener {
            if (isTurnActive) {
                stopActiveTurn()
                return@setOnClickListener
            }
            if (isVoiceBarActive) {
                finishVoiceInput(sendImmediately = true)
                return@setOnClickListener
            }
            val prompt = binding.etPrompt.text.toString().trim()
            if (prompt.isNotEmpty() || stagedAttachments.isNotEmpty()) {
                val finalPrompt = prompt.ifEmpty { "حلل المرفقات دي واديني ملخص واضح." }
                binding.etPrompt.text.clear()
                hideOverlays()
                val editIdx = editingMessageIndex
                if (editIdx != null) {
                    adapter.trimFrom(editIdx)
                    cancelEditMode()
                }
                sendPrompt(finalPrompt)
            }
        }
        binding.btnMic.setOnClickListener {
            val hasMic = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                startOrToggleVoiceInput()
            }
        }
        binding.btnMic.setOnLongClickListener {
            showVoiceModeAndLanguageDialog()
            true
        }
        binding.btnVoiceModeChip.setOnClickListener {
            showVoiceModeAndLanguageDialog()
        }
        binding.btnRecCancel.setOnClickListener { cancelVoiceInput() }
        binding.btnRecPauseResume.setOnClickListener { togglePauseVoiceInput() }
        binding.btnRecDone.setOnClickListener { finishVoiceInput(sendImmediately = false) }
        binding.btnRecSend.setOnClickListener { finishVoiceInput(sendImmediately = true) }

        // Navigation Drawer Controls
        binding.btnNewChat.setOnClickListener {
            startNewChatSession()
            binding.drawerLayout.closeDrawer(GravityCompat.START)
        }
        binding.btnToggleArchive.setOnClickListener {
            archiveExpanded = !archiveExpanded
            binding.llArchivedSessions.visibility = if (archiveExpanded) View.VISIBLE else View.GONE
        }
        binding.etSearchChats.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                sessionSearchJob?.cancel()
                sessionSearchJob = lifecycleScope.launch {
                    delay(180)
                    refreshDrawerSessions(s?.toString().orEmpty())
                }
            }
        })

        // Drawer Bottom Hub Navigation
        binding.navScheduledTasks.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, ScheduledTasksActivity::class.java))
        }
        binding.navAppearance.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, AppearanceStudioActivity::class.java))
        }
        binding.navBrain.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(
                Intent(this, NeuralBrainActivity::class.java)
                    .putExtra(NeuralBrainActivity.EXTRA_INITIAL_TAB, NeuralBrainActivity.TAB_GRAPH),
            )
        }
        binding.navSkills.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(
                Intent(this, NeuralBrainActivity::class.java)
                    .putExtra(NeuralBrainActivity.EXTRA_INITIAL_TAB, NeuralBrainActivity.TAB_SKILLS),
            )
        }
        binding.navSelfDev.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(
                Intent(this, NeuralBrainActivity::class.java)
                    .putExtra(NeuralBrainActivity.EXTRA_INITIAL_TAB, NeuralBrainActivity.TAB_SELF_DEV),
            )
        }
        binding.navCliManager.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(
                Intent(this, TerminalActivity::class.java)
                    .putExtra(TerminalActivity.EXTRA_INITIAL_TAB, TerminalActivity.TAB_CLI),
            )
        }
        binding.btnQuickCliManager.setOnClickListener {
            startActivity(
                Intent(this, TerminalActivity::class.java)
                    .putExtra(TerminalActivity.EXTRA_INITIAL_TAB, TerminalActivity.TAB_CLI),
            )
        }
        binding.navTerminal.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, TerminalActivity::class.java))
        }
        binding.navBrowser.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, BrowserActivity::class.java))
        }
        binding.navMcpStore.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, McpSettingsActivity::class.java))
        }
        binding.navApiKeys.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, ApiKeysSettingsActivity::class.java))
        }

        // RTL 4-Mode Switcher Bar above composer: الدردشة | التعلم | التخطيط | المهام
        binding.btnModeChat.setOnClickListener { selectMode(PezoMode.CHAT) }
        binding.btnModeLearn.setOnClickListener { selectMode(PezoMode.LEARN) }
        binding.btnModePlan.setOnClickListener { selectMode(PezoMode.PLAN) }
        binding.btnModeTasks.setOnClickListener { selectMode(PezoMode.TASKS) }
    }

    private fun hideOverlays() {
        binding.risingModelPopover.visibility = View.GONE
        binding.attachTray.visibility = View.GONE
        binding.slashCommandPopover.visibility = View.GONE
    }

    // =========================================================================
    // Pezo Dynamic Mascot & Modes
    // =========================================================================

    internal fun selectMode(mode: PezoMode) {
        currentMode = mode
        app.keyStore.setSelectedMode(mode.id)
        applyModeUi(mode)
        renderDrawerModePills()
        if (currentSessionId.isNotBlank()) {
            lifecycleScope.launch {
                runCatching { app.api.updateSession(currentSessionId, mode = mode.id) }
            }
        }
    }

    private fun applyModeUi(mode: PezoMode) {
        val c = currentThemeColors
        binding.ivTopPezoAvatar.setImageResource(mode.avatarRes)
        binding.ivDrawerPezoAvatar.setImageResource(mode.avatarRes)
        binding.pezoMascotView.setState(PezoMascotView.MascotState.IDLE)
        binding.pezoMascotView.setAccentColor(c.accent)
        binding.pezoMascotView.setLightBackdrop(c.isLight)
        binding.pezoMascotView.visibility = if (c.showMascot) View.VISIBLE else View.GONE
        binding.tvActiveModeBadge.text = "${mode.arLabel} • ${mode.label}"
        binding.tvDrawerModeDesc.text = "الوضع: ${mode.arLabel} (${mode.label})"

        val dp = resources.displayMetrics.density
        val modeButtons = listOf(
            binding.btnModeChat to PezoMode.CHAT,
            binding.btnModeLearn to PezoMode.LEARN,
            binding.btnModePlan to PezoMode.PLAN,
            binding.btnModeTasks to PezoMode.TASKS,
        )
        for ((btn, m) in modeButtons) {
            val active = m == mode
            val accent = McpIconResolver.parseAccentColor(m.accentHex)
            btn.setTextColor(if (active) (if (c.isLight) c.textPrimary else 0xFFFFFFFF.toInt()) else c.textSecondary)
            btn.background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(if (active) (accent and 0x00FFFFFF) or (if (c.isLight) 0x26000000 else 0x3D000000) else 0x00000000)
                if (active) {
                    setStroke((1.2f * dp).toInt(), accent)
                }
            }
        }
    }

    private fun renderDrawerModePills() {
        val container = binding.llDrawerModePills
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val c = currentThemeColors

        for (mode in PezoMode.entries) {
            val active = mode == currentMode
            val accent = McpIconResolver.parseAccentColor(mode.accentHex)
            val pill = TextView(this).apply {
                text = "${mode.label} · ${mode.arLabel}"
                textSize = 11.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(
                    if (active) {
                        if (c.isLight) c.textPrimary else 0xFFFFFFFF.toInt()
                    } else {
                        c.textSecondary
                    },
                )
                setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 16f * dp
                    setColor(
                        if (active) {
                            (accent and 0x00FFFFFF) or (if (c.isLight) 0x26000000 else 0x33000000)
                        } else {
                            c.surfaceElevated
                        },
                    )
                    setStroke((1.2f * dp).toInt(), if (active) accent else c.stroke)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = (6 * dp).toInt() }
                setOnClickListener { selectMode(mode) }
            }
            container.addView(pill)
        }
    }

    // =========================================================================
    // Rising Model Pulse & Dynamic Reasoning Difficulty Popover
    // =========================================================================

    private fun toggleRisingModelPopover() {
        binding.attachTray.visibility = View.GONE
        if (binding.risingModelPopover.visibility == View.VISIBLE) {
            binding.risingModelPopover.visibility = View.GONE
            return
        }
        binding.risingModelPopover.visibility = View.VISIBLE
        val cached = lastPulseReport
        if (cached != null) {
            renderRisingPopover(cached)
        } else {
            renderRisingPopover(fallbackPulseReport())
            runModelPulse(force = false)
        }
    }

    private fun runModelPulse(force: Boolean) {
        if (!force && lastPulseReport != null) return
        binding.tvPulseHeader.text = "● VERIFYING LIVE CHAT MODELS…"
        lifecycleScope.launch {
            runCatching { app.api.pulseModels() }
                .onSuccess { report ->
                    lastPulseReport = report
                    if (report.models.isNotEmpty()) {
                        // Auto-select recommended working model if current saved model is not in the live working list
                        val cur = app.keyStore.getSelectedModel()
                        if (report.models.none { it.id.equals(cur, ignoreCase = true) }) {
                            val rec = report.models.first()
                            applyPulseSelection(rec.provider, rec.id, rec.thinkingLevels)
                        }
                        renderRisingPopover(report)
                    } else {
                        renderRisingPopover(fallbackPulseReport())
                        binding.tvPulseHeader.text = "● ADD AN API KEY IN 🔑 FOR LIVE PULSE"
                    }
                }
                .onFailure {
                    renderRisingPopover(fallbackPulseReport())
                    binding.tvPulseHeader.text = "● LOCAL PRESETS (ADD KEY IN 🔑 FOR LIVE PULSE)"
                }
        }
    }

    internal fun renderRisingPopover(report: PulseScanReport) {
        val selectedModelId = app.keyStore.getSelectedModel()
        val selectedProvider = app.keyStore.getSelectedProvider()
        val models = report.models.ifEmpty { fallbackPulseReport().models }

        binding.tvPulseHeader.text = if (report.liveProviders > 0) {
            "● VERIFIED CHAT MODELS • ${report.totalModels} LIVE (${report.scanMs}ms)"
        } else {
            "● READY CHAT MODELS (TAP ↻ AFTER ADDING KEY)"
        }

        val currentEntry = models.firstOrNull { it.id.equals(selectedModelId, ignoreCase = true) }
            ?: models.firstOrNull { it.provider.equals(selectedProvider, ignoreCase = true) }
            ?: models.first()

        renderDynamicDifficultyStrip(currentEntry)

        val container = binding.llPulseModels
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val c = currentThemeColors
        val amberColor = if (c.isLight) android.graphics.Color.parseColor("#B45309") else android.graphics.Color.parseColor("#F5B841")
        val amberSoftBg = if (c.isLight) android.graphics.Color.parseColor("#FEF3C7") else 0x1CF5B841
        val amberStroke = if (c.isLight) android.graphics.Color.parseColor("#D97706") else 0x88F5B841.toInt()
        val primarySoftBg = (c.primary and 0x00FFFFFF) or (if (c.isLight) 0x1A000000 else 0x22000000)

        binding.tvPulseHeader.setTextColor(c.accent)
        binding.tvDifficultyNote.setTextColor(c.textSecondary)

        // Auto Smart Pick banner row
        val autoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * dp).toInt(), (9 * dp).toInt(), (10 * dp).toInt(), (9 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(primarySoftBg)
                setStroke((1 * dp).toInt(), c.primary)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (8 * dp).toInt() }
            setOnClickListener {
                val recModel = report.recommendedModel ?: models.first().id
                val entry = models.firstOrNull { it.id == recModel } ?: models.first()
                applyPulseSelection(entry.provider, entry.id, entry.thinkingLevels)
                Toast.makeText(
                    this@MainActivity,
                    "✦ Auto Picked: ${entry.label} (${entry.providerLabel})",
                    Toast.LENGTH_SHORT,
                ).show()
                binding.risingModelPopover.visibility = View.GONE
            }
        }
        val autoText = TextView(this).apply {
            text = "✦ Auto Smart Pick (Best Verified Live Model)"
            setTextColor(c.textPrimary)
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        autoRow.addView(autoText)
        container.addView(autoRow)

        for (item in models.take(16)) {
            val isSelected = item.id.equals(selectedModelId, ignoreCase = true)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((10 * dp).toInt(), (9 * dp).toInt(), (10 * dp).toInt(), (9 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(if (isSelected) c.pillBg else c.surface)
                    setStroke(
                        (if (isSelected) 1.5f else 1f).let { (it * dp).toInt() },
                        if (isSelected) c.accent else c.stroke,
                    )
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (6 * dp).toInt() }
                setOnClickListener {
                    applyPulseSelection(item.provider, item.id, item.thinkingLevels)
                    renderRisingPopover(report)
                }
            }

            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (10 * dp).toInt()
                }
            }
            val titleTv = TextView(this).apply {
                text = (if (isSelected) "● " else "") + item.label
                setTextColor(if (isSelected) c.accent else c.textPrimary)
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val caps = buildList {
                add(item.providerLabel)
                if (item.supportsVision) add("Vision")
                if (item.supportsPdf) add("PDF")
                if (item.thinkingLevels.size > 1) add("Think")
            }.joinToString(" • ")
            val subTv = TextView(this).apply {
                text = caps
                setTextColor(c.textSecondary)
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            leftCol.addView(titleTv)
            leftCol.addView(subTv)

            val rightBadge = TextView(this).apply {
                text = if (item.live && item.latencyMs > 0) "${item.latencyMs}ms" else item.badge.ifBlank { "Ready" }
                setTextColor(if (item.live) c.accent else amberColor)
                textSize = 10.5f
                maxLines = 1
                setTypeface(null, android.graphics.Typeface.BOLD)
                background = PezoThemeEngine.createRoundedBox(
                    if (item.live) c.pillBg else amberSoftBg,
                    if (item.live) c.accent else amberStroke,
                    10f,
                    dp,
                    0.9f,
                )
                setPadding((8 * dp).toInt(), (3 * dp).toInt(), (8 * dp).toInt(), (3 * dp).toInt())
            }

            row.addView(leftCol)
            row.addView(rightBadge)
            container.addView(row)
        }
    }

    private fun renderDynamicDifficultyStrip(model: PulseModelItem) {
        val strip = binding.llDifficultyTiers
        strip.removeAllViews()
        val dp = resources.displayMetrics.density
        val c = currentThemeColors
        val amberColor = if (c.isLight) android.graphics.Color.parseColor("#B45309") else android.graphics.Color.parseColor("#F5B841")
        val amberSoftBg = if (c.isLight) android.graphics.Color.parseColor("#FEF3C7") else 0x1CF5B841
        val amberStroke = if (c.isLight) android.graphics.Color.parseColor("#D97706") else 0x88F5B841.toInt()

        val levels = model.thinkingLevels.ifEmpty { listOf("off") }
        var activeLevel = app.keyStore.getThinkingEffort().lowercase()
        if (activeLevel !in levels) {
            activeLevel = if ("medium" in levels) "medium" else levels.last()
            app.keyStore.setThinkingEffort(activeLevel)
            refreshBottomModelPills()
        }

        binding.tvDifficultyNote.text = if (levels.size <= 1) {
            "${model.label}: Instant response mode"
        } else {
            "${model.label}: ${levels.size} reasoning tiers unlocked (${model.providerLabel})"
        }
        binding.tvDifficultyNote.setTextColor(c.textSecondary)

        for (lvl in levels) {
            val isSelected = lvl.equals(activeLevel, ignoreCase = true)
            val label = when (lvl.lowercase()) {
                "off" -> if (levels.size == 1) "Instant" else "Off"
                "low" -> "Low"
                "medium" -> "Med"
                "high" -> "High"
                else -> lvl.replaceFirstChar { it.uppercase() }
            }
            val pill = TextView(this).apply {
                text = if (isSelected) "✦ $label" else label
                gravity = Gravity.CENTER
                textSize = 12f
                maxLines = 1
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(if (isSelected) (if (c.isLight) android.graphics.Color.WHITE else 0xFF090A0F.toInt()) else amberColor)
                setPadding((10 * dp).toInt(), (7 * dp).toInt(), (10 * dp).toInt(), (7 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 10f * dp
                    setColor(if (isSelected) amberColor else amberSoftBg)
                    setStroke((1 * dp).toInt(), amberStroke)
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (6 * dp).toInt()
                }
                setOnClickListener {
                    app.keyStore.setThinkingEffort(lvl)
                    refreshBottomModelPills()
                    renderDynamicDifficultyStrip(model)
                }
            }
            strip.addView(pill)
        }
    }

    private fun applyPulseSelection(provider: String, modelId: String, unlockedLevels: List<String>) {
        app.keyStore.setSelectedProvider(provider)
        app.keyStore.setSelectedModel(modelId)
        val curThink = app.keyStore.getThinkingEffort()
        if (unlockedLevels.isNotEmpty() && curThink !in unlockedLevels) {
            app.keyStore.setThinkingEffort(
                if ("medium" in unlockedLevels) "medium" else unlockedLevels.last(),
            )
        }
        refreshBottomModelPills()
    }

    internal fun refreshBottomModelPills() {
        val model = app.keyStore.getSelectedModel()
        val thinking = app.keyStore.getThinkingEffort()
        binding.btnBottomModelPill.text = "● ${ModelPickerBinder.displayModelName(model)} ▾"
        val diffLabel = when (thinking.lowercase()) {
            "off" -> "Instant"
            "low" -> "Low"
            "high" -> "High"
            else -> "Med"
        }
        binding.btnBottomDifficultyPill.text = "✦ $diffLabel"
    }

    private fun fallbackPulseReport(): PulseScanReport {
        val list = listOf(
            PulseModelItem(
                id = "qwen/qwen4-35b-a3b",
                label = "Qwen4 35B",
                provider = "nvidia_nim",
                providerLabel = "NVIDIA Key",
                latencyMs = 0,
                live = false,
                supportsVision = false,
                supportsPdf = false,
                thinkingLevels = listOf("off", "low", "medium", "high"),
                badge = "Arabic • Think",
            ),
            PulseModelItem(
                id = "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning",
                label = "Nemotron 3 Omni",
                provider = "nvidia_nim",
                providerLabel = "NVIDIA Key",
                latencyMs = 0,
                live = false,
                supportsVision = true,
                supportsPdf = true,
                thinkingLevels = listOf("off", "low", "medium", "high"),
                badge = "Vision • Think",
            ),
            PulseModelItem(
                id = "gemini-3.5-flash-lite",
                label = "Gemini 3.5 Flash Lite",
                provider = "gemini",
                providerLabel = "Google Key",
                latencyMs = 0,
                live = false,
                supportsVision = true,
                supportsPdf = true,
                thinkingLevels = listOf("off", "low", "medium", "high"),
                badge = "Fast • Vision",
            ),
            PulseModelItem(
                id = "openai/gpt-oss-120b",
                label = "GPT-OSS 120B",
                provider = "groq",
                providerLabel = "Groq Key",
                latencyMs = 0,
                live = false,
                supportsVision = false,
                supportsPdf = false,
                thinkingLevels = listOf("off", "low", "medium", "high"),
                badge = "Ultra Fast",
            ),
        )
        return PulseScanReport(
            liveProviders = 0,
            totalModels = list.size,
            scanMs = 0,
            recommendedProvider = "nvidia_nim",
            recommendedModel = "qwen/qwen4-35b-a3b",
            models = list,
        )
    }

    // =========================================================================
    // Multimodal Attachments (Images / PDF / DOCX / Code / Web URL)
    // =========================================================================

    private fun launchCameraCapture() {
        runCatching {
            val dir = File(cacheDir, "camera").apply { mkdirs() }
            val photoFile = File(dir, "pezo_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", photoFile)
            pendingCameraUri = uri
            takePhotoLauncher.launch(uri)
        }.onFailure { err ->
            pendingCameraUri = null
            Toast.makeText(this, "تعذّر فتح الكاميرا: ${err.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stageUriAttachment(uri: android.net.Uri, kind: String) {
        lifecycleScope.launch {
            val payload = withContext(Dispatchers.IO) {
                runCatching { AttachmentHelper.fromUri(this@MainActivity, uri, kind) }.getOrNull()
            }
            if (payload != null) {
                stageAttachmentPayload(payload)
            } else {
                Toast.makeText(this@MainActivity, "تعذّر قراءة الملف المختار", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showAttachUrlDialog() {
        val dp = resources.displayMetrics.density
        val c = currentThemeColors
        val et = EditText(this).apply {
            hint = "https://example.com/article"
            setTextColor(c.textPrimary)
            setHintTextColor(c.textMuted)
            background = PezoThemeEngine.createRoundedBox(c.surfaceElevated, c.stroke, 10f, dp, 1f)
            isSingleLine = true
            textDirection = View.TEXT_DIRECTION_LTR
            textSize = 14f
            setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (14 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
            addView(et)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("إرفاق رابط ويب للقراءة")
            .setView(box)
            .setPositiveButton("إرفاق") { _, _ ->
                val url = et.text.toString().trim()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    val host = runCatching { java.net.URI(url).host ?: url }.getOrDefault(url)
                    stageAttachmentPayload(
                        ChatAttachmentPayload(
                            kind = "url",
                            name = host,
                            mimeType = "text/html",
                            url = url,
                        ),
                    )
                } else {
                    Toast.makeText(this, "أدخل رابط http أو https صالحاً", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    internal fun renderStagedAttachments() {
        val container = binding.llStagedAttachments
        container.removeAllViews()
        if (stagedAttachments.isEmpty()) {
            binding.attachmentPreviewScroll.visibility = View.GONE
            return
        }
        binding.attachmentPreviewScroll.visibility = View.VISIBLE
        val dp = resources.displayMetrics.density
        val c = currentThemeColors
        for ((index, att) in stagedAttachments.withIndex()) {
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = PezoThemeEngine.createRoundedBox(c.pillBg, c.accent, 14f, dp, 1f)
                setPadding((8 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = (6 * dp).toInt() }
                setOnClickListener {
                    if (index < stagedAttachments.size) {
                        stagedAttachments.removeAt(index)
                        renderStagedAttachments()
                    }
                }
            }

            if (att.kind == "image" && !att.base64Data.isNullOrBlank()) {
                val thumbBmp = AttachmentHelper.decodeThumbnailBitmap(att.base64Data, 96)
                if (thumbBmp != null) {
                    val iv = ImageView(this).apply {
                        setImageBitmap(thumbBmp)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = LinearLayout.LayoutParams((32 * dp).toInt(), (32 * dp).toInt()).apply {
                            marginEnd = (6 * dp).toInt()
                        }
                    }
                    chip.addView(iv)
                }
            }

            val icon = when (att.kind) {
                "image" -> "🖼"
                "document" -> "📄"
                "url" -> "🌐"
                else -> "💻"
            }
            val metaHint = when {
                att.kind == "image" && !att.base64Data.isNullOrBlank() ->
                    " (${(att.base64Data.length * 3 / 4 / 1024).coerceAtLeast(1)}KB)"
                !att.textContent.isNullOrBlank() ->
                    " (${att.textContent.length} حرف)"
                else -> ""
            }
            val labelTv = TextView(this).apply {
                text = "$icon ${att.name}$metaHint  ✕"
                setTextColor(c.accent)
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            chip.addView(labelTv)
            container.addView(chip)
        }
    }

    // =========================================================================
    // Chat History & Archive Drawer
    // =========================================================================

    private fun startNewChatSession() {
        currentSessionId = UUID.randomUUID().toString()
        app.keyStore.setActiveSessionId(currentSessionId)
        stagedAttachments.clear()
        renderStagedAttachments()
        cancelEditMode()
        artifactStore.clear()
        updateArtifactsPill()
        updateContextMeter(0, 0)
        adapter.replaceAll(
            listOf(
                ChatMessageItem(
                    id = UUID.randomUUID().toString(),
                    sender = "بيزو",
                    text = "محادثة جديدة جاهزة بوضع ${currentMode.arLabel} (${currentMode.label}). اسألني أي حاجة أو وجّهني!",
                    isAgent = true,
                    modelMeta = "Pezo Core v0.8.0 • محادثة جديدة",
                    mode = currentMode,
                ),
            ),
        )
    }

    private fun refreshDrawerSessions(query: String = "") {
        lifecycleScope.launch {
            val recent = runCatching { app.api.listSessions(archived = false, query = query) }
                .getOrDefault(emptyList())
            val archived = runCatching { app.api.listSessions(archived = true, query = query) }
                .getOrDefault(emptyList())
            renderDrawerSessions(recent, archived)
        }
    }

    internal fun renderDrawerSessions(
        recent: List<ChatSessionItem>,
        archived: List<ChatSessionItem>,
    ) {
        val dp = resources.displayMetrics.density
        val c = currentThemeColors

        binding.llRecentSessions.removeAllViews()
        if (recent.isEmpty()) {
            binding.llRecentSessions.addView(
                TextView(this).apply {
                    text = "لا توجد محادثات محفوظة بعد"
                    setTextColor(c.textMuted)
                    textSize = 12f
                    setPadding((4 * dp).toInt(), (6 * dp).toInt(), 0, (6 * dp).toInt())
                },
            )
        } else {
            for (s in recent) {
                binding.llRecentSessions.addView(buildSessionRow(s, isArchived = false))
            }
        }

        binding.tvArchiveHeader.text = "المحادثات المؤرشفة (${archived.size})"
        binding.llArchivedSessions.removeAllViews()
        for (s in archived) {
            binding.llArchivedSessions.addView(buildSessionRow(s, isArchived = true))
        }
    }

    private fun formatSessionTimestamp(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return trimmed.replace("T", " ").take(16)
    }

    private fun buildSessionRow(session: ChatSessionItem, isArchived: Boolean): View {
        val dp = resources.displayMetrics.density
        val c = currentThemeColors
        val isCurrent = session.id == currentSessionId
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * dp).toInt(), (7 * dp).toInt(), (6 * dp).toInt(), (7 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 10f * dp
                setColor(if (isCurrent) c.pillBg else c.surfaceElevated)
                setStroke((1 * dp).toInt(), if (isCurrent) c.primary else c.stroke)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (5 * dp).toInt() }
            setOnClickListener {
                openSession(session)
                binding.drawerLayout.closeDrawer(GravityCompat.START)
            }
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(this).apply {
            val prefix = if (session.pinned) "📌 " else ""
            text = "$prefix${session.title}"
            setTextColor(c.textPrimary)
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val stamp = formatSessionTimestamp(session.updatedAt)
        textCol.addView(titleTv)
        if (stamp.isNotEmpty()) {
            textCol.addView(TextView(this).apply {
                text = stamp
                setTextColor(c.textMuted)
                textSize = 9.5f
                maxLines = 1
            })
        }

        val renameBtn = TextView(this).apply {
            text = "✎"
            setTextColor(c.textSecondary)
            textSize = 12.5f
            contentDescription = getString(R.string.action_rename)
            setPadding((5 * dp).toInt(), (2 * dp).toInt(), (5 * dp).toInt(), (2 * dp).toInt())
            setOnClickListener { showRenameSessionDialog(session) }
        }

        val archiveBtn = TextView(this).apply {
            text = if (isArchived) "↩" else "📦"
            textSize = 12.5f
            setPadding((5 * dp).toInt(), (2 * dp).toInt(), (5 * dp).toInt(), (2 * dp).toInt())
            setOnClickListener {
                lifecycleScope.launch {
                    runCatching { app.api.updateSession(session.id, archived = !isArchived) }
                        .onSuccess { refreshDrawerSessions(binding.etSearchChats.text.toString()) }
                }
            }
        }

        val deleteBtn = TextView(this).apply {
            text = "✕"
            setTextColor(0xFFF87171.toInt())
            textSize = 12f
            setPadding((5 * dp).toInt(), (2 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt())
            setOnClickListener {
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("حذف المحادثة")
                    .setMessage("هل تريد حذف «${session.title}» نهائياً؟")
                    .setPositiveButton("حذف") { _, _ ->
                        lifecycleScope.launch {
                            runCatching { app.api.deleteSession(session.id) }
                                .onSuccess {
                                    if (currentSessionId == session.id) startNewChatSession()
                                    refreshDrawerSessions(binding.etSearchChats.text.toString())
                                }
                        }
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
        }

        row.addView(textCol)
        row.addView(renameBtn)
        row.addView(archiveBtn)
        row.addView(deleteBtn)
        return row
    }

    private fun showRenameSessionDialog(session: ChatSessionItem) {
        val dp = resources.displayMetrics.density
        val c = currentThemeColors
        val et = EditText(this).apply {
            setText(session.title)
            setSelection(session.title.length)
            setTextColor(c.textPrimary)
            setHintTextColor(c.textMuted)
            isSingleLine = true
            background = PezoThemeEngine.createRoundedBox(c.surfaceElevated, c.stroke, 10f, dp, 1f)
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (4 * dp).toInt())
            addView(et)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.action_rename))
            .setView(box)
            .setPositiveButton("حفظ") { _, _ ->
                val newTitle = et.text?.toString()?.trim().orEmpty()
                if (newTitle.isNotEmpty()) {
                    lifecycleScope.launch {
                        runCatching { app.api.updateSession(session.id, title = newTitle) }
                            .onSuccess { refreshDrawerSessions(binding.etSearchChats.text.toString()) }
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun openSession(session: ChatSessionItem) {
        currentSessionId = session.id
        app.keyStore.setActiveSessionId(session.id)
        selectMode(PezoMode.fromId(session.mode))
        lifecycleScope.launch {
            runCatching { app.api.getSessionMessages(session.id) }
                .onSuccess { msgs ->
                    val mapped = msgs.map { m ->
                        ChatMessageItem(
                            id = m.id,
                            sender = if (m.role == "user") "You" else "Pezo",
                            text = m.content,
                            isAgent = m.role != "user",
                            thinking = m.thinking,
                            modelMeta = m.modelMeta,
                            attachments = m.attachments,
                            toolsUsed = m.toolsUsed,
                            mode = currentMode,
                        )
                    }
                    artifactStore.clear()
                    mapped.forEach { artifactStore.collectFromMessage(it) }
                    updateArtifactsPill()
                    adapter.replaceAll(mapped)
                    if (mapped.isNotEmpty()) {
                        binding.rvChat.scrollToPosition(mapped.lastIndex)
                    }
                    refreshSessionContextMeter()
                }
        }
    }

    // =========================================================================
    // Health, Active MCPs, Chat Execution, Voice & Safety Gate
    // =========================================================================

    private fun refreshHealthAndActiveMcps() {
        lifecycleScope.launch {
            runCatching { app.api.getHealth() }
                .onSuccess { h ->
                    val provShort = when (app.keyStore.getSelectedProvider().lowercase()) {
                        "nvidia_nim", "nvidia" -> "NVIDIA"
                        "openrouter" -> "OR"
                        "anthropic" -> "Claude"
                        "openai" -> "OpenAI"
                        "groq" -> "Groq"
                        else -> "Gemini"
                    }
                    binding.tvStatus.text = "● v${h.version} • $provShort • ${h.nodes} nodes"
                }
                .onFailure {
                    val cur = binding.tvStatus.text?.toString().orEmpty()
                    if (cur.isBlank() || cur.contains("starting", ignoreCase = true)) {
                        binding.tvStatus.text = "● Starting core…"
                    }
                }

            runCatching { app.api.searchMcpCatalog(pinnedOrEnabledOnly = true, limit = 12) }
                .onSuccess { page -> renderActiveMcpChips(page.items) }
                .onFailure { binding.activeMcpStripScroll.visibility = View.GONE }
        }
    }

    internal fun renderActiveMcpChips(servers: List<McpServerItem>) {
        val group = binding.chipGroupActiveMcps
        group.removeAllViews()
        if (servers.isEmpty()) {
            binding.activeMcpStripScroll.visibility = View.GONE
            return
        }
        binding.activeMcpStripScroll.visibility = View.VISIBLE
        for (srv in servers) {
            val honesty = McpAuthDialogHelper.classify(srv)
            val chip = Chip(this).apply {
                text = srv.title
                isCheckable = true
                if (honesty == McpAuthDialogHelper.HonestyState.OAUTH_UNCONFIGURED) {
                    isChecked = false
                    isEnabled = false
                    alpha = 0.5f
                } else {
                    isChecked = srv.enabled
                }
                chipBackgroundColor = ColorStateList.valueOf(
                    if (srv.enabled) 0xFF221C44.toInt() else 0xFF151824.toInt(),
                )
                setTextColor(0xFFF8FAFC.toInt())
                chipStrokeColor = ColorStateList.valueOf(McpIconResolver.parseAccentColor(srv.accentColor))
                chipStrokeWidth = resources.displayMetrics.density * 1f
                setOnCheckedChangeListener { btn, checked ->
                    if (checked && honesty == McpAuthDialogHelper.HonestyState.NEEDS_TOKEN) {
                        btn.setOnCheckedChangeListener(null)
                        btn.isChecked = false
                        McpAuthDialogHelper.showTokenSetupDialog(this@MainActivity, lifecycleScope, srv) {
                            refreshHealthAndActiveMcps()
                        }
                        return@setOnCheckedChangeListener
                    }
                    btn.isEnabled = false
                    lifecycleScope.launch {
                        runCatching { app.api.toggleMcp(srv.id, checked) }
                            .onSuccess { res ->
                                Toast.makeText(
                                    this@MainActivity,
                                    "${srv.title}: ${if (res.enabled) "● متصل" else "متوقف"}",
                                    Toast.LENGTH_SHORT,
                                ).show()
                                refreshHealthAndActiveMcps()
                            }
                            .onFailure { err ->
                                btn.setOnCheckedChangeListener(null)
                                btn.isChecked = !checked
                                Toast.makeText(
                                    this@MainActivity,
                                    "تعذر التفعيل: ${err.message}",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        btn.isEnabled = true
                    }
                }
            }
            group.addView(chip)
        }
    }

    internal fun setTurnActiveState(active: Boolean) {
        isTurnActive = active
        val c = currentThemeColors
        val dp = resources.displayMetrics.density
        if (active) {
            binding.btnSend.isEnabled = true
            binding.btnSend.setImageResource(R.drawable.ic_stop)
            binding.btnSend.background = PezoThemeEngine.createCircleDrawable(0xFFDC2626.toInt())
            binding.btnSend.imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            binding.btnSend.contentDescription = getString(R.string.action_stop_turn)
            binding.liveStepBar.visibility = View.VISIBLE
            binding.pbLiveStep.visibility = View.VISIBLE
        } else {
            binding.btnSend.isEnabled = true
            binding.btnSend.setImageResource(R.drawable.ic_send)
            binding.btnSend.background = PezoThemeEngine.createCircleDrawable(c.primary)
            binding.btnSend.imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            binding.btnSend.contentDescription = "إرسال"
            binding.liveStepBar.visibility = View.GONE
            binding.llLiveStepHistory.visibility = View.GONE
            liveStepsExpanded = false
            binding.tvLiveStepToggle.text = "▾"
            lastProgressSnapshot = null
        }
        binding.liveStepBar.background = PezoThemeEngine.createRoundedBox(c.surfaceElevated, c.stroke, 12f, dp, 1f)
    }

    private fun toggleLiveStepsExpanded() {
        liveStepsExpanded = !liveStepsExpanded
        binding.tvLiveStepToggle.text = if (liveStepsExpanded) "▴" else "▾"
        binding.llLiveStepHistory.visibility = if (liveStepsExpanded) View.VISIBLE else View.GONE
        lastProgressSnapshot?.let { renderLiveSteps(it) }
    }

    internal fun renderLiveSteps(snapshot: ChatProgressSnapshot) {
        lastProgressSnapshot = snapshot
        val c = currentThemeColors
        binding.liveStepBar.visibility = View.VISIBLE
        binding.tvLiveStepCurrent.text = snapshot.currentStepLabel.ifBlank { "🧠 جاري التفكير وتجهيز الرد…" }
        binding.tvLiveStepCurrent.setTextColor(c.textPrimary)
        binding.pbLiveStep.visibility = if (snapshot.active) View.VISIBLE else View.GONE

        val history = binding.llLiveStepHistory
        history.removeAllViews()
        if (liveStepsExpanded) {
            history.visibility = View.VISIBLE
            for (step in snapshot.steps) {
                val mark = when (step.status) {
                    "done" -> "✅"
                    "cancelled" -> "⏹️"
                    "error" -> "⚠️"
                    else -> "⏳"
                }
                val detail = if (step.detail.isNotBlank()) " — ${step.detail}" else ""
                history.addView(TextView(this).apply {
                    text = "$mark ${step.icon} ${step.labelAr}$detail"
                    setTextColor(if (step.status == "running") c.accent else c.textSecondary)
                    textSize = 11f
                    setPadding(0, (2 * resources.displayMetrics.density).toInt(), 0, (2 * resources.displayMetrics.density).toInt())
                })
            }
        } else {
            history.visibility = View.GONE
        }
    }

    internal fun stopActiveTurn() {
        val tid = activeTurnId
        activeTurnId = null
        stepPollJob?.cancel()
        stepPollJob = null
        activeChatJob?.cancel()
        activeChatJob = null
        runCatching { app.api.abortActiveChat() }
        if (!tid.isNullOrBlank()) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { app.api.cancelChatTurn(tid, currentSessionId) }
            }
        }
        setTurnActiveState(false)
        applyModeUi(currentMode)
        Toast.makeText(this, "⏹️ تم إيقاف الطلب فوراً", Toast.LENGTH_SHORT).show()
    }

    internal fun updateContextMeter(percent: Int, estimatedTokens: Int) {
        val safePct = percent.coerceIn(0, 100)
        val c = currentThemeColors
        binding.tvContextMeter.text = "السياق: $safePct% (~$estimatedTokens توكن)"
        binding.pbContextMeter.progress = safePct
        val barColor = when {
            safePct >= 85 -> 0xFFDC2626.toInt()
            safePct >= 65 -> 0xFFD97706.toInt()
            else -> if (c.isLight) 0xFF059669.toInt() else 0xFF34D399.toInt()
        }
        binding.pbContextMeter.progressTintList = ColorStateList.valueOf(barColor)
    }

    private fun estimateLocalContextUsage() {
        val totalChars = adapter.snapshot().sumOf { it.text.length }
        val estTokens = (totalChars / 4).coerceAtLeast(0)
        val pct = ((estTokens * 100) / MAX_LOCAL_CONTEXT_TOKENS).coerceIn(0, 100)
        updateContextMeter(pct, estTokens)
    }

    private fun refreshSessionContextMeter() {
        if (currentSessionId.isBlank()) {
            estimateLocalContextUsage()
            return
        }
        lifecycleScope.launch {
            runCatching { app.api.getSessionContext(currentSessionId) }
                .onSuccess { stats -> updateContextMeter(stats.usagePercent, stats.estimatedTokens) }
                .onFailure { estimateLocalContextUsage() }
        }
    }

    private fun compressCurrentSession() {
        if (currentSessionId.isBlank()) return
        binding.btnCompressContext.isEnabled = false
        lifecycleScope.launch {
            runCatching { app.api.compressSession(currentSessionId) }
                .onSuccess { res ->
                    val pct = ((res.tokensAfter * 100) / MAX_LOCAL_CONTEXT_TOKENS).coerceIn(0, 100)
                    updateContextMeter(pct, res.tokensAfter)
                    Toast.makeText(
                        this@MainActivity,
                        "🗜️ تم ضغط وتلخيص السياق (${res.compressedMessages} رسالة → ~${res.tokensAfter} توكن)",
                        Toast.LENGTH_LONG,
                    ).show()
                    restoreSessionMessagesIfNeeded()
                }
                .onFailure { err ->
                    estimateLocalContextUsage()
                    Toast.makeText(
                        this@MainActivity,
                        "تعذّر ضغط السياق: ${err.message}",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            binding.btnCompressContext.isEnabled = true
        }
    }

    private fun defaultSlashCommands(): List<SlashCommandItem> = listOf(
        SlashCommandItem("/تلخيص", "تلخيص", "لخّص النص أو آخر محادثة بنقاط واضحة"),
        SlashCommandItem("/بحث", "بحث ويب", "ابحث في الإنترنت عن موضوع محدد"),
        SlashCommandItem("/فحص", "فحص وتحليل", "افحص كوداً أو ملفاً أو مستودعاً بدقة"),
        SlashCommandItem("/فلتر", "فلتر تفكيرك", "نقّي الذاكرة قصيرة المدى وانقل المهم للبعيدة"),
        SlashCommandItem("/مهمة", "تشغيل مهمة", "نفّذ هدفاً خطوة بخطوة في وضع المهام"),
        SlashCommandItem("/ضغط", "ضغط السياق", "لخّص الرسائل القديمة لتوفير التوكنات"),
    )

    private fun refreshSlashCommandsFromCore() {
        lifecycleScope.launch {
            runCatching { app.api.listSlashCommands() }
                .onSuccess { remote ->
                    if (remote.isNotEmpty()) {
                        val merged = LinkedHashMap<String, SlashCommandItem>()
                        defaultSlashCommands().forEach { merged[it.command] = it }
                        remote.forEach { merged[it.command] = it }
                        slashCommands = merged.values.toList()
                    }
                }
        }
    }

    internal fun updateSlashSuggestions(input: String) {
        val trimmed = input.trimStart()
        if (!trimmed.startsWith("/") || trimmed.contains(' ') || trimmed.contains('\n')) {
            binding.slashCommandPopover.visibility = View.GONE
            return
        }
        val query = trimmed.lowercase()
        val matches = slashCommands.filter {
            it.command.lowercase().contains(query) ||
                it.label.lowercase().contains(query) ||
                it.description.lowercase().contains(query)
        }
        if (matches.isEmpty()) {
            binding.slashCommandPopover.visibility = View.GONE
            return
        }
        val container = binding.llSlashCommands
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val c = currentThemeColors
        for (cmd in matches.take(8)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = PezoThemeEngine.createRoundedBox(c.surface, c.stroke, 10f, dp, 0.8f)
                setPadding((10 * dp).toInt(), (7 * dp).toInt(), (10 * dp).toInt(), (7 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (5 * dp).toInt() }
                setOnClickListener {
                    binding.slashCommandPopover.visibility = View.GONE
                    when (cmd.command) {
                        "/ضغط" -> {
                            binding.etPrompt.text.clear()
                            compressCurrentSession()
                        }
                        "/فلتر" -> {
                            binding.etPrompt.text.clear()
                            sendPrompt("فلتر تفكيرك")
                        }
                        else -> {
                            val prefill = "${cmd.command} "
                            binding.etPrompt.setText(prefill)
                            binding.etPrompt.setSelection(prefill.length)
                        }
                    }
                }
            }
            row.addView(TextView(this).apply {
                text = "${cmd.command}  •  ${cmd.label}"
                setTextColor(c.accent)
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            row.addView(TextView(this).apply {
                text = cmd.description
                setTextColor(c.textSecondary)
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            container.addView(row)
        }
        binding.slashCommandPopover.visibility = View.VISIBLE
    }

    private fun sendPrompt(prompt: String, appendUserBubble: Boolean = true) {
        val attachmentsToSend = ArrayList(stagedAttachments)
        val attachmentNames = attachmentsToSend.map { it.name }
        stagedAttachments.clear()
        renderStagedAttachments()

        if (appendUserBubble) {
            appendUserMessage(prompt, attachmentNames)
        }

        val turnId = UUID.randomUUID().toString()
        activeTurnId = turnId
        setTurnActiveState(true)
        renderLiveSteps(
            ChatProgressSnapshot(
                turnId = turnId,
                sessionId = currentSessionId,
                active = true,
                currentStepLabel = "🧠 جاري التفكير وتجهيز الرد…",
            ),
        )

        // Animate Pezo into Thinking expression while awaiting reply!
        binding.ivTopPezoAvatar.setImageResource(PezoMode.PLAN.avatarRes)
        binding.pezoMascotView.setState(PezoMascotView.MascotState.THINKING)
        binding.tvActiveModeBadge.text = "يفكّر بيزو…"

        val provider = app.keyStore.getSelectedProvider()
        val model = app.keyStore.getSelectedModel()
        val thinking = app.keyStore.getThinkingEffort()
        var hadError = false
        var wasCancelled = false

        stepPollJob?.cancel()
        stepPollJob = lifecycleScope.launch {
            while (isActive && activeTurnId == turnId) {
                delay(350L)
                val snap = runCatching { app.api.getChatProgress(turnId, currentSessionId) }.getOrNull()
                if (snap != null && activeTurnId == turnId) {
                    renderLiveSteps(snap)
                }
            }
        }

        activeChatJob?.cancel()
        activeChatJob = lifecycleScope.launch {
            try {
                if (prompt.startsWith("/task ", ignoreCase = true) || prompt.startsWith("/مهمة ", ignoreCase = true)) {
                    val goal = prompt.substringAfter(' ').trim()
                    runCatching { app.api.runTask(goal) }
                        .onSuccess { res ->
                            val reply = buildString {
                                append("🔄 دورة الوكيل المستمرة (${res.stagesCount}/10 مراحل مكتملة):\n")
                                append(res.summary)
                                if (!res.deliverablePath.isNullOrBlank()) {
                                    append("\n\n📄 تم حفظ نتيجة المهمة.")
                                }
                                if (!res.learnedLesson.isNullOrBlank()) {
                                    append("\n🧠 تم التعلم: ").append(res.learnedLesson)
                                }
                                if (!res.nextTaskProposal.isNullOrBlank()) {
                                    append("\n\n➡️ المهمة التالية المقترحة:\n").append(res.nextTaskProposal)
                                }
                            }
                            appendAgentMessage(
                                text = reply,
                                modelMeta = "10-Step Loop • ${res.status}",
                                pendingApprovalId = res.pendingApprovalId,
                                toolsUsed = listOf("10-Step Loop", "Deliverable Saved", "Self-Learned"),
                                mode = currentMode,
                            )
                            estimateLocalContextUsage()
                            refreshHealthAndActiveMcps()
                        }
                        .onFailure { err ->
                            if (err is CancellationException || isCancellationError(err)) {
                                wasCancelled = true
                            } else {
                                hadError = true
                                appendReadableError(err)
                            }
                        }
                } else {
                    runCatching {
                        app.api.chat(
                            message = prompt,
                            provider = provider,
                            model = model,
                            thinking = thinking,
                            sessionId = currentSessionId,
                            mode = currentMode.id,
                            attachments = attachmentsToSend,
                            turnId = turnId,
                        )
                    }
                        .onSuccess { res ->
                            if (res.sessionId.isNotBlank()) {
                                currentSessionId = res.sessionId
                                app.keyStore.setActiveSessionId(res.sessionId)
                            }
                            val meta = buildString {
                                append(res.provider.uppercase())
                                append(" • ")
                                append(ModelPickerBinder.displayModelName(res.model))
                                if (res.fallbackUsed) append(" (auto-healed)")
                                if (res.activeMcpTools > 0) append(" • ${res.activeMcpTools} MCP")
                            }
                            appendAgentMessage(
                                text = res.reply,
                                thinking = res.thinking,
                                modelMeta = meta,
                                toolsUsed = res.toolsUsed,
                                mode = currentMode,
                                generatedImageB64 = res.generatedImageB64,
                                consolidation = res.consolidation,
                                executablePlan = res.executablePlan,
                                codeDiffs = res.codeDiffs,
                                webSources = res.webSources,
                            )
                            if (res.estimatedTokens > 0 || res.contextUsagePercent > 0) {
                                updateContextMeter(res.contextUsagePercent, res.estimatedTokens)
                            } else {
                                estimateLocalContextUsage()
                            }
                            if (!res.learnedRule.isNullOrBlank()) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "✦ تعلّم تلقائياً: ${res.learnedRule}",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                            if (res.uiConfigUpdated) {
                                syncAndApplyUiConfig()
                            }
                            if (res.pendingUiActions.isNotEmpty()) {
                                handlePendingUiActions(res.pendingUiActions)
                            }
                            if (!res.suggestedMode.isNullOrBlank() &&
                                res.suggestedMode != currentMode.id &&
                                res.executablePlan.isNullOrBlank()
                            ) {
                                val suggested = PezoMode.fromId(res.suggestedMode)
                                Toast.makeText(
                                    this@MainActivity,
                                    "💡 اقتراح وضع: ${suggested.arLabel} (${suggested.label})",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            refreshHealthAndActiveMcps()
                            refreshDrawerSessions()
                        }
                        .onFailure { err ->
                            if (err is CancellationException || isCancellationError(err)) {
                                wasCancelled = true
                            } else {
                                hadError = true
                                appendReadableError(err)
                            }
                        }
                }
            } catch (_: CancellationException) {
                wasCancelled = true
            } finally {
                if (activeTurnId == turnId) {
                    activeTurnId = null
                    stepPollJob?.cancel()
                    stepPollJob = null
                    setTurnActiveState(false)
                    if (!hadError || wasCancelled) {
                        applyModeUi(currentMode)
                    } else {
                        binding.tvActiveModeBadge.text = "${currentMode.arLabel} • خطأ"
                        binding.pezoMascotView.setState(PezoMascotView.MascotState.ERROR)
                    }
                }
            }
        }
    }

    private fun isCancellationError(err: Throwable): Boolean {
        val msg = err.message.orEmpty().lowercase()
        return msg.contains("cancelled") || msg.contains("stopped by user") || msg.contains("socket closed")
    }

    private fun appendReadableError(err: Throwable) {
        val raw = err.message ?: "خطأ غير معروف"
        val hint = if (
            raw.contains("No LLM API key", ignoreCase = true) ||
            raw.contains("not configured", ignoreCase = true) ||
            raw.contains("401") ||
            raw.contains("403")
        ) {
            "\n\nاضغط على أيقونة المفتاح (🔑) أعلى الشاشة لإضافة مفتاح NVIDIA أو Gemini أو Groq أو OpenRouter، ثم اضغط على زر الموديل أسفل الشاشة لتشغيل النبضة الحية (↻)."
        } else {
            ""
        }
        binding.pezoMascotView.setState(PezoMascotView.MascotState.ERROR)
        appendAgentMessage(
            text = "⚠️ تعذر إتمام الطلب:\n$raw$hint",
            modelMeta = "تنبيه اتصال / صلاحية",
            mode = currentMode,
        )
    }

    private fun handleApproval(approvalId: String, approve: Boolean) {
        lifecycleScope.launch {
            runCatching { app.api.decideApproval(approvalId, approve) }
                .onSuccess { resumed ->
                    if (approve && resumed != null) {
                        appendAgentMessage(
                            text = "Approved & resumed: ${resumed.summary}",
                            modelMeta = "Safety Gate",
                            pendingApprovalId = resumed.pendingApprovalId,
                            mode = currentMode,
                        )
                    } else if (approve) {
                        appendAgentMessage("Approved action ($approvalId).", modelMeta = "Safety Gate", mode = currentMode)
                    } else {
                        appendAgentMessage("Rejected action ($approvalId).", modelMeta = "Safety Gate", mode = currentMode)
                    }
                    refreshHealthAndActiveMcps()
                }
                .onFailure { err -> appendReadableError(err) }
        }
    }

    private fun startOrToggleVoiceInput() {
        if (isVoiceBarActive) {
            finishVoiceInput(sendImmediately = false)
            return
        }
        val preferred = app.keyStore.getVoiceInputMode()
        val chosenMode = if (preferred == "live_dictation" && !AndroidSpeechTranscriber.isAvailable(this)) {
            Toast.makeText(
                this,
                "الإملاء المباشر غير متاح على الجهاز — تم التحويل تلقائياً لوضع Voice Clip.",
                Toast.LENGTH_SHORT,
            ).show()
            "voice_clip"
        } else {
            preferred
        }

        // Stop any active TTS playback while the user speaks
        voiceController.stopPlayback()
        hideOverlays()

        originalDraft = binding.etPrompt.text?.toString().orEmpty()
        committedDictation = ""
        currentPartialDictation = ""
        activeVoiceMode = chosenMode
        isVoicePaused = false
        isVoiceBarActive = true
        recordingStartMs = System.currentTimeMillis()
        pausedAccumMs = 0L
        pauseStartedMs = 0L

        updateVoiceModeChip()
        binding.liveWaveformView.reset()
        binding.voiceRecordingBar.visibility = View.VISIBLE
        binding.btnRecPauseResume.setImageResource(R.drawable.ic_pause)
        binding.btnMic.setImageResource(R.drawable.ic_stop)
        binding.btnMic.imageTintList = ColorStateList.valueOf(0xFFF87171.toInt())
        binding.tvRecTimer.text = "00:00"
        binding.tvRecStatus.text = if (chosenMode == "live_dictation") "Listening…" else "Recording…"
        binding.tvRecStatus.setTextColor(0xFF2DD4BF.toInt())

        if (chosenMode == "live_dictation") {
            val sid = ++dictationSessionId
            speechTranscriber.startTranscriptionSession(
                scope = lifecycleScope,
                onPartialText = { partial ->
                    if (sid == dictationSessionId && isVoiceBarActive && !isVoicePaused) {
                        currentPartialDictation = partial
                        val combined = composeDraft(originalDraft, committedDictation, currentPartialDictation)
                        binding.etPrompt.setText(combined)
                        binding.etPrompt.setSelection(combined.length)
                    }
                },
                onFinalText = { finalChunk ->
                    if (sid == dictationSessionId && isVoiceBarActive && finalChunk.isNotBlank()) {
                        committedDictation = listOf(committedDictation, finalChunk.trim())
                            .filter { it.isNotBlank() }
                            .joinToString(" ")
                        currentPartialDictation = ""
                        val combined = composeDraft(originalDraft, committedDictation, "")
                        binding.etPrompt.setText(combined)
                        binding.etPrompt.setSelection(combined.length)
                    }
                },
                onError = { message ->
                    if (sid == dictationSessionId) {
                        resetVoiceBarUi()
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                },
            )
            startRecordingJobs(isLiveDictation = true)
        } else {
            runCatching { voiceController.startRecording() }
                .onSuccess {
                    startRecordingJobs(isLiveDictation = false)
                }
                .onFailure { err ->
                    resetVoiceBarUi()
                    Toast.makeText(this, "Mic error: ${err.message}", Toast.LENGTH_LONG).show()
                }
        }
    }

    private fun togglePauseVoiceInput() {
        if (!isVoiceBarActive) return
        if (!isVoicePaused) {
            isVoicePaused = true
            pauseStartedMs = System.currentTimeMillis()
            if (activeVoiceMode == "live_dictation") {
                speechTranscriber.pauseTranscriptionSession()
            } else {
                voiceController.pauseRecording()
            }
            binding.liveWaveformView.setPaused(true)
            binding.btnRecPauseResume.setImageResource(R.drawable.ic_play)
            binding.tvRecStatus.text = "Paused"
            binding.tvRecStatus.setTextColor(0xFFF5B841.toInt())
        } else {
            isVoicePaused = false
            if (pauseStartedMs > 0L) {
                pausedAccumMs += (System.currentTimeMillis() - pauseStartedMs).coerceAtLeast(0L)
                pauseStartedMs = 0L
            }
            if (activeVoiceMode == "live_dictation") {
                speechTranscriber.resumeTranscriptionSession()
            } else {
                voiceController.resumeRecording()
            }
            binding.liveWaveformView.setPaused(false)
            binding.btnRecPauseResume.setImageResource(R.drawable.ic_pause)
            binding.tvRecStatus.text = if (activeVoiceMode == "live_dictation") "Listening…" else "Recording…"
            binding.tvRecStatus.setTextColor(0xFF2DD4BF.toInt())
        }
    }

    private fun cancelVoiceInput() {
        if (!isVoiceBarActive) return
        dictationSessionId++
        if (activeVoiceMode == "live_dictation") {
            speechTranscriber.cancelTranscriptionSession()
        } else {
            voiceController.cancelRecording()
        }
        binding.etPrompt.setText(originalDraft)
        binding.etPrompt.setSelection(originalDraft.length)
        resetVoiceBarUi()
    }

    private fun finishVoiceInput(sendImmediately: Boolean) {
        if (!isVoiceBarActive) return
        if (activeVoiceMode == "live_dictation") {
            val finishSid = ++dictationSessionId
            val baseSnapshot = originalDraft
            val committedSnapshot = committedDictation
            val partialSnapshot = currentPartialDictation
            resetVoiceBarUi()
            speechTranscriber.stopTranscriptionSession { trailing ->
                if (finishSid == dictationSessionId) {
                    val tail = trailing.ifBlank { partialSnapshot }.trim()
                    val finalText = composeDraft(baseSnapshot, committedSnapshot, tail)
                    if (sendImmediately) {
                        if (finalText.isNotBlank() || stagedAttachments.isNotEmpty()) {
                            binding.etPrompt.text.clear()
                            sendPrompt(finalText.ifBlank { "حلل المرفقات دي واديني ملخص واضح." })
                        }
                    } else if (finalText.isNotBlank()) {
                        binding.etPrompt.setText(finalText)
                        binding.etPrompt.setSelection(finalText.length)
                    }
                }
            }
        } else {
            val baseSnapshot = originalDraft
            val audioBytes = voiceController.stopRecordingAndReadBytes()
            resetVoiceBarUi()
            if (audioBytes == null || audioBytes.isEmpty()) {
                Toast.makeText(this, "No audio recorded", Toast.LENGTH_SHORT).show()
                return
            }
            binding.btnMic.isEnabled = false
            binding.tvStatus.text = "● Transcribing voice clip…"
            val langHint = app.keyStore.getDictationLanguage().ifBlank { "ar-EG,en" }
            lifecycleScope.launch {
                runCatching {
                    app.api.transcribeAudio(audioBytes, "audio/mp4", "recording.m4a", langHint)
                }
                    .onSuccess { stt ->
                        val finalText = composeDraft(baseSnapshot, stt.text.trim(), "")
                        if (sendImmediately && (finalText.isNotBlank() || stagedAttachments.isNotEmpty())) {
                            binding.etPrompt.text.clear()
                            sendPrompt(finalText.ifBlank { "حلل المرفقات دي واديني ملخص واضح." })
                        } else if (finalText.isNotBlank()) {
                            binding.etPrompt.setText(finalText)
                            binding.etPrompt.setSelection(finalText.length)
                        }
                        refreshHealthAndActiveMcps()
                    }
                    .onFailure { err ->
                        val msg = err.message.orEmpty()
                        val hint = if (
                            msg.contains("key", ignoreCase = true) ||
                            msg.contains("not configured", ignoreCase = true) ||
                            msg.contains("401") ||
                            msg.contains("403")
                        ) {
                            "\nاضغط مطولاً على الميكروفون وحوّل إلى الإملاء المباشر المجاني (Live Dictation)!"
                        } else {
                            ""
                        }
                        Toast.makeText(this@MainActivity, "STT error: $msg$hint", Toast.LENGTH_LONG).show()
                        refreshHealthAndActiveMcps()
                    }
                binding.btnMic.isEnabled = true
            }
        }
    }

    private fun startRecordingJobs(isLiveDictation: Boolean) {
        stopRecordingJobs()
        recTimerJob = lifecycleScope.launch {
            while (isActive && isVoiceBarActive) {
                val now = System.currentTimeMillis()
                val elapsed = if (isVoicePaused) {
                    (pauseStartedMs - recordingStartMs - pausedAccumMs).coerceAtLeast(0L)
                } else {
                    (now - recordingStartMs - pausedAccumMs).coerceAtLeast(0L)
                }
                val totalSec = elapsed / 1000L
                binding.tvRecTimer.text = String.format("%02d:%02d", totalSec / 60L, totalSec % 60L)
                binding.viewRecDot.alpha = if (isVoicePaused) 0.45f else if ((now / 500L) % 2L == 0L) 1f else 0.35f
                delay(250L)
            }
        }
        ampJob = lifecycleScope.launch {
            if (isLiveDictation) {
                speechTranscriber.latestAmplitude.collect { amp ->
                    if (isVoiceBarActive && !isVoicePaused) {
                        binding.liveWaveformView.pushAmplitude(amp)
                    }
                }
            } else {
                while (isActive && isVoiceBarActive) {
                    if (!isVoicePaused) {
                        binding.liveWaveformView.pushAmplitude(voiceController.currentAmplitude())
                    }
                    delay(60L)
                }
            }
        }
    }

    private fun stopRecordingJobs() {
        recTimerJob?.cancel()
        recTimerJob = null
        ampJob?.cancel()
        ampJob = null
    }

    private fun resetVoiceBarUi() {
        stopRecordingJobs()
        isVoiceBarActive = false
        isVoicePaused = false
        committedDictation = ""
        currentPartialDictation = ""
        binding.voiceRecordingBar.visibility = View.GONE
        binding.liveWaveformView.reset()
        binding.btnRecPauseResume.setImageResource(R.drawable.ic_pause)
        binding.btnMic.setImageResource(R.drawable.ic_mic)
        binding.btnMic.imageTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.pezo_text_primary))
    }

    private fun composeDraft(base: String, committed: String, partial: String): String =
        listOf(base.trim(), committed.trim(), partial.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")

    private fun updateVoiceModeChip() {
        val modeLabel = if (activeVoiceMode == "live_dictation") "Live" else "Clip"
        val langLabel = when (val lang = app.keyStore.getDictationLanguage()) {
            "" -> "Auto"
            else -> lang
        }
        binding.btnVoiceModeChip.text = "$modeLabel • $langLabel"
    }

    private fun showVoiceModeAndLanguageDialog() {
        val options = arrayOf(
            "إملاء مباشر مجاني (Live Dictation • بدون مفاتيح)",
            "تسجيل مقطع صوتي (Voice Clip • Gemini / Groq STT)",
            "اللغة: مصري (ar-EG)",
            "اللغة: عربي (ar)",
            "Language: English (en-US)",
            "اللغة: تلقائي (System Auto)",
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("إعدادات الإدخال الصوتي واللغة")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> app.keyStore.setVoiceInputMode("live_dictation")
                    1 -> app.keyStore.setVoiceInputMode("voice_clip")
                    2 -> app.keyStore.setDictationLanguage("ar-EG")
                    3 -> app.keyStore.setDictationLanguage("ar")
                    4 -> app.keyStore.setDictationLanguage("en-US")
                    5 -> app.keyStore.setDictationLanguage("")
                }
                if (isVoiceBarActive && which >= 2) {
                    updateVoiceModeChip()
                }
                Toast.makeText(
                    this,
                    "تم الحفظ: ${options[which]}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun setupAudioPlayerBar() {
        binding.btnAudioPlayPause.setOnClickListener {
            voiceController.togglePauseResume()
        }
        binding.btnAudioStop.setOnClickListener {
            voiceController.stopPlayback()
        }
        binding.btnAudioVoicePicker.setOnClickListener {
            showVoicePickerDialog()
        }
        val speeds = listOf(0.85f, 1.0f, 1.25f, 1.5f)
        binding.btnAudioSpeed.setOnClickListener {
            val cur = voiceController.playbackState.value.speed
            val idx = speeds.indexOfFirst { kotlin.math.abs(it - cur) < 0.05f }
            val next = speeds[(idx + 1) % speeds.size]
            voiceController.setPlaybackSpeed(next)
        }
        binding.seekAudioProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) voiceController.seekTo(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        lifecycleScope.launch {
            voiceController.playbackState.collect { st ->
                when (st.phase) {
                    TtsPhase.IDLE -> {
                        binding.audioPlayerBar.visibility = View.GONE
                        adapter.setTtsState(null, loading = false)
                        if (!isTurnActive) {
                            binding.pezoMascotView.setState(PezoMascotView.MascotState.IDLE)
                        }
                    }
                    TtsPhase.LOADING -> {
                        binding.audioPlayerBar.visibility = View.VISIBLE
                        binding.pbAudioBarLoading.visibility = View.VISIBLE
                        binding.btnAudioPlayPause.visibility = View.GONE
                        binding.tvAudioNowPlaying.text = getString(R.string.audio_loading)
                        binding.btnAudioVoicePicker.text = PezoVoiceCatalog.labelFor(st.voiceId, LocaleHelper.isArabic(this@MainActivity)).substringBefore(" ")
                        binding.seekAudioProgress.isEnabled = false
                        binding.tvAudioElapsed.text = "0:00"
                        binding.tvAudioDuration.text = "0:00"
                        binding.pezoMascotView.setState(PezoMascotView.MascotState.SPEAKING)
                        adapter.setTtsState(st.messageId, loading = true)
                    }
                    TtsPhase.PLAYING, TtsPhase.PAUSED -> {
                        val playing = st.phase == TtsPhase.PLAYING
                        binding.audioPlayerBar.visibility = View.VISIBLE
                        binding.pbAudioBarLoading.visibility = View.GONE
                        binding.btnAudioPlayPause.visibility = View.VISIBLE
                        binding.btnAudioPlayPause.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
                        binding.tvAudioNowPlaying.text = st.title.ifBlank { "رد بيزو الصوتي" }
                        binding.btnAudioVoicePicker.text = PezoVoiceCatalog.labelFor(st.voiceId, LocaleHelper.isArabic(this@MainActivity)).substringBefore(" ")
                        binding.btnAudioSpeed.text = String.format(Locale.US, "%.2gx", st.speed)
                        binding.tvAudioElapsed.text = VoiceController.formatDuration(st.positionMs)
                        binding.tvAudioDuration.text = VoiceController.formatDuration(st.durationMs)
                        val maxDur = st.durationMs.coerceAtLeast(1)
                        binding.seekAudioProgress.max = maxDur
                        binding.seekAudioProgress.progress = st.positionMs.coerceIn(0, maxDur)
                        binding.seekAudioProgress.isEnabled = st.durationMs > 0
                        binding.pezoMascotView.setState(
                            if (playing) PezoMascotView.MascotState.SPEAKING else PezoMascotView.MascotState.IDLE,
                        )
                        adapter.setTtsState(st.messageId, loading = false)
                    }
                }
            }
        }
    }

    private fun showVoicePickerDialog() {
        val isAr = LocaleHelper.isArabic(this)
        val voices = PezoVoiceCatalog.VOICES
        val labels = voices.map { if (isAr) it.labelAr else it.labelEn }.toTypedArray()
        val current = app.keyStore.getDefaultVoice()
        val checkedIdx = voices.indexOfFirst { it.id.equals(current, ignoreCase = true) }.coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.voice_picker_title))
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = voices[which]
                app.keyStore.setDefaultVoice(chosen.id)
                binding.btnAudioVoicePicker.text = (if (isAr) chosen.labelAr else chosen.labelEn).substringBefore(" ")
                lifecycleScope.launch {
                    runCatching { app.api.updateUiConfig(defaultVoice = chosen.id) }
                }
                Toast.makeText(this, "تم اختيار الصوت: ${if (isAr) chosen.labelAr else chosen.labelEn}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private suspend fun syncCustomProvidersToCore() {
        runCatching {
            val raw = app.keyStore.getCustomProvidersJson()
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val models = ArrayList<String>()
                o.optJSONArray("model_ids")?.let { ma ->
                    for (j in 0 until ma.length()) models.add(ma.optString(j))
                }
                val item = CustomProviderItem(
                    id = o.optString("id", ""),
                    label = o.optString("label", ""),
                    baseUrl = o.optString("base_url", ""),
                    apiKey = o.optString("api_key", ""),
                    modelIds = models,
                    enabled = o.optBoolean("enabled", true),
                )
                if (item.label.isNotBlank() && item.baseUrl.isNotBlank()) {
                    runCatching { app.api.saveCustomProvider(item) }
                }
            }
        }
    }

    private fun speakReply(msg: ChatMessageItem) {
        val st = voiceController.playbackState.value
        if (voiceController.playingMessageId == msg.id && st.phase != TtsPhase.IDLE) {
            voiceController.stopPlayback()
            return
        }
        val voice = app.keyStore.getDefaultVoice()
        val title = VoiceController.cleanForSpeech(msg.text).take(40)
        voiceController.markLoading(msg.id, title, voice)
        lifecycleScope.launch {
            runCatching { app.api.synthesizeSpeech(msg.text, voice) }
                .onSuccess { audio ->
                    voiceController.playAudioBytes(
                        messageId = msg.id,
                        bytes = audio.bytes,
                        contentType = audio.contentType,
                        fallbackText = msg.text,
                        voiceId = voice,
                        title = title,
                    )
                }
                .onFailure {
                    voiceController.speakOfflineFallback(msg.id, msg.text, voice, title)
                }
        }
    }

    private fun appendUserMessage(text: String, attachments: List<String> = emptyList()) {
        adapter.append(
            ChatMessageItem(
                id = UUID.randomUUID().toString(),
                sender = "You",
                text = text,
                isAgent = false,
                attachments = attachments,
            ),
        )
        binding.rvChat.scrollToPosition(adapter.itemCount - 1)
    }

    private fun appendAgentMessage(
        text: String,
        thinking: String? = null,
        modelMeta: String? = null,
        pendingApprovalId: String? = null,
        toolsUsed: List<String> = emptyList(),
        mode: PezoMode = currentMode,
        generatedImageB64: String? = null,
        consolidation: ConsolidationReportItem? = null,
        executablePlan: String? = null,
        codeDiffs: List<SelfFileDiffItem> = emptyList(),
        webSources: List<WebSearchItem> = emptyList(),
    ) {
        val msg = ChatMessageItem(
            id = UUID.randomUUID().toString(),
            sender = "بيزو",
            text = text,
            isAgent = true,
            thinking = thinking,
            modelMeta = modelMeta,
            pendingApprovalId = pendingApprovalId,
            toolsUsed = toolsUsed,
            mode = mode,
            generatedImageB64 = generatedImageB64,
            consolidation = consolidation,
            executablePlan = executablePlan,
            docArtifact = SessionArtifactStore.detectDocArtifact(text),
            codeDiffs = codeDiffs,
            webSources = webSources,
        )
        if (artifactStore.collectFromMessage(msg) > 0) {
            updateArtifactsPill()
        }
        adapter.append(msg)
        binding.rvChat.scrollToPosition(adapter.itemCount - 1)
    }

    // =========================================================================
    // Layer-1 Live In-App Self-Control (Zero Rebuild) + STM Undo + Plan Handoff
    // =========================================================================

    private fun syncAndApplyUiConfig() {
        lifecycleScope.launch {
            runCatching { app.api.getUiConfig() }
                .onSuccess { cfg -> applyUiConfig(cfg) }
        }
    }

    internal fun applyUiConfig(cfg: UiConfigItem) {
        PezoThemeEngine.cacheConfig(app.keyStore, cfg)
        val c = PezoThemeEngine.resolve(cfg, PezoThemeEngine.isSystemNightMode(this))
        currentThemeColors = c
        val dp = resources.displayMetrics.density

        PezoThemeEngine.applySystemBarAppearance(this, c.isLight)
        binding.drawerLayout.setBackgroundColor(c.bg)
        binding.rootChat.setBackgroundColor(c.bg)
        binding.topBarContainer.setBackgroundColor(c.surface)
        binding.tvTopTitle.setTextColor(c.textPrimary)
        binding.tvStatus.setTextColor(c.textSecondary)
        binding.tvActiveModeBadge.background = PezoThemeEngine.createRoundedBox(c.pillBg, c.accent, 10f, dp, 0.8f)
        binding.tvActiveModeBadge.setTextColor(c.accent)
        binding.btnArtifactsPill.background = PezoThemeEngine.createRoundedBox(c.pillBg, c.accent, 14f, dp, 1f)
        binding.btnArtifactsPill.setTextColor(c.accent)

        binding.btnOpenDrawer.background = PezoThemeEngine.createCircleDrawable(c.iconCircleBg)
        binding.btnOpenDrawer.imageTintList = ColorStateList.valueOf(c.textPrimary)
        binding.btnOpenBrain.background = PezoThemeEngine.createCircleDrawable(c.iconCircleBg)
        binding.btnOpenBrain.imageTintList = ColorStateList.valueOf(c.primary)
        binding.btnApiKeys.background = PezoThemeEngine.createCircleDrawable(c.iconCircleBg)

        binding.pezoMascotView.visibility = if (c.showMascot) View.VISIBLE else View.GONE
        binding.pezoMascotView.setAccentColor(c.accent)
        binding.pezoMascotView.setLightBackdrop(c.isLight)

        binding.activeMcpStripScroll.setBackgroundColor(c.surface)
        binding.composerContainer.setBackgroundColor(c.bg)
        binding.composerCard.background = PezoThemeEngine.createRoundedBox(c.surfaceElevated, c.stroke, 24f, dp, 1.2f)
        binding.llModeSwitcherBar.background = PezoThemeEngine.createRoundedBox(c.surface, c.stroke, 14f, dp, 1f)
        binding.audioPlayerBar.background = PezoThemeEngine.createRoundedBox(c.surface, c.stroke, 16f, dp, 1f)
        binding.tvAudioNowPlaying.setTextColor(c.textPrimary)
        binding.tvAudioElapsed.setTextColor(c.textSecondary)
        binding.tvAudioDuration.setTextColor(c.textSecondary)

        val amberColor = if (c.isLight) android.graphics.Color.parseColor("#B45309") else android.graphics.Color.parseColor("#F5B841")
        val amberSoftBg = if (c.isLight) android.graphics.Color.parseColor("#FEF3C7") else android.graphics.Color.parseColor("#2A2210")
        binding.btnBottomModelPill.background = PezoThemeEngine.createRoundedBox(c.pillBg, c.accent, 12f, dp, 0.9f)
        binding.btnBottomModelPill.setTextColor(c.accent)
        binding.btnBottomDifficultyPill.background = PezoThemeEngine.createRoundedBox(amberSoftBg, amberColor, 12f, dp, 0.9f)
        binding.btnBottomDifficultyPill.setTextColor(amberColor)
        binding.btnToolsDrawer.background = PezoThemeEngine.createRoundedBox(c.iconCircleBg, c.stroke, 12f, dp, 0.8f)
        binding.btnToolsDrawer.setTextColor(c.textSecondary)
        binding.btnQuickCliManager.background = PezoThemeEngine.createRoundedBox(c.iconCircleBg, c.stroke, 12f, dp, 0.8f)
        binding.btnQuickCliManager.setTextColor(amberColor)
        binding.btnQuickAppearance.background = PezoThemeEngine.createRoundedBox(c.iconCircleBg, c.stroke, 12f, dp, 0.8f)
        binding.btnQuickAppearance.setTextColor(c.primary)

        binding.risingModelPopover.background = PezoThemeEngine.createRoundedBox(c.surfaceElevated, c.stroke, 16f, dp, 1.2f)
        binding.slashCommandPopover.background = PezoThemeEngine.createRoundedBox(c.surfaceElevated, c.stroke, 16f, dp, 1.2f)
        binding.tvSlashHeader.setTextColor(c.accent)
        binding.attachTray.background = PezoThemeEngine.createRoundedBox(c.surfaceElevated, c.stroke, 16f, dp, 1.2f)
        binding.liveStepBar.background = PezoThemeEngine.createRoundedBox(c.surfaceElevated, c.stroke, 12f, dp, 1f)
        binding.tvLiveStepCurrent.setTextColor(c.textPrimary)
        binding.tvLiveStepToggle.setTextColor(c.textSecondary)
        binding.tvContextMeter.setTextColor(c.textSecondary)
        binding.btnCompressContext.background = PezoThemeEngine.createRoundedBox(c.pillBg, c.accent, 10f, dp, 0.8f)
        binding.btnCompressContext.setTextColor(c.accent)
        binding.llEditingBanner.background = PezoThemeEngine.createRoundedBox(c.pillBg, c.accent, 10f, dp, 1f)

        binding.btnAttachToggle.background = PezoThemeEngine.createCircleDrawable(c.iconCircleBg)
        binding.btnAttachToggle.imageTintList = ColorStateList.valueOf(c.textPrimary)
        binding.btnMic.background = PezoThemeEngine.createCircleDrawable(c.iconCircleBg)
        binding.btnMic.imageTintList = ColorStateList.valueOf(c.textPrimary)
        if (isTurnActive) {
            binding.btnSend.background = PezoThemeEngine.createCircleDrawable(0xFFDC2626.toInt())
            binding.btnSend.setImageResource(R.drawable.ic_stop)
        } else {
            binding.btnSend.background = PezoThemeEngine.createCircleDrawable(c.primary)
            binding.btnSend.setImageResource(R.drawable.ic_send)
        }
        binding.fabScrollBottom.background = PezoThemeEngine.createCircleDrawable(c.primary, c.stroke, (1 * dp).toInt())

        binding.etPrompt.setTextColor(c.textPrimary)
        binding.etPrompt.setHintTextColor(c.textMuted)
        binding.etPrompt.textSize = 15f * c.fontScale

        binding.drawerPanel.setBackgroundColor(c.surface)
        binding.tvDrawerTitle.setTextColor(c.textPrimary)
        binding.tvDrawerModeDesc.setTextColor(c.accent)
        binding.btnNewChat.backgroundTintList = ColorStateList.valueOf(c.primary)
        binding.btnNewChat.setTextColor(android.graphics.Color.WHITE)
        binding.etSearchChats.background = PezoThemeEngine.createRoundedBox(c.bg, c.stroke, 10f, dp, 1f)
        binding.etSearchChats.setTextColor(c.textPrimary)
        binding.etSearchChats.setHintTextColor(c.textMuted)
        binding.tvArchiveHeader.setTextColor(c.textSecondary)
        binding.tvNavCliManager.setTextColor(amberColor)
        tintDrawerRowText(binding.navScheduledTasks, c.accent)
        tintDrawerRowText(binding.navAppearance, c.primary)
        listOf(
            binding.navBrain,
            binding.navSkills,
            binding.navSelfDev,
            binding.navTerminal,
            binding.navBrowser,
            binding.navMcpStore,
            binding.navApiKeys,
        ).forEach { tintDrawerRowText(it, c.textPrimary) }

        binding.llModeSwitcherBar.visibility = if (cfg.showModeBar) View.VISIBLE else View.GONE
        if (!cfg.showMcpStrip) {
            binding.activeMcpStripScroll.visibility = View.GONE
        }

        adapter.applyTheme(c)
        applyModeUi(currentMode)
        renderDrawerModePills()
    }

    private fun tintDrawerRowText(row: LinearLayout, color: Int) {
        for (i in 0 until row.childCount) {
            (row.getChildAt(i) as? TextView)?.setTextColor(color)
        }
    }

    private fun handlePendingUiActions(actions: List<UiNavigationActionItem>) {
        for (act in actions) {
            when (act.target.lowercase()) {
                "scheduled_tasks", "schedule" ->
                    startActivity(Intent(this, ScheduledTasksActivity::class.java))
                "appearance", "theme", "studio" ->
                    startActivity(Intent(this, AppearanceStudioActivity::class.java))
                "api_keys", "keys", "providers" ->
                    startActivity(Intent(this, ApiKeysSettingsActivity::class.java))
                "brain", "neural_brain", "ltm" -> {
                    val tab = when (act.tab?.lowercase()) {
                        "stm", "short_term" -> NeuralBrainActivity.TAB_STM
                        "skills" -> NeuralBrainActivity.TAB_SKILLS
                        "self_dev" -> NeuralBrainActivity.TAB_SELF_DEV
                        "learning" -> NeuralBrainActivity.TAB_LEARNING
                        else -> NeuralBrainActivity.TAB_GRAPH
                    }
                    startActivity(
                        Intent(this, NeuralBrainActivity::class.java)
                            .putExtra(NeuralBrainActivity.EXTRA_INITIAL_TAB, tab),
                    )
                }
                "stm", "short_term_memory" ->
                    startActivity(
                        Intent(this, NeuralBrainActivity::class.java)
                            .putExtra(NeuralBrainActivity.EXTRA_INITIAL_TAB, NeuralBrainActivity.TAB_STM),
                    )
                "skills" ->
                    startActivity(
                        Intent(this, NeuralBrainActivity::class.java)
                            .putExtra(NeuralBrainActivity.EXTRA_INITIAL_TAB, NeuralBrainActivity.TAB_SKILLS),
                    )
                "self_dev", "self_evolve" ->
                    startActivity(
                        Intent(this, NeuralBrainActivity::class.java)
                            .putExtra(NeuralBrainActivity.EXTRA_INITIAL_TAB, NeuralBrainActivity.TAB_SELF_DEV),
                    )
                "mcp", "mcp_store" ->
                    startActivity(Intent(this, McpSettingsActivity::class.java))
                "terminal", "ssh" ->
                    startActivity(Intent(this, TerminalActivity::class.java))
                "cli_manager", "opencode", "agy" ->
                    startActivity(
                        Intent(this, TerminalActivity::class.java)
                            .putExtra(TerminalActivity.EXTRA_INITIAL_TAB, TerminalActivity.TAB_CLI),
                    )
                "browser", "shared_browser" ->
                    startActivity(Intent(this, BrowserActivity::class.java))
                "model_picker" -> toggleRisingModelPopover()
                "chat", "learn", "plan", "tasks" -> selectMode(PezoMode.fromId(act.target))
            }
        }
    }

    private fun handleUndoConsolidation(batchId: String) {
        lifecycleScope.launch {
            runCatching { app.api.undoConsolidation(batchId) }
                .onSuccess { restored ->
                    Toast.makeText(
                        this@MainActivity,
                        "↩️ تم التراجع عن الفلترة — استرجاع $restored عناصر للذاكرة قصيرة المدى",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                .onFailure { err ->
                    Toast.makeText(
                        this@MainActivity,
                        "فشل التراجع: ${err.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
        }
    }

    private fun executePlanInTasks(planText: String) {
        selectMode(PezoMode.TASKS)
        Toast.makeText(this, "⚡ تم التحويل لوضع المهام — جاري التنفيذ", Toast.LENGTH_SHORT).show()
        val trimmed = if (planText.length > 1600) planText.take(1600) + "\n…" else planText
        sendPrompt("نفّذ الخطة التالية خطوة بخطوة في وضع المهام:\n\n$trimmed")
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
