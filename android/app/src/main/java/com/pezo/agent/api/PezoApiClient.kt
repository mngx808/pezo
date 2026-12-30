package com.pezo.agent.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/**
 * Zero-bloat Kotlin HTTP client communicating with `pezo-core`'s localhost REST API
 * using standard `HttpURLConnection` and `org.json`.
 */
class PezoApiClient(
    private val baseUrlProvider: () -> String,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 60_000,
) {
    private fun baseUrl(): String = baseUrlProvider().trim().trimEnd('/')

    suspend fun getHealth(): HealthStatus = withContext(Dispatchers.IO) {
        val raw = requestJson("GET", "/health", null)
        val json = JSONObject(raw)
        val brain = json.optJSONObject("brain") ?: JSONObject()
        val mcp = json.optJSONObject("mcp") ?: JSONObject()
        val voice = json.optJSONObject("voice") ?: JSONObject()

        HealthStatus(
            ok = json.optString("status") == "ok",
            version = json.optString("version", "0.4.0"),
            nodes = brain.optInt("nodes", 0),
            synapses = brain.optInt("synapses", 0),
            checkpoints = brain.optInt("checkpoints", 0),
            pendingApprovals = brain.optInt("pending_approvals", 0),
            totalMcpCatalog = mcp.optInt("total_catalog", 0),
            activeSandboxes = mcp.optInt("active_sandboxes", 0),
            defaultTtsVoice = voice.optString("default_tts_voice", "ar-EG-SalmaNeural"),
        )
    }

    suspend fun chat(
        message: String,
        provider: String?,
        model: String?,
        thinking: String,
    ): ChatResponse = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("message", message)
            .put("thinking", thinking)
        if (!provider.isNullOrBlank()) payload.put("provider", provider)
        if (!model.isNullOrBlank()) payload.put("model", model)

        val raw = requestJson("POST", "/chat", payload.toString())
        val json = JSONObject(raw)
        ChatResponse(
            reply = json.optString("reply", ""),
            thinking = json.optString("thinking").takeIf { it.isNotBlank() && it != "null" },
            provider = json.optString("provider", provider ?: "auto"),
            model = json.optString("model", model ?: ""),
            fallbackUsed = json.optBoolean("fallback_used", false),
            recalledMemories = json.optInt("recalled_memories", 0),
            activeMcpTools = json.optInt("active_mcp_tools", 0),
        )
    }

    suspend fun listModels(): List<ModelPresetItem> = withContext(Dispatchers.IO) {
        val raw = requestJson("GET", "/models", null)
        val arr = JSONObject(raw).optJSONArray("presets") ?: return@withContext emptyList()
        val out = ArrayList<ModelPresetItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                ModelPresetItem(
                    id = o.getString("id"),
                    label = o.optString("label", o.getString("id")),
                    provider = o.optString("provider", "gemini"),
                    supportsThinking = o.optBoolean("supports_thinking", false),
                    badge = o.optString("badge", ""),
                ),
            )
        }
        out
    }

    suspend fun testKeyConnection(provider: String, apiKey: String? = null): ProviderTestResponse =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("provider", provider)
            if (!apiKey.isNullOrBlank()) body.put("api_key", apiKey.trim())
            val raw = requestJson("POST", "/config/keys/test", body.toString())
            val json = JSONObject(raw)
            ProviderTestResponse(
                ok = json.optBoolean("ok", false),
                provider = json.optString("provider", provider),
                latencyMs = json.optLong("latency_ms", 0L),
                message = json.optString("message", ""),
            )
        }

    suspend fun runTask(goal: String): TaskResult = withContext(Dispatchers.IO) {
        val body = JSONObject().put("goal", goal).toString()
        val raw = requestJson("POST", "/api/v1/tasks", body)
        parseTaskResult(JSONObject(raw))
    }

    suspend fun decideApproval(approvalId: String, approve: Boolean): TaskResult? =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("approve", approve)
                .put("auto_resume", approve)
                .toString()
            val raw = requestJson("POST", "/api/v1/approvals/${enc(approvalId)}", body)
            val json = JSONObject(raw)
            val resumed = json.optJSONObject("resumed")
            resumed?.let { parseTaskResult(it) }
        }

    suspend fun searchMcpCatalog(
        query: String = "",
        category: String = "",
        enabledOnly: Boolean = false,
        pinnedOrEnabledOnly: Boolean = false,
        limit: Int = 100,
        offset: Int = 0,
    ): McpCatalogPage = withContext(Dispatchers.IO) {
        val params = buildString {
            append("?limit=").append(limit)
            append("&offset=").append(offset)
            if (query.isNotBlank()) append("&q=").append(enc(query.trim()))
            if (category.isNotBlank() && !category.equals("all", ignoreCase = true)) {
                append("&category=").append(enc(category.trim()))
            }
            if (enabledOnly) append("&enabled_only=true")
            if (pinnedOrEnabledOnly) append("&pinned_or_enabled_only=true")
        }
        val raw = requestJson("GET", "/mcp/catalog$params", null)
        val json = JSONObject(raw)
        val arr = json.optJSONArray("items")
        val items = ArrayList<McpServerItem>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items.add(
                    McpServerItem(
                        id = o.getString("id"),
                        title = o.optString("title", o.getString("id")),
                        description = o.optString("description", ""),
                        transport = o.optString("transport", "stdio"),
                        category = o.optString("category", "general"),
                        icon = o.optString("icon", "code"),
                        accentColor = o.optString("accent_color", "#3B82F6"),
                        authBadge = o.optString("auth_badge", "No Auth"),
                        enabled = o.optBoolean("enabled", false),
                        pinned = o.optBoolean("pinned", false),
                        source = o.optString("source", "curated"),
                    ),
                )
            }
        }
        val catsArr = json.optJSONArray("categories")
        val categories = ArrayList<String>()
        if (catsArr != null) {
            for (i in 0 until catsArr.length()) {
                categories.add(catsArr.getString(i))
            }
        }
        McpCatalogPage(
            totalCatalog = json.optInt("total_catalog", items.size),
            enabledCount = json.optInt("enabled_count", 0),
            matched = json.optInt("matched", items.size),
            categories = categories,
            items = items,
        )
    }

    suspend fun syncMcpCatalog(limit: Int = 200, registryUrl: String? = null): Int =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("limit", limit)
            if (!registryUrl.isNullOrBlank()) body.put("registry_url", registryUrl.trim())
            val raw = requestJson("POST", "/mcp/catalog/sync", body.toString())
            JSONObject(raw).optInt("total_catalog", 0)
        }

    suspend fun toggleMcp(id: String, enabled: Boolean): McpToggleResponse =
        withContext(Dispatchers.IO) {
            val raw = if (id.contains('/')) {
                val body = JSONObject()
                    .put("id", id)
                    .put("enabled", enabled)
                    .toString()
                requestJson("POST", "/mcp/toggle", body)
            } else {
                val body = JSONObject().put("enabled", enabled).toString()
                requestJson("POST", "/mcp/${enc(id)}/toggle", body)
            }
            val json = JSONObject(raw)
            val active = json.optJSONObject("active")
            val pid = if (active != null && active.has("pid") && !active.isNull("pid")) {
                active.optInt("pid")
            } else {
                null
            }
            McpToggleResponse(
                id = json.optString("id", id),
                enabled = json.optBoolean("enabled", enabled),
                pid = pid,
                activeToolCount = json.optInt("active_tool_count", 0),
            )
        }

    suspend fun synthesizeSpeech(text: String, voice: String? = null): TtsAudioPayload =
        withContext(Dispatchers.IO) {
            val bodyObj = JSONObject().put("text", text)
            if (!voice.isNullOrBlank()) {
                bodyObj.put("voice", voice)
            }
            val conn = openConnection("POST", "/voice/tts")
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.doOutput = true
            conn.outputStream.use { it.write(bodyObj.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            if (code !in 200..299) {
                throw IllegalStateException("TTS failed (HTTP $code): ${extractErrorMessage(bytes.toString(Charsets.UTF_8))}")
            }
            TtsAudioPayload(
                bytes = bytes,
                contentType = conn.contentType ?: "audio/mpeg",
                provider = conn.getHeaderField("X-Pezo-Voice-Provider") ?: "edge_neural",
                voice = conn.getHeaderField("X-Pezo-Voice-Name") ?: (voice ?: "ar-EG-SalmaNeural"),
                fallbackUsed = conn.getHeaderField("X-Pezo-Fallback-Used") == "true",
            )
        }

    suspend fun transcribeAudio(
        audioBytes: ByteArray,
        mimeType: String = "audio/mp4",
        filename: String = "recording.m4a",
        languageHint: String = "ar-EG,en",
    ): SttTranscript = withContext(Dispatchers.IO) {
        val boundary = "----PezoBoundary${UUID.randomUUID().toString().replace("-", "")}"
        val conn = openConnection("POST", "/voice/stt")
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        conn.doOutput = true

        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { dos ->
            dos.writeBytes("--$boundary\r\n")
            dos.writeBytes("Content-Disposition: form-data; name=\"language_hint\"\r\n\r\n")
            dos.write(languageHint.toByteArray(Charsets.UTF_8))
            dos.writeBytes("\r\n")

            dos.writeBytes("--$boundary\r\n")
            dos.writeBytes("Content-Disposition: form-data; name=\"audio\"; filename=\"$filename\"\r\n")
            dos.writeBytes("Content-Type: $mimeType\r\n\r\n")
            dos.write(audioBytes)
            dos.writeBytes("\r\n--$boundary--\r\n")
        }

        conn.outputStream.use { it.write(baos.toByteArray()) }
        val code = conn.responseCode
        val respText = readResponseText(conn, code)
        if (code !in 200..299) {
            throw IllegalStateException("STT failed (HTTP $code): ${extractErrorMessage(respText)}")
        }
        val json = JSONObject(respText)
        SttTranscript(
            text = json.optString("text", ""),
            provider = json.optString("provider", "gemini_stt"),
            model = json.optString("model", ""),
            fallbackUsed = json.optBoolean("fallback_used", false),
        )
    }

    suspend fun getKeyStatus(): Map<String, Boolean> = withContext(Dispatchers.IO) {
        val raw = requestJson("GET", "/config/keys", null)
        val arr = JSONObject(raw).optJSONArray("keys") ?: return@withContext emptyMap()
        val out = LinkedHashMap<String, Boolean>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out[o.getString("name")] = o.optBoolean("configured", false)
        }
        out
    }

    suspend fun syncKeysToCore(keys: Map<String, String>): Map<String, Boolean> =
        withContext(Dispatchers.IO) {
            val keyObj = JSONObject()
            for ((k, v) in keys) {
                keyObj.put(k, v)
            }
            val body = JSONObject().put("keys", keyObj).toString()
            val raw = requestJson("POST", "/config/keys", body)
            val arr = JSONObject(raw).optJSONObject("status")?.optJSONArray("keys")
                ?: return@withContext emptyMap()
            val out = LinkedHashMap<String, Boolean>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out[o.getString("name")] = o.optBoolean("configured", false)
            }
            out
        }

    suspend fun exportSyncBundle(): SyncBundle = withContext(Dispatchers.IO) {
        val raw = requestJson("GET", "/sync/bundle", null)
        val json = JSONObject(raw)
        SyncBundle(
            brainBytes = json.optInt("brain_bytes", 0),
            brainSha256 = json.optString("brain_sha256", ""),
            brainDbBase64 = json.optString("brain_db_base64", ""),
            stateJson = json.optJSONObject("state")?.toString(2) ?: "{}",
        )
    }

    private fun parseTaskResult(json: JSONObject): TaskResult {
        val task = json.optJSONObject("task") ?: JSONObject()
        val summary = task.optString("result_summary").takeIf { it.isNotBlank() && it != "null" }
            ?: "Status: ${task.optString("status", "unknown")}"
        val nextProp =
            task.optString("next_task_proposal").takeIf { it.isNotBlank() && it != "null" }
        val pendingApp =
            json.optString("pending_approval_id").takeIf { it.isNotBlank() && it != "null" }
        return TaskResult(
            taskId = task.optString("id", ""),
            goal = task.optString("goal", ""),
            status = task.optString("status", "unknown"),
            summary = summary,
            nextTaskProposal = nextProp,
            pendingApprovalId = pendingApp,
            stepsExecuted = json.optInt("steps_executed", 0),
        )
    }

    private fun openConnection(method: String, path: String): HttpURLConnection {
        val url = URL("${baseUrl()}$path")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.setRequestProperty("Accept", "application/json")
        return conn
    }

    private fun requestJson(method: String, path: String, jsonBody: String?): String {
        val conn = openConnection(method, path)
        if (jsonBody != null) {
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.doOutput = true
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val text = readResponseText(conn, code)
        if (code !in 200..299) {
            throw IllegalStateException(extractErrorMessage(text).ifBlank { "HTTP $code on $method $path" })
        }
        return text
    }

    private fun extractErrorMessage(raw: String): String {
        return runCatching {
            val obj = JSONObject(raw)
            obj.optString("message").takeIf { it.isNotBlank() } ?: raw
        }.getOrDefault(raw)
    }

    private fun readResponseText(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
