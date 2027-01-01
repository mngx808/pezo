package com.pezo.agent.ui

import android.content.Context
import com.pezo.agent.BuildConfig
import com.pezo.agent.api.UiConfigItem
import com.pezo.agent.security.SecureKeyStore
import com.pezo.agent.worker.ScheduledTasksStore
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Local ZIP Backup & Restore helper.
 *
 * Security guarantee:
 * NEVER exports raw API keys, custom provider `api_key` secrets, `.env`, or SSH credentials.
 */
object BackupRestoreHelper {
    private const val MAX_ARCHIVE_BYTES = 64 * 1024 * 1024 // 64 MB
    private const val MAX_ENTRY_BYTES = 48 * 1024 * 1024 // 48 MB

    data class ValidationResult(
        val valid: Boolean,
        val entries: List<String> = emptyList(),
        val error: String? = null,
    )

    fun suggestedBackupFilename(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        return "pezo-backup-$stamp.zip"
    }

    fun buildLocalFallbackBackupZip(context: Context, keyStore: SecureKeyStore): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            val uiCfg = PezoThemeEngine.loadCachedConfig(keyStore)
            val uiJson = JSONObject()
                .put("theme_preset", uiCfg.themePreset)
                .put("accent_color", uiCfg.accentColor)
                .put("primary_color", uiCfg.primaryColor)
                .put("surface_color", uiCfg.surfaceColor)
                .put("bg_color", uiCfg.bgColor)
                .put("bubble_style", uiCfg.bubbleStyle)
                .put("density", uiCfg.density)
                .put("font_scale", uiCfg.fontScale.toDouble())
                .put("show_mascot", uiCfg.showMascot)
                .put("follow_system_theme", uiCfg.followSystemTheme)
                .put("show_mode_bar", uiCfg.showModeBar)
                .put("show_mcp_strip", uiCfg.showMcpStrip)
                .put("show_thinking_cards", uiCfg.showThinkingCards)
                .put("language", uiCfg.language)
                .put("default_voice", uiCfg.defaultVoice)
                .put("speech_rate", uiCfg.speechRate.toDouble())
                .put("stm_capacity_threshold", uiCfg.stmCapacityThreshold)
                .toString(2)

            // Non-secret settings only: zero API keys, zero provider secrets.
            val nonSecretSettings = JSONObject()
                .put("selected_provider", keyStore.getSelectedProvider())
                .put("selected_model", keyStore.getSelectedModel())
                .put("thinking_effort", keyStore.getThinkingEffort())
                .put("selected_mode", keyStore.getSelectedMode())
                .put("voice_input_mode", keyStore.getVoiceInputMode())
                .put("dictation_language", keyStore.getDictationLanguage())
                .put("default_voice", keyStore.getDefaultVoice())
                .put("base_url", keyStore.getBaseUrl())
                .put("secrets_exported", false)
                .toString(2)

            val scheduledTasksJson = ScheduledTasksStore.toJsonArrayString(context)

            val entries = mutableListOf("ui_config.json", "settings_non_secret.json", "scheduled_tasks.json")
            val brainFile = File(context.filesDir, "pezo_data/pezo_brain.db")
            if (brainFile.exists() && brainFile.isFile && brainFile.length() <= MAX_ENTRY_BYTES) {
                writeZipEntry(zos, "pezo_brain.db", brainFile.readBytes())
                entries.add("pezo_brain.db")
            }

            writeZipEntry(zos, "ui_config.json", uiJson.toByteArray(Charsets.UTF_8))
            writeZipEntry(zos, "settings_non_secret.json", nonSecretSettings.toByteArray(Charsets.UTF_8))
            writeZipEntry(zos, "scheduled_tasks.json", scheduledTasksJson.toByteArray(Charsets.UTF_8))

            val manifest = JSONObject()
                .put("format", "pezo-backup-v1")
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("created_at", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()))
                .put("source", "android-local-fallback")
                .put("secrets_included", false)
                .put("entries", org.json.JSONArray(entries))
                .toString(2)
            writeZipEntry(zos, "manifest.json", manifest.toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    private fun writeZipEntry(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        val entry = ZipEntry(name)
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    fun validateBackupZip(zipBytes: ByteArray): ValidationResult {
        if (zipBytes.size < 4) {
            return ValidationResult(false, error = "ملف النسخة الاحتياطية صغير جداً أو تالف.")
        }
        if (zipBytes.size > MAX_ARCHIVE_BYTES) {
            return ValidationResult(false, error = "حجم ملف النسخة الاحتياطية يتجاوز الحد المسموح (64 MB).")
        }
        if (!(zipBytes[0] == 'P'.code.toByte() && zipBytes[1] == 'K'.code.toByte())) {
            return ValidationResult(false, error = "الملف المختار ليس أرشيف ZIP صالحاً.")
        }

        val entryNames = mutableListOf<String>()
        var totalUncompressed = 0L
        return runCatching {
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name.replace('\\', '/')
                    // Zip-Slip path traversal guard
                    if (name.startsWith("/") || name.contains("..") || name.contains(":")) {
                        return ValidationResult(
                            false,
                            error = "تم رفض الأرشيف لاحتوائه على مسار غير آمن: $name",
                        )
                    }
                    val buf = ByteArray(8192)
                    var entryBytes = 0L
                    while (true) {
                        val read = zis.read(buf)
                        if (read <= 0) break
                        entryBytes += read
                        totalUncompressed += read
                        if (entryBytes > MAX_ENTRY_BYTES || totalUncompressed > MAX_ARCHIVE_BYTES) {
                            return ValidationResult(false, error = "حجم الملفات المستخرجة يتجاوز الحد الآمن.")
                        }
                    }
                    if (!entry.isDirectory) entryNames.add(name)
                    zis.closeEntry()
                }
            }
            val hasCoreEntry = entryNames.any {
                it == "manifest.json" || it == "pezo_brain.db" || it == "ui_config.json"
            }
            if (!hasCoreEntry) {
                ValidationResult(
                    false,
                    entries = entryNames,
                    error = "الأرشيف لا يحتوي على بيانات بيزو (manifest.json / pezo_brain.db / ui_config.json).",
                )
            } else {
                ValidationResult(true, entries = entryNames)
            }
        }.getOrElse { err ->
            ValidationResult(false, error = "تعذّر قراءة ملف ZIP: ${err.message}")
        }
    }

    fun applyNonSecretUiConfigFromZip(
        context: Context,
        zipBytes: ByteArray,
        keyStore: SecureKeyStore,
    ): Boolean {
        var applied = false
        runCatching {
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name.replace('\\', '/')
                    if (!entry.isDirectory && (name == "ui_config.json" || name == "scheduled_tasks.json")) {
                        val bytes = zis.readBytes()
                        val text = bytes.toString(Charsets.UTF_8)
                        when (name) {
                            "ui_config.json" -> {
                                val o = JSONObject(text)
                                val cfg = UiConfigItem(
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
                                    language = o.optString("language", "ar"),
                                )
                                PezoThemeEngine.cacheConfig(keyStore, cfg)
                                applied = true
                            }
                            "scheduled_tasks.json" -> {
                                if (ScheduledTasksStore.replaceFromJsonArrayString(context, text)) {
                                    applied = true
                                }
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
        }
        return applied
    }
}
