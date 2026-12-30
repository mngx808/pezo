package com.pezo.agent.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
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

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: ChatAdapter
    private lateinit var voiceController: VoiceController

    private val app get() = application as PezoApp

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                toggleVoiceRecording()
            } else {
                Toast.makeText(this, "Microphone permission is required for voice input", Toast.LENGTH_SHORT).show()
            }
        }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        voiceController = VoiceController(this)
        setupChatList()
        setupClickListeners()
        requestNotificationPermissionIfNeeded()

        // Ensure background survival (Foreground Service + 15-min WorkManager checkpoint sync)
        PezoForegroundService.start(this)
        PezoCheckpointWorker.schedulePeriodic(this)

        appendAgentMessage(
            "أهلاً! أنا Pezo v0.3. يمكنك تشغيل/إيقاف أي MCP من الشريط العلوي، أو التحدث بالمايك (عربي/English)، أو سماع الردود صوتياً.",
        )
    }

    override fun onResume() {
        super.onResume()
        refreshHealthAndQuickMcpBar()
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
                sendGoal(prompt)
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

    private fun refreshHealthAndQuickMcpBar() {
        lifecycleScope.launch {
            runCatching { app.api.getHealth() }
                .onSuccess { h ->
                    binding.tvStatus.text =
                        "Core v${h.version} • Brain: ${h.nodes} nodes • MCPs: ${h.activeSandboxes} active / ${h.totalMcpCatalog}"
                }
                .onFailure {
                    binding.tvStatus.text =
                        "Offline (${app.keyStore.getBaseUrl()}) — start pezo serve"
                }

            runCatching { app.api.searchMcpCatalog(limit = 12) }
                .onSuccess { page -> renderQuickMcpToggles(page.items) }
        }
    }

    private fun renderQuickMcpToggles(servers: List<McpServerItem>) {
        val bar = binding.mcpQuickToggleBar
        bar.removeAllViews()
        for (srv in servers) {
            val sw = SwitchCompat(this).apply {
                text = srv.title
                setTextColor(0xFFE2E8F0.toInt())
                textSize = 12f
                isChecked = srv.enabled
                setPadding(16, 6, 16, 6)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = 12 }
                setOnCheckedChangeListener { buttonView, isChecked ->
                    buttonView.isEnabled = false
                    lifecycleScope.launch {
                        runCatching { app.api.toggleMcp(srv.id, isChecked) }
                            .onSuccess { res ->
                                val stateLabel = if (res.enabled) "ON" else "OFF"
                                Toast.makeText(
                                    this@MainActivity,
                                    "${srv.title}: $stateLabel (active tools: ${res.activeToolCount})",
                                    Toast.LENGTH_SHORT,
                                ).show()
                                refreshHealthAndQuickMcpBar()
                            }
                            .onFailure { err ->
                                buttonView.setOnCheckedChangeListener(null)
                                buttonView.isChecked = !isChecked
                                Toast.makeText(
                                    this@MainActivity,
                                    "Toggle failed: ${err.message}",
                                    Toast.LENGTH_LONG,
                                ).show()
                                refreshHealthAndQuickMcpBar()
                            }
                        buttonView.isEnabled = true
                    }
                }
            }
            bar.addView(sw)
        }
    }

    private fun sendGoal(goal: String) {
        appendUserMessage(goal)
        binding.btnSend.isEnabled = false
        lifecycleScope.launch {
            runCatching { app.api.runTask(goal) }
                .onSuccess { res ->
                    val reply = buildString {
                        append(res.summary)
                        if (!res.nextTaskProposal.isNullOrBlank()) {
                            append("\n\nNext suggestion: ").append(res.nextTaskProposal)
                        }
                    }
                    appendAgentMessage(reply, res.pendingApprovalId)
                    refreshHealthAndQuickMcpBar()
                }
                .onFailure { err ->
                    appendAgentMessage("Error: ${err.message}")
                }
            binding.btnSend.isEnabled = true
        }
    }

    private fun handleApproval(approvalId: String, approve: Boolean) {
        lifecycleScope.launch {
            runCatching { app.api.decideApproval(approvalId, approve) }
                .onSuccess { resumed ->
                    if (approve && resumed != null) {
                        appendAgentMessage("Approved & resumed: ${resumed.summary}", resumed.pendingApprovalId)
                    } else if (approve) {
                        appendAgentMessage("Approved action ($approvalId).")
                    } else {
                        appendAgentMessage("Rejected action ($approvalId).")
                    }
                    refreshHealthAndQuickMcpBar()
                }
                .onFailure { err ->
                    appendAgentMessage("Approval error: ${err.message}")
                }
        }
    }

    private fun toggleVoiceRecording() {
        if (!voiceController.isRecording) {
            runCatching { voiceController.startRecording() }
                .onSuccess {
                    binding.btnMic.text = getString(R.string.mic_stop)
                    Toast.makeText(this, "Listening (عربي / English)… tap Stop when done", Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    Toast.makeText(this, "Mic error: ${err.message}", Toast.LENGTH_LONG).show()
                }
        } else {
            binding.btnMic.text = getString(R.string.mic_record)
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

    private fun appendAgentMessage(text: String, pendingApprovalId: String? = null) {
        adapter.append(
            ChatMessageItem(
                id = UUID.randomUUID().toString(),
                sender = "Pezo",
                text = text,
                isAgent = true,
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
