package com.pezo.agent.ui

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.widget.ImageViewCompat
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
        val b = holder.binding
        val dp = b.root.resources.displayMetrics.density

        LogoImageLoader.loadInto(
            context = b.root.context,
            url = item.logoUrl,
            imageView = b.ivMcpIcon,
            onLoaded = {
                b.iconBadgeBg.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 13 * dp
                    setColor(0xFF1A2033.toInt())
                    setStroke((1.2f * dp).toInt(), McpIconResolver.parseAccentColor(item.accentColor))
                }
            },
            onFallback = {
                b.iconBadgeBg.background = McpIconResolver.createCircleBadge(item.accentColor)
                b.ivMcpIcon.setImageResource(McpIconResolver.resolveIcon(item.icon, item.category))
                ImageViewCompat.setImageTintList(b.ivMcpIcon, ColorStateList.valueOf(0xFFFFFFFF.toInt()))
            },
        )

        b.tvMcpTitle.text = item.title
        b.tvMcpDesc.text = item.description

        val transportLabel = McpIconResolver.transportLabel(item.transport)
        b.tvTransportBadge.text = if (transportLabel == "Remote HTTP") "سحابي HTTP" else "محلي STDIO"
        b.tvTransportBadge.setTextColor(
            if (transportLabel == "Remote HTTP") 0xFF2DD4BF.toInt() else 0xFFA78BFA.toInt(),
        )

        val honesty = McpAuthDialogHelper.classify(item)
        b.tvAuthBadge.text = McpAuthDialogHelper.badgeText(item)
        b.tvAuthBadge.setTextColor(McpAuthDialogHelper.badgeColor(item))

        b.swMcpEnabled.setOnCheckedChangeListener(null)
        if (honesty == McpAuthDialogHelper.HonestyState.OAUTH_UNCONFIGURED) {
            b.swMcpEnabled.isChecked = false
            b.swMcpEnabled.isEnabled = false
            b.swMcpEnabled.alpha = 0.45f
        } else {
            b.swMcpEnabled.isEnabled = true
            b.swMcpEnabled.alpha = 1f
            b.swMcpEnabled.isChecked = item.enabled
            b.swMcpEnabled.setOnCheckedChangeListener { btn, checked ->
                if (checked && honesty == McpAuthDialogHelper.HonestyState.NEEDS_TOKEN) {
                    // Revert visually immediately until token passes real HTTP check inside dialog
                    btn.setOnCheckedChangeListener(null)
                    btn.isChecked = false
                    onToggle(item, true) { _ ->
                        notifyItemChanged(holder.bindingAdapterPosition)
                    }
                    return@setOnCheckedChangeListener
                }
                btn.isEnabled = false
                onToggle(item, checked) { ok ->
                    btn.isEnabled = true
                    if (!ok) {
                        btn.setOnCheckedChangeListener(null)
                        btn.isChecked = !checked
                        notifyItemChanged(holder.bindingAdapterPosition)
                    }
                }
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemMcpServerBinding) : RecyclerView.ViewHolder(binding.root)
}
