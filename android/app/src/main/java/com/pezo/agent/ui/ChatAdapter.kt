package com.pezo.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.pezo.agent.databinding.ItemChatMessageBinding

data class ChatMessageItem(
    val id: String,
    val sender: String,
    val text: String,
    val isAgent: Boolean,
    val thinking: String? = null,
    val modelMeta: String? = null,
    val pendingApprovalId: String? = null,
    var thinkingExpanded: Boolean = false,
)

class ChatAdapter(
    private val onReadAloud: (ChatMessageItem) -> Unit,
    private val onApprove: (String) -> Unit,
    private val onReject: (String) -> Unit,
) : RecyclerView.Adapter<ChatAdapter.Holder>() {

    private val items = ArrayList<ChatMessageItem>()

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

        if (!msg.isAgent) {
            b.userBubble.visibility = View.VISIBLE
            b.agentBubble.visibility = View.GONE
            b.tvUserMessage.text = msg.text
            return
        }

        b.userBubble.visibility = View.GONE
        b.agentBubble.visibility = View.VISIBLE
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

        b.btnCopy.setOnClickListener { v ->
            val cm = v.context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Pezo reply", msg.text))
            Toast.makeText(v.context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }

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
