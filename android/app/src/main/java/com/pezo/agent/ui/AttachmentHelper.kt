package com.pezo.agent.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import com.pezo.agent.api.ChatAttachmentPayload
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/**
 * Lightweight native Android reader for Images (Vision Base64 JPEG), PDFs (text + page render fallback),
 * DOCX (`word/document.xml` unzip extraction), and Text/Code/CSV/Markdown files — zero heavy libs!
 */
object AttachmentHelper {

    fun fromUri(context: Context, uri: Uri, preferredKind: String): ChatAttachmentPayload {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri).orEmpty().lowercase()
        val name = queryFileName(context, uri) ?: when (preferredKind) {
            "image" -> "photo.jpg"
            "document" -> "document.pdf"
            else -> "file.txt"
        }
        val lowerName = name.lowercase()

        if (preferredKind == "image" || mime.startsWith("image/")) {
            val b64 = encodeImageResizedBase64(context, uri)
            return ChatAttachmentPayload(
                kind = "image",
                name = name,
                mimeType = "image/jpeg",
                base64Data = b64,
            )
        }

        if (lowerName.endsWith(".docx") || mime.contains("wordprocessingml")) {
            val text = extractDocxText(context, uri)
            return ChatAttachmentPayload(
                kind = "document",
                name = name,
                mimeType = mime,
                textContent = text.ifBlank { "[DOCX attached: $name]" },
            )
        }

        if (lowerName.endsWith(".pdf") || mime == "application/pdf") {
            val text = extractPdfTextHeuristic(context, uri)
            return if (text.length >= 40) {
                ChatAttachmentPayload(
                    kind = "document",
                    name = name,
                    mimeType = "application/pdf",
                    textContent = text,
                )
            } else {
                // Scanned/image-only PDF: render page 1 via native Android PdfRenderer -> send to Vision!
                val pageB64 = renderPdfFirstPageBase64(context, uri)
                if (pageB64 != null) {
                    ChatAttachmentPayload(
                        kind = "image",
                        name = "$name (Page 1)",
                        mimeType = "image/jpeg",
                        base64Data = pageB64,
                    )
                } else {
                    ChatAttachmentPayload(
                        kind = "document",
                        name = name,
                        mimeType = "application/pdf",
                        textContent = text.ifBlank { "[PDF attached: $name]" },
                    )
                }
            }
        }

        val rawBytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
        val text = rawBytes.toString(Charsets.UTF_8).take(16_000)
        return ChatAttachmentPayload(
            kind = "file",
            name = name,
            mimeType = mime.ifBlank { "text/plain" },
            textContent = text,
        )
    }

    private fun queryFileName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun encodeImageResizedBase64(context: Context, uri: Uri): String {
        val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return ""
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return Base64.encodeToString(raw, Base64.NO_WRAP)
        val maxDim = 1024
        val scaled = if (bmp.width > maxDim || bmp.height > maxDim) {
            val scale = maxDim.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
        } else {
            bmp
        }
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    private fun extractDocxText(context: Context, uri: Uri): String {
        return runCatching {
            val sb = StringBuilder()
            context.contentResolver.openInputStream(uri)?.use { ins ->
                ZipInputStream(ins).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (entry.name == "word/document.xml") {
                            val xml = zis.readBytes().toString(Charsets.UTF_8)
                            val clean = xml
                                .replace(Regex("</w:p>"), "\n")
                                .replace(Regex("<[^>]+>"), " ")
                                .replace(Regex("[ \\t]+"), " ")
                                .trim()
                            sb.append(clean.take(15_000))
                            break
                        }
                        entry = zis.nextEntry
                    }
                }
            }
            sb.toString()
        }.getOrDefault("")
    }

    private fun extractPdfTextHeuristic(context: Context, uri: Uri): String {
        return runCatching {
            val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return ""
            val latin = String(raw, Charsets.ISO_8859_1)
            val sb = StringBuilder()
            val regex = Regex("\\(([^()]{2,200})\\)")
            for (m in regex.findAll(latin)) {
                val chunk = m.groupValues[1]
                    .replace("\\n", "\n")
                    .replace("\\(", "(")
                    .replace("\\)", ")")
                    .trim()
                val readable = chunk.count { it.isLetterOrDigit() || it == ' ' || it in '\u0600'..'\u06FF' }
                if (chunk.length >= 3 && readable.toFloat() / chunk.length > 0.65f) {
                    sb.append(chunk).append(' ')
                    if (sb.length > 14_000) break
                }
            }
            sb.toString().trim()
        }.getOrDefault("")
    }

    private fun renderPdfFirstPageBase64(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (renderer.pageCount <= 0) return null
                    renderer.openPage(0).use { page ->
                        val bmp = Bitmap.createBitmap(
                            minOf(1024, page.width * 2),
                            minOf(1400, page.height * 2),
                            Bitmap.Config.ARGB_8888,
                        )
                        bmp.eraseColor(0xFFFFFFFF.toInt())
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val baos = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                        Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    }
                }
            }
        }.getOrNull()
    }
}
