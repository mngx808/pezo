package com.pezo.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
)

class ChatAdapter(
    private val onReadAloud: (ChatMessageItem) -> Unit,
    private val onApprove: (String) -> Unit,
    private val onReject: (String) -> Unit,
    private val onUndoConsolidation: (String) -> Unit = {},
    private val onExecutePlanInTasks: (String) -> Unit = {},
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
    private var svgImageLoader: ImageLoader? = null

    fun setFontScale(scale: Float) {
        val clamped = scale.coerceIn(0.8f, 1.4f)
        if (kotlin.math.abs(fontScale - clamped) > 0.01f) {
            fontScale = clamped
            notifyDataSetChanged()
        }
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
        val dp = b.root.resources.displayMetrics.density

        if (!msg.isAgent) {
            b.userBubble.visibility = View.VISIBLE
            b.agentBubble.visibility = View.GONE
            b.tvUserMessage.text = msg.text
            b.tvUserMessage.textSize = 15f * fontScale

            if (msg.attachments.isNotEmpty()) {
                b.llUserAttachments.visibility = View.VISIBLE
                b.llUserAttachments.removeAllViews()
                for (att in msg.attachments) {
                    val chip = TextView(b.root.context).apply {
                        text = "📎 $att"
                        setTextColor(0xFF2DD4BF.toInt())
                        textSize = 11f
                        setBackgroundResource(R.drawable.bg_pill_teal)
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
        b.agentBubble.visibility = View.VISIBLE
        b.ivAgentAvatar.setImageResource(msg.mode.avatarRes)
        b.tvAgentLabel.text = msg.sender
        b.tvAgentMessage.text = msg.text
        b.tvAgentMessage.textSize = 15f * fontScale
        b.tvModelMeta.text = msg.modelMeta.orEmpty()
        b.tvModelMeta.visibility = if (msg.modelMeta.isNullOrBlank()) View.GONE else View.VISIBLE

        val thinking = msg.thinking?.trim()
        if (!thinking.isNullOrEmpty()) {
            b.thinkingCard.visibility = View.VISIBLE
            b.tvThinkingBody.text = thinking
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
                val isLearned = tool.contains("Learn", ignoreCase = true) || tool.contains("Memory", ignoreCase = true) || tool.contains("STM", ignoreCase = true)
                val badge = TextView(b.root.context).apply {
                    text = "$tool ✓"
                    setTextColor(if (isLearned) 0xFFF5B841.toInt() else 0xFF2DD4BF.toInt())
                    textSize = 10.5f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setBackgroundResource(if (isLearned) R.drawable.bg_pill_gold else R.drawable.bg_pill_teal)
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

        // Raster image (tap-to-zoom & save)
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

        // Offline inline ```svg``` diagram/UI preview rendered natively via Coil + SvgDecoder
        val inlineSvg = extractInlineSvg(msg.text)
        if (!inlineSvg.isNullOrBlank()) {
            b.ivInlineSvg.visibility = View.VISIBLE
            val ctx = b.root.context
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

        // Compact STM→LTM Consolidated & Linked card with Undo
        val cons = msg.consolidation
        if (cons != null && cons.processedStm > 0) {
            b.cardConsolidation.visibility = View.VISIBLE
            b.tvConsolidationSummary.text = "✦ Consolidated & Linked: ${cons.summary}"
            b.btnUndoConsolidation.isEnabled = !cons.undone
            b.btnUndoConsolidation.text = if (cons.undone) "Undone" else "Undo"
            b.btnUndoConsolidation.setOnClickListener {
                b.btnUndoConsolidation.isEnabled = false
                b.btnUndoConsolidation.text = "Undone"
                onUndoConsolidation(cons.batchId)
            }
        } else {
            b.cardConsolidation.visibility = View.GONE
        }

        // Plan → Tasks 1-tap Handoff button
        val plan = msg.executablePlan
        if (!plan.isNullOrBlank()) {
            b.btnExecutePlanInTasks.visibility = View.VISIBLE
            b.btnExecutePlanInTasks.setOnClickListener { onExecutePlanInTasks(plan) }
        } else {
            b.btnExecutePlanInTasks.visibility = View.GONE
        }

        b.btnCopy.setOnClickListener { v ->
            val cm = v.context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Pezo reply", msg.text))
            Toast.makeText(v.context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }

        val isLoadingAudio = msg.id == loadingMessageId
        val isSpeaking = msg.id == playingMessageId
        b.pbReadAloudLoading.visibility = if (isLoadingAudio) View.VISIBLE else View.GONE
        b.btnReadAloud.visibility = if (isLoadingAudio) View.GONE else View.VISIBLE
        b.btnReadAloud.setImageResource(if (isSpeaking) R.drawable.ic_stop else R.drawable.ic_volume_up)
        b.btnReadAloud.imageTintList = ColorStateList.valueOf(
            if (isSpeaking) 0xFFF87171.toInt() else 0xFF2DD4BF.toInt(),
        )
        b.btnReadAloud.setOnClickListener { onReadAloud(msg) }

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

    private fun showBitmapZoomDialog(context: Context, bmp: Bitmap) {
        val iv = ImageView(context).apply {
            setImageBitmap(bmp)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(16, 16, 16, 16)
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("Image Preview")
            .setView(iv)
            .setPositiveButton("Save PNG") { _, _ ->
                runCatching {
                    val out = File(context.getExternalFilesDir(null) ?: context.filesDir, "pezo_img_${System.currentTimeMillis()}.png")
                    FileOutputStream(out).use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 100, fos) }
                    Toast.makeText(context, "Saved: ${out.name}", Toast.LENGTH_LONG).show()
                }.onFailure {
                    Toast.makeText(context, "Save failed: ${it.message}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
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
            .setTitle("SVG Diagram Preview (Offline)")
            .setView(iv)
            .setPositiveButton("Save SVG") { _, _ ->
                runCatching {
                    val dest = File(context.getExternalFilesDir(null) ?: context.filesDir, "pezo_diagram_${System.currentTimeMillis()}.svg")
                    svgFile.copyTo(dest, overwrite = true)
                    Toast.makeText(context, "Saved: ${dest.name}", Toast.LENGTH_LONG).show()
                }.onFailure {
                    Toast.makeText(context, "Save failed: ${it.message}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun renderThinkingExpanded(b: ItemChatMessageBinding, expanded: Boolean) {
        b.tvThinkingBody.visibility = if (expanded) View.VISIBLE else View.GONE
        b.tvThinkingHeader.text = if (expanded) {
            "Thinking… (tap to collapse)"
        } else {
            "Thinking… (tap to expand)"
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemChatMessageBinding) : RecyclerView.ViewHolder(binding.root)
}
