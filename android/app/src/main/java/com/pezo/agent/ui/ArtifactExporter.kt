package com.pezo.agent.ui

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

data class ExportOutcome(
    val ok: Boolean,
    val displayPath: String,
    val uri: Uri? = null,
    val error: String? = null,
)

/**
 * 1-tap Artifact Exporter saving Doc Cards, generated code blocks, SVGs, PNGs, and reports
 * directly to Android `Downloads/Pezo/` (MediaStore on API 29+ with safe fallback) or sharing
 * via Android Share Sheet (`FileProvider`).
 */
object ArtifactExporter {

    const val SUBDIR = "Pezo"

    fun sanitizeBaseName(raw: String, fallback: String = "pezo_artifact"): String {
        val clean = raw.trim()
            .replace(Regex("[^A-Za-z0-9\\u0600-\\u06FF_-]+"), "_")
            .trim('_')
            .take(48)
        return clean.ifBlank { fallback }
    }

    fun extensionForLanguage(lang: String): String {
        return when (lang.trim().lowercase()) {
            "kotlin", "kt" -> "kt"
            "rust", "rs" -> "rs"
            "python", "py" -> "py"
            "javascript", "js" -> "js"
            "typescript", "ts", "tsx" -> "ts"
            "json" -> "json"
            "html", "htm" -> "html"
            "xml" -> "xml"
            "css" -> "css"
            "yaml", "yml" -> "yml"
            "toml" -> "toml"
            "shell", "sh", "bash" -> "sh"
            "sql" -> "sql"
            "markdown", "md" -> "md"
            "svg" -> "svg"
            "csv" -> "csv"
            "java" -> "java"
            "c" -> "c"
            "cpp", "cc" -> "cpp"
            "go" -> "go"
            else -> "txt"
        }
    }

    fun mimeTypeForExtension(ext: String): String {
        return when (ext.trim().lowercase().trimStart('.')) {
            "md" -> "text/markdown"
            "txt", "kt", "rs", "py", "js", "ts", "sql", "sh", "toml", "yml", "yaml", "java", "c", "cpp", "go" -> "text/plain"
            "json" -> "application/json"
            "html", "htm" -> "text/html"
            "xml" -> "application/xml"
            "csv" -> "text/csv"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    fun exportToDownloads(
        context: Context,
        baseName: String,
        extension: String,
        bytes: ByteArray,
        mimeType: String = mimeTypeForExtension(extension),
    ): ExportOutcome {
        val ext = extension.trim().lowercase().trimStart('.').ifBlank { "txt" }
        val safe = sanitizeBaseName(baseName)
        val fileName = "${safe}_${System.currentTimeMillis()}.$ext"

        // API 29+: try MediaStore.Downloads -> Downloads/Pezo/
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUBDIR")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("output stream null")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    return ExportOutcome(
                        ok = true,
                        displayPath = "Downloads/$SUBDIR/$fileName",
                        uri = uri,
                    )
                }
            }
        }

        // Public Downloads/Pezo fallback (API 26–28 or Robolectric)
        val candidates = listOfNotNull(
            runCatching {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBDIR)
            }.getOrNull(),
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { File(it, SUBDIR) },
            File(context.filesDir, "Downloads/$SUBDIR"),
        )
        var lastErr: Throwable? = null
        for (dir in candidates) {
            val res = runCatching {
                dir.mkdirs()
                val out = File(dir, fileName)
                FileOutputStream(out).use { it.write(bytes) }
                ExportOutcome(
                    ok = true,
                    displayPath = "Downloads/$SUBDIR/$fileName",
                    uri = Uri.fromFile(out),
                )
            }
            if (res.isSuccess) return res.getOrThrow()
            lastErr = res.exceptionOrNull()
        }
        return ExportOutcome(
            ok = false,
            displayPath = "",
            error = lastErr?.message ?: "فشل حفظ الملف",
        )
    }

    /**
     * Writes an artifact into `cacheDir/exports/` and creates an Android `ACTION_SEND` chooser Intent
     * backed by `FileProvider` (with text fallback if FileProvider is unavailable).
     */
    fun buildShareIntent(
        context: Context,
        baseName: String,
        extension: String,
        bytes: ByteArray,
        mimeType: String = mimeTypeForExtension(extension),
    ): Intent {
        val ext = extension.trim().lowercase().trimStart('.').ifBlank { "txt" }
        val safe = sanitizeBaseName(baseName)
        val fileName = "$safe.$ext"
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val outFile = File(exportDir, fileName)
        runCatching { outFile.writeBytes(bytes) }

        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        }.getOrNull()

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_SUBJECT, fileName)
            if (uri != null) {
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else if (mimeType.startsWith("text/") || ext in setOf("md", "json", "csv", "svg")) {
                putExtra(Intent.EXTRA_TEXT, bytes.toString(Charsets.UTF_8))
            }
        }
        return Intent.createChooser(sendIntent, "مشاركة $fileName")
    }
}
