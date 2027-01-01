package com.pezo.agent.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import androidx.core.view.WindowInsetsControllerCompat
import com.pezo.agent.api.UiConfigItem
import com.pezo.agent.security.SecureKeyStore
import org.json.JSONObject

/**
 * Pezo v0.8 Phase 2 Light-First Theme Engine.
 * Supports 3 Light presets (`paper`, `ivory`, `sky`), 2 Dark presets (`obsidian`, `emerald`),
 * Auto-System mode, custom accent color, 3 bubble styles (`rounded`, `flat`, `bordered`),
 * layout density (`comfortable`, `compact`), font scale, and Interactive Mascot toggle.
 */
data class PezoThemeColors(
    val presetId: String,
    val isLight: Boolean,
    val bg: Int,
    val surface: Int,
    val surfaceElevated: Int,
    val stroke: Int,
    val primary: Int,
    val accent: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textMuted: Int,
    val userBubbleBg: Int,
    val userBubbleStroke: Int,
    val userBubbleText: Int,
    val agentBubbleBg: Int,
    val agentBubbleStroke: Int,
    val agentBubbleText: Int,
    val codePillBg: Int,
    val codePillText: Int,
    val codeBlockBg: Int,
    val codeBlockText: Int,
    val codeBlockHeaderBg: Int,
    val iconCircleBg: Int,
    val pillBg: Int,
    val bubbleStyle: String,
    val density: String,
    val fontScale: Float,
    val showMascot: Boolean,
    val followSystemTheme: Boolean,
)

object PezoThemeEngine {

    val ACCENT_SWATCHES: List<Pair<String, String>> = listOf(
        "#4F46E5" to "نيلي",
        "#0D9488" to "تيل",
        "#2563EB" to "أزرق",
        "#D97706" to "كهرماني",
        "#7C3AED" to "بنفسجي",
        "#E11D48" to "وردي",
    )

    fun isSystemNightMode(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    fun resolve(config: UiConfigItem, isSystemNight: Boolean): PezoThemeColors {
        val effectivePreset = if (config.followSystemTheme) {
            if (isSystemNight) "obsidian" else "paper"
        } else {
            config.themePreset.trim().lowercase().ifEmpty { "paper" }
        }

        val customAccent = parseColorOrNull(config.accentColor)
        val customPrimary = parseColorOrNull(config.primaryColor)
        val bubbleStyle = when (config.bubbleStyle.trim().lowercase()) {
            "flat" -> "flat"
            "bordered", "card" -> "bordered"
            else -> "rounded"
        }
        val density = if (config.density.equals("compact", ignoreCase = true)) "compact" else "comfortable"
        val fontScale = config.fontScale.coerceIn(0.8f, 1.4f)

        return when (effectivePreset) {
            "ivory" -> {
                val primary = customPrimary ?: Color.parseColor("#B45309")
                val accent = customAccent ?: Color.parseColor("#0F766E")
                PezoThemeColors(
                    presetId = "ivory",
                    isLight = true,
                    bg = Color.parseColor("#FAF7F2"),
                    surface = Color.parseColor("#F3ECE1"),
                    surfaceElevated = Color.parseColor("#FFFDF9"),
                    stroke = Color.parseColor("#E4D8C5"),
                    primary = primary,
                    accent = accent,
                    textPrimary = Color.parseColor("#1F1A14"),
                    textSecondary = Color.parseColor("#5C5042"),
                    textMuted = Color.parseColor("#8A7B68"),
                    userBubbleBg = Color.parseColor("#EFE5D4"),
                    userBubbleStroke = Color.parseColor("#DECDB4"),
                    userBubbleText = Color.parseColor("#1F1A14"),
                    agentBubbleBg = Color.parseColor("#FFFDF9"),
                    agentBubbleStroke = Color.parseColor("#E4D8C5"),
                    agentBubbleText = Color.parseColor("#1F1A14"),
                    codePillBg = Color.parseColor("#E6F0FA"),
                    codePillText = Color.parseColor("#1D4ED8"),
                    codeBlockBg = Color.parseColor("#1E2028"),
                    codeBlockText = Color.parseColor("#E6EDF5"),
                    codeBlockHeaderBg = Color.parseColor("#2A2E39"),
                    iconCircleBg = Color.parseColor("#E9DFD0"),
                    pillBg = Color.parseColor("#EDE4D5"),
                    bubbleStyle = bubbleStyle,
                    density = density,
                    fontScale = fontScale,
                    showMascot = config.showMascot,
                    followSystemTheme = config.followSystemTheme,
                )
            }
            "sky" -> {
                val primary = customPrimary ?: Color.parseColor("#2563EB")
                val accent = customAccent ?: Color.parseColor("#0284C7")
                PezoThemeColors(
                    presetId = "sky",
                    isLight = true,
                    bg = Color.parseColor("#F0F7FF"),
                    surface = Color.parseColor("#E3EFFD"),
                    surfaceElevated = Color.parseColor("#FFFFFF"),
                    stroke = Color.parseColor("#C7DDF8"),
                    primary = primary,
                    accent = accent,
                    textPrimary = Color.parseColor("#0F172A"),
                    textSecondary = Color.parseColor("#334155"),
                    textMuted = Color.parseColor("#64748B"),
                    userBubbleBg = Color.parseColor("#DCEBFF"),
                    userBubbleStroke = Color.parseColor("#B8D4FA"),
                    userBubbleText = Color.parseColor("#0F172A"),
                    agentBubbleBg = Color.parseColor("#FFFFFF"),
                    agentBubbleStroke = Color.parseColor("#C7DDF8"),
                    agentBubbleText = Color.parseColor("#0F172A"),
                    codePillBg = Color.parseColor("#E0F2FE"),
                    codePillText = Color.parseColor("#0369A1"),
                    codeBlockBg = Color.parseColor("#0F172A"),
                    codeBlockText = Color.parseColor("#E2E8F0"),
                    codeBlockHeaderBg = Color.parseColor("#1E293B"),
                    iconCircleBg = Color.parseColor("#D8E8FC"),
                    pillBg = Color.parseColor("#D9EAFF"),
                    bubbleStyle = bubbleStyle,
                    density = density,
                    fontScale = fontScale,
                    showMascot = config.showMascot,
                    followSystemTheme = config.followSystemTheme,
                )
            }
            "emerald" -> {
                val primary = customPrimary ?: Color.parseColor("#10B981")
                val accent = customAccent ?: Color.parseColor("#34D399")
                PezoThemeColors(
                    presetId = "emerald",
                    isLight = false,
                    bg = Color.parseColor("#06110E"),
                    surface = Color.parseColor("#0D1F1A"),
                    surfaceElevated = Color.parseColor("#122B24"),
                    stroke = Color.parseColor("#1F4438"),
                    primary = primary,
                    accent = accent,
                    textPrimary = Color.parseColor("#ECFDF5"),
                    textSecondary = Color.parseColor("#A7D7C5"),
                    textMuted = Color.parseColor("#6CA18E"),
                    userBubbleBg = Color.parseColor("#113329"),
                    userBubbleStroke = Color.parseColor("#1F5947"),
                    userBubbleText = Color.parseColor("#ECFDF5"),
                    agentBubbleBg = Color.parseColor("#0D1F1A"),
                    agentBubbleStroke = Color.parseColor("#1F4438"),
                    agentBubbleText = Color.parseColor("#ECFDF5"),
                    codePillBg = Color.parseColor("#132F46"),
                    codePillText = Color.parseColor("#7DD3FC"),
                    codeBlockBg = Color.parseColor("#0A1612"),
                    codeBlockText = Color.parseColor("#E2F5EE"),
                    codeBlockHeaderBg = Color.parseColor("#142922"),
                    iconCircleBg = Color.parseColor("#16332A"),
                    pillBg = Color.parseColor("#122B24"),
                    bubbleStyle = bubbleStyle,
                    density = density,
                    fontScale = fontScale,
                    showMascot = config.showMascot,
                    followSystemTheme = config.followSystemTheme,
                )
            }
            "obsidian", "midnight", "amber", "crimson" -> {
                val bg = parseColorOrNull(config.bgColor)?.takeIf { !isColorLight(it) } ?: Color.parseColor("#090A0F")
                val surface = parseColorOrNull(config.surfaceColor)?.takeIf { !isColorLight(it) } ?: Color.parseColor("#12141D")
                val primary = customPrimary ?: Color.parseColor("#7C6AFF")
                val accent = customAccent ?: Color.parseColor("#2DD4BF")
                PezoThemeColors(
                    presetId = effectivePreset,
                    isLight = false,
                    bg = bg,
                    surface = surface,
                    surfaceElevated = Color.parseColor("#191D2B"),
                    stroke = Color.parseColor("#262C42"),
                    primary = primary,
                    accent = accent,
                    textPrimary = Color.parseColor("#F8FAFC"),
                    textSecondary = Color.parseColor("#9CA3B8"),
                    textMuted = Color.parseColor("#666E85"),
                    userBubbleBg = Color.parseColor("#1D1A33"),
                    userBubbleStroke = Color.parseColor("#3D3475"),
                    userBubbleText = Color.parseColor("#F8FAFC"),
                    agentBubbleBg = surface,
                    agentBubbleStroke = Color.parseColor("#262C42"),
                    agentBubbleText = Color.parseColor("#F8FAFC"),
                    codePillBg = Color.parseColor("#17253B"),
                    codePillText = Color.parseColor("#7DD3FC"),
                    codeBlockBg = Color.parseColor("#0D111A"),
                    codeBlockText = Color.parseColor("#E2E8F0"),
                    codeBlockHeaderBg = Color.parseColor("#182032"),
                    iconCircleBg = Color.parseColor("#1E2233"),
                    pillBg = Color.parseColor("#162328"),
                    bubbleStyle = bubbleStyle,
                    density = density,
                    fontScale = fontScale,
                    showMascot = config.showMascot,
                    followSystemTheme = config.followSystemTheme,
                )
            }
            else -> {
                // Light-first default: Paper
                val primary = customPrimary ?: Color.parseColor("#4F46E5")
                val accent = customAccent ?: Color.parseColor("#0D9488")
                PezoThemeColors(
                    presetId = "paper",
                    isLight = true,
                    bg = Color.parseColor("#FFFFFF"),
                    surface = Color.parseColor("#F6F8FB"),
                    surfaceElevated = Color.parseColor("#FFFFFF"),
                    stroke = Color.parseColor("#E2E8F0"),
                    primary = primary,
                    accent = accent,
                    textPrimary = Color.parseColor("#0F172A"),
                    textSecondary = Color.parseColor("#475569"),
                    textMuted = Color.parseColor("#64748B"),
                    userBubbleBg = Color.parseColor("#EEF2FF"),
                    userBubbleStroke = Color.parseColor("#C7D2FE"),
                    userBubbleText = Color.parseColor("#0F172A"),
                    agentBubbleBg = Color.parseColor("#F8FAFC"),
                    agentBubbleStroke = Color.parseColor("#E2E8F0"),
                    agentBubbleText = Color.parseColor("#0F172A"),
                    codePillBg = Color.parseColor("#E8F2FF"),
                    codePillText = Color.parseColor("#1D4ED8"),
                    codeBlockBg = Color.parseColor("#0F172A"),
                    codeBlockText = Color.parseColor("#E2E8F0"),
                    codeBlockHeaderBg = Color.parseColor("#1E293B"),
                    iconCircleBg = Color.parseColor("#EBF0F6"),
                    pillBg = Color.parseColor("#E6F5F3"),
                    bubbleStyle = bubbleStyle,
                    density = density,
                    fontScale = fontScale,
                    showMascot = config.showMascot,
                    followSystemTheme = config.followSystemTheme,
                )
            }
        }
    }

    fun isColorLight(color: Int): Boolean {
        val luminance = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0
        return luminance >= 0.55
    }

    fun contrastRatio(c1: Int, c2: Int): Double {
        fun relLum(c: Int): Double {
            fun ch(v: Int): Double {
                val s = v / 255.0
                return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * ch(Color.red(c)) + 0.7152 * ch(Color.green(c)) + 0.0722 * ch(Color.blue(c))
        }
        val l1 = relLum(c1)
        val l2 = relLum(c2)
        return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
    }

    fun createBubbleDrawable(
        colors: PezoThemeColors,
        isAgent: Boolean,
        density: Float,
    ): GradientDrawable {
        val fill = if (isAgent) colors.agentBubbleBg else colors.userBubbleBg
        val stroke = if (isAgent) colors.agentBubbleStroke else colors.userBubbleStroke
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            when (colors.bubbleStyle) {
                "flat" -> {
                    cornerRadius = 10f * density
                    setStroke(0, Color.TRANSPARENT)
                }
                "bordered" -> {
                    cornerRadius = 14f * density
                    setStroke((1.6f * density).toInt().coerceAtLeast(2), stroke)
                }
                else -> {
                    val big = 20f * density
                    val tail = 6f * density
                    cornerRadii = if (isAgent) {
                        floatArrayOf(big, big, big, big, big, big, tail, tail)
                    } else {
                        floatArrayOf(big, big, big, big, tail, tail, big, big)
                    }
                    setStroke((1f * density).toInt().coerceAtLeast(1), stroke)
                }
            }
        }
    }

    fun createRoundedBox(fill: Int, stroke: Int, radiusDp: Float, density: Float, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = radiusDp * density
            if (strokeDp > 0f) {
                setStroke((strokeDp * density).toInt().coerceAtLeast(1), stroke)
            }
        }

    fun createCircleDrawable(fill: Int, stroke: Int = Color.TRANSPARENT, strokePx: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (strokePx > 0) setStroke(strokePx, stroke)
        }

    fun applySystemBarAppearance(activity: Activity, isLight: Boolean) {
        runCatching {
            val ctrl = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
            ctrl.isAppearanceLightStatusBars = isLight
            ctrl.isAppearanceLightNavigationBars = isLight
        }
    }

    fun loadCachedConfig(keyStore: SecureKeyStore): UiConfigItem {
        val raw = keyStore.getCachedUiConfigJson() ?: return UiConfigItem()
        return runCatching {
            val o = JSONObject(raw)
            UiConfigItem(
                themePreset = o.optString("theme_preset", "paper"),
                accentColor = o.optString("accent_color", "#0D9488"),
                primaryColor = o.optString("primary_color", "#4F46E5"),
                surfaceColor = o.optString("surface_color", "#F6F8FB"),
                bgColor = o.optString("bg_color", "#FFFFFF"),
                fontScale = o.optDouble("font_scale", 1.0).toFloat(),
                density = o.optString("density", "comfortable"),
                bubbleStyle = o.optString("bubble_style", "rounded"),
                showMascot = o.optBoolean("show_mascot", true),
                followSystemTheme = o.optBoolean("follow_system_theme", false),
                showModeBar = o.optBoolean("show_mode_bar", true),
                showMcpStrip = o.optBoolean("show_mcp_strip", true),
                showThinkingCards = o.optBoolean("show_thinking_cards", true),
                defaultVoice = o.optString("default_voice", "ar-EG-SalmaNeural"),
                speechRate = o.optDouble("speech_rate", 1.0).toFloat(),
                stmCapacityThreshold = o.optInt("stm_capacity_threshold", 12),
                revision = o.optLong("revision", 1L),
                language = o.optString("language", "ar"),
            )
        }.getOrDefault(UiConfigItem())
    }

    fun cacheConfig(keyStore: SecureKeyStore, cfg: UiConfigItem) {
        val json = JSONObject()
            .put("theme_preset", cfg.themePreset)
            .put("accent_color", cfg.accentColor)
            .put("primary_color", cfg.primaryColor)
            .put("surface_color", cfg.surfaceColor)
            .put("bg_color", cfg.bgColor)
            .put("font_scale", cfg.fontScale.toDouble())
            .put("density", cfg.density)
            .put("bubble_style", cfg.bubbleStyle)
            .put("show_mascot", cfg.showMascot)
            .put("follow_system_theme", cfg.followSystemTheme)
            .put("show_mode_bar", cfg.showModeBar)
            .put("show_mcp_strip", cfg.showMcpStrip)
            .put("show_thinking_cards", cfg.showThinkingCards)
            .put("default_voice", cfg.defaultVoice)
            .put("speech_rate", cfg.speechRate.toDouble())
            .put("stm_capacity_threshold", cfg.stmCapacityThreshold)
            .put("revision", cfg.revision)
            .put("language", cfg.language)
        keyStore.saveCachedUiConfigJson(json.toString())
    }

    private fun parseColorOrNull(hex: String?): Int? {
        if (hex.isNullOrBlank() || !hex.startsWith("#")) return null
        return runCatching { Color.parseColor(hex.trim()) }.getOrNull()
    }
}
