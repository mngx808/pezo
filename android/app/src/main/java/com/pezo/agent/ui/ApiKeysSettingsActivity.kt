package com.pezo.agent.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.databinding.ActivityApiKeysBinding
import com.pezo.agent.databinding.ItemProviderKeyCardBinding
import com.pezo.agent.security.ProviderKeySpec
import com.pezo.agent.security.SecureKeyStore
import com.pezo.agent.security.SmartKeyDetector
import com.pezo.agent.service.PezoForegroundService
import com.pezo.agent.sync.BrainSyncManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Smart Encrypted API Keys & Providers Vault.
 * Features:
 * - Resilient AES-256-GCM storage with masked previews (never wipes visible confirmation after save)
 * - Smart Auto-Detect Paste (recognizes OpenRouter, Anthropic, OpenAI, Gemini, NVIDIA, Groq, xAI, GitHub, Telegram)
 * - Direct official "Get Key ↗" links per provider
 * - Inline Paste, Show/Hide Eye, Delete, and live zero-token Test Connection per provider
 */
class ApiKeysSettingsActivity : AppCompatActivity() {

    internal lateinit var binding: ActivityApiKeysBinding
    internal val cardHolders = LinkedHashMap<String, ProviderCardHolder>()
    private val app get() = application as PezoApp
    private var coreStatusMap: Map<String, Boolean> = emptyMap()

    internal class ProviderCardHolder(
        val spec: ProviderKeySpec,
        val card: ItemProviderKeyCardBinding,
        var showingMask: Boolean = false,
        var revealed: Boolean = false,
        var verifiedOk: Boolean = false,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityApiKeysBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySafeSystemBarInsets(binding.keysAppBarContainer, binding.keysBottomBar)
        binding.toolbarKeys.setNavigationOnClickListener { finish() }

        binding.tvEncryptionInfo.text = app.keyStore.encryptionModeLabel()
        setupSmartDetectBar()
        buildProviderCards()
        loadAdvancedFields()
        refreshAllCardStates()
        fetchCoreKeyStatus()

        binding.btnSaveKeys.setOnClickListener { saveAndVerifyAll() }
        binding.btnSyncBrain.setOnClickListener { triggerBrainSync() }
    }

    private fun setupSmartDetectBar() {
        binding.btnSmartPaste.setOnClickListener {
            val typed = binding.etSmartKeyInput.text?.toString()?.trim().orEmpty()
            val candidate = if (typed.isNotEmpty()) typed else readClipboardText().orEmpty()
            if (candidate.isBlank()) {
                showSmartFeedback(false, "Clipboard is empty — copy any API key first or paste it above.")
                return@setOnClickListener
            }
            handleSmartDetect(candidate)
        }
    }

    internal fun handleSmartDetect(rawText: String) {
        val detected = SmartKeyDetector.detect(rawText)
        if (detected == null) {
            showSmartFeedback(
                false,
                "Could not auto-detect provider prefix. Paste directly inside the provider's card below.",
            )
            return
        }

        val envKey = detected.spec.envKey
        app.keyStore.saveApiKey(envKey, detected.cleanedKey)
        app.keyStore.bumpKeysRevision()
        binding.etSmartKeyInput.text?.clear()

        autoSelectProviderIfNeeded(detected.spec, force = true)

        val masked = app.keyStore.getMaskedKey(envKey).orEmpty()
        showSmartFeedback(
            true,
            "✓ Auto-detected ${detected.spec.displayName} ($masked) — Encrypted in Vault!",
        )

        cardHolders[envKey]?.let { holder ->
            holder.revealed = false
            applyCardVisualState(holder)
        }
        updateHeaderVaultBadge()
        syncAllToCoreAndOptionallyTest(detected.spec)
    }

    private fun autoSelectProviderIfNeeded(spec: ProviderKeySpec, force: Boolean) {
        if (spec.envKey !in SecureKeyStore.LLM_KEY_NAMES) return
        val currentProvider = ModelPickerBinder.normalizeProvider(app.keyStore.getSelectedProvider())
        val currentEnvKey = when (currentProvider) {
            "openrouter" -> "OPENROUTER_API_KEY"
            "openai" -> "OPENAI_API_KEY"
            "anthropic" -> "ANTHROPIC_API_KEY"
            "nvidia" -> "NVIDIA_API_KEY"
            "groq" -> "GROQ_API_KEY"
            "xai" -> "XAI_API_KEY"
            "custom" -> "CUSTOM_API_KEY"
            else -> "GEMINI_API_KEY"
        }
        if (force || !app.keyStore.isConfigured(currentEnvKey)) {
            val normalizedTarget = ModelPickerBinder.normalizeProvider(spec.providerId)
            app.keyStore.setSelectedProvider(normalizedTarget)
            val firstPreset = ModelPickerBinder.defaultPresets()
                .firstOrNull { ModelPickerBinder.normalizeProvider(it.provider) == normalizedTarget }
            if (firstPreset != null) {
                app.keyStore.setSelectedModel(firstPreset.id)
            }
        }
    }

    private fun showSmartFeedback(ok: Boolean, message: String) {
        binding.tvSmartResult.visibility = View.VISIBLE
        binding.tvSmartResult.setTextColor(if (ok) 0xFF34D399.toInt() else 0xFFFBBF24.toInt())
        binding.tvSmartResult.text = message
    }

    private fun buildProviderCards() {
        val container = binding.llProviderCards
        container.removeAllViews()
        cardHolders.clear()

        val inflater = LayoutInflater.from(this)
        for (spec in SmartKeyDetector.FAMOUS_PROVIDERS) {
            val card = ItemProviderKeyCardBinding.inflate(inflater, container, false)
            val holder = ProviderCardHolder(spec, card)
            cardHolders[spec.envKey] = holder

            card.providerIconBg.background = McpIconResolver.createCircleBadge(spec.accentColorHex)
            card.ivProviderIcon.setImageResource(spec.iconRes)
            ImageViewCompat.setImageTintList(card.ivProviderIcon, ColorStateList.valueOf(0xFFFFFFFF.toInt()))
            card.tvProviderTitle.text = spec.displayName
            card.tvProviderSubtitle.text = spec.subtitle
            card.etKeyInput.hint = spec.placeholder
            card.btnTestProvider.visibility = if (spec.supportsTest) View.VISIBLE else View.GONE

            // Clear masked preview automatically when user starts typing a brand-new key
            card.etKeyInput.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus && holder.showingMask) {
                    holder.showingMask = false
                    card.etKeyInput.setText("")
                    card.etKeyInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
            }

            card.etKeyInput.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val hasTyped = !holder.showingMask && !s.isNullOrBlank()
                    card.btnSaveSingle.visibility = if (hasTyped) View.VISIBLE else View.GONE
                }
            })

            card.btnPasteKey.setOnClickListener {
                val clip = readClipboardText()
                if (clip.isNullOrBlank()) {
                    Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val cleaned = SmartKeyDetector.cleanPastedKey(clip)
                val detected = SmartKeyDetector.detect(cleaned)
                if (detected != null && detected.spec.envKey != spec.envKey) {
                    // Smart routing: user pasted a key belonging to another famous provider!
                    handleSmartDetect(cleaned)
                    return@setOnClickListener
                }
                saveSingleKey(holder, cleaned)
            }

            card.btnSaveSingle.setOnClickListener {
                val raw = card.etKeyInput.text?.toString().orEmpty()
                val cleaned = SmartKeyDetector.cleanPastedKey(raw)
                if (cleaned.isNotEmpty()) {
                    saveSingleKey(holder, cleaned)
                }
            }

            card.btnToggleEye.setOnClickListener {
                if (holder.showingMask || !holder.revealed) {
                    val raw = if (holder.showingMask) {
                        app.keyStore.getRawKey(spec.envKey)
                    } else {
                        card.etKeyInput.text?.toString()?.takeIf { it.isNotBlank() }
                            ?: app.keyStore.getRawKey(spec.envKey)
                    }
                    if (!raw.isNullOrEmpty()) {
                        holder.showingMask = false
                        holder.revealed = true
                        card.etKeyInput.inputType =
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        card.etKeyInput.setText(raw)
                        card.etKeyInput.setSelection(raw.length)
                        card.btnToggleEye.setImageResource(R.drawable.ic_eye_off)
                        card.btnSaveSingle.visibility = View.GONE
                    }
                } else {
                    holder.revealed = false
                    applyCardVisualState(holder)
                }
            }

            card.btnDeleteKey.setOnClickListener {
                app.keyStore.deleteApiKey(spec.envKey)
                app.keyStore.bumpKeysRevision()
                holder.verifiedOk = false
                holder.revealed = false
                holder.showingMask = false
                card.tvTestResult.visibility = View.GONE
                applyCardVisualState(holder)
                updateHeaderVaultBadge()
                lifecycleScope.launch {
                    runCatching { syncKeysWithCoreRetry(mapOf(spec.envKey to "")) }
                        .onSuccess { coreStatusMap = it; refreshAllCardStates() }
                }
                Toast.makeText(this, "Removed ${spec.displayName} key", Toast.LENGTH_SHORT).show()
            }

            card.btnGetKeyLink.setOnClickListener {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(spec.getKeyUrl)))
                }.onFailure {
                    Toast.makeText(this, spec.getKeyUrl, Toast.LENGTH_LONG).show()
                }
            }

            card.btnTestProvider.setOnClickListener {
                val entered = if (!holder.showingMask) {
                    SmartKeyDetector.cleanPastedKey(card.etKeyInput.text?.toString().orEmpty())
                        .takeIf { it.isNotEmpty() }
                } else {
                    null
                }
                val keyToTest = entered ?: app.keyStore.getRawKey(spec.envKey)
                if (entered != null) {
                    app.keyStore.saveApiKey(spec.envKey, entered)
                    app.keyStore.bumpKeysRevision()
                    autoSelectProviderIfNeeded(spec, force = false)
                }
                testSingleProvider(holder, keyToTest)
            }

            container.addView(card.root)
        }
    }

    private fun saveSingleKey(holder: ProviderCardHolder, cleanedKey: String) {
        app.keyStore.saveApiKey(holder.spec.envKey, cleanedKey)
        app.keyStore.bumpKeysRevision()
        autoSelectProviderIfNeeded(holder.spec, force = false)
        holder.revealed = false
        applyCardVisualState(holder)
        updateHeaderVaultBadge()
        Toast.makeText(this, "✓ ${holder.spec.displayName} encrypted & saved", Toast.LENGTH_SHORT).show()
        syncAllToCoreAndOptionallyTest(holder.spec)
    }

    private suspend fun syncKeysWithCoreRetry(keys: Map<String, String>): Map<String, Boolean> {
        var lastError: Throwable? = null
        for (attempt in 0..3) {
            val result = runCatching { app.api.syncKeysToCore(keys) }
            if (result.isSuccess) return result.getOrThrow()
            lastError = result.exceptionOrNull()
            if (attempt == 0) {
                runCatching { PezoForegroundService.start(this@ApiKeysSettingsActivity) }
            }
            if (attempt < 3) delay(500L)
        }
        throw lastError ?: IllegalStateException("Core sync failed")
    }

    private fun syncAllToCoreAndOptionallyTest(testSpec: ProviderKeySpec? = null) {
        val toSync = app.keyStore.exportNonEmptyKeysForLocalSync()
        lifecycleScope.launch {
            if (toSync.isNotEmpty()) {
                runCatching { syncKeysWithCoreRetry(toSync) }
                    .onSuccess { coreStatusMap = it; refreshAllCardStates() }
            }
            if (testSpec != null && testSpec.supportsTest) {
                cardHolders[testSpec.envKey]?.let { holder ->
                    testSingleProvider(holder, app.keyStore.getRawKey(testSpec.envKey))
                }
            }
        }
    }

    private fun testSingleProvider(holder: ProviderCardHolder, apiKey: String?) {
        val card = holder.card
        card.btnTestProvider.isEnabled = false
        card.tvTestResult.visibility = View.VISIBLE
        card.tvTestResult.setTextColor(0xFF94A3B8.toInt())
        card.tvTestResult.text = "Testing ${holder.spec.displayName}…"

        lifecycleScope.launch {
            runCatching { app.api.testKeyConnection(holder.spec.providerId, apiKey) }
                .onSuccess { res ->
                    holder.verifiedOk = res.ok
                    if (res.ok) {
                        card.tvTestResult.setTextColor(0xFF34D399.toInt())
                        card.tvTestResult.text = "✓ ${res.message}"
                        card.btnTestProvider.text = "✓ ${res.latencyMs}ms"
                    } else {
                        card.tvTestResult.setTextColor(0xFFF87171.toInt())
                        card.tvTestResult.text = "✗ ${res.message}"
                        card.btnTestProvider.text = "Retry"
                    }
                    applyCardVisualState(holder)
                }
                .onFailure { err ->
                    holder.verifiedOk = false
                    card.tvTestResult.setTextColor(0xFFF87171.toInt())
                    card.tvTestResult.text = "✗ ${err.message}"
                    card.btnTestProvider.text = "Retry"
                }
            card.btnTestProvider.isEnabled = true
        }
    }

    internal fun applyCardVisualState(holder: ProviderCardHolder) {
        val card = holder.card
        val envKey = holder.spec.envKey
        val localSaved = app.keyStore.isConfigured(envKey)
        val coreOk = coreStatusMap[envKey] == true
        val masked = app.keyStore.getMaskedKey(envKey)

        when {
            holder.verifiedOk || (localSaved && coreOk) -> {
                card.tvStatusPill.text = "● Connected"
                card.tvStatusPill.setBackgroundResource(R.drawable.bg_status_connected)
                card.tvStatusPill.setTextColor(0xFF34D399.toInt())
            }
            localSaved -> {
                card.tvStatusPill.text = "✓ Encrypted"
                card.tvStatusPill.setBackgroundResource(R.drawable.bg_status_connected)
                card.tvStatusPill.setTextColor(0xFF38BDF8.toInt())
            }
            else -> {
                card.tvStatusPill.text = "Not Set"
                card.tvStatusPill.setBackgroundResource(R.drawable.bg_status_muted)
                card.tvStatusPill.setTextColor(0xFF94A3B8.toInt())
            }
        }

        card.btnDeleteKey.visibility = if (localSaved) View.VISIBLE else View.GONE
        card.btnToggleEye.setImageResource(if (holder.revealed) R.drawable.ic_eye_off else R.drawable.ic_eye)

        if (localSaved && !holder.revealed && masked != null) {
            holder.showingMask = true
            card.etKeyInput.inputType =
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            card.etKeyInput.setText(masked)
            card.btnSaveSingle.visibility = View.GONE
        } else if (!localSaved) {
            holder.showingMask = false
            if (!card.etKeyInput.hasFocus()) {
                card.etKeyInput.setText("")
            }
            card.btnSaveSingle.visibility = View.GONE
        }
    }

    private fun refreshAllCardStates() {
        for (holder in cardHolders.values) {
            applyCardVisualState(holder)
        }
        updateHeaderVaultBadge()
    }

    private fun updateHeaderVaultBadge() {
        val count = app.keyStore.configuredProviderCount()
        binding.tvVaultBadge.text = "$count Saved • AES-256"
    }

    private fun loadAdvancedFields() {
        binding.etCustomBaseUrl.setText(app.keyStore.getRawKey("CUSTOM_BASE_URL").orEmpty())
        binding.etCustomApiKey.setText(app.keyStore.getMaskedKey("CUSTOM_API_KEY").orEmpty())
        binding.etTelegramChatId.setText(app.keyStore.getRawKey("TELEGRAM_CHAT_ID").orEmpty())
        binding.etBaseUrl.setText(app.keyStore.getBaseUrl())
        binding.etDefaultVoice.setText(app.keyStore.getDefaultVoice())
    }

    private fun fetchCoreKeyStatus() {
        lifecycleScope.launch {
            runCatching { app.api.getKeyStatus() }
                .onSuccess { status ->
                    coreStatusMap = status
                    refreshAllCardStates()
                }
        }
    }

    private fun saveAndVerifyAll() {
        var changedAny = false
        // Save any unsaved text currently typed in provider cards
        for (holder in cardHolders.values) {
            if (!holder.showingMask) {
                val typed = SmartKeyDetector.cleanPastedKey(holder.card.etKeyInput.text?.toString().orEmpty())
                if (typed.isNotEmpty() && !typed.contains("••••")) {
                    app.keyStore.saveApiKey(holder.spec.envKey, typed)
                    autoSelectProviderIfNeeded(holder.spec, force = false)
                    holder.revealed = false
                    changedAny = true
                }
            }
        }

        // Save custom endpoint & core settings
        val customUrl = binding.etCustomBaseUrl.text?.toString()?.trim().orEmpty()
        if (customUrl.isNotEmpty()) {
            app.keyStore.saveApiKey("CUSTOM_BASE_URL", customUrl)
            changedAny = true
        }
        val customKey = binding.etCustomApiKey.text?.toString()?.trim().orEmpty()
        if (customKey.isNotEmpty() && !customKey.contains("••••")) {
            app.keyStore.saveApiKey("CUSTOM_API_KEY", customKey)
            changedAny = true
        }
        val tgChat = binding.etTelegramChatId.text?.toString()?.trim().orEmpty()
        if (tgChat.isNotEmpty()) {
            app.keyStore.saveApiKey("TELEGRAM_CHAT_ID", tgChat)
            changedAny = true
        }
        if (changedAny) {
            app.keyStore.bumpKeysRevision()
        }

        app.keyStore.setBaseUrl(binding.etBaseUrl.text?.toString().orEmpty())
        app.keyStore.setDefaultVoice(binding.etDefaultVoice.text?.toString().orEmpty())

        refreshAllCardStates()

        val toSync = app.keyStore.exportNonEmptyKeysForLocalSync()
        binding.btnSaveKeys.isEnabled = false
        lifecycleScope.launch {
            if (toSync.isEmpty()) {
                Toast.makeText(this@ApiKeysSettingsActivity, "Settings saved securely", Toast.LENGTH_SHORT).show()
            } else {
                runCatching { syncKeysWithCoreRetry(toSync) }
                    .onSuccess { coreStatus ->
                        coreStatusMap = coreStatus
                        refreshAllCardStates()
                        Toast.makeText(
                            this@ApiKeysSettingsActivity,
                            "✓ ${app.keyStore.configuredProviderCount()} keys encrypted & synced to local core!",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    .onFailure { err ->
                        Toast.makeText(
                            this@ApiKeysSettingsActivity,
                            "Encrypted locally in Vault; core sync pending: ${err.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
            }
            binding.btnSaveKeys.isEnabled = true
        }
    }

    private fun triggerBrainSync() {
        binding.btnSyncBrain.isEnabled = false
        binding.tvSyncOutput.visibility = View.VISIBLE
        binding.tvSyncOutput.text = "Syncing pezo_brain.db + state.json…"
        lifecycleScope.launch {
            runCatching { BrainSyncManager(this@ApiKeysSettingsActivity, app.api).snapshotFromCore() }
                .onSuccess { report ->
                    binding.tvSyncOutput.setTextColor(0xFF34D399.toInt())
                    binding.tvSyncOutput.text =
                        "✓ Synced ${report.brainBytes} bytes • sha256=${report.sha256Prefix}…"
                }
                .onFailure { err ->
                    binding.tvSyncOutput.setTextColor(0xFFF87171.toInt())
                    binding.tvSyncOutput.text = "Sync failed: ${err.message}"
                }
            binding.btnSyncBrain.isEnabled = true
        }
    }

    private fun readClipboardText(): String? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        return clip.getItemAt(0).coerceToText(this)?.toString()?.trim()
    }
}
