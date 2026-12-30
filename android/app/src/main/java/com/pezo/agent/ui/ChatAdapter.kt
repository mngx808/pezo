package com.pezo.agent.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.pezo.agent.databinding.ItemChatMessageBinding

data class ChatMessageItem(
    val id: String,
    val sender: String,
    val text: String,
    val isAgent: Boolean,
    val pendingApprovalId: String? = null,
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
        holder.binding.tvSender.text = msg.sender
        holder.binding.tvMessage.text = msg.text

        val showActions = msg.isAgent || msg.pendingApprovalId != null
        holder.binding.rowActions.visibility = if (showActions) View.VISIBLE else View.GONE

        holder.binding.btnReadAloud.visibility = if (msg.isAgent) View.VISIBLE else View.GONE
        holder.binding.btnReadAloud.setOnClickListener { onReadAloud(msg) }

        val approvalId = msg.pendingApprovalId
        if (approvalId != null) {
            holder.binding.btnApprove.visibility = View.VISIBLE
            holder.binding.btnReject.visibility = View.VISIBLE
            holder.binding.btnApprove.setOnClickListener { onApprove(approvalId) }
            holder.binding.btnReject.setOnClickListener { onReject(approvalId) }
        } else {
            holder.binding.btnApprove.visibility = View.GONE
            holder.binding.btnReject.visibility = View.GONE
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemChatMessageBinding) : RecyclerView.ViewHolder(binding.root)
}
