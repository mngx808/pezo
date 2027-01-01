package com.pezo.agent.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.pezo.agent.PezoApp
import com.pezo.agent.R
import com.pezo.agent.api.ModelPresetItem
import com.pezo.agent.databinding.SheetModelPickerBinding
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * Reusable binder for `sheet_model_picker.xml` supporting Gemini, NVIDIA NIM
 * (MiniMax / GLM / Kimi / Nemotron / DeepSeek / Qwen / Llama), Groq, custom model IDs,
 * and Thinking / Reasoning Effort controls (`off` / `low` / `medium` / `high`).
 */
class ModelPickerBinder(
    private val context: Context,
    private val binding: SheetModelPickerBinding,
    initialProvider: String,
    initialModel: String,
    initialThinking: String,
    presets: List<ModelPresetItem> = defaultPresets(),
    private val onApply: (provider: String, model: String, thinking: String) -> Unit,
) {
    private var selectedProvider: String = normalizeProvider(initialProvider)
    private var selectedModel: String = initialModel.trim().ifEmpty { "gemini-3.5-flash-lite" }
    private var selectedThinking: String = normalizeThinking(initialThinking)
    private var allPresets: List<ModelPresetItem> = presets

    init {
        bindInitialState()
        bindListeners()
        renderPresets()
    }

    fun updatePresets(presets: List<ModelPresetItem>) {
        if (presets.isNotEmpty()) {
            allPresets = presets
            renderPresets()
        }
    }

    private fun bindInitialState() {
        when (selectedThinking) {
            "off" -> binding.chipThinkOff.isChecked = true
            "low" -> binding.chipThinkLow.isChecked = true
            "high" -> binding.chipThinkHigh.isChecked = true
            else -> binding.chipThinkMed.isChecked = true
        }
        when (selectedProvider) {
            "openrouter" -> binding.chipProvOpenRouter.isChecked = true
            "openai" -> binding.chipProvOpenAi.isChecked = true
            "anthropic" -> binding.chipProvAnthropic.isChecked = true
            "nvidia" -> binding.chipProvNvidia.isChecked = true
            "groq" -> binding.chipProvGroq.isChecked = true
            "xai" -> binding.chipProvXai.isChecked = true
            "custom" -> binding.chipProvCustom.isChecked = true
            else -> binding.chipProvGemini.isChecked = true
        }
        val matchesPreset = allPresets.any { it.id.equals(selectedModel, ignoreCase = true) }
        if (!matchesPreset && selectedModel.isNotBlank()) {
            binding.etCustomModelId.setText(selectedModel)
        }
    }

    private fun bindListeners() {
        binding.chipGroupThinking.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedThinking = when (checkedIds.firstOrNull()) {
                R.id.chipThinkOff -> "off"
                R.id.chipThinkLow -> "low"
                R.id.chipThinkHigh -> "high"
                else -> "medium"
            }
        }
        binding.chipGroupProvider.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedProvider = when (checkedIds.firstOrNull()) {
                R.id.chipProvOpenRouter -> "openrouter"
                R.id.chipProvOpenAi -> "openai"
                R.id.chipProvAnthropic -> "anthropic"
                R.id.chipProvNvidia -> "nvidia"
                R.id.chipProvGroq -> "groq"
                R.id.chipProvXai -> "xai"
                R.id.chipProvCustom -> "custom"
                else -> "gemini"
            }
            val providerModels = allPresets.filter { normalizeProvider(it.provider) == selectedProvider }
            if (providerModels.none { it.id == selectedModel } && providerModels.isNotEmpty()) {
                selectedModel = providerModels.first().id
            }
            renderPresets()
        }
        binding.btnApplyModel.setOnClickListener {
            val custom = binding.etCustomModelId.text?.toString()?.trim().orEmpty()
            val finalModel = if (custom.isNotEmpty()) custom else selectedModel
            onApply(selectedProvider, finalModel, selectedThinking)
        }
    }

    private fun renderPresets() {
        val container = binding.llModelPresets
        container.removeAllViews()
        val dp = context.resources.displayMetrics.density
        val filtered = allPresets.filter { normalizeProvider(it.provider) == selectedProvider }

        for (preset in filtered) {
            val isSelected = preset.id.equals(selectedModel, ignoreCase = true) &&
                binding.etCustomModelId.text.isNullOrBlank()

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = (8 * dp).toInt()
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 14 * dp
                    setColor(if (isSelected) 0xFF1E3A5F.toInt() else 0xFF111827.toInt())
                    setStroke(
                        (1.5f * dp).toInt(),
                        if (isSelected) 0xFF38BDF8.toInt() else 0xFF26334F.toInt(),
                    )
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedModel = preset.id
                    binding.etCustomModelId.setText("")
                    renderPresets()
                }
            }

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvLabel = TextView(context).apply {
                text = preset.label
                setTextColor(0xFFF1F5F9.toInt())
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val tvId = TextView(context).apply {
                text = preset.id
                setTextColor(0xFF94A3B8.toInt())
                textSize = 11f
            }
            textCol.addView(tvLabel)
            textCol.addView(tvId)
            row.addView(textCol)

            if (preset.badge.isNotBlank() || preset.supportsThinking) {
                val badge = TextView(context).apply {
                    text = if (preset.supportsThinking) "${preset.badge} • Think" else preset.badge
                    setTextColor(if (preset.supportsThinking) 0xFFC084FC.toInt() else 0xFF38BDF8.toInt())
                    textSize = 10f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setPadding((8 * dp).toInt(), (3 * dp).toInt(), (8 * dp).toInt(), (3 * dp).toInt())
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 99 * dp
                        setColor(0xFF1E293B.toInt())
                    }
                }
                row.addView(badge)
            }

            container.addView(row)
        }
    }

    companion object {
        fun normalizeProvider(p: String): String = when (p.trim().lowercase()) {
            "openrouter", "open_router" -> "openrouter"
            "openai", "open_ai", "gpt" -> "openai"
            "anthropic", "claude" -> "anthropic"
            "nvidia", "nim", "nvidia_nim" -> "nvidia"
            "groq" -> "groq"
            "xai", "grok" -> "xai"
            "custom", "openai_compatible" -> "custom"
            else -> "gemini"
        }

        fun normalizeThinking(t: String): String = when (t.trim().lowercase()) {
            "off", "none", "0" -> "off"
            "low" -> "low"
            "high" -> "high"
            else -> "medium"
        }

        fun displayModelName(modelId: String): String {
            defaultPresets().firstOrNull { it.id.equals(modelId, ignoreCase = true) }?.let {
                return it.label
            }
            return modelId.substringAfterLast('/').ifBlank { modelId }
        }

        fun displayThinkingLabel(effort: String): String = when (normalizeThinking(effort)) {
            "off" -> "Off"
            "low" -> "Low"
            "high" -> "High"
            else -> "Med"
        }

        fun defaultPresets(): List<ModelPresetItem> = listOf(
            ModelPresetItem("qwen/qwen4-35b-a3b", "Qwen4 35B", "nvidia", true, "Verified"),
            ModelPresetItem("nvidia/nemotron-3.5-lightning-30b-a3b", "Nemotron 3.5 Lightning", "nvidia", true, "Fast"),
            ModelPresetItem("nvidia/nemotron-3.5-super-vl-120b-a12b", "Nemotron 3.5 Super VL", "nvidia", true, "Vision"),
            ModelPresetItem("nvidia/nemotron-3-nano-omni-30b-a3b-reasoning", "Nemotron 3 Omni", "nvidia", true, "Omni"),
            ModelPresetItem("nvidia/nemotron-3-ultra-550b-a55b", "Nemotron 3 Ultra 550B", "nvidia", true, "Ultra"),
            ModelPresetItem("poolside/laguna-xs-2.1", "Laguna XS 2.1", "nvidia", false, "Code"),
            ModelPresetItem("thinkingmachines/inkling-2-small", "Inkling 2 Small", "nvidia", true, "Think"),
            ModelPresetItem("thinkingmachines/inkling-2-mini", "Inkling 2 Mini", "nvidia", true, "Mini"),
            ModelPresetItem("gemini-3.5-flash-lite", "Gemini 3.5 Flash Lite", "gemini", true, "Fast"),
            ModelPresetItem("gemini-2.5-flash", "Gemini 2.5 Flash", "gemini", true, "Balanced"),
            ModelPresetItem("gemini-2.5-pro", "Gemini 2.5 Pro", "gemini", true, "Best"),
            ModelPresetItem("openai/gpt-oss-120b", "GPT-OSS 120B", "groq", true, "Ultra-Fast"),
            ModelPresetItem("qwen/qwen3.8-27b", "Groq Qwen 3.8 27B", "groq", true, "Think"),
            ModelPresetItem("llama-3.3-70b-versatile", "Groq Llama 3.3 70B", "groq", false, "Fast"),
            ModelPresetItem("anthropic/claude-sonnet-4", "Claude Sonnet 4 (OR)", "openrouter", true, "Flagship"),
            ModelPresetItem("openai/gpt-4.1", "GPT-4.1 (OR)", "openrouter", false, "OpenAI"),
            ModelPresetItem("deepseek/deepseek-r1:free", "DeepSeek R1 Free (OR)", "openrouter", true, "Free"),
            ModelPresetItem("google/gemini-2.5-pro", "Gemini 2.5 Pro (OR)", "openrouter", true, "Google"),
            ModelPresetItem("gpt-4.1", "GPT-4.1", "openai", false, "Flagship"),
            ModelPresetItem("gpt-4.1-mini", "GPT-4.1 Mini", "openai", false, "Fast"),
            ModelPresetItem("o4-mini", "OpenAI o4-mini", "openai", true, "Reason"),
            ModelPresetItem("claude-sonnet-4-20250514", "Claude Sonnet 4", "anthropic", true, "Claude"),
            ModelPresetItem("claude-3-7-sonnet-20250219", "Claude 3.7 Sonnet", "anthropic", true, "Think"),
            ModelPresetItem("claude-3-5-haiku-20241022", "Claude 3.5 Haiku", "anthropic", false, "Fast"),
            ModelPresetItem("grok-3-mini", "Grok 3 Mini", "xai", true, "xAI"),
            ModelPresetItem("grok-3", "Grok 3", "xai", false, "xAI"),
        )
    }
}

class ModelPickerBottomSheet(
    private val onApplied: () -> Unit = {},
) : BottomSheetDialogFragment() {

    private var _binding: SheetModelPickerBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = SheetModelPickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val app = requireActivity().application as PezoApp
        val baseBottom = binding.sheetModelBottomBar.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.sheetModelRoot) { _, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.sheetModelBottomBar.setPadding(
                binding.sheetModelBottomBar.paddingLeft,
                binding.sheetModelBottomBar.paddingTop,
                binding.sheetModelBottomBar.paddingRight,
                baseBottom + max(nav.bottom, ime.bottom),
            )
            insets
        }

        val binder = ModelPickerBinder(
            context = requireContext(),
            binding = binding,
            initialProvider = app.keyStore.getSelectedProvider(),
            initialModel = app.keyStore.getSelectedModel(),
            initialThinking = app.keyStore.getThinkingEffort(),
        ) { provider, model, thinking ->
            app.keyStore.setSelectedProvider(provider)
            app.keyStore.setSelectedModel(model)
            app.keyStore.setThinkingEffort(thinking)
            onApplied()
            dismiss()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { app.api.listModels() }
                .onSuccess { presets -> binder.updatePresets(presets) }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
