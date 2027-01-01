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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pezo.agent.BuildConfig
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.api.CustomProviderItem
import com.pezo.agent.databinding.ActivityApiKeysBinding
import com.pezo.agent.databinding.ItemProviderKeyCardBinding
import com.pezo.agent.security.ProviderKeySpec
import com.pezo.agent.security.SecureKeyStore
import com.pezo.agent.security.SmartKeyDetector
import com.pezo.agent.service.PezoForegroundService
import com.pezo.agent.sync.BrainSyncManager
import com.pezo.agent.voice.PezoVoiceCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Smart Encrypted API Keys, Custom OpenAI-Compatible Providers, Voice & Language Settings.
 */
class ApiKeysSettingsActivity : AppCompatActivity() {

    internal lateinit var binding: ActivityApiKeysBinding
    internal val cardHolders = LinkedHashMap<String, ProviderCardHolder>()
    private val app get() = application as PezoApp
    private var coreStatusMap: Map<String, Boolean> = emptyMap()
    private var editingCustomProviderId: String? = null

    private val exportBackupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) performBackupExport(uri)
        }

    private val importBackupLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) confirmAndRestoreBackup(uri)
        }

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
        setupCustomProvidersStudio()
        setupLanguageAndVoiceControls()
        setupBackupAndUpdateControls()
        loadAdvancedFields()
        renderSavedCustomProviders()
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
                showSmartFeedback(false, "الحافظة فارغة — انسخ أي مفتاح API أولاً أو الصقه في الحقل أعلاه.")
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
                "تعذّر التعرف التلقائي على بادئة المفتاح. الصقه مباشرة في بطاقة المزود أدناه أو في قسم المزود المخصص.",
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
            "✓ تم اكتشاف ${detected.spec.displayName} ($masked) وتشفيره في الخزنة!",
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
                    Toast.makeText(this, "الحافظة فارغة", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val cleaned = SmartKeyDetector.cleanPastedKey(clip)
                val detected = SmartKeyDetector.detect(cleaned)
                if (detected != null && detected.spec.envKey != spec.envKey) {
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
                Toast.makeText(this, "تم حذف مفتاح ${spec.displayName}", Toast.LENGTH_SHORT).show()
            }

            card.btnGetKeyLink.setOnClickListener {
                runCatching {
                    startActivity(
                        Intent(this, BrowserActivity::class.java)
                            .putExtra(BrowserActivity.EXTRA_INITIAL_URL, spec.getKeyUrl),
                    )
                }.onFailure {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(spec.getKeyUrl))) }
                        .onFailure { Toast.makeText(this, spec.getKeyUrl, Toast.LENGTH_LONG).show() }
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

    private fun setupCustomProvidersStudio() {
        binding.chipPresetOpenRouter.setOnClickListener {
            fillCustomPreset("OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini,anthropic/claude-3.5-sonnet")
        }
        binding.chipPresetOpenCodeZen.setOnClickListener {
            fillCustomPreset("OpenCode Zen", "https://opencode.ai/zen/v1", "claude-sonnet-4,gpt-5-mini")
        }
        binding.chipPresetDeepSeek.setOnClickListener {
            fillCustomPreset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat,deepseek-reasoner")
        }
        binding.chipPresetTogether.setOnClickListener {
            fillCustomPreset("Together AI", "https://api.together.xyz/v1", "meta-llama/Llama-3.3-70B-Instruct-Turbo")
        }

        binding.btnTestCustomProvider.setOnClickListener {
            val baseUrl = binding.etCustomBaseUrl.text?.toString()?.trim().orEmpty()
            val rawKey = binding.etCustomApiKey.text?.toString()?.trim().orEmpty()
            val models = parseModelIds(binding.etCustomModelIds.text?.toString().orEmpty())
            val effectiveKey = resolveEffectiveCustomKey(rawKey)
            if (baseUrl.isBlank()) {
                showCustomFeedback(false, "أدخل رابط Base URL أولاً.")
                return@setOnClickListener
            }
            binding.btnTestCustomProvider.isEnabled = false
            showCustomFeedback(true, "جارٍ اختبار الاتصال بـ $baseUrl…")
            lifecycleScope.launch {
                runCatching { app.api.testCustomProvider(baseUrl, effectiveKey, models.firstOrNull()) }
                    .onSuccess { res ->
                        if (res.ok) {
                            if (models.isEmpty() && res.discoveredModels.isNotEmpty()) {
                                binding.etCustomModelIds.setText(res.discoveredModels.take(6).joinToString(", "))
                            }
                            showCustomFeedback(true, "✓ ${res.message} (${res.latencyMs}ms)")
                        } else {
                            showCustomFeedback(false, "✗ ${res.message}")
                        }
                    }
                    .onFailure { err ->
                        showCustomFeedback(false, "✗ تعذّر الاختبار: ${err.message}")
                    }
                binding.btnTestCustomProvider.isEnabled = true
            }
        }

        binding.btnSaveCustomProvider.setOnClickListener {
            val label = binding.etCustomProviderName.text?.toString()?.trim().orEmpty()
            val baseUrl = binding.etCustomBaseUrl.text?.toString()?.trim().orEmpty()
            val rawKey = binding.etCustomApiKey.text?.toString()?.trim().orEmpty()
            val models = parseModelIds(binding.etCustomModelIds.text?.toString().orEmpty())
            if (label.isBlank() || baseUrl.isBlank()) {
                showCustomFeedback(false, "أدخل الاسم ورابط Base URL على الأقل.")
                return@setOnClickListener
            }
            val effectiveKey = resolveEffectiveCustomKey(rawKey)
            val id = editingCustomProviderId ?: slugifyProviderId(label)
            val item = CustomProviderItem(
                id = id,
                label = label,
                baseUrl = baseUrl,
                apiKey = effectiveKey,
                modelIds = models,
                enabled = true,
            )
            saveCustomProviderLocal(item)
            app.keyStore.saveApiKey("CUSTOM_BASE_URL", baseUrl)
            if (effectiveKey.isNotBlank()) app.keyStore.saveApiKey("CUSTOM_API_KEY", effectiveKey)
            app.keyStore.bumpKeysRevision()
            editingCustomProviderId = null
            binding.etCustomProviderName.text?.clear()
            binding.etCustomBaseUrl.text?.clear()
            binding.etCustomApiKey.text?.clear()
            binding.etCustomModelIds.text?.clear()
            renderSavedCustomProviders()
            showCustomFeedback(true, "✓ تم حفظ المزود \"$label\" وتشفيره.")
            lifecycleScope.launch {
                runCatching { app.api.saveCustomProvider(item) }
                    .onSuccess {
                        showCustomFeedback(true, "✓ تم حفظ \"$label\" ومزامنته مع النواة.")
                    }
                    .onFailure { err ->
                        showCustomFeedback(false, "تم الحفظ محلياً؛ المزامنة معلّقة: ${err.message}")
                    }
            }
        }
    }

    private fun fillCustomPreset(name: String, baseUrl: String, models: String) {
        editingCustomProviderId = null
        binding.etCustomProviderName.setText(name)
        binding.etCustomBaseUrl.setText(baseUrl)
        binding.etCustomModelIds.setText(models)
        showCustomFeedback(true, "تم تعبئة إعدادات $name — أضف API Key ثم اختبر أو احفظ.")
    }

    private fun resolveEffectiveCustomKey(typed: String): String {
        if (typed.isNotBlank() && !typed.contains("••••")) return typed
        val editId = editingCustomProviderId ?: return ""
        return loadCustomProvidersLocal().firstOrNull { it.id == editId }?.apiKey.orEmpty()
    }

    private fun parseModelIds(raw: String): List<String> =
        raw.split(',', '\n', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun slugifyProviderId(label: String): String {
        val clean = label.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_')
        return if (clean.isNotBlank()) "custom_$clean" else "custom_${UUID.randomUUID().toString().take(8)}"
    }

    private fun showCustomFeedback(ok: Boolean, msg: String) {
        binding.tvCustomProviderTestResult.visibility = View.VISIBLE
        binding.tvCustomProviderTestResult.setTextColor(if (ok) 0xFF34D399.toInt() else 0xFFF87171.toInt())
        binding.tvCustomProviderTestResult.text = msg
    }

    private fun loadCustomProvidersLocal(): List<CustomProviderItem> {
        return runCatching {
            val arr = JSONArray(app.keyStore.getCustomProvidersJson())
            val out = ArrayList<CustomProviderItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val models = ArrayList<String>()
                o.optJSONArray("model_ids")?.let { ma ->
                    for (j in 0 until ma.length()) models.add(ma.optString(j))
                }
                val key = o.optString("api_key", "")
                out.add(
                    CustomProviderItem(
                        id = o.optString("id", ""),
                        label = o.optString("label", ""),
                        baseUrl = o.optString("base_url", ""),
                        apiKey = key,
                        hasApiKey = key.isNotBlank(),
                        modelIds = models,
                        enabled = o.optBoolean("enabled", true),
                    ),
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun saveCustomProviderLocal(item: CustomProviderItem) {
        val list = loadCustomProvidersLocal().toMutableList()
        val idx = list.indexOfFirst { it.id == item.id }
        if (idx >= 0) list[idx] = item else list.add(item)
        persistCustomProvidersLocal(list)
    }

    private fun deleteCustomProviderLocal(id: String) {
        val list = loadCustomProvidersLocal().filterNot { it.id == id }
        persistCustomProvidersLocal(list)
    }

    private fun persistCustomProvidersLocal(list: List<CustomProviderItem>) {
        val arr = JSONArray()
        for (p in list) {
            val models = JSONArray()
            p.modelIds.forEach { models.put(it) }
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("label", p.label)
                    .put("base_url", p.baseUrl)
                    .put("api_key", p.apiKey)
                    .put("model_ids", models)
                    .put("enabled", p.enabled),
            )
        }
        app.keyStore.saveCustomProvidersJson(arr.toString())
    }

    private fun renderSavedCustomProviders() {
        val container = binding.llSavedCustomProviders
        container.removeAllViews()
        val providers = loadCustomProvidersLocal()
        if (providers.isEmpty()) return

        val dp = resources.displayMetrics.density
        for (p in providers) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_key_input)
                val pad = (10 * dp).toInt()
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = (8 * dp).toInt() }
            }
            val title = TextView(this).apply {
                text = "${p.label} • ${if (p.hasApiKey) "مفتاح محفوظ" else "بدون مفتاح"}"
                setTextColor(0xFFF8FAFC.toInt())
                textSize = 12.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val sub = TextView(this).apply {
                text = "${p.baseUrl}\n${if (p.modelIds.isEmpty()) "بدون موديلات محددة" else p.modelIds.joinToString(", ")}"
                setTextColor(0xFF94A3B8.toInt())
                textSize = 11f
                textDirection = View.TEXT_DIRECTION_LTR
            }
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = (6 * dp).toInt() }
            }
            val btnEdit = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "تعديل"
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(0, (34 * dp).toInt(), 1f).apply { marginEnd = (6 * dp).toInt() }
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    editingCustomProviderId = p.id
                    binding.etCustomProviderName.setText(p.label)
                    binding.etCustomBaseUrl.setText(p.baseUrl)
                    binding.etCustomApiKey.setText(if (p.hasApiKey) "••••••••" else "")
                    binding.etCustomModelIds.setText(p.modelIds.joinToString(", "))
                }
            }
            val btnTest = MaterialButton(this).apply {
                text = "اختبار"
                textSize = 11f
                setTextColor(0xFF2DD4BF.toInt())
                backgroundTintList = ColorStateList.valueOf(0xFF1A2E35.toInt())
                cornerRadius = (10 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(0, (34 * dp).toInt(), 1f).apply { marginEnd = (6 * dp).toInt() }
                insetTop = 0
                insetBottom = 0
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    showCustomFeedback(true, "جارٍ اختبار ${p.label}…")
                    lifecycleScope.launch {
                        runCatching { app.api.testCustomProvider(p.baseUrl, p.apiKey, p.modelIds.firstOrNull()) }
                            .onSuccess { res ->
                                showCustomFeedback(res.ok, if (res.ok) "✓ ${p.label}: ${res.message} (${res.latencyMs}ms)" else "✗ ${p.label}: ${res.message}")
                            }
                            .onFailure { err -> showCustomFeedback(false, "✗ ${err.message}") }
                    }
                }
            }
            val btnDelete = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "حذف"
                textSize = 11f
                setTextColor(0xFFF87171.toInt())
                layoutParams = LinearLayout.LayoutParams(0, (34 * dp).toInt(), 1f)
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    deleteCustomProviderLocal(p.id)
                    renderSavedCustomProviders()
                    lifecycleScope.launch { runCatching { app.api.deleteCustomProvider(p.id) } }
                    Toast.makeText(this@ApiKeysSettingsActivity, "تم حذف ${p.label}", Toast.LENGTH_SHORT).show()
                }
            }
            actions.addView(btnEdit)
            actions.addView(btnTest)
            actions.addView(btnDelete)
            row.addView(title)
            row.addView(sub)
            row.addView(actions)
            container.addView(row)
        }
    }

    private fun setupLanguageAndVoiceControls() {
        updateLanguageButtonsUi()
        binding.btnLangAr.setOnClickListener { switchAppLanguage(LocaleHelper.LANG_AR) }
        binding.btnLangEn.setOnClickListener { switchAppLanguage(LocaleHelper.LANG_EN) }
        binding.btnSelectVoice.setOnClickListener { showVoicePickerDialog() }
    }

    private fun updateLanguageButtonsUi() {
        val isAr = LocaleHelper.isArabic(this)
        binding.btnLangAr.alpha = if (isAr) 1f else 0.6f
        binding.btnLangEn.alpha = if (!isAr) 1f else 0.6f
    }

    private fun switchAppLanguage(lang: String) {
        LocaleHelper.applyAndPersist(this, lang)
        updateLanguageButtonsUi()
        lifecycleScope.launch {
            runCatching { app.api.updateUiConfig(language = lang) }
        }
        recreate()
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
                binding.etDefaultVoice.setText(chosen.id)
                binding.btnSelectVoice.text = "الصوت: ${if (isAr) chosen.labelAr else chosen.labelEn}"
                lifecycleScope.launch {
                    runCatching { app.api.updateUiConfig(defaultVoice = chosen.id) }
                }
                Toast.makeText(this, "تم حفظ الصوت: ${if (isAr) chosen.labelAr else chosen.labelEn}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun saveSingleKey(holder: ProviderCardHolder, cleanedKey: String) {
        app.keyStore.saveApiKey(holder.spec.envKey, cleanedKey)
        app.keyStore.bumpKeysRevision()
        autoSelectProviderIfNeeded(holder.spec, force = false)
        holder.revealed = false
        applyCardVisualState(holder)
        updateHeaderVaultBadge()
        Toast.makeText(this, "✓ تم تشفير وحفظ ${holder.spec.displayName}", Toast.LENGTH_SHORT).show()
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
        throw lastError ?: IllegalStateException("فشلت المزامنة مع النواة المحلية")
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
        card.tvTestResult.text = "جارٍ اختبار ${holder.spec.displayName}…"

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
                        card.btnTestProvider.text = "إعادة"
                    }
                    applyCardVisualState(holder)
                }
                .onFailure { err ->
                    holder.verifiedOk = false
                    card.tvTestResult.setTextColor(0xFFF87171.toInt())
                    card.tvTestResult.text = "✗ ${err.message}"
                    card.btnTestProvider.text = "إعادة"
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
                card.tvStatusPill.text = "● متصل"
                card.tvStatusPill.setBackgroundResource(R.drawable.bg_status_connected)
                card.tvStatusPill.setTextColor(0xFF34D399.toInt())
            }
            localSaved -> {
                card.tvStatusPill.text = "✓ مشفّر"
                card.tvStatusPill.setBackgroundResource(R.drawable.bg_status_connected)
                card.tvStatusPill.setTextColor(0xFF38BDF8.toInt())
            }
            else -> {
                card.tvStatusPill.text = "غير مفعّل"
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
        binding.tvVaultBadge.text = "$count محفوظ • AES-256"
    }

    private fun loadAdvancedFields() {
        binding.etCustomBaseUrl.setText(app.keyStore.getRawKey("CUSTOM_BASE_URL").orEmpty())
        binding.etCustomApiKey.setText(app.keyStore.getMaskedKey("CUSTOM_API_KEY").orEmpty())
        binding.etTelegramChatId.setText(app.keyStore.getRawKey("TELEGRAM_CHAT_ID").orEmpty())
        binding.etBaseUrl.setText(app.keyStore.getBaseUrl())
        val voice = app.keyStore.getDefaultVoice()
        binding.etDefaultVoice.setText(voice)
        binding.btnSelectVoice.text = "الصوت: ${PezoVoiceCatalog.labelFor(voice, LocaleHelper.isArabic(this))}"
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
        val voice = binding.etDefaultVoice.text?.toString()?.trim().orEmpty()
        app.keyStore.setDefaultVoice(voice)

        refreshAllCardStates()

        val toSync = app.keyStore.exportNonEmptyKeysForLocalSync()
        binding.btnSaveKeys.isEnabled = false
        lifecycleScope.launch {
            if (voice.isNotEmpty()) {
                runCatching { app.api.updateUiConfig(defaultVoice = voice) }
            }
            if (toSync.isEmpty()) {
                Toast.makeText(this@ApiKeysSettingsActivity, "تم حفظ الإعدادات بأمان", Toast.LENGTH_SHORT).show()
            } else {
                runCatching { syncKeysWithCoreRetry(toSync) }
                    .onSuccess { coreStatus ->
                        coreStatusMap = coreStatus
                        refreshAllCardStates()
                        Toast.makeText(
                            this@ApiKeysSettingsActivity,
                            "✓ تم تشفير ومزامنة ${app.keyStore.configuredProviderCount()} مفاتيح مع النواة!",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    .onFailure { err ->
                        Toast.makeText(
                            this@ApiKeysSettingsActivity,
                            "تم التشفير محلياً؛ المزامنة معلّقة: ${err.message}",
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
        binding.tvSyncOutput.text = "جارٍ مزامنة pezo_brain.db و state.json…"
        lifecycleScope.launch {
            runCatching { BrainSyncManager(this@ApiKeysSettingsActivity, app.api).snapshotFromCore() }
                .onSuccess { report ->
                    binding.tvSyncOutput.setTextColor(0xFF34D399.toInt())
                    binding.tvSyncOutput.text =
                        "✓ تمت المزامنة: ${report.brainBytes} بايت • sha256=${report.sha256Prefix}…"
                }
                .onFailure { err ->
                    binding.tvSyncOutput.setTextColor(0xFFF87171.toInt())
                    binding.tvSyncOutput.text = "فشلت المزامنة: ${err.message}"
                }
            binding.btnSyncBrain.isEnabled = true
        }
    }

    private fun setupBackupAndUpdateControls() {
        binding.tvCurrentVersion.text = "الإصدار الحالي: v${BuildConfig.VERSION_NAME}"
        binding.btnExportBackup.setOnClickListener {
            exportBackupLauncher.launch(BackupRestoreHelper.suggestedBackupFilename())
        }
        binding.btnImportBackup.setOnClickListener {
            importBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
        }
        binding.btnCheckUpdates.setOnClickListener {
            checkAppUpdates()
        }
    }

    private fun performBackupExport(destUri: Uri) {
        binding.btnExportBackup.isEnabled = false
        binding.tvBackupStatus.visibility = View.VISIBLE
        binding.tvBackupStatus.setTextColor(0xFF94A3B8.toInt())
        binding.tvBackupStatus.text = "جارٍ تجهيز النسخة الاحتياطية (بدون مفاتيح API)…"

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = runCatching { app.api.exportBackupZip() }
                        .getOrElse { BackupRestoreHelper.buildLocalFallbackBackupZip(this@ApiKeysSettingsActivity, app.keyStore) }
                    contentResolver.openOutputStream(destUri)?.use { os ->
                        os.write(bytes)
                        os.flush()
                    } ?: error("تعذّر فتح مسار الحفظ المختار")
                    bytes.size
                }
            }
            result.onSuccess { sizeBytes ->
                val kb = (sizeBytes / 1024.0).coerceAtLeast(0.1)
                binding.tvBackupStatus.setTextColor(0xFF34D399.toInt())
                binding.tvBackupStatus.text = String.format(
                    Locale.US,
                    "✓ تم تصدير النسخة الاحتياطية بأمان (%.1f KB) بدون أي مفاتيح API.",
                    kb,
                )
            }.onFailure { err ->
                binding.tvBackupStatus.setTextColor(0xFFF87171.toInt())
                binding.tvBackupStatus.text = "✗ فشل التصدير: ${err.message}"
            }
            binding.btnExportBackup.isEnabled = true
        }
    }

    private fun confirmAndRestoreBackup(srcUri: Uri) {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(srcUri)?.use { it.readBytes() }
                        ?: error("تعذّر قراءة الملف")
                }
            }
            val bytes = loaded.getOrElse { err ->
                binding.tvBackupStatus.visibility = View.VISIBLE
                binding.tvBackupStatus.setTextColor(0xFFF87171.toInt())
                binding.tvBackupStatus.text = "✗ ${err.message}"
                return@launch
            }
            val check = BackupRestoreHelper.validateBackupZip(bytes)
            if (!check.valid) {
                binding.tvBackupStatus.visibility = View.VISIBLE
                binding.tvBackupStatus.setTextColor(0xFFF87171.toInt())
                binding.tvBackupStatus.text = "✗ ${check.error}"
                return@launch
            }

            MaterialAlertDialogBuilder(this@ApiKeysSettingsActivity)
                .setTitle("استعادة نسخة احتياطية")
                .setMessage(
                    "سيتم استعادة البيانات التالية (${check.entries.size} ملفات):\n${check.entries.joinToString("، ")}\n\nلن تُستبدل مفاتيح API المحفوظة محلياً. هل تريد المتابعة؟",
                )
                .setPositiveButton("استعادة الآن") { _, _ ->
                    binding.btnImportBackup.isEnabled = false
                    binding.tvBackupStatus.visibility = View.VISIBLE
                    binding.tvBackupStatus.setTextColor(0xFF94A3B8.toInt())
                    binding.tvBackupStatus.text = "جارٍ التحقق والاستعادة…"
                    lifecycleScope.launch {
                        val coreReport = runCatching { app.api.importBackupZip(bytes) }.getOrNull()
                        val localOk = withContext(Dispatchers.IO) {
                            BackupRestoreHelper.applyNonSecretUiConfigFromZip(
                                this@ApiKeysSettingsActivity,
                                bytes,
                                app.keyStore,
                            )
                        }
                        if (coreReport != null) {
                            binding.tvBackupStatus.setTextColor(0xFF34D399.toInt())
                            binding.tvBackupStatus.text =
                                "✓ تمت الاستعادة بنجاح (${coreReport.nodesCount} عقد ذاكرة • ${coreReport.sessionsCount} محادثات • ${coreReport.skillsCount} مهارات)."
                        } else if (localOk) {
                            binding.tvBackupStatus.setTextColor(0xFF34D399.toInt())
                            binding.tvBackupStatus.text = "✓ تمت استعادة المظهر والمهام المجدولة محلياً (مُعطّلة افتراضياً للأمان)."
                        } else {
                            binding.tvBackupStatus.setTextColor(0xFFF87171.toInt())
                            binding.tvBackupStatus.text = "✗ تعذّر تطبيق النسخة الاحتياطية على النواة."
                        }
                        binding.btnImportBackup.isEnabled = true
                    }
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }
    }

    private fun checkAppUpdates() {
        binding.btnCheckUpdates.isEnabled = false
        binding.tvUpdateStatus.visibility = View.VISIBLE
        binding.tvUpdateStatus.setTextColor(0xFF94A3B8.toInt())
        binding.tvUpdateStatus.text = "جارٍ فحص آخر إصدار على GitHub…"

        lifecycleScope.launch {
            runCatching { UpdateChecker.checkLatestRelease(BuildConfig.VERSION_NAME) }
                .onSuccess { res ->
                    if (res.updateAvailable) {
                        binding.tvUpdateStatus.setTextColor(0xFF34D399.toInt())
                        binding.tvUpdateStatus.text = "🎉 يتوفر إصدار جديد: ${res.latest.tagName}"
                        val targetUrl = res.latest.apkDownloadUrl ?: res.latest.htmlUrl
                        val notes = res.latest.notes.ifBlank { "تحسينات عامة وإصلاحات." }.take(900)
                        MaterialAlertDialogBuilder(this@ApiKeysSettingsActivity)
                            .setTitle("تحديث جديد متاح • ${res.latest.tagName}")
                            .setMessage("الإصدار الحالي: v${res.currentVersion}\nالإصدار الأحدث: ${res.latest.tagName}\n\n$notes")
                            .setPositiveButton("تحميل التحديث (APK)") { _, _ ->
                                runCatching {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                                }.onFailure {
                                    Toast.makeText(this@ApiKeysSettingsActivity, targetUrl, Toast.LENGTH_LONG).show()
                                }
                            }
                            .setNegativeButton("لاحقاً", null)
                            .show()
                    } else {
                        binding.tvUpdateStatus.setTextColor(0xFF34D399.toInt())
                        binding.tvUpdateStatus.text = "✓ لديك أحدث إصدار (v${res.currentVersion})."
                    }
                }
                .onFailure { err ->
                    binding.tvUpdateStatus.setTextColor(0xFFFBBF24.toInt())
                    binding.tvUpdateStatus.text = "تعذّر فحص التحديثات: ${err.message}"
                }
            binding.btnCheckUpdates.isEnabled = true
        }
    }

    private fun readClipboardText(): String? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        return clip.getItemAt(0).coerceToText(this)?.toString()?.trim()
    }
}
