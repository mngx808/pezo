package com.pezo.agent.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Resilient AES-256-GCM encrypted API Key Vault backed by Android Keystore (`EncryptedSharedPreferences`)
 * with automatic corrupted-keystore recovery and local AES-256-GCM fallback so saving/loading keys
 * ALWAYS works reliably on every Android phone (Samsung, Xiaomi, Infinix, Pixel, etc.) and never
 * logs or exposes raw secrets.
 */
class SecureKeyStore(private val context: Context) {

    companion object {
        private const val PREFS_NAME = "pezo_secure_keystore_v2"
        private const val FALLBACK_PREFS_NAME = "pezo_aes_gcm_vault_v2"
        private const val FALLBACK_KEY_FIELD = "_vault_aes_key_b64"
        private const val GCM_PREFIX = "gcm1:"
        private const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128

        const val KEY_BASE_URL = "PEZO_API_BASE_URL"
        const val KEY_TTS_VOICE = "PEZO_TTS_VOICE"
        const val KEY_PROVIDER = "PEZO_SELECTED_PROVIDER"
        const val KEY_MODEL = "PEZO_SELECTED_MODEL"
        const val KEY_THINKING = "PEZO_THINKING_EFFORT"
        const val KEY_VOICE_MODE = "PEZO_VOICE_INPUT_MODE"
        const val KEY_DICTATION_LANG = "PEZO_DICTATION_LANG"
        const val KEY_KEYS_REVISION = "PEZO_KEYS_REVISION"
        const val KEY_APP_LANGUAGE = "PEZO_APP_LANGUAGE"
        const val KEY_CUSTOM_PROVIDERS = "PEZO_CUSTOM_PROVIDERS_JSON"
        const val KEY_UI_CONFIG_JSON = "PEZO_UI_CONFIG_JSON"

        const val DEFAULT_BASE_URL = "http://127.0.0.1:7420"
        const val DEFAULT_VOICE = "ar-EG-SalmaNeural"
        const val DEFAULT_PROVIDER = "gemini"
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        const val DEFAULT_THINKING = "medium"
        const val DEFAULT_VOICE_MODE = "live_dictation"
        const val DEFAULT_DICTATION_LANG = "ar-EG"
        const val DEFAULT_APP_LANGUAGE = "ar"

        val API_KEY_NAMES = listOf(
            "OPENROUTER_API_KEY",
            "GEMINI_API_KEY",
            "OPENAI_API_KEY",
            "ANTHROPIC_API_KEY",
            "NVIDIA_API_KEY",
            "GROQ_API_KEY",
            "XAI_API_KEY",
            "CUSTOM_API_KEY",
            "CUSTOM_BASE_URL",
            "GITHUB_TOKEN",
            "CANVA_ACCESS_TOKEN",
            "TELEGRAM_BOT_TOKEN",
            "TELEGRAM_CHAT_ID",
            "TAVILY_API_KEY",
            "CONTEXT_DEV_API_KEY",
            "BRAVE_API_KEY",
            "SEARXNG_URL",
        )

        val LLM_KEY_NAMES = listOf(
            "OPENROUTER_API_KEY",
            "GEMINI_API_KEY",
            "OPENAI_API_KEY",
            "ANTHROPIC_API_KEY",
            "NVIDIA_API_KEY",
            "GROQ_API_KEY",
            "XAI_API_KEY",
            "CUSTOM_API_KEY",
        )
    }

    private var usingHardwareKeystore = false

    private val prefs: SharedPreferences by lazy {
        initEncryptedPrefs()
    }

    private fun initEncryptedPrefs(): SharedPreferences {
        // Attempt 1: Hardware-backed Android Keystore EncryptedSharedPreferences
        try {
            val ep = createAndroidKeystorePrefs()
            // Probe read to catch corrupted AEAD tag right away
            ep.getString(KEY_BASE_URL, null)
            usingHardwareKeystore = true
            return ep
        } catch (_: Throwable) {
            // Attempt 2: Cleanly recover corrupted keystore prefs file (common after app reinstall / backup restore)
            runCatching {
                context.applicationContext.deleteSharedPreferences(PREFS_NAME)
                val ep = createAndroidKeystorePrefs()
                ep.getString(KEY_BASE_URL, null)
                usingHardwareKeystore = true
                return ep
            }
        }
        // Attempt 3: App-private AES-256-GCM vault (works on every device + Robolectric JVM tests)
        usingHardwareKeystore = false
        return context.applicationContext.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun createAndroidKeystorePrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context.applicationContext,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    fun encryptionModeLabel(): String =
        if (usingHardwareKeystore) "Android Keystore AES-256" else "AES-256-GCM Vault"

    private fun getOrCreateFallbackAesKey(): ByteArray {
        val existing = prefs.getString(FALLBACK_KEY_FIELD, null)
        if (!existing.isNullOrBlank()) {
            return Base64.decode(existing, Base64.NO_WRAP)
        }
        val key = ByteArray(32)
        SecureRandom().nextBytes(key)
        prefs.edit().putString(FALLBACK_KEY_FIELD, Base64.encodeToString(key, Base64.NO_WRAP)).apply()
        return key
    }

    private fun writeSecureString(name: String, plain: String) {
        if (usingHardwareKeystore) {
            prefs.edit().putString(name, plain).apply()
            return
        }
        val key = SecretKeySpec(getOrCreateFallbackAesKey(), "AES")
        val iv = ByteArray(GCM_IV_LEN)
        SecureRandom().nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ct, 0, combined, iv.size, ct.size)
        val encoded = GCM_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        prefs.edit().putString(name, encoded).apply()
    }

    private fun readSecureString(name: String): String? {
        val stored = prefs.getString(name, null) ?: return null
        if (usingHardwareKeystore || !stored.startsWith(GCM_PREFIX)) {
            return stored
        }
        return runCatching {
            val combined = Base64.decode(stored.removePrefix(GCM_PREFIX), Base64.NO_WRAP)
            val iv = combined.copyOfRange(0, GCM_IV_LEN)
            val ct = combined.copyOfRange(GCM_IV_LEN, combined.size)
            val key = SecretKeySpec(getOrCreateFallbackAesKey(), "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    fun getBaseUrl(): String =
        readSecureString(KEY_BASE_URL)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_BASE_URL

    fun setBaseUrl(url: String) {
        val normalized = url.trim().trimEnd('/').ifEmpty { DEFAULT_BASE_URL }
        writeSecureString(KEY_BASE_URL, normalized)
    }

    fun getDefaultVoice(): String =
        readSecureString(KEY_TTS_VOICE)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_VOICE

    fun setDefaultVoice(voice: String) {
        writeSecureString(KEY_TTS_VOICE, voice.trim().ifEmpty { DEFAULT_VOICE })
    }

    fun getSelectedProvider(): String =
        readSecureString(KEY_PROVIDER)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_PROVIDER

    fun setSelectedProvider(provider: String) {
        writeSecureString(KEY_PROVIDER, provider.trim().ifEmpty { DEFAULT_PROVIDER })
    }

    fun getSelectedModel(): String =
        readSecureString(KEY_MODEL)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_MODEL

    fun setSelectedModel(model: String) {
        writeSecureString(KEY_MODEL, model.trim().ifEmpty { DEFAULT_MODEL })
    }

    fun getThinkingEffort(): String =
        readSecureString(KEY_THINKING)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_THINKING

    fun setThinkingEffort(effort: String) {
        writeSecureString(KEY_THINKING, effort.trim().ifEmpty { DEFAULT_THINKING })
    }

    fun getSelectedMode(): String =
        readSecureString("PEZO_SELECTED_MODE")?.trim().takeUnless { it.isNullOrEmpty() }
            ?: "chat"

    fun setSelectedMode(mode: String) {
        writeSecureString("PEZO_SELECTED_MODE", mode.trim().ifEmpty { "chat" })
    }

    fun getVoiceInputMode(): String =
        readSecureString(KEY_VOICE_MODE)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_VOICE_MODE

    fun setVoiceInputMode(mode: String) {
        val normalized = if (mode == "voice_clip") "voice_clip" else DEFAULT_VOICE_MODE
        writeSecureString(KEY_VOICE_MODE, normalized)
    }

    fun getDictationLanguage(): String =
        readSecureString(KEY_DICTATION_LANG)?.trim() ?: DEFAULT_DICTATION_LANG

    fun setDictationLanguage(lang: String) {
        writeSecureString(KEY_DICTATION_LANG, lang.trim())
    }

    fun getKeysRevision(): Long =
        readSecureString(KEY_KEYS_REVISION)?.toLongOrNull() ?: 0L

    fun bumpKeysRevision(): Long {
        val next = getKeysRevision() + 1L
        writeSecureString(KEY_KEYS_REVISION, next.toString())
        return next
    }

    fun getActiveSessionId(): String? =
        readSecureString("PEZO_ACTIVE_SESSION_ID")?.trim()?.takeIf { it.isNotEmpty() }

    fun setActiveSessionId(sessionId: String?) {
        if (sessionId.isNullOrBlank()) {
            prefs.edit().remove("PEZO_ACTIVE_SESSION_ID").apply()
        } else {
            writeSecureString("PEZO_ACTIVE_SESSION_ID", sessionId.trim())
        }
    }

    fun getMcpRegistryUrl(): String =
        readSecureString("PEZO_MCP_REGISTRY_URL")?.trim().takeUnless { it.isNullOrEmpty() }
            ?: "https://raw.githubusercontent.com/mngx808/pezo/main/registry/mcp_catalog.json"

    fun setMcpRegistryUrl(url: String) {
        writeSecureString(
            "PEZO_MCP_REGISTRY_URL",
            url.trim().ifEmpty { "https://raw.githubusercontent.com/mngx808/pezo/main/registry/mcp_catalog.json" },
        )
    }

    fun saveApiKey(name: String, value: String) {
        require(name in API_KEY_NAMES) { "Unsupported key name: $name" }
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(name).apply()
        } else {
            writeSecureString(name, trimmed)
        }
    }

    fun deleteApiKey(name: String) {
        require(name in API_KEY_NAMES) { "Unsupported key name: $name" }
        prefs.edit().remove(name).apply()
    }

    fun getRawKey(name: String): String? {
        if (name !in API_KEY_NAMES) return null
        return readSecureString(name)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Returns a clean masked preview (e.g. `sk-ant-••••••7xP2` or `AIza••••••9k2Q`) so users
     * immediately see their saved key is stored safely without exposing the secret.
     */
    fun getMaskedKey(name: String): String? {
        val raw = getRawKey(name) ?: return null
        if (name == "CUSTOM_BASE_URL" || name == "TELEGRAM_CHAT_ID" || name == "SEARXNG_URL") return raw
        if (raw.length <= 8) return "••••••••"
        val prefixLen = when {
            raw.startsWith("sk-or-v1-") -> 9
            raw.startsWith("sk-ant-") -> 7
            raw.startsWith("sk-proj-") -> 8
            raw.startsWith("github_pat_") -> 11
            raw.startsWith("nvapi-") -> 6
            else -> 4
        }.coerceAtMost(raw.length - 4)
        val prefix = raw.substring(0, prefixLen)
        val suffix = raw.substring(raw.length - 4)
        return "$prefix••••••$suffix"
    }

    fun getAppLanguage(): String =
        readSecureString(KEY_APP_LANGUAGE)?.trim()?.lowercase()?.takeIf { it == "en" || it == "ar" }
            ?: DEFAULT_APP_LANGUAGE

    fun setAppLanguage(lang: String) {
        val normalized = if (lang.trim().lowercase().startsWith("en")) "en" else "ar"
        writeSecureString(KEY_APP_LANGUAGE, normalized)
    }

    fun getCustomProvidersJson(): String =
        readSecureString(KEY_CUSTOM_PROVIDERS)?.trim().takeUnless { it.isNullOrEmpty() } ?: "[]"

    fun saveCustomProvidersJson(json: String) {
        writeSecureString(KEY_CUSTOM_PROVIDERS, json.trim().ifEmpty { "[]" })
    }

    fun getCachedUiConfigJson(): String? =
        readSecureString(KEY_UI_CONFIG_JSON)?.trim()?.takeIf { it.isNotEmpty() }

    fun saveCachedUiConfigJson(json: String) {
        writeSecureString(KEY_UI_CONFIG_JSON, json.trim())
    }

    fun isConfigured(name: String): Boolean = !getRawKey(name).isNullOrBlank()

    fun configuredProviderCount(): Int =
        API_KEY_NAMES.count {
            it != "CUSTOM_BASE_URL" && it != "TELEGRAM_CHAT_ID" && it != "SEARXNG_URL" && isConfigured(it)
        }

    fun hasAnyLlmKey(): Boolean = LLM_KEY_NAMES.any { isConfigured(it) }

    /**
     * Returns only non-empty allowlisted keys for secure local synchronization with `pezo-core` on localhost.
     */
    fun exportNonEmptyKeysForLocalSync(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (name in API_KEY_NAMES) {
            val v = getRawKey(name)
            if (!v.isNullOrEmpty()) {
                out[name] = v
            }
        }
        return out
    }
}
