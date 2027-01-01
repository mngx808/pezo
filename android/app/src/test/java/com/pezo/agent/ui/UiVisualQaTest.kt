package com.pezo.agent.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.pezo.agent.api.ChatSessionItem
import com.pezo.agent.api.McpServerItem
import com.pezo.agent.api.MemoryNodeItem
import com.pezo.agent.api.NeuralGraphSnapshot
import com.pezo.agent.api.PulseModelItem
import com.pezo.agent.api.PulseScanReport
import com.pezo.agent.api.SelfFileDiffItem
import com.pezo.agent.api.SelfLearningRuleItem
import com.pezo.agent.api.SkillItem
import com.pezo.agent.api.SynapseItem
import com.pezo.agent.api.UiConfigItem
import com.pezo.agent.api.WebSearchItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Mandatory v0.5 Visual QA Gate:
 * Renders ALL 6 redesigned Obsidian v0.5 screens:
 *   1) `01_chat.png` (Pezo mascot + multimodal attachments + tool badges + two-tier composer)
 *   2) `02_rising_model_pulse.png` (Rising Model Pulse & Dynamic Difficulty Popover above composer)
 *   3) `03_drawer_history.png` (Navigation Drawer with Pezo 5 Modes + Chat History + Archived Chats)
 *   4) `04_neural_brain_skills.png` (Interactive Neural Graph Canvas + Node Inspector + Hub tabs)
 *   5) `05_mcp_store.png` (Open-Source 1,050+ MCP Directory Banner + MCP cards)
 *   6) `06_keys.png` (Smart Encrypted AES-256 API Keys Vault in Obsidian palette)
 * Asserts zero status-bar or navigation-bar overlap geometrically and saves PNGs for visual review.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h780dp-xxhdpi")
class UiVisualQaTest {

    companion object {
        private const val SCREEN_W = 1080
        private const val SCREEN_H = 2340
        private const val STATUS_BAR_H = 96
        private const val NAV_BAR_H = 126
        private val OUT_DIR: String
            get() = System.getProperty("pezo.qa.outDir") ?: File("build/qa_screenshots").absolutePath
    }

    private fun simulateInsetsAndLayout(activity: Activity): View {
        val content = activity.window.decorView.findViewById<View>(android.R.id.content)
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, STATUS_BAR_H, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, NAV_BAR_H))
            .build()
        ViewCompat.dispatchApplyWindowInsets(content, insets)
        content.measure(
            View.MeasureSpec.makeMeasureSpec(SCREEN_W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(SCREEN_H, View.MeasureSpec.EXACTLY),
        )
        content.layout(0, 0, SCREEN_W, SCREEN_H)
        return content
    }

    private fun viewBoundsInRoot(view: View, root: View): IntArray {
        var x = 0
        var y = 0
        var cur: View? = view
        while (cur != null && cur !== root) {
            x += cur.left
            y += cur.top
            cur = cur.parent as? View
        }
        return intArrayOf(x, y, x + view.width, y + view.height)
    }

    private fun renderWithSystemBars(root: View, filename: String) {
        val bmp = Bitmap.createBitmap(SCREEN_W, SCREEN_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        root.draw(canvas)

        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(120, 0, 0, 0)
        }
        canvas.drawRect(0f, 0f, SCREEN_W.toFloat(), STATUS_BAR_H.toFloat(), barPaint)
        canvas.drawRect(0f, (SCREEN_H - NAV_BAR_H).toFloat(), SCREEN_W.toFloat(), SCREEN_H.toFloat(), barPaint)

        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(160, 45, 212, 191)
            strokeWidth = 2f
        }
        canvas.drawLine(0f, STATUS_BAR_H.toFloat(), SCREEN_W.toFloat(), STATUS_BAR_H.toFloat(), linePaint)
        canvas.drawLine(0f, (SCREEN_H - NAV_BAR_H).toFloat(), SCREEN_W.toFloat(), (SCREEN_H - NAV_BAR_H).toFloat(), linePaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 36f
            isFakeBoldText = true
        }
        canvas.drawText("9:41", 48f, 62f, textPaint)
        canvas.drawText("5G  100%", SCREEN_W - 220f, 62f, textPaint)

        val navPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 226, 232, 240)
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        val navY = SCREEN_H - NAV_BAR_H / 2f
        val cxBack = SCREEN_W * 0.25f
        canvas.drawLine(cxBack + 16f, navY - 18f, cxBack - 16f, navY, navPaint)
        canvas.drawLine(cxBack - 16f, navY, cxBack + 16f, navY + 18f, navPaint)
        canvas.drawLine(cxBack + 16f, navY - 18f, cxBack + 16f, navY + 18f, navPaint)
        canvas.drawCircle(SCREEN_W * 0.5f, navY, 20f, navPaint)
        val cxRec = SCREEN_W * 0.75f
        canvas.drawRoundRect(RectF(cxRec - 18f, navY - 18f, cxRec + 18f, navY + 18f), 4f, 4f, navPaint)

        val dir = File(OUT_DIR)
        dir.mkdirs()
        FileOutputStream(File(dir, filename)).use { fos ->
            bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
        }
    }

    @Test
    fun renderAndVerify01ChatScreen() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        val activity = controller.get()

        activity.binding.tvStatus.text = "● Live v0.5.0 • OPENROUTER • 14 nodes • 2 MCPs"
        activity.binding.btnBottomModelPill.text = "● Claude Sonnet 4 ▾"
        activity.binding.btnBottomDifficultyPill.text = "✦ High"
        activity.renderActiveMcpChips(
            listOf(
                McpServerItem("canva", "Canva", "Design", "streamable_http", "design", "design", "#00C4CC", "OAuth", null, true, true),
                McpServerItem("github", "GitHub", "Repos", "stdio", "developer", "code", "#7C6AFF", "Needs Token", null, true, true),
            ),
        )
        activity.adapter.replaceAll(
            listOf(
                ChatMessageItem(
                    id = "1",
                    sender = "You",
                    text = "يا بيزو حلل ملف التقرير ده وصور الشاشة ودايما رد عليا باختصار بالمصري",
                    isAgent = false,
                    attachments = listOf("Q4_Report.pdf", "ui_mockup.png"),
                ),
                ChatMessageItem(
                    id = "2",
                    sender = "Pezo",
                    text = "تم تحليل ملف التقرير والصورة بنجاح!\n• الإيرادات زادت 24% مع انخفاض زمن الاستجابة لـ 112ms.\n• تم حفظ تفضيلك للرد المختصر بالمصري في الذاكرة العصبية.",
                    isAgent = true,
                    thinking = "1) Read Q4_Report.pdf + Vision scan of ui_mockup.png.\n2) Auto-extracted self-learning rule: concise Egyptian Arabic.\n3) Synthesized concise summary.",
                    modelMeta = "OPENROUTER • Claude Sonnet 4 • 2 MCP tools",
                    toolsUsed = listOf("Read PDF", "Vision", "Auto-Learned"),
                    mode = PezoMode.TASKS,
                    thinkingExpanded = true,
                ),
            ),
        )

        val root = simulateInsetsAndLayout(activity)
        val drawerBtnBounds = viewBoundsInRoot(activity.binding.btnOpenDrawer, root)
        val composerPillBounds = viewBoundsInRoot(activity.binding.etPrompt, root)
        val sendBounds = viewBoundsInRoot(activity.binding.btnSend, root)

        assertTrue("Top bar overlaps status bar! top=${drawerBtnBounds[1]}", drawerBtnBounds[1] >= STATUS_BAR_H)
        assertTrue("Composer EditText trapped behind nav bar! bottom=${composerPillBounds[3]}", composerPillBounds[3] <= SCREEN_H - NAV_BAR_H)
        assertTrue("Send button trapped behind nav bar! bottom=${sendBounds[3]}", sendBounds[3] <= SCREEN_H - NAV_BAR_H)
        assertTrue("Prompt input too narrow! width=${activity.binding.etPrompt.width}", activity.binding.etPrompt.width >= 400)

        renderWithSystemBars(root, "01_chat.png")
    }

    @Test
    fun renderAndVerify02RisingModelPulsePopover() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        val activity = controller.get()

        activity.binding.tvStatus.text = "● v0.6.0 • NVIDIA • 14 nodes"
        activity.binding.risingModelPopover.visibility = View.VISIBLE
        val samplePulse = PulseScanReport(
            liveProviders = 2,
            totalModels = 4,
            scanMs = 420,
            recommendedProvider = "nvidia_nim",
            recommendedModel = "qwen/qwen4-35b-a3b",
            models = listOf(
                PulseModelItem(
                    id = "qwen/qwen4-35b-a3b",
                    label = "Qwen4 35B",
                    provider = "nvidia_nim",
                    providerLabel = "NVIDIA Key",
                    latencyMs = 487,
                    live = true,
                    supportsVision = false,
                    supportsPdf = false,
                    thinkingLevels = listOf("off", "low", "medium", "high"),
                    badge = "Arabic • Think",
                ),
                PulseModelItem(
                    id = "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning",
                    label = "Nemotron 3 Omni",
                    provider = "nvidia_nim",
                    providerLabel = "NVIDIA Key",
                    latencyMs = 725,
                    live = true,
                    supportsVision = true,
                    supportsPdf = true,
                    thinkingLevels = listOf("off", "low", "medium", "high"),
                    badge = "Vision • Think",
                ),
                PulseModelItem(
                    id = "nvidia/nemotron-3-ultra-550b-a55b",
                    label = "Nemotron 3 Ultra 550B",
                    provider = "nvidia_nim",
                    providerLabel = "NVIDIA Key",
                    latencyMs = 796,
                    live = true,
                    supportsVision = false,
                    supportsPdf = false,
                    thinkingLevels = listOf("off", "low", "medium", "high"),
                    badge = "Flagship",
                ),
                PulseModelItem(
                    id = "openai/gpt-oss-120b",
                    label = "GPT-OSS 120B",
                    provider = "groq",
                    providerLabel = "Groq Key",
                    latencyMs = 134,
                    live = true,
                    supportsVision = false,
                    supportsPdf = false,
                    thinkingLevels = listOf("off", "low", "medium", "high"),
                    badge = "Ultra Fast",
                ),
            ),
        )
        activity.renderRisingPopover(samplePulse)

        val root = simulateInsetsAndLayout(activity)
        val popoverBounds = viewBoundsInRoot(activity.binding.risingModelPopover, root)
        val composerBounds = viewBoundsInRoot(activity.binding.btnBottomModelPill, root)

        assertTrue("Rising popover overlaps status bar! top=${popoverBounds[1]}", popoverBounds[1] >= STATUS_BAR_H)
        assertTrue("Rising popover must sit above composer pills! popoverBottom=${popoverBounds[3]} pillTop=${composerBounds[1]}", popoverBounds[3] <= composerBounds[1] + 8)

        renderWithSystemBars(root, "02_rising_model_pulse.png")

        // Also render and verify the exact Arabic RTL layout direction!
        root.layoutDirection = View.LAYOUT_DIRECTION_RTL
        root.measure(
            View.MeasureSpec.makeMeasureSpec(SCREEN_W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(SCREEN_H, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, SCREEN_W, SCREEN_H)
        renderWithSystemBars(root, "07_rtl_arabic_pulse.png")
    }

    @Test
    fun renderAndVerify03NavigationDrawerHistoryModes() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        val activity = controller.get()

        activity.renderDrawerSessions(
            recent = listOf(
                ChatSessionItem("s1", "تحليل تقرير Q4 مع Vision", "work", true, false, "2026-12-30"),
                ChatSessionItem("s2", "مذاكرة خوارزميات الجراف", "study", false, false, "2026-12-30"),
                ChatSessionItem("s3", "تطوير تصميم Canva MCP", "creative", false, false, "2026-12-29"),
            ),
            archived = listOf(
                ChatSessionItem("a1", "أرشيف مشروع Pezo v0.5", "chat", false, true, "2026-12-20"),
                ChatSessionItem("a2", "ملخص محاضرات الذكاء الاصطناعي", "study", false, true, "2026-12-18"),
            ),
        )
        activity.binding.llArchivedSessions.visibility = View.VISIBLE
        activity.binding.drawerLayout.openDrawer(GravityCompat.START, false)

        val root = simulateInsetsAndLayout(activity)
        val avatarBounds = viewBoundsInRoot(activity.binding.ivDrawerPezoAvatar, root)
        val navKeysBounds = viewBoundsInRoot(activity.binding.navApiKeys, root)

        assertTrue("Drawer avatar overlaps status bar! top=${avatarBounds[1]}", avatarBounds[1] >= STATUS_BAR_H)
        assertTrue("Drawer bottom nav item trapped behind nav bar! bottom=${navKeysBounds[3]}", navKeysBounds[3] <= SCREEN_H - NAV_BAR_H)

        renderWithSystemBars(root, "03_drawer_history.png")
    }

    @Test
    fun renderAndVerify04NeuralBrainHub() {
        val controller = Robolectric.buildActivity(NeuralBrainActivity::class.java).create().start().visible()
        val activity = controller.get()

        val nodes = listOf(
            MemoryNodeItem("n1", "preference", "Egyptian Arabic", "User prefers concise Egyptian Arabic with bullet points.", listOf("lang"), 2.2, 9, "2026-12-30"),
            MemoryNodeItem("n2", "goal", "10-Step Loop", "Continuous autonomous loop with deliverables & self-learning.", listOf("loop"), 2.0, 6, "2026-12-30"),
            MemoryNodeItem("n3", "skill", "PDF & Vision", "Extract structured data from PDFs and screenshots.", listOf("tools"), 1.7, 4, "2026-12-30"),
            MemoryNodeItem("n4", "fact", "In-App MCPs", "Popular MCPs first + 1,050 searchable right inside Pezo.", listOf("mcp"), 1.6, 3, "2026-12-30"),
            MemoryNodeItem("n5", "learning", "Safety Gate", "Require approval before destructive actions.", listOf("safety"), 1.9, 5, "2026-12-30"),
            MemoryNodeItem("n6", "fact", "Live Pulse", "Verified working chat models & auto Vision/Image routing.", listOf("llm"), 1.8, 4, "2026-12-30"),
        )
        val synapses = listOf(
            SynapseItem("sy1", "n1", "n2", "shapes", 0.95),
            SynapseItem("sy2", "n2", "n3", "uses", 0.91),
            SynapseItem("sy3", "n2", "n4", "integrates", 0.88),
            SynapseItem("sy4", "n2", "n5", "guarded_by", 0.94),
            SynapseItem("sy5", "n2", "n6", "routes_via", 0.89),
            SynapseItem("sy6", "n3", "n6", "vision_link", 0.84),
        )
        activity.renderNeuralGraph(NeuralGraphSnapshot(nodes, synapses, nodes.size, synapses.size))
        activity.renderLearningRules(
            listOf(
                SelfLearningRuleItem("r1", "Egyptian Arabic", "Always reply concisely in Egyptian Arabic.", "auto", 0.95, true),
            ),
        )
        activity.renderSkills(
            listOf(
                SkillItem("sk1", "PDF & Document Analyst", "Extract key facts from PDFs & DOCX", "Summarize", "documents", true, true),
            ),
        )
        activity.binding.tvBrainStats.text = "6 nodes • 6 synapses • 1 learned rule • 6/6 skills"

        val root = simulateInsetsAndLayout(activity)
        val toolbarBounds = viewBoundsInRoot(activity.binding.toolbarBrain, root)
        val fabBounds = viewBoundsInRoot(activity.binding.fabBrainAdd, root)

        assertTrue("Brain toolbar overlaps status bar! top=${toolbarBounds[1]}", toolbarBounds[1] >= STATUS_BAR_H)
        assertTrue("Brain FAB trapped behind nav bar! bottom=${fabBounds[3]}", fabBounds[3] <= SCREEN_H - NAV_BAR_H)

        renderWithSystemBars(root, "04_neural_brain_skills.png")
    }

    @Test
    fun renderAndVerify05McpStoreScreen() {
        val controller = Robolectric.buildActivity(McpSettingsActivity::class.java).create().start().visible()
        val activity = controller.get()

        activity.binding.tvCatalogSummary.text = "Popular MCPs first • 1,050 in-app MCPs • 2 enabled"
        activity.adapter.submitList(
            listOf(
                McpServerItem("github", "GitHub", "Inspect repositories, issues, pull requests, diffs, and GitHub Actions workflows.", "stdio", "developer", "code", "#7C6AFF", "Needs Token", null, true, true),
                McpServerItem("canva", "Canva", "Create presentations, social posts, banners, and brand assets via Canva's official remote MCP.", "streamable_http", "design", "design", "#00C4CC", "OAuth", null, true, true),
                McpServerItem("google-drive", "Google Drive", "Search, read, organize, and export files across Google Drive, Docs, and Sheets.", "stdio", "storage", "storage", "#2DD4BF", "OAuth", null, false, false),
                McpServerItem("filesystem", "Filesystem (Sandboxed)", "Read, write, and search files safely inside Pezo's isolated workspace.", "stdio", "storage", "storage", "#F5B841", "No Auth", null, false, false),
                McpServerItem("telegram", "Telegram Bot", "Send task notifications, Safety Gate approval prompts, and chat digests.", "stdio", "communication", "chat", "#229ED9", "Needs Token", null, false, false),
                McpServerItem("youtube", "YouTube", "Extract transcripts, search videos, summarize channels, and inspect metadata.", "stdio", "media", "media", "#EF4444", "No Auth", null, false, false),
            ),
        )

        val root = simulateInsetsAndLayout(activity)
        val toolbarBounds = viewBoundsInRoot(activity.binding.toolbarMcp, root)
        assertTrue("MCP toolbar overlaps status bar! top=${toolbarBounds[1]}", toolbarBounds[1] >= STATUS_BAR_H)
        assertTrue("MCP RecyclerView bottom padding missing nav bar inset!", activity.binding.rvMcpCatalog.paddingBottom >= NAV_BAR_H)

        renderWithSystemBars(root, "05_mcp_store.png")

        // Also render and verify in Arabic RTL so toolbar title NEVER truncates to "MCP St..."!
        root.layoutDirection = View.LAYOUT_DIRECTION_RTL
        root.measure(
            View.MeasureSpec.makeMeasureSpec(SCREEN_W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(SCREEN_H, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, SCREEN_W, SCREEN_H)
        renderWithSystemBars(root, "08_rtl_arabic_mcp_store.png")
    }

    @Test
    fun renderAndVerify06ApiKeysScreen() {
        val controller = Robolectric.buildActivity(ApiKeysSettingsActivity::class.java).create().start().visible()
        val activity = controller.get()

        activity.handleSmartDetect("export OPENROUTER_API_KEY=\"sk-or-v1-demo12345678909k2Q\"")
        activity.handleSmartDetect("AIzaSyDemoKey12345678904f9A")
        activity.handleSmartDetect("sk-ant-api03-DemoAnthropic7xP2")

        activity.cardHolders["OPENROUTER_API_KEY"]?.let { h ->
            h.verifiedOk = true
            h.card.btnTestProvider.text = "✓ 112ms"
            h.card.tvTestResult.visibility = View.VISIBLE
            h.card.tvTestResult.setTextColor(0xFF2DD4BF.toInt())
            h.card.tvTestResult.text = "✓ Connected (112ms)"
            activity.applyCardVisualState(h)
        }
        activity.cardHolders["GEMINI_API_KEY"]?.let { h ->
            h.verifiedOk = true
            h.card.btnTestProvider.text = "✓ 134ms"
            h.card.tvTestResult.visibility = View.VISIBLE
            h.card.tvTestResult.setTextColor(0xFF2DD4BF.toInt())
            h.card.tvTestResult.text = "✓ Connected (134ms)"
            activity.applyCardVisualState(h)
        }

        val root = simulateInsetsAndLayout(activity)
        val toolbarBounds = viewBoundsInRoot(activity.binding.toolbarKeys, root)
        val saveBounds = viewBoundsInRoot(activity.binding.btnSaveKeys, root)

        assertTrue("Keys toolbar overlaps status bar! top=${toolbarBounds[1]}", toolbarBounds[1] >= STATUS_BAR_H)
        assertTrue("Save & Verify All trapped behind nav bar! bottom=${saveBounds[3]}", saveBounds[3] <= SCREEN_H - NAV_BAR_H)
        assertTrue("Save & Verify All must be visible and wide!", activity.binding.btnSaveKeys.width >= 450)
        assertTrue(
            "OpenRouter key must show masked preview!",
            activity.cardHolders["OPENROUTER_API_KEY"]!!.card.etKeyInput.text.toString().contains("••••"),
        )

        renderWithSystemBars(root, "06_keys.png")
    }

    @Test
    fun renderAndVerify09VoiceRecordingBarAndSelfDevTab() {
        val chatCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        val chat = chatCtrl.get()
        chat.binding.voiceRecordingBar.visibility = View.VISIBLE
        chat.binding.tvRecTimer.text = "00:14"
        chat.binding.tvRecStatus.text = "Listening…"
        chat.binding.btnVoiceModeChip.text = "Live • ar-EG"
        chat.binding.liveWaveformView.pushAmplitude(0.75f)
        chat.binding.liveWaveformView.pushAmplitude(0.45f)
        chat.binding.liveWaveformView.pushAmplitude(0.92f)

        val chatRoot = simulateInsetsAndLayout(chat)
        val recBarBounds = viewBoundsInRoot(chat.binding.voiceRecordingBar, chatRoot)
        val promptBounds = viewBoundsInRoot(chat.binding.etPrompt, chatRoot)
        val sendBounds = viewBoundsInRoot(chat.binding.btnSend, chatRoot)
        assertTrue("Recording bar overlaps status bar! top=${recBarBounds[1]}", recBarBounds[1] >= STATUS_BAR_H)
        assertTrue("Composer EditText trapped behind nav bar with rec bar visible! bottom=${promptBounds[3]}", promptBounds[3] <= SCREEN_H - NAV_BAR_H)
        assertTrue("Send button trapped behind nav bar with rec bar visible! bottom=${sendBounds[3]}", sendBounds[3] <= SCREEN_H - NAV_BAR_H)
        renderWithSystemBars(chatRoot, "09_voice_recording_bar.png")

        val brainCtrl = Robolectric.buildActivity(NeuralBrainActivity::class.java).create().start().visible()
        val brain = brainCtrl.get()
        brain.selectTab(NeuralBrainActivity.TAB_SELF_DEV)
        brain.binding.tvSelfDevSummary.text = "Source: pezo_source (84 indexed files)\nModified: 1 file • GitHub Token: Configured"
        val brainRoot = simulateInsetsAndLayout(brain)
        val toolbarBounds = viewBoundsInRoot(brain.binding.toolbarBrain, brainRoot)
        val selfDevTabBounds = viewBoundsInRoot(brain.binding.tabSelfDev, brainRoot)
        assertTrue("Brain toolbar overlaps status bar on Self-Dev tab! top=${toolbarBounds[1]}", toolbarBounds[1] >= STATUS_BAR_H)
        assertTrue("Self-Dev tab overlaps status bar! top=${selfDevTabBounds[1]}", selfDevTabBounds[1] >= STATUS_BAR_H)
        renderWithSystemBars(brainRoot, "10_self_dev_tab.png")
    }

    @Test
    fun renderAndVerify10MilestonesABCScreens() {
        // 1) MainActivity 4-Mode Bar RTL order & live UiConfig
        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        val main = mainCtrl.get()
        main.selectMode(PezoMode.PLAN)
        val mainRoot = simulateInsetsAndLayout(main)
        val chatB = viewBoundsInRoot(main.binding.btnModeChat, mainRoot)
        val learnB = viewBoundsInRoot(main.binding.btnModeLearn, mainRoot)
        val planB = viewBoundsInRoot(main.binding.btnModePlan, mainRoot)
        val tasksB = viewBoundsInRoot(main.binding.btnModeTasks, mainRoot)
        val composerB = viewBoundsInRoot(main.binding.composerCard, mainRoot)
        // RTL order: Tasks (leftmost) -> Plan -> Learn -> Chat (rightmost)
        assertTrue("RTL order failed: tasks.left=${tasksB[0]} plan.left=${planB[0]}", tasksB[0] < planB[0])
        assertTrue("RTL order failed: plan.left=${planB[0]} learn.left=${learnB[0]}", planB[0] < learnB[0])
        assertTrue("RTL order failed: learn.left=${learnB[0]} chat.left=${chatB[0]}", learnB[0] < chatB[0])
        assertTrue("4-Mode bar overlaps composer! modeBottom=${chatB[3]} composerTop=${composerB[1]}", chatB[3] <= composerB[1] + 4)

        // Live UI config updates font scale & mode bar visibility immediately without rebuild
        main.applyUiConfig(
            com.pezo.agent.api.UiConfigItem(
                themePreset = "emerald",
                accentColor = "#2DD4BF",
                bgColor = "#071312",
                surfaceColor = "#0E201E",
                fontScale = 1.15f,
                density = "compact",
                showMcpStrip = true,
                showModeBar = false,
                revision = 2L,
            ),
        )
        assertTrue("Mode bar should hide when showModeBar=false", main.binding.llModeSwitcherBar.visibility == View.GONE)

        // 2) NeuralBrainActivity STM Tab
        val brainCtrl = Robolectric.buildActivity(NeuralBrainActivity::class.java).create().start().visible()
        val brain = brainCtrl.get()
        brain.selectTab(NeuralBrainActivity.TAB_STM)
        val brainRoot = simulateInsetsAndLayout(brain)
        val stmBtnBounds = viewBoundsInRoot(brain.binding.btnConsolidateNow, brainRoot)
        assertTrue("STM Consolidate button overlaps status bar! top=${stmBtnBounds[1]}", stmBtnBounds[1] >= STATUS_BAR_H)
        assertTrue("STM panel must be visible", brain.binding.panelStm.visibility == View.VISIBLE)

        // 3) TerminalActivity (Local + SSH + CLI Manager)
        val termCtrl = Robolectric.buildActivity(TerminalActivity::class.java).create().start().visible()
        val term = termCtrl.get()
        val termRoot = simulateInsetsAndLayout(term)
        val termToolbarB = viewBoundsInRoot(term.binding.toolbarTerminal, termRoot)
        val termRunB = viewBoundsInRoot(term.binding.btnTermRun, termRoot)
        assertTrue("Terminal toolbar overlaps status bar! top=${termToolbarB[1]}", termToolbarB[1] >= STATUS_BAR_H)
        assertTrue("Terminal Run button trapped behind nav bar! bottom=${termRunB[3]}", termRunB[3] <= SCREEN_H - NAV_BAR_H)
        term.selectTab(TerminalActivity.TAB_CLI)
        assertTrue("CLI Manager panel must be visible", term.binding.panelTermCli.visibility == View.VISIBLE)

        // 4) BrowserActivity (Shared Browser + Take Control Banner + Localhost Guard)
        assertTrue("Browser must block 127.0.0.1:7420", BrowserActivity.isBlockedUrl("http://127.0.0.1:7420/health"))
        assertTrue("Browser must block localhost", BrowserActivity.isBlockedUrl("http://localhost:7420/keys"))
        assertTrue("Browser must block file://", BrowserActivity.isBlockedUrl("file:///etc/hosts"))
        assertTrue("Browser must allow public HTTPS", !BrowserActivity.isBlockedUrl("https://example.com"))

        val browserCtrl = Robolectric.buildActivity(BrowserActivity::class.java).create().start().visible()
        val browser = browserCtrl.get()
        browser.showAgentControlBanner(true, "read_dom")
        val browserRoot = simulateInsetsAndLayout(browser)
        val browserToolbarB = viewBoundsInRoot(browser.binding.toolbarBrowser, browserRoot)
        val takeCtrlB = viewBoundsInRoot(browser.binding.btnTakeControl, browserRoot)
        assertTrue("Browser toolbar overlaps status bar! top=${browserToolbarB[1]}", browserToolbarB[1] >= STATUS_BAR_H)
        assertTrue("Take Control banner overlaps status bar! top=${takeCtrlB[1]}", takeCtrlB[1] >= STATUS_BAR_H)
        assertTrue("Take Control banner must be visible when agent drives browser", browser.binding.bannerAgentControl.visibility == View.VISIBLE)
    }

    @Test
    @Config(sdk = [34], qualifiers = "ar-w360dp-h780dp-xxhdpi")
    fun renderAndVerify11Phase1Features() {
        // 1) Audio Player Bar + USAGE_MEDIA + Direct CLI Manager entry (Drawer + Quick bar)
        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        val main = mainCtrl.get()
        val app = main.application as com.pezo.agent.PezoApp
        assertTrue(
            "VoiceController must route audio via AudioAttributes.USAGE_MEDIA",
            app.voiceController.playbackAudioAttributes.usage == android.media.AudioAttributes.USAGE_MEDIA,
        )

        main.binding.audioPlayerBar.visibility = View.VISIBLE
        main.binding.pbAudioBarLoading.visibility = View.VISIBLE
        main.binding.tvAudioNowPlaying.text = "جارٍ تجهيز الصوت…"
        main.binding.seekAudioProgress.max = 1000
        main.binding.seekAudioProgress.progress = 350
        main.binding.btnQuickCliManager.performClick()
        val startedFromQuick = org.robolectric.Shadows.shadowOf(main).nextStartedActivity
        assertTrue(
            "Quick CLI button must open TerminalActivity on TAB_CLI",
            startedFromQuick?.component?.className == TerminalActivity::class.java.name &&
                startedFromQuick.getIntExtra(TerminalActivity.EXTRA_INITIAL_TAB, -1) == TerminalActivity.TAB_CLI,
        )
        assertTrue(
            "Drawer CLI entry must mention OpenCode / agy",
            main.binding.tvNavCliManager.text.toString().contains("OpenCode") &&
                main.binding.tvNavCliManager.text.toString().contains("agy"),
        )
        main.binding.navCliManager.performClick()
        val startedFromDrawer = org.robolectric.Shadows.shadowOf(main).nextStartedActivity
        assertTrue(
            "Drawer CLI button must open TerminalActivity on TAB_CLI",
            startedFromDrawer?.component?.className == TerminalActivity::class.java.name &&
                startedFromDrawer.getIntExtra(TerminalActivity.EXTRA_INITIAL_TAB, -1) == TerminalActivity.TAB_CLI,
        )

        val mainRoot = simulateInsetsAndLayout(main)
        val audioBarBounds = viewBoundsInRoot(main.binding.audioPlayerBar, mainRoot)
        val seekBounds = viewBoundsInRoot(main.binding.seekAudioProgress, mainRoot)
        assertTrue("Audio player bar overlaps status bar! top=${audioBarBounds[1]}", audioBarBounds[1] >= STATUS_BAR_H)
        assertTrue("SeekBar must be visible inside audioPlayerBar!", main.binding.seekAudioProgress.visibility == View.VISIBLE && seekBounds[2] > seekBounds[0])
        renderWithSystemBars(mainRoot, "11_phase1_audio_bar_cli_entry.png")

        // 2) BrowserActivity LTR URL bar, Arabic nav controls, progress bar
        val browserCtrl = Robolectric.buildActivity(BrowserActivity::class.java).create().start().visible()
        val browser = browserCtrl.get()
        browser.binding.pbBrowserLoading.visibility = View.VISIBLE
        browser.binding.pbBrowserLoading.progress = 45
        val browserRoot = simulateInsetsAndLayout(browser)
        assertTrue("Browser URL bar must force LTR text direction", browser.binding.etBrowserUrl.textDirection == View.TEXT_DIRECTION_LTR)
        assertTrue("Browser back button must be Arabic", browser.binding.btnBrowserBack.text.toString().contains("رجوع"))
        assertTrue("Browser forward button must be Arabic", browser.binding.btnBrowserForward.text.toString().contains("تقدم"))
        assertTrue("Browser reload button must be Arabic", browser.binding.btnBrowserReload.text.toString().contains("تحديث"))
        assertTrue("Browser home button must be Arabic", browser.binding.btnBrowserHome.text.toString().contains("الرئيسية"))
        assertTrue("Browser progress bar must be visible when loading", browser.binding.pbBrowserLoading.visibility == View.VISIBLE)
        renderWithSystemBars(browserRoot, "12_phase1_browser_ar.png")

        // 3) ApiKeysSettingsActivity: Custom Provider Studio + Voice Picker + Language Toggle + Arabic default
        val keysCtrl = Robolectric.buildActivity(ApiKeysSettingsActivity::class.java).create().start().visible()
        val keys = keysCtrl.get()
        val keysRoot = simulateInsetsAndLayout(keys)
        assertTrue("Custom provider card must be visible", keys.binding.cardCustomProviders.visibility == View.VISIBLE)
        assertTrue("OpenCode Zen preset chip must exist", keys.binding.chipPresetOpenCodeZen.text.toString().contains("OpenCode Zen"))
        assertTrue("Save custom provider button must be Arabic", keys.binding.btnSaveCustomProvider.text.toString().contains("حفظ"))
        assertTrue("Test custom provider button must be Arabic", keys.binding.btnTestCustomProvider.text.toString().contains("اختبار"))
        assertTrue("Voice selector button must exist", keys.binding.btnSelectVoice.visibility == View.VISIBLE)
        assertTrue("Arabic language toggle must exist", keys.binding.btnLangAr.text.toString().contains("العربية"))
        assertTrue("English language toggle must exist", keys.binding.btnLangEn.text.toString().contains("English"))
        val keysSaveB = viewBoundsInRoot(keys.binding.btnSaveKeys, keysRoot)
        assertTrue("Save button trapped behind nav bar! bottom=${keysSaveB[3]}", keysSaveB[3] <= SCREEN_H - NAV_BAR_H)
        renderWithSystemBars(keysRoot, "13_phase1_custom_providers_ar.png")

        // 4) McpSettingsActivity: Honest 3-state Arabic badges & disabled OAuth toggle for Canva
        val mcpCtrl = Robolectric.buildActivity(McpSettingsActivity::class.java).create().start().visible()
        val mcp = mcpCtrl.get()
        val canva = McpServerItem("canva", "Canva", "Design", "streamable_http", "design", "design", "#00C4CC", "OAuth", null, enabled = false, pinned = true, authKind = "oauth_unconfigured", authConfigured = false)
        val github = McpServerItem("github", "GitHub", "Repos", "stdio", "developer", "code", "#7C6AFF", "Needs Token", null, enabled = false, pinned = true, authKind = "needs_token", authConfigured = false)
        val fs = McpServerItem("filesystem", "Filesystem", "Local", "stdio", "storage", "storage", "#F5B841", "No Auth", null, enabled = false, pinned = true, authKind = "local_ready", authConfigured = true)
        mcp.adapter.submitList(listOf(canva, github, fs))
        val mcpRoot = simulateInsetsAndLayout(mcp)
        val canvaHolder = mcp.adapter.createViewHolder(mcp.binding.rvMcpCatalog, 0)
        mcp.adapter.onBindViewHolder(canvaHolder, 0)
        val ghHolder = mcp.adapter.createViewHolder(mcp.binding.rvMcpCatalog, 0)
        mcp.adapter.onBindViewHolder(ghHolder, 1)
        val fsHolder = mcp.adapter.createViewHolder(mcp.binding.rvMcpCatalog, 0)
        mcp.adapter.onBindViewHolder(fsHolder, 2)
        assertTrue("Canva OAuth switch must be disabled", !canvaHolder.binding.swMcpEnabled.isEnabled && !canvaHolder.binding.swMcpEnabled.isChecked)
        assertTrue("Canva badge must state OAuth unconfigured in Arabic", canvaHolder.binding.tvAuthBadge.text.toString().contains("يتطلب إعداد OAuth"))
        assertTrue("GitHub badge must state needs token in Arabic", ghHolder.binding.tvAuthBadge.text.toString().contains("يحتاج مفتاح/توكن"))
        assertTrue("Filesystem badge must state local ready in Arabic", fsHolder.binding.tvAuthBadge.text.toString().contains("جاهز محلياً"))
        renderWithSystemBars(mcpRoot, "14_phase1_honest_mcp_ar.png")

        // 5) Default Arabic locale & العربية / English toggle persistence
        assertTrue("Default app locale must be Arabic", LocaleHelper.isArabic(app))
        LocaleHelper.applyAndPersist(app, "en")
        assertTrue("Locale must switch to English", !LocaleHelper.isArabic(app))
        LocaleHelper.applyAndPersist(app, "ar")
        assertTrue("Locale must switch back to Arabic", LocaleHelper.isArabic(app))
    }

    @Test
    @Config(sdk = [34], qualifiers = "ar-w360dp-h780dp-xxhdpi")
    fun renderAndVerify12Phase2UiAndCards() {
        // 1) Verify WCAG AA contrast (>= 4.5) for all 5 Light & Dark presets
        val presets = listOf("paper", "ivory", "sky", "obsidian", "emerald")
        for (preset in presets) {
            val colors = PezoThemeEngine.resolve(UiConfigItem(themePreset = preset), isSystemNight = false)
            val bgContrast = PezoThemeEngine.contrastRatio(colors.textPrimary, colors.bg)
            val bubbleContrast = PezoThemeEngine.contrastRatio(colors.agentBubbleText, colors.agentBubbleBg)
            assertTrue("Preset $preset text/bg contrast too low: $bgContrast", bgContrast >= 4.5)
            assertTrue("Preset $preset agent bubble contrast too low: $bubbleContrast", bubbleContrast >= 4.5)
        }

        // 2) Launch MainActivity in Light Paper preset with interactive cards & cumulative Artifact Pill
        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        val main = mainCtrl.get()
        main.applyUiConfig(UiConfigItem(themePreset = "paper", bubbleStyle = "rounded", showMascot = true))

        assertTrue("Top artifact pill must exist", main.binding.btnArtifactsPill.visibility == View.VISIBLE)
        assertEquals("Scroll-to-bottom FAB starts hidden at bottom", View.GONE, main.binding.fabScrollBottom.visibility)
        assertEquals(View.VISIBLE, main.binding.pezoMascotView.visibility)

        // Toggle mascot states & verify hide/show
        main.binding.pezoMascotView.setState(PezoMascotView.MascotState.THINKING)
        main.binding.pezoMascotView.setState(PezoMascotView.MascotState.SPEAKING)
        main.binding.pezoMascotView.setState(PezoMascotView.MascotState.ERROR)
        main.binding.pezoMascotView.setState(PezoMascotView.MascotState.IDLE)
        main.applyUiConfig(UiConfigItem(themePreset = "paper", showMascot = false))
        assertEquals(View.GONE, main.binding.pezoMascotView.visibility)
        main.applyUiConfig(UiConfigItem(themePreset = "paper", showMascot = true))
        assertEquals(View.VISIBLE, main.binding.pezoMascotView.visibility)

        val longReport = buildString {
            append("## ملخص الترقية المعمارية\n")
            append("تم التحقق من تكامل المكونات الأساسية في الواجهة الفاتحة مع دعم العربية RTL وتقنيات عزل BiDi. ".repeat(10))
            append("\n\n## تفاصيل الأداء والتوافق\n")
            append("حافظت جميع القوالب الخمسة على تباين ألوان مرتفع مع ظهور البطاقات التفاعلية وشريط المخرجات التراكمي. ".repeat(9))
            append("\n\n## الخطوات القادمة\n")
            append("الاستعداد للمرحلة الثالثة وإصدار النسخة النهائية v0.8.0.")
        }
        assertTrue("Report fixture must be >= 900 chars", longReport.length >= 900)

        val userMsg = ChatMessageItem(
            id = "p2-u1",
            sender = "You",
            text = "راجع التغييرات واعرض تقريراً مع تعديل الكود",
            isAgent = false,
        )
        val docMsg = ChatMessageItem(
            id = "p2-a1",
            sender = "بيزو",
            text = longReport,
            isAgent = true,
            modelMeta = "Paper • Markwon BiDi",
            docArtifact = SessionArtifactStore.detectDocArtifact(longReport),
            webSources = listOf(
                WebSearchItem("Pezo Repo", "https://github.com/mngx808/pezo", "Official repository", "web"),
            ),
        )
        val diffMsg = ChatMessageItem(
            id = "p2-a2",
            sender = "بيزو",
            text = "تم تحديث منطق المحرك في `agent.rs` بنجاح.",
            isAgent = true,
            modelMeta = "Self-Dev Diff",
            codeDiffs = listOf(
                SelfFileDiffItem("crates/pezo-core/src/agent.rs", "modified", 12, 3, "+fn ok()\n-fn old()"),
            ),
        )

        main.artifactStore.clear()
        main.artifactStore.collectFromMessage(docMsg)
        main.artifactStore.collectFromMessage(diffMsg)
        main.updateArtifactsPill()

        assertTrue("Cumulative Artifact Pill must hold >= 3 items", main.artifactStore.totalCount >= 3)
        assertTrue("Artifact Pill text must contain 📚", main.binding.btnArtifactsPill.text.toString().contains("📚"))

        main.adapter.replaceAll(listOf(userMsg, docMsg, diffMsg))

        // Verify ViewHolder interactivity & cards directly
        val userHolder = main.adapter.createViewHolder(main.binding.rvChat, 0)
        main.adapter.onBindViewHolder(userHolder, 0)
        assertTrue("User bubble text must be selectable", userHolder.binding.tvUserMessage.isTextSelectable)
        assertEquals(View.VISIBLE, userHolder.binding.btnUserCopy.visibility)
        assertEquals(View.VISIBLE, userHolder.binding.btnUserEditResend.visibility)

        val docHolder = main.adapter.createViewHolder(main.binding.rvChat, 0)
        main.adapter.onBindViewHolder(docHolder, 1)
        assertEquals(View.VISIBLE, docHolder.binding.cardDocArtifact.visibility)
        assertEquals(View.VISIBLE, docHolder.binding.btnCopyLabel.visibility)
        assertEquals(View.VISIBLE, docHolder.binding.btnRegenerate.visibility)
        assertEquals(View.VISIBLE, docHolder.binding.tvReadAloudLabel.visibility)

        val diffHolder = main.adapter.createViewHolder(main.binding.rvChat, 0)
        main.adapter.onBindViewHolder(diffHolder, 2)
        assertEquals(View.VISIBLE, diffHolder.binding.cardCodeDiff.visibility)
        assertEquals("+12", diffHolder.binding.tvDiffAdded.text.toString())
        assertEquals("-3", diffHolder.binding.tvDiffRemoved.text.toString())

        main.binding.tvStatus.text = "● v0.8.0 • Paper Light • ${main.artifactStore.totalCount} مخرجات"
        val lightRoot = simulateInsetsAndLayout(main)
        val topBounds = viewBoundsInRoot(main.binding.btnOpenDrawer, lightRoot)
        val sendBounds = viewBoundsInRoot(main.binding.btnSend, lightRoot)
        assertTrue("Light top bar overlaps status bar! top=${topBounds[1]}", topBounds[1] >= STATUS_BAR_H)
        assertTrue("Light composer overlaps nav bar! bottom=${sendBounds[3]}", sendBounds[3] <= SCREEN_H - NAV_BAR_H)
        renderWithSystemBars(lightRoot, "15_phase2_light_paper_cards.png")

        // 3) Render Dark Obsidian with bordered bubbles
        main.applyUiConfig(UiConfigItem(themePreset = "obsidian", bubbleStyle = "bordered", showMascot = true))
        main.binding.tvStatus.text = "● v0.8.0 • Obsidian Dark • Bordered"
        val darkRoot = simulateInsetsAndLayout(main)
        renderWithSystemBars(darkRoot, "16_phase2_dark_obsidian.png")

        // 4) Launch Appearance Studio and verify live interactive state updates
        val studioCtrl = Robolectric.buildActivity(AppearanceStudioActivity::class.java).create().start().visible()
        val studio = studioCtrl.get()
        studio.binding.btnThemeIvory.performClick()
        studio.binding.btnBubbleBordered.performClick()
        studio.binding.btnDensityCompact.performClick()
        val initialMascot = studio.draftConfig.showMascot
        studio.binding.switchShowMascot.performClick()
        assertEquals(!initialMascot, studio.draftConfig.showMascot)
        studio.binding.switchShowMascot.performClick()
        assertEquals(initialMascot, studio.draftConfig.showMascot)

        assertEquals("ivory", studio.draftConfig.themePreset)
        assertEquals("bordered", studio.draftConfig.bubbleStyle)
        assertEquals("compact", studio.draftConfig.density)

        val studioRoot = simulateInsetsAndLayout(studio)
        val studioToolbarBounds = viewBoundsInRoot(studio.binding.toolbarStudio, studioRoot)
        val studioSaveBounds = viewBoundsInRoot(studio.binding.btnStudioSave, studioRoot)
        assertTrue("Studio toolbar overlaps status bar! top=${studioToolbarBounds[1]}", studioToolbarBounds[1] >= STATUS_BAR_H)
        assertTrue("Studio save button overlaps nav bar! bottom=${studioSaveBounds[3]}", studioSaveBounds[3] <= SCREEN_H - NAV_BAR_H)
        renderWithSystemBars(studioRoot, "17_phase2_appearance_studio.png")
    }

    @Test
    @Config(sdk = [34], qualifiers = "ar-w360dp-h780dp-xxhdpi")
    fun renderAndVerify13Phase3Features() {
        // 1) MainActivity: Context Meter, thumbnail chip, Live Step Bar + Stop, /slash popover & Arabic drawer
        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        val main = mainCtrl.get()
        main.applyUiConfig(UiConfigItem(themePreset = "paper", bubbleStyle = "rounded", showMascot = true))
        main.updateContextMeter(42, 6720)

        val thumbBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(13, 148, 136))
        }
        val thumbPng = java.io.ByteArrayOutputStream().use {
            thumbBmp.compress(Bitmap.CompressFormat.PNG, 90, it)
            it.toByteArray()
        }
        main.stageAttachmentPayload(
            com.pezo.agent.api.ChatAttachmentPayload(
                kind = "image",
                name = "diagram.jpg",
                mimeType = "image/jpeg",
                base64Data = AttachmentHelper.compressImageBytesToBase64(thumbPng),
            ),
        )

        main.setTurnActiveState(true)
        main.renderLiveSteps(
            com.pezo.agent.api.ChatProgressSnapshot(
                turnId = "qa-p3",
                active = true,
                currentStepLabel = "📄 قراءة المصدر...",
                steps = listOf(
                    com.pezo.agent.api.ExecutionStepItem(0, "🔍", "web_search", "جاري البحث...", "Pezo v0.8.0", "done"),
                    com.pezo.agent.api.ExecutionStepItem(1, "📄", "web_fetch", "قراءة المصدر...", "github.com", "running"),
                ),
            ),
        )
        main.updateSlashSuggestions("/")

        val mainRoot = simulateInsetsAndLayout(main)
        val meterB = viewBoundsInRoot(main.binding.llContextMeterBar, mainRoot)
        val stopB = viewBoundsInRoot(main.binding.btnSend, mainRoot)
        val stepB = viewBoundsInRoot(main.binding.liveStepBar, mainRoot)
        assertTrue("Context meter overlaps status bar! top=${meterB[1]}", meterB[1] >= STATUS_BAR_H)
        assertTrue("Stop button trapped behind nav bar! bottom=${stopB[3]}", stopB[3] <= SCREEN_H - NAV_BAR_H)
        assertTrue("Live step bar must be visible", main.binding.liveStepBar.visibility == View.VISIBLE && stepB[3] <= SCREEN_H - NAV_BAR_H)
        assertEquals(View.VISIBLE, main.binding.slashCommandPopover.visibility)
        assertTrue(main.isTurnActive && main.binding.btnSend.isEnabled)
        renderWithSystemBars(mainRoot, "18_phase3_chat_steps_slash.png")

        // Drawer check: navScheduledTasks visible and navApiKeys still above nav bar
        main.binding.drawerLayout.openDrawer(GravityCompat.START, false)
        val drawerRoot = simulateInsetsAndLayout(main)
        val navKeysB = viewBoundsInRoot(main.binding.navApiKeys, drawerRoot)
        assertEquals(View.VISIBLE, main.binding.navScheduledTasks.visibility)
        assertTrue("Drawer navApiKeys trapped behind nav bar! bottom=${navKeysB[3]}", navKeysB[3] <= SCREEN_H - NAV_BAR_H)

        // 2) ScheduledTasksActivity
        val appCtx = main.applicationContext
        com.pezo.agent.worker.ScheduledTasksStore.saveAll(
            appCtx,
            listOf(
                com.pezo.agent.api.ScheduledTaskItem(
                    id = "sched_qa_1",
                    title = "ملخص يومي",
                    prompt = "/تلخيص آخر التحديثات",
                    scheduleKind = "interval",
                    intervalMinutes = 1440L,
                    enabled = false,
                ),
            ),
        )
        val schedCtrl = Robolectric.buildActivity(ScheduledTasksActivity::class.java).create().start().visible()
        val sched = schedCtrl.get()
        val schedRoot = simulateInsetsAndLayout(sched)
        val schedToolbarB = viewBoundsInRoot(sched.binding.toolbarScheduled, schedRoot)
        val schedAddB = viewBoundsInRoot(sched.binding.btnAddScheduledTask, schedRoot)
        assertTrue("Scheduled toolbar overlaps status bar! top=${schedToolbarB[1]}", schedToolbarB[1] >= STATUS_BAR_H)
        assertTrue("Scheduled Add button overlaps nav bar! bottom=${schedAddB[3]}", schedAddB[3] <= SCREEN_H - NAV_BAR_H)
        assertEquals(View.VISIBLE, sched.binding.tvScheduledSafetyBanner.visibility)
        renderWithSystemBars(schedRoot, "19_phase3_scheduled_tasks.png")

        // 3) ApiKeysSettingsActivity: Backup/Restore & Update Checker cards
        val keysCtrl = Robolectric.buildActivity(ApiKeysSettingsActivity::class.java).create().start().visible()
        val keys = keysCtrl.get()
        val keysRoot = simulateInsetsAndLayout(keys)
        assertEquals(View.VISIBLE, keys.binding.cardBackupRestore.visibility)
        assertEquals(View.VISIBLE, keys.binding.cardUpdates.visibility)
        assertTrue(keys.binding.tvCurrentVersion.text.toString().contains("0.8.0"))
        val saveB = viewBoundsInRoot(keys.binding.btnSaveKeys, keysRoot)
        assertTrue("Save button overlaps nav bar! bottom=${saveB[3]}", saveB[3] <= SCREEN_H - NAV_BAR_H)
        renderWithSystemBars(keysRoot, "20_phase3_backup_updates.png")
    }
}
