package com.pezo.agent.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.pezo.agent.api.McpServerItem
import com.pezo.agent.databinding.ItemMcpServerBinding

class McpCatalogAdapter(
    private val onToggle: (McpServerItem, Boolean, (Boolean) -> Unit) -> Unit,
) : RecyclerView.Adapter<McpCatalogAdapter.Holder>() {

    private var items: List<McpServerItem> = emptyList()

    fun submitList(list: List<McpServerItem>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemMcpServerBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.binding.tvMcpTitle.text = item.title
        holder.binding.tvMcpMeta.text = "${item.id} • ${item.transport} • ${item.category}"
        holder.binding.tvMcpDesc.text = item.description

        holder.binding.swMcpEnabled.setOnCheckedChangeListener(null)
        holder.binding.swMcpEnabled.isChecked = item.enabled
        holder.binding.swMcpEnabled.setOnCheckedChangeListener { btn, checked ->
            btn.isEnabled = false
            onToggle(item, checked) { ok ->
                btn.isEnabled = true
                if (!ok) {
                    btn.setOnCheckedChangeListener(null)
                    btn.isChecked = !checked
                }
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemMcpServerBinding) : RecyclerView.ViewHolder(binding.root)
}
