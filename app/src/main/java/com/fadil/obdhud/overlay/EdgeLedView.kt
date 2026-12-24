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
import android.os.SystemClock
import android.view.View
import com.fadil.obdhud.data.AlertLevel
import com.fadil.obdhud.data.DriveMood
import com.fadil.obdhud.data.EdgeLedMode
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/**
 * Viền LED phát quang 4 cạnh & Bộ đánh nhạc mờ xuyên cảm ứng VIP (60fps VSync, ZERO cấp phát rác trong onDraw):
 * - Đồng bộ trực tiếp VSync bằng postOnAnimation + delta-time nên chạy cực mượt trên đầu OXPRO X360 & điện thoại.
 * - Viền 4 cạnh co giãn mỏng/dày & mờ/sáng rõ rệt theo nhịp bass thực tế.
 * - Cột sóng Equalizer 32 dải chia đốt LED neon phát quang, đường chân sáng và đỉnh rơi peak-hold mượt.
 * - Hỗ trợ chọn từng hiệu ứng đơn, tự động xoay vòng hoặc kết hợp chính xác các ô đã tích chọn.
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
        EdgeLedMode.MUSIC_EQ_OVERLAY
    )
    private var cycleIndex: Int = 0
    private var lastCycleSwitchMs: Long = 0L

    @Volatile
    private var targetAudioLevel: Float = 0f
    private var smoothedAudioLevel: Float = 0f
    private var phaseDeg: Float = 0f
    private var animRunning: Boolean = false
    private var lastFrameMs: Long = 0L

    // Phổ 32 dải tần cho cột sóng Equalizer LED phân đốt cực ngầu
    private val bandCount = 32
    private val targetBands = FloatArray(bandCount) { 0.10f }
    private val smoothBands = FloatArray(bandCount) { 0.10f }
    private val peakBands = FloatArray(bandCount) { 0.10f }
    private val peakVel = FloatArray(bandCount) { 0f }

    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private val barRect = RectF()
    private val shaderMatrix = Matrix()
    private val auroraMatrix = Matrix()
    private val wavePath = Path()

    // Khai báo sẵn hằng số để ZERO cấp phát bộ nhớ trong onDraw()
    private val silkColors = intArrayOf(
        0xFF00F5FF.toInt(),
        0xFF8B5CF6.toInt(),
        0xFFEC4899.toInt()
    )
    private val silkAmpMults = floatArrayOf(1.0f, 0.78f, 0.56f)
    private val silkPhaseShifts = floatArrayOf(0.0f, 1.4f, 2.7f)

    private val auroraColors = intArrayOf(
        0xFF00E5FF.toInt(),
        0xFF8B5CF6.toInt(),
        0xFFEC4899.toInt(),
        0xFF3B82F6.toInt()
    )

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
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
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
    private var eqLineGradient: LinearGradient? = null
    private var auroraBaseRadius = 240f
    private val auroraShaders = arrayOfNulls<RadialGradient>(4)

    private val musicColors = intArrayOf(
        0xFF00F5FF.toInt(),
        0xFF3B82F6.toInt(),
        0xFFA855F7.toInt(),
        0xFFEC4899.toInt(),
        0xFF06B6D4.toInt(),
        0xFF00F5FF.toInt()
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

    // Vòng lặp VSync chuẩn 60fps bằng postOnAnimation + tính theo delta-time để tuyệt đối không giật lag
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!animRunning) return

            val nowUptime = SystemClock.uptimeMillis()
            val dtSec = if (lastFrameMs == 0L) {
                0.016f
            } else {
                ((nowUptime - lastFrameMs) / 1000f).coerceIn(0.008f, 0.05f)
            }
            lastFrameMs = nowUptime

            // Làm mượt năng lượng nhạc theo dt (lên nhanh bắt nhịp bass, hạ mượt không giật)
            val target = targetAudioLevel
            val rateAudio = if (target > smoothedAudioLevel) 22f else 6.5f
            val alphaAudio = (1f - exp(-rateAudio * dtSec)).coerceIn(0.05f, 0.95f)
            smoothedAudioLevel += (target - smoothedAudioLevel) * alphaAudio

            // Làm mượt 32 cột sóng Equalizer + vật lý đỉnh rơi peak-hold có trọng lực
            val riseAlpha = (1f - exp(-26f * dtSec)).coerceIn(0.08f, 0.95f)
            val fallAlpha = (1f - exp(-8.5f * dtSec)).coerceIn(0.04f, 0.80f)
            for (i in 0 until bandCount) {
                val tb = targetBands[i]
                val cur = smoothBands[i]
                val next = cur + (tb - cur) * (if (tb > cur) riseAlpha else fallAlpha)
                smoothBands[i] = next

                if (next >= peakBands[i]) {
                    peakBands[i] = next
                    peakVel[i] = 0f
                } else {
                    peakVel[i] = (peakVel[i] + 1.65f * dtSec).coerceAtMost(1.4f)
                    peakBands[i] = (peakBands[i] - peakVel[i] * dtSec).coerceAtLeast(next)
                }
            }

            // Tự động xoay vòng hiệu ứng theo chu kỳ giây
            val nowWall = System.currentTimeMillis()
            if (autoCycleEnabled && selectedModes.size > 1) {
                val intervalMs = autoCycleSec.coerceIn(10, 120) * 1000L
                if (lastCycleSwitchMs == 0L) {
                    lastCycleSwitchMs = nowWall
                } else if (nowWall - lastCycleSwitchMs >= intervalMs) {
                    cycleIndex = (cycleIndex + 1) % selectedModes.size
                    lastCycleSwitchMs = nowWall
                }
            }

            val activeModes = resolveActiveModes()
            val hasComet = activeModes.contains(EdgeLedMode.VIP_STROBE_BEAM)
            val hasMusic = activeModes.any { it.usesMusicAudio }
            val degPerSec = when {
                alertLevel == AlertLevel.DANGER -> 280f
                alertLevel == AlertLevel.WARNING -> 150f
                hasComet -> 120f + smoothedAudioLevel * 280f
                hasMusic -> 58f + smoothedAudioLevel * 195f
                else -> 48f
            }
            phaseDeg = (phaseDeg + degPerSec * dtSec) % 360f

            invalidate()
            postOnAnimation(this)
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
        val t = phaseDeg * 0.095
        val half = (bandCount - 1) / 2f
        for (i in 0 until bandCount) {
            // Đối xứng 2 bên cân đối: bass mạnh ở giữa/trung tâm, treble sắc ở 2 cánh
            val distFromCenter = abs(i - half) / half // 0 ở giữa, 1 ở 2 mép
            val arch = 1.05f - 0.42f * distFromCenter
            val ripple1 = 0.62f + 0.38f * abs(sin(t + distFromCenter * 5.2)).toFloat()
            val ripple2 = 0.78f + 0.22f * abs(cos(t * 1.7 - i * 0.45)).toFloat()
            targetBands[i] = (clamped * arch * ripple1 * ripple2).coerceIn(0.05f, 1f)
        }
    }

    fun updateSpectrum(bands: FloatArray, overallLevel: Float) {
        targetAudioLevel = overallLevel.coerceIn(0f, 1f)
        if (bands.isEmpty()) return
        val half = bandCount / 2
        // Chiếu đối xứng phổ tần từ giữa tỏa ra 2 bên màn hình cho dáng Equalizer cực cân & ngầu
        for (i in 0 until half) {
            val srcIdx = (i * bands.size / half).coerceIn(0, bands.size - 1)
            val v = bands[srcIdx].coerceIn(0.05f, 1f)
            targetBands[half - 1 - i] = v
            targetBands[half + i] = v
        }
    }

    fun startAnimation() {
        updateAnimState()
    }

    fun stopAnimation() {
        animRunning = false
        lastFrameMs = 0L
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
            lastFrameMs = 0L
            removeCallbacks(tickRunnable)
            postOnAnimation(tickRunnable)
        } else if (!needAnim && animRunning) {
            animRunning = false
            lastFrameMs = 0L
            removeCallbacks(tickRunnable)
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        setLayerType(LAYER_TYPE_HARDWARE, null)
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
            0f, h - 10f * density, 0f, h * 0.66f,
            intArrayOf(
                0xFF00F5FF.toInt(),
                0xFF3B82F6.toInt(),
                0xFFA855F7.toInt(),
                0xFFEC4899.toInt(),
                0xFFFDE047.toInt()
            ),
            floatArrayOf(0f, 0.28f, 0.58f, 0.82f, 1f),
            Shader.TileMode.CLAMP
        )
        eqLineGradient = LinearGradient(
            w * 0.04f, 0f, w * 0.96f, 0f,
            intArrayOf(0x0000F5FF, 0xFF00F5FF.toInt(), 0xFFA855F7.toInt(), 0xFFEC4899.toInt(), 0x00EC4899),
            floatArrayOf(0f, 0.2f, 0.5f, 0.8f, 1f),
            Shader.TileMode.CLAMP
        )
        auroraBaseRadius = (minOf(w, h) * 0.42f).coerceAtLeast(140f)
        for (i in 0 until 4) {
            val c = auroraColors[i]
            auroraShaders[i] = RadialGradient(
                0f, 0f, auroraBaseRadius,
                intArrayOf(withAlpha(c, 220), withAlpha(c, 80), withAlpha(c, 0)),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
        }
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
            baseAlpha = (baseAlpha * 0.74f).coerceAtLeast(0.28f)
        }

        val pulse01 = ((sin(phaseDeg * PI / 180.0) + 1.0) * 0.5).toFloat()
        val baseStrokePx = thicknessDp * density
        val cornerR = 14f * density
        val nightScale = if (driveMood == DriveMood.NIGHT_CALM) 0.78f else 1.0f

        val isWelcome = System.currentTimeMillis() < welcomeUntilMs
        when {
            isWelcome -> {
                val sweep = musicSweep ?: return
                shaderMatrix.setRotate((phaseDeg * 3.2f) % 360f, w / 2f, h / 2f)
                sweep.setLocalMatrix(shaderMatrix)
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
                    activeModes.size >= 3 -> 0.76f
                    activeModes.size == 2 -> 0.88f
                    else -> 1.0f
                }
                val hasExplicitBorder = activeModes.contains(EdgeLedMode.MUSIC_REACTIVE) ||
                    activeModes.contains(EdgeLedMode.VIP_STROBE_BEAM) ||
                    activeModes.contains(EdgeLedMode.ENGINE_AMBIENT)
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
                        skipBorderBackdrop = isCombo && hasExplicitBorder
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
        // Năng lượng bass có độ tương phản cao giúp viền mỏng-dày và mờ-sáng rõ rệt theo từng nhịp trống
        val bassEnergy = smoothedAudioLevel.coerceIn(0f, 1f).pow(1.25f)

        when (targetMode) {
            EdgeLedMode.MUSIC_REACTIVE -> {
                val sweep = musicSweep ?: return
                shaderMatrix.setRotate(phaseDeg, w / 2f, h / 2f)
                sweep.setLocalMatrix(shaderMatrix)
                // Nhạc nhỏ -> viền mảnh dịu (0.42x, mờ 0.22x); Bass mạnh -> viền phồng dày (2.15x) & bừng sáng (1.0x)
                val dynThicknessScale = (0.42f + bassEnergy * 1.73f) * nightScale
                val dynAlpha = ((0.22f + bassEnergy * 0.78f) * baseAlpha * nightScale).coerceIn(0.14f, 1f)
                drawShaderGlow(canvas, w, h, cornerR, sweep, baseStrokePx * dynThicknessScale, dynAlpha)
            }
            EdgeLedMode.MUSIC_EQ_OVERLAY -> {
                if (!skipBorderBackdrop) {
                    val sweep = musicSweep ?: return
                    shaderMatrix.setRotate(phaseDeg, w / 2f, h / 2f)
                    sweep.setLocalMatrix(shaderMatrix)
                    val borderScale = (0.35f + bassEnergy * 0.85f) * nightScale
                    val borderAlpha = ((0.16f + bassEnergy * 0.44f) * baseAlpha * nightScale).coerceIn(0.10f, 0.62f)
                    drawShaderGlow(canvas, w, h, cornerR, sweep, baseStrokePx * borderScale, borderAlpha)
                }
                drawTranslucentEqualizer(canvas, w, h, baseAlpha * nightScale, bassEnergy)
            }
            EdgeLedMode.MUSIC_WAVE_OVERLAY -> {
                if (!skipBorderBackdrop) {
                    val sweep = musicSweep ?: return
                    shaderMatrix.setRotate(phaseDeg, w / 2f, h / 2f)
                    sweep.setLocalMatrix(shaderMatrix)
                    val borderScale = (0.35f + bassEnergy * 0.75f) * nightScale
                    val borderAlpha = ((0.14f + bassEnergy * 0.40f) * baseAlpha * nightScale).coerceIn(0.10f, 0.56f)
                    drawShaderGlow(canvas, w, h, cornerR, sweep, baseStrokePx * borderScale, borderAlpha)
                }
                drawTranslucentSilkWaves(canvas, w, h, baseAlpha * nightScale)
            }
            EdgeLedMode.VIP_AURORA_PULSE -> {
                drawMaybachAurora(canvas, w, h, baseAlpha * nightScale, bassEnergy)
            }
            EdgeLedMode.VIP_STROBE_BEAM -> {
                val comet = cometSweep ?: return
                shaderMatrix.setRotate(phaseDeg, w / 2f, h / 2f)
                comet.setLocalMatrix(shaderMatrix)
                val dynScale = (0.48f + bassEnergy * 1.65f) * nightScale
                val dynAlpha = ((0.28f + bassEnergy * 0.72f) * baseAlpha * nightScale).coerceIn(0.18f, 1f)
                drawShaderGlow(canvas, w, h, cornerR, comet, baseStrokePx * dynScale, dynAlpha)
            }
            EdgeLedMode.ENGINE_AMBIENT -> {
                if (driveMood == DriveMood.NIGHT_CALM) {
                    val calmAlpha = (0.28f + 0.12f * pulse01).coerceIn(0.22f, 0.44f)
                    drawSolidGlow(
                        canvas, w, h, cornerR,
                        color = 0xFFD9480F.toInt(),
                        strokePx = baseStrokePx * 0.85f,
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
                    val intensity = ((0.35f + rpmBoost * 0.48f + pulse01 * 0.12f) * baseAlpha).coerceIn(0.18f, 1f)
                    drawSolidGlow(
                        canvas, w, h, cornerR,
                        color = engineColor,
                        strokePx = baseStrokePx * (0.75f + rpmBoost * 0.55f),
                        alphaFactor = intensity
                    )
                }
            }
            EdgeLedMode.ALERT_ONLY -> Unit
        }
    }

    /**
     * Cột sóng Equalizer 32 dải phân đốt LED neon + đường chân sáng + đỉnh rơi peak-hold phát quang.
     * ZERO cấp phát bộ nhớ, chạy 60fps cực mượt và vẫn trong suốt xuyên bản đồ.
     */
    private fun drawTranslucentEqualizer(canvas: Canvas, w: Float, h: Float, alphaScale: Float, bassEnergy: Float) {
        val marginX = w * 0.045f
        val usableW = w - marginX * 2f
        val slotW = usableW / bandCount
        val barW = (slotW * 0.66f).coerceAtLeast(3f * density)
        val maxBarH = h * 0.26f
        val baseY = h - 10f * density

        val segH = 4.2f * density
        val segGap = 2.4f * density
        val segStep = segH + segGap
        val segRadius = 2.0f * density

        // 1. Đường chân sáng neon mảnh dọc đáy màn hình nảy nhẹ theo bass
        linePaint.shader = eqLineGradient
        linePaint.strokeWidth = (1.8f + bassEnergy * 2.0f) * density
        linePaint.alpha = ((0.30f + bassEnergy * 0.55f) * alphaScale * 255).toInt().coerceIn(35, 200)
        canvas.drawLine(marginX, baseY + 2f * density, w - marginX, baseY + 2f * density, linePaint)

        // 2. Quầng phát sáng mờ phía sau cột sóng (tạo chiều sâu neon sang trọng)
        fillPaint.shader = eqGradient
        val glowAlpha = ((0.12f + bassEnergy * 0.16f) * alphaScale * 255).toInt().coerceIn(18, 72)
        fillPaint.alpha = glowAlpha
        val glowPad = 2.2f * density
        for (i in 0 until bandCount) {
            val bh = (smoothBands[i] * maxBarH).coerceAtLeast(segH)
            val left = marginX + i * slotW + (slotW - barW) / 2f
            barRect.set(left - glowPad, baseY - bh - glowPad, left + barW + glowPad, baseY)
            canvas.drawRoundRect(barRect, segRadius * 2f, segRadius * 2f, fillPaint)
        }

        // 3. Các đốt LED xếp tầng sắc nét theo dải màu Cyan -> Xanh -> Tím -> Hồng -> Vàng đỉnh
        val segAlpha = ((0.42f + bassEnergy * 0.36f) * alphaScale * 255).toInt().coerceIn(65, 195)
        fillPaint.alpha = segAlpha
        for (i in 0 until bandCount) {
            val bh = (smoothBands[i] * maxBarH).coerceAtLeast(segH)
            val segCount = (bh / segStep).toInt().coerceIn(1, 22)
            val left = marginX + i * slotW + (slotW - barW) / 2f
            for (s in 0 until segCount) {
                val bottom = baseY - s * segStep
                val top = bottom - segH
                barRect.set(left, top, left + barW, bottom)
                canvas.drawRoundRect(barRect, segRadius, segRadius, fillPaint)
            }
        }

        // 4. Vạch đỉnh rơi (peak-hold) trắng-cyan rực sáng
        val peakAlpha = ((0.62f + bassEnergy * 0.32f) * alphaScale * 255).toInt().coerceIn(95, 235)
        val peakH = 3.2f * density
        for (i in 0 until bandCount) {
            val pFrac = peakBands[i].coerceIn(0.05f, 1f)
            val left = marginX + i * slotW + (slotW - barW) / 2f
            val py = baseY - (pFrac * maxBarH).coerceAtLeast(segH) - peakH - 2.5f * density
            peakPaint.color = if (pFrac > 0.72f) {
                withAlpha(0xFFFDE047.toInt(), peakAlpha)
            } else {
                withAlpha(0xFFFFFFFF.toInt(), peakAlpha)
            }
            barRect.set(left, py, left + barW, py + peakH)
            canvas.drawRoundRect(barRect, 2f * density, 2f * density, peakPaint)
        }
    }

    /**
     * 3 dải sóng âm lụa mờ phát quang uốn lượn dọc phần dưới màn hình (ZERO cấp phát bộ nhớ).
     */
    private fun drawTranslucentSilkWaves(canvas: Canvas, w: Float, h: Float, alphaScale: Float) {
        val baseY = h * 0.84f
        val ampBase = (h * 0.022f) + (smoothedAudioLevel * h * 0.090f)
        val radPhase = phaseDeg * PI / 180.0
        val steps = 42

        for (idx in 0 until 3) {
            val color = silkColors[idx]
            val ampMult = silkAmpMults[idx]
            val phaseShift = silkPhaseShifts[idx]
            val freq = 2.2 + idx * 0.65
            wavePath.reset()
            for (s in 0..steps) {
                val frac = s.toFloat() / steps
                val x = frac * w
                val envelope = sin(frac * PI).toFloat()
                val yOff = sin(frac * PI * 2.0 * freq + radPhase * (1.2 + idx * 0.35) + phaseShift).toFloat() *
                    ampBase * ampMult * envelope
                val y = baseY + yOff
                if (s == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
            }
            wavePaint.color = withAlpha(color, (0.20f * alphaScale * 255).toInt().coerceIn(22, 90))
            wavePaint.strokeWidth = (13f - idx * 2f) * density
            canvas.drawPath(wavePath, wavePaint)
            wavePaint.color = withAlpha(color, (0.60f * alphaScale * 255).toInt().coerceIn(65, 185))
            wavePaint.strokeWidth = (3.4f - idx * 0.45f) * density
            canvas.drawPath(wavePath, wavePaint)
        }
    }

    /**
     * Cực quang 4 góc tỏa mờ (Maybach Aurora): dùng 4 RadialGradient đã tạo sẵn + Matrix transform (ZERO cấp phát).
     */
    private fun drawMaybachAurora(canvas: Canvas, w: Float, h: Float, alphaScale: Float, bassEnergy: Float) {
        val rad = phaseDeg * PI / 180.0
        val scaleBase = 0.72f + bassEnergy * 0.48f
        val maxAlpha = ((0.22f + bassEnergy * 0.32f) * alphaScale * 255).toInt().coerceIn(28, 145)

        for (idx in 0 until 4) {
            val shader = auroraShaders[idx] ?: continue
            val cx = if (idx == 1 || idx == 2) w else 0f
            val cy = if (idx == 2 || idx == 3) h else 0f
            val pulse = 0.76f + 0.24f * ((cos(rad + idx * 1.57) + 1.0) * 0.5).toFloat()
            val s = scaleBase * pulse
            auroraMatrix.reset()
            auroraMatrix.setScale(s, s)
            auroraMatrix.postTranslate(cx, cy)
            shader.setLocalMatrix(auroraMatrix)

            fillPaint.shader = shader
            fillPaint.alpha = (maxAlpha * pulse).toInt().coerceIn(20, 150)
            canvas.drawCircle(cx, cy, auroraBaseRadius * s, fillPaint)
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
        glowPaint2.strokeWidth = strokePx * 3.0f
        val inset2 = glowPaint2.strokeWidth / 2f
        rect.set(inset2, inset2, w - inset2, h - inset2)
        canvas.drawRoundRect(rect, cornerR, cornerR, glowPaint2)

        glowPaint1.color = withAlpha(color, (alphaFactor * 0.48f * 255).toInt())
        glowPaint1.strokeWidth = strokePx * 1.75f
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
        glowPaint2.alpha = (alphaFactor * 0.24f * 255).toInt().coerceIn(0, 255)
        glowPaint2.strokeWidth = strokePx * 2.9f
        val inset2 = glowPaint2.strokeWidth / 2f
        rect.set(inset2, inset2, w - inset2, h - inset2)
        canvas.drawRoundRect(rect, cornerR, cornerR, glowPaint2)

        glowPaint1.shader = shader
        glowPaint1.alpha = (alphaFactor * 0.50f * 255).toInt().coerceIn(0, 255)
        glowPaint1.strokeWidth = strokePx * 1.7f
        val inset1 = glowPaint1.strokeWidth / 2f
        rect.set(inset1, inset1, w - inset1, h - inset1)
        canvas.drawRoundRect(rect, cornerR, cornerR, glowPaint1)

        corePaint.shader = shader
        corePaint.alpha = (alphaFactor * 0.96f * 255).toInt().coerceIn(0, 255)
        corePaint.strokeWidth = strokePx
        val inset0 = strokePx / 2f
        rect.set(inset0, inset0, w - inset0, h - inset0)
        canvas.drawRoundRect(rect, cornerR, cornerR, corePaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }
}
