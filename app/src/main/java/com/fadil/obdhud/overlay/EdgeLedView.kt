package com.fadil.obdhud.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.View
import com.fadil.obdhud.data.AlertLevel
import com.fadil.obdhud.data.DriveMood
import com.fadil.obdhud.data.EdgeLedMode
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Viền LED phát quang 4 cạnh & Bộ đánh nhạc mờ xuyên cảm ứng VIP (100% phần mềm, 30fps mượt trên GPU Mali OXPRO X360):
 * - Ưu tiên cao nhất: Cảnh báo DANGER (đỏ nhịp thở) / WARNING (vàng cam).
 * - 5 chế độ VIP nháy nhạc & ánh sáng khoang lái:
 *   1. MUSIC_REACTIVE: Viền RGB 4 cạnh xoay tròn nảy theo bass.
 *   2. MUSIC_EQ_OVERLAY: 24 cột sóng Equalizer mờ trong suốt (có đỉnh rơi peak-hold) dọc mép dưới màn hình.
 *   3. MUSIC_WAVE_OVERLAY: 3 dải sóng âm lụa mờ phát quang uốn lượn dọc màn hình.
 *   4. VIP_AURORA_PULSE: Cực quang 4 góc tỏa mờ phong cách khoang lái Maybach.
 *   5. VIP_STROBE_BEAM: 2 tia sao chổi ánh sáng đua đuổi quanh 4 cạnh màn hình.
 */
class EdgeLedView(context: Context) : View(context) {

    private var alertLevel: AlertLevel = AlertLevel.NORMAL
    private var mode: EdgeLedMode = EdgeLedMode.MUSIC_REACTIVE
    private var driveMood: DriveMood = DriveMood.CHILL
    private var welcomeUntilMs: Long = 0L
    private var isHeavyClimb: Boolean = false
    private var coolantTempC: Int? = null
    private var rpm: Int = 0

    private var thicknessDp: Float = 7f
    private var brightnessPct: Int = 80
    private var nightDimEnabled: Boolean = true
    private var autoCycleEnabled: Boolean = false
    private var autoCycleSec: Int = 30
    private var comboEnabled: Boolean = false
    private var selectedModes: List<EdgeLedMode> = listOf(
        EdgeLedMode.MUSIC_REACTIVE,
        EdgeLedMode.MUSIC_EQ_OVERLAY,
        EdgeLedMode.MUSIC_WAVE_OVERLAY,
        EdgeLedMode.VIP_AURORA_PULSE,
        EdgeLedMode.VIP_STROBE_BEAM
    )
    private var cycleIndex: Int = 0
    private var lastCycleSwitchMs: Long = 0L

    @Volatile
    private var targetAudioLevel: Float = 0f
    private var smoothedAudioLevel: Float = 0f
    private var phaseDeg: Float = 0f
    private var animRunning: Boolean = false

    // Phổ 24 dải tần cho chế độ cột sóng Equalizer mờ (MUSIC_EQ_OVERLAY)
    private val bandCount = 24
    private val targetBands = FloatArray(bandCount) { 0.12f }
    private val smoothBands = FloatArray(bandCount) { 0.12f }
    private val peakBands = FloatArray(bandCount) { 0.12f }

    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private val barRect = RectF()
    private val matrix = Matrix()
    private val wavePath = Path()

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
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private var cachedSweepW = 0
    private var cachedSweepH = 0
    private var musicSweep: SweepGradient? = null
    private var cometSweep: SweepGradient? = null
    private var eqGradient: LinearGradient? = null

    private val musicColors = intArrayOf(
        0xFF00E5FF.toInt(),
        0xFF3B82F6.toInt(),
        0xFF8B5CF6.toInt(),
        0xFFEC4899.toInt(),
        0xFF06B6D4.toInt(),
        0xFF00E5FF.toInt()
    )

    private val cometColors = intArrayOf(
        0x0000E5FF,
        0x0000E5FF,
        0xFF00E5FF.toInt(),
        0xFFFFFFFF.toInt(),
        0x00EC4899,
        0x00EC4899,
        0xFFEC4899.toInt(),
        0xFFFFD54F.toInt(),
        0x0000E5FF
    )

    private val cometStops = floatArrayOf(0f, 0.18f, 0.30f, 0.34f, 0.42f, 0.68f, 0.80f, 0.84f, 0.94f)

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!animRunning) return
            val target = targetAudioLevel
            smoothedAudioLevel = if (target > smoothedAudioLevel) {
                smoothedAudioLevel * 0.42f + target * 0.58f
            } else {
                smoothedAudioLevel * 0.84f + target * 0.16f
            }

            // Làm mượt 24 cột sóng Equalizer + hiệu ứng đỉnh rơi peak-hold
            for (i in 0 until bandCount) {
                val tb = targetBands[i]
                smoothBands[i] = if (tb > smoothBands[i]) {
                    smoothBands[i] * 0.35f + tb * 0.65f
                } else {
                    smoothBands[i] * 0.80f + tb * 0.20f
                }
                if (smoothBands[i] >= peakBands[i]) {
                    peakBands[i] = smoothBands[i]
                } else {
                    peakBands[i] = (peakBands[i] - 0.018f).coerceAtLeast(smoothBands[i])
                }
            }

            val nowMs = System.currentTimeMillis()
            if (autoCycleEnabled && selectedModes.size > 1) {
                val intervalMs = autoCycleSec.coerceIn(10, 120) * 1000L
                if (lastCycleSwitchMs == 0L) {
                    lastCycleSwitchMs = nowMs
                } else if (nowMs - lastCycleSwitchMs >= intervalMs) {
                    cycleIndex = (cycleIndex + 1) % selectedModes.size
                    lastCycleSwitchMs = nowMs
                }
            }

            val activeModes = resolveActiveModes()
            val hasComet = activeModes.contains(EdgeLedMode.VIP_STROBE_BEAM)
            val hasMusic = activeModes.any { it.usesMusicAudio }
            val speedStep = when {
                alertLevel == AlertLevel.DANGER -> 9.5f
                alertLevel == AlertLevel.WARNING -> 5.0f
                hasComet -> 4.2f + smoothedAudioLevel * 9.5f
                hasMusic -> 2.0f + smoothedAudioLevel * 6.5f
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
        driveMood: DriveMood = DriveMood.CHILL,
        autoCycle: Boolean = false,
        autoCycleSec: Int = 30,
        comboEnabled: Boolean = false,
        selectedModes: List<EdgeLedMode> = emptyList()
    ) {
        this.mode = mode
        this.thicknessDp = thicknessDp.toFloat().coerceIn(3f, 14f)
        this.brightnessPct = brightnessPct.coerceIn(25, 100)
        this.nightDimEnabled = nightDimEnabled
        this.driveMood = driveMood
        this.autoCycleEnabled = autoCycle
        this.autoCycleSec = autoCycleSec.coerceIn(10, 120)
        this.comboEnabled = comboEnabled
        val cleaned = selectedModes.filter { it != EdgeLedMode.ALERT_ONLY }.distinct()
        this.selectedModes = cleaned.ifEmpty { listOf(mode) }
        if (cycleIndex >= this.selectedModes.size) cycleIndex = 0
        lastCycleSwitchMs = System.currentTimeMillis()
        updateAnimState()
        invalidate()
    }

    private fun resolveActiveModes(): List<EdgeLedMode> {
        val pool = selectedModes.filter { it != EdgeLedMode.ALERT_ONLY }
        return when {
            comboEnabled && autoCycleEnabled && pool.size >= 2 -> {
                val first = pool[cycleIndex % pool.size]
                val second = pool[(cycleIndex + 1) % pool.size]
                listOf(first, second)
            }
            comboEnabled && pool.isNotEmpty() -> pool
            autoCycleEnabled && pool.isNotEmpty() -> listOf(pool[cycleIndex % pool.size])
            else -> listOf(mode)
        }
    }

    fun triggerWelcomeSweep(durationMs: Long = 2600L) {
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
        val clamped = level.coerceIn(0f, 1f)
        targetAudioLevel = clamped
        // Nếu không có FFT riêng thì tự tạo phân bố 24 cột hài hòa từ mức âm lượng tổng
        val t = phaseDeg * 0.09
        for (i in 0 until bandCount) {
            val normPos = (i.toFloat() / (bandCount - 1)) * 2f - 1f // -1..1 (cao ở giữa/2 bên đẹp mắt)
            val arch = 1f - 0.35f * abs(normPos)
            val ripple = 0.65f + 0.35f * abs(sin(t + i * 0.55)).toFloat()
            targetBands[i] = (clamped * arch * ripple).coerceIn(0.06f, 1f)
        }
    }

    fun updateSpectrum(bands: FloatArray, overallLevel: Float) {
        targetAudioLevel = overallLevel.coerceIn(0f, 1f)
        val n = minOf(bandCount, bands.size)
        for (i in 0 until n) {
            targetBands[i] = bands[i].coerceIn(0.05f, 1f)
        }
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
        return resolveActiveModes().any { it != EdgeLedMode.ALERT_ONLY }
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

    private fun ensureShaders(w: Float, h: Float) {
        if (cachedSweepW == width && cachedSweepH == height && musicSweep != null) return
        cachedSweepW = width
        cachedSweepH = height
        musicSweep = SweepGradient(w / 2f, h / 2f, musicColors, null)
        cometSweep = SweepGradient(w / 2f, h / 2f, cometColors, cometStops)
        eqGradient = LinearGradient(
            0f, h, 0f, h * 0.65f,
            intArrayOf(0xFF00E5FF.toInt(), 0xFF8B5CF6.toInt(), 0xFFEC4899.toInt()),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!shouldDrawAnything()) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        ensureShaders(w, h)

        var baseAlpha = brightnessPct / 100f
        if (nightDimEnabled && isNightHour() && alertLevel == AlertLevel.NORMAL) {
            baseAlpha = (baseAlpha * 0.72f).coerceAtLeast(0.28f)
        }

        val pulse01 = ((sin(phaseDeg * PI / 180.0) + 1.0) * 0.5).toFloat()
        val baseStrokePx = thicknessDp * density
        val cornerR = 14f * density
        val nightScale = if (driveMood == DriveMood.NIGHT_CALM) 0.78f else 1.0f

        val isWelcome = System.currentTimeMillis() < welcomeUntilMs
        when {
            isWelcome -> {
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
            else -> {
                val activeModes = resolveActiveModes()
                val isCombo = activeModes.size >= 2
                val layerScale = when {
                    activeModes.size >= 3 -> 0.72f
                    activeModes.size == 2 -> 0.85f
                    else -> 1.0f
                }
                for (m in activeModes) {
                    drawSingleMode(
                        canvas = canvas,
                        targetMode = m,
                        w = w,
                        h = h,
                        cornerR = cornerR,
                        baseStrokePx = baseStrokePx,
                        baseAlpha = baseAlpha * layerScale,
                        nightScale = nightScale,
                        pulse01 = pulse01,
                        skipBorderBackdrop = isCombo && activeModes.contains(EdgeLedMode.MUSIC_REACTIVE)
                    )
                }
            }
        }
    }

    private fun drawSingleMode(
        canvas: Canvas,
        targetMode: EdgeLedMode,
        w: Float,
        h: Float,
        cornerR: Float,
        baseStrokePx: Float,
        baseAlpha: Float,
        nightScale: Float,
        pulse01: Float,
        skipBorderBackdrop: Boolean
    ) {
        when (targetMode) {
            EdgeLedMode.MUSIC_REACTIVE -> {
                val sweep = musicSweep ?: return
                matrix.setRotate(phaseDeg, w / 2f, h / 2f)
                sweep.setLocalMatrix(matrix)
                val reactivity = smoothedAudioLevel
                val dynScale = (0.85f + reactivity * 0.95f) * nightScale
                val alphaFactor = ((0.45f + reactivity * 0.55f) * baseAlpha * nightScale).coerceIn(0.24f, 1f)
                drawShaderGlow(canvas, w, h, cornerR, sweep, baseStrokePx * dynScale, alphaFactor)
            }
            EdgeLedMode.MUSIC_EQ_OVERLAY -> {
                if (!skipBorderBackdrop) {
                    val sweep = musicSweep ?: return
                    matrix.setRotate(phaseDeg, w / 2f, h / 2f)
                    sweep.setLocalMatrix(matrix)
                    drawShaderGlow(canvas, w, h, cornerR, sweep, baseStrokePx * 0.65f, (0.32f * baseAlpha * nightScale).coerceIn(0.16f, 0.6f))
                }
                drawTranslucentEqualizer(canvas, w, h, baseAlpha * nightScale)
            }
            EdgeLedMode.MUSIC_WAVE_OVERLAY -> {
                if (!skipBorderBackdrop) {
                    val sweep = musicSweep ?: return
                    matrix.setRotate(phaseDeg, w / 2f, h / 2f)
                    sweep.setLocalMatrix(matrix)
                    drawShaderGlow(canvas, w, h, cornerR, sweep, baseStrokePx * 0.55f, (0.28f * baseAlpha * nightScale).coerceIn(0.14f, 0.55f))
                }
                drawTranslucentSilkWaves(canvas, w, h, baseAlpha * nightScale)
            }
            EdgeLedMode.VIP_AURORA_PULSE -> {
                drawMaybachAurora(canvas, w, h, baseAlpha * nightScale)
            }
            EdgeLedMode.VIP_STROBE_BEAM -> {
                val comet = cometSweep ?: return
                matrix.setRotate(phaseDeg, w / 2f, h / 2f)
                comet.setLocalMatrix(matrix)
                val reactivity = smoothedAudioLevel
                val dynScale = (0.95f + reactivity * 0.90f) * nightScale
                val alphaFactor = ((0.55f + reactivity * 0.45f) * baseAlpha * nightScale).coerceIn(0.30f, 1f)
                drawShaderGlow(canvas, w, h, cornerR, comet, baseStrokePx * dynScale, alphaFactor)
            }
            EdgeLedMode.ENGINE_AMBIENT -> {
                if (driveMood == DriveMood.NIGHT_CALM) {
                    val calmAlpha = (0.30f + 0.10f * pulse01).coerceIn(0.24f, 0.44f)
                    drawSolidGlow(
                        canvas, w, h, cornerR,
                        color = 0xFFD9480F.toInt(),
                        strokePx = baseStrokePx * 0.90f,
                        alphaFactor = calmAlpha
                    )
                } else {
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
            EdgeLedMode.ALERT_ONLY -> Unit
        }
    }

    /**
     * 24 cột sóng Equalizer mờ trong suốt (có đỉnh rơi peak-hold) chạy dọc cạnh dưới màn hình,
     * độ trong suốt vừa đủ để thấy bản đồ / app phía sau mà vẫn cực kỳ nổi bật.
     */
    private fun drawTranslucentEqualizer(canvas: Canvas, w: Float, h: Float, alphaScale: Float) {
        val marginX = w * 0.06f
        val usableW = w - marginX * 2f
        val slotW = usableW / bandCount
        val barW = slotW * 0.62f
        val maxBarH = h * 0.24f
        val baseY = h - 8f * density
        val radius = 5f * density

        val barAlpha = (0.36f * alphaScale * 255).toInt().coerceIn(45, 130)
        val peakAlpha = (0.68f * alphaScale * 255).toInt().coerceIn(80, 195)

        fillPaint.shader = eqGradient
        fillPaint.alpha = barAlpha
        for (i in 0 until bandCount) {
            val left = marginX + i * slotW + (slotW - barW) / 2f
            val bh = (smoothBands[i] * maxBarH).coerceAtLeast(6f * density)
            barRect.set(left, baseY - bh, left + barW, baseY)
            canvas.drawRoundRect(barRect, radius, radius, fillPaint)
        }

        // Vẽ vạch đỉnh rơi (peak-hold) phát sáng nhẹ phía trên mỗi cột
        fillPaint.shader = null
        fillPaint.color = withAlpha(0xFF00E5FF.toInt(), peakAlpha)
        val peakH = 3.5f * density
        for (i in 0 until bandCount) {
            val left = marginX + i * slotW + (slotW - barW) / 2f
            val py = baseY - (peakBands[i] * maxBarH).coerceAtLeast(8f * density) - peakH - 3f * density
            barRect.set(left, py, left + barW, py + peakH)
            canvas.drawRoundRect(barRect, 2f * density, 2f * density, fillPaint)
        }
    }

    /**
     * 3 dải sóng âm lụa mờ phát quang uốn lượn dọc phần dưới màn hình theo nhịp bass.
     */
    private fun drawTranslucentSilkWaves(canvas: Canvas, w: Float, h: Float, alphaScale: Float) {
        val baseY = h * 0.84f
        val ampBase = (h * 0.025f) + (smoothedAudioLevel * h * 0.085f)
        val radPhase = phaseDeg * PI / 180.0
        val steps = 48

        val configs = arrayOf(
            Triple(0xFF00E5FF.toInt(), 1.0f, 0.0),
            Triple(0xFF8B5CF6.toInt(), 0.78f, 1.4),
            Triple(0xFFEC4899.toInt(), 0.58f, 2.7)
        )

        for ((idx, cfg) in configs.withIndex()) {
            val (color, ampMult, phaseShift) = cfg
            val freq = 2.2 + idx * 0.65
            wavePath.reset()
            for (s in 0..steps) {
                val frac = s.toFloat() / steps
                val x = frac * w
                // Cửa sổ làm nhỏ 2 đầu sóng cho mềm mại ở 2 mép màn hình
                val envelope = sin(frac * PI).toFloat()
                val yOff = sin(frac * PI * 2.0 * freq + radPhase * (1.2 + idx * 0.35) + phaseShift).toFloat() *
                    ampBase * ampMult * envelope
                val y = baseY + yOff
                if (s == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
            }
            // Quầng sáng mờ ngoài
            wavePaint.color = withAlpha(color, (0.20f * alphaScale * 255).toInt().coerceIn(24, 90))
            wavePaint.strokeWidth = (14f - idx * 2f) * density
            canvas.drawPath(wavePath, wavePaint)
            // Lõi sóng sáng mảnh
            wavePaint.color = withAlpha(color, (0.58f * alphaScale * 255).toInt().coerceIn(65, 175))
            wavePaint.strokeWidth = (3.6f - idx * 0.5f) * density
            canvas.drawPath(wavePath, wavePaint)
        }
    }

    /**
     * Cực quang 4 góc tỏa mờ (Maybach Aurora): 4 quầng sáng RadialGradient thở nhẹ theo nhịp nhạc.
     */
    private fun drawMaybachAurora(canvas: Canvas, w: Float, h: Float, alphaScale: Float) {
        val rad = phaseDeg * PI / 180.0
        val beat = 0.55f + smoothedAudioLevel * 0.65f
        val r = (minOf(w, h) * (0.34f + smoothedAudioLevel * 0.14f)).coerceAtLeast(120f)
        val maxAlpha = (0.34f * alphaScale * beat * 255).toInt().coerceIn(35, 125)

        val corners = arrayOf(
            Triple(0f, 0f, 0xFF00E5FF.toInt()),
            Triple(w, 0f, 0xFF8B5CF6.toInt()),
            Triple(w, h, 0xFFEC4899.toInt()),
            Triple(0f, h, 0xFF3B82F6.toInt())
        )
        for ((idx, c) in corners.withIndex()) {
            val pulse = 0.72f + 0.28f * ((cos(rad + idx * 1.57) + 1.0) * 0.5).toFloat()
            val alpha = (maxAlpha * pulse).toInt().coerceIn(25, 130)
            fillPaint.shader = RadialGradient(
                c.first, c.second, r * pulse,
                intArrayOf(withAlpha(c.third, alpha), withAlpha(c.third, 0)),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            fillPaint.alpha = 255
            canvas.drawCircle(c.first, c.second, r * pulse, fillPaint)
        }
        fillPaint.shader = null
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
