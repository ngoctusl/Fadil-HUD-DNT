package com.fadil.obdhud.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Thanh 3 cột sóng giọng nói siêu nhẹ (zero-allocation) đặt cạnh icon Mic trên HUD.
 * Chỉ vẽ khi micro thực sự thu được tiếng nói (level >= 0.06f), giúp nhận biết tức thì
 * micro đang bắt tiếng mà hầu như không tốn CPU/GPU.
 */
class MicVoiceWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF22C55E.toInt()
    }
    private val barRect = RectF()

    private var smoothLevel = 0f
    private var phase = 0f
    private var tintColor = 0xFF22C55E.toInt()

    fun setTintColor(color: Int) {
        if (tintColor != color) {
            tintColor = color
            barPaint.color = color
            if (smoothLevel >= 0.05f) invalidate()
        }
    }

    fun setVoiceLevel(level01: Float) {
        val target = level01.coerceIn(0f, 1f)
        val alpha = if (target > smoothLevel) 0.55f else 0.30f
        val next = smoothLevel + (target - smoothLevel) * alpha
        val clamped = if (next < 0.03f && target < 0.03f) 0f else next
        if (clamped == 0f && smoothLevel == 0f) return
        smoothLevel = clamped
        phase += 0.65f
        if (phase > 6.2831855f) phase -= 6.2831855f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (smoothLevel < 0.05f) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val barCount = 3
        val gap = w * 0.14f
        val barW = ((w - gap * (barCount - 1)) / barCount).coerceAtLeast(2f)
        val radius = barW * 0.5f
        val cy = h * 0.5f
        val maxH = h * 0.88f
        val minH = (h * 0.18f).coerceAtLeast(barW)

        barPaint.color = tintColor
        barPaint.alpha = (165 + (smoothLevel * 90f).toInt()).coerceIn(165, 255)

        // 3 cột dao động lệch pha nhẹ theo đúng mức âm lượng giọng nói thực tế
        val s0 = 0.62f + 0.38f * kotlin.math.abs(kotlin.math.sin(phase.toDouble())).toFloat()
        val s1 = 1.00f
        val s2 = 0.66f + 0.34f * kotlin.math.abs(kotlin.math.cos((phase * 1.15f).toDouble())).toFloat()

        var x = 0f
        for (i in 0 until barCount) {
            val scale = when (i) {
                0 -> s0
                1 -> s1
                else -> s2
            }
            val bh = (minH + (maxH - minH) * smoothLevel * scale).coerceIn(minH, maxH)
            val half = bh * 0.5f
            barRect.set(x, cy - half, x + barW, cy + half)
            canvas.drawRoundRect(barRect, radius, radius, barPaint)
            x += barW + gap
        }
    }
}
