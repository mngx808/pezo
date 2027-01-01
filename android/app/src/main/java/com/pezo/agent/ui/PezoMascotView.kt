package com.pezo.agent.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Interactive Pezo Mascot drawn natively on Canvas:
 * - Signature smooth rounded head + ear pods + visor
 * - Left eye: 6-sided purple hexagon
 * - Right eye: 5-sided blue pentagon
 * - Reacts visually to IDLE, THINKING, SPEAKING, and ERROR states + playful tap bounce.
 */
class PezoMascotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class MascotState {
        IDLE,
        THINKING,
        SPEAKING,
        ERROR,
    }

    var state: MascotState = MascotState.IDLE
        private set

    private var accentColor: Int = Color.parseColor("#0D9488")
    private var pulsePhase: Float = 0f
    private var isLightBackdrop: Boolean = true
    private var animatorActive: Boolean = false

    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val earPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val visorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val visorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val eyeHexPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val eyePentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val eyeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val mouthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cheekPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val tempRect = RectF()
    private val tempPath = Path()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!animatorActive || !isAttachedToWindow) return
            pulsePhase = (pulsePhase + 0.14f) % (Math.PI.toFloat() * 2f)
            invalidate()
            if (state == MascotState.THINKING || state == MascotState.SPEAKING) {
                postDelayed(this, 60L)
            } else {
                animatorActive = false
            }
        }
    }

    init {
        isClickable = true
        setOnClickListener {
            playBounce()
        }
    }

    fun setState(newState: MascotState) {
        if (state == newState) return
        state = newState
        if (newState == MascotState.THINKING || newState == MascotState.SPEAKING) {
            if (isAttachedToWindow && !animatorActive) {
                animatorActive = true
                postDelayed(tickRunnable, 60L)
            }
        } else {
            animatorActive = false
            removeCallbacks(tickRunnable)
            pulsePhase = 0f
        }
        invalidate()
    }

    fun setAccentColor(color: Int) {
        accentColor = color
        invalidate()
    }

    fun setLightBackdrop(light: Boolean) {
        isLightBackdrop = light
        invalidate()
    }

    private fun playBounce() {
        runCatching {
            animate().scaleX(1.12f).scaleY(0.92f).setDuration(90L).withEndAction {
                animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
            }.start()
        }
    }

    override fun onDetachedFromWindow() {
        animatorActive = false
        removeCallbacks(tickRunnable)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat().coerceAtLeast(1f)
        val cx = width / 2f
        val cy = height / 2f
        val s = size / 64f

        // Circular halo backdrop adapting to light/dark themes
        ringPaint.color = when (state) {
            MascotState.ERROR -> Color.argb(48, 239, 68, 68)
            MascotState.THINKING -> Color.argb(42, 245, 158, 11)
            MascotState.SPEAKING -> Color.argb(42, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            MascotState.IDLE -> if (isLightBackdrop) Color.parseColor("#E6EEF8") else Color.parseColor("#141926")
        }
        canvas.drawCircle(cx, cy, 30f * s, ringPaint)

        val ox = cx - 32f * s
        val oy = cy - 32f * s + (if (state == MascotState.THINKING) sin(pulsePhase) * 1.4f * s else 0f)

        // Ear pods
        earPaint.color = if (isLightBackdrop) Color.parseColor("#CBD5E1") else Color.parseColor("#CFE6EC")
        tempRect.set(ox + 4f * s, oy + 27f * s, ox + 12f * s, oy + 38f * s)
        canvas.drawRoundRect(tempRect, 3.2f * s, 3.2f * s, earPaint)
        tempRect.set(ox + 52f * s, oy + 27f * s, ox + 60f * s, oy + 38f * s)
        canvas.drawRoundRect(tempRect, 3.2f * s, 3.2f * s, earPaint)

        // Smooth rounded head
        headPaint.color = if (isLightBackdrop) Color.parseColor("#FFFFFF") else Color.parseColor("#F0FAFC")
        tempRect.set(ox + 11f * s, oy + 11f * s, ox + 53f * s, oy + 51f * s)
        canvas.drawRoundRect(tempRect, 18f * s, 18f * s, headPaint)
        visorStrokePaint.strokeWidth = 1.4f * s
        visorStrokePaint.color = if (isLightBackdrop) Color.parseColor("#CBD5E1") else Color.parseColor("#9CC5CF")
        canvas.drawRoundRect(tempRect, 18f * s, 18f * s, visorStrokePaint)

        // Visor frame
        visorPaint.color = if (isLightBackdrop) Color.parseColor("#F1F5F9") else Color.parseColor("#E2F4F8")
        tempRect.set(ox + 15f * s, oy + 19f * s, ox + 49f * s, oy + 43f * s)
        canvas.drawRoundRect(tempRect, 11f * s, 11f * s, visorPaint)
        canvas.drawRoundRect(tempRect, 11f * s, 11f * s, visorStrokePaint)

        val eyeShiftX = if (state == MascotState.THINKING) sin(pulsePhase) * 1.3f * s else 0f
        val eyeScaleY = if (state == MascotState.ERROR) 0.72f else 1f
        val eyeRadius = 5.8f * s

        // LEFT EYE: 6-sided purple hexagon
        eyeHexPaint.color = if (state == MascotState.ERROR) Color.parseColor("#DC2626") else Color.parseColor("#9333EA")
        eyeStrokePaint.color = if (state == MascotState.ERROR) Color.parseColor("#FCA5A5") else Color.parseColor("#C084FC")
        eyeStrokePaint.strokeWidth = 1.3f * s
        drawPolygon(canvas, ox + 23.5f * s + eyeShiftX, oy + 30.3f * s, eyeRadius, eyeRadius * eyeScaleY, 6, -90.0)
        canvas.drawPath(tempPath, eyeHexPaint)
        canvas.drawPath(tempPath, eyeStrokePaint)
        pupilPaint.color = if (state == MascotState.ERROR) Color.parseColor("#FEE2E2") else Color.parseColor("#E9D5FF")
        canvas.drawCircle(ox + 23.5f * s + eyeShiftX, oy + 30.3f * s, 1.55f * s, pupilPaint)

        // RIGHT EYE: 5-sided blue pentagon
        eyePentPaint.color = if (state == MascotState.ERROR) Color.parseColor("#EF4444") else Color.parseColor("#2563EB")
        eyeStrokePaint.color = if (state == MascotState.ERROR) Color.parseColor("#FCA5A5") else Color.parseColor("#38BDF8")
        drawPolygon(canvas, ox + 40.5f * s + eyeShiftX, oy + 30.3f * s, eyeRadius, eyeRadius * eyeScaleY, 5, -90.0)
        canvas.drawPath(tempPath, eyePentPaint)
        canvas.drawPath(tempPath, eyeStrokePaint)
        pupilPaint.color = if (state == MascotState.ERROR) Color.parseColor("#FEE2E2") else Color.parseColor("#BAE6FD")
        canvas.drawCircle(ox + 40.5f * s + eyeShiftX, oy + 30.3f * s, 1.55f * s, pupilPaint)

        // Soft cheeks
        cheekPaint.color = if (state == MascotState.ERROR) Color.argb(120, 248, 113, 113) else Color.argb(140, 147, 197, 253)
        tempRect.set(ox + 17f * s, oy + 36.8f * s, ox + 22f * s, oy + 39.4f * s)
        canvas.drawOval(tempRect, cheekPaint)
        tempRect.set(ox + 42f * s, oy + 36.8f * s, ox + 47f * s, oy + 39.4f * s)
        canvas.drawOval(tempRect, cheekPaint)

        // Reactive mouth expression
        mouthPaint.strokeWidth = 2.0f * s
        mouthPaint.color = when (state) {
            MascotState.ERROR -> Color.parseColor("#EF4444")
            MascotState.THINKING -> Color.parseColor("#D97706")
            else -> accentColor
        }
        tempPath.reset()
        when (state) {
            MascotState.IDLE -> {
                tempPath.moveTo(ox + 28.2f * s, oy + 37.6f * s)
                tempPath.quadTo(ox + 32f * s, oy + 41.2f * s, ox + 35.8f * s, oy + 37.6f * s)
                canvas.drawPath(tempPath, mouthPaint)
            }
            MascotState.THINKING -> {
                tempPath.moveTo(ox + 28.5f * s, oy + 38.6f * s)
                tempPath.lineTo(ox + 35.5f * s, oy + 38.6f * s)
                canvas.drawPath(tempPath, mouthPaint)
            }
            MascotState.SPEAKING -> {
                val h = 1.6f + kotlin.math.abs(sin(pulsePhase * 2f)) * 2.2f
                tempRect.set(ox + 29f * s, oy + (38.8f - h) * s, ox + 35f * s, oy + (38.8f + h) * s)
                canvas.drawOval(tempRect, mouthPaint)
            }
            MascotState.ERROR -> {
                tempPath.moveTo(ox + 28.2f * s, oy + 40.3f * s)
                tempPath.quadTo(ox + 32f * s, oy + 36.8f * s, ox + 35.8f * s, oy + 40.3f * s)
                canvas.drawPath(tempPath, mouthPaint)
            }
        }
    }

    private fun drawPolygon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
        sides: Int,
        startAngleDeg: Double,
    ) {
        tempPath.reset()
        for (i in 0 until sides) {
            val angle = Math.toRadians(startAngleDeg + (360.0 / sides) * i)
            val x = cx + (rx * cos(angle)).toFloat()
            val y = cy + (ry * sin(angle)).toFloat()
            if (i == 0) tempPath.moveTo(x, y) else tempPath.lineTo(x, y)
        }
        tempPath.close()
    }
}
