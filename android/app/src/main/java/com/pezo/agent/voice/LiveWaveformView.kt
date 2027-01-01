package com.pezo.agent.voice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Compact 24-bar animated live waveform renderer matching Pezo's Obsidian palette:
 * teal (`#2DD4BF`) while actively recording/dictating, gold (`#F5B841`) while paused.
 */
class LiveWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val BAR_COUNT = 24
        private const val MIN_LEVEL = 0.12f
        private const val COLOR_ACTIVE = 0xFF2DD4BF.toInt()
        private const val COLOR_PAUSED = 0xFFF5B841.toInt()
    }

    private val targets = FloatArray(BAR_COUNT) { MIN_LEVEL }
    private val displayed = FloatArray(BAR_COUNT) { MIN_LEVEL }
    private var paused: Boolean = false
    private val barRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_ACTIVE
        style = Paint.Style.FILL
    }

    fun pushAmplitude(amp: Float) {
        val clamped = amp.coerceIn(0.06f, 1f)
        for (i in 0 until BAR_COUNT - 1) {
            targets[i] = targets[i + 1]
        }
        targets[BAR_COUNT - 1] = clamped
        postInvalidateOnAnimation()
    }

    fun setPaused(isPaused: Boolean) {
        paused = isPaused
        paint.color = if (isPaused) COLOR_PAUSED else COLOR_ACTIVE
        invalidate()
    }

    fun reset() {
        paused = false
        paint.color = COLOR_ACTIVE
        for (i in 0 until BAR_COUNT) {
            targets[i] = MIN_LEVEL
            displayed[i] = MIN_LEVEL
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val step = w / BAR_COUNT
        val barWidth = (step * 0.56f).coerceAtLeast(2f)
        val radius = barWidth / 2f
        val maxH = (h - 2f).coerceAtLeast(4f)
        val centerY = h / 2f
        var needsNextFrame = false

        for (i in 0 until BAR_COUNT) {
            val target = if (paused) displayed[i].coerceAtLeast(MIN_LEVEL) else targets[i]
            val cur = displayed[i]
            val next = cur + (target - cur) * 0.35f
            displayed[i] = next
            if (!paused && kotlin.math.abs(target - next) > 0.015f) {
                needsNextFrame = true
            }

            val barH = (maxH * next.coerceIn(MIN_LEVEL, 1f)).coerceAtLeast(barWidth)
            val left = i * step + (step - barWidth) / 2f
            val top = centerY - barH / 2f
            barRect.set(left, top, left + barWidth, top + barH)
            canvas.drawRoundRect(barRect, radius, radius, paint)
        }

        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }
}
