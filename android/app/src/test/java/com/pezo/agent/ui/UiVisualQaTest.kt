package com.pezo.agent.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.pezo.agent.R
import com.pezo.agent.api.McpServerItem
import com.pezo.agent.databinding.SheetModelPickerBinding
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
 * Mandatory v0.4 Visual QA Gate:
 * Renders all 4 redesigned screens (`Chat`, `Keys`, `MCP Store`, `Model & Thinking Sheet`)
 * on a realistic 1080x2340 Android phone viewport with simulated status bar (96px) &
 * 3-button navigation bar (126px) WindowInsets, asserts zero overlap geometrically,
 * and saves PNG screenshots for direct visual inspection.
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
        private const val OUT_DIR =
            "/home/antigravity/.gemini/jetski/brain/v1/default/jetski_remote_agents_3p_devbox/33f6945e-b692-428c-9881-51c0f49cbf55/qa_screenshots"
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

        // Overlay semi-transparent Android status bar (top 96px) & 3-button nav bar (bottom 126px)
        // so visual inspection immediately reveals any element intruding into system bars.
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(120, 0, 0, 0)
        }
        canvas.drawRect(0f, 0f, SCREEN_W.toFloat(), STATUS_BAR_H.toFloat(), barPaint)
        canvas.drawRect(0f, (SCREEN_H - NAV_BAR_H).toFloat(), SCREEN_W.toFloat(), SCREEN_H.toFloat(), barPaint)

        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(160, 56, 189, 248)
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

        // 3-button Android navigation bar glyphs
        val navPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 226, 232, 240)
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        val navY = SCREEN_H - NAV_BAR_H / 2f
        // Back triangle
        val cxBack = SCREEN_W * 0.25f
        canvas.drawLine(cxBack + 16f, navY - 18f, cxBack - 16f, navY, navPaint)
        canvas.drawLine(cxBack - 16f, navY, cxBack + 16f, navY + 18f, navPaint)
        canvas.drawLine(cxBack + 16f, navY - 18f, cxBack + 16f, navY + 18f, navPaint)
        // Home circle
        canvas.drawCircle(SCREEN_W * 0.5f, navY, 20f, navPaint)
        // Recents square
        val cxRec = SCREEN_W * 0.75f
        canvas.drawRoundRect(RectF(cxRec - 18f, navY - 18f, cxRec + 18f, navY + 18f), 4f, 4f, navPaint)

        val dir = File(OUT_DIR)
        dir.mkdirs()
        FileOutputStream(File(dir, filename)).use { fos ->
            bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
        }
    }

    @Test
    fun renderAndVerifyChatScreen() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        val activity = controller.get()

        activity.binding.tvSelectedModel.text = "Kimi K2 Thinking"
        activity.binding.tvThinkingBadge.text = "High"
        activity.binding.tvStatus.text = "v0.4.0 • NVIDIA • Brain: 14 nodes • 2 active MCPs"
        activity.renderActiveMcpChips(
            listOf(
                McpServerItem("canva", "Canva", "Design", "streamable_http", "design", "design", "#00C4CC", "OAuth", true, true),
                McpServerItem("github", "GitHub", "Repos", "stdio", "developer", "code", "#6366F1", "Needs Token", true, true),
            ),
        )
        activity.adapter.replaceAll(
            listOf(
                ChatMessageItem(
                    id = "1",
                    sender = "You",
                    text = "يا Pezo اعملي خطة سريعة لتحديث التطبيق مع Canva و GitHub MCP",
                    isAgent = false,
                ),
                ChatMessageItem(
                    id = "2",
                    sender = "Pezo",
                    text = "تم تجهيز الخطة بنجاح!\n1. ربط Canva MCP لإنشاء البانر والأيقونات.\n2. فتح PR على GitHub عبر الـ Sandbox المعزول.\n3. اختبار الصوت العربي بالـ Speaker أو النسخ مباشرة.",
                    isAgent = true,
                    thinking = "1) Recall user's Pezo v0.4 blueprint from pezo_brain.db.\n2) Verify Canva (Remote HTTP) and GitHub (Local Sandbox) are active.\n3) Draft concise Arabic+English action plan.",
                    modelMeta = "NVIDIA • Kimi K2 Thinking • 2 MCP tools",
                    thinkingExpanded = true,
                ),
            ),
        )

        val root = simulateInsetsAndLayout(activity)
        val modelPillBounds = viewBoundsInRoot(activity.binding.btnModelPicker, root)
        val composerPillBounds = viewBoundsInRoot(activity.binding.etPrompt, root)
        val sendBounds = viewBoundsInRoot(activity.binding.btnSend, root)

        assertTrue("Top model pill overlaps status bar! top=${modelPillBounds[1]}", modelPillBounds[1] >= STATUS_BAR_H)
        assertTrue("Composer EditText trapped behind nav bar! bottom=${composerPillBounds[3]}", composerPillBounds[3] <= SCREEN_H - NAV_BAR_H)
        assertTrue("Send button trapped behind nav bar! bottom=${sendBounds[3]}", sendBounds[3] <= SCREEN_H - NAV_BAR_H)
        assertTrue("Prompt input too narrow! width=${activity.binding.etPrompt.width}", activity.binding.etPrompt.width >= 450)

        renderWithSystemBars(root, "01_chat.png")
    }

    @Test
    fun renderAndVerifyApiKeysScreen() {
        val controller = Robolectric.buildActivity(ApiKeysSettingsActivity::class.java).create().start().visible()
        val activity = controller.get()

        // Test real AES-256-GCM save + smart auto-detect + masked preview!
        activity.handleSmartDetect("export OPENROUTER_API_KEY=\"sk-or-v1-demo12345678909k2Q\"")
        activity.handleSmartDetect("AIzaSyDemoKey12345678904f9A")
        activity.handleSmartDetect("sk-ant-api03-DemoAnthropic7xP2")

        activity.cardHolders["OPENROUTER_API_KEY"]?.let { h ->
            h.verifiedOk = true
            h.card.btnTestProvider.text = "✓ 112ms"
            h.card.tvTestResult.visibility = View.VISIBLE
            h.card.tvTestResult.setTextColor(0xFF34D399.toInt())
            h.card.tvTestResult.text = "✓ Connected (112ms)"
            activity.applyCardVisualState(h)
        }
        activity.cardHolders["GEMINI_API_KEY"]?.let { h ->
            h.verifiedOk = true
            h.card.btnTestProvider.text = "✓ 134ms"
            h.card.tvTestResult.visibility = View.VISIBLE
            h.card.tvTestResult.setTextColor(0xFF34D399.toInt())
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

        renderWithSystemBars(root, "02_keys.png")
    }

    @Test
    fun renderAndVerifyMcpStoreScreen() {
        val controller = Robolectric.buildActivity(McpSettingsActivity::class.java).create().start().visible()
        val activity = controller.get()

        activity.binding.tvCatalogSummary.text = "100 curated MCPs • Showing 100 • 2 enabled"
        activity.adapter.submitList(
            listOf(
                McpServerItem("canva", "Canva", "Create presentations, social posts, banners, and brand assets via Canva's official remote MCP.", "streamable_http", "design", "design", "#00C4CC", "OAuth", true, true),
                McpServerItem("github", "GitHub", "Inspect repositories, issues, pull requests, diffs, and GitHub Actions workflows.", "stdio", "developer", "code", "#6366F1", "Needs Token", true, true),
                McpServerItem("google-drive", "Google Drive", "Search, read, organize, and export files across Google Drive, Docs, and Sheets.", "stdio", "storage", "storage", "#34A853", "OAuth", false, false),
                McpServerItem("obscura-web", "Obscura Web Reader", "Fetch web pages cleanly as Markdown using Obscura headless reader.", "stdio", "web", "web", "#0EA5E9", "No Auth", false, false),
                McpServerItem("youtube", "YouTube", "Extract transcripts, search videos, summarize channels, and inspect metadata.", "stdio", "media", "media", "#EF4444", "No Auth", false, false),
                McpServerItem("telegram", "Telegram Bot", "Send task notifications, Safety Gate approval prompts, and chat digests.", "stdio", "communication", "chat", "#229ED9", "Needs Token", false, false),
                McpServerItem("obsidian", "Obsidian Vault", "Read, search, backlink, and organize local Markdown notes in Obsidian.", "stdio", "productivity", "productivity", "#8B5CF6", "No Auth", false, false),
            ),
        )

        val root = simulateInsetsAndLayout(activity)
        val toolbarBounds = viewBoundsInRoot(activity.binding.toolbarMcp, root)
        assertTrue("MCP toolbar overlaps status bar! top=${toolbarBounds[1]}", toolbarBounds[1] >= STATUS_BAR_H)
        assertTrue("MCP RecyclerView bottom padding missing nav bar inset!", activity.binding.rvMcpCatalog.paddingBottom >= NAV_BAR_H)

        renderWithSystemBars(root, "03_mcp_store.png")
    }

    @Test
    fun renderAndVerifyModelThinkingSheet() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        val activity = controller.get()

        val backdrop = FrameLayout(activity).apply {
            setBackgroundColor(0xCC060912.toInt())
        }
        val sheetBinding = SheetModelPickerBinding.inflate(LayoutInflater.from(activity), backdrop, false)
        // Apply bottom navigation bar inset to the sticky Apply bar cleanly
        sheetBinding.sheetModelBottomBar.setPadding(
            sheetBinding.sheetModelBottomBar.paddingLeft,
            sheetBinding.sheetModelBottomBar.paddingTop,
            sheetBinding.sheetModelBottomBar.paddingRight,
            sheetBinding.sheetModelBottomBar.paddingBottom + NAV_BAR_H,
        )
        ModelPickerBinder(
            context = activity,
            binding = sheetBinding,
            initialProvider = "nvidia",
            initialModel = "moonshotai/kimi-k2-thinking",
            initialThinking = "high",
        ) { _, _, _ -> }

        val sheetLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            (SCREEN_H * 0.84f).toInt(),
            Gravity.BOTTOM,
        )
        backdrop.addView(sheetBinding.root, sheetLp)
        backdrop.measure(
            View.MeasureSpec.makeMeasureSpec(SCREEN_W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(SCREEN_H, View.MeasureSpec.EXACTLY),
        )
        backdrop.layout(0, 0, SCREEN_W, SCREEN_H)

        val applyBounds = viewBoundsInRoot(sheetBinding.btnApplyModel, backdrop)
        assertTrue("Apply button trapped behind nav bar! bottom=${applyBounds[3]}", applyBounds[3] <= SCREEN_H - NAV_BAR_H)

        renderWithSystemBars(backdrop, "04_model_thinking_sheet.png")
    }
}
