package com.pezo.agent.api

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class PezoApiClientTest {

    private lateinit var server: ServerSocket
    private lateinit var client: PezoApiClient

    @Volatile
    private var running = true

    @Before
    fun setUp() {
        server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        client = PezoApiClient(
            baseUrlProvider = { "http://127.0.0.1:$port" },
            connectTimeoutMs = 5_000,
            readTimeoutMs = 5_000,
        )

        thread(isDaemon = true) {
            while (running) {
                val sock = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                sock.use { s ->
                    val input = s.getInputStream()
                    val headerText = readHeaders(input)
                    if (headerText.isEmpty()) return@use
                    val lines = headerText.split("\r\n")
                    val reqLine = lines.firstOrNull() ?: return@use
                    val contentLength = lines
                        .firstOrNull { it.lowercase().startsWith("content-length:") }
                        ?.substringAfter(":")
                        ?.trim()
                        ?.toIntOrNull()
                        ?: 0

                    if (contentLength > 0) {
                        var remaining = contentLength
                        val buf = ByteArray(1024)
                        while (remaining > 0) {
                            val n = input.read(buf, 0, minOf(buf.size, remaining))
                            if (n <= 0) break
                            remaining -= n
                        }
                    }

                    val path = reqLine.split(" ").getOrNull(1) ?: "/"
                    val out = s.getOutputStream()
                    when {
                        path.startsWith("/health") -> {
                            val body = """{"status":"ok","version":"0.5.0","brain":{"nodes":8,"synapses":6,"checkpoints":5,"pending_approvals":0},"mcp":{"total_catalog":1050,"active_sandboxes":1},"voice":{"default_tts_voice":"ar-EG-SalmaNeural"}}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/chat") -> {
                            val body = """{"session_id":"sess-1","reply":"أهلاً! تم تحليل ملف PDF بنجاح في Pezo v0.5.","thinking":"Inspecting attached PDF and self-learned rules.","provider":"openrouter","model":"anthropic/claude-sonnet-4","fallback_used":false,"recalled_memories":3,"active_mcp_tools":2,"tools_used":["Read PDF","Auto-Learned"],"learned_rule":"Reply concisely in Egyptian Arabic"}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/models/pulse") -> {
                            val body = """{"live_providers":2,"total_models":2,"scan_ms":145,"recommended_provider":"gemini","recommended_model":"gemini-2.5-flash","models":[{"id":"gemini-2.5-flash","label":"Gemini 2.5 Flash","provider":"gemini","provider_label":"Gemini","latency_ms":112,"live":true,"supports_vision":true,"supports_pdf":true,"thinking_levels":["off","low","medium","high"],"badge":"Fast + Vision"},{"id":"moonshotai/kimi-k2-thinking","label":"Kimi K2 Thinking","provider":"nvidia","provider_label":"NVIDIA NIM","latency_ms":188,"live":true,"supports_vision":false,"supports_pdf":false,"thinking_levels":["low","medium","high"],"badge":"Reasoning"}]}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/models") -> {
                            val body = """{"presets":[{"id":"gemini-2.5-flash","label":"Gemini 2.5 Flash","provider":"gemini","supports_thinking":true,"badge":"Fast"},{"id":"moonshotai/kimi-k2-thinking","label":"Kimi K2 Thinking","provider":"nvidia","supports_thinking":true,"badge":"Kimi"}]}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/sessions/sess-1/messages") -> {
                            val body = """{"messages":[{"id":"m1","session_id":"sess-1","role":"user","content":"مرحبا","thinking":null,"model_meta":null,"attachments":["report.pdf"],"tools_used":[],"created_at":"2026-12-30T20:00:00Z"}]}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/sessions") -> {
                            val body = """{"sessions":[{"id":"sess-1","title":"تحليل ملف PDF","mode":"study","pinned":true,"archived":false,"updated_at":"2026-12-30T20:00:00Z"}]}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/memory/graph") -> {
                            val body = """{"nodes":[{"id":"n1","kind":"preference","title":"Egyptian Arabic","content":"User prefers concise Egyptian Arabic replies.","tags":["lang"],"importance":2.0,"access_count":4,"updated_at":"2026-12-30T20:00:00Z"}],"synapses":[{"id":"s1","source_id":"n1","target_id":"n2","relation":"reinforces","weight":0.95}],"stats":{"nodes":8,"synapses":6}}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/learning/rules") -> {
                            val body = """{"rules":[{"id":"r1","title":"Egyptian Arabic","rule_text":"Always answer concisely in Egyptian Arabic","source":"auto","confidence":0.94,"enabled":true}]}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/skills") -> {
                            val body = """{"skills":[{"id":"sk1","name":"PDF & Document Analyst","description":"Extract structured insights from PDFs","instructions":"Summarize clearly","category":"documents","enabled":true,"builtin":true}]}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/config/keys/test") -> {
                            val body = """{"ok":true,"provider":"nvidia","latency_ms":118,"message":"NVIDIA NIM connection verified"}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/mcp/catalog") -> {
                            val body = """{"total_catalog":1050,"enabled_count":1,"matched":1,"categories":["design","developer"],"items":[{"id":"canva","title":"Canva","description":"Create designs via Canva MCP.","transport":"streamable_http","category":"design","icon":"design","accent_color":"#00C4CC","auth_badge":"OAuth","logo_url":"https://www.google.com/s2/favicons?domain=canva.com&sz=128","enabled":true,"pinned":true,"source":"curated"}]}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/mcp/canva/toggle") -> {
                            val body = """{"id":"canva","enabled":true,"active":{"pid":null},"active_tool_count":3}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/voice/tts") -> {
                            val audio = byteArrayOf(0x49, 0x44, 0x33, 0x03)
                            writeResp(
                                out,
                                "audio/mpeg",
                                mapOf(
                                    "X-Pezo-Voice-Provider" to "edge_neural",
                                    "X-Pezo-Voice-Name" to "ar-EG-SalmaNeural",
                                    "X-Pezo-Fallback-Used" to "false",
                                ),
                                audio,
                            )
                        }
                        path.startsWith("/voice/stt") -> {
                            val body = """{"text":"أهلاً يا Pezo","provider":"gemini_stt","model":"gemini-2.5-flash","fallback_used":false}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/config/keys") -> {
                            val body = """{"saved":true,"status":{"keys":[{"name":"GEMINI_API_KEY","configured":true}]}}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/self/status") -> {
                            val body = """{"self_source_dir":"/data/pezo_source","source_available":true,"indexed_files":84,"modified_files":["crates/pezo-core/src/voice.rs"],"config":{"autonomy_enabled":true,"allow_shell_dev_commands":true,"github_repo":"mngx808/pezo","github_branch_prefix":"pezo-self-evolve","custom_instructions":"Keep replies fast"},"recent_edits":[{"id":"e1","timestamp":"2027-01-01T00:00:00Z","path":"crates/pezo-core/src/voice.rs","action":"patch","summary":"Fix Edge TTS V2"}],"github_token_configured":true}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/self/diff") -> {
                            val body = """{"modified_count":1,"diffs":[{"path":"crates/pezo-core/src/voice.rs","status":"modified","added_lines":12,"removed_lines":3,"diff":"@@ -1 +1 @@\n+V2"}]}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/self/rollback") -> {
                            val body = """{"restored_count":1,"restored_files":["crates/pezo-core/src/voice.rs"]}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/self/publish") -> {
                            val body = """{"repo":"mngx808/pezo","branch":"pezo-self-evolve/20270101-fix","commit_sha":"abc123","pr_url":"https://github.com/mngx808/pezo/pull/42","modified_files":["crates/pezo-core/src/voice.rs"],"workflow_triggered":true,"workflow_note":"dispatched android-release.yml"}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/self/config") -> {
                            val body = """{"autonomy_enabled":false,"allow_shell_dev_commands":true,"github_repo":"mngx808/pezo","github_branch_prefix":"pezo-self-evolve","custom_instructions":"Manual review"}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        else -> writeResp(out, "text/plain", emptyMap(), "ok".toByteArray())
                    }
                }
            }
        }
    }

    private fun readHeaders(input: InputStream): String {
        val baos = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) break
            baos.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> break
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return baos.toString(Charsets.ISO_8859_1.name())
    }

    private fun writeResp(
        out: java.io.OutputStream,
        contentType: String,
        extraHeaders: Map<String, String>,
        body: ByteArray,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    @After
    fun tearDown() {
        running = false
        runCatching { server.close() }
    }

    @Test
    fun parsesV05ChatPulseSessionsBrainSkillsMcpVoiceAndKeysCleanly() = runBlocking {
        val h = client.getHealth()
        assertTrue(h.ok)
        assertEquals("0.5.0", h.version)
        assertEquals(1050, h.totalMcpCatalog)

        val pulse = client.pulseModels()
        assertEquals(2, pulse.liveProviders)
        assertEquals("gemini-2.5-flash", pulse.recommendedModel)
        assertEquals(4, pulse.models[0].thinkingLevels.size)
        assertEquals(3, pulse.models[1].thinkingLevels.size)

        val chat = client.chat(
            message = "اختبار",
            provider = "openrouter",
            model = "anthropic/claude-sonnet-4",
            thinking = "high",
            mode = "study",
            attachments = listOf(ChatAttachmentPayload("document", "report.pdf", "application/pdf", "Hello PDF")),
        )
        assertEquals("sess-1", chat.sessionId)
        assertTrue(chat.reply.contains("Pezo v0.5"))
        assertEquals(listOf("Read PDF", "Auto-Learned"), chat.toolsUsed)
        assertTrue(chat.learnedRule!!.contains("Arabic"))

        val sessions = client.listSessions()
        assertEquals(1, sessions.size)
        assertEquals("study", sessions[0].mode)
        val msgs = client.getSessionMessages("sess-1")
        assertEquals(1, msgs.size)
        assertEquals(listOf("report.pdf"), msgs[0].attachments)

        val graph = client.getMemoryGraph()
        assertEquals(8, graph.totalNodes)
        assertEquals(0.95, graph.synapses[0].weight, 0.001)

        val rules = client.listLearningRules()
        assertEquals(1, rules.size)
        assertTrue(rules[0].enabled)

        val skills = client.listSkills()
        assertEquals(1, skills.size)
        assertTrue(skills[0].builtin)

        val catalog = client.searchMcpCatalog(category = "design", pinnedOrEnabledOnly = true)
        assertEquals(1050, catalog.totalCatalog)
        assertTrue(catalog.items[0].logoUrl!!.contains("canva.com"))

        val toggled = client.toggleMcp("canva", true)
        assertTrue(toggled.enabled)
        assertEquals(3, toggled.activeToolCount)

        val tts = client.synthesizeSpeech("أهلاً يا Pezo")
        assertEquals("audio/mpeg", tts.contentType)
        assertEquals(4, tts.bytes.size)

        val stt = client.transcribeAudio(byteArrayOf(1, 2, 3), "audio/wav", "clip.wav")
        assertEquals("أهلاً يا Pezo", stt.text)

        val keyStatus = client.syncKeysToCore(mapOf("GEMINI_API_KEY" to "dummy-test-only"))
        assertEquals(true, keyStatus["GEMINI_API_KEY"])

        val selfStatus = client.getSelfDevStatus()
        assertTrue(selfStatus.sourceAvailable)
        assertEquals(84, selfStatus.indexedFiles)
        assertEquals(listOf("crates/pezo-core/src/voice.rs"), selfStatus.modifiedFiles)
        assertTrue(selfStatus.githubTokenConfigured)

        val diffs = client.getSelfDevDiff()
        assertEquals(1, diffs.size)
        assertEquals(12, diffs[0].addedLines)
        assertEquals("modified", diffs[0].status)

        val rollback = client.rollbackSelfDev("crates/pezo-core/src/voice.rs")
        assertEquals(1, rollback.restoredCount)

        val pub = client.publishSelfDevToGithub("fix", "feat(self): upgrade", true)
        assertTrue(pub.workflowTriggered)
        assertEquals("https://github.com/mngx808/pezo/pull/42", pub.prUrl)

        val updatedCfg = client.updateSelfDevConfig(autonomyEnabled = false, customInstructions = "Manual review")
        assertEquals(false, updatedCfg.autonomyEnabled)
        assertEquals("Manual review", updatedCfg.customInstructions)
    }
}
