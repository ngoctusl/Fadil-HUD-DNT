package com.fadil.obdhud.overlay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bộ quản lý lớp phủ Viền LED 4 cạnh xuyên cảm ứng (FLAG_NOT_TOUCHABLE) + Bộ phân tích nhạc FFT thời gian thực:
 * - Bắt FFT độ phân giải cao (1024 điểm, 20Hz tối đa, SCALING_MODE_AS_PLAYED) để giữ nguyên độ tương phản nhạc nhỏ/lớn.
 * - Chia 16 dải tần logarit chuẩn tai người (45Hz -> 14.5kHz) + bù dải treble + Tự động cân bằng gain (AGC).
 * - Tách riêng 3 dải Bass (40-150Hz) / Mid (150-2200Hz) / Treble (2.2-14.5kHz) + Bộ dò nhịp trống Beat Onset (Spectral Flux).
 * - Tự động nhận biết lúc tạm dừng nhạc (đưa cột sóng & viền về trạng thái nghỉ êm tức thì).
 * - Dự phòng nhịp thông minh cho đầu OXPRO FYT nếu nhạc đi thẳng qua chip DSP ngoài Android AudioFlinger.
 */
class EdgeLedOverlayController(
    private val context: Context,
    private val prefs: PrefsManager
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var ledView: EdgeLedView? = null
    private var visualizer: Visualizer? = null
    private var lastData: TelemetryData = TelemetryData()

    @Volatile private var lastNonZeroFftMs: Long = 0L
    private var fallbackTickCount: Long = 0L
    private var fallbackRunning: Boolean = false

    // Trạng thái DSP cấp phát sẵn (ZERO cấp phát rác trong callback FFT)
    private val logBands16 = FloatArray(16)
    private var agcPeak: Float = 24f
    private var bassBaseline: Float = 0.15f
    private var prevSubBass: Float = 0f
    private var lastBeatMs: Long = 0L

    private val fallbackPulseRunnable = object : Runnable {
        override fun run() {
            if (!fallbackRunning || ledView == null) return
            val now = System.currentTimeMillis()
            val musicActive = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
            val visualizerSilent = (now - lastNonZeroFftMs) > 1800L

            if (prefs.usesAnyMusicAudio() && visualizerSilent) {
                if (musicActive) {
                    // Dự phòng cho đầu OXPRO DSP khi Visualizer(0) bị chip DSP chặn
                    fallbackTickCount++
                    val t = fallbackTickCount * 0.115
                    val kickPhase = (t % 1.5708) / 1.5708
                    val kickHit = (1.0 - kickPhase).pow(3.2).toFloat().coerceIn(0f, 1f)
                    val bass = (0.18f + 0.78f * kickHit).coerceIn(0.15f, 1f)
                    val mid = (0.22 + 0.48 * abs(sin(t * 1.35 + 0.4))).toFloat().coerceIn(0.12f, 0.92f)
                    val treble = (0.15 + 0.55 * abs(sin(t * 2.8 + 1.1))).toFloat().coerceIn(0.08f, 0.90f)
                    val beat = if (kickHit > 0.78f) kickHit else 0f
                    for (i in 0 until 16) {
                        val frac = i / 15f
                        val energy = when {
                            frac < 0.30f -> bass * (0.95f - frac * 0.3f)
                            frac < 0.70f -> mid * (0.75f + 0.25f * abs(sin(t * 1.9 + i * 0.65)).toFloat())
                            else -> treble * (0.65f + 0.35f * abs(sin(t * 3.1 - i * 0.8)).toFloat())
                        }
                        logBands16[i] = energy.coerceIn(0.04f, 1f)
                    }
                    ledView?.updateMusicSync(logBands16, bass, mid, treble, beat)
                } else {
                    // Không có nhạc: đưa về trạng thái nghỉ mảnh dịu
                    for (i in 0 until 16) logBands16[i] = 0.03f
                    ledView?.updateMusicSync(logBands16, 0.04f, 0.03f, 0.02f, 0f)
                }
            }
            mainHandler.postDelayed(this, 33L)
        }
    }

    val isShowing: Boolean
        get() = ledView != null

    fun show(): Boolean {
        if (!prefs.edgeLedEnabled) {
            hide()
            return false
        }
        if (ledView != null) {
            refreshPreferences()
            return true
        }
        if (!Settings.canDrawOverlays(context)) return false

        val view = EdgeLedView(context).apply {
            updateConfig(
                mode = prefs.edgeLedMode,
                thicknessDp = prefs.edgeLedThicknessDp,
                brightnessPct = prefs.edgeLedBrightnessPct,
                nightDimEnabled = prefs.nightDimmingEnabled,
                driveMood = prefs.driveMood,
                autoCycle = prefs.edgeLedAutoCycle,
                autoCycleSec = prefs.edgeLedAutoCycleSec,
                comboEnabled = prefs.edgeLedComboEnabled,
                selectedModes = prefs.edgeLedSelectedModes
            )
            updateTelemetry(
                alertLevel = lastData.alertLevel,
                isHeavyClimb = lastData.isHeavyClimb,
                coolantTempC = lastData.coolantTempC,
                rpm = lastData.rpm ?: 0
            )
        }

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        runCatching {
            windowManager.addView(view, params)
            ledView = view
            view.triggerWelcomeSweep(2600L)
            syncVisualizerState()
        }
        return ledView != null
    }

    fun triggerWelcomeSweep() {
        ledView?.triggerWelcomeSweep(2600L)
    }

    fun hide() {
        stopFallbackLoop()
        stopVisualizer()
        ledView?.let { v ->
            v.stopAnimation()
            runCatching { windowManager.removeView(v) }
        }
        ledView = null
    }

    fun update(data: TelemetryData) {
        lastData = data
        ledView?.updateTelemetry(
            alertLevel = data.alertLevel,
            isHeavyClimb = data.isHeavyClimb,
            coolantTempC = data.coolantTempC,
            rpm = data.rpm ?: 0
        )
    }

    fun refreshPreferences() {
        if (!prefs.edgeLedEnabled) {
            hide()
            return
        }
        if (ledView == null) {
            show()
            return
        }
        ledView?.updateConfig(
            mode = prefs.edgeLedMode,
            thicknessDp = prefs.edgeLedThicknessDp,
            brightnessPct = prefs.edgeLedBrightnessPct,
            nightDimEnabled = prefs.nightDimmingEnabled,
            driveMood = prefs.driveMood,
            autoCycle = prefs.edgeLedAutoCycle,
            autoCycleSec = prefs.edgeLedAutoCycleSec,
            comboEnabled = prefs.edgeLedComboEnabled,
            selectedModes = prefs.edgeLedSelectedModes
        )
        syncVisualizerState()
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun syncVisualizerState() {
        val wantMusic = prefs.edgeLedEnabled &&
            prefs.usesAnyMusicAudio() &&
            ledView != null
        if (wantMusic) {
            startFallbackLoop()
            if (hasAudioPermission()) {
                startVisualizer()
            }
        } else {
            stopFallbackLoop()
            stopVisualizer()
            ledView?.updateAudioLevel(0f)
        }
    }

    private fun startFallbackLoop() {
        if (fallbackRunning) return
        fallbackRunning = true
        mainHandler.removeCallbacks(fallbackPulseRunnable)
        mainHandler.post(fallbackPulseRunnable)
    }

    private fun stopFallbackLoop() {
        fallbackRunning = false
        mainHandler.removeCallbacks(fallbackPulseRunnable)
    }

    private fun startVisualizer() {
        if (visualizer != null) return
        runCatching {
            val vis = Visualizer(0)
            val range = Visualizer.getCaptureSizeRange()
            // Ưu tiên 1024 mẫu (độ phân giải ~43Hz/bin) để tách cực sắc nét Sub-Bass, Kick, Vocal & Hi-hat
            val targetSize = 1024.coerceIn(range[0], range[1])
            vis.captureSize = targetSize
            runCatching { vis.scalingMode = Visualizer.SCALING_MODE_AS_PLAYED }
            // Tốc độ lấy mẫu tối đa của Android Visualizer (20Hz = 50ms), chỉ bật FFT để giảm tối đa độ trễ
            val maxRate = Visualizer.getMaxCaptureRate().coerceAtLeast(10000)
            vis.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?,
                        waveform: ByteArray?,
                        samplingRate: Int
                    ) {
                        // Tắt waveform để tránh xung đột với FFT thời gian thực
                    }

                    override fun onFftDataCapture(
                        visualizer: Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (fft == null || fft.size < 32) return
                        processRealTimeFft(fft, samplingRate)
                    }
                },
                maxRate,
                false,
                true
            )
            vis.enabled = true
            visualizer = vis
        }.onFailure {
            stopVisualizer()
        }
    }

    private fun processRealTimeFft(fft: ByteArray, samplingRateMilliHz: Int) {
        val nBins = fft.size / 2
        if (nBins < 16) return

        // Android Visualizer truyền samplingRate theo milliHertz (vd 44100000 = 44.1kHz)
        val sampleRateHz = if (samplingRateMilliHz > 200_000) {
            samplingRateMilliHz / 1000.0
        } else {
            samplingRateMilliHz.toDouble().coerceAtLeast(44100.0)
        }
        val binHz = sampleRateHz / fft.size.toDouble()
        val maxBin = nBins - 1

        // 1. Tính năng lượng tổng + tách 3 dải chuẩn âm thanh: Bass (40-160Hz), Mid (160-2200Hz), Treble (2.2-14.5kHz)
        var rawBassSum = 0f
        var rawBassCount = 0
        var rawMidSum = 0f
        var rawMidCount = 0
        var rawTrebleSum = 0f
        var rawTrebleCount = 0
        var framePeak = 0f

        val bassStart = (40.0 / binHz).toInt().coerceIn(1, maxBin)
        val bassEnd = (165.0 / binHz).toInt().coerceIn(bassStart, maxBin)
        val midEnd = (2200.0 / binHz).toInt().coerceIn(bassEnd + 1, maxBin)
        val trebleEnd = (14500.0 / binHz).toInt().coerceIn(midEnd + 1, maxBin)

        for (k in bassStart..trebleEnd) {
            val re = fft[k * 2].toFloat()
            val im = fft[k * 2 + 1].toFloat()
            val mag = sqrt((re * re + im * im).toDouble()).toFloat()
            if (mag > framePeak) framePeak = mag
            when {
                k <= bassEnd -> {
                    rawBassSum += mag
                    rawBassCount++
                }
                k <= midEnd -> {
                    rawMidSum += mag
                    rawMidCount++
                }
                else -> {
                    rawTrebleSum += mag
                    rawTrebleCount++
                }
            }
        }

        // Nếu tín hiệu hoàn toàn im lặng (tạm dừng nhạc hoặc khoảng lặng)
        if (framePeak < 1.8f) {
            val now = System.currentTimeMillis()
            // Nếu Visualizer vừa có nhạc thực (tức là không bị DSP chặn), hạ cột sóng & viền về nghỉ ngay lập tức
            if (now - lastNonZeroFftMs <= 1800L) {
                for (i in 0 until 16) logBands16[i] = 0.02f
                ledView?.updateMusicSync(logBands16, 0.03f, 0.02f, 0.02f, 0f)
            }
            return
        }

        val now = System.currentTimeMillis()
        lastNonZeroFftMs = now

        // 2. Tự động cân bằng âm lượng AGC (nhạc nhỏ hay nhạc lớn đều lên đủ biên độ đẹp, không bẹt)
        agcPeak = if (framePeak > agcPeak) {
            agcPeak * 0.65f + framePeak * 0.35f
        } else {
            (agcPeak * 0.985f).coerceAtLeast(16f)
        }
        val normDiv = agcPeak.coerceAtLeast(16f)

        // 3. Ánh xạ 16 dải tần Logarit (45Hz -> 14.5kHz) + bù dải cao + nén dB mượt mà
        val minFreq = 45.0
        val maxFreq = 14500.0
        val logRatio = ln(maxFreq / minFreq)
        for (b in 0 until 16) {
            val f0 = minFreq * kotlin.math.exp(logRatio * (b / 16.0))
            val f1 = minFreq * kotlin.math.exp(logRatio * ((b + 1) / 16.0))
            val k0 = (f0 / binHz).toInt().coerceIn(1, maxBin)
            val k1 = (f1 / binHz).toInt().coerceIn(k0, maxBin)

            var bandMax = 0f
            var bandSum = 0f
            val count = (k1 - k0 + 1).coerceAtLeast(1)
            for (k in k0..k1) {
                val re = fft[k * 2].toFloat()
                val im = fft[k * 2 + 1].toFloat()
                val mag = sqrt((re * re + im * im).toDouble()).toFloat()
                if (mag > bandMax) bandMax = mag
                bandSum += mag
            }
            // Pha trộn 65% đỉnh + 35% trung bình để giữ sắc nét từng nốt nhạc & tránh nhiễu
            val blended = bandMax * 0.65f + (bandSum / count) * 0.35f
            // Bù suy hao dải cao (-6dB/quãng tám trong nhạc thực tế)
            val trebleTilt = 1.0f + b * 0.16f
            val scaled = ((blended * trebleTilt) / normDiv).coerceAtLeast(0f)
            val curved = (ln(1.0 + scaled * 4.2) / ln(5.2)).toFloat().coerceIn(0.03f, 1f)
            logBands16[b] = curved
        }

        // 4. Tính năng lượng chuẩn hóa 3 dải + Bộ dò nhịp trống Beat Onset (Spectral Flux)
        val bassAvg = if (rawBassCount > 0) rawBassSum / rawBassCount else 0f
        val midAvg = if (rawMidCount > 0) rawMidSum / rawMidCount else 0f
        val trebleAvg = if (rawTrebleCount > 0) rawTrebleSum / rawTrebleCount else 0f

        val bassNorm = (ln(1.0 + (bassAvg / normDiv) * 4.8) / ln(5.8)).toFloat().coerceIn(0.03f, 1f)
        val midNorm = (ln(1.0 + (midAvg * 1.65f / normDiv) * 4.4) / ln(5.4)).toFloat().coerceIn(0.02f, 1f)
        val trebleNorm = (ln(1.0 + (trebleAvg * 2.8f / normDiv) * 4.2) / ln(5.2)).toFloat().coerceIn(0.02f, 1f)

        val bassFlux = (bassNorm - prevSubBass).coerceAtLeast(0f)
        prevSubBass = bassNorm
        bassBaseline = bassBaseline * 0.90f + bassNorm * 0.10f

        var beatPulse = 0f
        if (bassNorm > bassBaseline * 1.22f && bassFlux > 0.045f && (now - lastBeatMs) >= 110L) {
            lastBeatMs = now
            beatPulse = ((bassNorm - bassBaseline) * 2.4f + 0.55f).coerceIn(0.50f, 1f)
        }

        ledView?.updateMusicSync(logBands16, bassNorm, midNorm, trebleNorm, beatPulse)
    }

    private fun stopVisualizer() {
        visualizer?.let { v ->
            runCatching { v.enabled = false }
            runCatching { v.release() }
        }
        visualizer = null
    }
}
