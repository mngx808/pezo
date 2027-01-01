package com.pezo.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pezo.agent.api.SelfFileDiffItem
import java.io.File

/**
 * Interactive viewers for Pezo v0.8 Phase 2 Doc Cards and Code Diff Cards.
 */
object ArtifactViewerDialogs {

    fun showDocViewer(
        context: Context,
        title: String,
        markdown: String,
        colors: PezoThemeColors,
        onOpenLink: (String) -> Unit,
    ) {
        val dp = context.resources.displayMetrics.density
        val pad = (14 * dp).toInt()
        val scroll = ScrollView(context).apply {
            setBackgroundColor(colors.surfaceElevated)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val tv = TextView(context).apply {
            setLineSpacing(3f * dp, 1f)
            setTextIsSelectable(true)
        }
        val extra = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(tv)
        content.addView(extra)
        scroll.addView(content)

        MarkdownBiDiRenderer.renderInto(tv, extra, markdown, colors, onOpenLink)

        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("حفظ في Downloads/Pezo") { _, _ ->
                val outcome = ArtifactExporter.exportToDownloads(
                    context = context,
                    baseName = title,
                    extension = "md",
                    bytes = markdown.toByteArray(Charsets.UTF_8),
                    mimeType = "text/markdown",
                )
                if (outcome.ok) {
                    Toast.makeText(context, "تم الحفظ في: ${outcome.displayPath}", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(context, "فشل الحفظ: ${outcome.error}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("مشاركة") { _, _ ->
                val share = ArtifactExporter.buildShareIntent(
                    context = context,
                    baseName = title,
                    extension = "md",
                    bytes = markdown.toByteArray(Charsets.UTF_8),
                    mimeType = "text/markdown",
                )
                runCatching { context.startActivity(share) }
            }
            .setNegativeButton("نسخ") { _, _ ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText(title, markdown))
                Toast.makeText(context, "تم نسخ المستند", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    fun showDiffViewer(
        context: Context,
        diffs: List<SelfFileDiffItem>,
        colors: PezoThemeColors,
        onRollback: (String?) -> Unit,
    ) {
        val dp = context.resources.displayMetrics.density
        val pad = (12 * dp).toInt()
        val scroll = ScrollView(context).apply {
            setBackgroundColor(colors.bg)
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        for (d in diffs) {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = PezoThemeEngine.createRoundedBox(colors.surface, colors.stroke, 12f, dp, 1f)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = (10 * dp).toInt() }
            }

            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(context).apply {
                text = "${d.path}  (+${d.addedLines} / -${d.removedLines})"
                setTextColor(colors.textPrimary)
                textSize = 12f
                typeface = Typeface.MONOSPACE
                textDirection = View.TEXT_DIRECTION_LTR
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val rollbackBtn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "تراجع"
                textSize = 11f
                setTextColor(Color.parseColor("#DC2626"))
                insetTop = 0
                insetBottom = 0
                minHeight = 0
                minWidth = 0
                setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
                setOnClickListener { onRollback(d.path) }
            }
            headerRow.addView(titleTv)
            headerRow.addView(rollbackBtn)
            card.addView(headerRow)

            val diffBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                background = PezoThemeEngine.createRoundedBox(colors.codeBlockBg, Color.TRANSPARENT, 8f, dp, 0f)
                setPadding((8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = (6 * dp).toInt() }
            }
            val lines = d.diff.lines().take(120)
            for (line in lines) {
                val lineTv = TextView(context).apply {
                    text = line
                    typeface = Typeface.MONOSPACE
                    textSize = 10.5f
                    textDirection = View.TEXT_DIRECTION_LTR
                    setTextIsSelectable(true)
                    setTextColor(
                        when {
                            line.startsWith("+") && !line.startsWith("+++") -> Color.parseColor("#4ADE80")
                            line.startsWith("-") && !line.startsWith("---") -> Color.parseColor("#F87171")
                            line.startsWith("@@") -> Color.parseColor("#38BDF8")
                            else -> colors.codeBlockText
                        },
                    )
                }
                diffBox.addView(lineTv)
            }
            card.addView(diffBox)
            box.addView(card)
        }
        scroll.addView(box)

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle(if (diffs.size == 1) "تغيير ملف واحد" else "${diffs.size} ملفات معدّلة")
            .setView(scroll)
            .setNegativeButton("إغلاق", null)
        if (diffs.size > 1) {
            builder.setPositiveButton("تراجع عن الكل") { _, _ -> onRollback(null) }
        }
        builder.show()
    }
}
