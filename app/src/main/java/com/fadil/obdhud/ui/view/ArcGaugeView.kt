package com.fadil.obdhud.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Đồng hồ cung tròn (Automotive Arc Gauge) vẽ trực tiếp bằng Canvas:
 * Siêu nhẹ RAM, sắc nét trên màn hình ô tô OXPRO X360, tự đổi màu theo ngưỡng Xanh -> Vàng -> Đỏ.
 */
class ArcGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var titleText: String = ""
    private var unitText: String = ""
    private var valueText: String = "--"
    private var minValue: Float = 0f
    private var maxValue: Float = 120f
    private var currentValue: Float? = null
    private var activeColor: Int = 0xFF38BDF8.toInt()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFF334155.toInt()
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = activeColor
    }

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = 0xFFF8FAFC.toInt()
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = 0xFF94A3B8.toInt()
    }

    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = 0xFFCBD5E1.toInt()
    }

    private val arcRect = RectF()

    fun configure(title: String, unit: String, minVal: Float, maxVal: Float) {
        titleText = title
        unitText = unit
        minValue = minVal
        maxValue = maxVal
        invalidate()
    }

    fun setLabels(title: String, unit: String) {
        if (titleText != title || unitText != unit) {
            titleText = title
            unitText = unit
            invalidate()
        }
    }

    fun setValue(value: Float?, displayText: String, colorInt: Int) {
        currentValue = value
        valueText = displayText
        activeColor = colorInt
        progressPaint.color = colorInt
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return

        val stroke = (size * 0.095f).coerceAtLeast(10f)
        trackPaint.strokeWidth = stroke
        progressPaint.strokeWidth = stroke

        val pad = stroke * 0.85f
        val left = (width - size) / 2f + pad
        val top = (height - size) / 2f + pad
        arcRect.set(left, top, left + size - pad * 2f, top + size - pad * 2f)

        val startAngle = 140f
        val maxSweep = 260f

        canvas.drawArc(arcRect, startAngle, maxSweep, false, trackPaint)

        currentValue?.let { v ->
            val ratio = ((v - minValue) / (maxValue - minValue)).coerceIn(0f, 1f)
            canvas.drawArc(arcRect, startAngle, maxSweep * ratio, false, progressPaint)
        }

        val cx = width / 2f
        val cy = height / 2f

        valuePaint.textSize = size * 0.23f
        unitPaint.textSize = size * 0.105f
        titlePaint.textSize = size * 0.095f

        canvas.drawText(valueText, cx, cy + valuePaint.textSize * 0.15f, valuePaint)
        canvas.drawText(unitText, cx, cy + valuePaint.textSize * 0.72f, unitPaint)
        canvas.drawText(titleText, cx, top + size - pad * 2.1f, titlePaint)
    }
}
