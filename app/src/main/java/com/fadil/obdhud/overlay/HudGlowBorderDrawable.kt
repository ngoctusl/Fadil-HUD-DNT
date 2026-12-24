package com.fadil.obdhud.overlay

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.Drawable
import kotlin.math.PI
import kotlin.math.sin

/**
 * Khung kính mờ & viền neon chuyển động phong cách Maybach/Burmester cho Widget HUD nổi
 * (hỗ trợ cả thanh ngang/thẻ dọc bo góc và nút tròn thu gọn).
 * - Zero cấp phát rác mỗi khung hình (tái sử dụng SweepGradient + Matrix + Paint).
 * - Đồng bộ mượt với nhịp nhạc (Visualizer), giọng nói (Mic), chế độ lái (DriveMood) và cảnh báo.
 */
class HudGlowBorderDrawable(
    private val density: Float,
    private val isOval: Boolean
) : Drawable() {

    enum class VisualMode {
        NORMAL_CHILL,
        MOUNTAIN,
        NIGHT_CALM,
        VOICE_LISTENING,
        VOICE_REPLY,
        GOODBYE,
        WARNING,
        DANGER
    }

    private var mode: VisualMode = VisualMode.NORMAL_CHILL
    private var customCornerDp: Float = 18f
    private var sweepAngleDeg: Float = 0f
    private var breathePhase: Float = 0f
    private var smoothEnergy: Float = 0f
    private var smoothBeat: Float = 0f
    private var smoothVoice: Float = 0f
    private var entranceBoost: Float = 0f

    private var shaderDirty: Boolean = true
    private var lastW: Int = 0
    private var lastH: Int = 0

    private val rectF = RectF()
    private val innerRectF = RectF()
    private val sheenRectF = RectF()
    private val shaderMatrix = Matrix()

    private var sweepShader: SweepGradient? = null
    private var bgGradient: LinearGradient? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }

    private fun dp(v: Float): Float = v * density

    fun setVisualMode(newMode: VisualMode) {
        if (mode != newMode) {
            mode = newMode
            shaderDirty = true
            invalidateSelf()
        }
    }

    fun setCornerRadiusDp(dpVal: Float) {
        if (customCornerDp != dpVal) {
            customCornerDp = dpVal
            invalidateSelf()
        }
    }

    fun triggerEntranceBoost() {
        entranceBoost = 1f
    }

    /**
     * Cập nhật trạng thái chuyển động 1 khung hình (nhẹ CPU, zero allocation).
     * Trả về true nếu hiệu ứng đang hoạt động mạnh (nhạc/giọng/cảnh báo) để giữ 30fps,
     * hoặc false khi đang nghỉ êm để hạ nhịp xuống ~22fps tiết kiệm tài nguyên.
     */
    fun stepAnimation(
        dtSec: Float,
        targetMusicEnergy: Float,
        targetBeat: Float,
        targetVoiceLevel: Float
    ): Boolean {
        val clampedDt = dtSec.coerceIn(0.008f, 0.08f)

        // Làm mượt năng lượng nhạc, nhịp trống và giọng nói
        val energyAlpha = if (targetMusicEnergy > smoothEnergy) 0.42f else 0.16f
        smoothEnergy += (targetMusicEnergy.coerceIn(0f, 1f) - smoothEnergy) * energyAlpha

        smoothBeat = if (targetBeat > smoothBeat) {
            targetBeat.coerceIn(0f, 1f)
        } else {
            (smoothBeat - clampedDt * 3.2f).coerceAtLeast(0f)
        }

        val voiceAlpha = if (targetVoiceLevel > smoothVoice) 0.45f else 0.18f
        smoothVoice += (targetVoiceLevel.coerceIn(0f, 1f) - smoothVoice) * voiceAlpha

        if (entranceBoost > 0f) {
            entranceBoost = (entranceBoost - clampedDt * 1.15f).coerceAtLeast(0f)
        }

        val activeStimulus = maxOf(smoothEnergy, smoothBeat, smoothVoice, entranceBoost)

        // Tốc độ xoay viền ánh sáng theo trạng thái (êm dịu khi nghỉ, bứt tốc nhẹ theo nhạc/giọng)
        val baseDegPerSec = when (mode) {
            VisualMode.NIGHT_CALM -> 18f
            VisualMode.NORMAL_CHILL -> 34f
            VisualMode.MOUNTAIN -> 46f
            VisualMode.VOICE_LISTENING -> 82f
            VisualMode.VOICE_REPLY -> 54f
            VisualMode.GOODBYE -> 42f
            VisualMode.WARNING -> 68f
            VisualMode.DANGER -> 115f
        }
        val boostDegPerSec = smoothEnergy * 85f + smoothBeat * 150f + smoothVoice * 90f + entranceBoost * 110f
        sweepAngleDeg = (sweepAngleDeg + (baseDegPerSec + boostDegPerSec) * clampedDt) % 360f

        val breatheSpeed = when (mode) {
            VisualMode.DANGER -> 6.8f
            VisualMode.WARNING -> 4.2f
            VisualMode.VOICE_LISTENING -> 4.5f
            VisualMode.NIGHT_CALM -> 1.3f
            else -> 2.1f
        }
        breathePhase = (breathePhase + breatheSpeed * clampedDt) % (2f * PI.toFloat())

        invalidateSelf()
        return activeStimulus > 0.06f ||
            mode == VisualMode.VOICE_LISTENING ||
            mode == VisualMode.WARNING ||
            mode == VisualMode.DANGER
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        if (bounds.width() != lastW || bounds.height() != lastH) {
            lastW = bounds.width()
            lastH = bounds.height()
            shaderDirty = true
        }
    }

    private fun rebuildShadersIfNeeded(w: Float, h: Float) {
        if (!shaderDirty && sweepShader != null && bgGradient != null) return
        shaderDirty = false

        val cx = w * 0.5f
        val cy = h * 0.5f

        val (topBg, bottomBg) = when (mode) {
            VisualMode.NORMAL_CHILL -> 0xE2121F38.toInt() to 0xEC080E1C.toInt()
            VisualMode.MOUNTAIN -> 0xE61F1722.toInt() to 0xEE0D0B12.toInt()
            VisualMode.NIGHT_CALM -> 0xDE101521.toInt() to 0xE8070A12.toInt()
            VisualMode.VOICE_LISTENING -> 0xF00E2E52.toInt() to 0xF407172C.toInt()
            VisualMode.VOICE_REPLY -> 0xF00D2622.toInt() to 0xF408141A.toInt()
            VisualMode.GOODBYE -> 0xF0102230.toInt() to 0xF409121E.toInt()
            VisualMode.WARNING -> 0xEE9A3E0A.toInt() to 0xF25C2204.toInt()
            VisualMode.DANGER -> 0xF2B91C1C.toInt() to 0xF5700E0E.toInt()
        }
        bgGradient = LinearGradient(0f, 0f, 0f, h.coerceAtLeast(1f), topBg, bottomBg, Shader.TileMode.CLAMP)
        bgPaint.shader = bgGradient

        // Dải màu SweepGradient có điểm lóe sáng (specular bead) tạo cảm giác vệt sáng lướt quanh khung
        val sweepColors = when (mode) {
            VisualMode.NORMAL_CHILL -> intArrayOf(
                0xFF38BDF8.toInt(), // Cyan
                0xFFE0F2FE.toInt(), // Specular pearl glint
                0xFF818CF8.toInt(), // Indigo glow
                0xFFC084FC.toInt(), // Royal violet
                0xFFF472B6.toInt(), // Rose neon
                0xFF22D3EE.toInt(), // Aqua
                0xFF38BDF8.toInt()
            )
            VisualMode.MOUNTAIN -> intArrayOf(
                0xFFF59E0B.toInt(), // Amber
                0xFFFEF3C7.toInt(), // Gold specular
                0xFFF97316.toInt(), // Sport orange
                0xFFEF4444.toInt(), // Crimson
                0xFFFBBF24.toInt(), // Warm gold
                0xFFF59E0B.toInt()
            )
            VisualMode.NIGHT_CALM -> intArrayOf(
                0xFF92622E.toInt(), // Deep bronze
                0xFFFDE68A.toInt(), // Soft champagne glint
                0xFFD97706.toInt(), // Warm amber
                0xFF78512A.toInt(), // Muted gold
                0xFF92622E.toInt()
            )
            VisualMode.VOICE_LISTENING -> intArrayOf(
                0xFF0EA5E9.toInt(),
                0xFFE0F2FE.toInt(), // Crisp ice glint
                0xFF22D3EE.toInt(),
                0xFF34D399.toInt(),
                0xFF38BDF8.toInt(),
                0xFF0EA5E9.toInt()
            )
            VisualMode.VOICE_REPLY -> intArrayOf(
                0xFF10B981.toInt(),
                0xFFD1FAE5.toInt(), // Mint specular
                0xFF2DD4BF.toInt(),
                0xFF38BDF8.toInt(),
                0xFF34D399.toInt(),
                0xFF10B981.toInt()
            )
            VisualMode.GOODBYE -> intArrayOf(
                0xFF34D399.toInt(),
                0xFFFEF08A.toInt(),
                0xFF38BDF8.toInt(),
                0xFF4ADE80.toInt(),
                0xFF34D399.toInt()
            )
            VisualMode.WARNING -> intArrayOf(
                0xFFF59E0B.toInt(),
                0xFFFFFBEB.toInt(),
                0xFFFCD34D.toInt(),
                0xFFEA580C.toInt(),
                0xFFF59E0B.toInt()
            )
            VisualMode.DANGER -> intArrayOf(
                0xFFEF4444.toInt(),
                0xFFFEF08A.toInt(),
                0xFFFDE047.toInt(),
                0xFFDC2626.toInt(),
                0xFFEF4444.toInt()
            )
        }
        sweepShader = SweepGradient(cx, cy, sweepColors, null)
        auraPaint.shader = sweepShader
        borderPaint.shader = sweepShader
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 2f || h <= 2f) return

        rebuildShadersIfNeeded(w, h)

        val pulse = 0.5f + 0.5f * sin(breathePhase.toDouble()).toFloat()
        val energy = maxOf(smoothEnergy, smoothVoice * 0.9f, entranceBoost * 0.85f).coerceIn(0f, 1f)
        val beat = smoothBeat.coerceIn(0f, 1f)

        val borderStroke = dp(if (isOval) 2.1f else 1.75f) + dp(0.65f) * (energy * 0.6f + beat * 0.4f)
        val inset = borderStroke * 0.5f + dp(0.5f)
        val cornerRadius = if (isOval) minOf(w, h) * 0.5f else dp(customCornerDp).coerceAtMost(h * 0.5f)

        rectF.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)

        // 1. Nền kính tối mờ (Frosted Cockpit Glass)
        if (isOval) {
            canvas.drawOval(rectF, bgPaint)
        } else {
            canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, bgPaint)
        }

        // Xoay dải SweepGradient quanh tâm (zero allocation)
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        shaderMatrix.reset()
        shaderMatrix.setRotate(sweepAngleDeg, cx, cy)
        sweepShader?.setLocalMatrix(shaderMatrix)

        // 2. Hào quang tỏa nhẹ bên trong viền (phản hồi theo nhịp nhạc / giọng nói / cảnh báo)
        val auraBaseAlpha = when (mode) {
            VisualMode.NIGHT_CALM -> 24f + pulse * 14f
            VisualMode.DANGER -> 75f + pulse * 85f
            VisualMode.WARNING -> 55f + pulse * 55f
            VisualMode.VOICE_LISTENING -> 60f + pulse * 45f
            else -> 30f + pulse * 20f
        }
        val auraAlpha = (auraBaseAlpha + energy * 68f + beat * 75f).toInt().coerceIn(18, 175)
        auraPaint.alpha = auraAlpha
        auraPaint.strokeWidth = dp(if (isOval) 4.4f else 3.8f) + dp(1.8f) * (energy * 0.5f + beat * 0.5f)
        val auraInset = inset + dp(1.0f)
        innerRectF.set(b.left + auraInset, b.top + auraInset, b.right - auraInset, b.bottom - auraInset)
        if (isOval) {
            canvas.drawOval(innerRectF, auraPaint)
        } else {
            val innerCorner = (cornerRadius - dp(1f)).coerceAtLeast(dp(4f))
            canvas.drawRoundRect(innerRectF, innerCorner, innerCorner, auraPaint)
        }

        // 3. Ánh phản chiếu kính trên mép trên (Top Glass Specular Highlight)
        val sheenAlpha = when (mode) {
            VisualMode.NIGHT_CALM -> (22f + energy * 24f).toInt()
            else -> (36f + energy * 34f + beat * 28f).toInt()
        }.coerceIn(18, 110)
        sheenPaint.alpha = sheenAlpha
        sheenPaint.strokeWidth = dp(1.0f)
        if (isOval) {
            val sInset = inset + dp(2.2f)
            sheenRectF.set(b.left + sInset, b.top + sInset, b.right - sInset, b.bottom - sInset)
            canvas.drawArc(sheenRectF, 212f, 116f, false, sheenPaint)
        } else {
            val topY = rectF.top + dp(1.3f)
            val padX = cornerRadius * 0.72f
            if (rectF.right - padX > rectF.left + padX) {
                canvas.drawLine(rectF.left + padX, topY, rectF.right - padX, topY, sheenPaint)
            }
        }

        // 4. Viền neon sắc nét xoay mượt quanh khung
        val borderBaseAlpha = when (mode) {
            VisualMode.NIGHT_CALM -> 145f + pulse * 35f
            VisualMode.DANGER -> 215f + pulse * 40f
            VisualMode.WARNING -> 195f + pulse * 45f
            else -> 185f + pulse * 30f
        }
        borderPaint.alpha = (borderBaseAlpha + energy * 45f + beat * 40f).toInt().coerceIn(120, 255)
        borderPaint.strokeWidth = borderStroke
        if (isOval) {
            canvas.drawOval(rectF, borderPaint)
        } else {
            canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, borderPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        bgPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bgPaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
        auraPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
