package com.pezo.agent.ui

import android.app.Activity
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.max

/**
 * Enforces consistent edge-to-edge WindowInsets across Android 8–15 so no toolbar ever
 * overlaps the status bar / display cutout and no button or chat input is ever trapped
 * behind the Android navigation bar or soft keyboard.
 */
fun Activity.applySafeSystemBarInsets(
    topBar: View,
    bottomBar: View,
    drawerPanel: View? = null,
) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    val baseTopPadding = topBar.paddingTop
    val baseBottomPadding = bottomBar.paddingBottom
    val baseLeftTop = topBar.paddingLeft
    val baseRightTop = topBar.paddingRight
    val baseLeftBottom = bottomBar.paddingLeft
    val baseRightBottom = bottomBar.paddingRight
    val baseDrawerTop = drawerPanel?.paddingTop ?: 0
    val baseDrawerBottom = drawerPanel?.paddingBottom ?: 0

    val root = window.decorView.findViewById<View>(android.R.id.content)
    ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
        val sysBars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
        )
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        val bottomInset = max(sysBars.bottom, ime.bottom)

        topBar.setPadding(
            baseLeftTop + sysBars.left,
            baseTopPadding + sysBars.top,
            baseRightTop + sysBars.right,
            topBar.paddingBottom,
        )
        bottomBar.setPadding(
            baseLeftBottom + sysBars.left,
            bottomBar.paddingTop,
            baseRightBottom + sysBars.right,
            baseBottomPadding + bottomInset,
        )
        drawerPanel?.setPadding(
            drawerPanel.paddingLeft,
            baseDrawerTop + sysBars.top,
            drawerPanel.paddingRight,
            baseDrawerBottom + sysBars.bottom,
        )
        insets
    }
    ViewCompat.requestApplyInsets(root)
}
