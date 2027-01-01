package com.pezo.agent.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.pezo.agent.PezoApp
import com.pezo.agent.api.McpServerItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Honest Arabic MCP authentication helper:
 * Never fakes an `ON` toggle for token-gated or unconfigured OAuth MCP servers.
 */
object McpAuthDialogHelper {

    enum class HonestyState {
        CONNECTED,
        OAUTH_UNCONFIGURED,
        NEEDS_TOKEN,
        TOKEN_READY,
        LOCAL_READY,
    }

    fun classify(item: McpServerItem): HonestyState {
        if (item.enabled) return HonestyState.CONNECTED
        val kind = item.authKind.lowercase()
        val badge = item.authBadge.lowercase()
        return when {
            kind == "oauth_unconfigured" || (badge.contains("oauth") && !item.authConfigured) ->
                HonestyState.OAUTH_UNCONFIGURED
            kind == "needs_token" || badge.contains("token") || badge.contains("key") ->
                if (item.authConfigured) HonestyState.TOKEN_READY else HonestyState.NEEDS_TOKEN
            else -> HonestyState.LOCAL_READY
        }
    }

    fun badgeText(item: McpServerItem): String = when (classify(item)) {
        HonestyState.CONNECTED -> "● متصل"
        HonestyState.OAUTH_UNCONFIGURED -> "يتطلب إعداد OAuth — غير مفعّل بعد"
        HonestyState.NEEDS_TOKEN -> "يحتاج مفتاح/توكن"
        HonestyState.TOKEN_READY -> "جاهز للتفعيل"
        HonestyState.LOCAL_READY -> "جاهز محلياً (بدون ربط)"
    }

    fun badgeColor(item: McpServerItem): Int = when (classify(item)) {
        HonestyState.CONNECTED -> Color.parseColor("#2DD4BF")
        HonestyState.OAUTH_UNCONFIGURED -> Color.parseColor("#94A3B8")
        HonestyState.NEEDS_TOKEN -> Color.parseColor("#F5B841")
        HonestyState.TOKEN_READY -> Color.parseColor("#60A5FA")
        HonestyState.LOCAL_READY -> Color.parseColor("#34D399")
    }

    fun showTokenSetupDialog(
        context: Context,
        scope: CoroutineScope,
        item: McpServerItem,
        onVerified: () -> Unit,
    ) {
        val app = context.applicationContext as PezoApp
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(pad, pad, pad, pad / 2)
        }

        val envKeyName = item.requiredEnvName ?: when (item.id.lowercase()) {
            "github" -> "GITHUB_PERSONAL_ACCESS_TOKEN"
            "telegram" -> "TELEGRAM_BOT_TOKEN"
            "brave-search" -> "BRAVE_API_KEY"
            else -> "API_KEY"
        }

        val descTv = TextView(context).apply {
            text = "الخادم (${item.title}) يحتاج مفتاح أو توكن حقيقي قبل التفعيل.\nاسم المفتاح: $envKeyName"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        root.addView(descTv)

        val tokenUrl = item.tokenUrl ?: when (item.id.lowercase()) {
            "github" -> "https://github.com/settings/tokens/new?scopes=repo,read:user"
            "telegram" -> "https://t.me/BotFather"
            "brave-search" -> "https://api-dashboard.search.brave.com/app/keys"
            else -> null
        }

        if (!tokenUrl.isNullOrBlank()) {
            val openBrowserBtn = Button(context).apply {
                text = "فتح صفحة إنشاء التوكن في المتصفح"
                isAllCaps = false
                setOnClickListener {
                    val intent = Intent(context, BrowserActivity::class.java).apply {
                        putExtra(BrowserActivity.EXTRA_INITIAL_URL, tokenUrl)
                    }
                    context.startActivity(intent)
                }
            }
            root.addView(openBrowserBtn)
        }

        val etToken = EditText(context).apply {
            hint = "الصق التوكن هنا (مثال: ghp_...)"
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            textDirection = View.TEXT_DIRECTION_LTR
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        root.addView(etToken)

        val statusTv = TextView(context).apply {
            textSize = 12f
            visibility = View.GONE
        }
        root.addView(statusTv)

        val pb = ProgressBar(context).apply {
            visibility = View.GONE
        }
        root.addView(pb)

        val dialog = AlertDialog.Builder(context)
            .setTitle("ربط ${item.title}")
            .setView(root)
            .setPositiveButton("اختبار الاتصال وحفظ", null)
            .setNegativeButton("إلغاء", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val tok = etToken.text.toString().trim()
                if (tok.isEmpty()) {
                    statusTv.visibility = View.VISIBLE
                    statusTv.setTextColor(Color.parseColor("#F87171"))
                    statusTv.text = "أدخل التوكن أولاً."
                    return@setOnClickListener
                }
                pb.visibility = View.VISIBLE
                statusTv.visibility = View.VISIBLE
                statusTv.setTextColor(Color.parseColor("#94A3B8"))
                statusTv.text = "جارٍ اختبار الاتصال الفعلي…"
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false

                scope.launch {
                    runCatching {
                        val res = app.api.verifyMcpToken(item.id, tok, envKeyName)
                        if (item.id.equals("github", ignoreCase = true)) {
                            app.keyStore.saveApiKey("GITHUB_TOKEN", tok)
                        } else if (item.id.equals("telegram", ignoreCase = true)) {
                            app.keyStore.saveApiKey("TELEGRAM_BOT_TOKEN", tok)
                        } else if (item.id.equals("brave-search", ignoreCase = true)) {
                            app.keyStore.saveApiKey("BRAVE_API_KEY", tok)
                        }
                        res
                    }.onSuccess { res ->
                        pb.visibility = View.GONE
                        val who = res.account?.let { " ($it)" }.orEmpty()
                        Toast.makeText(context, "✓ تم الربط بنجاح$who", Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                        onVerified()
                    }.onFailure { err ->
                        pb.visibility = View.GONE
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                        statusTv.setTextColor(Color.parseColor("#F87171"))
                        statusTv.text = err.message ?: "فشل التحقق من التوكن"
                    }
                }
            }
        }
        dialog.show()
    }
}
