package com.pezo.agent.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.pezo.agent.api.MemoryNodeItem
import com.pezo.agent.api.SynapseItem
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Interactive native Canvas neural network visualizer for Pezo's `pezo_brain.db`.
 * Renders glowing obsidian memory nodes connected by weighted synapses with tap-to-inspect.
 */
class NeuralGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var nodes: List<MemoryNodeItem> = emptyList()
    private var synapses: List<SynapseItem> = emptyList()
    private val positions = LinkedHashMap<String, PointF>()
    private var selectedNodeId: String? = null
    private var onNodeSelected: ((MemoryNodeItem) -> Unit)? = null

    private val dp = resources.displayMetrics.density

    private val bgGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x167C6AFF
        strokeWidth = 1f * dp
        style = Paint.Style.STROKE
    }

    private val synapseGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val synapseLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val weightPillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDD12141D.toInt()
        style = Paint.Style.FILL
    }

    private val weightPillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x882DD4BF.toInt()
        strokeWidth = 1f * dp
        style = Paint.Style.STROKE
    }

    private val weightTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2DD4BF.toInt()
        textSize = 9.5f * dp
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private val nodeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val nodeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF12141D.toInt()
        style = Paint.Style.FILL
    }

    private val nodeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val nodeCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF8FAFC.toInt()
        textSize = 10.5f * dp
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9CA3B8.toInt()
        textSize = 13f * dp
        textAlign = Paint.Align.CENTER
    }

    fun setOnNodeSelectedListener(listener: (MemoryNodeItem) -> Unit) {
        onNodeSelected = listener
    }

    fun setGraph(nodes: List<MemoryNodeItem>, synapses: List<SynapseItem>) {
        this.nodes = nodes.take(14)
        this.synapses = synapses
        if (selectedNodeId == null && this.nodes.isNotEmpty()) {
            selectedNodeId = this.nodes.first().id
        }
        computePositions(width, height)
        invalidate()
    }

    fun selectNode(nodeId: String) {
        selectedNodeId = nodeId
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computePositions(w, h)
    }

    private fun computePositions(w: Int, h: Int) {
        positions.clear()
        if (w <= 0 || h <= 0 || nodes.isEmpty()) return

        val cx = w * 0.5f
        val cy = h * 0.48f
        val rx = (w * 0.37f).coerceAtLeast(60f * dp)
        val ry = (h * 0.33f).coerceAtLeast(48f * dp)

        // Most important / hub node in the center, remaining arranged in an organic dual ring
        val sorted = nodes.sortedByDescending { it.importance }
        positions[sorted[0].id] = PointF(cx, cy)

        val outer = sorted.drop(1)
        val count = outer.size
        for (i in outer.indices) {
            val angle = -PI / 2.0 + (2.0 * PI * i / count.coerceAtLeast(1))
            val radiusScale = if (count > 6 && i % 2 == 1) 0.78f else 1.0f
            val x = (cx + cos(angle).toFloat() * rx * radiusScale)
                .coerceIn(48f * dp, w - 48f * dp)
            val y = (cy + sin(angle).toFloat() * ry * radiusScale)
                .coerceIn(48f * dp, h - 42f * dp)
            positions[outer[i].id] = PointF(x, y)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Subtle neural radar rings
        val cx = w * 0.5f
        val cy = h * 0.48f
        val maxR = min(w, h) * 0.44f
        canvas.drawCircle(cx, cy, maxR * 0.45f, bgGridPaint)
        canvas.drawCircle(cx, cy, maxR * 0.85f, bgGridPaint)

        if (nodes.isEmpty()) {
            canvas.drawText(
                "No neural memories yet — chat with Pezo or tap +",
                cx,
                cy,
                emptyPaint,
            )
            return
        }

        if (positions.isEmpty()) {
            computePositions(width, height)
        }

        // Draw curved weighted synapses first
        val drawnPairs = HashSet<String>()
        val activeSynapses = synapses.filter {
            positions.containsKey(it.sourceId) && positions.containsKey(it.targetId)
        }

        val edgesToDraw = if (activeSynapses.isNotEmpty()) {
            activeSynapses.take(18)
        } else {
            // Visual hub links if nodes exist before explicit synapses are formed
            val hubId = nodes.maxByOrNull { it.importance }?.id
            if (hubId != null) {
                nodes.filter { it.id != hubId }.take(6).mapIndexed { idx, n ->
                    SynapseItem("virtual_$idx", hubId, n.id, "linked", 0.72)
                }
            } else {
                emptyList()
            }
        }

        val pillRect = RectF()
        for (syn in edgesToDraw) {
            val a = positions[syn.sourceId] ?: continue
            val b = positions[syn.targetId] ?: continue
            val key = if (syn.sourceId < syn.targetId) "${syn.sourceId}_${syn.targetId}" else "${syn.targetId}_${syn.sourceId}"
            if (!drawnPairs.add(key)) continue

            val highlight = syn.sourceId == selectedNodeId || syn.targetId == selectedNodeId
            val edgeColor = when {
                syn.weight >= 0.85 -> 0xFF2DD4BF.toInt()
                syn.weight >= 0.65 -> 0xFF7C6AFF.toInt()
                else -> 0xFFF5B841.toInt()
            }

            val midX = (a.x + b.x) * 0.5f
            val midY = (a.y + b.y) * 0.5f - 10f * dp
            val path = Path().apply {
                moveTo(a.x, a.y)
                quadTo(midX, midY, b.x, b.y)
            }

            synapseGlowPaint.color = (edgeColor and 0x00FFFFFF) or (if (highlight) 0x55000000 else 0x26000000)
            synapseGlowPaint.strokeWidth = (if (highlight) 6f else 4f) * dp
            canvas.drawPath(path, synapseGlowPaint)

            synapseLinePaint.color = (edgeColor and 0x00FFFFFF) or (if (highlight) 0xEE000000.toInt() else 0x88000000.toInt())
            synapseLinePaint.strokeWidth = (if (highlight) 2.2f else 1.4f) * dp
            canvas.drawPath(path, synapseLinePaint)

            // Draw weight pill on high-value or highlighted edges (offset cleanly away from node labels)
            if (highlight || syn.weight >= 0.80) {
                val label = String.format("%.2f", syn.weight)
                val t = 0.56f
                val oneMinusT = 1f - t
                val px = oneMinusT * oneMinusT * a.x + 2f * oneMinusT * t * midX + t * t * b.x
                val py = oneMinusT * oneMinusT * a.y + 2f * oneMinusT * t * midY + t * t * b.y
                val halfW = 16f * dp
                val halfH = 8.5f * dp
                pillRect.set(px - halfW, py - halfH, px + halfW, py + halfH)
                canvas.drawRoundRect(pillRect, 8f * dp, 8f * dp, weightPillPaint)
                weightPillBorderPaint.color = (edgeColor and 0x00FFFFFF) or 0x99000000.toInt()
                canvas.drawRoundRect(pillRect, 8f * dp, 8f * dp, weightPillBorderPaint)
                weightTextPaint.color = edgeColor
                canvas.drawText(label, px, py + 3.2f * dp, weightTextPaint)
            }
        }

        // Draw glowing nodes on top
        for (node in nodes) {
            val pos = positions[node.id] ?: continue
            val isSelected = node.id == selectedNodeId
            val accent = colorForKind(node.kind)
            val baseR = (13f + (node.importance.toFloat().coerceIn(0.5f, 2.5f) * 3.2f)) * dp
            val radius = if (isSelected) baseR + 3f * dp else baseR

            // Outer glow halo
            nodeGlowPaint.color = (accent and 0x00FFFFFF) or (if (isSelected) 0x55000000 else 0x2B000000)
            canvas.drawCircle(pos.x, pos.y, radius + 9f * dp, nodeGlowPaint)

            // Obsidian shell + bright border
            canvas.drawCircle(pos.x, pos.y, radius, nodeFillPaint)
            nodeStrokePaint.color = accent
            nodeStrokePaint.strokeWidth = (if (isSelected) 3f else 2f) * dp
            canvas.drawCircle(pos.x, pos.y, radius, nodeStrokePaint)

            // Inner glowing nucleus
            nodeCorePaint.color = accent
            canvas.drawCircle(pos.x, pos.y, radius * 0.36f, nodeCorePaint)

            // Concise label (placed above top-center node to keep vertical synapses crystal clear)
            val shortTitle = if (node.title.length > 15) node.title.take(14) + "…" else node.title
            labelPaint.color = if (isSelected) 0xFFFFFFFF.toInt() else 0xFFD6DCED.toInt()
            val placeAbove = pos.y < cy - maxR * 0.45f
            val labelY = if (placeAbove) pos.y - radius - 8f * dp else pos.y + radius + 14f * dp
            canvas.drawText(shortTitle, pos.x, labelY, labelPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            var nearest: MemoryNodeItem? = null
            var bestDist = 42f * dp
            for (node in nodes) {
                val p = positions[node.id] ?: continue
                val d = hypot(event.x - p.x, event.y - p.y)
                if (d < bestDist) {
                    bestDist = d
                    nearest = node
                }
            }
            if (nearest != null) {
                selectedNodeId = nearest.id
                invalidate()
                onNodeSelected?.invoke(nearest)
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    companion object {
        fun colorForKind(kind: String): Int = when (kind.lowercase()) {
            "preference", "rule", "learning", "self_learned" -> 0xFFF5B841.toInt() // Warm Gold
            "skill", "goal", "task", "decision" -> 0xFF7C6AFF.toInt() // Indigo-Violet
            else -> 0xFF2DD4BF.toInt() // Emerald-Teal
        }
    }
}
