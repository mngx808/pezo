package com.pezo.agent.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import androidx.annotation.DrawableRes
import com.pezo.agent.R

object McpIconResolver {

    @DrawableRes
    fun resolveIcon(icon: String, category: String): Int {
        val key = icon.trim().lowercase().ifEmpty { category.trim().lowercase() }
        return when (key) {
            "design", "canvas", "figma" -> R.drawable.ic_cat_design
            "developer", "code", "git", "github" -> R.drawable.ic_cat_code
            "storage", "files", "filesystem", "drive" -> R.drawable.ic_cat_storage
            "web", "browser", "search" -> R.drawable.ic_cat_web
            "communication", "chat", "telegram", "slack", "email" -> R.drawable.ic_cat_chat
            "productivity", "notes", "calendar", "docs" -> R.drawable.ic_cat_productivity
            "database", "db", "sql" -> R.drawable.ic_cat_db
            "ai", "ml", "llm", "brain" -> R.drawable.ic_cat_ai
            "media", "video", "audio", "youtube", "music" -> R.drawable.ic_cat_media
            "finance", "payments", "crypto", "stripe" -> R.drawable.ic_cat_finance
            else -> when (category.trim().lowercase()) {
                "design" -> R.drawable.ic_cat_design
                "storage" -> R.drawable.ic_cat_storage
                "web" -> R.drawable.ic_cat_web
                "communication" -> R.drawable.ic_cat_chat
                "productivity" -> R.drawable.ic_cat_productivity
                "database" -> R.drawable.ic_cat_db
                "ai" -> R.drawable.ic_cat_ai
                "media" -> R.drawable.ic_cat_media
                "finance" -> R.drawable.ic_cat_finance
                else -> R.drawable.ic_cat_code
            }
        }
    }

    fun parseAccentColor(hex: String?): Int {
        if (hex.isNullOrBlank()) return 0xFF2563EB.toInt()
        return runCatching { Color.parseColor(hex.trim()) }.getOrDefault(0xFF2563EB.toInt())
    }

    fun createCircleBadge(accentHex: String?): GradientDrawable {
        val base = parseAccentColor(accentHex)
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(base)
        }
    }

    fun transportLabel(transport: String): String {
        val t = transport.trim().lowercase()
        return if (t == "streamable_http" || t == "http" || t == "sse" || t == "remote") {
            "Remote HTTP"
        } else {
            "Local Sandbox"
        }
    }

    fun authBadgeColor(authBadge: String): Int {
        val b = authBadge.trim().lowercase()
        return when {
            b.contains("no auth") || b == "none" -> 0xFF34D399.toInt()
            b.contains("oauth") -> 0xFF38BDF8.toInt()
            else -> 0xFFFBBF24.toInt()
        }
    }
}
