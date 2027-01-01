package com.pezo.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pezo.agent.R
import com.pezo.agent.api.ConsolidationReportItem
import com.pezo.agent.api.SelfFileDiffItem
import com.pezo.agent.api.UiConfigItem
import com.pezo.agent.api.WebSearchItem
import com.pezo.agent.databinding.ItemChatMessageBinding
import java.io.File
import java.io.FileOutputStream

data class ChatMessageItem(
    val id: String,
    val sender: String,
    val text: String,
    val isAgent: Boolean,
    val thinking: String? = null,
    val modelMeta: String? = null,
    val pendingApprovalId: String? = null,
    val attachments: List<String> = emptyList(),
    val toolsUsed: List<String> = emptyList(),
    val mode: PezoMode = PezoMode.CHAT,
    val generatedImageB64: String? = null,
    var thinkingExpanded: Boolean = false,
    val consolidation: ConsolidationReportItem? = null,
    val executablePlan: String? = null,
    val docArtifact: DocArtifactInfo? = null,
    val codeDiffs: List<SelfFileDiffItem> = emptyList(),
    val webSources: List<WebSearchItem> = emptyList(),
)

class ChatAdapter(
    private val onReadAloud: (ChatMessageItem) -> Unit,
    private val onApprove: (String) -> Unit,
    private val onReject: (String) -> Unit,
    private val onUndoConsolidation: (String) -> Unit = {},
    private val onExecutePlanInTasks: (String) -> Unit = {},
    private val onEditResend: (ChatMessageItem, Int) -> Unit = { _, _ -> },
    private val onRegenerate: (ChatMessageItem, Int) -> Unit = { _, _ -> },
    private val onOpenLink: (String) -> Unit = {},
    private val onRollbackFile: (String?) -> Unit = {},
) : RecyclerView.Adapter<ChatAdapter.Holder>() {

    companion object {
        private val SVG_FENCE_REGEX = Regex("```svg\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)

        fun extractInlineSvg(text: String): String? {
            val match = SVG_FENCE_REGEX.find(text) ?: return null
            val body = match.groupValues.getOrNull(1)?.trim().orEmpty()
            return body.takeIf { it.contains("<svg", ignoreCase = true) }
        }
    }

    private val items = ArrayList<ChatMessageItem>()
    private var playingMessageId: String? = null
    private var loadingMessageId: String? = null
    private var fontScale: Float = 1.0f
    private var themeColors: PezoThemeColors = PezoThemeEngine.resolve(UiConfigItem(), isSystemNight = false)
    private var svgImageLoader: ImageLoader? = null

    fun applyTheme(colors: PezoThemeColors) {
        themeColors = colors
        fontScale = colors.fontScale.coerceIn(0.8f, 1.4f)
        notifyDataSetChanged()
    }

    fun setFontScale(scale: Float) {
        val clamped = scale.coerceIn(0.8f, 1.4f)
        if (kotlin.math.abs(fontScale - clamped) > 0.01f) {
            fontScale = clamped
            themeColors = themeColors.copy(fontScale = clamped)
            notifyDataSetChanged()
        }
    }

    fun snapshot(): List<ChatMessageItem> = items.toList()

    fun findLastIndexMatching(predicate: (ChatMessageItem) -> Boolean): Int =
        items.indexOfLast(predicate)

    fun trimFrom(index: Int) {
        if (index < 0 || index >= items.size) return
        val count = items.size - index
        items.subList(index, items.size).clear()
        notifyItemRangeRemoved(index, count)
    }

    fun setPlayingMessageId(id: String?) {
        setTtsState(id, loading = false)
    }

    fun setTtsState(id: String?, loading: Boolean) {
        val newPlaying = if (loading) null else id
        val newLoading = if (loading) id else null
        if (playingMessageId == newPlaying && loadingMessageId == newLoading) return
        val prevPlay = playingMessageId
        val prevLoad = loadingMessageId
        playingMessageId = newPlaying
        loadingMessageId = newLoading
        items.forEachIndexed { idx, item ->
            if (item.id == prevPlay || item.id == prevLoad || item.id == newPlaying || item.id == newLoading) {
                notifyItemChanged(idx)
            }
        }
    }

    fun append(item: ChatMessageItem) {
        items.add(item)
        notifyItemInserted(items.lastIndex)
    }

    fun replaceAll(newItems: List<ChatMessageItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    private fun getSvgLoader(context: Context): ImageLoader {
        return svgImageLoader ?: ImageLoader.Builder(context.applicationContext)
            .components { add(SvgDecoder.Factory()) }
            .build()
            .also { svgImageLoader = it }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemChatMessageBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val msg = items[position]
        val b = holder.binding
        val ctx = b.root.context
        val dp = b.root.resources.displayMetrics.density
        val colors = themeColors
        val compact = colors.density == "compact"
        val padH = (14 * dp).toInt()
        val padV = if (compact) (7 * dp).toInt() else (11 * dp).toInt()

        val rootLp = b.msgRoot.layoutParams as? ViewGroup.MarginLayoutParams
        rootLp?.bottomMargin = if (compact) (6 * dp).toInt() else (11 * dp).toInt()

        if (!msg.isAgent) {
            b.userBubble.visibility = View.VISIBLE
            b.llUserActionBar.visibility = View.VISIBLE
            b.agentBubble.visibility = View.GONE

            b.userBubble.background = PezoThemeEngine.createBubbleDrawable(colors, isAgent = false, dp)
            b.userBubble.setPadding(padH, padV, padH, padV)
            b.tvUserMessage.text = msg.text
            b.tvUserMessage.setTextColor(colors.userBubbleText)
            b.tvUserMessage.textSize = 15f * fontScale
            b.tvUserMessage.textDirection =
                if (MarkdownBiDiRenderer.containsArabic(msg.text)) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
            b.tvUserMessage.setTextIsSelectable(true)

            val chipBg = PezoThemeEngine.createRoundedBox(colors.iconCircleBg, colors.stroke, 10f, dp, 1f)
            b.btnUserCopy.background = chipBg.constantState?.newDrawable()?.mutate()
            b.btnUserCopy.setTextColor(colors.textSecondary)
            b.btnUserCopy.setOnClickListener { copyToClipboard(ctx, "رسالة المستخدم", msg.text) }

            b.btnUserEditResend.background = chipBg.constantState?.newDrawable()?.mutate()
            b.btnUserEditResend.setTextColor(colors.primary)
            b.btnUserEditResend.setOnClickListener {
                val pos = holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: position
                onEditResend(msg, pos)
            }

            if (msg.attachments.isNotEmpty()) {
                b.llUserAttachments.visibility = View.VISIBLE
                b.llUserAttachments.removeAllViews()
                for (att in msg.attachments) {
                    val chip = TextView(ctx).apply {
                        text = "📎 $att"
                        setTextColor(colors.accent)
                        textSize = 11f
                        background = PezoThemeEngine.createRoundedBox(colors.pillBg, colors.accent, 10f, dp, 1f)
                        setPadding((9 * dp).toInt(), (3 * dp).toInt(), (9 * dp).toInt(), (3 * dp).toInt())
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = (6 * dp).toInt() }
                    }
                    b.llUserAttachments.addView(chip)
                }
            } else {
                b.llUserAttachments.visibility = View.GONE
            }
            return
        }

        b.userBubble.visibility = View.GONE
        b.llUserActionBar.visibility = View.GONE
        b.agentBubble.visibility = View.VISIBLE
        b.agentBubble.background = PezoThemeEngine.createBubbleDrawable(colors, isAgent = true, dp)
        b.agentBubble.setPadding(padH, padV + (2 * dp).toInt(), padH, padV + (2 * dp).toInt())

        b.ivAgentAvatar.visibility = if (colors.showMascot) View.VISIBLE else View.GONE
        b.ivAgentAvatar.setImageResource(msg.mode.avatarRes)
        b.tvAgentLabel.text = if (msg.sender == "Pezo") "بيزو" else msg.sender
        b.tvAgentLabel.setTextColor(colors.accent)
        b.tvModelMeta.text = msg.modelMeta.orEmpty()
        b.tvModelMeta.setTextColor(colors.textMuted)
        b.tvModelMeta.visibility = if (msg.modelMeta.isNullOrBlank()) View.GONE else View.VISIBLE

        val thinking = msg.thinking?.trim()
        if (!thinking.isNullOrEmpty()) {
            b.thinkingCard.visibility = View.VISIBLE
            b.thinkingCard.background = PezoThemeEngine.createRoundedBox(
                fill = if (colors.isLight) Color.parseColor("#FEF9EC") else Color.parseColor("#1D1A12"),
                stroke = if (colors.isLight) Color.parseColor("#FDE68A") else Color.parseColor("#4D3E1E"),
                radiusDp = 12f,
                density = dp,
                strokeDp = 1f,
            )
            b.tvThinkingBody.text = thinking
            b.tvThinkingBody.setTextColor(colors.textSecondary)
            b.tvThinkingHeader.setTextColor(if (colors.isLight) Color.parseColor("#B45309") else Color.parseColor("#F5B841"))
            renderThinkingExpanded(b, msg.thinkingExpanded)
            b.thinkingCard.setOnClickListener {
                msg.thinkingExpanded = !msg.thinkingExpanded
                renderThinkingExpanded(b, msg.thinkingExpanded)
            }
        } else {
            b.thinkingCard.visibility = View.GONE
            b.thinkingCard.setOnClickListener(null)
        }

        if (msg.toolsUsed.isNotEmpty()) {
            b.scrollToolBadges.visibility = View.VISIBLE
            b.llToolBadges.removeAllViews()
            for (tool in msg.toolsUsed) {
                val isLearned = tool.contains("Learn", ignoreCase = true) ||
                    tool.contains("Memory", ignoreCase = true) ||
                    tool.contains("STM", ignoreCase = true)
                val badgeColor = if (isLearned) Color.parseColor("#D97706") else colors.accent
                val badge = TextView(ctx).apply {
                    text = "$tool ✓"
                    setTextColor(badgeColor)
                    textSize = 10.5f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    background = PezoThemeEngine.createRoundedBox(colors.pillBg, badgeColor, 10f, dp, 1f)
                    setPadding((9 * dp).toInt(), (3 * dp).toInt(), (9 * dp).toInt(), (3 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = (6 * dp).toInt() }
                }
                b.llToolBadges.addView(badge)
            }
        } else {
            b.scrollToolBadges.visibility = View.GONE
        }

        // Raster image
        val imgB64 = msg.generatedImageB64
        if (!imgB64.isNullOrBlank()) {
            val bmp = runCatching {
                val bytes = Base64.decode(imgB64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) {
                b.ivGeneratedImage.visibility = View.VISIBLE
                b.ivGeneratedImage.setImageBitmap(bmp)
                b.ivGeneratedImage.setOnClickListener { v -> showBitmapZoomDialog(v.context, bmp) }
            } else {
                b.ivGeneratedImage.visibility = View.GONE
            }
        } else {
            b.ivGeneratedImage.visibility = View.GONE
        }

        // Offline inline SVG diagram
        val inlineSvg = extractInlineSvg(msg.text)
        if (!inlineSvg.isNullOrBlank()) {
            b.ivInlineSvg.visibility = View.VISIBLE
            runCatching {
                val svgFile = File(ctx.cacheDir, "pezo_svg_${msg.id.hashCode()}.svg")
                svgFile.writeText(inlineSvg, Charsets.UTF_8)
                val req = ImageRequest.Builder(ctx)
                    .data(svgFile)
                    .target(b.ivInlineSvg)
                    .build()
                getSvgLoader(ctx).enqueue(req)
                b.ivInlineSvg.setOnClickListener { showSvgZoomDialog(ctx, svgFile) }
            }
        } else {
            b.ivInlineSvg.visibility = View.GONE
            b.ivInlineSvg.setOnClickListener(null)
        }

        // Interactive Doc Card for long structured reports
        val doc = msg.docArtifact ?: SessionArtifactStore.detectDocArtifact(msg.text)
        if (doc != null) {
            b.cardDocArtifact.visibility = View.VISIBLE
            b.cardDocArtifact.background = PezoThemeEngine.createRoundedBox(colors.surfaceElevated, colors.stroke, 14f, dp, 1.2f)
            b.tvDocCardTitle.text = doc.title
            b.tvDocCardTitle.setTextColor(colors.textPrimary)
            b.tvDocCardSnippet.text = doc.snippet
            b.tvDocCardSnippet.setTextColor(colors.textSecondary)
            b.btnOpenDocCard.setTextColor(colors.primary)
            val openDoc = View.OnClickListener {
                ArtifactViewerDialogs.showDocViewer(ctx, doc.title, doc.fullMarkdown, colors, onOpenLink)
            }
            b.cardDocArtifact.setOnClickListener(openDoc)
            b.btnOpenDocCard.setOnClickListener(openDoc)

            // Keep chat feed crisp: show short summary indicator instead of wall of text when Doc Card is shown
            b.tvAgentMessage.visibility = View.GONE
            b.llAgentExtraBlocks.removeAllViews()
            b.llAgentExtraBlocks.visibility = View.GONE
        } else {
            b.cardDocArtifact.visibility = View.GONE
            MarkdownBiDiRenderer.renderInto(
                primaryTextView = b.tvAgentMessage,
                extraContainer = b.llAgentExtraBlocks,
                markdown = msg.text,
                colors = colors.copy(fontScale = fontScale),
                onLinkClick = onOpenLink,
            )
        }

        // Interactive Code Diff Card (`<> N files changed`)
        if (msg.codeDiffs.isNotEmpty()) {
            val totalAdd = msg.codeDiffs.sumOf { it.addedLines }
            val totalRem = msg.codeDiffs.sumOf { it.removedLines }
            b.cardCodeDiff.visibility = View.VISIBLE
            b.cardCodeDiff.background = PezoThemeEngine.createRoundedBox(colors.surfaceElevated, colors.accent, 12f, dp, 1.2f)
            b.tvDiffCardTitle.text = if (msg.codeDiffs.size == 1) {
                "1 ملف معدّل • ${msg.codeDiffs[0].path.substringAfterLast('/')}"
            } else {
                "${msg.codeDiffs.size} ملفات معدّلة"
            }
            b.tvDiffCardTitle.setTextColor(colors.textPrimary)
            b.tvDiffAdded.text = "+$totalAdd"
            b.tvDiffRemoved.text = "-$totalRem"
            b.btnOpenDiffCard.setTextColor(colors.accent)
            val openDiff = View.OnClickListener {
                ArtifactViewerDialogs.showDiffViewer(ctx, msg.codeDiffs, colors, onRollbackFile)
            }
            b.cardCodeDiff.setOnClickListener(openDiff)
            b.btnOpenDiffCard.setOnClickListener(openDiff)
        } else {
            b.cardCodeDiff.visibility = View.GONE
        }

        // Consolidation card
        val cons = msg.consolidation
        if (cons != null && cons.processedStm > 0) {
            b.cardConsolidation.visibility = View.VISIBLE
            b.tvConsolidationSummary.text = "✦ تم الدمج والربط: ${cons.summary}"
            b.btnUndoConsolidation.isEnabled = !cons.undone
            b.btnUndoConsolidation.text = if (cons.undone) "تم التراجع" else "تراجع"
            b.btnUndoConsolidation.setOnClickListener {
                b.btnUndoConsolidation.isEnabled = false
                b.btnUndoConsolidation.text = "تم التراجع"
                onUndoConsolidation(cons.batchId)
            }
        } else {
            b.cardConsolidation.visibility = View.GONE
        }

        // Plan -> Tasks handoff
        val plan = msg.executablePlan
        if (!plan.isNullOrBlank()) {
            b.btnExecutePlanInTasks.visibility = View.VISIBLE
            b.btnExecutePlanInTasks.backgroundTintList = ColorStateList.valueOf(colors.primary)
            b.btnExecutePlanInTasks.setOnClickListener { onExecutePlanInTasks(plan) }
        } else {
            b.btnExecutePlanInTasks.visibility = View.GONE
        }

        // Agent interactive action bar (Copy / Regenerate / Play-Stop Audio)
        b.btnCopy.background = PezoThemeEngine.createCircleDrawable(colors.iconCircleBg)
        b.btnCopy.imageTintList = ColorStateList.valueOf(colors.textSecondary)
        val doCopy = View.OnClickListener { copyToClipboard(ctx, "رد بيزو", msg.text) }
        b.btnCopy.setOnClickListener(doCopy)
        b.btnCopyLabel.setTextColor(colors.textSecondary)
        b.btnCopyLabel.setOnClickListener(doCopy)

        b.btnRegenerate.background = PezoThemeEngine.createRoundedBox(colors.iconCircleBg, colors.stroke, 10f, dp, 0.8f)
        b.btnRegenerate.setTextColor(colors.textSecondary)
        b.btnRegenerate.setOnClickListener {
            val pos = holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: position
            onRegenerate(msg, pos)
        }

        val isLoadingAudio = msg.id == loadingMessageId
        val isSpeaking = msg.id == playingMessageId
        b.pbReadAloudLoading.visibility = if (isLoadingAudio) View.VISIBLE else View.GONE
        b.btnReadAloud.visibility = if (isLoadingAudio) View.GONE else View.VISIBLE
        b.btnReadAloud.background = PezoThemeEngine.createCircleDrawable(colors.iconCircleBg)
        b.btnReadAloud.setImageResource(if (isSpeaking) R.drawable.ic_stop else R.drawable.ic_volume_up)
        val audioTint = if (isSpeaking) Color.parseColor("#DC2626") else colors.accent
        b.btnReadAloud.imageTintList = ColorStateList.valueOf(audioTint)
        b.tvReadAloudLabel.setTextColor(audioTint)
        b.tvReadAloudLabel.text = if (isSpeaking) "إيقاف الصوت" else if (isLoadingAudio) "تجهيز…" else "تشغيل الصوت"
        val toggleAudio = View.OnClickListener { onReadAloud(msg) }
        b.btnReadAloud.setOnClickListener(toggleAudio)
        b.tvReadAloudLabel.setOnClickListener(toggleAudio)

        val approvalId = msg.pendingApprovalId
        if (approvalId != null) {
            b.btnApprove.visibility = View.VISIBLE
            b.btnReject.visibility = View.VISIBLE
            b.btnApprove.setOnClickListener { onApprove(approvalId) }
            b.btnReject.setOnClickListener { onReject(approvalId) }
        } else {
            b.btnApprove.visibility = View.GONE
            b.btnReject.visibility = View.GONE
        }
    }

    private fun copyToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "تم النسخ إلى الحافظة", Toast.LENGTH_SHORT).show()
    }

    private fun showBitmapZoomDialog(context: Context, bmp: Bitmap) {
        val iv = ImageView(context).apply {
            setImageBitmap(bmp)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(16, 16, 16, 16)
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("معاينة الصورة")
            .setView(iv)
            .setPositiveButton("حفظ PNG") { _, _ ->
                val baos = java.io.ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                val outcome = ArtifactExporter.exportToDownloads(
                    context = context,
                    baseName = "pezo_image",
                    extension = "png",
                    bytes = baos.toByteArray(),
                    mimeType = "image/png",
                )
                if (outcome.ok) {
                    Toast.makeText(context, "تم الحفظ في: ${outcome.displayPath}", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(context, "فشل الحفظ: ${outcome.error}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("مشاركة") { _, _ ->
                val baos = java.io.ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                val share = ArtifactExporter.buildShareIntent(
                    context = context,
                    baseName = "pezo_image",
                    extension = "png",
                    bytes = baos.toByteArray(),
                    mimeType = "image/png",
                )
                runCatching { context.startActivity(share) }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showSvgZoomDialog(context: Context, svgFile: File) {
        val iv = ImageView(context).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(16, 16, 16, 16)
            minimumHeight = 420
        }
        getSvgLoader(context).enqueue(ImageRequest.Builder(context).data(svgFile).target(iv).build())
        MaterialAlertDialogBuilder(context)
            .setTitle("معاينة الرسم التخطيطي (SVG)")
            .setView(iv)
            .setPositiveButton("حفظ SVG") { _, _ ->
                val bytes = runCatching { svgFile.readBytes() }.getOrDefault(ByteArray(0))
                val outcome = ArtifactExporter.exportToDownloads(
                    context = context,
                    baseName = "pezo_diagram",
                    extension = "svg",
                    bytes = bytes,
                    mimeType = "image/svg+xml",
                )
                if (outcome.ok) {
                    Toast.makeText(context, "تم الحفظ في: ${outcome.displayPath}", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(context, "فشل الحفظ: ${outcome.error}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("مشاركة") { _, _ ->
                val bytes = runCatching { svgFile.readBytes() }.getOrDefault(ByteArray(0))
                val share = ArtifactExporter.buildShareIntent(
                    context = context,
                    baseName = "pezo_diagram",
                    extension = "svg",
                    bytes = bytes,
                    mimeType = "image/svg+xml",
                )
                runCatching { context.startActivity(share) }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun renderThinkingExpanded(b: ItemChatMessageBinding, expanded: Boolean) {
        b.tvThinkingBody.visibility = if (expanded) View.VISIBLE else View.GONE
        b.tvThinkingHeader.text = if (expanded) {
            "سلسلة التفكير… (اضغط للطي)"
        } else {
            "سلسلة التفكير… (اضغط للتوسيع)"
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemChatMessageBinding) : RecyclerView.ViewHolder(binding.root)
}
