package com.fadil.obdhud.overlay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.media.audiofx.Visualizer
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.EdgeLedMode
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import kotlin.math.sqrt

/**
 * Bộ quản lý lớp phủ Viền LED 4 cạnh xuyên cảm ứng (FLAG_NOT_TOUCHABLE) + Audio Visualizer(0).
 * Nếu đầu Android không cấp quyền RECORD_AUDIO hoặc nguồn nhạc (VD: Radio FM phần cứng)
 * không đi qua AudioFlinger, viền LED tự động chạy mượt chế độ sáng nền mà không báo lỗi.
 */
class EdgeLedOverlayController(
    private val context: Context,
    private val prefs: PrefsManager
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var ledView: EdgeLedView? = null
    private var visualizer: Visualizer? = null
    private var lastData: TelemetryData = TelemetryData()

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
                driveMood = prefs.driveMood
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
            view.triggerWelcomeSweep(2400L)
            syncVisualizerState()
        }
        return ledView != null
    }

    fun triggerWelcomeSweep() {
        ledView?.triggerWelcomeSweep(2400L)
    }

    fun hide() {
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
            nightDimEnabled = prefs.nightDimmingEnabled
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
            prefs.edgeLedMode == EdgeLedMode.MUSIC_REACTIVE &&
            ledView != null &&
            hasAudioPermission()
        if (wantMusic) {
            startVisualizer()
        } else {
            stopVisualizer()
            ledView?.updateAudioLevel(0f)
        }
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
                        // Chuẩn hóa RMS (0..64) thành biên độ 0f..1f nhạy với nhạc xe hơi
                        val normalized = ((rms - 2.0) / 42.0).toFloat().coerceIn(0f, 1f)
                        ledView?.updateAudioLevel(normalized)
                    }

                    override fun onFftDataCapture(
                        visualizer: Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int
                    ) {}
                },
                rate,
                true,
                false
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
