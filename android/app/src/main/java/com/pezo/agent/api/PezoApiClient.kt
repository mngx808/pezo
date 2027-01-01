package com.pezo.agent.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-bloat Kotlin HTTP client communicating with `pezo-core`'s localhost REST API
 * using standard `HttpURLConnection` and `org.json`.
 */
class PezoApiClient(
    private val baseUrlProvider: () -> String,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 60_000,
) {
    private val activeChatConn = AtomicReference<HttpURLConnection?>(null)

    private fun baseUrl(): String = baseUrlProvider().trim().trimEnd('/')

    /** Immediately disconnects any in-flight `/chat` HTTP socket without blocking the UI thread. */
    fun abortActiveChat() {
        val conn = activeChatConn.getAndSet(null)
        if (conn != null) {
            Thread {
                runCatching { conn.disconnect() }
            }.start()
        }
    }

    suspend fun getHealth(): HealthStatus = withContext(Dispatchers.IO) {
        val raw = requestJson("GET", "/health", null)
        val json = JSONObject(raw)
        val brain = json.optJSONObject("brain") ?: JSONObject()
        val mcp = json.optJSONObject("mcp") ?: JSONObject()
        val voice = json.optJSONObject("voice") ?: JSONObject()

        HealthStatus(
            ok = json.optString("status") == "ok",
            version = json.optString("version", "0.8.0"),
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
        sessionId: String? = null,
        mode: String = "chat",
        attachments: List<ChatAttachmentPayload> = emptyList(),
        turnId: String? = null,
    ): ChatResponse = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("message", message)
            .put("thinking", thinking)
            .put("mode", mode)
        if (!provider.isNullOrBlank()) payload.put("provider", provider)
        if (!model.isNullOrBlank()) payload.put("model", model)
        if (!sessionId.isNullOrBlank()) payload.put("session_id", sessionId)
        if (!turnId.isNullOrBlank()) payload.put("turn_id", turnId)
        if (attachments.isNotEmpty()) {
            val arr = JSONArray()
            for (att in attachments) {
                val obj = JSONObject()
                    .put("kind", att.kind)
                    .put("name", att.name)
                    .put("mime_type", att.mimeType)
                if (!att.textContent.isNullOrBlank()) obj.put("text_content", att.textContent)
                if (!att.base64Data.isNullOrBlank()) obj.put("base64_data", att.base64Data)
                if (!att.url.isNullOrBlank()) obj.put("url", att.url)
                arr.put(obj)
            }
            payload.put("attachments", arr)
        }

        val conn = openConnection("POST", "/chat")
        activeChatConn.set(conn)
        val raw = try {
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.doOutput = true
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = readResponseText(conn, code)
            if (code !in 200..299) {
                throw IllegalStateException(extractErrorMessage(text).ifBlank { "HTTP $code on POST /chat" })
            }
            text
        } finally {
            activeChatConn.compareAndSet(conn, null)
        }

        val json = JSONObject(raw)
        val toolsArr = json.optJSONArray("tools_used")
        val tools = ArrayList<String>()
        if (toolsArr != null) {
            for (i in 0 until toolsArr.length()) tools.add(toolsArr.getString(i))
        }
        val actionsArr = json.optJSONArray("pending_ui_actions")
        val actions = ArrayList<UiNavigationActionItem>()
        if (actionsArr != null) {
            for (i in 0 until actionsArr.length()) {
                val a = actionsArr.getJSONObject(i)
                actions.add(
                    UiNavigationActionItem(
                        target = a.optString("target", ""),
                        tab = a.optString("tab").takeIf { it.isNotBlank() && it != "null" },
                        message = a.optString("message", ""),
                    ),
                )
            }
        }
        val consObj = json.optJSONObject("consolidation")
        val consolidation = consObj?.let { parseConsolidationReport(it) }
        val codeDiffs = ArrayList<SelfFileDiffItem>()
        json.optJSONArray("code_diffs")?.let { arr ->
            for (i in 0 until arr.length()) {
                val d = arr.getJSONObject(i)
                codeDiffs.add(
                    SelfFileDiffItem(
                        path = d.optString("path", ""),
                        status = d.optString("status", "modified"),
                        addedLines = d.optInt("added_lines", 0),
                        removedLines = d.optInt("removed_lines", 0),
                        diff = d.optString("diff", ""),
                    ),
                )
            }
        }
        val webSources = ArrayList<WebSearchItem>()
        json.optJSONArray("web_sources")?.let { arr ->
            for (i in 0 until arr.length()) {
                val w = arr.getJSONObject(i)
                val url = w.optString("url", "")
                if (url.isNotBlank()) {
                    webSources.add(
                        WebSearchItem(
                            title = w.optString("title", url),
                            url = url,
                            snippet = w.optString("snippet", ""),
                            source = w.optString("source", "web_search"),
                        ),
                    )
                }
            }
        }
        val executionSteps = parseExecutionSteps(json.optJSONArray("execution_steps"))
        ChatResponse(
            sessionId = json.optString("session_id", sessionId.orEmpty()),
            reply = json.optString("reply", ""),
            thinking = json.optString("thinking").takeIf { it.isNotBlank() && it != "null" },
            provider = json.optString("provider", provider ?: "auto"),
            model = json.optString("model", model ?: ""),
            fallbackUsed = json.optBoolean("fallback_used", false),
            recalledMemories = json.optInt("recalled_memories", 0),
            activeMcpTools = json.optInt("active_mcp_tools", 0),
            toolsUsed = tools,
            learnedRule = json.optString("learned_rule").takeIf { it.isNotBlank() && it != "null" },
            generatedImageB64 = json.optString("generated_image_b64").takeIf { it.isNotBlank() && it != "null" },
            generatedImageMime = json.optString("generated_image_mime").takeIf { it.isNotBlank() && it != "null" },
            uiConfigUpdated = json.optBoolean("ui_config_updated", false),
            pendingUiActions = actions,
            consolidation = consolidation,
            suggestedMode = json.optString("suggested_mode").takeIf { it.isNotBlank() && it != "null" },
            executablePlan = json.optString("executable_plan").takeIf { it.isNotBlank() && it != "null" },
            pendingStmCount = json.optInt("pending_stm_count", 0),
            codeDiffs = codeDiffs,
            webSources = webSources,
            executionSteps = executionSteps,
            contextUsagePercent = json.optInt("context_usage_percent", 0),
            estimatedTokens = json.optInt("estimated_tokens", 0),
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

    suspend fun pulseModels(): PulseScanReport = withContext(Dispatchers.IO) {
        val raw = requestJson("POST", "/models/pulse", "{}")
        val json = JSONObject(raw)
        val arr = json.optJSONArray("models")
        val list = ArrayList<PulseModelItem>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val lvlsArr = o.optJSONArray("thinking_levels")
                val levels = ArrayList<String>()
                if (lvlsArr != null) {
                    for (j in 0 until lvlsArr.length()) levels.add(lvlsArr.getString(j))
                }
                list.add(
                    PulseModelItem(
                        id = o.getString("id"),
                        label = o.optString("label", o.getString("id")),
                        provider = o.optString("provider", "gemini"),
                        providerLabel = o.optString("provider_label", "Key"),
                        latencyMs = o.optLong("latency_ms", 0L),
                        live = o.optBoolean("live", true),
                        supportsVision = o.optBoolean("supports_vision", false),
                        supportsPdf = o.optBoolean("supports_pdf", false),
                        thinkingLevels = levels.ifEmpty { listOf("off") },
                        badge = o.optString("badge", ""),
                    ),
                )
            }
        }
        PulseScanReport(
            liveProviders = json.optInt("live_providers", 0),
            totalModels = json.optInt("total_models", list.size),
            scanMs = json.optLong("scan_ms", 0L),
            recommendedProvider = json.optString("recommended_provider").takeIf { it.isNotBlank() && it != "null" },
            recommendedModel = json.optString("recommended_model").takeIf { it.isNotBlank() && it != "null" },
            models = list,
        )
    }

    // =========================================================================
    // Chat Sessions & Archive
    // =========================================================================

    suspend fun listSessions(archived: Boolean = false, query: String = ""): List<ChatSessionItem> =
        withContext(Dispatchers.IO) {
            val qs = buildString {
                append("?archived=").append(archived)
                if (query.isNotBlank()) append("&q=").append(enc(query.trim()))
            }
            val raw = requestJson("GET", "/sessions$qs", null)
            val arr = JSONObject(raw).optJSONArray("sessions") ?: return@withContext emptyList()
            val out = ArrayList<ChatSessionItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(parseSession(o))
            }
            out
        }

    suspend fun createSession(title: String = "New Chat", mode: String = "chat"): ChatSessionItem =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("title", title).put("mode", mode).toString()
            parseSession(JSONObject(requestJson("POST", "/sessions", body)))
        }

    suspend fun updateSession(
        id: String,
        title: String? = null,
        mode: String? = null,
        pinned: Boolean? = null,
        archived: Boolean? = null,
    ): ChatSessionItem = withContext(Dispatchers.IO) {
        val body = JSONObject()
        if (title != null) body.put("title", title)
        if (mode != null) body.put("mode", mode)
        if (pinned != null) body.put("pinned", pinned)
        if (archived != null) body.put("archived", archived)
        parseSession(JSONObject(requestJson("PATCH", "/sessions/${enc(id)}", body.toString())))
    }

    suspend fun deleteSession(id: String): Boolean = withContext(Dispatchers.IO) {
        val raw = requestJson("DELETE", "/sessions/${enc(id)}", null)
        JSONObject(raw).optBoolean("deleted", false)
    }

    suspend fun getSessionMessages(sessionId: String): List<StoredChatMessageItem> =
        withContext(Dispatchers.IO) {
            val raw = requestJson("GET", "/sessions/${enc(sessionId)}/messages", null)
            val arr = JSONObject(raw).optJSONArray("messages") ?: return@withContext emptyList()
            val out = ArrayList<StoredChatMessageItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val attList = ArrayList<String>()
                o.optJSONArray("attachments")?.let { a ->
                    for (j in 0 until a.length()) attList.add(a.getString(j))
                }
                val toolList = ArrayList<String>()
                o.optJSONArray("tools_used")?.let { t ->
                    for (j in 0 until t.length()) toolList.add(t.getString(j))
                }
                out.add(
                    StoredChatMessageItem(
                        id = o.getString("id"),
                        sessionId = o.optString("session_id", sessionId),
                        role = o.optString("role", "user"),
                        content = o.optString("content", ""),
                        thinking = o.optString("thinking").takeIf { it.isNotBlank() && it != "null" },
                        modelMeta = o.optString("model_meta").takeIf { it.isNotBlank() && it != "null" },
                        attachments = attList,
                        toolsUsed = toolList,
                        createdAt = o.optString("created_at", ""),
                    ),
                )
            }
            out
        }

    // =========================================================================
    // Neural Brain Graph, Self-Learning Rules & Skills
    // =========================================================================

    suspend fun getMemoryGraph(): NeuralGraphSnapshot = withContext(Dispatchers.IO) {
        val raw = requestJson("GET", "/memory/graph", null)
        val json = JSONObject(raw)
        val nodesArr = json.optJSONArray("nodes")
        val nodes = ArrayList<MemoryNodeItem>()
        if (nodesArr != null) {
            for (i in 0 until nodesArr.length()) {
                val o = nodesArr.getJSONObject(i)
                val tags = ArrayList<String>()
                o.optJSONArray("tags")?.let { t -> for (j in 0 until t.length()) tags.add(t.getString(j)) }
                nodes.add(
                    MemoryNodeItem(
                        id = o.getString("id"),
                        kind = o.optString("kind", "fact"),
                        title = o.optString("title", ""),
                        content = o.optString("content", ""),
                        tags = tags,
                        importance = o.optDouble("importance", 1.0),
                        accessCount = o.optInt("access_count", 0),
                        updatedAt = o.optString("updated_at", ""),
                    ),
                )
            }
        }
        val synArr = json.optJSONArray("synapses")
        val syns = ArrayList<SynapseItem>()
        if (synArr != null) {
            for (i in 0 until synArr.length()) {
                val o = synArr.getJSONObject(i)
                syns.add(
                    SynapseItem(
                        id = o.getString("id"),
                        sourceId = o.getString("source_id"),
                        targetId = o.getString("target_id"),
                        relation = o.optString("relation", "relates"),
                        weight = o.optDouble("weight", 0.5),
                    ),
                )
            }
        }
        val stats = json.optJSONObject("stats") ?: JSONObject()
        NeuralGraphSnapshot(
            nodes = nodes,
            synapses = syns,
            totalNodes = stats.optInt("nodes", nodes.size),
            totalSynapses = stats.optInt("synapses", syns.size),
        )
    }

    suspend fun addMemoryNode(kind: String, title: String, content: String, importance: Double = 1.5) =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("kind", kind)
                .put("title", title)
                .put("content", content)
                .put("importance", importance)
                .toString()
            requestJson("POST", "/api/v1/memory/nodes", body)
        }

    suspend fun deleteMemoryNode(id: String) = withContext(Dispatchers.IO) {
        requestJson("DELETE", "/memory/nodes/${enc(id)}", null)
    }

    suspend fun listLearningRules(): List<SelfLearningRuleItem> = withContext(Dispatchers.IO) {
        val raw = requestJson("GET", "/learning/rules", null)
        val arr = JSONObject(raw).optJSONArray("rules") ?: return@withContext emptyList()
        val out = ArrayList<SelfLearningRuleItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                SelfLearningRuleItem(
                    id = o.getString("id"),
                    title = o.optString("title", ""),
                    ruleText = o.optString("rule_text", ""),
                    source = o.optString("source", "auto"),
                    confidence = o.optDouble("confidence", 0.9),
                    enabled = o.optBoolean("enabled", true),
                ),
            )
        }
        out
    }

    suspend fun addLearningRule(title: String, ruleText: String) = withContext(Dispatchers.IO) {
        val body = JSONObject().put("title", title).put("rule_text", ruleText).toString()
        requestJson("POST", "/learning/rules", body)
    }

    suspend fun toggleLearningRule(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        val body = JSONObject().put("enabled", enabled).toString()
        requestJson("PATCH", "/learning/rules/${enc(id)}", body)
    }

    suspend fun deleteLearningRule(id: String) = withContext(Dispatchers.IO) {
        requestJson("DELETE", "/learning/rules/${enc(id)}", null)
    }

    suspend fun listSkills(): List<SkillItem> = withContext(Dispatchers.IO) {
        val raw = requestJson("GET", "/skills", null)
        val arr = JSONObject(raw).optJSONArray("skills") ?: return@withContext emptyList()
        val out = ArrayList<SkillItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                SkillItem(
                    id = o.getString("id"),
                    name = o.optString("name", ""),
                    description = o.optString("description", ""),
                    instructions = o.optString("instructions", ""),
                    category = o.optString("category", "general"),
                    enabled = o.optBoolean("enabled", true),
                    builtin = o.optBoolean("builtin", false),
                ),
            )
        }
        out
    }

    suspend fun upsertSkill(name: String, description: String, instructions: String, category: String = "custom") =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("name", name)
                .put("description", description)
                .put("instructions", instructions)
                .put("category", category)
                .put("enabled", true)
                .toString()
            requestJson("POST", "/skills", body)
        }

    suspend fun toggleSkill(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        val body = JSONObject().put("enabled", enabled).toString()
        requestJson("PATCH", "/skills/${enc(id)}", body)
    }

    suspend fun deleteSkill(id: String) = withContext(Dispatchers.IO) {
        requestJson("DELETE", "/skills/${enc(id)}", null)
    }

    // =========================================================================
    // Keys, Tasks, MCP Store, Voice & Sync
    // =========================================================================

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
                val reqEnvArr = o.optJSONArray("required_env")
                val firstEnvName = if (reqEnvArr != null && reqEnvArr.length() > 0) {
                    reqEnvArr.optJSONObject(0)?.optString("name")?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
                items.add(
                    McpServerItem(
                        id = o.getString("id"),
                        title = o.optString("title", o.getString("id")),
                        description = o.optString("description", ""),
                        transport = o.optString("transport", "stdio"),
                        category = o.optString("category", "general"),
                        icon = o.optString("icon", "code"),
                        accentColor = o.optString("accent_color", "#7C6AFF"),
                        authBadge = o.optString("auth_badge", "No Auth"),
                        logoUrl = o.optString("logo_url").takeIf { it.isNotBlank() && it != "null" },
                        enabled = o.optBoolean("enabled", false),
                        pinned = o.optBoolean("pinned", false),
                        source = o.optString("source", "curated"),
                        authKind = o.optString("auth_kind", ""),
                        authConfigured = o.optBoolean("auth_configured", false),
                        tokenUrl = o.optString("token_url").takeIf { it.isNotBlank() && it != "null" },
                        requiredEnvName = firstEnvName,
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

    suspend fun syncMcpCatalog(limit: Int = 1200, registryUrl: String? = null): Int =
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
            if (!voice.isNullOrBlank()) bodyObj.put("voice", voice)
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
            for ((k, v) in keys) keyObj.put(k, v)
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

    suspend fun getLoopStatus(): LoopStatusSnapshot = withContext(Dispatchers.IO) {
        val raw = requestJson("GET", "/api/v1/loop/status", null)
        val json = JSONObject(raw)
        val delivs = ArrayList<String>()
        json.optJSONArray("deliverables")?.let { a ->
            for (i in 0 until a.length()) delivs.add(a.getString(i))
        }
        val stages = ArrayList<String>()
        json.optJSONArray("stage_blueprint")?.let { a ->
            for (i in 0 until a.length()) stages.add(a.getString(i))
        }
        LoopStatusSnapshot(
            loopActive = json.optBoolean("loop_active", true),
            stagesTotal = json.optInt("stages_total", 10),
            activeLearningRules = json.optInt("active_learning_rules", 0),
            enabledSkills = json.optInt("enabled_skills", 0),
            activeMcps = json.optInt("active_mcps", 0),
            deliverables = delivs,
            stageBlueprint = stages,
        )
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

    // =========================================================================
    // Self-Evolution & Code Lab (`pezo-core` v0.7 `/self/*` endpoints)
    // =========================================================================

    suspend fun getSelfDevStatus(): SelfDevStatus = withContext(Dispatchers.IO) {
        val json = JSONObject(requestJson("GET", "/self/status", null))
        val modified = ArrayList<String>()
        json.optJSONArray("modified_files")?.let { a ->
            for (i in 0 until a.length()) modified.add(a.getString(i))
        }
        val cfgObj = json.optJSONObject("config") ?: JSONObject()
        val cfg = SelfDevConfigItem(
            autonomyEnabled = cfgObj.optBoolean("autonomy_enabled", true),
            allowShellDevCommands = cfgObj.optBoolean("allow_shell_dev_commands", true),
            githubRepo = cfgObj.optString("github_repo", "mngx808/pezo"),
            githubBranchPrefix = cfgObj.optString("github_branch_prefix", "pezo-self-evolve"),
            customInstructions = cfgObj.optString("custom_instructions", ""),
        )
        val edits = ArrayList<SelfEditRecordItem>()
        json.optJSONArray("recent_edits")?.let { a ->
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                edits.add(
                    SelfEditRecordItem(
                        id = o.optString("id", ""),
                        timestamp = o.optString("timestamp", ""),
                        path = o.optString("path", ""),
                        action = o.optString("action", ""),
                        summary = o.optString("summary", ""),
                    ),
                )
            }
        }
        SelfDevStatus(
            selfSourceDir = json.optString("self_source_dir", ""),
            sourceAvailable = json.optBoolean("source_available", false),
            indexedFiles = json.optInt("indexed_files", 0),
            modifiedFiles = modified,
            config = cfg,
            recentEdits = edits,
            githubTokenConfigured = json.optBoolean("github_token_configured", false),
        )
    }

    suspend fun getSelfDevDiff(): List<SelfFileDiffItem> = withContext(Dispatchers.IO) {
        val json = JSONObject(requestJson("GET", "/self/diff", null))
        val arr = json.optJSONArray("diffs") ?: return@withContext emptyList()
        val out = ArrayList<SelfFileDiffItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                SelfFileDiffItem(
                    path = o.optString("path", ""),
                    status = o.optString("status", "modified"),
                    addedLines = o.optInt("added_lines", 0),
                    removedLines = o.optInt("removed_lines", 0),
                    diff = o.optString("diff", ""),
                ),
            )
        }
        out
    }

    suspend fun rollbackSelfDev(path: String? = null): SelfRollbackResult = withContext(Dispatchers.IO) {
        val body = JSONObject()
        if (!path.isNullOrBlank()) body.put("path", path.trim())
        val json = JSONObject(requestJson("POST", "/self/rollback", body.toString()))
        val files = ArrayList<String>()
        json.optJSONArray("restored_files")?.let { a ->
            for (i in 0 until a.length()) files.add(a.getString(i))
        }
        SelfRollbackResult(
            restoredCount = json.optInt("restored_count", files.size),
            restoredFiles = files,
        )
    }

    suspend fun publishSelfDevToGithub(
        branchSlug: String,
        commitMessage: String,
        triggerApkBuild: Boolean,
    ): SelfPublishResult = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("branch_slug", branchSlug.trim().ifEmpty { "self-upgrade" })
            .put("commit_message", commitMessage.trim().ifEmpty { "feat(self): autonomous Pezo self-upgrade" })
            .put("trigger_apk_build", triggerApkBuild)
            .toString()
        val json = JSONObject(requestJson("POST", "/self/publish", body))
        val modified = ArrayList<String>()
        json.optJSONArray("modified_files")?.let { a ->
            for (i in 0 until a.length()) modified.add(a.getString(i))
        }
        SelfPublishResult(
            repo = json.optString("repo", ""),
            branch = json.optString("branch", ""),
            commitSha = json.optString("commit_sha", ""),
            prUrl = json.optString("pr_url", ""),
            modifiedFiles = modified,
            workflowTriggered = json.optBoolean("workflow_triggered", false),
            workflowNote = json.optString("workflow_note", ""),
        )
    }

    suspend fun updateSelfDevConfig(
        autonomyEnabled: Boolean? = null,
        customInstructions: String? = null,
    ): SelfDevConfigItem = withContext(Dispatchers.IO) {
        val body = JSONObject()
        if (autonomyEnabled != null) body.put("autonomy_enabled", autonomyEnabled)
        if (customInstructions != null) body.put("custom_instructions", customInstructions)
        val cfgObj = JSONObject(requestJson("POST", "/self/config", body.toString()))
        SelfDevConfigItem(
            autonomyEnabled = cfgObj.optBoolean("autonomy_enabled", true),
            allowShellDevCommands = cfgObj.optBoolean("allow_shell_dev_commands", true),
            githubRepo = cfgObj.optString("github_repo", "mngx808/pezo"),
            githubBranchPrefix = cfgObj.optString("github_branch_prefix", "pezo-self-evolve"),
            customInstructions = cfgObj.optString("custom_instructions", ""),
        )
    }

    // =========================================================================
    // Milestone A: Layer-1 Live UI Config & STM→LTM Dual Memory
    // =========================================================================

    suspend fun getUiConfig(): UiConfigItem = withContext(Dispatchers.IO) {
        parseUiConfig(JSONObject(requestJson("GET", "/app/ui-config", null)))
    }

    suspend fun updateUiConfig(
        themePreset: String? = null,
        accentColor: String? = null,
        primaryColor: String? = null,
        fontScale: Float? = null,
        density: String? = null,
        bubbleStyle: String? = null,
        showMascot: Boolean? = null,
        followSystemTheme: Boolean? = null,
        showModeBar: Boolean? = null,
        defaultVoice: String? = null,
        language: String? = null,
        reset: Boolean = false,
    ): UiConfigItem = withContext(Dispatchers.IO) {
        val body = JSONObject().put("reset", reset)
        if (themePreset != null) body.put("theme_preset", themePreset)
        if (!accentColor.isNullOrBlank()) body.put("accent_color", accentColor.trim())
        if (!primaryColor.isNullOrBlank()) body.put("primary_color", primaryColor.trim())
        if (fontScale != null) body.put("font_scale", fontScale.toDouble())
        if (density != null) body.put("density", density)
        if (!bubbleStyle.isNullOrBlank()) body.put("bubble_style", bubbleStyle.trim())
        if (showMascot != null) body.put("show_mascot", showMascot)
        if (followSystemTheme != null) body.put("follow_system_theme", followSystemTheme)
        if (showModeBar != null) body.put("show_mode_bar", showModeBar)
        if (!defaultVoice.isNullOrBlank()) body.put("default_voice", defaultVoice.trim())
        if (!language.isNullOrBlank()) body.put("language", language.trim())
        parseUiConfig(JSONObject(requestJson("POST", "/app/ui-config", body.toString())))
    }

    suspend fun verifyMcpToken(id: String, token: String, envKey: String? = null): McpVerifyTokenResult =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("token", token.trim())
            if (!envKey.isNullOrBlank()) body.put("env_key", envKey.trim())
            val raw = requestJson("POST", "/mcp/${enc(id)}/verify-token", body.toString())
            val o = JSONObject(raw)
            McpVerifyTokenResult(
                ok = o.optBoolean("ok", false),
                id = o.optString("id", id),
                account = o.optString("account").takeIf { it.isNotBlank() && it != "null" },
                enabled = o.optBoolean("enabled", false),
                activeToolCount = o.optInt("active_tool_count", 0),
            )
        }

    suspend fun listCustomProviders(): List<CustomProviderItem> = withContext(Dispatchers.IO) {
        val raw = requestJson("GET", "/config/custom-providers", null)
        val arr = JSONObject(raw).optJSONArray("providers") ?: return@withContext emptyList()
        val out = ArrayList<CustomProviderItem>(arr.length())
        for (i in 0 until arr.length()) {
            out.add(parseCustomProvider(arr.getJSONObject(i)))
        }
        out
    }

    suspend fun saveCustomProvider(item: CustomProviderItem): CustomProviderItem =
        withContext(Dispatchers.IO) {
            val modelsArr = JSONArray()
            item.modelIds.forEach { if (it.isNotBlank()) modelsArr.put(it.trim()) }
            val body = JSONObject()
                .put("id", item.id)
                .put("label", item.label)
                .put("base_url", item.baseUrl)
                .put("api_key", item.apiKey)
                .put("model_ids", modelsArr)
                .put("enabled", item.enabled)
            val o = JSONObject(requestJson("POST", "/config/custom-providers", body.toString()))
                .optJSONObject("provider") ?: body
            parseCustomProvider(o)
        }

    suspend fun deleteCustomProvider(id: String): Boolean = withContext(Dispatchers.IO) {
        JSONObject(requestJson("DELETE", "/config/custom-providers/${enc(id)}", null))
            .optBoolean("deleted", false)
    }

    suspend fun testCustomProvider(
        baseUrl: String,
        apiKey: String,
        modelId: String? = null,
    ): CustomProviderTestResult = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("base_url", baseUrl.trim())
            .put("api_key", apiKey.trim())
        if (!modelId.isNullOrBlank()) body.put("model_id", modelId.trim())
        val o = JSONObject(requestJson("POST", "/config/custom-providers/test", body.toString()))
        val disc = ArrayList<String>()
        o.optJSONArray("discovered_models")?.let { arr ->
            for (i in 0 until arr.length()) disc.add(arr.getString(i))
        }
        CustomProviderTestResult(
            ok = o.optBoolean("ok", false),
            latencyMs = o.optLong("latency_ms", 0L),
            message = o.optString("message", ""),
            discoveredModels = disc,
        )
    }

    suspend fun webSearch(query: String, maxResults: Int = 5): WebSearchResponse =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("query", query.trim())
                .put("max_results", maxResults)
                .toString()
            val o = JSONObject(requestJson("POST", "/web/search", body))
            val items = ArrayList<WebSearchItem>()
            o.optJSONArray("results")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val r = arr.getJSONObject(i)
                    items.add(
                        WebSearchItem(
                            title = r.optString("title", ""),
                            url = r.optString("url", ""),
                            snippet = r.optString("snippet", ""),
                            source = r.optString("source", ""),
                        ),
                    )
                }
            }
            WebSearchResponse(
                query = o.optString("query", query),
                tierUsed = o.optString("tier_used", ""),
                providerUsed = o.optString("provider_used", ""),
                results = items,
            )
        }

    private fun parseCustomProvider(o: JSONObject): CustomProviderItem {
        val models = ArrayList<String>()
        o.optJSONArray("model_ids")?.let { arr ->
            for (i in 0 until arr.length()) models.add(arr.getString(i))
        }
        return CustomProviderItem(
            id = o.optString("id", ""),
            label = o.optString("label", ""),
            baseUrl = o.optString("base_url", ""),
            apiKey = "",
            apiKeyPreview = o.optString("api_key_preview", ""),
            hasApiKey = o.optBoolean("has_api_key", false),
            modelIds = models,
            enabled = o.optBoolean("enabled", true),
        )
    }

    suspend fun listStm(status: String? = "pending"): StmSnapshot = withContext(Dispatchers.IO) {
        val qs = if (!status.isNullOrBlank()) "?status=${enc(status)}" else ""
        val json = JSONObject(requestJson("GET", "/memory/stm$qs", null))
        val items = ArrayList<StmItemModel>()
        json.optJSONArray("items")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items.add(
                    StmItemModel(
                        id = o.optString("id", ""),
                        sessionId = o.optString("session_id", ""),
                        mode = o.optString("mode", "chat"),
                        kind = o.optString("kind", "observation"),
                        content = o.optString("content", ""),
                        importance = o.optDouble("importance", 0.7),
                        status = o.optString("status", "pending"),
                        createdAt = o.optString("created_at", ""),
                    ),
                )
            }
        }
        val batches = ArrayList<ConsolidationReportItem>()
        json.optJSONArray("batches")?.let { arr ->
            for (i in 0 until arr.length()) {
                batches.add(parseConsolidationReport(arr.getJSONObject(i)))
            }
        }
        StmSnapshot(
            pendingCount = json.optInt("pending_count", items.size),
            capacityThreshold = json.optInt("capacity_threshold", 12),
            items = items,
            batches = batches,
        )
    }

    suspend fun consolidateStm(trigger: String = "manual"): ConsolidationReportItem =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("trigger", trigger).toString()
            parseConsolidationReport(JSONObject(requestJson("POST", "/memory/stm/consolidate", body)))
        }

    suspend fun undoConsolidation(batchId: String): Int = withContext(Dispatchers.IO) {
        val body = JSONObject().put("batch_id", batchId).toString()
        val json = JSONObject(requestJson("POST", "/memory/stm/undo", body))
        json.optInt("restored_stm", 0)
    }

    suspend fun addStmItem(content: String, mode: String = "learn", kind: String = "manual"): String =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("content", content)
                .put("mode", mode)
                .put("kind", kind)
                .put("importance", 0.8)
            requestJson("POST", "/memory/stm", body.toString())
        }

    suspend fun deleteStmItem(id: String): Boolean = withContext(Dispatchers.IO) {
        JSONObject(requestJson("DELETE", "/memory/stm/${enc(id)}", null)).optBoolean("deleted", false)
    }

    // =========================================================================
    // Milestone B: Pure-Rust SSH, Terminal Exec & CLI-to-API Bridge
    // =========================================================================

    suspend fun listSshServers(): List<SshServerSummaryItem> = withContext(Dispatchers.IO) {
        val json = JSONObject(requestJson("GET", "/ssh/servers", null))
        val arr = json.optJSONArray("servers") ?: return@withContext emptyList()
        val out = ArrayList<SshServerSummaryItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                SshServerSummaryItem(
                    id = o.optString("id", ""),
                    name = o.optString("name", ""),
                    host = o.optString("host", ""),
                    port = o.optInt("port", 22),
                    username = o.optString("username", ""),
                    authKind = o.optString("auth_kind", "password"),
                    hasPassword = o.optBoolean("has_password", false),
                    hasPrivateKey = o.optBoolean("has_private_key", false),
                ),
            )
        }
        out
    }

    suspend fun saveSshServer(
        name: String,
        host: String,
        port: Int,
        username: String,
        authKind: String,
        password: String?,
        privateKeyPem: String?,
    ): SshServerSummaryItem = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("id", "")
            .put("name", name)
            .put("host", host)
            .put("port", port)
            .put("username", username)
            .put("auth_kind", authKind)
        if (!password.isNullOrEmpty()) body.put("password", password)
        if (!privateKeyPem.isNullOrBlank()) body.put("private_key_pem", privateKeyPem)
        val o = JSONObject(requestJson("POST", "/ssh/servers", body.toString()))
        SshServerSummaryItem(
            id = o.optString("id", ""),
            name = o.optString("name", name),
            host = o.optString("host", host),
            port = o.optInt("port", port),
            username = o.optString("username", username),
            authKind = o.optString("auth_kind", authKind),
            hasPassword = o.optBoolean("has_password", false),
            hasPrivateKey = o.optBoolean("has_private_key", false),
        )
    }

    suspend fun deleteSshServer(id: String): Boolean = withContext(Dispatchers.IO) {
        JSONObject(requestJson("DELETE", "/ssh/servers/${enc(id)}", null)).optBoolean("deleted", false)
    }

    suspend fun execTerminal(
        target: String,
        command: String,
        serverId: String? = null,
        cliId: String? = null,
    ): TerminalExecResult = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("target", target)
            .put("command", command)
        if (!serverId.isNullOrBlank()) body.put("server_id", serverId)
        if (!cliId.isNullOrBlank()) body.put("cli_id", cliId)
        val json = JSONObject(requestJson("POST", "/terminal/exec", body.toString()))
        val data = json.optJSONObject("data")
        val stdout = json.optString("stdout").ifBlank { data?.optString("stdout").orEmpty() }
        val stderr = json.optString("stderr").ifBlank { data?.optString("stderr").orEmpty() }
        val exitCode = if (json.has("exit_code")) json.optInt("exit_code", 0) else data?.optInt("exit_code", 0) ?: 0
        TerminalExecResult(
            stdout = stdout,
            stderr = stderr,
            exitCode = exitCode,
            summary = json.optString("summary", ""),
        )
    }

    suspend fun listCliTools(): CliToolsSnapshot = withContext(Dispatchers.IO) {
        val json = JSONObject(requestJson("GET", "/cli/tools", null))
        val cfg = json.optJSONObject("config") ?: JSONObject()
        val arr = json.optJSONArray("tools")
        val out = ArrayList<CliToolItem>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    CliToolItem(
                        id = o.optString("id", ""),
                        displayName = o.optString("display_name", ""),
                        description = o.optString("description", ""),
                        binaryName = o.optString("binary_name", ""),
                        defaultPort = o.optInt("default_port", 4096),
                        apiBaseUrl = o.optString("api_base_url", ""),
                        defaultModel = o.optString("default_model", ""),
                        installed = o.optBoolean("installed", false),
                        running = o.optBoolean("running", false),
                        pid = if (o.has("pid") && !o.isNull("pid")) o.optInt("pid") else null,
                        remoteSshServerId = o.optString("remote_ssh_server_id").takeIf { it.isNotBlank() && it != "null" },
                        lastError = o.optString("last_error").takeIf { it.isNotBlank() && it != "null" },
                    ),
                )
            }
        }
        CliToolsSnapshot(
            tools = out,
            maxActiveCli = cfg.optInt("max_active_cli", 1),
            idleTimeoutSecs = cfg.optLong("idle_timeout_secs", 420L),
            activeCount = json.optInt("active_count", 0),
        )
    }

    suspend fun startCliTool(id: String, remoteSshServerId: String? = null): String =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
            if (!remoteSshServerId.isNullOrBlank()) body.put("remote_ssh_server_id", remoteSshServerId)
            requestJson("POST", "/cli/tools/${enc(id)}/start", body.toString())
        }

    suspend fun stopCliTool(id: String): Boolean = withContext(Dispatchers.IO) {
        JSONObject(requestJson("POST", "/cli/tools/${enc(id)}/stop", "{}")).optBoolean("stopped", false)
    }

    suspend fun installCliTool(id: String, url: String? = null, sha256: String? = null): String =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
            if (!url.isNullOrBlank()) body.put("download_url", url)
            if (!sha256.isNullOrBlank()) body.put("expected_sha256", sha256)
            requestJson("POST", "/cli/tools/${enc(id)}/install", body.toString())
        }

    suspend fun uninstallCliTool(id: String): Boolean = withContext(Dispatchers.IO) {
        JSONObject(requestJson("POST", "/cli/tools/${enc(id)}/uninstall", "{}")).optBoolean("uninstalled", false)
    }

    // =========================================================================
    // Milestone C: Shared Interactive Browser Bridge
    // =========================================================================

    suspend fun getBrowserState(): BrowserStateItem = withContext(Dispatchers.IO) {
        parseBrowserState(JSONObject(requestJson("GET", "/browser/state", null)))
    }

    suspend fun pollBrowserCommand(): BrowserCommandItem? = withContext(Dispatchers.IO) {
        val json = JSONObject(requestJson("GET", "/browser/poll", null))
        val o = json.optJSONObject("command") ?: return@withContext null
        BrowserCommandItem(
            id = o.optString("id", ""),
            action = o.optString("action", ""),
            url = o.optString("url").takeIf { it.isNotBlank() && it != "null" },
            selector = o.optString("selector").takeIf { it.isNotBlank() && it != "null" },
            text = o.optString("text").takeIf { it.isNotBlank() && it != "null" },
            script = o.optString("script").takeIf { it.isNotBlank() && it != "null" },
            html = o.optString("html").takeIf { it.isNotBlank() && it != "null" },
        )
    }

    suspend fun postBrowserResult(
        id: String,
        ok: Boolean,
        currentUrl: String?,
        title: String?,
        output: String,
        screenshotB64: String? = null,
    ) = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("id", id)
            .put("ok", ok)
            .put("output", output)
        if (!currentUrl.isNullOrBlank()) body.put("current_url", currentUrl)
        if (!title.isNullOrBlank()) body.put("title", title)
        if (!screenshotB64.isNullOrBlank()) body.put("screenshot_b64", screenshotB64)
        requestJson("POST", "/browser/result", body.toString())
    }

    suspend fun browserTakeControl(): BrowserStateItem = withContext(Dispatchers.IO) {
        parseBrowserState(JSONObject(requestJson("POST", "/browser/take-control", "{}")))
    }

    suspend fun browserReleaseControl(): BrowserStateItem = withContext(Dispatchers.IO) {
        parseBrowserState(JSONObject(requestJson("POST", "/browser/release-control", "{}")))
    }

    // =========================================================================
    // Phase 3: Live Execution Steps & Stop, Context Meter/Compress,
    // Slash Commands, Scheduled Tasks & Local Secret-Free Backup
    // =========================================================================

    suspend fun getChatProgress(turnId: String? = null, sessionId: String? = null): ChatProgressSnapshot =
        withContext(Dispatchers.IO) {
            val params = ArrayList<String>()
            if (!turnId.isNullOrBlank()) params.add("turn_id=${enc(turnId)}")
            if (!sessionId.isNullOrBlank()) params.add("session_id=${enc(sessionId)}")
            val qs = if (params.isEmpty()) "" else "?" + params.joinToString("&")
            val json = JSONObject(requestJson("GET", "/chat/progress$qs", null))
            ChatProgressSnapshot(
                turnId = json.optString("turn_id", turnId.orEmpty()),
                sessionId = json.optString("session_id", sessionId.orEmpty()),
                active = json.optBoolean("active", false),
                cancelled = json.optBoolean("cancelled", false),
                currentStepLabel = json.optString("current_step_label", ""),
                steps = parseExecutionSteps(json.optJSONArray("steps")),
            )
        }

    suspend fun cancelChatTurn(turnId: String? = null, sessionId: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
            if (!turnId.isNullOrBlank()) body.put("turn_id", turnId)
            if (!sessionId.isNullOrBlank()) body.put("session_id", sessionId)
            JSONObject(requestJson("POST", "/chat/cancel", body.toString()))
                .optBoolean("cancelled", false)
        }

    suspend fun getSessionContext(sessionId: String, maxTokens: Int = 16_000): SessionContextStatsItem =
        withContext(Dispatchers.IO) {
            val raw = requestJson("GET", "/sessions/${enc(sessionId)}/context?max_tokens=$maxTokens", null)
            val o = JSONObject(raw)
            SessionContextStatsItem(
                sessionId = o.optString("session_id", sessionId),
                messageCount = o.optInt("message_count", 0),
                estimatedTokens = o.optInt("estimated_tokens", 0),
                maxContextTokens = o.optInt("max_context_tokens", maxTokens),
                usagePercent = o.optInt("usage_percent", 0),
                hasSummary = o.optBoolean("has_summary", false),
            )
        }

    suspend fun compressSession(
        sessionId: String,
        keepRecent: Int = 4,
        provider: String? = null,
        model: String? = null,
    ): CompressContextResultItem = withContext(Dispatchers.IO) {
        val body = JSONObject().put("keep_recent", keepRecent)
        if (!provider.isNullOrBlank()) body.put("provider", provider)
        if (!model.isNullOrBlank()) body.put("model", model)
        val o = JSONObject(requestJson("POST", "/sessions/${enc(sessionId)}/compress", body.toString()))
        CompressContextResultItem(
            sessionId = o.optString("session_id", sessionId),
            compressedMessages = o.optInt("compressed_messages", 0),
            keptMessages = o.optInt("kept_messages", 0),
            tokensBefore = o.optInt("tokens_before", 0),
            tokensAfter = o.optInt("tokens_after", 0),
            summary = o.optString("summary", ""),
        )
    }

    suspend fun listSlashCommands(): List<SlashCommandItem> = withContext(Dispatchers.IO) {
        val arr = JSONObject(requestJson("GET", "/commands/slash", null))
            .optJSONArray("commands") ?: return@withContext emptyList()
        val out = ArrayList<SlashCommandItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                SlashCommandItem(
                    command = o.optString("command", ""),
                    label = o.optString("label", ""),
                    description = o.optString("description", ""),
                    kind = o.optString("kind", "builtin"),
                    instructions = o.optString("instructions", ""),
                ),
            )
        }
        out
    }

    suspend fun listScheduledTasks(): List<ScheduledTaskItem> = withContext(Dispatchers.IO) {
        val arr = JSONObject(requestJson("GET", "/scheduled-tasks", null))
            .optJSONArray("tasks") ?: return@withContext emptyList()
        val out = ArrayList<ScheduledTaskItem>(arr.length())
        for (i in 0 until arr.length()) {
            out.add(parseScheduledTask(arr.getJSONObject(i)))
        }
        out
    }

    suspend fun upsertScheduledTask(task: ScheduledTaskItem): ScheduledTaskItem =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("id", task.id)
                .put("title", task.title)
                .put("prompt", task.prompt)
                .put("schedule_kind", task.scheduleKind)
                .put("interval_minutes", task.intervalMinutes)
                .put("enabled", task.enabled)
            parseScheduledTask(JSONObject(requestJson("POST", "/scheduled-tasks", body.toString())))
        }

    suspend fun toggleScheduledTask(id: String, enabled: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("enabled", enabled).toString()
            JSONObject(requestJson("PATCH", "/scheduled-tasks/${enc(id)}", body))
                .optBoolean("updated", false)
        }

    suspend fun deleteScheduledTask(id: String): Boolean = withContext(Dispatchers.IO) {
        JSONObject(requestJson("DELETE", "/scheduled-tasks/${enc(id)}", null))
            .optBoolean("deleted", false)
    }

    suspend fun runScheduledTask(id: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val o = JSONObject(requestJson("POST", "/scheduled-tasks/${enc(id)}/run", "{}"))
        o.optBoolean("ok", false) to o.optString("result", "")
    }

    suspend fun exportBackupZip(): ByteArray = withContext(Dispatchers.IO) {
        val conn = openConnection("GET", "/backup/export")
        conn.setRequestProperty("Accept", "application/zip")
        val code = conn.responseCode
        if (code !in 200..299) {
            val errText = readResponseText(conn, code)
            throw IllegalStateException(extractErrorMessage(errText).ifBlank { "HTTP $code on /backup/export" })
        }
        conn.inputStream.use { it.readBytes() }
    }

    suspend fun importBackupZip(zipBytes: ByteArray): BackupRestoreReportItem =
        withContext(Dispatchers.IO) {
            val conn = openConnection("POST", "/backup/restore")
            conn.setRequestProperty("Content-Type", "application/zip")
            conn.doOutput = true
            conn.outputStream.use { it.write(zipBytes) }
            val code = conn.responseCode
            val text = readResponseText(conn, code)
            if (code !in 200..299) {
                throw IllegalStateException(extractErrorMessage(text).ifBlank { "HTTP $code on /backup/restore" })
            }
            val o = JSONObject(text)
            BackupRestoreReportItem(
                restoredBrain = o.optBoolean("restored_brain", false),
                restoredUiConfig = o.optBoolean("restored_ui_config", false),
                restoredState = o.optBoolean("restored_state", false),
                restoredSettings = o.optBoolean("restored_settings", false),
                nodesCount = o.optInt("nodes_count", 0),
                sessionsCount = o.optInt("sessions_count", 0),
                skillsCount = o.optInt("skills_count", 0),
            )
        }

    private fun parseExecutionSteps(arr: JSONArray?): List<ExecutionStepItem> {
        if (arr == null) return emptyList()
        val out = ArrayList<ExecutionStepItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                ExecutionStepItem(
                    index = o.optInt("index", i),
                    icon = o.optString("icon", "⚙️"),
                    tool = o.optString("tool", ""),
                    labelAr = o.optString("label_ar", ""),
                    detail = o.optString("detail", ""),
                    status = o.optString("status", "running"),
                ),
            )
        }
        return out
    }

    private fun parseScheduledTask(o: JSONObject): ScheduledTaskItem = ScheduledTaskItem(
        id = o.optString("id", ""),
        title = o.optString("title", ""),
        prompt = o.optString("prompt", ""),
        scheduleKind = o.optString("schedule_kind", "daily"),
        intervalMinutes = o.optLong("interval_minutes", 1440L),
        enabled = o.optBoolean("enabled", false),
        lastRunAt = o.optString("last_run_at").takeIf { it.isNotBlank() && it != "null" },
        lastResult = o.optString("last_result").takeIf { it.isNotBlank() && it != "null" },
        lastStatus = o.optString("last_status").takeIf { it.isNotBlank() && it != "null" },
    )

    private fun parseUiConfig(o: JSONObject): UiConfigItem = UiConfigItem(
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
        revision = o.optLong("revision", 1L),
        language = o.optString("language", "ar"),
    )

    private fun parseConsolidationReport(o: JSONObject): ConsolidationReportItem = ConsolidationReportItem(
        batchId = o.optString("batch_id", ""),
        triggerKind = o.optString("trigger_kind", "manual"),
        processedStm = o.optInt("processed_stm", 0),
        promotedLtm = o.optInt("promoted_ltm", 0),
        linkedSynapses = o.optInt("linked_synapses", 0),
        discardedNoise = o.optInt("discarded_noise", 0),
        summary = o.optString("summary", ""),
        undone = o.optBoolean("undone", false),
    )

    private fun parseBrowserState(o: JSONObject): BrowserStateItem = BrowserStateItem(
        agentControlling = o.optBoolean("agent_controlling", false),
        userTookControl = o.optBoolean("user_took_control", false),
        currentUrl = o.optString("current_url", "about:blank"),
        currentTitle = o.optString("current_title", "Pezo Shared Browser"),
        pendingCommands = o.optInt("pending_commands", 0),
        lastPreviewHtml = o.optString("last_preview_html").takeIf { it.isNotBlank() && it != "null" },
    )

    private fun parseSession(o: JSONObject): ChatSessionItem = ChatSessionItem(
        id = o.getString("id"),
        title = o.optString("title", "Conversation"),
        mode = o.optString("mode", "chat"),
        pinned = o.optBoolean("pinned", false),
        archived = o.optBoolean("archived", false),
        updatedAt = o.optString("updated_at", ""),
    )

    private fun parseTaskResult(json: JSONObject): TaskResult {
        val task = json.optJSONObject("task") ?: JSONObject()
        val summary = task.optString("result_summary").takeIf { it.isNotBlank() && it != "null" }
            ?: "Status: ${task.optString("status", "unknown")}"
        val nextProp =
            task.optString("next_task_proposal").takeIf { it.isNotBlank() && it != "null" }
        val pendingApp =
            json.optString("pending_approval_id").takeIf { it.isNotBlank() && it != "null" }
        val stagesCount = json.optJSONArray("stages")?.length() ?: 10
        val deliv = json.optString("deliverable_path").takeIf { it.isNotBlank() && it != "null" }
        val lesson = json.optString("learned_lesson").takeIf { it.isNotBlank() && it != "null" }
        return TaskResult(
            taskId = task.optString("id", ""),
            goal = task.optString("goal", ""),
            status = task.optString("status", "unknown"),
            summary = summary,
            nextTaskProposal = nextProp,
            pendingApprovalId = pendingApp,
            stepsExecuted = json.optInt("steps_executed", 0),
            stagesCount = stagesCount,
            deliverablePath = deliv,
            learnedLesson = lesson,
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
