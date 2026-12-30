package com.pezo.agent.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.pezo.agent.PezoApp
import com.pezo.agent.databinding.ActivityApiKeysBinding
import com.pezo.agent.sync.BrainSyncManager
import kotlinx.coroutines.launch

/**
 * Secure API Keys & Portable Brain Sync screen backed by Android Keystore (`EncryptedSharedPreferences`)
 * and synced strictly over localhost to `pezo-core` (`POST /config/keys`).
 */
class ApiKeysSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityApiKeysBinding
    private val app get() = application as PezoApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityApiKeysBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.etBaseUrl.setText(app.keyStore.getBaseUrl())
        binding.etDefaultVoice.setText(app.keyStore.getDefaultVoice())
        refreshKeyLabels(emptyMap())
        fetchCoreKeyStatus()

        binding.btnSaveKeys.setOnClickListener { saveAndSyncKeys() }
        binding.btnSyncBrain.setOnClickListener { triggerBrainSync() }
    }

    private fun refreshKeyLabels(coreMap: Map<String, Boolean>) {
        fun badge(name: String): String {
            val localOk = app.keyStore.isConfigured(name)
            val coreOk = coreMap[name] == true
            return when {
                localOk && coreOk -> "$name [Keystore + Core OK]"
                localOk -> "$name [Keystore Saved]"
                coreOk -> "$name [Core .env OK]"
                else -> "$name [Not set]"
            }
        }
        binding.tvGeminiLabel.text = badge("GEMINI_API_KEY")
        binding.tvNvidiaLabel.text = badge("NVIDIA_API_KEY")
        binding.tvGroqLabel.text = badge("GROQ_API_KEY")
        binding.tvTelegramTokenLabel.text = badge("TELEGRAM_BOT_TOKEN")
        binding.tvTelegramChatLabel.text = badge("TELEGRAM_CHAT_ID")
    }

    private fun fetchCoreKeyStatus() {
        lifecycleScope.launch {
            runCatching { app.api.getKeyStatus() }
                .onSuccess { status ->
                    refreshKeyLabels(status)
                    binding.tvKeysStatus.text =
                        "Encrypted via Android Keystore (AES256-GCM) • Core connected"
                }
                .onFailure {
                    binding.tvKeysStatus.text =
                        "Encrypted via Android Keystore (AES256-GCM) • Core offline"
                }
        }
    }

    private fun saveAndSyncKeys() {
        app.keyStore.setBaseUrl(binding.etBaseUrl.text.toString())
        app.keyStore.setDefaultVoice(binding.etDefaultVoice.text.toString())

        val fields = listOf(
            "GEMINI_API_KEY" to binding.etGeminiKey,
            "NVIDIA_API_KEY" to binding.etNvidiaKey,
            "GROQ_API_KEY" to binding.etGroqKey,
            "TELEGRAM_BOT_TOKEN" to binding.etTelegramToken,
            "TELEGRAM_CHAT_ID" to binding.etTelegramChatId,
        )

        for ((name, editText) in fields) {
            val entered = editText.text.toString().trim()
            if (entered.isNotEmpty()) {
                app.keyStore.saveApiKey(name, entered)
                editText.text.clear()
            }
        }

        val toSync = app.keyStore.exportNonEmptyKeysForLocalSync()
        binding.btnSaveKeys.isEnabled = false
        lifecycleScope.launch {
            if (toSync.isEmpty()) {
                Toast.makeText(this@ApiKeysSettingsActivity, "Settings saved to Keystore", Toast.LENGTH_SHORT).show()
                fetchCoreKeyStatus()
            } else {
                runCatching { app.api.syncKeysToCore(toSync) }
                    .onSuccess { coreStatus ->
                        refreshKeyLabels(coreStatus)
                        Toast.makeText(
                            this@ApiKeysSettingsActivity,
                            "Keys saved in Android Keystore & synced to local core .env (0600)",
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
                        "Synced OK • ${report.brainBytes} bytes • sha256=${report.sha256Prefix}… • saved in ${report.syncDir}"
                }
                .onFailure { err ->
                    binding.tvSyncOutput.text = "Sync failed: ${err.message}"
                }
            binding.btnSyncBrain.isEnabled = true
        }
    }
}
