package com.fadil.obdhud.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * Biểu đồ xu hướng nhiệt độ nước làm mát theo thời gian (Sparkline):
 * Giúp tài xế nhìn thoáng qua biết ngay nhiệt độ đang ổn định hay đang leo dốc.
 */
class SparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var points: List<Int> = emptyList()
    private var warnThreshold: Int = 100

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
        color = 0xFF38BDF8.toInt()
    }

    private val warnLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0x88F59E0B.toInt()
    }

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF64748B.toInt()
        textSize = 24f
    }

    private val path = Path()

    fun setData(values: List<Int>, warnTempC: Int) {
        points = values
        warnThreshold = warnTempC
        val latest = values.lastOrNull() ?: 0
        linePaint.color = when {
            latest >= warnTempC + 5 -> 0xFFEF4444.toInt()
            latest >= warnTempC -> 0xFFF59E0B.toInt()
            else -> 0xFF38BDF8.toInt()
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (points.size < 2) {
            canvas.drawText("Đang thu thập xu hướng nhiệt độ...", 12f, h * 0.6f, hintPaint)
            return
        }

        val minY = (minOf(points.minOrNull() ?: 70, 75) - 3).toFloat()
        val maxY = (maxOf(points.maxOrNull() ?: 105, warnThreshold + 4) + 2).toFloat()
        val span = (maxY - minY).coerceAtLeast(10f)

        // Vẽ đường ngưỡng cảnh báo vàng
        val warnY = h - ((warnThreshold - minY) / span) * (h - 12f) - 6f
        canvas.drawLine(0f, warnY, w, warnY, warnLinePaint)

        path.reset()
        val stepX = w / (points.size - 1).coerceAtLeast(1)
        points.forEachIndexed { idx, temp ->
            val x = idx * stepX
            val y = h - ((temp - minY) / span) * (h - 12f) - 6f
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, linePaint)
    }
}
