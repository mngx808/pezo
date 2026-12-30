package com.pezo.agent.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.api.McpServerItem
import com.pezo.agent.databinding.ActivityMainBinding
import com.pezo.agent.service.PezoForegroundService
import com.pezo.agent.voice.VoiceController
import com.pezo.agent.worker.PezoCheckpointWorker
import kotlinx.coroutines.launch
import java.util.UUID

class MainActivity : AppCompatActivity() {

    internal lateinit var binding: ActivityMainBinding
    internal lateinit var adapter: ChatAdapter
    private lateinit var voiceController: VoiceController

    private val app get() = application as PezoApp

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // CRITICAL: prevent status bar & navigation bar / IME overlap across Android 8–15
        applySafeSystemBarInsets(binding.topBarContainer, binding.composerContainer)

        voiceController = VoiceController(this)
        setupChatList()
        setupClickListeners()
        refreshModelPill()
        requestNotificationPermissionIfNeeded()

        // Background survival (Foreground Service + 15-min WorkManager checkpoint sync)
        runCatching {
            PezoForegroundService.start(this)
            PezoCheckpointWorker.schedulePeriodic(this)
        }

        appendAgentMessage(
            text = "أهلاً! أنا Pezo v0.4.\nاختر الموديل ومستوى التفكير من الأعلى، أضف مفاتيح API من أيقونة المفتاح، أو افتح أدوات MCP من زر الأدوات أسفل الشاشة.",
            modelMeta = "Pezo Core • Ready",
        )
    }

    override fun onResume() {
        super.onResume()
        refreshModelPill()
        refreshHealthAndActiveMcps()
    }

    override fun onDestroy() {
        voiceController.release()
        super.onDestroy()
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
        binding.btnModelPicker.setOnClickListener {
            ModelPickerBottomSheet {
                refreshModelPill()
            }.show(supportFragmentManager, "model_picker")
        }
        binding.btnToolsDrawer.setOnClickListener {
            McpDrawerBottomSheet {
                refreshHealthAndActiveMcps()
            }.show(supportFragmentManager, "mcp_drawer")
        }
        binding.btnMcpSettings.setOnClickListener {
            startActivity(Intent(this, McpSettingsActivity::class.java))
        }
        binding.btnApiKeys.setOnClickListener {
            startActivity(Intent(this, ApiKeysSettingsActivity::class.java))
        }
        binding.btnSend.setOnClickListener {
            val prompt = binding.etPrompt.text.toString().trim()
            if (prompt.isNotEmpty()) {
                binding.etPrompt.text.clear()
                sendPrompt(prompt)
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
    }

    internal fun refreshModelPill() {
        val model = app.keyStore.getSelectedModel()
        val thinking = app.keyStore.getThinkingEffort()
        binding.tvSelectedModel.text = ModelPickerBinder.displayModelName(model)
        binding.tvThinkingBadge.text = ModelPickerBinder.displayThinkingLabel(thinking)
    }

    private fun refreshHealthAndActiveMcps() {
        lifecycleScope.launch {
            runCatching { app.api.getHealth() }
                .onSuccess { h ->
                    val provider = app.keyStore.getSelectedProvider().uppercase()
                    binding.tvStatus.text =
                        "v${h.version} • $provider • Brain: ${h.nodes} nodes • ${h.activeSandboxes} active MCPs"
                }
                .onFailure {
                    binding.tvStatus.text =
                        "Core starting on ${app.keyStore.getBaseUrl()}…"
                }

            // Only show the user's enabled/pinned MCPs as quick chips in the chat bar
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
                    if (srv.enabled) 0xFF1E3A5F.toInt() else 0xFF1E293B.toInt(),
                )
                setTextColor(0xFFF1F5F9.toInt())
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
        appendUserMessage(prompt)
        binding.btnSend.isEnabled = false
        val provider = app.keyStore.getSelectedProvider()
        val model = app.keyStore.getSelectedModel()
        val thinking = app.keyStore.getThinkingEffort()

        lifecycleScope.launch {
            if (prompt.startsWith("/task ", ignoreCase = true)) {
                val goal = prompt.removePrefix("/task ").trim()
                runCatching { app.api.runTask(goal) }
                    .onSuccess { res ->
                        val reply = buildString {
                            append(res.summary)
                            if (!res.nextTaskProposal.isNullOrBlank()) {
                                append("\n\nNext suggestion: ").append(res.nextTaskProposal)
                            }
                        }
                        appendAgentMessage(
                            text = reply,
                            modelMeta = "Autonomous Task • ${res.status}",
                            pendingApprovalId = res.pendingApprovalId,
                        )
                        refreshHealthAndActiveMcps()
                    }
                    .onFailure { err -> appendReadableError(err) }
            } else {
                runCatching { app.api.chat(prompt, provider, model, thinking) }
                    .onSuccess { res ->
                        val meta = buildString {
                            append(res.provider.uppercase())
                            append(" • ")
                            append(ModelPickerBinder.displayModelName(res.model))
                            if (res.fallbackUsed) append(" (fallback)")
                            if (res.activeMcpTools > 0) append(" • ${res.activeMcpTools} MCP tools")
                        }
                        appendAgentMessage(
                            text = res.reply,
                            thinking = res.thinking,
                            modelMeta = meta,
                        )
                        refreshHealthAndActiveMcps()
                    }
                    .onFailure { err -> appendReadableError(err) }
            }
            binding.btnSend.isEnabled = true
        }
    }

    private fun appendReadableError(err: Throwable) {
        val raw = err.message ?: "Unknown error"
        val hint = if (
            raw.contains("No LLM API keys", ignoreCase = true) ||
            raw.contains("not configured", ignoreCase = true) ||
            raw.contains("401") ||
            raw.contains("403")
        ) {
            "\n\nاضغط على أيقونة المفتاح (🔑) أعلى اليمين لإضافة مفتاح Gemini أو NVIDIA NIM أو Groq واضغط Test Connection للتحقق."
        } else {
            ""
        }
        appendAgentMessage(
            text = "⚠️ تعذر إتمام الطلب:\n$raw$hint",
            modelMeta = "Connection / Auth Error",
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
                        )
                    } else if (approve) {
                        appendAgentMessage("Approved action ($approvalId).", modelMeta = "Safety Gate")
                    } else {
                        appendAgentMessage("Rejected action ($approvalId).", modelMeta = "Safety Gate")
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
                .onFailure { err ->
                    Toast.makeText(this@MainActivity, "TTS error: ${err.message}", Toast.LENGTH_LONG).show()
                }
        }
    }

    private fun appendUserMessage(text: String) {
        adapter.append(ChatMessageItem(UUID.randomUUID().toString(), "You", text, isAgent = false))
        binding.rvChat.scrollToPosition(adapter.itemCount - 1)
    }

    private fun appendAgentMessage(
        text: String,
        thinking: String? = null,
        modelMeta: String? = null,
        pendingApprovalId: String? = null,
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
