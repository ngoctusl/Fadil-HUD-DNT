package com.fadil.obdhud.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.PorterDuff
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
    private var modeBrightnessMap: Map<EdgeLedMode, Int> = emptyMap()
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

    @Volatile private var targetAudioLevel: Float = 0f
    @Volatile private var targetMidLevel: Float = 0f
    @Volatile private var targetTrebleLevel: Float = 0f
    @Volatile private var pendingBeatPulse: Float = 0f

    private var smoothedAudioLevel: Float = 0f
    private var smoothedMidLevel: Float = 0f
    private var smoothedTrebleLevel: Float = 0f
    private var activeBeatPulse: Float = 0f
    private var phaseDeg: Float = 0f
    private var animRunning: Boolean = false
    private var lastFrameMs: Long = 0L

    // Phổ 96 nốt nhạc độc lập (gấp 3 lần bản 32 cột — mỗi cột tương ứng 1 nốt nhạc semitone)
    private val bandCount = 96
    // Bảng tra cố định tính sẵn 1 lần duy nhất (cắt ~80,000 phép exp/sin/cos mỗi giây)
    private val eqCenterLiftLut = FloatArray(96) { i ->
        val fracBar = i / 95f
        0.86f + 0.32f * exp(-((fracBar - 0.5f) / 0.26f).pow(2))
    }
    private val silkShapeLut = FloatArray(64) { i ->
        val frac = i / 63f
        val edgeTaper = sin(frac * PI).toFloat()
        val centerFocus = 1.0f + 0.85f * exp(-((frac - 0.5f) / 0.22f).pow(2))
        edgeTaper * centerFocus
    }
    private val silkHarmonicLut = Array(7) { layer ->
        val harmonicRank = if (layer < 4) 0 else 1
        FloatArray(64) { i ->
            if (harmonicRank == 0) 1.0f
            else {
                val frac = i / 63f
                0.84f + 0.24f * cos(frac * 9.0 + layer * 0.7).toFloat()
            }
        }
    }
    private fun fastTanh(x: Float): Float {
        if (x < -3f) return -1f
        if (x > 3f) return 1f
        val x2 = x * x
        return x * (27f + x2) / (27f + 9f * x2)
    }
    private val targetBands = FloatArray(bandCount) { 0f }
    private val smoothBands = FloatArray(bandCount) { 0f }
    private val peakBands = FloatArray(bandCount) { 0f }
    private val peakVel = FloatArray(bandCount) { 0f }
    private val peakHoldSec = FloatArray(bandCount) { 0f }
    private val targetWaveform = FloatArray(64) { 0f }
    private val smoothWaveform = FloatArray(64) { 0f }

    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private val barRect = RectF()
    private val shaderMatrix = Matrix()
    private val auroraMatrix = Matrix()
    private val wavePath = Path()

    // 7 sợi sóng âm thanh neon 7 màu tối ưu CPU/GPU (giảm ~62% tải so với 18 sợi — ZERO cấp phát trong onDraw)
    private val silkColors = intArrayOf(
        0xFF00F5FF.toInt(), // 0: Cyan điện tử (Sợi trung tâm chủ lực)
        0xFFA855F7.toInt(), // 1: Tím Neon
        0xFFEC4899.toInt(), // 2: Hồng Magenta
        0xFFFACC15.toInt(), // 3: Vàng Kim Maybach
        0xFF10B981.toInt(), // 4: Xanh Ngọc Emerald
        0xFF38BDF8.toInt(), // 5: Xanh Sky
        0xFFFB923C.toInt()  // 6: Cam Sunset
    )
    private val silkYOffsetsDp = floatArrayOf(
        0f, 3.0f, -4.0f, 6.5f, -8.0f, 10.0f, -12.0f
    )
    private val silkAmpMults = floatArrayOf(
        1.25f, 1.14f, 1.30f, 1.04f, 0.96f, 0.88f, 0.82f
    )
    private val silkIdxShifts = intArrayOf(
        0, 2, 4, 1, 3, 5, 7
    )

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
    private val filamentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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
    private var eqSegmentedShader: Shader? = null
    private var eqSegStepPx: Int = 6
    private var eqLineGradient: LinearGradient? = null
    private var auroraBaseRadius = 240f
    private val auroraShaders = arrayOfNulls<RadialGradient>(4)

    private val musicColors = intArrayOf(
        0xFF22D3EE.toInt(),
        0xFF2563EB.toInt(),
        0xFF8B5CF6.toInt(),
        0xFFF43F5E.toInt(),
        0xFF06B6D4.toInt(),
        0xFF22D3EE.toInt()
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

            // Bắt nhịp trống tức thời (attack cực nhanh 40Hz cho bass & beatPulse, hạ mượt theo nhạc)
            val incomingBeat = pendingBeatPulse
            if (incomingBeat > activeBeatPulse) {
                activeBeatPulse = incomingBeat
            }
            pendingBeatPulse = 0f
            activeBeatPulse *= exp(-10.5f * dtSec)
            if (activeBeatPulse < 0.01f) activeBeatPulse = 0f

            val targetBass = targetAudioLevel
            val rateBass = if (targetBass > smoothedAudioLevel) 40f else 8.5f
            smoothedAudioLevel += (targetBass - smoothedAudioLevel) * (1f - exp(-rateBass * dtSec)).coerceIn(0.08f, 0.98f)

            val tMid = targetMidLevel
            val rateMid = if (tMid > smoothedMidLevel) 32f else 9.0f
            smoothedMidLevel += (tMid - smoothedMidLevel) * (1f - exp(-rateMid * dtSec)).coerceIn(0.08f, 0.96f)

            val tTreble = targetTrebleLevel
            val rateTreble = if (tTreble > smoothedTrebleLevel) 36f else 11.0f
            smoothedTrebleLevel += (tTreble - smoothedTrebleLevel) * (1f - exp(-rateTreble * dtSec)).coerceIn(0.08f, 0.96f)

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
            val needEqBands = activeModes.contains(EdgeLedMode.MUSIC_EQ_OVERLAY) ||
                activeModes.contains(EdgeLedMode.MUSIC_WAVE_OVERLAY)
            val needWave = activeModes.contains(EdgeLedMode.MUSIC_WAVE_OVERLAY)

            // Chỉ cập nhật 96 cột Equalizer khi chế độ Equalizer hoặc Silk Wave đang bật
            var anyBandActive = false
            if (needEqBands) {
                val riseAlpha = (1f - exp(-36f * dtSec)).coerceIn(0.12f, 0.98f)
                val fallAlpha = (1f - exp(-9.5f * dtSec)).coerceIn(0.05f, 0.85f)
                for (i in 0 until bandCount) {
                    val tb = targetBands[i]
                    val cur = smoothBands[i]
                    val next = cur + (tb - cur) * (if (tb > cur) riseAlpha else fallAlpha)
                    smoothBands[i] = next
                    if (next >= 0.02f) anyBandActive = true

                    if (next >= peakBands[i]) {
                        peakBands[i] = next
                        peakVel[i] = 0f
                        peakHoldSec[i] = 0.125f
                    } else if (peakHoldSec[i] > 0f) {
                        peakHoldSec[i] = (peakHoldSec[i] - dtSec).coerceAtLeast(0f)
                        anyBandActive = true
                    } else {
                        peakVel[i] = (peakVel[i] + 2.05f * dtSec).coerceAtMost(1.55f)
                        val pNext = (peakBands[i] - peakVel[i] * dtSec).coerceAtLeast(next)
                        peakBands[i] = pNext
                        if (pNext >= 0.04f) anyBandActive = true
                    }
                }
            }

            // Chỉ cập nhật 64 điểm sóng âm khi Silk Wave đang bật
            if (needWave) {
                val waveAlpha = (1f - exp(-44f * dtSec)).coerceIn(0.20f, 0.98f)
                for (i in 0 until 64) {
                    smoothWaveform[i] += (targetWaveform[i] - smoothWaveform[i]) * waveAlpha
                }
            }

            val hasComet = activeModes.contains(EdgeLedMode.VIP_STROBE_BEAM)
            val hasMusic = activeModes.any { it.usesMusicAudio }
            val degPerSec = when {
                alertLevel == AlertLevel.DANGER -> 280f
                alertLevel == AlertLevel.WARNING -> 150f
                hasComet -> 6f + smoothedAudioLevel * 280f + activeBeatPulse * 300f
                hasMusic -> 3f + smoothedAudioLevel * 205f + activeBeatPulse * 180f
                else -> 48f
            }
            phaseDeg = (phaseDeg + degPerSec * dtSec) % 360f

            invalidate()
            // Nhịp khung hình thông minh: ngủ ~12fps khi im lặng, ~38fps khi Combo 3+ chế độ nặng, 60fps khi 1-2 chế độ
            val isWelcome = nowWall < welcomeUntilMs
            val isQuietMusic = alertLevel == AlertLevel.NORMAL && !isWelcome && hasMusic &&
                smoothedAudioLevel < 0.015f && smoothedMidLevel < 0.015f &&
                smoothedTrebleLevel < 0.015f && activeBeatPulse < 0.015f && !anyBandActive
            when {
                isQuietMusic -> postOnAnimationDelayed(this, 80L)
                activeModes.size >= 3 && alertLevel == AlertLevel.NORMAL -> postOnAnimationDelayed(this, 26L)
                else -> postOnAnimation(this)
            }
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
        selectedModes: List<EdgeLedMode> = emptyList(),
        modeBrightnessMap: Map<EdgeLedMode, Int> = emptyMap()
    ) {
        this.mode = mode
        this.thicknessDp = thicknessDp.toFloat().coerceIn(3f, 14f)
        this.brightnessPct = brightnessPct.coerceIn(25, 300)
        this.modeBrightnessMap = modeBrightnessMap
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
        updateMusicSync(bands, null, overallLevel, overallLevel * 0.8f, overallLevel * 0.6f, 0f)
    }

    /**
     * Đồng bộ trực tiếp luồng nhạc số Android: 32 dải nốt nhạc độc lập (Trầm bên trái -> Trung/Giọng hát giữa -> Cao bên phải),
     * sóng âm oscilloscope 64 điểm thực tế, cùng Bass/Mid/Treble và nhịp trống beatPulse.
     */
    fun updateMusicSync(
        bands: FloatArray,
        waveform: FloatArray?,
        bassLevel: Float,
        midLevel: Float,
        trebleLevel: Float,
        beatPulse: Float
    ) {
        targetAudioLevel = bassLevel.coerceIn(0f, 1f)
        targetMidLevel = midLevel.coerceIn(0f, 1f)
        targetTrebleLevel = trebleLevel.coerceIn(0f, 1f)
        if (beatPulse > pendingBeatPulse) {
            pendingBeatPulse = beatPulse.coerceIn(0f, 1f)
        }
        if (bands.isNotEmpty()) {
            for (i in 0 until bandCount) {
                val srcIdx = (i * bands.size / bandCount).coerceIn(0, bands.size - 1)
                targetBands[i] = bands[srcIdx].coerceIn(0f, 1f)
            }
        }
        if (waveform != null && waveform.size >= 64) {
            for (i in 0 until 64) {
                targetWaveform[i] = waveform[i].coerceIn(-1f, 1f)
            }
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

    private var cachedNightHour: Boolean = false
    private var lastNightHourCheckMs: Long = 0L

    private fun isNightHour(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastNightHourCheckMs >= 60_000L || lastNightHourCheckMs == 0L) {
            lastNightHourCheckMs = now
            val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            cachedNightHour = (h >= 18 || h < 6)
        }
        return cachedNightHour
    }

    private fun ensureShaders(w: Float, h: Float) {
        if (cachedSweepW == width && cachedSweepH == height && musicSweep != null) return
        cachedSweepW = width
        cachedSweepH = height
        musicSweep = SweepGradient(w / 2f, h / 2f, musicColors, null)
        cometSweep = SweepGradient(w / 2f, h / 2f, cometColors, cometStops)
        val grad = LinearGradient(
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
        eqGradient = grad
        val segStepPx = ((3.2f + 1.6f) * density).toInt().coerceAtLeast(4)
        val segGapPx = (1.6f * density).toInt().coerceIn(1, segStepPx - 2)
        eqSegStepPx = segStepPx
        val segBmp = Bitmap.createBitmap(1, segStepPx, Bitmap.Config.ARGB_8888)
        for (py in 0 until segStepPx) {
            segBmp.setPixel(0, py, if (py < segGapPx) Color.TRANSPARENT else Color.WHITE)
        }
        val segMask = BitmapShader(segBmp, Shader.TileMode.CLAMP, Shader.TileMode.REPEAT)
        val segMatrix = Matrix().apply {
            setTranslate(0f, (h - 10f * density) - segStepPx.toFloat())
        }
        segMask.setLocalMatrix(segMatrix)
        eqSegmentedShader = ComposeShader(grad, segMask, PorterDuff.Mode.DST_IN)
        eqLineGradient = LinearGradient(
            0f, 0f, w, 0f,
            intArrayOf(0xDD00F5FF.toInt(), 0xFF00F5FF.toInt(), 0xFFA855F7.toInt(), 0xFFEC4899.toInt(), 0xDDEC4899.toInt()),
            floatArrayOf(0f, 0.22f, 0.5f, 0.78f, 1f),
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
                    val modeBoost = (modeBrightnessMap[m] ?: 100).coerceIn(25, 300) / 100f
                    val effectiveAlpha = (baseAlpha * layerScale * modeBoost).coerceIn(0.15f, 3.0f)
                    drawSingleMode(
                        canvas = canvas,
                        targetMode = m,
                        w = w,
                        h = h,
                        cornerR = cornerR,
                        baseStrokePx = baseStrokePx,
                        baseAlpha = effectiveAlpha,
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
        // Năng lượng bass + xung nhịp trống Beat Onset giúp viền co giãn mỏng-dày & bừng sáng đúng từng cú đập trống
        val bassEnergy = (smoothedAudioLevel.coerceIn(0f, 1f).pow(1.15f) * 0.72f + activeBeatPulse * 0.48f).coerceIn(0f, 1f)

        when (targetMode) {
            EdgeLedMode.MUSIC_REACTIVE -> {
                val sweep = musicSweep ?: return
                shaderMatrix.setRotate(phaseDeg, w / 2f, h / 2f)
                sweep.setLocalMatrix(shaderMatrix)
                // Im lặng -> viền siêu mảnh dịu (0.26x, mờ 0.10x); Đúng cú đập trống -> bung dày (2.40x) & lõi quang học bừng sáng
                val dynThicknessScale = (0.26f + bassEnergy * 2.14f) * nightScale
                val dynAlpha = ((0.10f + bassEnergy * 0.90f) * baseAlpha * nightScale).coerceIn(0.08f, 3.0f)
                val filamentStrength = (bassEnergy * 0.55f + activeBeatPulse * 0.65f).coerceIn(0f, 1f)
                drawShaderGlow(canvas, w, h, cornerR, sweep, baseStrokePx * dynThicknessScale, dynAlpha, filamentStrength)
            }
            EdgeLedMode.MUSIC_EQ_OVERLAY -> {
                if (!skipBorderBackdrop) {
                    val sweep = musicSweep ?: return
                    shaderMatrix.setRotate(phaseDeg, w / 2f, h / 2f)
                    sweep.setLocalMatrix(shaderMatrix)
                    val borderScale = (0.35f + bassEnergy * 0.85f) * nightScale
                    val borderAlpha = ((0.16f + bassEnergy * 0.44f) * baseAlpha * nightScale).coerceIn(0.10f, 1.85f)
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
                    val borderAlpha = ((0.14f + bassEnergy * 0.40f) * baseAlpha * nightScale).coerceIn(0.10f, 1.70f)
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
                val dynAlpha = ((0.28f + bassEnergy * 0.72f) * baseAlpha * nightScale).coerceIn(0.18f, 3.0f)
                val filamentStrength = (bassEnergy * 0.45f + activeBeatPulse * 0.75f).coerceIn(0f, 1f)
                drawShaderGlow(canvas, w, h, cornerR, comet, baseStrokePx * dynScale, dynAlpha, filamentStrength)
            }
            EdgeLedMode.ENGINE_AMBIENT -> {
                if (driveMood == DriveMood.NIGHT_CALM) {
                    val calmAlpha = ((0.28f + 0.12f * pulse01) * baseAlpha).coerceIn(0.22f, 2.4f)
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
                    val intensity = ((0.35f + rpmBoost * 0.48f + pulse01 * 0.12f) * baseAlpha).coerceIn(0.18f, 3.0f)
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
        val marginX = 0f
        val usableW = w
        val slotW = usableW / bandCount
        val barW = (slotW * 0.80f).coerceAtLeast(1.5f * density)
        val maxBarH = h * 0.27f
        val baseY = h - 10f * density

        val segH = 3.2f * density
        val segGap = 1.6f * density
        val segStep = segH + segGap
        val segRadius = 1.3f * density

        // 1. Đường chân sáng neon mảnh dọc đáy màn hình bừng nhẹ theo nhịp trống
        linePaint.shader = eqLineGradient
        linePaint.strokeWidth = (1.6f + bassEnergy * 2.2f) * density
        linePaint.alpha = ((0.28f + bassEnergy * 0.62f) * alphaScale * 255).toInt().coerceIn(32, 255)
        canvas.drawLine(marginX, baseY + 2f * density, w - marginX, baseY + 2f * density, linePaint)

        // 1b. Bóng phản chiếu mặt kính mờ dưới đường chân (tạo chiều sâu nổi 3D cao cấp)
        fillPaint.shader = eqGradient
        val reflectAlpha = ((0.12f + bassEnergy * 0.14f) * alphaScale * 255).toInt().coerceIn(14, 175)
        fillPaint.alpha = reflectAlpha
        val maxReflectH = 9.5f * density
        for (i in 0 until bandCount) {
            val lvl = smoothBands[i]
            if (lvl < 0.025f) continue
            val refH = (lvl * maxReflectH).coerceAtLeast(2.0f * density)
            val left = marginX + i * slotW + (slotW - barW) / 2f
            canvas.drawRect(left, baseY + 3.5f * density, left + barW, baseY + 3.5f * density + refH, fillPaint)
        }

        // 2. Quầng phát sáng mờ phía sau cột sóng (dùng LUT + drawRect nhẹ GPU tối đa)
        val glowAlpha = ((0.10f + bassEnergy * 0.16f) * alphaScale * 255).toInt().coerceIn(14, 200)
        fillPaint.alpha = glowAlpha
        val glowPad = 2.0f * density
        for (i in 0 until bandCount) {
            val lvl = smoothBands[i]
            if (lvl < 0.025f) continue
            val bh = (lvl * maxBarH * eqCenterLiftLut[i]).coerceIn(segH, h * 0.36f)
            val left = marginX + i * slotW + (slotW - barW) / 2f
            canvas.drawRect(left - glowPad, baseY - bh - glowPad, left + barW + glowPad, baseY, fillPaint)
        }

        // 3. 96 cột phân đốt LED bằng ComposeShader + drawRect (nhẹ GPU hơn drawRoundRect ~45%)
        fillPaint.shader = eqSegmentedShader ?: eqGradient
        val segBaseAlpha = ((0.52f + bassEnergy * 0.36f) * alphaScale * 255).toInt().coerceIn(58, 255)
        fillPaint.alpha = segBaseAlpha
        val segStepF = eqSegStepPx.toFloat().coerceAtLeast(segStep)
        for (i in 0 until bandCount) {
            val lvl = smoothBands[i]
            if (lvl < 0.025f) continue
            val bh = (lvl * maxBarH * eqCenterLiftLut[i]).coerceIn(segStepF, h * 0.36f)
            val segCount = (bh / segStepF).toInt().coerceIn(1, 36)
            val snappedH = segCount * segStepF
            val left = marginX + i * slotW + (slotW - barW) / 2f
            canvas.drawRect(left, baseY - snappedH, left + barW, baseY, fillPaint)
        }

        // 4. Đỉnh laser mảnh phát quang đồng bộ màu gradient neon (bỏ lớp halo thừa -> giảm tới 96 lệnh vẽ/khung)
        val peakH = 1.65f * density
        val peakInset = (barW * 0.10f).coerceAtMost(1.5f * density)
        fillPaint.shader = eqGradient
        for (i in 0 until bandCount) {
            val pFrac = peakBands[i]
            if (pFrac < 0.05f) continue
            val fade = ((pFrac - 0.05f) / 0.20f).coerceIn(0f, 1f)
            val left = marginX + i * slotW + (slotW - barW) / 2f
            val py = baseY - (pFrac * maxBarH * eqCenterLiftLut[i]).coerceIn(segH, h * 0.36f) - peakH - 2.0f * density

            fillPaint.alpha = ((0.70f + bassEnergy * 0.26f) * alphaScale * fade * 255).toInt().coerceIn(0, 255)
            canvas.drawRect(left + peakInset, py, left + barW - peakInset, py + peakH, fillPaint)

            if (pFrac > 0.38f) {
                val coreInset = barW * 0.28f
                val coreAlpha = ((0.38f + pFrac * 0.35f) * alphaScale * fade * 255).toInt().coerceIn(0, 255)
                peakPaint.color = withAlpha(0xFFFFFFFF.toInt(), coreAlpha)
                canvas.drawRect(left + coreInset, py + 0.25f * density, left + barW - coreInset, py + peakH - 0.25f * density, peakPaint)
            }
        }
    }

    /**
     * 3 dải sóng âm lụa mờ phát quang uốn lượn dọc phần dưới màn hình (ZERO cấp phát bộ nhớ).
     */
    /**
     * Sóng âm Oscilloscope THỰC TẾ 64 điểm từ luồng nhạc Android (TUYỆT ĐỐI KHÔNG VẼ HÀM SIN GIẢ LẬP):
     * - Im lặng: đường sáng mảnh nằm phẳng yên tĩnh.
     * - Có nhạc: vẽ trực tiếp hình dạng dao động thực của từng nốt nhạc, giọng hát và nhạc cụ.
     */
    private fun drawTranslucentSilkWaves(canvas: Canvas, w: Float, h: Float, alphaScale: Float) {
        val baseY = h * 0.72f
        val maxAmp = h * 0.25f // Biên độ cơ sở cân đối, gọn mắt kết hợp nhấn nhẹ khu trung tâm
        val energy = maxOf(smoothedAudioLevel, smoothedMidLevel, smoothedTrebleLevel, activeBeatPulse)

        // Khi im lặng hoàn toàn -> chỉ giữ 1 tia mảnh dịu để nhẹ GPU
        val activeLayers = if (energy < 0.025f) 1 else silkColors.size

        // Vẽ ngược từ sợi 17 -> 0 để 3 sợi chủ lực nằm sắc nét nhất trên cùng
        for (layer in (activeLayers - 1) downTo 0) {
            val color = silkColors[layer]
            val yCenter = baseY + silkYOffsetsDp[layer] * density
            val ampScale = silkAmpMults[layer]
            val idxShift = silkIdxShifts[layer]
            val group = layer % 6
            val harmonicRank = if (layer < 4) 0 else 1 // 0: 4 sợi chủ lực sắc nét, 1: 3 sợi hòa âm mềm

            val layerEnergy = when (group) {
                0 -> energy
                1 -> (energy * 0.88f + smoothedMidLevel * 0.28f).coerceIn(0f, 1f)
                2 -> (smoothedAudioLevel * 0.90f + activeBeatPulse * 0.50f).coerceIn(0f, 1f)
                3 -> smoothedMidLevel
                4 -> smoothedTrebleLevel
                else -> (smoothedAudioLevel * 0.48f + smoothedTrebleLevel * 0.48f + activeBeatPulse * 0.45f).coerceIn(0f, 1f)
            }
            if (layer > 0 && layerEnergy < 0.025f) continue

            wavePath.reset()
            var prevX = 0f
            var prevY = yCenter
            val harmonicRow = silkHarmonicLut[layer.coerceIn(0, silkHarmonicLut.lastIndex)]
            val xStep = w / 63f
            val ampFactor = maxAmp * ampScale
            val phaseSign = if (harmonicRank == 1) -1f else 1f
            for (i in 0 until 64) {
                val x = i * xStep
                val wIdx = (i + idxShift) and 63
                val wPrev = (wIdx - 1) and 63
                val wNext = (wIdx + 1) and 63
                val raw = (smoothWaveform[wIdx] * 1.75f).coerceIn(-1.35f, 1.35f)
                val rawPrev = (smoothWaveform[wPrev] * 1.75f).coerceIn(-1.35f, 1.35f)
                val rawNext = (smoothWaveform[wNext] * 1.75f).coerceIn(-1.35f, 1.35f)
                val bandIdx = ((i * bandCount) shr 6).coerceIn(0, bandCount - 1)
                val bandBoost = 0.65f + smoothBands[bandIdx] * 1.05f
                val harmonicRipple = harmonicRow[i]

                val baseSample = when (group) {
                    0 -> raw * bandBoost
                    1 -> -raw * 0.95f
                    2 -> ((rawPrev + raw * 2f + rawNext) * 0.25f) * (0.75f + smoothedAudioLevel * 0.90f)
                    3 -> raw * (0.55f + smoothBands[(bandIdx / 2 + 18).coerceIn(0, bandCount - 1)] * 1.10f)
                    4 -> ((raw - rawPrev * 0.52f) * 1.25f).coerceIn(-1.4f, 1.4f)
                    else -> -((rawPrev + raw) * 0.5f) * (0.65f + activeBeatPulse * 0.85f)
                }
                val shaped = fastTanh(baseSample * phaseSign * harmonicRipple * 0.88f)
                val y = (yCenter + shaped * ampFactor * silkShapeLut[i]).coerceIn(h * 0.22f, h - 6f * density)

                if (i == 0) {
                    wavePath.moveTo(x, y)
                } else {
                    val midX = (prevX + x) * 0.5f
                    val midY = (prevY + y) * 0.5f
                    wavePath.quadTo(prevX, prevY, midX, midY)
                }
                prevX = x
                prevY = y
            }
            wavePath.lineTo(w, yCenter)

            val boost = (0.24f + layerEnergy * 0.76f).coerceIn(0.18f, 1f)
            val layerWeight = when (harmonicRank) {
                0 -> if (layer <= 2) 1.0f else 0.78f
                1 -> 0.56f
                else -> 0.42f
            }

            // Quầng phát sáng mềm nhẹ cho 3 sợi chủ lực (tiết kiệm GPU tối đa ở 60fps)
            if (layer < 3) {
                wavePaint.color = withAlpha(color, (0.14f * layerWeight * alphaScale * boost * 255).toInt().coerceIn(8, 190))
                wavePaint.strokeWidth = (if (layer == 0) 8.5f else 5.8f) * density
                canvas.drawPath(wavePath, wavePaint)
            }

            // Lõi sợi sóng neon thanh mảnh sắc nét
            wavePaint.color = withAlpha(color, (0.76f * layerWeight * alphaScale * boost * 255).toInt().coerceIn(22, 255))
            wavePaint.strokeWidth = when {
                layer == 0 -> 2.5f * density
                harmonicRank == 0 -> 1.8f * density
                harmonicRank == 1 -> 1.35f * density
                else -> 1.05f * density
            }
            canvas.drawPath(wavePath, wavePaint)

            // Lõi quang trắng-xanh bừng sáng trên sợi chính khi nhạc lên cao trào
            if (layer == 0 && energy > 0.14f) {
                wavePaint.color = withAlpha(0xFFE0F7FA.toInt(), (energy * 0.72f * alphaScale * 255).toInt().coerceIn(18, 255))
                wavePaint.strokeWidth = 1.0f * density
                canvas.drawPath(wavePath, wavePaint)
            }
        }
    }

    /**
     * Cực quang 4 góc tỏa mờ (Maybach Aurora): dùng 4 RadialGradient đã tạo sẵn + Matrix transform (ZERO cấp phát).
     */
    private fun drawMaybachAurora(canvas: Canvas, w: Float, h: Float, alphaScale: Float, bassEnergy: Float) {
        val rad = phaseDeg * PI / 180.0
        val scaleBase = 0.72f + bassEnergy * 0.48f
        val maxAlpha = ((0.22f + bassEnergy * 0.32f) * alphaScale * 255).toInt().coerceIn(28, 255)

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
            fillPaint.alpha = (maxAlpha * pulse).toInt().coerceIn(20, 255)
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
        alphaFactor: Float,
        filamentStrength: Float = 0f
    ) {
        glowPaint2.shader = shader
        glowPaint2.alpha = (alphaFactor * 0.22f * 255).toInt().coerceIn(0, 255)
        glowPaint2.strokeWidth = strokePx * 3.0f
        val inset2 = glowPaint2.strokeWidth / 2f
        rect.set(inset2, inset2, w - inset2, h - inset2)
        canvas.drawRoundRect(rect, cornerR, cornerR, glowPaint2)

        glowPaint1.shader = shader
        glowPaint1.alpha = (alphaFactor * 0.48f * 255).toInt().coerceIn(0, 255)
        glowPaint1.strokeWidth = strokePx * 1.7f
        val inset1 = glowPaint1.strokeWidth / 2f
        rect.set(inset1, inset1, w - inset1, h - inset1)
        canvas.drawRoundRect(rect, cornerR, cornerR, glowPaint1)

        corePaint.shader = shader
        corePaint.alpha = (alphaFactor * 0.95f * 255).toInt().coerceIn(0, 255)
        corePaint.strokeWidth = strokePx
        val inset0 = strokePx / 2f
        rect.set(inset0, inset0, w - inset0, h - inset0)
        canvas.drawRoundRect(rect, cornerR, cornerR, corePaint)

        // Lõi sợi quang trắng-xanh mảnh bừng sáng đúng khoảnh khắc trống đập (kiểu đèn nội thất Maybach/Ambilight)
        if (filamentStrength > 0.08f) {
            val filAlpha = (filamentStrength * alphaFactor * 0.68f * 255).toInt().coerceIn(0, 255)
            filamentPaint.color = withAlpha(0xFFE0F7FA.toInt(), filAlpha)
            filamentPaint.strokeWidth = (strokePx * 0.26f).coerceIn(1.2f * density, 2.8f * density)
            val insetF = filamentPaint.strokeWidth / 2f + 0.5f * density
            rect.set(insetF, insetF, w - insetF, h - insetF)
            canvas.drawRoundRect(rect, cornerR, cornerR, filamentPaint)
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }
}
