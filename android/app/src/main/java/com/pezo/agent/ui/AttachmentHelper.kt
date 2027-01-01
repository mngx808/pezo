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
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

/**
 * Lightweight native Android reader for:
 * - Images (OOM-safe inSampleSize downsampling + adaptive JPEG compression + thumbnail decode)
 * - PDFs (uncompressed literal strings + pure-Java `/FlateDecode` decompression + PdfRenderer page-1 fallback)
 * - DOCX (`word/document.xml` extraction)
 * - Text/Code/CSV/Markdown/JSON files with 64 KB raw byte guard & 16,000-char UTF-8 truncation guard.
 */
object AttachmentHelper {

    const val MAX_TEXT_RAW_BYTES = 64 * 1024
    const val MAX_TEXT_CHARS = 16_000
    const val MAX_IMAGE_DIM_PX = 1024
    const val TARGET_MAX_JPEG_BYTES = 700 * 1024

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
                mimeType = mime.ifBlank { "application/vnd.openxmlformats-officedocument.wordprocessingml.document" },
                textContent = text.ifBlank { "[DOCX attached: $name]" },
            )
        }

        if (lowerName.endsWith(".pdf") || mime == "application/pdf") {
            val rawBytes = readUpTo(context, uri, 8 * 1024 * 1024)
            val text = extractPdfText(rawBytes)
            return if (text.length >= 24) {
                ChatAttachmentPayload(
                    kind = "document",
                    name = name,
                    mimeType = "application/pdf",
                    textContent = text.take(MAX_TEXT_CHARS),
                )
            } else {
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

        val rawBytes = readUpTo(context, uri, MAX_TEXT_RAW_BYTES)
        val rawText = rawBytes.toString(Charsets.UTF_8)
        val ext = name.substringAfterLast('.', "txt").lowercase()
        val lineCount = rawText.lineSequence().count()
        val clipped = rawText.take(MAX_TEXT_CHARS)
        val formatted = if (rawText.length > MAX_TEXT_CHARS || rawBytes.size >= MAX_TEXT_RAW_BYTES) {
            "[$name | .$ext | $lineCount+ سطر — مقتطع عند ${clipped.length} حرف]\n$clipped"
        } else {
            "[$name | .$ext | $lineCount سطر]\n$clipped"
        }
        return ChatAttachmentPayload(
            kind = "file",
            name = name,
            mimeType = mime.ifBlank { "text/plain" },
            textContent = formatted,
        )
    }

    /** Decodes a compact preview thumbnail from base64 image data for composer chips. */
    fun decodeThumbnailBitmap(base64Data: String?, maxPx: Int = 96): Bitmap? {
        if (base64Data.isNullOrBlank()) return null
        return runCatching {
            val clean = base64Data.substringAfter(',', base64Data).trim()
            val bytes = Base64.decode(clean, Base64.DEFAULT)
            val bmp = decodeSampledBitmap(bytes, maxPx) ?: return null
            if (bmp.width > maxPx || bmp.height > maxPx) {
                val scale = maxPx.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                bmp
            }
        }.getOrNull()
    }

    /** Compresses arbitrary image bytes safely using power-of-2 `inSampleSize` and adaptive JPEG quality. */
    fun compressImageBytesToBase64(raw: ByteArray, maxDim: Int = MAX_IMAGE_DIM_PX): String {
        if (raw.isEmpty()) return ""
        val bmp = decodeSampledBitmap(raw, maxDim)
            ?: return Base64.encodeToString(raw, Base64.NO_WRAP)
        val scaled = if (bmp.width > maxDim || bmp.height > maxDim) {
            val scale = maxDim.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
            Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bmp
        }
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, baos)
        if (baos.size() > TARGET_MAX_JPEG_BYTES) {
            baos.reset()
            scaled.compress(Bitmap.CompressFormat.JPEG, 65, baos)
        }
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    /**
     * Extracts readable text from BOTH uncompressed PDF literal strings `(...)` AND
     * zlib-compressed `/FlateDecode` `stream ... endstream` blocks (pure Java `Inflater`).
     */
    fun extractPdfText(raw: ByteArray, maxChars: Int = MAX_TEXT_CHARS): String {
        if (raw.isEmpty() || maxChars <= 0) return ""
        val sb = StringBuilder()
        val seen = HashSet<String>()

        val streamMarker = "stream".toByteArray(Charsets.ISO_8859_1)
        val endStreamMarker = "endstream".toByteArray(Charsets.ISO_8859_1)
        val flateMarker = "FlateDecode".toByteArray(Charsets.ISO_8859_1)

        var cursor = 0
        while (cursor < raw.size && sb.length < maxChars) {
            val kwPos = indexOfBytes(raw, streamMarker, cursor)
            if (kwPos < 0) break
            val afterKw = kwPos + streamMarker.size
            val prevOk = kwPos == 0 || raw[kwPos - 1].toInt().toChar() in listOf('\n', '\r', ' ', '\t', '>')
            val dataStart = when {
                !prevOk -> -1
                afterKw + 1 < raw.size && raw[afterKw] == '\r'.code.toByte() && raw[afterKw + 1] == '\n'.code.toByte() -> afterKw + 2
                afterKw < raw.size && (raw[afterKw] == '\n'.code.toByte() || raw[afterKw] == '\r'.code.toByte()) -> afterKw + 1
                else -> -1
            }
            if (dataStart < 0) {
                cursor = afterKw
                continue
            }
            val endPos = indexOfBytes(raw, endStreamMarker, dataStart)
            if (endPos < 0) break
            var dataEnd = endPos
            while (dataEnd > dataStart && (raw[dataEnd - 1] == '\r'.code.toByte() || raw[dataEnd - 1] == '\n'.code.toByte())) {
                dataEnd--
            }
            val dictStart = (kwPos - 256).coerceAtLeast(0)
            val isFlate = indexOfBytes(raw, flateMarker, dictStart, kwPos) >= 0
            if (dataEnd > dataStart) {
                val slice = raw.copyOfRange(dataStart, dataEnd)
                if (isFlate) {
                    decompressPdfStream(slice)?.let { decoded ->
                        collectPdfLiteralStrings(decoded, sb, seen, maxChars)
                    }
                } else {
                    collectPdfLiteralStrings(slice, sb, seen, maxChars)
                }
            }
            cursor = endPos + endStreamMarker.size
        }

        if (sb.length < 24) {
            collectPdfLiteralStrings(raw, sb, seen, maxChars)
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim().take(maxChars)
    }

    private fun decompressPdfStream(slice: ByteArray): ByteArray? {
        for (nowrap in listOf(false, true)) {
            val inflater = Inflater(nowrap)
            try {
                inflater.setInput(slice)
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var total = 0
                while (!inflater.finished() && total < 2 * 1024 * 1024) {
                    val n = inflater.inflate(buf)
                    if (n <= 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                        break
                    }
                    out.write(buf, 0, n)
                    total += n
                }
                if (out.size() > 0) return out.toByteArray()
            } catch (_: Exception) {
                // Try raw deflate next
            } finally {
                inflater.end()
            }
        }
        return null
    }

    private fun collectPdfLiteralStrings(
        data: ByteArray,
        out: StringBuilder,
        seen: HashSet<String>,
        maxChars: Int,
    ) {
        var i = 0
        while (i < data.size && out.length < maxChars) {
            if (data[i] != '('.code.toByte()) {
                i++
                continue
            }
            i++
            var depth = 1
            val buf = ByteArrayOutputStream()
            while (i < data.size && depth > 0) {
                val b = data[i].toInt() and 0xFF
                if (b == '\\'.code && i + 1 < data.size) {
                    i++
                    when (val esc = data[i].toInt() and 0xFF) {
                        'n'.code -> buf.write('\n'.code)
                        'r'.code, 't'.code, 'b'.code, 'f'.code -> buf.write(' '.code)
                        '('.code, ')'.code, '\\'.code -> buf.write(esc)
                        else -> buf.write(esc)
                    }
                    i++
                    continue
                }
                when (b) {
                    '('.code -> {
                        depth++
                        buf.write(b)
                    }
                    ')'.code -> {
                        depth--
                        if (depth > 0) buf.write(b)
                    }
                    else -> buf.write(b)
                }
                i++
                if (buf.size() > 4096) break
            }
            if (buf.size() < 2) continue
            val chunk = buf.toString(Charsets.UTF_8.name()).trim()
            val readable = chunk.count {
                it.isLetterOrDigit() || it == ' ' || it == '.' || it == ',' || it == ':' || it == '-' || it in '\u0600'..'\u06FF'
            }
            if (chunk.length >= 2 && readable.toFloat() / chunk.length >= 0.65f && seen.add(chunk)) {
                if (out.isNotEmpty()) out.append(' ')
                out.append(chunk)
            }
        }
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int, to: Int = haystack.size): Int {
        val end = to.coerceAtMost(haystack.size)
        if (needle.isEmpty() || end - from < needle.size) return -1
        val maxStart = end - needle.size
        outer@ for (i in from..maxStart) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun decodeSampledBitmap(raw: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
    }

    private fun readUpTo(context: Context, uri: Uri, maxBytes: Int): ByteArray {
        val ins = context.contentResolver.openInputStream(uri) ?: return ByteArray(0)
        return ins.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (total < maxBytes) {
                val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toByteArray()
        }
    }

    private fun queryFileName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun encodeImageResizedBase64(context: Context, uri: Uri): String {
        val raw = readUpTo(context, uri, 12 * 1024 * 1024)
        return compressImageBytesToBase64(raw, MAX_IMAGE_DIM_PX)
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
                            sb.append(clean.take(MAX_TEXT_CHARS))
                            break
                        }
                        entry = zis.nextEntry
                    }
                }
            }
            sb.toString()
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
                        bmp.compress(Bitmap.CompressFormat.JPEG, 80, baos)
                        Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    }
                }
            }
        }.getOrNull()
    }
}
