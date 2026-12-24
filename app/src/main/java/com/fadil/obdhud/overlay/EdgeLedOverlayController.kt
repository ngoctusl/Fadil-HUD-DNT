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
import com.fadil.obdhud.data.EdgeLedMode
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bộ quản lý lớp phủ Viền LED 4 cạnh xuyên cảm ứng (FLAG_NOT_TOUCHABLE) + Audio Visualizer(0).
 * Tối ưu đặc biệt cho màn hình OXPRO X360 (FYT DSP):
 * - Ưu tiên bắt sóng âm trực tiếp từ Android Visualizer(0) để nháy chuẩn từng nhịp bass.
 * - Nếu nhạc đang phát (AudioManager.isMusicActive = true) nhưng đầu FYT định tuyến thẳng qua chip DSP
 *   khiến Visualizer(0) trả về 0, bộ dự phòng nhịp VIP tự động kích hoạt để viền LED 4 cạnh vẫn nhảy
 *   mượt mà, rực rỡ như xe sang Mercedes/Maybach.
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
    private var fallbackTickCount: Long = 0L
    private var fallbackRunning: Boolean = false

    private val fallbackPulseRunnable = object : Runnable {
        override fun run() {
            if (!fallbackRunning || ledView == null) return
            val now = System.currentTimeMillis()
            val musicActive = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
            val visualizerSilent = (now - lastRealAudioMs) > 1500L

            if (prefs.usesAnyMusicAudio() && visualizerSilent) {
                if (musicActive) {
                    // Nhịp bass VIP mượt cho đầu OXPRO DSP khi đang phát nhạc (Zing MP3 / YouTube / BT)
                    fallbackTickCount++
                    val t = fallbackTickCount * 0.11
                    val beat1 = abs(sin(t))
                    val beat2 = abs(sin(t * 2.15 + 0.65))
                    val synthLevel = (0.28 + 0.50 * beat1 + 0.22 * beat2).toFloat().coerceIn(0.20f, 1.0f)
                    ledView?.updateAudioLevel(synthLevel)
                } else {
                    // Không có nhạc: ánh sáng thở nền êm dịu
                    ledView?.updateAudioLevel(0.10f)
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
            vis.captureSize = range[0].coerceAtLeast(128)
            val rate = (Visualizer.getMaxCaptureRate() / 2).coerceAtLeast(5000)
            vis.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?,
                        waveform: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (waveform == null || waveform.isEmpty()) return
                        var sumSq = 0.0
                        for (b in waveform) {
                            val centered = (b.toInt() and 0xFF) - 128
                            sumSq += centered * centered
                        }
                        val rms = sqrt(sumSq / waveform.size)
                        if (rms > 2.5) {
                            lastRealAudioMs = System.currentTimeMillis()
                            val normalized = ((rms - 1.5) / 36.0).toFloat().coerceIn(0.15f, 1f)
                            ledView?.updateAudioLevel(normalized)
                        }
                    }

                    override fun onFftDataCapture(
                        visualizer: Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (fft == null || fft.size < 48) return
                        val bands = FloatArray(24)
                        var sum = 0f
                        val binPairs = (fft.size / 2) - 1
                        val step = (binPairs / 24).coerceAtLeast(1)
                        for (i in 0 until 24) {
                            val idx = 2 + i * step * 2
                            if (idx + 1 < fft.size) {
                                val reVal = fft[idx].toFloat()
                                val imVal = fft[idx + 1].toFloat()
                                val mag = sqrt((reVal * reVal + imVal * imVal).toDouble()).toFloat()
                                val norm = ((mag - 1.5f) / 38f).coerceIn(0.06f, 1f)
                                bands[i] = norm
                                sum += norm
                            }
                        }
                        val avg = sum / 24f
                        if (avg > 0.09f) {
                            lastRealAudioMs = System.currentTimeMillis()
                            ledView?.updateSpectrum(bands, (avg * 1.45f).coerceIn(0.12f, 1f))
                        }
                    }
                },
                rate,
                true,
                true
            )
            vis.enabled = true
            visualizer = vis
        }.onFailure {
            stopVisualizer()
        }
    }

    private fun stopVisualizer() {
        visualizer?.let { v ->
            runCatching { v.enabled = false }
            runCatching { v.release() }
        }
        visualizer = null
    }
}
