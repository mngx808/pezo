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
                            val body = """{"status":"ok","version":"0.4.0","brain":{"nodes":4,"synapses":2,"checkpoints":5,"pending_approvals":0},"mcp":{"total_catalog":100,"active_sandboxes":1},"voice":{"default_tts_voice":"ar-EG-SalmaNeural"}}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/chat") -> {
                            val body = """{"reply":"أهلاً! تم تشغيل Pezo v0.4 بنجاح.","thinking":"Checking memory nodes and active Canva MCP tools.","provider":"nvidia","model":"moonshotai/kimi-k2-thinking","fallback_used":false,"recalled_memories":2,"active_mcp_tools":1}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/models") -> {
                            val body = """{"presets":[{"id":"gemini-2.5-flash","label":"Gemini 2.5 Flash","provider":"gemini","supports_thinking":true,"badge":"Fast"},{"id":"moonshotai/kimi-k2-thinking","label":"Kimi K2 Thinking","provider":"nvidia","supports_thinking":true,"badge":"Kimi"}]}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/config/keys/test") -> {
                            val body = """{"ok":true,"provider":"nvidia","latency_ms":118,"message":"NVIDIA NIM connection verified"}""".toByteArray()
                            writeResp(out, "application/json", emptyMap(), body)
                        }
                        path.startsWith("/mcp/catalog") -> {
                            val body = """{"total_catalog":100,"enabled_count":1,"matched":1,"categories":["design","developer"],"items":[{"id":"canva","title":"Canva","description":"Create designs via Canva MCP.","transport":"streamable_http","category":"design","icon":"design","accent_color":"#00C4CC","auth_badge":"OAuth","enabled":true,"pinned":true,"source":"curated"}]}""".toByteArray()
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
    fun parsesV04ChatModelsKeyTestCuratedMcpVoiceAndSyncCleanly() = runBlocking {
        val h = client.getHealth()
        assertTrue(h.ok)
        assertEquals("0.4.0", h.version)
        assertEquals(100, h.totalMcpCatalog)

        val models = client.listModels()
        assertEquals(2, models.size)
        assertEquals("moonshotai/kimi-k2-thinking", models[1].id)

        val chat = client.chat("اختبار", "nvidia", "moonshotai/kimi-k2-thinking", "high")
        assertTrue(chat.reply.contains("Pezo v0.4"))
        assertTrue(chat.thinking!!.contains("Canva"))
        assertEquals("nvidia", chat.provider)

        val testRes = client.testKeyConnection("nvidia", "nvapi-dummy-test")
        assertTrue(testRes.ok)
        assertEquals(118L, testRes.latencyMs)

        val catalog = client.searchMcpCatalog(category = "design", pinnedOrEnabledOnly = true)
        assertEquals(100, catalog.totalCatalog)
        assertEquals("#00C4CC", catalog.items[0].accentColor)
        assertEquals("OAuth", catalog.items[0].authBadge)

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
    }
}
