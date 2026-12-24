package com.fadil.obdhud.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.view.View
import com.fadil.obdhud.data.AlertLevel
import com.fadil.obdhud.data.DriveMood
import com.fadil.obdhud.data.EdgeLedMode
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.sin

/**
 * Viền LED phát quang 4 cạnh màn hình (100% phần mềm, xuyên cảm ứng):
 * - Ưu tiên cao nhất: Cảnh báo DANGER (đỏ nhịp thở) / WARNING (vàng cam).
 * - Bình thường: Nháy theo nhạc (Audio Visualizer), Theo vòng tua/nhiệt máy, hoặc Tắt (Alert Only).
 * - Dùng nhiều lớp viền mờ lồng nhau thay cho BlurMaskFilter để luôn mượt 30fps trên GPU Mali đầu OXPRO X360.
 */
class EdgeLedView(context: Context) : View(context) {

    private var alertLevel: AlertLevel = AlertLevel.NORMAL
    private var mode: EdgeLedMode = EdgeLedMode.MUSIC_REACTIVE
    private var driveMood: DriveMood = DriveMood.CHILL
    private var welcomeUntilMs: Long = 0L
    private var isHeavyClimb: Boolean = false
    private var coolantTempC: Int? = null
    private var rpm: Int = 0

    private var thicknessDp: Float = 5f
    private var brightnessPct: Int = 80
    private var nightDimEnabled: Boolean = true

    @Volatile
    private var targetAudioLevel: Float = 0f
    private var smoothedAudioLevel: Float = 0f
    private var phaseDeg: Float = 0f
    private var animRunning: Boolean = false

    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private val matrix = Matrix()

    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val glowPaint2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private var cachedSweepW = 0
    private var cachedSweepH = 0
    private var musicSweep: SweepGradient? = null

    private val musicColors = intArrayOf(
        0xFF00E5FF.toInt(),
        0xFF3B82F6.toInt(),
        0xFF8B5CF6.toInt(),
        0xFFEC4899.toInt(),
        0xFF06B6D4.toInt(),
        0xFF00E5FF.toInt()
    )

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!animRunning) return
            val target = targetAudioLevel
            smoothedAudioLevel = if (target > smoothedAudioLevel) {
                smoothedAudioLevel * 0.45f + target * 0.55f
            } else {
                smoothedAudioLevel * 0.84f + target * 0.16f
            }
            val speedStep = when {
                alertLevel == AlertLevel.DANGER -> 9.5f
                alertLevel == AlertLevel.WARNING -> 5.0f
                mode == EdgeLedMode.MUSIC_REACTIVE -> 1.8f + smoothedAudioLevel * 6.5f
                else -> 1.6f
            }
            phaseDeg = (phaseDeg + speedStep) % 360f
            invalidate()
            postDelayed(this, 33L)
        }
    }

    fun updateConfig(
        mode: EdgeLedMode,
        thicknessDp: Int,
        brightnessPct: Int,
        nightDimEnabled: Boolean,
        driveMood: DriveMood = DriveMood.CHILL
    ) {
        this.mode = mode
        this.thicknessDp = thicknessDp.toFloat().coerceIn(3f, 14f)
        this.brightnessPct = brightnessPct.coerceIn(25, 100)
        this.nightDimEnabled = nightDimEnabled
        this.driveMood = driveMood
        updateAnimState()
        invalidate()
    }

    fun triggerWelcomeSweep(durationMs: Long = 2400L) {
        welcomeUntilMs = System.currentTimeMillis() + durationMs
        updateAnimState()
        invalidate()
    }

    fun updateTelemetry(
        alertLevel: AlertLevel,
        isHeavyClimb: Boolean,
        coolantTempC: Int?,
        rpm: Int
    ) {
        this.alertLevel = alertLevel
        this.isHeavyClimb = isHeavyClimb
        this.coolantTempC = coolantTempC
        this.rpm = rpm
        updateAnimState()
        invalidate()
    }

    fun updateAudioLevel(level: Float) {
        targetAudioLevel = level.coerceIn(0f, 1f)
    }

    fun startAnimation() {
        updateAnimState()
    }

    fun stopAnimation() {
        animRunning = false
        removeCallbacks(tickRunnable)
    }

    private fun shouldDrawAnything(): Boolean {
        if (alertLevel != AlertLevel.NORMAL) return true
        if (System.currentTimeMillis() < welcomeUntilMs) return true
        return mode != EdgeLedMode.ALERT_ONLY
    }

    private fun updateAnimState() {
        val needAnim = shouldDrawAnything() && isAttachedToWindow
        if (needAnim && !animRunning) {
            animRunning = true
            removeCallbacks(tickRunnable)
            post(tickRunnable)
        } else if (!needAnim && animRunning) {
            animRunning = false
            removeCallbacks(tickRunnable)
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimState()
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    private fun isNightHour(): Boolean {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return h >= 18 || h < 6
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!shouldDrawAnything()) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        var baseAlpha = brightnessPct / 100f
        if (nightDimEnabled && isNightHour() && alertLevel == AlertLevel.NORMAL) {
            baseAlpha = (baseAlpha * 0.65f).coerceAtLeast(0.22f)
        }

        val pulse01 = ((sin(phaseDeg * PI / 180.0) + 1.0) * 0.5).toFloat()
        val baseStrokePx = thicknessDp * density
        val cornerR = 14f * density

        val isWelcome = System.currentTimeMillis() < welcomeUntilMs
        when {
            isWelcome -> {
                if (musicSweep == null || cachedSweepW != width || cachedSweepH != height) {
                    cachedSweepW = width
                    cachedSweepH = height
                    musicSweep = SweepGradient(w / 2f, h / 2f, musicColors, null)
                }
                val sweep = musicSweep ?: return
                matrix.setRotate((phaseDeg * 3.2f) % 360f, w / 2f, h / 2f)
                sweep.setLocalMatrix(matrix)
                drawShaderGlow(canvas, w, h, cornerR, sweep, baseStrokePx * 1.35f, 0.92f)
            }
            alertLevel == AlertLevel.DANGER -> {
                val intensity = (0.55f + 0.45f * pulse01).coerceIn(0f, 1f)
                drawSolidGlow(
                    canvas, w, h, cornerR,
                    color = 0xFFFF1744.toInt(),
                    strokePx = baseStrokePx * (1.1f + 0.35f * pulse01),
                    alphaFactor = intensity
                )
            }
            alertLevel == AlertLevel.WARNING -> {
                val intensity = (0.50f + 0.38f * pulse01) * baseAlpha.coerceAtLeast(0.75f)
                drawSolidGlow(
                    canvas, w, h, cornerR,
                    color = 0xFFF59E0B.toInt(),
                    strokePx = baseStrokePx * (1.0f + 0.2f * pulse01),
                    alphaFactor = intensity.coerceIn(0f, 1f)
                )
            }
            mode == EdgeLedMode.MUSIC_REACTIVE -> {
                if (musicSweep == null || cachedSweepW != width || cachedSweepH != height) {
                    cachedSweepW = width
                    cachedSweepH = height
                    musicSweep = SweepGradient(w / 2f, h / 2f, musicColors, null)
                }
                val sweep = musicSweep ?: return
                matrix.setRotate(phaseDeg, w / 2f, h / 2f)
                sweep.setLocalMatrix(matrix)

                // Luôn chạy dải LED RGB VIP theo nhạc kể cả buổi tối (tự dịu nhẹ lúc NIGHT_CALM)
                val reactivity = smoothedAudioLevel
                val nightScale = if (driveMood == DriveMood.NIGHT_CALM) 0.78f else 1.0f
                val dynScale = (0.85f + reactivity * 0.95f) * nightScale
                val alphaFactor = ((0.45f + reactivity * 0.55f) * baseAlpha * nightScale).coerceIn(0.28f, 1f)

                drawShaderGlow(canvas, w, h, cornerR, sweep, baseStrokePx * dynScale, alphaFactor)
            }
            driveMood == DriveMood.NIGHT_CALM -> {
                val calmAlpha = (0.30f + 0.10f * pulse01).coerceIn(0.24f, 0.44f)
                drawSolidGlow(
                    canvas, w, h, cornerR,
                    color = 0xFFD9480F.toInt(),
                    strokePx = baseStrokePx * 0.90f,
                    alphaFactor = calmAlpha
                )
            }
            else -> {
                // ENGINE_AMBIENT: đổi màu theo nhiệt nước & vòng tua máy
                val ect = coolantTempC
                val engineColor = when {
                    isHeavyClimb || (ect != null && ect >= 96) || rpm >= 3400 -> 0xFFF97316.toInt()
                    ect != null && ect < 65 -> 0xFF38BDF8.toInt()
                    else -> 0xFF10B981.toInt()
                }
                val rpmBoost = (rpm / 4500f).coerceIn(0f, 1f)
                val intensity = ((0.38f + rpmBoost * 0.42f + pulse01 * 0.12f) * baseAlpha).coerceIn(0.18f, 1f)
                drawSolidGlow(
                    canvas, w, h, cornerR,
                    color = engineColor,
                    strokePx = baseStrokePx * (0.85f + rpmBoost * 0.35f),
                    alphaFactor = intensity
                )
            }
        }
    }

    private fun drawSolidGlow(
        canvas: Canvas,
        w: Float,
        h: Float,
        cornerR: Float,
        color: Int,
        strokePx: Float,
        alphaFactor: Float
    ) {
        corePaint.shader = null
        glowPaint1.shader = null
        glowPaint2.shader = null

        glowPaint2.color = withAlpha(color, (alphaFactor * 0.22f * 255).toInt())
        glowPaint2.strokeWidth = strokePx * 3.2f
        val inset2 = glowPaint2.strokeWidth / 2f
        rect.set(inset2, inset2, w - inset2, h - inset2)
        canvas.drawRoundRect(rect, cornerR, cornerR, glowPaint2)

        glowPaint1.color = withAlpha(color, (alphaFactor * 0.48f * 255).toInt())
        glowPaint1.strokeWidth = strokePx * 1.8f
        val inset1 = glowPaint1.strokeWidth / 2f
        rect.set(inset1, inset1, w - inset1, h - inset1)
        canvas.drawRoundRect(rect, cornerR, cornerR, glowPaint1)

        corePaint.color = withAlpha(color, (alphaFactor * 0.95f * 255).toInt())
        corePaint.strokeWidth = strokePx
        val inset0 = strokePx / 2f
        rect.set(inset0, inset0, w - inset0, h - inset0)
        canvas.drawRoundRect(rect, cornerR, cornerR, corePaint)
    }

    private fun drawShaderGlow(
        canvas: Canvas,
        w: Float,
        h: Float,
        cornerR: Float,
        shader: SweepGradient,
        strokePx: Float,
        alphaFactor: Float
    ) {
        glowPaint2.shader = shader
        glowPaint2.alpha = (alphaFactor * 0.22f * 255).toInt().coerceIn(0, 255)
        glowPaint2.strokeWidth = strokePx * 3.0f
        val inset2 = glowPaint2.strokeWidth / 2f
        rect.set(inset2, inset2, w - inset2, h - inset2)
        canvas.drawRoundRect(rect, cornerR, cornerR, glowPaint2)

        glowPaint1.shader = shader
        glowPaint1.alpha = (alphaFactor * 0.46f * 255).toInt().coerceIn(0, 255)
        glowPaint1.strokeWidth = strokePx * 1.75f
        val inset1 = glowPaint1.strokeWidth / 2f
        rect.set(inset1, inset1, w - inset1, h - inset1)
        canvas.drawRoundRect(rect, cornerR, cornerR, glowPaint1)

        corePaint.shader = shader
        corePaint.alpha = (alphaFactor * 0.92f * 255).toInt().coerceIn(0, 255)
        corePaint.strokeWidth = strokePx
        val inset0 = strokePx / 2f
        rect.set(inset0, inset0, w - inset0, h - inset0)
        canvas.drawRoundRect(rect, cornerR, cornerR, corePaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }
}
