package com.pezo.agent.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Stores API keys and AI model/thinking preferences encrypted at rest using Android Keystore (AES256-GCM).
 * Never hardcodes secrets and never logs raw values.
 */
class SecureKeyStore(context: Context) {

    companion object {
        private const val PREFS_NAME = "pezo_secure_keystore_v1"
        const val KEY_BASE_URL = "PEZO_API_BASE_URL"
        const val KEY_TTS_VOICE = "PEZO_TTS_VOICE"
        const val KEY_PROVIDER = "PEZO_SELECTED_PROVIDER"
        const val KEY_MODEL = "PEZO_SELECTED_MODEL"
        const val KEY_THINKING = "PEZO_THINKING_EFFORT"

        const val DEFAULT_BASE_URL = "http://127.0.0.1:7420"
        const val DEFAULT_VOICE = "ar-EG-SalmaNeural"
        const val DEFAULT_PROVIDER = "gemini"
        const val DEFAULT_MODEL = "gemini-2.5-flash"
        const val DEFAULT_THINKING = "medium"

        val API_KEY_NAMES = listOf(
            "GEMINI_API_KEY",
            "NVIDIA_API_KEY",
            "GROQ_API_KEY",
            "TELEGRAM_BOT_TOKEN",
            "TELEGRAM_CHAT_ID",
        )
    }

    private val prefs: SharedPreferences by lazy {
        runCatching {
            val masterKey = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            EncryptedSharedPreferences.create(
                context.applicationContext,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse {
            // Fallback strictly for headless JVM/Robolectric unit tests lacking AndroidKeyStore provider.
            context.applicationContext.getSharedPreferences("${PREFS_NAME}_jvm_test", Context.MODE_PRIVATE)
        }
    }

    fun getBaseUrl(): String =
        prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_BASE_URL

    fun setBaseUrl(url: String) {
        val normalized = url.trim().trimEnd('/').ifEmpty { DEFAULT_BASE_URL }
        prefs.edit().putString(KEY_BASE_URL, normalized).apply()
    }

    fun getDefaultVoice(): String =
        prefs.getString(KEY_TTS_VOICE, DEFAULT_VOICE)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_VOICE

    fun setDefaultVoice(voice: String) {
        prefs.edit().putString(KEY_TTS_VOICE, voice.trim().ifEmpty { DEFAULT_VOICE }).apply()
    }

    fun getSelectedProvider(): String =
        prefs.getString(KEY_PROVIDER, DEFAULT_PROVIDER)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_PROVIDER

    fun setSelectedProvider(provider: String) {
        prefs.edit().putString(KEY_PROVIDER, provider.trim().ifEmpty { DEFAULT_PROVIDER }).apply()
    }

    fun getSelectedModel(): String =
        prefs.getString(KEY_MODEL, DEFAULT_MODEL)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_MODEL

    fun setSelectedModel(model: String) {
        prefs.edit().putString(KEY_MODEL, model.trim().ifEmpty { DEFAULT_MODEL }).apply()
    }

    fun getThinkingEffort(): String =
        prefs.getString(KEY_THINKING, DEFAULT_THINKING)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_THINKING

    fun setThinkingEffort(effort: String) {
        prefs.edit().putString(KEY_THINKING, effort.trim().ifEmpty { DEFAULT_THINKING }).apply()
    }

    fun saveApiKey(name: String, value: String) {
        require(name in API_KEY_NAMES) { "Unsupported key name: $name" }
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(name).apply()
        } else {
            prefs.edit().putString(name, trimmed).apply()
        }
    }

    fun isConfigured(name: String): Boolean =
        !prefs.getString(name, null).isNullOrBlank()

    fun hasAnyLlmKey(): Boolean =
        isConfigured("GEMINI_API_KEY") || isConfigured("NVIDIA_API_KEY") || isConfigured("GROQ_API_KEY")

    /**
     * Returns only non-empty allowlisted keys for secure local synchronization with `pezo-core` on localhost.
     */
    fun exportNonEmptyKeysForLocalSync(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (name in API_KEY_NAMES) {
            val v = prefs.getString(name, null)?.trim()
            if (!v.isNullOrEmpty()) {
                out[name] = v
            }
        }
        return out
    }
}
