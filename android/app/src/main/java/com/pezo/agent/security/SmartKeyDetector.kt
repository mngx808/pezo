package com.pezo.agent.security

import androidx.annotation.DrawableRes
import com.pezo.agent.R

data class ProviderKeySpec(
    val envKey: String,
    val providerId: String,
    val displayName: String,
    val subtitle: String,
    val placeholder: String,
    val getKeyUrl: String,
    val accentColorHex: String,
    @DrawableRes val iconRes: Int,
    val supportsTest: Boolean = true,
)

data class DetectedKeyResult(
    val spec: ProviderKeySpec,
    val cleanedKey: String,
    val reason: String,
)

/**
 * Smart API Key auto-detector & famous provider directory.
 * Cleanly extracts raw keys even if the user accidentally copied `Bearer ...`,
 * `export OPENAI_API_KEY="..."`, or surrounding quotes, and routes them to the exact provider.
 */
object SmartKeyDetector {

    val FAMOUS_PROVIDERS: List<ProviderKeySpec> = listOf(
        ProviderKeySpec(
            envKey = "OPENROUTER_API_KEY",
            providerId = "openrouter",
            displayName = "OpenRouter",
            subtitle = "1 Key for Claude, GPT-4.1, Gemini & DeepSeek",
            placeholder = "sk-or-v1-...",
            getKeyUrl = "https://openrouter.ai/keys",
            accentColorHex = "#7C3AED",
            iconRes = R.drawable.ic_cat_web,
        ),
        ProviderKeySpec(
            envKey = "GEMINI_API_KEY",
            providerId = "gemini",
            displayName = "Google Gemini",
            subtitle = "Gemini 3.5 Flash Lite & 2.5 Pro • Vision + Voice",
            placeholder = "AIzaSy...",
            getKeyUrl = "https://aistudio.google.com/apikey",
            accentColorHex = "#2563EB",
            iconRes = R.drawable.ic_sparkle,
        ),
        ProviderKeySpec(
            envKey = "OPENAI_API_KEY",
            providerId = "openai",
            displayName = "OpenAI",
            subtitle = "GPT-4.1, GPT-4.1 Mini & o4-mini",
            placeholder = "sk-proj-...",
            getKeyUrl = "https://platform.openai.com/api-keys",
            accentColorHex = "#10B981",
            iconRes = R.drawable.ic_cat_ai,
        ),
        ProviderKeySpec(
            envKey = "ANTHROPIC_API_KEY",
            providerId = "anthropic",
            displayName = "Anthropic Claude",
            subtitle = "Claude Sonnet 4 • Native Extended Thinking",
            placeholder = "sk-ant-api03-...",
            getKeyUrl = "https://console.anthropic.com/settings/keys",
            accentColorHex = "#D97706",
            iconRes = R.drawable.ic_brain,
        ),
        ProviderKeySpec(
            envKey = "NVIDIA_API_KEY",
            providerId = "nvidia",
            displayName = "NVIDIA NIM",
            subtitle = "Qwen4 35B, Nemotron 3.5/Ultra, Laguna & Inkling",
            placeholder = "nvapi-...",
            getKeyUrl = "https://build.nvidia.com/explore/discover",
            accentColorHex = "#65A30D",
            iconRes = R.drawable.ic_cat_code,
        ),
        ProviderKeySpec(
            envKey = "GROQ_API_KEY",
            providerId = "groq",
            displayName = "Groq",
            subtitle = "Ultra-Fast Llama 3.3, Qwen 3 & Whisper STT",
            placeholder = "gsk_...",
            getKeyUrl = "https://console.groq.com/keys",
            accentColorHex = "#EA580C",
            iconRes = R.drawable.ic_sparkle,
        ),
        ProviderKeySpec(
            envKey = "XAI_API_KEY",
            providerId = "xai",
            displayName = "xAI Grok",
            subtitle = "Grok 3 & Grok 3 Mini Reasoning",
            placeholder = "xai-...",
            getKeyUrl = "https://console.x.ai/",
            accentColorHex = "#475569",
            iconRes = R.drawable.ic_cat_ai,
        ),
        ProviderKeySpec(
            envKey = "GITHUB_TOKEN",
            providerId = "github",
            displayName = "GitHub Token",
            subtitle = "Self-Upgrade PRs & GitHub MCP • Repos, Issues & PRs",
            placeholder = "ghp_... or github_pat_...",
            getKeyUrl = "https://github.com/settings/tokens",
            accentColorHex = "#4F46E5",
            iconRes = R.drawable.ic_cat_code,
            supportsTest = true,
        ),
        ProviderKeySpec(
            envKey = "TELEGRAM_BOT_TOKEN",
            providerId = "telegram",
            displayName = "Telegram Bot",
            subtitle = "إشعارات المهام وموافقات الأمان",
            placeholder = "123456789:AAH...",
            getKeyUrl = "https://t.me/BotFather",
            accentColorHex = "#0EA5E9",
            iconRes = R.drawable.ic_cat_chat,
        ),
        ProviderKeySpec(
            envKey = "TAVILY_API_KEY",
            providerId = "tavily",
            displayName = "Tavily Search (اختياري)",
            subtitle = "بحث ويب ذكي ومجاني للوكلاء (1000 طلب/شهر)",
            placeholder = "tvly-...",
            getKeyUrl = "https://app.tavily.com/home",
            accentColorHex = "#14B8A6",
            iconRes = R.drawable.ic_cat_web,
            supportsTest = false,
        ),
        ProviderKeySpec(
            envKey = "CONTEXT_DEV_API_KEY",
            providerId = "context_dev",
            displayName = "Context.dev Search (اختياري)",
            subtitle = "بحث ويب وتوثيق سريع كمستوى احتياطي",
            placeholder = "ctx_...",
            getKeyUrl = "https://context.dev/",
            accentColorHex = "#6366F1",
            iconRes = R.drawable.ic_cat_web,
            supportsTest = false,
        ),
        ProviderKeySpec(
            envKey = "BRAVE_API_KEY",
            providerId = "brave",
            displayName = "Brave Search (اختياري)",
            subtitle = "نتائج بحث ويب مستقلة بدون تتبع",
            placeholder = "BSA...",
            getKeyUrl = "https://api-dashboard.search.brave.com/app/keys",
            accentColorHex = "#F97316",
            iconRes = R.drawable.ic_cat_web,
            supportsTest = false,
        ),
    )

    private val TELEGRAM_REGEX = Regex("^\\d{7,12}:[A-Za-z0-9_-]{25,}$")

    /**
     * Strips `export KEY=...`, `Authorization: Bearer ...`, quotes, and whitespace.
     */
    fun cleanPastedKey(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("export ", ignoreCase = true)) {
            s = s.substring(7).trim()
        }
        // Handle KEY=VALUE lines (e.g. ANTHROPIC_API_KEY="sk-ant-...")
        val eqIdx = s.indexOf('=')
        if (eqIdx in 1..40) {
            val left = s.substring(0, eqIdx).trim()
            if (left.all { it.isLetterOrDigit() || it == '_' }) {
                s = s.substring(eqIdx + 1).trim()
            }
        }
        if (s.startsWith("Authorization:", ignoreCase = true)) {
            s = s.substringAfter(':').trim()
        }
        if (s.startsWith("Bearer ", ignoreCase = true)) {
            s = s.substring(7).trim()
        }
        s = s.trim('"', '\'', '`', ' ', '\t', '\r', '\n')
        return s
    }

    /**
     * Automatically detects the provider from key prefix/pattern.
     * Checks specific prefixes (`sk-or-`, `sk-ant-`) before generic `sk-` so keys are never misrouted.
     */
    fun detect(rawInput: String): DetectedKeyResult? {
        val cleaned = cleanPastedKey(rawInput)
        if (cleaned.length < 10) return null

        fun match(envKey: String, reason: String): DetectedKeyResult? {
            val spec = FAMOUS_PROVIDERS.firstOrNull { it.envKey == envKey } ?: return null
            return DetectedKeyResult(spec, cleaned, reason)
        }

        return when {
            cleaned.startsWith("sk-or-") -> match("OPENROUTER_API_KEY", "Prefix sk-or- (OpenRouter)")
            cleaned.startsWith("sk-ant-") -> match("ANTHROPIC_API_KEY", "Prefix sk-ant- (Anthropic Claude)")
            cleaned.startsWith("AIza") -> match("GEMINI_API_KEY", "Prefix AIza (Google Gemini)")
            cleaned.startsWith("nvapi-") -> match("NVIDIA_API_KEY", "Prefix nvapi- (NVIDIA NIM)")
            cleaned.startsWith("gsk_") -> match("GROQ_API_KEY", "Prefix gsk_ (Groq)")
            cleaned.startsWith("xai-") -> match("XAI_API_KEY", "Prefix xai- (xAI Grok)")
            cleaned.startsWith("tvly-") -> match("TAVILY_API_KEY", "Prefix tvly- (Tavily Search)")
            cleaned.startsWith("BSA") -> match("BRAVE_API_KEY", "Prefix BSA (Brave Search)")
            cleaned.startsWith("ghp_") || cleaned.startsWith("github_pat_") ->
                match("GITHUB_TOKEN", "Prefix ghp_/github_pat_ (GitHub)")
            TELEGRAM_REGEX.matches(cleaned) ->
                match("TELEGRAM_BOT_TOKEN", "Telegram BotFather format")
            cleaned.startsWith("sk-proj-") || cleaned.startsWith("sk-") ->
                match("OPENAI_API_KEY", "Prefix sk- (OpenAI)")
            else -> null
        }
    }
}
