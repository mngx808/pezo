package com.pezo.agent.ui

import com.pezo.agent.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases API for newer Pezo APK versions.
 */
object UpdateChecker {
    const val LATEST_RELEASE_API = "https://api.github.com/repos/mngx808/pezo/releases/latest"

    data class ReleaseInfo(
        val tagName: String,
        val version: String,
        val title: String,
        val notes: String,
        val apkDownloadUrl: String?,
        val htmlUrl: String,
    )

    data class UpdateCheckResult(
        val currentVersion: String,
        val latest: ReleaseInfo,
        val updateAvailable: Boolean,
    )

    fun parseSemVer(raw: String): Triple<Int, Int, Int> {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore("-")
            .substringBefore("+")
        val parts = cleaned.split(".")
        val major = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val patch = parts.getOrNull(2)?.toIntOrNull() ?: 0
        return Triple(major, minor, patch)
    }

    fun isNewerVersion(current: String, candidate: String): Boolean {
        val (cMaj, cMin, cPat) = parseSemVer(current)
        val (nMaj, nMin, nPat) = parseSemVer(candidate)
        return when {
            nMaj != cMaj -> nMaj > cMaj
            nMin != cMin -> nMin > cMin
            else -> nPat > cPat
        }
    }

    fun parseReleaseJson(rawJson: String): ReleaseInfo {
        val obj = JSONObject(rawJson)
        val tagName = obj.optString("tag_name", "").trim()
        val version = tagName.removePrefix("v").removePrefix("V")
        val title = obj.optString("name", tagName).ifBlank { tagName }
        val notes = obj.optString("body", "").trim()
        val htmlUrl = obj.optString("html_url", "https://github.com/mngx808/pezo/releases")

        var apkUrl: String? = null
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name", "").lowercase()
                val dl = a.optString("browser_download_url", "")
                if (name.endsWith(".apk") && dl.startsWith("https://")) {
                    apkUrl = dl
                    break
                }
            }
        }
        return ReleaseInfo(
            tagName = tagName,
            version = version,
            title = title,
            notes = notes,
            apkDownloadUrl = apkUrl,
            htmlUrl = htmlUrl,
        )
    }

    suspend fun checkLatestRelease(
        currentVersion: String = BuildConfig.VERSION_NAME,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 10000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "Pezo-Android/$currentVersion")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("GitHub API HTTP $code: ${body.take(180)}")
            }
            val latest = parseReleaseJson(body)
            UpdateCheckResult(
                currentVersion = currentVersion,
                latest = latest,
                updateAvailable = isNewerVersion(currentVersion, latest.tagName),
            )
        } finally {
            conn.disconnect()
        }
    }
}
