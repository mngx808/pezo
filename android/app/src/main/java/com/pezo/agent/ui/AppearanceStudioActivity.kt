package com.pezo.agent.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.pezo.agent.PezoApp
import com.pezo.agent.api.UiConfigItem
import com.pezo.agent.databinding.ActivityAppearanceStudioBinding
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Arabic-first Appearance Studio (استوديو المظهر والألوان) synced bidirectionally
 * with `SecureKeyStore` and `pezo-core` `/app/ui-config` (`update_ui_config`).
 */
class AppearanceStudioActivity : AppCompatActivity() {

    internal lateinit var binding: ActivityAppearanceStudioBinding
    private val app get() = application as PezoApp
    internal var draftConfig: UiConfigItem = UiConfigItem()
    private var suppressSwitchCallbacks = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAppearanceStudioBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySafeSystemBarInsets(binding.studioAppBar, binding.studioBottomBar)
        binding.toolbarStudio.setNavigationOnClickListener { finish() }

        draftConfig = PezoThemeEngine.loadCachedConfig(app.keyStore)
        setupControls()
        renderAccentSwatches()
        applyLivePreview()

        lifecycleScope.launch {
            runCatching { app.api.getUiConfig() }.onSuccess { remote ->
                draftConfig = remote
                PezoThemeEngine.cacheConfig(app.keyStore, remote)
                applyLivePreview()
            }
        }
    }

    private fun setupControls() {
        binding.btnStudioReset.setOnClickListener {
            draftConfig = UiConfigItem(language = draftConfig.language, defaultVoice = draftConfig.defaultVoice)
            applyLivePreview()
            lifecycleScope.launch {
                runCatching { app.api.updateUiConfig(reset = true) }.onSuccess {
                    draftConfig = it
                    PezoThemeEngine.cacheConfig(app.keyStore, it)
                    applyLivePreview()
                }
            }
            Toast.makeText(this, "تمت استعادة المظهر الافتراضي (أبيض نقي Paper)", Toast.LENGTH_SHORT).show()
        }

        // Mascot state live testers
        binding.chipMascotIdle.setOnClickListener { binding.studioMascotPreview.setState(PezoMascotView.MascotState.IDLE) }
        binding.chipMascotThinking.setOnClickListener { binding.studioMascotPreview.setState(PezoMascotView.MascotState.THINKING) }
        binding.chipMascotSpeaking.setOnClickListener { binding.studioMascotPreview.setState(PezoMascotView.MascotState.SPEAKING) }
        binding.chipMascotError.setOnClickListener { binding.studioMascotPreview.setState(PezoMascotView.MascotState.ERROR) }

        // Theme presets
        binding.btnThemePaper.setOnClickListener { selectPreset("paper", "#4F46E5", "#0D9488") }
        binding.btnThemeIvory.setOnClickListener { selectPreset("ivory", "#B45309", "#0F766E") }
        binding.btnThemeSky.setOnClickListener { selectPreset("sky", "#2563EB", "#0284C7") }
        binding.btnThemeObsidian.setOnClickListener { selectPreset("obsidian", "#7C6AFF", "#2DD4BF") }
        binding.btnThemeEmerald.setOnClickListener { selectPreset("emerald", "#10B981", "#34D399") }

        binding.switchAutoSystemTheme.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            draftConfig = draftConfig.copy(followSystemTheme = checked)
            applyLivePreview()
        }

        // Bubble style
        binding.btnBubbleRounded.setOnClickListener { selectBubbleStyle("rounded") }
        binding.btnBubbleFlat.setOnClickListener { selectBubbleStyle("flat") }
        binding.btnBubbleBordered.setOnClickListener { selectBubbleStyle("bordered") }

        // Density
        binding.btnDensityComfortable.setOnClickListener { selectDensity("comfortable") }
        binding.btnDensityCompact.setOnClickListener { selectDensity("compact") }

        // Font scale (0..50 -> 0.85..1.35)
        binding.seekFontScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val scale = 0.85f + (progress / 100f)
                draftConfig = draftConfig.copy(fontScale = scale)
                binding.tvFontScaleValue.text = "${(scale * 100).roundToInt()}%"
                binding.tvPreviewUserBubble.textSize = 13.5f * scale
                binding.tvPreviewAgentBubble.textSize = 13.5f * scale
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Interactive mascot toggle
        binding.switchShowMascot.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            draftConfig = draftConfig.copy(showMascot = checked)
            binding.studioMascotPreview.visibility = if (checked) View.VISIBLE else View.GONE
        }

        binding.btnStudioSave.setOnClickListener { saveAndSyncConfig() }
    }

    internal fun selectPreset(preset: String, primaryHex: String, accentHex: String) {
        draftConfig = draftConfig.copy(
            themePreset = preset,
            primaryColor = primaryHex,
            accentColor = accentHex,
            followSystemTheme = false,
        )
        applyLivePreview()
    }

    internal fun selectBubbleStyle(style: String) {
        draftConfig = draftConfig.copy(bubbleStyle = style)
        applyLivePreview()
    }

    internal fun selectDensity(density: String) {
        draftConfig = draftConfig.copy(density = density)
        applyLivePreview()
    }

    private fun renderAccentSwatches() {
        val box = binding.llAccentSwatches
        box.removeAllViews()
        val dp = resources.displayMetrics.density
        val size = (38 * dp).toInt()
        for ((hex, label) in PezoThemeEngine.ACCENT_SWATCHES) {
            val c = Color.parseColor(hex)
            val selected = draftConfig.accentColor.equals(hex, ignoreCase = true)
            val swatch = View(this).apply {
                contentDescription = label
                background = PezoThemeEngine.createCircleDrawable(
                    fill = c,
                    stroke = if (selected) Color.BLACK else Color.WHITE,
                    strokePx = if (selected) (3 * dp).toInt() else (1 * dp).toInt(),
                )
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = (10 * dp).toInt()
                }
                setOnClickListener {
                    draftConfig = draftConfig.copy(accentColor = hex)
                    renderAccentSwatches()
                    applyLivePreview()
                }
            }
            box.addView(swatch)
        }
    }

    internal fun applyLivePreview() {
        val colors = PezoThemeEngine.resolve(draftConfig, PezoThemeEngine.isSystemNightMode(this))
        val dp = resources.displayMetrics.density

        binding.rootAppearanceStudio.setBackgroundColor(colors.bg)
        binding.studioAppBar.setBackgroundColor(colors.surface)
        binding.toolbarStudio.setTitleTextColor(colors.textPrimary)
        binding.toolbarStudio.navigationIcon?.setTint(colors.textPrimary)
        binding.btnStudioReset.setTextColor(colors.primary)
        binding.studioBottomBar.setBackgroundColor(colors.surface)
        binding.btnStudioSave.backgroundTintList = ColorStateList.valueOf(colors.primary)
        PezoThemeEngine.applySystemBarAppearance(this, colors.isLight)

        // Preview Card
        binding.cardStudioPreview.background =
            PezoThemeEngine.createRoundedBox(colors.surface, colors.stroke, 16f, dp, 1f)
        binding.tvPreviewTitle.setTextColor(colors.textPrimary)
        binding.tvPreviewSubtitle.setTextColor(colors.textSecondary)
        binding.studioMascotPreview.setAccentColor(colors.accent)
        binding.studioMascotPreview.setLightBackdrop(colors.isLight)
        binding.studioMascotPreview.visibility = if (colors.showMascot) View.VISIBLE else View.GONE

        // Live preview bubbles
        val padV = if (colors.density == "compact") (6 * dp).toInt() else (10 * dp).toInt()
        binding.tvPreviewUserBubble.background = PezoThemeEngine.createBubbleDrawable(colors, isAgent = false, dp)
        binding.tvPreviewUserBubble.setTextColor(colors.userBubbleText)
        binding.tvPreviewUserBubble.setPadding((14 * dp).toInt(), padV, (14 * dp).toInt(), padV)
        binding.tvPreviewUserBubble.textSize = 13.5f * colors.fontScale

        binding.tvPreviewAgentBubble.background = PezoThemeEngine.createBubbleDrawable(colors, isAgent = true, dp)
        binding.tvPreviewAgentBubble.setTextColor(colors.agentBubbleText)
        binding.tvPreviewAgentBubble.setPadding((14 * dp).toInt(), padV, (14 * dp).toInt(), padV)
        binding.tvPreviewAgentBubble.textSize = 13.5f * colors.fontScale

        val chipBg = PezoThemeEngine.createRoundedBox(colors.pillBg, colors.accent, 14f, dp, 1f)
        listOf(
            binding.chipMascotIdle,
            binding.chipMascotThinking,
            binding.chipMascotSpeaking,
            binding.chipMascotError,
        ).forEach { chip ->
            chip.background = chipBg.constantState?.newDrawable()?.mutate()
            chip.setTextColor(colors.accent)
        }

        // Section headers
        listOf(
            binding.tvLightThemesHeader,
            binding.tvDarkThemesHeader,
            binding.tvAccentHeader,
            binding.tvBubbleStyleHeader,
            binding.tvDensityHeader,
            binding.tvFontScaleHeader,
            binding.tvAutoThemeLabel,
            binding.tvMascotToggleLabel,
        ).forEach { it.setTextColor(colors.textPrimary) }
        binding.tvFontScaleValue.setTextColor(colors.accent)

        binding.rowAutoTheme.background = PezoThemeEngine.createRoundedBox(colors.surface, colors.stroke, 12f, dp, 1f)
        binding.rowMascotToggle.background = PezoThemeEngine.createRoundedBox(colors.surface, colors.stroke, 12f, dp, 1f)

        // Theme selection chips
        styleToggleChip(binding.btnThemePaper, draftConfig.themePreset == "paper" && !draftConfig.followSystemTheme, Color.WHITE, Color.parseColor("#0F172A"), colors.primary, dp)
        styleToggleChip(binding.btnThemeIvory, draftConfig.themePreset == "ivory" && !draftConfig.followSystemTheme, Color.parseColor("#FAF7F2"), Color.parseColor("#1F1A14"), colors.primary, dp)
        styleToggleChip(binding.btnThemeSky, draftConfig.themePreset == "sky" && !draftConfig.followSystemTheme, Color.parseColor("#F0F7FF"), Color.parseColor("#0F172A"), colors.primary, dp)
        styleToggleChip(binding.btnThemeObsidian, draftConfig.themePreset == "obsidian" && !draftConfig.followSystemTheme, Color.parseColor("#090A0F"), Color.parseColor("#F8FAFC"), colors.primary, dp)
        styleToggleChip(binding.btnThemeEmerald, draftConfig.themePreset == "emerald" && !draftConfig.followSystemTheme, Color.parseColor("#06110E"), Color.parseColor("#ECFDF5"), colors.primary, dp)

        // Bubble style chips
        styleOptionChip(binding.btnBubbleRounded, colors.bubbleStyle == "rounded", colors, dp)
        styleOptionChip(binding.btnBubbleFlat, colors.bubbleStyle == "flat", colors, dp)
        styleOptionChip(binding.btnBubbleBordered, colors.bubbleStyle == "bordered", colors, dp)

        // Density chips
        styleOptionChip(binding.btnDensityComfortable, colors.density == "comfortable", colors, dp)
        styleOptionChip(binding.btnDensityCompact, colors.density == "compact", colors, dp)

        suppressSwitchCallbacks = true
        binding.switchAutoSystemTheme.isChecked = draftConfig.followSystemTheme
        binding.switchShowMascot.isChecked = draftConfig.showMascot
        binding.seekFontScale.progress = ((colors.fontScale - 0.85f) * 100f).roundToInt().coerceIn(0, 50)
        binding.tvFontScaleValue.text = "${(colors.fontScale * 100).roundToInt()}%"
        suppressSwitchCallbacks = false
    }

    private fun styleToggleChip(tv: TextView, selected: Boolean, bg: Int, fg: Int, primary: Int, dp: Float) {
        tv.background = PezoThemeEngine.createRoundedBox(
            fill = bg,
            stroke = if (selected) primary else Color.parseColor("#CBD5E1"),
            radiusDp = 12f,
            density = dp,
            strokeDp = if (selected) 2.4f else 1f,
        )
        tv.setTextColor(fg)
    }

    private fun styleOptionChip(tv: TextView, selected: Boolean, colors: PezoThemeColors, dp: Float) {
        tv.background = PezoThemeEngine.createRoundedBox(
            fill = if (selected) colors.primary else colors.surface,
            stroke = if (selected) colors.primary else colors.stroke,
            radiusDp = 11f,
            density = dp,
            strokeDp = 1.2f,
        )
        tv.setTextColor(if (selected) Color.WHITE else colors.textPrimary)
    }

    private fun saveAndSyncConfig() {
        PezoThemeEngine.cacheConfig(app.keyStore, draftConfig)
        binding.btnStudioSave.isEnabled = false
        lifecycleScope.launch {
            runCatching {
                app.api.updateUiConfig(
                    themePreset = if (draftConfig.followSystemTheme) "auto" else draftConfig.themePreset,
                    accentColor = draftConfig.accentColor,
                    primaryColor = draftConfig.primaryColor,
                    fontScale = draftConfig.fontScale,
                    density = draftConfig.density,
                    bubbleStyle = draftConfig.bubbleStyle,
                    showMascot = draftConfig.showMascot,
                    followSystemTheme = draftConfig.followSystemTheme,
                )
            }.onSuccess { updated ->
                PezoThemeEngine.cacheConfig(app.keyStore, updated)
                Toast.makeText(this@AppearanceStudioActivity, "✓ تم حفظ المظهر ومزامنته مع النواة!", Toast.LENGTH_SHORT).show()
                finish()
            }.onFailure {
                Toast.makeText(this@AppearanceStudioActivity, "تم حفظ المظهر محلياً (ستُزامَن عند تشغيل النواة)", Toast.LENGTH_SHORT).show()
                finish()
            }
            binding.btnStudioSave.isEnabled = true
        }
    }
}
