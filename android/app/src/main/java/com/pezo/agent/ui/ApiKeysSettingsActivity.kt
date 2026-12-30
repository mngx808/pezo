package com.pezo.agent.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.pezo.agent.PezoApp
import com.pezo.agent.databinding.ActivityApiKeysBinding
import com.pezo.agent.sync.BrainSyncManager
import kotlinx.coroutines.launch

/**
 * Secure API Keys & Portable Brain Sync screen backed by Android Keystore (`EncryptedSharedPreferences`),
 * with show/hide toggles, per-provider live Test Connection checks, and strict WindowInsets protection.
 */
class ApiKeysSettingsActivity : AppCompatActivity() {

    internal lateinit var binding: ActivityApiKeysBinding
    private val app get() = application as PezoApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityApiKeysBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // CRITICAL: keep top AppBar below status bar and Save & Sync Securely cleanly above nav bar / IME
        applySafeSystemBarInsets(binding.keysAppBarContainer, binding.keysBottomBar)

        binding.toolbarKeys.setNavigationOnClickListener { finish() }

        binding.etBaseUrl.setText(app.keyStore.getBaseUrl())
        binding.etDefaultVoice.setText(app.keyStore.getDefaultVoice())
        refreshKeyLabels(emptyMap())
        fetchCoreKeyStatus()

        binding.btnTestGemini.setOnClickListener {
            testProvider(
                provider = "gemini",
                enteredKey = binding.etGeminiKey.text?.toString(),
                button = binding.btnTestGemini,
                resultView = binding.tvGeminiTestResult,
            )
        }
        binding.btnTestNvidia.setOnClickListener {
            testProvider(
                provider = "nvidia",
                enteredKey = binding.etNvidiaKey.text?.toString(),
                button = binding.btnTestNvidia,
                resultView = binding.tvNvidiaTestResult,
            )
        }
        binding.btnTestGroq.setOnClickListener {
            testProvider(
                provider = "groq",
                enteredKey = binding.etGroqKey.text?.toString(),
                button = binding.btnTestGroq,
                resultView = binding.tvGroqTestResult,
            )
        }
        binding.btnTestTelegram.setOnClickListener {
            testProvider(
                provider = "telegram",
                enteredKey = binding.etTelegramToken.text?.toString(),
                button = binding.btnTestTelegram,
                resultView = binding.tvTelegramTestResult,
            )
        }

        binding.btnSaveKeys.setOnClickListener { saveAndSyncKeys() }
        binding.btnSyncBrain.setOnClickListener { triggerBrainSync() }
    }

    private fun testProvider(
        provider: String,
        enteredKey: String?,
        button: MaterialButton,
        resultView: TextView,
    ) {
        button.isEnabled = false
        resultView.visibility = View.VISIBLE
        resultView.setTextColor(0xFF94A3B8.toInt())
        resultView.text = "Testing $provider connection…"

        lifecycleScope.launch {
            runCatching { app.api.testKeyConnection(provider, enteredKey?.trim()?.takeIf { it.isNotEmpty() }) }
                .onSuccess { res ->
                    if (res.ok) {
                        resultView.setTextColor(0xFF34D399.toInt())
                        resultView.text = "✓ ${res.message} (${res.latencyMs}ms)"
                    } else {
                        resultView.setTextColor(0xFFF87171.toInt())
                        resultView.text = "✗ ${res.message}"
                    }
                }
                .onFailure { err ->
                    resultView.setTextColor(0xFFF87171.toInt())
                    resultView.text = "✗ ${err.message}"
                }
            button.isEnabled = true
        }
    }

    private fun refreshKeyLabels(coreMap: Map<String, Boolean>) {
        fun badge(title: String, name: String): String {
            val localOk = app.keyStore.isConfigured(name)
            val coreOk = coreMap[name] == true
            val state = when {
                localOk && coreOk -> "✓ Synced"
                localOk -> "✓ Saved"
                coreOk -> "✓ Core OK"
                else -> "Not set"
            }
            return "$title • $state"
        }
        binding.tvGeminiLabel.text = badge("Google Gemini API", "GEMINI_API_KEY")
        binding.tvNvidiaLabel.text = badge("NVIDIA NIM", "NVIDIA_API_KEY")
        binding.tvGroqLabel.text = badge("Groq (LLM + Whisper)", "GROQ_API_KEY")
        binding.tvTelegramTokenLabel.text = badge("Telegram Bot", "TELEGRAM_BOT_TOKEN")
    }

    private fun fetchCoreKeyStatus() {
        lifecycleScope.launch {
            runCatching { app.api.getKeyStatus() }
                .onSuccess { status ->
                    refreshKeyLabels(status)
                    binding.tvKeysStatus.text =
                        "Encrypted via Android Keystore (AES256-GCM) • Local core connected"
                }
                .onFailure {
                    binding.tvKeysStatus.text =
                        "Encrypted via Android Keystore (AES256-GCM) • Local core offline"
                }
        }
    }

    private fun saveAndSyncKeys() {
        app.keyStore.setBaseUrl(binding.etBaseUrl.text?.toString().orEmpty())
        app.keyStore.setDefaultVoice(binding.etDefaultVoice.text?.toString().orEmpty())

        val fields = listOf(
            "GEMINI_API_KEY" to binding.etGeminiKey,
            "NVIDIA_API_KEY" to binding.etNvidiaKey,
            "GROQ_API_KEY" to binding.etGroqKey,
            "TELEGRAM_BOT_TOKEN" to binding.etTelegramToken,
            "TELEGRAM_CHAT_ID" to binding.etTelegramChatId,
        )

        for ((name, editText) in fields) {
            val entered = editText.text?.toString()?.trim().orEmpty()
            if (entered.isNotEmpty()) {
                app.keyStore.saveApiKey(name, entered)
                editText.text?.clear()
            }
        }

        val toSync = app.keyStore.exportNonEmptyKeysForLocalSync()
        binding.btnSaveKeys.isEnabled = false
        lifecycleScope.launch {
            if (toSync.isEmpty()) {
                Toast.makeText(
                    this@ApiKeysSettingsActivity,
                    "Settings saved to Android Keystore",
                    Toast.LENGTH_SHORT,
                ).show()
                fetchCoreKeyStatus()
            } else {
                runCatching { app.api.syncKeysToCore(toSync) }
                    .onSuccess { coreStatus ->
                        refreshKeyLabels(coreStatus)
                        Toast.makeText(
                            this@ApiKeysSettingsActivity,
                            "Keys encrypted & synced cleanly to local core (.env 0600)",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    .onFailure { err ->
                        refreshKeyLabels(emptyMap())
                        Toast.makeText(
                            this@ApiKeysSettingsActivity,
                            "Saved locally in Keystore; core sync pending: ${err.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
            }
            binding.btnSaveKeys.isEnabled = true
        }
    }

    private fun triggerBrainSync() {
        binding.btnSyncBrain.isEnabled = false
        binding.tvSyncOutput.text = "Syncing pezo_brain.db + state.json…"
        lifecycleScope.launch {
            runCatching { BrainSyncManager(this@ApiKeysSettingsActivity, app.api).snapshotFromCore() }
                .onSuccess { report ->
                    binding.tvSyncOutput.text =
                        "Synced OK • ${report.brainBytes} bytes • sha256=${report.sha256Prefix}…"
                }
                .onFailure { err ->
                    binding.tvSyncOutput.text = "Sync failed: ${err.message}"
                }
            binding.btnSyncBrain.isEnabled = true
        }
    }
}
