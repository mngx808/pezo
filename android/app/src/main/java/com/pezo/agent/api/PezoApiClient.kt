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
            version = json.optString("version", "0.5.0"),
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
    ): ChatResponse = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("message", message)
            .put("thinking", thinking)
            .put("mode", mode)
        if (!provider.isNullOrBlank()) payload.put("provider", provider)
        if (!model.isNullOrBlank()) payload.put("model", model)
        if (!sessionId.isNullOrBlank()) payload.put("session_id", sessionId)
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

        val raw = requestJson("POST", "/chat", payload.toString())
        val json = JSONObject(raw)
        val toolsArr = json.optJSONArray("tools_used")
        val tools = ArrayList<String>()
        if (toolsArr != null) {
            for (i in 0 until toolsArr.length()) tools.add(toolsArr.getString(i))
        }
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
