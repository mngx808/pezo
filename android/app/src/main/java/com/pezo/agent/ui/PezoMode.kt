package com.pezo.agent.ui

import androidx.annotation.DrawableRes
import com.pezo.agent.R

/**
 * Dynamic Pezo persona modes — each mode updates Pezo's antenna-free mascot expression
 * (always keeping Purple Hexagon Left Eye & Blue Pentagon Right Eye) and system prompt focus.
 */
enum class PezoMode(
    val id: String,
    val label: String,
    val arLabel: String,
    @DrawableRes val avatarRes: Int,
    val accentHex: String,
) {
    CHAT("chat", "Chat", "عادي", R.drawable.ic_pezo_chat, "#2DD4BF"),
    THINKING("thinking", "Thinking", "تفكير", R.drawable.ic_pezo_thinking, "#F5B841"),
    STUDY("study", "Study", "دراسة", R.drawable.ic_pezo_study, "#38BDF8"),
    WORK("work", "Work", "شغل", R.drawable.ic_pezo_work, "#7C6AFF"),
    CREATIVE("creative", "Creative", "إبداع", R.drawable.ic_pezo_creative, "#EC4899");

    companion object {
        fun fromId(raw: String?): PezoMode =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: CHAT
    }
}
