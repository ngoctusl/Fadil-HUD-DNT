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
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Bộ quản lý Viền LED 4 cạnh & Phổ nhạc trực tiếp từ luồng âm thanh Android (Visualizer(0)):
 * - Lấy thẳng tín hiệu nhạc số từ Android Audio Output Mix (KHÔNG qua mic, KHÔNG chạy FFT phần mềm nặng CPU,
 *   TUYỆT ĐỐI KHÔNG dùng vòng lặp sin(t) giả lập).
 * - Tận dụng FFT phần cứng 1024 điểm (SCALING_MODE_AS_PLAYED) chia 32 dải tần nốt nhạc độc lập (45Hz -> 14.5kHz)
 *   cùng sóng âm oscilloscope 64 điểm thực tế, nhẹ máy tối đa.
 * - Tự động nhận biết khoảng lặng/tạm dừng để đưa toàn bộ hiệu ứng về nghỉ êm tức thì; tự gắn lại Visualizer
 *   nếu phiên âm thanh hệ thống thay đổi.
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

    @Volatile private var lastRealAudioMs: Long = 0L
    @Volatile private var isRestingSilent: Boolean = true
    private var watchdogRunning: Boolean = false

    // Bộ đệm cấp phát sẵn một lần duy nhất (ZERO cấp phát rác)
    private val bands32 = FloatArray(32)
    private val waveform64 = FloatArray(64)
    private val zeroBands32 = FloatArray(32)
    private val zeroWave64 = FloatArray(64)

    // Bảng biên tần số logarit 32 dải tính sẵn để tránh gọi exp() lặp lại mỗi khung hình
    private val logFreqEdges = DoubleArray(33) { b ->
        45.0 * exp(ln(14500.0 / 45.0) * (b / 32.0))
    }

    private var agcPeak: Float = 20f
    private var bassBaseline: Float = 0.12f
    private var prevSubBass: Float = 0f
    private var lastBeatMs: Long = 0L

    // Watchdog siêu nhẹ (250ms/lần): hạ về 0 tức thì khi nhạc dừng, và tự gắn lại Visualizer nếu chưa gắn được
    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!watchdogRunning || ledView == null) return
            val now = System.currentTimeMillis()
            if (visualizer == null && hasAudioPermission()) {
                val musicActive = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
                if (musicActive) startVisualizer()
            }
            if (!isRestingSilent && (now - lastRealAudioMs) > 260L) {
                isRestingSilent = true
                bassBaseline = 0.10f
                prevSubBass = 0f
                ledView?.updateMusicSync(zeroBands32, zeroWave64, 0f, 0f, 0f, 0f)
            }
            mainHandler.postDelayed(this, 250L)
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
            view.triggerWelcomeSweep(1800L)
            syncVisualizerState()
        }
        return ledView != null
    }

    fun triggerWelcomeSweep() {
        ledView?.triggerWelcomeSweep(1800L)
    }

    fun hide() {
        stopWatchdog()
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
            startWatchdog()
            if (hasAudioPermission()) {
                startVisualizer()
            }
        } else {
            stopWatchdog()
            stopVisualizer()
            isRestingSilent = true
            ledView?.updateMusicSync(zeroBands32, zeroWave64, 0f, 0f, 0f, 0f)
        }
    }

    private fun startWatchdog() {
        if (watchdogRunning) return
        watchdogRunning = true
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.post(watchdogRunnable)
    }

    private fun stopWatchdog() {
        watchdogRunning = false
        mainHandler.removeCallbacks(watchdogRunnable)
    }

    private fun startVisualizer() {
        if (visualizer != null) return
        runCatching {
            val vis = Visualizer(0)
            val range = Visualizer.getCaptureSizeRange()
            val targetSize = 1024.coerceIn(range[0], range[1])
            vis.captureSize = targetSize
            runCatching { vis.scalingMode = Visualizer.SCALING_MODE_AS_PLAYED }
            val maxRate = Visualizer.getMaxCaptureRate().coerceAtLeast(10000)
            vis.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?,
                        waveform: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (waveform == null || waveform.size < 64) return
                        val step = waveform.size / 64
                        for (i in 0 until 64) {
                            waveform64[i] = (((waveform[i * step].toInt() and 0xFF) - 128) / 128f).coerceIn(-1f, 1f)
                        }
                    }

                    override fun onFftDataCapture(
                        visualizer: Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (fft == null || fft.size < 32) return
                        processDirectMusicFft(fft, samplingRate)
                    }
                },
                maxRate,
                true,
                true
            )
            vis.enabled = true
            visualizer = vis
        }.onFailure {
            stopVisualizer()
        }
    }

    /**
     * Phân tích trực tiếp luồng nhạc số Android thành 32 dải nốt nhạc độc lập (45Hz -> 14.5kHz)
     * + tách Bass/Mid/Treble + dò nhịp trống Beat Onset (tối ưu siêu nhẹ CPU, ZERO cấp phát bộ nhớ).
     */
    private fun processDirectMusicFft(fft: ByteArray, samplingRateMilliHz: Int) {
        val nBins = fft.size / 2
        if (nBins < 16) return

        val sampleRateHz = if (samplingRateMilliHz > 200_000) {
            samplingRateMilliHz / 1000.0
        } else {
            samplingRateMilliHz.toDouble().coerceAtLeast(44100.0)
        }
        val invBinHz = fft.size.toDouble() / sampleRateHz
        val maxBin = nBins - 1

        var rawBassSum = 0f
        var rawBassCnt = 0
        var rawMidSum = 0f
        var rawMidCnt = 0
        var rawTrebleSum = 0f
        var rawTrebleCnt = 0
        var framePeak = 0f

        val bassStart = (40.0 * invBinHz).toInt().coerceIn(1, maxBin)
        val bassEnd = (165.0 * invBinHz).toInt().coerceIn(bassStart, maxBin)
        val midEnd = (2200.0 * invBinHz).toInt().coerceIn(bassEnd + 1, maxBin)
        val trebleEnd = (14500.0 * invBinHz).toInt().coerceIn(midEnd + 1, maxBin)

        for (k in bassStart..trebleEnd) {
            val re = fft[k * 2].toFloat()
            val im = fft[k * 2 + 1].toFloat()
            val mag = sqrt((re * re + im * im).toDouble()).toFloat()
            if (mag > framePeak) framePeak = mag
            when {
                k <= bassEnd -> { rawBassSum += mag; rawBassCnt++ }
                k <= midEnd -> { rawMidSum += mag; rawMidCnt++ }
                else -> { rawTrebleSum += mag; rawTrebleCnt++ }
            }
        }

        // Im lặng thực sự -> đưa toàn bộ hiệu ứng về nghỉ ngay lập tức
        if (framePeak < 1.5f) {
            if (!isRestingSilent) {
                isRestingSilent = true
                ledView?.updateMusicSync(zeroBands32, zeroWave64, 0f, 0f, 0f, 0f)
            }
            return
        }

        val now = System.currentTimeMillis()
        lastRealAudioMs = now
        isRestingSilent = false

        // Tự động cân biên độ AGC mượt mà để nhạc nhỏ hay nhạc to đều sắc nét từng nốt
        agcPeak = if (framePeak > agcPeak) {
            agcPeak * 0.60f + framePeak * 0.40f
        } else {
            (agcPeak * 0.985f).coerceAtLeast(14f)
        }
        val normDiv = agcPeak.coerceAtLeast(14f)

        // Ánh xạ 32 dải tần nốt nhạc độc lập (Trầm trái -> Giọng hát giữa -> Cao/Treble phải)
        for (b in 0 until 32) {
            val k0 = (logFreqEdges[b] * invBinHz).toInt().coerceIn(1, maxBin)
            val k1 = (logFreqEdges[b + 1] * invBinHz).toInt().coerceIn(k0, maxBin)
            var bandMax = 0f
            for (k in k0..k1) {
                val re = fft[k * 2].toFloat()
                val im = fft[k * 2 + 1].toFloat()
                val mag = sqrt((re * re + im * im).toDouble()).toFloat()
                if (mag > bandMax) bandMax = mag
            }
            val trebleTilt = 1.0f + b * 0.085f
            val scaled = ((bandMax * trebleTilt) / normDiv).coerceAtLeast(0f)
            val curved = (ln(1.0 + scaled * 4.5) / ln(5.5)).toFloat().coerceIn(0f, 1f)
            bands32[b] = if (curved < 0.045f) 0f else curved
        }

        val bassAvg = if (rawBassCnt > 0) rawBassSum / rawBassCnt else 0f
        val midAvg = if (rawMidCnt > 0) rawMidSum / rawMidCnt else 0f
        val trebleAvg = if (rawTrebleCnt > 0) rawTrebleSum / rawTrebleCnt else 0f

        val bassNorm = (ln(1.0 + (bassAvg / normDiv) * 5.0) / ln(6.0)).toFloat().coerceIn(0f, 1f)
        val midNorm = (ln(1.0 + (midAvg * 1.65f / normDiv) * 4.5) / ln(5.5)).toFloat().coerceIn(0f, 1f)
        val trebleNorm = (ln(1.0 + (trebleAvg * 2.8f / normDiv) * 4.2) / ln(5.2)).toFloat().coerceIn(0f, 1f)

        // Bộ dò nhịp trống Beat Onset (Spectral Flux)
        val bassFlux = (bassNorm - prevSubBass).coerceAtLeast(0f)
        prevSubBass = bassNorm
        bassBaseline = bassBaseline * 0.88f + bassNorm * 0.12f
        var beatPulse = 0f
        if (bassNorm > bassBaseline * 1.20f && bassFlux > 0.04f && (now - lastBeatMs) >= 105L) {
            lastBeatMs = now
            beatPulse = ((bassNorm - bassBaseline) * 2.5f + 0.55f).coerceIn(0.45f, 1f)
        }

        ledView?.updateMusicSync(bands32, waveform64, bassNorm, midNorm, trebleNorm, beatPulse)
    }

    private fun stopVisualizer() {
        visualizer?.let { v ->
            runCatching { v.enabled = false }
            runCatching { v.release() }
        }
        visualizer = null
    }
}
