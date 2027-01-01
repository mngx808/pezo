package com.pezo.agent.ui

import androidx.annotation.DrawableRes
import com.pezo.agent.R

/**
 * Pezo v0.7 4-Mode Switcher (ordered RTL Right → Left):
 * 1) الدردشة (chat)   — Fast everyday chat + Layer-1 app control
 * 2) التعلم (learn)   — Agent Self-Learning mode (captures STM, distills rules & skills)
 * 3) التخطيط (plan)   — High thinking + Skills + strictly READ-ONLY tools + 1-tap Execute in Tasks
 * 4) المهام (tasks)   — Full execution (patch/write, shell, SSH, CLI bridge, browser, MCP, GitHub PR)
 */
enum class PezoMode(
    val id: String,
    val label: String,
    val arLabel: String,
    @DrawableRes val avatarRes: Int,
    val accentHex: String,
) {
    CHAT("chat", "Chat", "الدردشة", R.drawable.ic_pezo_chat, "#2DD4BF"),
    LEARN("learn", "Learn", "التعلم", R.drawable.ic_pezo_study, "#38BDF8"),
    PLAN("plan", "Plan", "التخطيط", R.drawable.ic_pezo_thinking, "#F5B841"),
    TASKS("tasks", "Tasks", "المهام", R.drawable.ic_pezo_work, "#7C6AFF");

    companion object {
        fun fromId(raw: String?): PezoMode = when (raw?.trim()?.lowercase()) {
            "learn", "learning" -> LEARN
            "plan", "planning", "thinking", "study" -> PLAN
            "tasks", "task", "work", "creative" -> TASKS
            else -> CHAT
        }
    }
}
