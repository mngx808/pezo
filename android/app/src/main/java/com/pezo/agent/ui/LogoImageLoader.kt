package com.pezo.agent.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Zero-bloat async company logo loader with in-memory LRU cache and disk cache (`cacheDir/mcp_logos`)
 * so the 1,050+ MCP Directory displays crisp official company brand logos without inflating APK size.
 */
object LogoImageLoader {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val memCache = object : LruCache<String, Bitmap>(96) {}

    fun loadInto(
        context: Context,
        url: String?,
        imageView: ImageView,
        onLoaded: () -> Unit,
        onFallback: () -> Unit,
    ) {
        val cleanUrl = url?.trim().orEmpty()
        if (cleanUrl.isEmpty() || !cleanUrl.startsWith("http")) {
            onFallback()
            return
        }

        imageView.tag = cleanUrl
        memCache.get(cleanUrl)?.let { cached ->
            imageView.imageTintList = null
            imageView.setImageBitmap(cached)
            onLoaded()
            return
        }

        onFallback()
        val cacheDir = File(context.applicationContext.cacheDir, "mcp_logos").apply { mkdirs() }
        val file = File(cacheDir, "${md5(cleanUrl)}.png")

        scope.launch {
            val bmp = runCatching {
                if (file.isFile && file.length() > 64) {
                    BitmapFactory.decodeFile(file.absolutePath)
                } else {
                    val conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5_000
                        readTimeout = 5_000
                        setRequestProperty("User-Agent", "Pezo-Android/0.5.0")
                    }
                    if (conn.responseCode in 200..299) {
                        val bytes = conn.inputStream.use { it.readBytes() }
                        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (decoded != null && decoded.width >= 16) {
                            file.writeBytes(bytes)
                            decoded
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
            }.getOrNull()

            if (bmp != null) {
                memCache.put(cleanUrl, bmp)
                withContext(Dispatchers.Main) {
                    if (imageView.tag == cleanUrl) {
                        imageView.imageTintList = null
                        imageView.setImageBitmap(bmp)
                        onLoaded()
                    }
                }
            }
        }
    }

    private fun md5(input: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
