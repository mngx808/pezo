package com.pezo.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.Spannable
import android.text.method.ArrowKeyMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ReplacementSpan
import android.view.MotionEvent
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.LinkResolver
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonSpansFactory
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.linkify.LinkifyPlugin
import org.commonmark.node.Code
import kotlin.math.roundToInt

/**
 * Rich Markwon + Arabic BiDi + inline monospace pill renderer:
 * - Supports headings (`###`), bold (`**`), strikethrough, horizontal rules (`---`), lists, tables,
 *   clickable links routed to Pezo's internal `BrowserActivity`, and selectable text simultaneously.
 * - Isolates inline code/filenames/repos with Unicode LTR Isolate (`\u2066...\u2069`) so Arabic
 *   bullets and punctuation never flip backwards.
 * - Splits multi-line fenced code blocks into clean LTR rounded cards with a 1-tap `نسخ` button.
 */
object MarkdownBiDiRenderer {

    const val LRI = "\u2066"
    const val PDI = "\u2069"

    private val ARABIC_REGEX = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF]")
    private val FENCE_REGEX = Regex("```([A-Za-z0-9_+#.-]*)\\s*\\n?([\\s\\S]*?)```")
    private val INLINE_CODE_REGEX = Regex("`([^`\\n]+)`")
    private val MD_LINK_REGEX = Regex("\\[([^\\]]+)]\\((https?://[^)\\s]+)\\)")
    private val BARE_TOKEN_REGEX = Regex(
        "(?<![A-Za-z0-9_/`\"'])((?:[A-Za-z0-9._-]+/[A-Za-z0-9._/-]+)|(?:[A-Za-z0-9_-]+\\.(?:kt|kts|rs|xml|toml|json|md|py|js|ts|tsx|yml|yaml|sh|apk|db|so)))(?![A-Za-z0-9_/`\"'])",
    )

    sealed class MarkdownSegment {
        data class RichText(val markdown: String) : MarkdownSegment()
        data class CodeBlock(val language: String, val code: String) : MarkdownSegment()
    }

    fun containsArabic(text: String): Boolean = ARABIC_REGEX.containsMatchIn(text)

    /** Splits markdown into prose/table segments and standalone non-SVG fenced code block cards. */
    fun splitSegments(markdown: String): List<MarkdownSegment> {
        val out = ArrayList<MarkdownSegment>()
        var cursor = 0
        for (match in FENCE_REGEX.findAll(markdown)) {
            if (match.range.first > cursor) {
                val before = markdown.substring(cursor, match.range.first).trim()
                if (before.isNotEmpty()) out.add(MarkdownSegment.RichText(before))
            }
            val lang = match.groupValues.getOrNull(1).orEmpty().trim()
            val body = match.groupValues.getOrNull(2).orEmpty().trimEnd('\n')
            if (!lang.equals("svg", ignoreCase = true) && !body.trimStart().startsWith("<svg", ignoreCase = true)) {
                out.add(MarkdownSegment.CodeBlock(lang, body))
            }
            cursor = match.range.last + 1
        }
        if (cursor < markdown.length) {
            val tail = markdown.substring(cursor).trim()
            if (tail.isNotEmpty()) out.add(MarkdownSegment.RichText(tail))
        }
        if (out.isEmpty() && markdown.isNotBlank()) {
            out.add(MarkdownSegment.RichText(markdown.trim()))
        }
        return out
    }

    /**
     * Wraps inline code spans and bare filenames/repos with Unicode LTR Isolate (`\u2066...\u2069`)
     * while preserving Markdown links untouched.
     */
    fun preprocessBiDi(text: String): String {
        val protectedLinks = ArrayList<String>()
        var s = MD_LINK_REGEX.replace(text) { m ->
            val idx = protectedLinks.size
            protectedLinks.add(m.value)
            "\u0000LINK$idx\u0000"
        }

        val protectedCode = ArrayList<String>()
        s = INLINE_CODE_REGEX.replace(s) { m ->
            val inner = m.groupValues[1].trim()
            val wrapped = if (inner.startsWith(LRI) && inner.endsWith(PDI)) {
                "`$inner`"
            } else {
                "`$LRI$inner$PDI`"
            }
            val idx = protectedCode.size
            protectedCode.add(wrapped)
            "\u0000CODE$idx\u0000"
        }

        // Auto-isolate bare file paths / repo names (skip inside URLs)
        s = BARE_TOKEN_REGEX.replace(s) { m ->
            val tok = m.value
            if (tok.startsWith("http", ignoreCase = true) || tok.contains("://")) {
                tok
            } else {
                "`$LRI$tok$PDI`"
            }
        }

        protectedCode.forEachIndexed { idx, value ->
            s = s.replace("\u0000CODE$idx\u0000", value)
        }
        protectedLinks.forEachIndexed { idx, value ->
            s = s.replace("\u0000LINK$idx\u0000", value)
        }
        return s
    }

    fun createMarkwon(
        context: Context,
        colors: PezoThemeColors,
        onLinkClick: (String) -> Unit,
    ): Markwon {
        val dp = context.resources.displayMetrics.density
        val strokePx = (1.2f * dp).roundToInt().coerceAtLeast(1)
        val pillBg = colors.codePillBg
        val pillText = colors.codePillText

        return Markwon.builder(context)
            .usePlugin(TablePlugin.create(context))
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(LinkifyPlugin.create())
            .usePlugin(object : AbstractMarkwonPlugin() {
                override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                    builder.linkResolver(LinkResolver { _, link ->
                        onLinkClick(link)
                    })
                }

                override fun configureTheme(builder: MarkwonTheme.Builder) {
                    builder
                        .linkColor(colors.primary)
                        .thematicBreakColor(colors.stroke)
                        .thematicBreakHeight(strokePx)
                        .headingBreakHeight(0)
                        .bulletWidth((5f * dp).roundToInt())
                        .codeTextColor(pillText)
                        .codeBackgroundColor(pillBg)
                }

                override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
                    builder.setFactory(Code::class.java) { _, _ ->
                        RoundedCodePillSpan(
                            bgColor = pillBg,
                            fgColor = pillText,
                            padH = 5f * dp,
                            radius = 5f * dp,
                        )
                    }
                }
            })
            .build()
    }

    fun renderInto(
        primaryTextView: TextView,
        extraContainer: LinearLayout,
        markdown: String,
        colors: PezoThemeColors,
        onLinkClick: (String) -> Unit,
    ) {
        val ctx = primaryTextView.context
        val dp = ctx.resources.displayMetrics.density
        val markwon = createMarkwon(ctx, colors, onLinkClick)
        val segments = splitSegments(markdown)

        extraContainer.removeAllViews()
        var usedPrimary = false

        for (seg in segments) {
            when (seg) {
                is MarkdownSegment.RichText -> {
                    val processed = preprocessBiDi(seg.markdown)
                    val isRtl = containsArabic(seg.markdown)
                    if (!usedPrimary) {
                        usedPrimary = true
                        primaryTextView.visibility = View.VISIBLE
                        primaryTextView.setTextColor(colors.agentBubbleText)
                        primaryTextView.setLinkTextColor(colors.primary)
                        primaryTextView.textSize = 15f * colors.fontScale
                        primaryTextView.textDirection = if (isRtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
                        primaryTextView.setTextIsSelectable(true)
                        primaryTextView.movementMethod = SelectableLinkMovementMethod
                        markwon.setMarkdown(primaryTextView, processed)
                    } else {
                        val tv = TextView(ctx).apply {
                            setTextColor(colors.agentBubbleText)
                            setLinkTextColor(colors.primary)
                            textSize = 15f * colors.fontScale
                            setLineSpacing(3f * dp, 1f)
                            textDirection = if (isRtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
                            setTextIsSelectable(true)
                            movementMethod = SelectableLinkMovementMethod
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { topMargin = (8 * dp).toInt() }
                        }
                        markwon.setMarkdown(tv, processed)
                        extraContainer.addView(tv)
                    }
                }
                is MarkdownSegment.CodeBlock -> {
                    extraContainer.addView(buildCodeBlockCard(ctx, seg.language, seg.code, colors, dp))
                }
            }
        }

        if (!usedPrimary) {
            primaryTextView.visibility = View.GONE
            primaryTextView.text = ""
        }
        extraContainer.visibility = if (extraContainer.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun buildCodeBlockCard(
        ctx: Context,
        language: String,
        code: String,
        colors: PezoThemeColors,
        dp: Float,
    ): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            background = PezoThemeEngine.createRoundedBox(colors.codeBlockBg, colors.stroke, 12f, dp, 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (8 * dp).toInt() }
        }

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = PezoThemeEngine.createRoundedBox(colors.codeBlockHeaderBg, Color.TRANSPARENT, 12f, dp, 0f)
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
        }

        val langTv = TextView(ctx).apply {
            text = language.ifBlank { "code" }.uppercase()
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val copyTv = TextView(ctx).apply {
            text = "نسخ"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            isClickable = true
            isFocusable = true
            setPadding((7 * dp).toInt(), (2 * dp).toInt(), (7 * dp).toInt(), (2 * dp).toInt())
            setOnClickListener {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("code", code))
                Toast.makeText(ctx, "تم نسخ الكود", Toast.LENGTH_SHORT).show()
            }
        }
        val ext = ArtifactExporter.extensionForLanguage(language)
        val saveTv = TextView(ctx).apply {
            text = "حفظ"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            isClickable = true
            isFocusable = true
            setPadding((7 * dp).toInt(), (2 * dp).toInt(), (7 * dp).toInt(), (2 * dp).toInt())
            setOnClickListener {
                val outcome = ArtifactExporter.exportToDownloads(
                    context = ctx,
                    baseName = "pezo_code_$ext",
                    extension = ext,
                    bytes = code.toByteArray(Charsets.UTF_8),
                    mimeType = "text/plain",
                )
                if (outcome.ok) {
                    Toast.makeText(ctx, "تم الحفظ في: ${outcome.displayPath}", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(ctx, "فشل الحفظ: ${outcome.error}", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val shareTv = TextView(ctx).apply {
            text = "مشاركة"
            setTextColor(Color.parseColor("#A78BFA"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            isClickable = true
            isFocusable = true
            setPadding((7 * dp).toInt(), (2 * dp).toInt(), (7 * dp).toInt(), (2 * dp).toInt())
            setOnClickListener {
                val share = ArtifactExporter.buildShareIntent(
                    context = ctx,
                    baseName = "pezo_code",
                    extension = ext,
                    bytes = code.toByteArray(Charsets.UTF_8),
                    mimeType = "text/plain",
                )
                runCatching { ctx.startActivity(share) }
            }
        }
        header.addView(langTv)
        header.addView(saveTv)
        header.addView(shareTv)
        header.addView(copyTv)

        val scroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = true
        }
        val codeTv = TextView(ctx).apply {
            text = code
            setTextColor(colors.codeBlockText)
            typeface = Typeface.MONOSPACE
            textSize = 12f * colors.fontScale
            textDirection = View.TEXT_DIRECTION_LTR
            setTextIsSelectable(true)
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
        }
        scroll.addView(codeTv)

        card.addView(header)
        card.addView(scroll)
        return card
    }

    /** Soft-blue rounded monospace pill span for inline filenames, symbols, and repos. */
    class RoundedCodePillSpan(
        private val bgColor: Int,
        private val fgColor: Int,
        private val padH: Float,
        private val radius: Float,
    ) : ReplacementSpan() {

        override fun getSize(
            paint: Paint,
            text: CharSequence,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?,
        ): Int {
            val prevTypeface = paint.typeface
            val prevSize = paint.textSize
            paint.typeface = Typeface.MONOSPACE
            paint.textSize = prevSize * 0.90f
            val width = (paint.measureText(text, start, end) + padH * 2f).roundToInt()
            paint.typeface = prevTypeface
            paint.textSize = prevSize
            return width
        }

        override fun draw(
            canvas: Canvas,
            text: CharSequence,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint,
        ) {
            val prevColor = paint.color
            val prevTypeface = paint.typeface
            val prevSize = paint.textSize

            paint.typeface = Typeface.MONOSPACE
            paint.textSize = prevSize * 0.90f
            val textW = paint.measureText(text, start, end)
            val fm = paint.fontMetrics
            val rect = RectF(x, y + fm.ascent - 2f, x + textW + padH * 2f, y + fm.descent + 2f)

            paint.color = bgColor
            canvas.drawRoundRect(rect, radius, radius, paint)

            paint.color = fgColor
            canvas.drawText(text, start, end, x + padH, y.toFloat(), paint)

            paint.color = prevColor
            paint.typeface = prevTypeface
            paint.textSize = prevSize
        }
    }

    /** MovementMethod allowing BOTH text selection AND clickable Markwon links. */
    object SelectableLinkMovementMethod : ArrowKeyMovementMethod() {
        override fun onTouchEvent(widget: TextView, buffer: Spannable, event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP) {
                val x = (event.x - widget.totalPaddingLeft + widget.scrollX).toInt()
                val y = (event.y - widget.totalPaddingTop + widget.scrollY).toInt()
                val layout: Layout? = widget.layout
                if (layout != null) {
                    val line = layout.getLineForVertical(y)
                    val off = layout.getOffsetForHorizontal(line, x.toFloat())
                    val links = buffer.getSpans(off, off, ClickableSpan::class.java)
                    if (links.isNotEmpty()) {
                        links[0].onClick(widget)
                        return true
                    }
                }
            }
            return super.onTouchEvent(widget, buffer, event)
        }
    }
}
