package com.pezo.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.pezo.agent.R
import com.pezo.agent.databinding.ItemChatMessageBinding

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
)

class ChatAdapter(
    private val onReadAloud: (ChatMessageItem) -> Unit,
    private val onApprove: (String) -> Unit,
    private val onReject: (String) -> Unit,
) : RecyclerView.Adapter<ChatAdapter.Holder>() {

    private val items = ArrayList<ChatMessageItem>()
    private var playingMessageId: String? = null

    fun setPlayingMessageId(id: String?) {
        if (playingMessageId == id) return
        val prev = playingMessageId
        playingMessageId = id
        items.forEachIndexed { idx, item ->
            if (item.id == prev || item.id == id) {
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
                val isLearned = tool.contains("Learn", ignoreCase = true) || tool.contains("Memory", ignoreCase = true)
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

        val imgB64 = msg.generatedImageB64
        if (!imgB64.isNullOrBlank()) {
            val bmp = runCatching {
                val bytes = Base64.decode(imgB64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) {
                b.ivGeneratedImage.visibility = View.VISIBLE
                b.ivGeneratedImage.setImageBitmap(bmp)
            } else {
                b.ivGeneratedImage.visibility = View.GONE
            }
        } else {
            b.ivGeneratedImage.visibility = View.GONE
        }

        b.btnCopy.setOnClickListener { v ->
            val cm = v.context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Pezo reply", msg.text))
            Toast.makeText(v.context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }

        val isSpeaking = msg.id == playingMessageId
        b.btnReadAloud.setImageResource(if (isSpeaking) R.drawable.ic_stop else R.drawable.ic_volume_up)
        b.btnReadAloud.imageTintList = android.content.res.ColorStateList.valueOf(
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
