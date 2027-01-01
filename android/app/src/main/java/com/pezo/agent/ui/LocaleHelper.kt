package com.pezo.agent.ui

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.pezo.agent.security.SecureKeyStore

/**
 * Manages Pezo's default Arabic (`ar`) / English (`en`) application locale safely across
 * real Android devices (including API 33+ per-app LocaleManager) and Robolectric JVM tests.
 */
object LocaleHelper {
    const val LANG_AR = "ar"
    const val LANG_EN = "en"

    fun normalize(raw: String?): String =
        if (raw?.trim()?.lowercase()?.startsWith(LANG_EN) == true) LANG_EN else LANG_AR

    fun applySavedLocale(context: Context) {
        val lang = runCatching {
            SecureKeyStore(context.applicationContext).getAppLanguage()
        }.getOrDefault(LANG_AR)
        applyLocale(context, lang)
    }

    fun applyAndPersist(context: Context, language: String) {
        val normalized = normalize(language)
        runCatching {
            SecureKeyStore(context.applicationContext).setAppLanguage(normalized)
        }
        applyLocale(context, normalized)
    }

    fun applyLocale(context: Context, language: String) {
        val normalized = normalize(language)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val lm = context.applicationContext.getSystemService(LocaleManager::class.java)
                if (lm != null && lm.applicationLocales.toLanguageTags() != normalized) {
                    lm.applicationLocales = LocaleList.forLanguageTags(normalized)
                }
            }
        }
        applyLocale(normalized)
    }

    fun applyLocale(language: String) {
        val normalized = normalize(language)
        runCatching {
            val locales = LocaleListCompat.forLanguageTags(normalized)
            AppCompatDelegate.setApplicationLocales(locales)
        }
    }

    fun isArabic(context: Context): Boolean =
        runCatching {
            SecureKeyStore(context.applicationContext).getAppLanguage() != LANG_EN
        }.getOrDefault(true)
}
