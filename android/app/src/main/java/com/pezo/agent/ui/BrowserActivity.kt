package com.pezo.agent.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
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
import java.net.URLEncoder
import java.util.Locale

/**
 * Pezo v0.8 Phase 1 — Shared Interactive Browser:
 * - Smart Omnibox: Arabic text, spaces, or non-domain input automatically routes to Google Search
 *   (completely eliminating `xn--...` / `ERR_NAME_NOT_RESOLVED`).
 * - Forced LTR URL bar, Arabic nav controls (رجوع / تقدم / تحديث / الرئيسية), live loading bar,
 *   and clean Arabic home page with shortcuts (Google, GitHub, YouTube).
 * - Handles agent `search_web` commands via WebView fallback for `web_search`.
 * - Strictly blocks `127.0.0.1`, `localhost`, `::1`, private LAN, and `file://`.
 */
class BrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_URL = "initial_url"
        const val HOME_URL = "about:blank"
        private const val PREVIEW_ORIGIN = "https://preview.pezo.local/"

        private val VALID_ASCII_DOMAIN_REGEX =
            Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+(:[0-9]{1,5})?(/.*)?$")
        private val VALID_EXPLICIT_HTTP_REGEX =
            Regex("^https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/.*)?$", RegexOption.IGNORE_CASE)

        /**
         * Resolves user omnibox input cleanly:
         * - Blank -> `about:blank` (renders clean Arabic home page).
         * - Dangerous schemes (`file:`, `javascript:`, `content:`, `data:`) -> empty string (caller rejects).
         * - Explicit ASCII `http(s)://...` URL -> kept verbatim.
         * - Valid ASCII domain like `github.com` or `docs.rs/tokio` -> `https://<input>`.
         * - Anything else (Arabic words, spaces, single word without TLD) -> Google Search URL.
         */
        fun resolveOmniboxInput(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return HOME_URL
            val lower = trimmed.lowercase(Locale.ROOT)
            if (lower.startsWith("file:") ||
                lower.startsWith("javascript:") ||
                lower.startsWith("content:") ||
                lower.startsWith("data:")
            ) {
                return ""
            }
            if (trimmed.any { it.isWhitespace() }) {
                return googleSearchUrl(trimmed)
            }
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                return if (VALID_EXPLICIT_HTTP_REGEX.matches(trimmed) && trimmed.all { it.code < 128 }) {
                    trimmed
                } else {
                    googleSearchUrl(trimmed)
                }
            }
            if (trimmed.all { it.code < 128 } && VALID_ASCII_DOMAIN_REGEX.matches(trimmed)) {
                return "https://$trimmed"
            }
            return googleSearchUrl(trimmed)
        }

        fun googleSearchUrl(query: String): String {
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            return "https://www.google.com/search?q=$encoded"
        }

        fun isBlockedUrl(rawUrl: String?): Boolean {
            val u = rawUrl?.trim().orEmpty()
            if (u.isEmpty()) return false
            if (u == HOME_URL || u.startsWith(PREVIEW_ORIGIN)) return false
            val lower = u.lowercase(Locale.ROOT)
            if (lower.startsWith("file://") ||
                lower.startsWith("content://") ||
                lower.startsWith("javascript:") ||
                lower.startsWith("data:")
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

        binding.pezoWebView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    binding.pbBrowserLoading.visibility = View.VISIBLE
                    binding.pbBrowserLoading.progress = newProgress
                } else {
                    binding.pbBrowserLoading.visibility = View.GONE
                }
            }
        }

        binding.pezoWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val target = request?.url?.toString()
                if (isBlockedUrl(target)) {
                    Toast.makeText(
                        this@BrowserActivity,
                        "تم حظر رابط محلي أو غير آمن: $target",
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
                if (!url.isNullOrBlank() && !url.startsWith(PREVIEW_ORIGIN) && url != HOME_URL) {
                    binding.etBrowserUrl.setText(url)
                }
                updateNavButtonStates()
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
        binding.btnBrowserBack.setOnClickListener {
            if (binding.pezoWebView.canGoBack()) binding.pezoWebView.goBack()
        }
        binding.btnBrowserForward.setOnClickListener {
            if (binding.pezoWebView.canGoForward()) binding.pezoWebView.goForward()
        }
        binding.btnBrowserReload.setOnClickListener { binding.pezoWebView.reload() }
        binding.btnBrowserHome.setOnClickListener { loadArabicHomePage() }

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
        if (!initialUrl.isNullOrBlank()) {
            val resolved = resolveOmniboxInput(initialUrl)
            if (resolved.isNotEmpty() && resolved != HOME_URL && !isBlockedUrl(resolved)) {
                binding.etBrowserUrl.setText(resolved)
                binding.pezoWebView.loadUrl(resolved)
            } else {
                loadArabicHomePage()
            }
        } else {
            loadArabicHomePage()
        }

        updateNavButtonStates()
        startAgentCommandPollLoop()
    }

    override fun onDestroy() {
        pollJob?.cancel()
        runCatching {
            binding.pezoWebView.stopLoading()
            binding.pezoWebView.loadUrl(HOME_URL)
            binding.pezoWebView.clearHistory()
            binding.pezoWebView.removeAllViews()
            binding.pezoWebView.destroy()
        }
        super.onDestroy()
    }

    private fun updateNavButtonStates() {
        binding.btnBrowserBack.alpha = if (binding.pezoWebView.canGoBack()) 1f else 0.45f
        binding.btnBrowserForward.alpha = if (binding.pezoWebView.canGoForward()) 1f else 0.45f
    }

    internal fun loadArabicHomePage() {
        binding.etBrowserUrl.setText("")
        val homeHtml = """
            <!DOCTYPE html>
            <html lang="ar" dir="rtl">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1" />
              <style>
                body { background:#0B0D14; color:#F8FAFC; font-family:sans-serif; padding:24px 18px; margin:0; text-align:center; }
                h2 { color:#2DD4BF; margin:16px 0 8px; font-size:22px; }
                p { color:#9CA3B8; font-size:13.5px; line-height:1.6; }
                .grid { display:flex; gap:12px; justify-content:center; flex-wrap:wrap; margin-top:24px; }
                a.card { display:inline-block; min-width:96px; padding:14px 16px; border-radius:14px; background:#141926; border:1px solid #26304A; color:#F8FAFC; text-decoration:none; font-weight:bold; font-size:14px; }
                .badge { display:inline-block; margin-top:28px; padding:6px 12px; border-radius:10px; background:#1A2033; color:#F5B841; font-size:12px; }
              </style>
            </head>
            <body>
              <h2>متصفح بيزو المشترك</h2>
              <p>اكتب أي كلمة بحث بالعربي أو الإنجليزي للبحث الفوري في جوجل، أو اكتب رابط موقع مباشرة في شريط العنوان.</p>
              <div class="grid">
                <a class="card" href="https://www.google.com">Google</a>
                <a class="card" href="https://github.com">GitHub</a>
                <a class="card" href="https://www.youtube.com">YouTube</a>
              </div>
              <div class="badge">🛡 الروابط المحلية والخاصة محجوبة لحماية جهازك</div>
            </body>
            </html>
        """.trimIndent()
        binding.pezoWebView.loadDataWithBaseURL(PREVIEW_ORIGIN, homeHtml, "text/html", "UTF-8", null)
    }

    internal fun showAgentControlBanner(active: Boolean, actionLabel: String?) {
        binding.bannerAgentControl.visibility = if (active) View.VISIBLE else View.GONE
        if (active) {
            binding.tvAgentControlStatus.text =
                "🤖 بيزو يتحكم بالمتصفح الآن${if (!actionLabel.isNullOrBlank()) " ($actionLabel)" else ""}…"
        }
    }

    private fun navigateToInputUrl() {
        val raw = binding.etBrowserUrl.text.toString().trim()
        if (raw.isEmpty()) {
            loadArabicHomePage()
            return
        }
        val resolved = resolveOmniboxInput(raw)
        if (resolved.isEmpty() || isBlockedUrl(resolved)) {
            Toast.makeText(this, "تم حظر رابط محلي أو غير آمن", Toast.LENGTH_SHORT).show()
            return
        }
        binding.etBrowserUrl.setText(resolved)
        binding.pezoWebView.loadUrl(resolved)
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
                val target = resolveOmniboxInput(cmd.url?.trim().orEmpty())
                if (target.isEmpty() || isBlockedUrl(target)) {
                    postCommandResult(cmd.id, ok = false, error = "تم حظر رابط غير مسموح: ${cmd.url}")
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
            "search_web" -> {
                val rawUrl = cmd.url?.trim().orEmpty()
                val target = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
                    rawUrl
                } else {
                    googleSearchUrl(cmd.text ?: rawUrl)
                }
                if (isBlockedUrl(target)) {
                    postCommandResult(cmd.id, ok = false, error = "تم حظر رابط البحث")
                    return
                }
                binding.etBrowserUrl.setText(target)
                binding.pezoWebView.loadUrl(target)
                binding.pezoWebView.postDelayed({
                    val js = """
                        (function(){
                          var out = [];
                          var links = document.querySelectorAll('a h3, .result__a, a[href^="http"]');
                          var seen = {};
                          for (var i = 0; i < links.length && out.length < 6; i++) {
                            var el = links[i];
                            var a = el.tagName === 'A' ? el : el.closest('a');
                            if (!a || !a.href) continue;
                            var href = a.href;
                            if (seen[href] || href.indexOf('google.com/search') !== -1 || href.indexOf('duckduckgo.com') !== -1) continue;
                            var title = (el.innerText || a.innerText || '').trim();
                            if (title.length < 4) continue;
                            seen[href] = true;
                            var box = a.closest('div.g, .result, article') || a.parentElement;
                            var snippet = box ? (box.innerText || '').replace(title, '').trim().slice(0, 220) : '';
                            out.push({title: title.slice(0, 120), url: href, snippet: snippet});
                          }
                          return JSON.stringify(out);
                        })();
                    """.trimIndent()
                    binding.pezoWebView.evaluateJavascript(js) { res ->
                        postCommandResult(
                            cmd.id,
                            ok = true,
                            data = res ?: "[]",
                            url = binding.pezoWebView.url ?: target,
                            title = binding.pezoWebView.title,
                        )
                    }
                }, 2200L)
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
                        title = binding.pezoWebView.title ?: "معاينة تصميم",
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
