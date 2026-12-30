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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.api.ChatAttachmentPayload
import com.pezo.agent.api.ChatSessionItem
import com.pezo.agent.api.McpServerItem
import com.pezo.agent.api.PulseModelItem
import com.pezo.agent.api.PulseScanReport
import com.pezo.agent.databinding.ActivityMainBinding
import com.pezo.agent.service.PezoForegroundService
import com.pezo.agent.voice.VoiceController
import com.pezo.agent.worker.PezoCheckpointWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class MainActivity : AppCompatActivity() {

    internal lateinit var binding: ActivityMainBinding
    internal lateinit var adapter: ChatAdapter
    private lateinit var voiceController: VoiceController

    private val app get() = application as PezoApp

    private var currentMode: PezoMode = PezoMode.CHAT
    private var currentSessionId: String = ""
    private var archiveExpanded: Boolean = false
    private var sessionSearchJob: Job? = null

    private var lastPulseReport: PulseScanReport? = null
    private val stagedAttachments = ArrayList<ChatAttachmentPayload>()

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                toggleVoiceRecording()
            } else {
                Toast.makeText(
                    this,
                    "Microphone permission is required for voice input",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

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

        // CRITICAL: prevent status bar & navigation bar / IME overlap on main screen AND drawer
        applySafeSystemBarInsets(
            binding.topBarContainer,
            binding.composerContainer,
            binding.drawerPanel,
        )

        voiceController = VoiceController(this)
        currentMode = PezoMode.fromId(app.keyStore.getSelectedMode())

        // Always keep ONE persistent session ID per conversation across retries & app restarts!
        currentSessionId = app.keyStore.getActiveSessionId() ?: UUID.randomUUID().toString().also {
            app.keyStore.setActiveSessionId(it)
        }

        setupChatList()
        setupClickListeners()
        applyModeUi(currentMode)
        renderDrawerModePills()
        refreshBottomModelPills()
        requestNotificationPermissionIfNeeded()

        // Background survival (Foreground Service + 15-min WorkManager checkpoint sync)
        runCatching {
            PezoForegroundService.start(this)
            PezoCheckpointWorker.schedulePeriodic(this)
        }

        showWelcomeOrRestoreSession()
    }

    override fun onResume() {
        super.onResume()
        refreshBottomModelPills()
        refreshHealthAndActiveMcps()
        refreshDrawerSessions()
    }

    override fun onDestroy() {
        voiceController.release()
        super.onDestroy()
    }

    private fun showWelcomeOrRestoreSession() {
        appendAgentMessage(
            text = "أهلاً! أنا Pezo v0.6.\n• اضغط على الموديل أسفل الشاشة لتشغيل النبضة الحية (Live Pulse) واكتشاف الموديلات الشغالة فعلياً داخل مفاتيحك.\n• كل رسائل المحادثة بتتسجل في دردشة واحدة، وتقدر تشغّل الدورة المستمرة (10 خطوات) بأمر `/task` أو من الذاكرة العصبية.",
            modelMeta = "Pezo Core v0.6 • Ready",
            mode = currentMode,
        )
        // If currentSessionId already has persisted messages in pezo_brain.db, restore them seamlessly!
        lifecycleScope.launch {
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
                adapter.replaceAll(mapped)
                binding.rvChat.scrollToPosition(mapped.lastIndex)
            }
        }
    }

    private fun setupChatList() {
        adapter = ChatAdapter(
            onReadAloud = { msg -> speakReply(msg.text) },
            onApprove = { id -> handleApproval(id, true) },
            onReject = { id -> handleApproval(id, false) },
        )
        binding.rvChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvChat.adapter = adapter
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
            Toast.makeText(this, "Pezo Mode: ${next.label} (${next.arLabel})", Toast.LENGTH_SHORT).show()
        }
        binding.btnOpenBrain.setOnClickListener {
            startActivity(
                Intent(this, NeuralBrainActivity::class.java)
                    .putExtra(NeuralBrainActivity.EXTRA_INITIAL_TAB, NeuralBrainActivity.TAB_GRAPH),
            )
        }
        binding.btnApiKeys.setOnClickListener {
            startActivity(Intent(this, ApiKeysSettingsActivity::class.java))
        }

        // Bottom Composer Tier 1 Pills (Claude Code / Gemini style)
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

        // Multimodal Attach Tray
        binding.btnAttachToggle.setOnClickListener {
            binding.risingModelPopover.visibility = View.GONE
            binding.attachTray.visibility =
                if (binding.attachTray.visibility == View.VISIBLE) View.GONE else View.VISIBLE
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

        // Composer Send & Mic
        binding.btnSend.setOnClickListener {
            val prompt = binding.etPrompt.text.toString().trim()
            if (prompt.isNotEmpty() || stagedAttachments.isNotEmpty()) {
                val finalPrompt = prompt.ifEmpty { "حلل المرفقات دي واديني ملخص واضح." }
                binding.etPrompt.text.clear()
                hideOverlays()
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
                toggleVoiceRecording()
            }
        }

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
        binding.navMcpStore.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, McpSettingsActivity::class.java))
        }
        binding.navApiKeys.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, ApiKeysSettingsActivity::class.java))
        }
    }

    private fun hideOverlays() {
        binding.risingModelPopover.visibility = View.GONE
        binding.attachTray.visibility = View.GONE
    }

    // =========================================================================
    // Pezo Dynamic Mascot & Modes
    // =========================================================================

    private fun selectMode(mode: PezoMode) {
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
        binding.ivTopPezoAvatar.setImageResource(mode.avatarRes)
        binding.ivDrawerPezoAvatar.setImageResource(mode.avatarRes)
        binding.tvActiveModeBadge.text = mode.label
        binding.tvDrawerModeDesc.text = "Mode: ${mode.label} • ${mode.arLabel}"
    }

    private fun renderDrawerModePills() {
        val container = binding.llDrawerModePills
        container.removeAllViews()
        val dp = resources.displayMetrics.density

        for (mode in PezoMode.entries) {
            val active = mode == currentMode
            val accent = McpIconResolver.parseAccentColor(mode.accentHex)
            val pill = TextView(this).apply {
                text = "${mode.label} · ${mode.arLabel}"
                textSize = 11.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFF9CA3B8.toInt())
                setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 16f * dp
                    setColor(if (active) (accent and 0x00FFFFFF) or 0x33000000 else 0xFF151824.toInt())
                    setStroke((1.2f * dp).toInt(), if (active) accent else 0xFF23283D.toInt())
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

        // Auto Smart Pick banner row
        val autoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * dp).toInt(), (9 * dp).toInt(), (10 * dp).toInt(), (9 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(0x227C6AFF)
                setStroke((1 * dp).toInt(), 0xFF7C6AFF.toInt())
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
            setTextColor(0xFFF8FAFC.toInt())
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
                    setColor(if (isSelected) 0xFF1F2438.toInt() else 0xFF131622.toInt())
                    setStroke(
                        (if (isSelected) 1.5f else 1f).let { (it * dp).toInt() },
                        if (isSelected) 0xFF2DD4BF.toInt() else 0xFF23283D.toInt(),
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
                setTextColor(if (isSelected) 0xFF2DD4BF.toInt() else 0xFFF8FAFC.toInt())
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
                setTextColor(0xFF9CA3B8.toInt())
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            leftCol.addView(titleTv)
            leftCol.addView(subTv)

            val rightBadge = TextView(this).apply {
                text = if (item.live && item.latencyMs > 0) "${item.latencyMs}ms" else item.badge.ifBlank { "Ready" }
                setTextColor(if (item.live) 0xFF2DD4BF.toInt() else 0xFFF5B841.toInt())
                textSize = 10.5f
                maxLines = 1
                setTypeface(null, android.graphics.Typeface.BOLD)
                setBackgroundResource(if (item.live) R.drawable.bg_pill_teal else R.drawable.bg_pill_gold)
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
                setTextColor(if (isSelected) 0xFF090A0F.toInt() else 0xFFF5B841.toInt())
                setPadding((10 * dp).toInt(), (7 * dp).toInt(), (10 * dp).toInt(), (7 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 10f * dp
                    setColor(if (isSelected) 0xFFF5B841.toInt() else 0x1CF5B841)
                    setStroke((1 * dp).toInt(), 0x88F5B841.toInt())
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

    private fun stageUriAttachment(uri: android.net.Uri, kind: String) {
        lifecycleScope.launch {
            val payload = withContext(Dispatchers.IO) {
                runCatching { AttachmentHelper.fromUri(this@MainActivity, uri, kind) }.getOrNull()
            }
            if (payload != null) {
                stagedAttachments.add(payload)
                renderStagedAttachments()
            } else {
                Toast.makeText(this@MainActivity, "Could not read selected file", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showAttachUrlDialog() {
        val dp = resources.displayMetrics.density
        val et = EditText(this).apply {
            hint = "https://example.com/article"
            setTextColor(0xFFF8FAFC.toInt())
            setHintTextColor(0xFF666E85.toInt())
            setBackgroundResource(R.drawable.bg_key_input)
            isSingleLine = true
            textSize = 14f
            setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (14 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
            addView(et)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Attach Web URL (Obscura Reader)")
            .setView(box)
            .setPositiveButton("Attach") { _, _ ->
                val url = et.text.toString().trim()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    val host = runCatching { java.net.URI(url).host ?: url }.getOrDefault(url)
                    stagedAttachments.add(
                        ChatAttachmentPayload(
                            kind = "url",
                            name = host,
                            mimeType = "text/html",
                            url = url,
                        ),
                    )
                    renderStagedAttachments()
                } else {
                    Toast.makeText(this, "Enter a valid http/https URL", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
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
        for ((index, att) in stagedAttachments.withIndex()) {
            val icon = when (att.kind) {
                "image" -> "🖼"
                "document" -> "📄"
                "url" -> "🌐"
                else -> "💻"
            }
            val chip = TextView(this).apply {
                text = "$icon ${att.name}  ✕"
                setTextColor(0xFF2DD4BF.toInt())
                textSize = 11.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_pill_teal)
                setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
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
        adapter.replaceAll(
            listOf(
                ChatMessageItem(
                    id = UUID.randomUUID().toString(),
                    sender = "Pezo",
                    text = "محادثة جديدة جاهزة بوضع ${currentMode.label} (${currentMode.arLabel}). اسألني أي حاجة أو أرفق ملفاتك!",
                    isAgent = true,
                    modelMeta = "Pezo Core v0.6 • New Chat",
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

        binding.llRecentSessions.removeAllViews()
        if (recent.isEmpty()) {
            binding.llRecentSessions.addView(
                TextView(this).apply {
                    text = "No conversations yet"
                    setTextColor(0xFF666E85.toInt())
                    textSize = 12f
                    setPadding((4 * dp).toInt(), (6 * dp).toInt(), 0, (6 * dp).toInt())
                },
            )
        } else {
            for (s in recent) {
                binding.llRecentSessions.addView(buildSessionRow(s, isArchived = false))
            }
        }

        binding.tvArchiveHeader.text = "ARCHIVED CHATS (${archived.size})"
        binding.llArchivedSessions.removeAllViews()
        for (s in archived) {
            binding.llArchivedSessions.addView(buildSessionRow(s, isArchived = true))
        }
    }

    private fun buildSessionRow(session: ChatSessionItem, isArchived: Boolean): View {
        val dp = resources.displayMetrics.density
        val isCurrent = session.id == currentSessionId
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 10f * dp
                setColor(if (isCurrent) 0xFF1D2235.toInt() else 0xFF12141D.toInt())
                setStroke((1 * dp).toInt(), if (isCurrent) 0xFF7C6AFF.toInt() else 0xFF1C2030.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (6 * dp).toInt() }
            setOnClickListener {
                openSession(session)
                binding.drawerLayout.closeDrawer(GravityCompat.START)
            }
        }

        val titleTv = TextView(this).apply {
            val prefix = if (session.pinned) "📌 " else ""
            text = "$prefix${session.title}"
            setTextColor(if (isCurrent) 0xFFF8FAFC.toInt() else 0xFFD0D6E8.toInt())
            textSize = 12.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val archiveBtn = TextView(this).apply {
            text = if (isArchived) "↩" else "📦"
            textSize = 13f
            setPadding((6 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (2 * dp).toInt())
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
            setPadding((6 * dp).toInt(), (2 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt())
            setOnClickListener {
                lifecycleScope.launch {
                    runCatching { app.api.deleteSession(session.id) }
                        .onSuccess {
                            if (currentSessionId == session.id) startNewChatSession()
                            refreshDrawerSessions(binding.etSearchChats.text.toString())
                        }
                }
            }
        }

        row.addView(titleTv)
        row.addView(archiveBtn)
        row.addView(deleteBtn)
        return row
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
                    adapter.replaceAll(mapped)
                    if (mapped.isNotEmpty()) {
                        binding.rvChat.scrollToPosition(mapped.lastIndex)
                    }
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
                    binding.tvStatus.text = "● Starting core…"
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
            val chip = Chip(this).apply {
                text = srv.title
                isCheckable = true
                isChecked = srv.enabled
                chipBackgroundColor = ColorStateList.valueOf(
                    if (srv.enabled) 0xFF221C44.toInt() else 0xFF151824.toInt(),
                )
                setTextColor(0xFFF8FAFC.toInt())
                chipStrokeColor = ColorStateList.valueOf(McpIconResolver.parseAccentColor(srv.accentColor))
                chipStrokeWidth = resources.displayMetrics.density * 1f
                setOnCheckedChangeListener { btn, checked ->
                    btn.isEnabled = false
                    lifecycleScope.launch {
                        runCatching { app.api.toggleMcp(srv.id, checked) }
                            .onSuccess { res ->
                                Toast.makeText(
                                    this@MainActivity,
                                    "${srv.title}: ${if (res.enabled) "ON" else "OFF"}",
                                    Toast.LENGTH_SHORT,
                                ).show()
                                refreshHealthAndActiveMcps()
                            }
                            .onFailure { err ->
                                btn.setOnCheckedChangeListener(null)
                                btn.isChecked = !checked
                                Toast.makeText(
                                    this@MainActivity,
                                    "Toggle failed: ${err.message}",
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

    private fun sendPrompt(prompt: String) {
        val attachmentsToSend = ArrayList(stagedAttachments)
        val attachmentNames = attachmentsToSend.map { it.name }
        stagedAttachments.clear()
        renderStagedAttachments()

        appendUserMessage(prompt, attachmentNames)
        binding.btnSend.isEnabled = false

        // Animate Pezo into Thinking expression while awaiting reply!
        binding.ivTopPezoAvatar.setImageResource(PezoMode.THINKING.avatarRes)
        binding.tvActiveModeBadge.text = "Thinking…"

        val provider = app.keyStore.getSelectedProvider()
        val model = app.keyStore.getSelectedModel()
        val thinking = app.keyStore.getThinkingEffort()

        lifecycleScope.launch {
            if (prompt.startsWith("/task ", ignoreCase = true)) {
                val goal = prompt.removePrefix("/task ").trim()
                runCatching { app.api.runTask(goal) }
                    .onSuccess { res ->
                        val reply = buildString {
                            append("🔄 دورة الوكيل المستمرة (${res.stagesCount}/10 مراحل مكتملة):\n")
                            append(res.summary)
                            if (!res.deliverablePath.isNullOrBlank()) {
                                append("\n\n📁 ملف النتيجة (المرحلة 7): ").append(res.deliverablePath)
                            }
                            if (!res.learnedLesson.isNullOrBlank()) {
                                append("\n🧠 تم التعلم (المرحلة 8): ").append(res.learnedLesson)
                            }
                            if (!res.nextTaskProposal.isNullOrBlank()) {
                                append("\n\n➡️ المهمة التالية المقترحة (المرحلة 10):\n").append(res.nextTaskProposal)
                            }
                        }
                        appendAgentMessage(
                            text = reply,
                            modelMeta = "10-Step Loop • ${res.status}",
                            pendingApprovalId = res.pendingApprovalId,
                            toolsUsed = listOf("10-Step Loop", "Deliverable Saved", "Self-Learned"),
                            mode = currentMode,
                        )
                        refreshHealthAndActiveMcps()
                    }
                    .onFailure { err -> appendReadableError(err) }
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
                        )
                        if (!res.learnedRule.isNullOrBlank()) {
                            Toast.makeText(
                                this@MainActivity,
                                "✦ Auto-learned: ${res.learnedRule}",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        refreshHealthAndActiveMcps()
                        refreshDrawerSessions()
                    }
                    .onFailure { err -> appendReadableError(err) }
            }
            applyModeUi(currentMode)
            binding.btnSend.isEnabled = true
        }
    }

    private fun appendReadableError(err: Throwable) {
        val raw = err.message ?: "Unknown error"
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
        appendAgentMessage(
            text = "⚠️ تعذر إتمام الطلب:\n$raw$hint",
            modelMeta = "Connection / Auth Notice",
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

    private fun toggleVoiceRecording() {
        if (!voiceController.isRecording) {
            runCatching { voiceController.startRecording() }
                .onSuccess {
                    binding.btnMic.setImageResource(R.drawable.ic_stop)
                    binding.btnMic.imageTintList = ColorStateList.valueOf(0xFFF87171.toInt())
                    Toast.makeText(
                        this,
                        "Listening (عربي / English)… tap Stop when done",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                .onFailure { err ->
                    Toast.makeText(this, "Mic error: ${err.message}", Toast.LENGTH_LONG).show()
                }
        } else {
            binding.btnMic.setImageResource(R.drawable.ic_mic)
            binding.btnMic.imageTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.pezo_text_primary))
            val audioBytes = voiceController.stopRecordingAndReadBytes()
            if (audioBytes == null || audioBytes.isEmpty()) {
                Toast.makeText(this, "No audio recorded", Toast.LENGTH_SHORT).show()
                return
            }
            binding.btnMic.isEnabled = false
            lifecycleScope.launch {
                runCatching { app.api.transcribeAudio(audioBytes, "audio/mp4", "recording.m4a") }
                    .onSuccess { stt ->
                        binding.etPrompt.setText(stt.text)
                        binding.etPrompt.setSelection(stt.text.length)
                    }
                    .onFailure { err ->
                        Toast.makeText(this@MainActivity, "STT error: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                binding.btnMic.isEnabled = true
            }
        }
    }

    private fun speakReply(text: String) {
        lifecycleScope.launch {
            val voice = app.keyStore.getDefaultVoice()
            runCatching { app.api.synthesizeSpeech(text, voice) }
                .onSuccess { audio ->
                    voiceController.playAudioBytes(audio.bytes, audio.contentType)
                }
                .onFailure {
                    voiceController.speakOfflineFallback(text)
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
    ) {
        adapter.append(
            ChatMessageItem(
                id = UUID.randomUUID().toString(),
                sender = "Pezo",
                text = text,
                isAgent = true,
                thinking = thinking,
                modelMeta = modelMeta,
                pendingApprovalId = pendingApprovalId,
                toolsUsed = toolsUsed,
                mode = mode,
                generatedImageB64 = generatedImageB64,
            ),
        )
        binding.rvChat.scrollToPosition(adapter.itemCount - 1)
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
