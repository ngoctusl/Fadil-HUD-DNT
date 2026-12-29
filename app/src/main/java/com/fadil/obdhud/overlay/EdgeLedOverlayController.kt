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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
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

    var onAudioPulse: ((energy: Float, beat: Float) -> Unit)? = null

    @Volatile private var ledView: EdgeLedView? = null
    @Volatile private var visualizer: Visualizer? = null
    private val visualizerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Fadil-Visualizer-IO").apply { isDaemon = true }
    }
    private val visualizerOpBusy = AtomicBoolean(false)
    @Volatile private var visualizerStaleStreak: Int = 0
    @Volatile private var visualizerBackoffUntilMs: Long = 0L
    @Volatile private var wantVisualizerActive: Boolean = false
    private var lastData: TelemetryData = TelemetryData()

    @Volatile private var lastRealAudioMs: Long = 0L
    @Volatile private var lastDirectMusicMs: Long = 0L
    @Volatile private var cachedMusicActive: Boolean = false
    @Volatile private var lastMusicActiveCheckMs: Long = 0L
    @Volatile private var lastVisualizerAttemptMs: Long = 0L
    @Volatile private var isRestingSilent: Boolean = true
    private var watchdogRunning: Boolean = false

    // Bộ đệm cấp phát sẵn một lần duy nhất cho 96 cột nốt nhạc = 48 nốt nhạc (2 cột / 1 nốt), ZERO cấp phát rác
    private val noteBandCount = 96
    private val musicalNoteCount = 48
    private val noteEnergies = FloatArray(musicalNoteCount)
    private val bands32 = FloatArray(noteBandCount)
    private val waveform64 = FloatArray(64)
    private val zeroBands32 = FloatArray(noteBandCount)
    private val zeroWave64 = FloatArray(64)

    // Bảng tần số 48 nốt tập trung hoàn toàn vào dải âm thanh nhạc chủ yếu (65Hz C2 -> 4.2kHz)
    // để tránh dải siêu trầm/siêu cao ít năng lượng khiến một số cột không bao giờ lên
    private val logFreqEdges = DoubleArray(musicalNoteCount + 1) { n ->
        65.41 * exp(ln(4200.0 / 65.41) * (n / musicalNoteCount.toDouble()))
    }

    // Bộ đệm cấp phát sẵn cho FFT 256 điểm giọng nói khi xe tắt nhạc (110Hz -> 3.6kHz chia 48 nốt x 2 cột, zero-allocation)
    private val voiceFftRe = FloatArray(256)
    private val voiceFftIm = FloatArray(256)
    private val voiceHann = FloatArray(256) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / 255.0))).toFloat()
    }
    private val voiceLogEdges = DoubleArray(musicalNoteCount + 1) { n ->
        110.0 * exp(ln(3600.0 / 110.0) * (n / musicalNoteCount.toDouble()))
    }
    private val voiceNoteEnergies = FloatArray(musicalNoteCount)
    private val voiceBands32 = FloatArray(noteBandCount)
    private val voiceWave64 = FloatArray(64)
    private var voiceAgcPeak: Float = 1800f
    private var voicePrevEnergy: Float = 0f
    private var rawMicFloor: Float = 160f

    private var agcPeak: Float = 20f
    private var bassBaseline: Float = 0.12f
    private var prevSubBass: Float = 0f
    private var lastBeatMs: Long = 0L

    // Watchdog siêu nhẹ (250ms/lần): hạ về 0 tức thì khi nhạc dừng; đẩy mọi thao tác Visualizer(0) sang luồng nền
    // để TUYỆT ĐỐI không khóa Main Thread (ANR/treo app) khi đầu Android chạy phần mềm lọc âm EQ/DSP!
    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!watchdogRunning || ledView == null) return
            val now = System.currentTimeMillis()
            if (hasAudioPermission() && now >= visualizerBackoffUntilMs && (now - lastVisualizerAttemptMs) >= 12_000L) {
                lastVisualizerAttemptMs = now
                scheduleVisualizerWatchdogCheck(now)
            }
            if (!isRestingSilent && (now - lastRealAudioMs) > 260L) {
                isRestingSilent = true
                bassBaseline = 0.10f
                prevSubBass = 0f
                ledView?.updateMusicSync(zeroBands32, zeroWave64, 0f, 0f, 0f, 0f)
                onAudioPulse?.invoke(0f, 0f)
            }
            mainHandler.postDelayed(this, 250L)
        }
    }

    private fun scheduleVisualizerWatchdogCheck(now: Long) {
        if (!visualizerOpBusy.compareAndSet(false, true)) return
        visualizerExecutor.execute {
            try {
                if (!wantVisualizerActive || ledView == null) return@execute
                val audioMode = runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }.getOrDefault(AudioManager.MODE_NORMAL)
                val inCall = audioMode == AudioManager.MODE_IN_CALL ||
                    audioMode == AudioManager.MODE_IN_COMMUNICATION ||
                    audioMode == AudioManager.MODE_RINGTONE
                val musicActive = !inCall && runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
                if (!musicActive) return@execute
                val visStale = visualizer != null && (now - lastDirectMusicMs) > 12_000L
                if (visualizer == null || visStale) {
                    if (visStale) {
                        visualizerStaleStreak++
                        stopVisualizerInternal()
                        // Nếu đầu OXPRO dùng phần mềm lọc âm EQ/DSP chiếm phiên 0 khiến Visualizer im lặng liên tiếp 2 lần ->
                        // tạm nghỉ 5 phút không ép khởi tạo lại Visualizer(0), nhường mượt hoàn toàn cho luồng feedVoicePcm!
                        if (visualizerStaleStreak >= 2) {
                            visualizerBackoffUntilMs = System.currentTimeMillis() + 300_000L
                            return@execute
                        }
                    }
                    startVisualizerInternal()
                }
            } finally {
                visualizerOpBusy.set(false)
            }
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
                selectedModes = prefs.edgeLedSelectedModes,
                modeBrightnessMap = prefs.getEdgeLedModeBrightnessMap()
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
        onAudioPulse?.invoke(0f, 0f)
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
            selectedModes = prefs.edgeLedSelectedModes,
            modeBrightnessMap = prefs.getEdgeLedModeBrightnessMap()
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
        wantVisualizerActive = wantMusic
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
            onAudioPulse?.invoke(0f, 0f)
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
        if (System.currentTimeMillis() < visualizerBackoffUntilMs) return
        if (!visualizerOpBusy.compareAndSet(false, true)) return
        visualizerExecutor.execute {
            try {
                if (wantVisualizerActive && ledView != null) {
                    startVisualizerInternal()
                }
            } finally {
                visualizerOpBusy.set(false)
            }
        }
    }

    private fun startVisualizerInternal() {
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
            visualizerStaleStreak++
            if (visualizerStaleStreak >= 2) {
                visualizerBackoffUntilMs = System.currentTimeMillis() + 300_000L
            }
            stopVisualizerInternal()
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

        // Nếu nhạc số đang im lặng -> không ghi đè nếu giọng nói cabin vừa kích hoạt hiệu ứng
        val now = System.currentTimeMillis()
        if (framePeak < 1.5f) {
            if (!isRestingSilent && (now - lastRealAudioMs) > 260L) {
                isRestingSilent = true
                ledView?.updateMusicSync(zeroBands32, zeroWave64, 0f, 0f, 0f, 0f)
                onAudioPulse?.invoke(0f, 0f)
            }
            return
        }

        lastDirectMusicMs = now
        visualizerStaleStreak = 0
        if (!com.fadil.obdhud.alert.TtsAlertEngine.isAnyTtsSpeaking) {
            lastDirectDigitalAudioMs = now
        }
        lastRealAudioMs = now
        isRestingSilent = false

        // Tự động cân biên độ AGC mượt mà để nhạc nhỏ hay nhạc to đều sắc nét từng nốt
        agcPeak = if (framePeak > agcPeak) {
            agcPeak * 0.60f + framePeak * 0.40f
        } else {
            (agcPeak * 0.985f).coerceAtLeast(14f)
        }
        val normDiv = agcPeak.coerceAtLeast(14f)

        // Ánh xạ 48 nốt nhạc chủ yếu (65Hz -> 4.2kHz), mỗi nốt điều khiển cặp 2 cột (48 x 2 = 96 cột) để toàn dải lên đều đẹp
        for (n in 0 until musicalNoteCount) {
            val fCenter = 0.5 * (logFreqEdges[n] + logFreqEdges[n + 1])
            val exactBin = (fCenter * invBinHz).coerceIn(1.0, maxBin.toDouble())
            val k0 = (logFreqEdges[n] * invBinHz).toInt().coerceIn(1, maxBin)
            val k1 = (logFreqEdges[n + 1] * invBinHz).toInt().coerceIn(k0, maxBin)
            val bandMag = if (k1 > k0) {
                var bandMax = 0f
                for (k in k0..k1) {
                    val re = fft[k * 2].toFloat()
                    val im = fft[k * 2 + 1].toFloat()
                    val mag = sqrt((re * re + im * im).toDouble()).toFloat()
                    if (mag > bandMax) bandMax = mag
                }
                bandMax
            } else {
                val lo = exactBin.toInt().coerceIn(1, maxBin)
                val hi = (lo + 1).coerceAtMost(maxBin)
                val frac = (exactBin - lo).toFloat()
                val mLo = sqrt((fft[lo * 2].toFloat() * fft[lo * 2].toFloat() + fft[lo * 2 + 1].toFloat() * fft[lo * 2 + 1].toFloat()).toDouble()).toFloat()
                val mHi = sqrt((fft[hi * 2].toFloat() * fft[hi * 2].toFloat() + fft[hi * 2 + 1].toFloat() * fft[hi * 2 + 1].toFloat()).toDouble()).toFloat()
                mLo + (mHi - mLo) * frac
            }
            // Bù năng lượng dải trung-cao đều tay để các cột bên phải nhảy sinh động ngang dải trầm
            val freqBalance = 1.0f + (n / 47f) * 1.65f
            val scaled = ((bandMag * freqBalance) / normDiv).coerceAtLeast(0f)
            val curved = (ln(1.0 + scaled * 5.6) / ln(6.6)).toFloat().coerceIn(0f, 1f)
            noteEnergies[n] = if (curved < 0.03f) 0f else curved
        }
        for (n in 0 until musicalNoteCount) {
            val leftN = if (n > 0) noteEnergies[n - 1] else noteEnergies[n]
            val rightN = if (n < musicalNoteCount - 1) noteEnergies[n + 1] else noteEnergies[n]
            val pairedVal = (noteEnergies[n] * 0.84f + (leftN + rightN) * 0.08f).coerceIn(0f, 1f)
            val col = n * 2
            bands32[col] = pairedVal
            bands32[col + 1] = pairedVal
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
        val hudEnergy = (bassNorm * 0.55f + midNorm * 0.30f + trebleNorm * 0.15f).coerceIn(0f, 1f)
        onAudioPulse?.invoke(hudEnergy, beatPulse)
    }

    /**
     * Tự động phân tích trực tiếp khung PCM 16kHz giọng nói từ AlwaysOnVoiceWatcher khi xe KHÔNG bật nhạc.
     * - Hễ có nhạc số Android (`Visualizer(0)`), lập tức nhường 100% cho luồng nhạc số.
     * - Không mở thêm mic, không tạo thêm luồng, không cấp phát bộ nhớ rác (FFT 256 điểm tốn <0.2ms).
     */
    fun feedVoicePcm(pcm: ShortArray, len: Int, rms: Float, noiseFloor: Float) {
        val view = ledView ?: return
        if (!prefs.edgeLedEnabled || !prefs.usesAnyMusicAudio()) return
        if (len < 256) return
        val now = System.currentTimeMillis()
        if (now - lastDirectMusicMs < 450L) return

        if (now - lastMusicActiveCheckMs >= 250L) {
            lastMusicActiveCheckMs = now
            cachedMusicActive = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
        }
        val musicPlayingOnHeadUnit = cachedMusicActive
        // Theo dõi nền âm thanh tự nhiên trong cabin; khi đầu xe đang phát nhạc thì KHÔNG kéo nền lên theo tiếng nhạc (tránh tắt sóng sau 4-5 giây!)
        if (rms < rawMicFloor) {
            rawMicFloor = (rawMicFloor * 0.90f + rms * 0.10f).coerceIn(40f, 380f)
        } else if (!musicPlayingOnHeadUnit) {
            rawMicFloor = (rawMicFloor * 0.994f + rms * 0.006f).coerceIn(40f, 380f)
        } else {
            rawMicFloor = rawMicFloor.coerceAtMost(210f)
        }

        // Đường cong mềm (soft-knee) theo đúng âm thanh thực tế: im lặng thì lướt êm về 0, có nhạc/tiếng thì lên mượt
        val quietFloor = if (musicPlayingOnHeadUnit) {
            (rawMicFloor * 0.95f).coerceIn(45f, 180f)
        } else {
            (rawMicFloor * 1.06f).coerceAtLeast(65f)
        }
        val envGain = if (musicPlayingOnHeadUnit) {
            ((rms - quietFloor) / (quietFloor * 1.15f + 120f)).coerceIn(0f, 1f)
        } else {
            ((rms - quietFloor) / (quietFloor * 1.6f + 180f)).coerceIn(0f, 1f)
        }
        if (envGain <= 0.015f) {
            // Hạ êm liên tục từng khung 32ms thay vì đứng hình rồi tụt đột ngột sau 260ms
            if (!isRestingSilent) {
                isRestingSilent = true
                voicePrevEnergy = 0f
                view.updateMusicSync(zeroBands32, zeroWave64, 0f, 0f, 0f, 0f)
                onAudioPulse?.invoke(0f, 0f)
            }
            return
        }

        lastRealAudioMs = now
        isRestingSilent = false

        // 1. Lấy 64 điểm dạng sóng mic thực tế tự nhiên (mượt mà theo biên độ)
        val waveStep = (len / 64).coerceAtLeast(1)
        val waveNorm = (rms * 2.4f).coerceAtLeast(900f)
        for (i in 0 until 64) {
            val idx = (i * waveStep).coerceAtMost(len - 1)
            val targetSample = ((pcm[idx].toFloat() / waveNorm) * envGain).coerceIn(-1f, 1f)
            voiceWave64[i] = voiceWave64[i] * 0.35f + targetSample * 0.65f
        }

        // 2. Cửa sổ Hann + FFT 256 điểm Radix-2 tại chỗ trên mic tự nhiên (16kHz -> 62.5Hz/bin)
        val offset = (len - 256).coerceAtLeast(0)
        for (i in 0 until 256) {
            voiceFftRe[i] = pcm[offset + i].toFloat() * voiceHann[i]
            voiceFftIm[i] = 0f
        }
        fft256InPlace(voiceFftRe, voiceFftIm)

        // 3. Ánh xạ 32 dải tần tự nhiên (62Hz -> 7.4kHz) có làm mượt liên tục tránh nhảy bậc
        val invBinHz = 256.0 / 16000.0
        var framePeak = 0f
        var rawBassSum = 0f; var rawBassCnt = 0
        var rawMidSum = 0f; var rawMidCnt = 0
        var rawTrebleSum = 0f; var rawTrebleCnt = 0

        for (k in 1..118) {
            val re = voiceFftRe[k]
            val im = voiceFftIm[k]
            val mag = sqrt((re * re + im * im).toDouble()).toFloat() / 128f
            if (mag > framePeak) framePeak = mag
            when {
                k <= 5 -> { rawBassSum += mag; rawBassCnt++ }
                k <= 35 -> { rawMidSum += mag; rawMidCnt++ }
                else -> { rawTrebleSum += mag; rawTrebleCnt++ }
            }
        }
        if (framePeak < 4f) {
            view.updateMusicSync(zeroBands32, zeroWave64, 0f, 0f, 0f, 0f)
            onAudioPulse?.invoke(0f, 0f)
            return
        }

        voiceAgcPeak = if (framePeak > voiceAgcPeak) {
            voiceAgcPeak * 0.65f + framePeak * 0.35f
        } else {
            (voiceAgcPeak * 0.985f).coerceAtLeast(150f)
        }
        val normDiv = voiceAgcPeak.coerceAtLeast(150f)

        for (n in 0 until musicalNoteCount) {
            val fCenter = 0.5 * (voiceLogEdges[n] + voiceLogEdges[n + 1])
            val exactBin = (fCenter * invBinHz).coerceIn(1.0, 118.0)
            val k0 = (voiceLogEdges[n] * invBinHz).toInt().coerceIn(1, 118)
            val k1 = (voiceLogEdges[n + 1] * invBinHz).toInt().coerceIn(k0, 118)
            val bandMag = if (k1 > k0) {
                var bandMax = 0f
                for (k in k0..k1) {
                    val re = voiceFftRe[k]
                    val im = voiceFftIm[k]
                    val mag = sqrt((re * re + im * im).toDouble()).toFloat() / 128f
                    if (mag > bandMax) bandMax = mag
                }
                bandMax
            } else {
                val lo = exactBin.toInt().coerceIn(1, 118)
                val hi = (lo + 1).coerceAtMost(118)
                val frac = (exactBin - lo).toFloat()
                val mLo = sqrt((voiceFftRe[lo] * voiceFftRe[lo] + voiceFftIm[lo] * voiceFftIm[lo]).toDouble()).toFloat() / 128f
                val mHi = sqrt((voiceFftRe[hi] * voiceFftRe[hi] + voiceFftIm[hi] * voiceFftIm[hi]).toDouble()).toFloat() / 128f
                mLo + (mHi - mLo) * frac
            }
            val tilt = 1.0f + (n / 47f) * 1.25f
            val scaled = ((bandMag * tilt) / normDiv).coerceAtLeast(0f)
            val curved = ((ln(1.0 + scaled * 4.8) / ln(5.8)).toFloat() * envGain).coerceIn(0f, 1f)
            voiceNoteEnergies[n] = curved
        }
        for (n in 0 until musicalNoteCount) {
            val leftN = if (n > 0) voiceNoteEnergies[n - 1] else voiceNoteEnergies[n]
            val rightN = if (n < musicalNoteCount - 1) voiceNoteEnergies[n + 1] else voiceNoteEnergies[n]
            val target = (voiceNoteEnergies[n] * 0.84f + (leftN + rightN) * 0.08f).coerceIn(0f, 1f)
            val col = n * 2
            val prev = voiceBands32[col]
            val smoothed = prev + (target - prev) * (if (target > prev) 0.58f else 0.32f)
            voiceBands32[col] = smoothed
            voiceBands32[col + 1] = smoothed
        }

        val bassAvg = if (rawBassCnt > 0) rawBassSum / rawBassCnt else 0f
        val midAvg = if (rawMidCnt > 0) rawMidSum / rawMidCnt else 0f
        val trebleAvg = if (rawTrebleCnt > 0) rawTrebleSum / rawTrebleCnt else 0f

        val bassNorm = ((ln(1.0 + (bassAvg / normDiv) * 3.8) / ln(4.8)).toFloat() * envGain).coerceIn(0f, 1f)
        val midNorm = ((ln(1.0 + (midAvg * 1.35f / normDiv) * 4.0) / ln(5.0)).toFloat() * envGain).coerceIn(0f, 1f)
        val trebleNorm = ((ln(1.0 + (trebleAvg * 2.0f / normDiv) * 3.8) / ln(4.8)).toFloat() * envGain).coerceIn(0f, 1f)

        val vocalEnergy = (bassNorm * 0.40f + midNorm * 0.60f).coerceIn(0f, 1f)
        val flux = (vocalEnergy - voicePrevEnergy).coerceAtLeast(0f)
        voicePrevEnergy = voicePrevEnergy * 0.6f + vocalEnergy * 0.4f
        val beatPulse = if (flux > 0.08f && (now - lastBeatMs) >= 130L) {
            lastBeatMs = now
            (flux * 2.0f + 0.25f).coerceIn(0.25f, 0.75f)
        } else {
            0f
        }

        view.updateMusicSync(voiceBands32, voiceWave64, bassNorm, midNorm, trebleNorm, beatPulse)
        onAudioPulse?.invoke(vocalEnergy, beatPulse)
    }

    private fun fft256InPlace(re: FloatArray, im: FloatArray) {
        val n = 256
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenRe = cos(ang).toFloat()
            val wlenIm = sin(ang).toFloat()
            val half = len shr 1
            var i = 0
            while (i < n) {
                var wRe = 1f
                var wIm = 0f
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun stopVisualizer() {
        visualizerExecutor.execute {
            stopVisualizerInternal()
        }
    }

    private fun stopVisualizerInternal() {
        val v = visualizer ?: return
        visualizer = null
        runCatching { v.setDataCaptureListener(null, 0, false, false) }
        runCatching { v.enabled = false }
        runCatching { v.release() }
    }

    companion object {
        @Volatile
        var lastDirectDigitalAudioMs: Long = 0L
            private set

        fun isDirectDigitalAudioActive(windowMs: Long = 1_200L): Boolean {
            if (com.fadil.obdhud.alert.TtsAlertEngine.isAnyTtsSpeaking) return false
            val ts = lastDirectDigitalAudioMs
            return ts > 0L && (System.currentTimeMillis() - ts) in 0L..windowMs
        }
    }
}
