package com.pezo.agent.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.pezo.agent.PezoApp
import com.pezo.agent.api.BrowserCommandItem
import com.pezo.agent.databinding.ActivityBrowserBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Pezo v0.7 Milestone C — Shared Interactive Browser:
 * - Uses built-in Android System WebView (zero bundled Chromium bloat; destroys on close).
 * - User and Pezo share the same browser via `/browser/poll` and `/browser/result`.
 * - Always displays a visible "استلام التحكم / إيقاف الوكيل" banner while Pezo drives the page.
 * - Strictly blocks `127.0.0.1`, `localhost`, `::1`, private LAN, and `file://` so web pages
 *   can never reach `pezo-core` (`127.0.0.1:7420`) or internal tokens.
 */
class BrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_URL = "initial_url"
        private const val PREVIEW_ORIGIN = "https://preview.pezo.local/"

        fun isBlockedUrl(rawUrl: String?): Boolean {
            val u = rawUrl?.trim().orEmpty()
            if (u.isEmpty()) return false
            if (u == "about:blank" || u.startsWith(PREVIEW_ORIGIN)) return false
            val lower = u.lowercase(Locale.ROOT)
            if (lower.startsWith("file://") ||
                lower.startsWith("content://") ||
                lower.startsWith("javascript:")
            ) {
                return true
            }
            val parsed = runCatching { Uri.parse(u) }.getOrNull() ?: return true
            val scheme = parsed.scheme?.lowercase(Locale.ROOT).orEmpty()
            if (scheme != "http" && scheme != "https") return true
            val host = parsed.host?.lowercase(Locale.ROOT).orEmpty()
            if (host.isEmpty()) return true
            if (host == "localhost" ||
                host == "127.0.0.1" ||
                host == "::1" ||
                host == "[::1]" ||
                host == "0.0.0.0" ||
                host.endsWith(".localhost") ||
                host.startsWith("10.") ||
                host.startsWith("192.168.") ||
                host.startsWith("169.254.")
            ) {
                return true
            }
            if (host.startsWith("172.")) {
                val second = host.split('.').getOrNull(1)?.toIntOrNull()
                if (second != null && second in 16..31) return true
            }
            return false
        }
    }

    internal lateinit var binding: ActivityBrowserBinding
    private val app get() = application as PezoApp
    private var pollJob: Job? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySafeSystemBarInsets(binding.browserAppBarContainer, binding.browserWebContainer)

        binding.toolbarBrowser.setNavigationOnClickListener { finish() }

        binding.pezoWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = true
            displayZoomControls = false
        }

        binding.pezoWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val target = request?.url?.toString()
                if (isBlockedUrl(target)) {
                    Toast.makeText(
                        this@BrowserActivity,
                        "Blocked restricted/local URL: $target",
                        Toast.LENGTH_SHORT,
                    ).show()
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val target = request?.url?.toString()
                if (isBlockedUrl(target)) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        403,
                        "Blocked by Pezo Localhost Guard",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0)),
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank() && !url.startsWith(PREVIEW_ORIGIN)) {
                    binding.etBrowserUrl.setText(url)
                }
            }
        }

        binding.btnBrowserGo.setOnClickListener { navigateToInputUrl() }
        binding.etBrowserUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateToInputUrl()
                true
            } else {
                false
            }
        }
        binding.btnBrowserReload.setOnClickListener { binding.pezoWebView.reload() }

        binding.btnTakeControl.setOnClickListener {
            lifecycleScope.launch {
                runCatching { app.api.browserTakeControl() }
                showAgentControlBanner(false, null)
                Toast.makeText(
                    this@BrowserActivity,
                    "✋ تم استلام التحكم وإيقاف الوكيل عن المتصفح",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

        val initialUrl = intent.getStringExtra(EXTRA_INITIAL_URL)?.trim()
        if (!initialUrl.isNullOrBlank() && !isBlockedUrl(initialUrl)) {
            binding.etBrowserUrl.setText(initialUrl)
            binding.pezoWebView.loadUrl(initialUrl)
        } else {
            val welcomeHtml = """
                <html><body style="background:#0B0D14;color:#F8FAFC;font-family:sans-serif;padding:24px;">
                <h2 style="color:#2DD4BF;">Pezo Shared Interactive Browser</h2>
                <p style="color:#9CA3B8;">اكتب أي رابط فوق أو اطلب من Pezo فتح موقع أو معاينة تصميم HTML/CSS/JS حي هنا.</p>
                <p style="color:#F5B841;font-size:13px;">🛡 Localhost &amp; 127.0.0.1:7420 strictly blocked.</p>
                </body></html>
            """.trimIndent()
            binding.pezoWebView.loadDataWithBaseURL(PREVIEW_ORIGIN, welcomeHtml, "text/html", "UTF-8", null)
        }

        startAgentCommandPollLoop()
    }

    override fun onDestroy() {
        pollJob?.cancel()
        runCatching {
            binding.pezoWebView.stopLoading()
            binding.pezoWebView.loadUrl("about:blank")
            binding.pezoWebView.clearHistory()
            binding.pezoWebView.removeAllViews()
            binding.pezoWebView.destroy()
        }
        super.onDestroy()
    }

    internal fun showAgentControlBanner(active: Boolean, actionLabel: String?) {
        binding.bannerAgentControl.visibility = if (active) View.VISIBLE else View.GONE
        if (active) {
            binding.tvAgentControlStatus.text =
                "🤖 Pezo يتحكم بالمتصفح الآن${if (!actionLabel.isNullOrBlank()) " ($actionLabel)" else ""}…"
        }
    }

    private fun navigateToInputUrl() {
        var raw = binding.etBrowserUrl.text.toString().trim()
        if (raw.isEmpty()) return
        if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
            raw = "https://$raw"
        }
        if (isBlockedUrl(raw)) {
            Toast.makeText(this, "Blocked restricted/local URL", Toast.LENGTH_SHORT).show()
            return
        }
        binding.etBrowserUrl.setText(raw)
        binding.pezoWebView.loadUrl(raw)
    }

    private fun startAgentCommandPollLoop() {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (isActive) {
                val cmd = runCatching { app.api.pollBrowserCommand() }.getOrNull()
                if (cmd != null) {
                    executeAgentCommand(cmd)
                }
                delay(700L)
            }
        }
    }

    private fun executeAgentCommand(cmd: BrowserCommandItem) {
        showAgentControlBanner(true, cmd.action)
        when (cmd.action.lowercase(Locale.ROOT)) {
            "open" -> {
                val target = cmd.url?.trim().orEmpty()
                if (isBlockedUrl(target)) {
                    postCommandResult(cmd.id, ok = false, error = "Blocked restricted/local URL: $target")
                    return
                }
                binding.etBrowserUrl.setText(target)
                binding.pezoWebView.loadUrl(target)
                binding.pezoWebView.postDelayed({
                    postCommandResult(
                        cmd.id,
                        ok = true,
                        data = "Opened $target",
                        url = binding.pezoWebView.url ?: target,
                        title = binding.pezoWebView.title,
                    )
                }, 1200L)
            }
            "preview_html" -> {
                val html = cmd.html.orEmpty()
                binding.pezoWebView.loadDataWithBaseURL(PREVIEW_ORIGIN, html, "text/html", "UTF-8", null)
                binding.pezoWebView.postDelayed({
                    postCommandResult(
                        cmd.id,
                        ok = true,
                        data = "Rendered live HTML preview (${html.length} chars)",
                        url = PREVIEW_ORIGIN,
                        title = binding.pezoWebView.title ?: "Live Design Preview",
                    )
                }, 400L)
            }
            "read_dom" -> {
                val js = """
                    (function(){
                      var txt = (document.body && document.body.innerText) ? document.body.innerText.slice(0, 6000) : '';
                      return JSON.stringify({title: document.title || '', url: location.href || '', text: txt});
                    })();
                """.trimIndent()
                binding.pezoWebView.evaluateJavascript(js) { res ->
                    postCommandResult(
                        cmd.id,
                        ok = true,
                        data = res ?: "",
                        url = binding.pezoWebView.url,
                        title = binding.pezoWebView.title,
                    )
                }
            }
            "click" -> {
                val sel = JSONObject.quote(cmd.selector.orEmpty())
                val js = """
                    (function(){
                      var el = document.querySelector($sel);
                      if (!el) return 'NOT_FOUND';
                      el.click();
                      return 'CLICKED';
                    })();
                """.trimIndent()
                binding.pezoWebView.evaluateJavascript(js) { res ->
                    val ok = res?.contains("CLICKED") == true
                    postCommandResult(
                        cmd.id,
                        ok = ok,
                        data = if (ok) "Clicked ${cmd.selector}" else null,
                        error = if (!ok) "Element not found: ${cmd.selector}" else null,
                        url = binding.pezoWebView.url,
                        title = binding.pezoWebView.title,
                    )
                }
            }
            "type" -> {
                val sel = JSONObject.quote(cmd.selector.orEmpty())
                val txt = JSONObject.quote(cmd.text.orEmpty())
                val js = """
                    (function(){
                      var el = document.querySelector($sel);
                      if (!el) return 'NOT_FOUND';
                      el.focus();
                      el.value = $txt;
                      el.dispatchEvent(new Event('input', {bubbles:true}));
                      el.dispatchEvent(new Event('change', {bubbles:true}));
                      return 'TYPED';
                    })();
                """.trimIndent()
                binding.pezoWebView.evaluateJavascript(js) { res ->
                    val ok = res?.contains("TYPED") == true
                    postCommandResult(
                        cmd.id,
                        ok = ok,
                        data = if (ok) "Typed into ${cmd.selector}" else null,
                        error = if (!ok) "Element not found: ${cmd.selector}" else null,
                        url = binding.pezoWebView.url,
                        title = binding.pezoWebView.title,
                    )
                }
            }
            "eval_js" -> {
                val script = cmd.script.orEmpty()
                binding.pezoWebView.evaluateJavascript(script) { res ->
                    postCommandResult(
                        cmd.id,
                        ok = true,
                        data = res ?: "null",
                        url = binding.pezoWebView.url,
                        title = binding.pezoWebView.title,
                    )
                }
            }
            "screenshot" -> {
                val b64 = captureWebViewScreenshotBase64()
                postCommandResult(
                    cmd.id,
                    ok = b64 != null,
                    data = if (b64 != null) "Screenshot captured (${b64.length} b64 chars)" else null,
                    screenshotB64 = b64,
                    error = if (b64 == null) "WebView not laid out yet" else null,
                    url = binding.pezoWebView.url,
                    title = binding.pezoWebView.title,
                )
            }
            else -> {
                postCommandResult(cmd.id, ok = false, error = "Unknown browser action: ${cmd.action}")
            }
        }
    }

    private fun captureWebViewScreenshotBase64(): String? {
        val w = binding.pezoWebView.width
        val h = binding.pezoWebView.height
        if (w <= 0 || h <= 0) return null
        return runCatching {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            binding.pezoWebView.draw(canvas)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 85, out)
            bmp.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun postCommandResult(
        id: String,
        ok: Boolean,
        data: String? = null,
        screenshotB64: String? = null,
        error: String? = null,
        url: String? = null,
        title: String? = null,
    ) {
        lifecycleScope.launch {
            runCatching {
                app.api.postBrowserResult(
                    id = id,
                    ok = ok,
                    currentUrl = url,
                    title = title,
                    output = data ?: error ?: "",
                    screenshotB64 = screenshotB64,
                )
            }
        }
    }
}
