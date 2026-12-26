package com.fadil.obdhud.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.PrefsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * Bộ lắng nghe mic gom trọn câu thoại (Unified Single-Mic Always-On Watcher — kiểu Gemini Live):
 * 1. Luôn ưu tiên lắng nghe người nói trước:
 *    - Dùng bộ đệm vòng 320ms trước khi nói -> KHÔNG BAO GIỜ mất chữ đầu câu.
 *    - Chờ người nói dứt câu tự nhiên (~770ms im lặng) rồi mới xử lý & trả lời.
 *    - Hỗ trợ Barge-In (ngắt lời kiểu Gemini Live): khi Fadil đang nói mà người trên xe cất tiếng,
 *      Fadil lập tức dừng nói và nhường mic nghe người nói trước (có AcousticEchoCanceler chống tự vọng).
 * 2. Gom trọn câu về cùng 1 chỗ để chạy song song:
 *    - AI 3D-Speaker CAM++ (192D): nhận diện chính xác Chủ xe / người quen / người lạ.
 *    - AI Zipformer Vi 68M INT8 (70.000h): chuyển trọn câu thành chữ Tiếng Việt 100% offline.
 *    - Tự dự phòng sang Android SpeechRecognizer nếu máy chưa có mạng tải Zipformer lần đầu.
 */
class AlwaysOnVoiceWatcher(
    private val context: Context,
    private val prefs: PrefsManager,
    private val voiceprintStore: SpeakerVoiceprintStore,
    private val scope: CoroutineScope,
    private val onBargeInInterrupt: () -> Unit,
    private val onUnifiedUtterance: (
        spokenText: String,
        sample: SpeakerVoiceprintEngine.VoiceprintSample,
        match: SpeakerVoiceprintStore.MatchResult
    ) -> Unit,
    private val onLegacySpeakerDetected: (speakerName: String?, newlyEnrolledName: String?) -> Unit,
    private val onMicStateChanged: (MicVisualState) -> Unit = {},
    private val onMicLevelChanged: (Float) -> Unit = {},
    private val onVoicePcmFrame: (pcm: ShortArray, len: Int, rms: Float, noiseFloor: Float) -> Unit = { _, _, _, _ -> },
    private val onCabinRmsSample: (Double) -> Unit = {},
    private val onUnclearUtterance: (rawFragment: String, voicedFrames: Int) -> Unit = { _, _ -> }
) {
    enum class MicVisualState {
        OFF,          // Chủ động tắt mic rảnh tay trong Cài đặt
        DISCONNECTED, // Mất kết nối mic / chưa cấp quyền / mic đang bị chiếm hoặc gọi điện
        STANDBY,      // Đã kết nối mic & đang chờ nghe
        LISTENING,    // Đang thu giọng nói thực tế
        ACTIVE_MIC    // Đã nhận lệnh / đang nhận diện hoặc xử lý trả lời
    }

    @Volatile private var lastReportedState: MicVisualState = MicVisualState.OFF
    private var lastLevelEmitMs: Long = 0L
    private var lastEmittedLevel: Float = 0f

    val currentMicState: MicVisualState
        get() = lastReportedState

    fun isRunning(): Boolean = watchJob?.isActive == true

    private fun reportMicState(state: MicVisualState) {
        if (lastReportedState != state) {
            lastReportedState = state
            onMicStateChanged(state)
        }
    }

    private fun emitMicLevel(level01: Float, force: Boolean = false) {
        val clamped = level01.coerceIn(0f, 1f)
        val now = System.currentTimeMillis()
        if (!force) {
            if (clamped == 0f && lastEmittedLevel == 0f) return
            if (now - lastLevelEmitMs < 55L) return
        }
        lastLevelEmitMs = now
        lastEmittedLevel = clamped
        onMicLevelChanged(clamped)
    }

    @Volatile private var pausedForTts = false
    @Volatile private var ttsStartedAtMs = 0L
    @Volatile private var ttsMuteUntilMs = 0L
    @Volatile private var pausedForActiveVoice = false
    @Volatile private var pausedForEnrollment = false
    @Volatile private var lastBargeInMs = 0L
    private var watchJob: Job? = null
    private var lastTriggerMs = 0L

    private val sileroVad = SileroVadOnnx(VoiceModelDownloader.sileroFile(context))
    private val camPlus = CamPlusSpeakerOnnx(VoiceModelDownloader.camPlusFile(context))
    private val zipformerAsr = ZipformerViAsrOnnx { VoiceModelDownloader.activeViAsrDir(context) }

    fun setPausedForTts(paused: Boolean) {
        if (paused) {
            if (!pausedForTts) ttsStartedAtMs = System.currentTimeMillis()
            pausedForTts = true
            ttsMuteUntilMs = Long.MAX_VALUE
        } else {
            pausedForTts = false
            // Nếu vừa bị người dùng nói chen ngang thì mở thu ngay lập tức, không khóa đuôi 850ms
            val justBargedIn = (System.currentTimeMillis() - lastBargeInMs) < 1_500L
            ttsMuteUntilMs = if (justBargedIn) 0L else System.currentTimeMillis() + 850L
        }
    }

    fun setPausedForActiveVoice(paused: Boolean) {
        pausedForActiveVoice = paused
    }

    fun setPausedForEnrollment(paused: Boolean) {
        pausedForEnrollment = paused
    }

    /**
     * Nạp lại bộ 3 mô hình AI ONNX (Silero VAD + CAM++ 192D + Zipformer Vi 68M).
     */
    fun reloadOnnxModels() {
        scope.launch(Dispatchers.IO) {
            sileroVad.init()
            camPlus.init()
            zipformerAsr.init()
        }
    }

    fun start() {
        if (!prefs.alwaysOnVoiceEnabled) {
            stop()
            return
        }
        reloadOnnxModels()
        if (watchJob?.isActive == true) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            reportMicState(MicVisualState.DISCONNECTED)
            emitMicLevel(0f, force = true)
            return
        }

        watchJob = scope.launch(Dispatchers.IO) {
            runUnifiedLoop()
        }
    }

    fun stop() {
        val prevJob = watchJob
        watchJob = null
        if (prevJob != null && prevJob.isActive) {
            prevJob.cancel()
        } else {
            runCatching { sileroVad.close() }
            runCatching { camPlus.close() }
            runCatching { zipformerAsr.close() }
        }
        emitMicLevel(0f, force = true)
        reportMicState(MicVisualState.OFF)
    }

    @SuppressLint("MissingPermission")
    private suspend fun runUnifiedLoop() {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val chunkSamples = SileroVadOnnx.CHUNK_SAMPLES // 512 mẫu = 32ms ở 16kHz
        val minBuf = AudioRecord.getMinBufferSize(
            SpeakerVoiceprintEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(chunkSamples * 4)

        val frameBuf = ShortArray(chunkSamples)
        val speechBuf = ShortArray(chunkSamples)
        // Bộ đệm vòng 10 khung (~320ms) giữ nguyên âm tiết đầu tiên trước khi VAD kịp bật
        val preRingCount = 10
        val preRing = Array(preRingCount) { ShortArray(chunkSamples) }
        var preRingIdx = 0
        var preRingFilled = 0

        // Gom trọn 1 câu nói (tối đa 10 giây ở 16kHz)
        val maxUtteranceSamples = SpeakerVoiceprintEngine.SAMPLE_RATE * 10
        val utteranceBuf = ShortArray(maxUtteranceSamples)

        var recorder: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var agc: AutomaticGainControl? = null
        var ns: NoiseSuppressor? = null
        var hpPrevIn = 0f
        var hpPrevOut = 0f
        var smoothAgcGain = 1.0f
        var noiseFloor = 260f

        var inSpeech = false
        var speechFrames = 0
        var silenceFrames = 0
        var bargeInStreak = 0
        var ttsPeakEchoRms = 1400f
        var utterancePos = 0
        var zeroFramesStreak = 0
        var lastZeroRecoveryMs = 0L
        var musicNoiseFloor = 180f
        var preferVoiceCommFallback = false

        fun releaseRecorder() {
            runCatching { aec?.release() }
            aec = null
            runCatching { agc?.release() }
            agc = null
            runCatching { ns?.release() }
            ns = null
            hpPrevIn = 0f
            hpPrevOut = 0f
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            recorder = null
        }

        fun resetCapture() {
            inSpeech = false
            speechFrames = 0
            silenceFrames = 0
            bargeInStreak = 0
            utterancePos = 0
            preRingFilled = 0
            if (recorder != null && !pausedForActiveVoice && !pausedForEnrollment) {
                reportMicState(MicVisualState.STANDBY)
            }
        }

        try {
            while (scope.isActive && prefs.alwaysOnVoiceEnabled) {
                val audioMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
                val inPhoneOrVoipCall = audioMode == AudioManager.MODE_IN_CALL ||
                    audioMode == AudioManager.MODE_IN_COMMUNICATION ||
                    audioMode == AudioManager.MODE_RINGTONE
                val mustHardPause = pausedForActiveVoice ||
                    pausedForEnrollment ||
                    inPhoneOrVoipCall

                if (mustHardPause) {
                    if (recorder != null) releaseRecorder()
                    sileroVad.resetState()
                    resetCapture()
                    zeroFramesStreak = 0
                    if (!pausedForActiveVoice) emitMicLevel(0f, force = true)
                    val pausedState = when {
                        pausedForActiveVoice || pausedForEnrollment -> MicVisualState.ACTIVE_MIC
                        inPhoneOrVoipCall -> MicVisualState.DISCONNECTED
                        else -> MicVisualState.STANDBY
                    }
                    reportMicState(pausedState)
                    delay(160L)
                    continue
                }

                if (recorder == null) {
                    // Ưu tiên VOICE_RECOGNITION trước; nếu FYT/OXPRO bị tụt tín hiệu khi đang bật nhạc thì tự đảo sang VOICE_COMMUNICATION (có DSP khử vọng loa)
                    val primarySource = if (preferVoiceCommFallback) {
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION
                    } else {
                        MediaRecorder.AudioSource.VOICE_RECOGNITION
                    }
                    val secondarySource = if (preferVoiceCommFallback) {
                        MediaRecorder.AudioSource.VOICE_RECOGNITION
                    } else {
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION
                    }
                    val rec = runCatching {
                        AudioRecord(
                            primarySource,
                            SpeakerVoiceprintEngine.SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            minBuf * 2
                        )
                    }.getOrNull() ?: runCatching {
                        AudioRecord(
                            secondarySource,
                            SpeakerVoiceprintEngine.SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            minBuf * 2
                        )
                    }.getOrNull() ?: runCatching {
                        AudioRecord(
                            MediaRecorder.AudioSource.MIC,
                            SpeakerVoiceprintEngine.SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            minBuf * 2
                        )
                    }.getOrNull()

                    if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                        runCatching { rec?.release() }
                        reportMicState(MicVisualState.DISCONNECTED)
                        emitMicLevel(0f, force = true)
                        delay(1500L)
                        continue
                    }
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = runCatching {
                            AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                        }.getOrNull()
                    }

                    if (AutomaticGainControl.isAvailable()) {
                        agc = runCatching {
                            AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = true }
                        }.getOrNull()
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        ns = runCatching {
                            NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                        }.getOrNull()
                    }
                    val started = runCatching { rec.startRecording() }.isSuccess
                    if (!started || rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        runCatching { aec?.release() }; aec = null
                        runCatching { agc?.release() }; agc = null
                        runCatching { ns?.release() }; ns = null
                        runCatching { rec.release() }
                        reportMicState(MicVisualState.DISCONNECTED)
                        emitMicLevel(0f, force = true)
                        delay(1500L)
                        continue
                    }
                    recorder = rec
                    zeroFramesStreak = 0
                    sileroVad.resetState()
                    reportMicState(MicVisualState.STANDBY)
                }

                val activeRec = recorder ?: continue
                if (activeRec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    releaseRecorder()
                    resetCapture()
                    reportMicState(MicVisualState.DISCONNECTED)
                    emitMicLevel(0f, force = true)
                    delay(800L)
                    continue
                }

                val read = activeRec.read(frameBuf, 0, frameBuf.size)
                if (read < 0) {
                    // Mic bị hệ thống thu hồi / rớt khi chạy nền -> giải phóng & tự kết nối lại ngay
                    releaseRecorder()
                    resetCapture()
                    reportMicState(MicVisualState.DISCONNECTED)
                    emitMicLevel(0f, force = true)
                    delay(800L)
                    continue
                }
                if (read < chunkSamples) {
                    delay(35L)
                    continue
                }

                // 1) Giữ nguyên luồng mic thô tự nhiên (KHÔNG lọc, KHÔNG cắt ngưỡng) cho hiệu ứng LED/HUD khi không bật nhạc
                val rawRms = computeRms(frameBuf, read)
                onCabinRmsSample(rawRms.toDouble())
                val musicActive = audioManager?.isMusicActive == true
                // Luôn đẩy khung PCM sang EdgeLedOverlayController: nếu Visualizer(0) có nhạc số thật thì nó tự ưu tiên nhạc số 100%;
                // còn trên đầu Android ô tô OXPRO/FYT (nơi Visualizer(0) trả về 0 do MCU trộn âm), LED sẽ tự động nháy mượt theo nhạc loa xe!
                onVoicePcmFrame(frameBuf, read, rawRms, noiseFloor)

                // 2) Tách riêng bản sao speechBuf có lọc thông cao (115Hz khi bật Thu xa toàn cabin để cắt ù lốp/điều hòa, 85Hz khi thường)
                //    và áp dụng trực tiếp hệ số Độ nhạy Mic người dùng chỉnh (50%..300%, có bộ giới hạn mềm chống vỡ tiếng)
                val farField = prefs.farFieldCabinMicEnabled
                val sensMult = (prefs.micSensitivityPercent / 100f).coerceIn(0.5f, 3.0f)
                val alpha = if (farField) 0.955f else 0.967f
                for (i in 0 until read) {
                    val x = frameBuf[i].toFloat()
                    val y = alpha * (hpPrevOut + x - hpPrevIn)
                    hpPrevIn = x
                    hpPrevOut = y
                    val scaled = y * sensMult
                    val soft = if (kotlin.math.abs(scaled) > 22000f) {
                        val sign = if (scaled >= 0f) 1f else -1f
                        val over = (kotlin.math.abs(scaled) - 22000f) / 10767f
                        sign * (22000f + 10767f * kotlin.math.tanh(over.toDouble()).toFloat())
                    } else scaled
                    speechBuf[i] = soft.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }

                val rms = computeRms(speechBuf, read)
                // Phát hiện Android/FYT tự tắt tiếng mic về 0 tuyệt đối khi chạy nền (~3.5s liên tục) -> tự khôi phục
                if (rms < 0.5f) {
                    zeroFramesStreak++
                    if (zeroFramesStreak >= 110) {
                        zeroFramesStreak = 0
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastZeroRecoveryMs >= 6_000L) {
                            lastZeroRecoveryMs = nowMs
                            preferVoiceCommFallback = !preferVoiceCommFallback
                            releaseRecorder()
                            resetCapture()
                            reportMicState(MicVisualState.DISCONNECTED)
                            emitMicLevel(0f, force = true)
                            delay(600L)
                            continue
                        } else {
                            reportMicState(MicVisualState.DISCONNECTED)
                            emitMicLevel(0f, force = true)
                        }
                    }
                } else {
                    zeroFramesStreak = 0
                    if (lastReportedState == MicVisualState.DISCONNECTED) {
                        reportMicState(if (inSpeech) MicVisualState.LISTENING else MicVisualState.STANDBY)
                    }
                }

                val nowGuardMs = System.currentTimeMillis()
                val inTtsGuard = pausedForTts || nowGuardMs < ttsMuteUntilMs
                if (inTtsGuard) {
                    val ttsElapsedMs = nowGuardMs - ttsStartedAtMs
                    // Trong 550ms đầu khi loa xe bắt đầu phát TTS -> đo đỉnh vang loa thật của xe (ttsPeakEchoRms) để phân biệt giọng chủ xe nói chen ngang
                    if (pausedForTts && ttsElapsedMs < 550L) {
                        if (ttsElapsedMs < 120L) {
                            ttsPeakEchoRms = maxOf(650f, rms * 1.12f)
                        } else if (rms > ttsPeakEchoRms) {
                            ttsPeakEchoRms = rms
                        }
                        bargeInStreak = 0
                    }

                    // Chế độ Chen ngang ngắt lời (bật mặc định): cho phép nói cắt lời ngay khi trợ lý đang đọc
                    if (pausedForTts && prefs.bargeInPriorityListenEnabled && ttsElapsedMs >= 550L) {
                        System.arraycopy(speechBuf, 0, preRing[preRingIdx], 0, chunkSamples)
                        preRingIdx = (preRingIdx + 1) % preRingCount
                        if (preRingFilled < preRingCount) preRingFilled++

                        val bargeProb = if (sileroVad.isReady) sileroVad.speechProbability(speechBuf) else null
                        // Ngưỡng thực tế trong khoang lái: vượt đỉnh vang loa TTS (>= 1.48x) & >= 950 RMS trong ~192ms liên tiếp
                        val bargeRmsThreshold = maxOf(950f, ttsPeakEchoRms * 1.48f, noiseFloor * 2.4f)
                        val isStrongUserVoice = rms >= bargeRmsThreshold && (bargeProb == null || bargeProb >= 0.56f)
                        if (isStrongUserVoice) {
                            bargeInStreak++
                        } else {
                            if (rms > ttsPeakEchoRms && rms < 4500f) {
                                ttsPeakEchoRms = ttsPeakEchoRms * 0.90f + rms * 0.10f
                            }
                            bargeInStreak = (bargeInStreak - 1).coerceAtLeast(0)
                        }

                        if (bargeInStreak >= 6) {
                            lastBargeInMs = nowGuardMs
                            pausedForTts = false
                            ttsMuteUntilMs = 0L
                            bargeInStreak = 0
                            onBargeInInterrupt()
                            inSpeech = true
                            speechFrames = 4
                            silenceFrames = 0
                            utterancePos = copyPreRingToUtterance(preRing, preRingIdx, preRingFilled, utteranceBuf)
                            preRingFilled = 0
                            reportMicState(MicVisualState.LISTENING)
                            emitMicLevel(0.8f, force = true)
                            continue
                        }
                        val liveDuringTts = if (rms > ttsPeakEchoRms * 1.15f) ((rms - ttsPeakEchoRms) / 1500f).coerceIn(0.05f, 0.5f) else 0f
                        emitMicLevel(liveDuringTts)
                        continue
                    }

                    // Xả sạch bộ đệm vòng & trạng thái VAD trong suốt lúc loa xe đang phát TTS + 850ms đuôi vang -> TUYỆT ĐỐI không tự nghe lại mình hay tự cắt tiếng
                    if (inSpeech || preRingFilled > 0 || speechFrames > 0) {
                        resetCapture()
                        sileroVad.resetState()
                    }
                    bargeInStreak = 0
                    emitMicLevel(0f)
                    continue
                }

                // Phát mức âm thanh giọng nói trực tiếp (0..1) ra HUD để nhận biết ngay khi mic đang bắt tiếng
                val levelRef = (noiseFloor * 1.38f).coerceAtLeast(210f)
                val visualVoiceLvl = if (rms > levelRef) {
                    ((rms - levelRef) / 1750f).coerceIn(0.08f, 1f)
                } else {
                    0f
                }
                emitMicLevel(visualVoiceLvl)
                if (isMicTestModeActive) {
                    liveTestLevelListener?.invoke(visualVoiceLvl, rms, inSpeech)
                }
                if (musicActive && !inSpeech) {
                    musicNoiseFloor = (musicNoiseFloor * 0.94f + rms * 0.06f).coerceIn(45f, 1800f)
                }
                // Khuếch đại mềm mượt (Far-Field Software AGC + soft-limiter) riêng cho speechBuf:
                // Giữ độ khuếch đại đủ mạnh ngay cả khi đang mở nhạc trên xe để AEC/Silero vẫn bắt rõ giọng ông chủ
                val targetGain = when {
                    farField && !musicActive && rms >= 24f -> (1450f / rms).coerceIn(1.0f, 5.5f)
                    farField && musicActive && rms in 45f..1150f -> (1550f / rms).coerceIn(1.0f, 3.6f)
                    !musicActive && rms in 45f..700f -> (1200f / rms).coerceIn(1.0f, 3.2f)
                    musicActive && rms in 60f..1000f -> (1350f / rms).coerceIn(1.0f, 2.4f)
                    else -> 1.0f
                }
                val agcCoeff = if (targetGain < smoothAgcGain) 0.38f else 0.14f
                smoothAgcGain += (targetGain - smoothAgcGain) * agcCoeff
                if (smoothAgcGain > 1.05f) {
                    for (i in 0 until read) {
                        val boosted = speechBuf[i].toFloat() * smoothAgcGain
                        val limited = if (kotlin.math.abs(boosted) > 22000f) {
                            val sign = if (boosted >= 0f) 1f else -1f
                            val over = (kotlin.math.abs(boosted) - 22000f) / 10767f
                            sign * (22000f + 10767f * kotlin.math.tanh(over.toDouble()).toFloat())
                        } else boosted
                        speechBuf[i] = limited.toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    }
                }

                val sileroProb = if (sileroVad.isReady) sileroVad.speechProbability(speechBuf) else null

                val isHumanVoice = if (sileroProb != null) {
                    val baseVadThresh = when {
                        musicActive -> if (farField) 0.36f else 0.40f
                        farField -> 0.34f
                        else -> 0.33f
                    }
                    val sensVadDelta = when {
                        sensMult >= 2.0f -> -0.07f
                        sensMult >= 1.4f -> -0.04f
                        sensMult <= 0.7f -> 0.09f
                        sensMult < 0.95f -> 0.05f
                        else -> 0f
                    }
                    val vadThresh = (baseVadThresh + sensVadDelta).coerceIn(0.20f, 0.68f)
                    val minRmsGate = when {
                        musicActive -> if (farField) 70f else 110f
                        farField -> 30f
                        else -> 75f
                    }
                    val passesEnergy = if (musicActive) {
                        rms >= minRmsGate || rms >= musicNoiseFloor * 1.18f
                    } else {
                        rms >= minRmsGate
                    }
                    val detected = sileroProb >= vadThresh && passesEnergy
                    if (!detected && !inSpeech && !musicActive) {
                        noiseFloor = (noiseFloor * 0.96f + rms * 0.04f).coerceIn(110f, 1600f)
                    }
                    detected
                } else {
                    val fa = SpeakerVoiceprintEngine.analyzeFrame(speechBuf, 0, read, noiseFloor, musicActive)
                    if (!fa.isHumanVoice) {
                        noiseFloor = (noiseFloor * 0.96f + fa.rms * 0.04f).coerceIn(110f, 1600f)
                    }
                    fa.isHumanVoice
                }

                if (!inSpeech) {
                    // Lưu liên tục vào bộ đệm vòng 320ms
                    System.arraycopy(speechBuf, 0, preRing[preRingIdx], 0, chunkSamples)
                    preRingIdx = (preRingIdx + 1) % preRingCount
                    if (preRingFilled < preRingCount) preRingFilled++

                    if (isHumanVoice) {
                        speechFrames++
                        val minStartFrames = if (musicActive) 4 else 3
                        if (speechFrames >= minStartFrames) { // ~96-128ms tiếng người -> bắt nhạy từ gọi ngắn nhưng không nháy widget vì tiếng trống nhạc
                            inSpeech = true
                            silenceFrames = 0
                            utterancePos = copyPreRingToUtterance(preRing, preRingIdx, preRingFilled, utteranceBuf)
                            reportMicState(MicVisualState.LISTENING)
                        }
                    } else {
                        speechFrames = 0
                    }
                    continue
                }

                // Đang gom trọn câu nói
                val copyLen = read.coerceAtMost(utteranceBuf.size - utterancePos)
                if (copyLen > 0) {
                    System.arraycopy(speechBuf, 0, utteranceBuf, utterancePos, copyLen)
                    utterancePos += copyLen
                }

                if (isHumanVoice) {
                    speechFrames++
                    silenceFrames = 0
                } else {
                    silenceFrames++
                }

                // Nếu chưa có Zipformer offline ASR -> fallback nhanh (~224ms) sang Android SpeechRecognizer để không hụt đầu câu
                if (!zipformerAsr.isReady && speechFrames >= 7 && utterancePos >= chunkSamples * 8) {
                    val now = System.currentTimeMillis()
                    if (now - lastTriggerMs >= TRIGGER_COOLDOWN_MS) {
                        val sample = SpeakerVoiceprintEngine.extractVoiceprintSmart(utteranceBuf, utterancePos, camPlus)
                        resetCapture()
                        val match = if (sample != null) {
                            voiceprintStore.matchOrAutoEnroll(
                                embedding = sample.embedding,
                                pitchHz = sample.pitchHz,
                                autoLearnNewVoices = prefs.autoLearnNewVoices
                            )
                        } else null
                        val profile = match?.profile
                        val allowed = profile == null || profile.allowReply
                        if (allowed) {
                            releaseRecorder()
                            sileroVad.resetState()
                            lastTriggerMs = now
                            pausedForActiveVoice = true
                            val speakerName = profile?.takeIf { it.isNamed }?.name
                            val newlyEnrolled = if (match?.newlyAutoEnrolled == true && profile != null) profile.name else null
                            onLegacySpeakerDetected(speakerName, newlyEnrolled)
                        } else {
                            lastTriggerMs = now
                        }
                    } else {
                        resetCapture()
                    }
                    continue
                }

                // Chờ người nói dứt câu hoàn toàn (~1.47s khi yên tĩnh để không cắt ngang lúc lấy hơi; ~0.90s khi có nhạc để nhạc nền không giữ treo mic)
                val effectiveEndSilenceFrames = if (musicActive) {
                    if (utterancePos >= chunkSamples * 120) 14 else 28
                } else {
                    END_OF_SPEECH_SILENCE_FRAMES
                }
                val utteranceComplete = silenceFrames >= effectiveEndSilenceFrames || utterancePos >= maxUtteranceSamples - chunkSamples
                if (utteranceComplete) {
                    val capturedLen = utterancePos
                    val voicedTotal = speechFrames
                    resetCapture()
                    sileroVad.resetState()

                    if (voicedTotal < MIN_VOICED_FRAMES || capturedLen < chunkSamples * 12) {
                        continue
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastTriggerMs < UNIFIED_COOLDOWN_MS) {
                        continue
                    }

                    // Nhận dạng câu thoại Tiếng Việt TRƯỚC; chuẩn hóa biên độ mềm để giọng ngồi ghế lái xa mic vẫn bắt cực rõ
                    reportMicState(MicVisualState.ACTIVE_MIC)
                    emitMicLevel(0f, force = true)
                    normalizeUtteranceInPlace(utteranceBuf, capturedLen)
                    val spokenText = zipformerAsr.transcribe(utteranceBuf, capturedLen)?.trim().orEmpty()
                    if (isMicTestModeActive) {
                        if (spokenText.isNotBlank()) {
                            liveTestTranscriptListener?.invoke(spokenText, "Offline AI 68M")
                        } else if (voicedTotal >= MIN_VOICED_FRAMES) {
                            liveTestTranscriptListener?.invoke("(Có tiếng nhưng chưa rõ chữ — thử kéo tăng độ nhạy Mic lên)", "Chưa rõ")
                        }
                        reportMicState(MicVisualState.STANDBY)
                        continue
                    }
                    if (spokenText.length < 2) {
                        // Nếu VAD thu được đoạn thoại dài đáng kể nhưng ASR không tách được chữ rõ -> báo coordinator hỏi lại nếu đang trong mạch hội thoại
                        if (voicedTotal >= MIN_VOICED_FRAMES + 4) {
                            onUnclearUtterance(spokenText, voicedTotal)
                        }
                        reportMicState(MicVisualState.STANDBY)
                        continue
                    }
                    val extractedSample = SpeakerVoiceprintEngine.extractVoiceprintSmart(utteranceBuf, capturedLen, camPlus)
                    val effectiveSample = extractedSample ?: SpeakerVoiceprintEngine.VoiceprintSample(
                        embedding = FloatArray(192),
                        pitchHz = 0f,
                        voicedFrames = voicedTotal,
                        isNeural = false
                    )

                    // Khớp giọng nói (nếu tách được vân giọng thực tế)
                    val shouldAutoCreateUnnamed = prefs.autoLearnNewVoices &&
                        !(prefs.curiousStrangerNamingEnabled && voiceprintStore.hasOwner())
                    val match = if (extractedSample != null) {
                        voiceprintStore.matchOrAutoEnroll(
                            embedding = extractedSample.embedding,
                            pitchHz = extractedSample.pitchHz,
                            autoLearnNewVoices = shouldAutoCreateUnnamed
                        )
                    } else {
                        SpeakerVoiceprintStore.MatchResult(
                            profile = voiceprintStore.getOwnerProfile(),
                            score = 0f,
                            newlyAutoEnrolled = false
                        )
                    }

                    match.profile?.let { matchedProfile ->
                        voiceprintStore.updateProfileSampleMedia(
                            id = matchedProfile.id,
                            transcript = spokenText,
                            pcm = effectiveSample.previewPcm
                        )
                    }
                    lastTriggerMs = now
                    onUnifiedUtterance(spokenText, effectiveSample, match)
                    if (recorder != null && !pausedForActiveVoice && !pausedForEnrollment) {
                        reportMicState(MicVisualState.STANDBY)
                    }
                }
            }
        } finally {
            releaseRecorder()
            if (watchJob == null) {
                runCatching { sileroVad.close() }
                runCatching { camPlus.close() }
                runCatching { zipformerAsr.close() }
            }
        }
    }

    private fun copyPreRingToUtterance(
        ring: Array<ShortArray>,
        ringIdx: Int,
        filled: Int,
        dst: ShortArray
    ): Int {
        var pos = 0
        val start = if (filled < ring.size) 0 else ringIdx
        for (i in 0 until filled) {
            val frame = ring[(start + i) % ring.size]
            val len = frame.size.coerceAtMost(dst.size - pos)
            if (len > 0) {
                System.arraycopy(frame, 0, dst, pos, len)
                pos += len
            }
        }
        return pos
    }

    /**
     * Chuẩn hóa biên độ mềm cho trọn câu thu được (chống giọng xa mic quá nhỏ làm Zipformer bỏ sót).
     */
    private fun normalizeUtteranceInPlace(buf: ShortArray, len: Int) {
        var peak = 0
        for (i in 0 until len) {
            val a = kotlin.math.abs(buf[i].toInt())
            if (a > peak) peak = a
        }
        val farField = prefs.farFieldCabinMicEnabled
        val sensMult = (prefs.micSensitivityPercent / 100f).coerceIn(0.5f, 3.0f)
        val baseMinPeak = if (farField) 180 else 350
        val minPeak = (baseMinPeak / sensMult).toInt().coerceIn(80, 600)
        val maxGain = if (farField) 6.5f else 4.5f
        if (peak in minPeak..15000) {
            val gain = (21000f / peak).coerceIn(1.1f, maxGain)
            for (i in 0 until len) {
                buf[i] = (buf[i] * gain).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
    }

    private fun computeRms(buf: ShortArray, len: Int): Float {
        var sumSq = 0.0
        for (i in 0 until len) {
            val s = buf[i].toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / len.coerceAtLeast(1)).toFloat()
    }

    companion object {
        private const val END_OF_SPEECH_SILENCE_FRAMES = 46 // ~1.47s im lặng thật -> không cắt ngang khi ông chủ dừng lấy hơi giữa câu
        private const val MIN_VOICED_FRAMES = 5             // ~160ms giọng nói tối thiểu -> bắt nhạy từ gọi ngắn ("Fadil", "Con vợ")
        private const val TRIGGER_COOLDOWN_MS = 1_200L
        private const val UNIFIED_COOLDOWN_MS = 350L

        /** Chế độ Thử nhận diện Mic trực tiếp ngay trong Cài đặt (hiển thị sóng + chữ nhận được, không thực thi lệnh). */
        @Volatile
        var isMicTestModeActive: Boolean = false

        @Volatile
        var liveTestLevelListener: ((level01: Float, rms: Float, inSpeech: Boolean) -> Unit)? = null

        @Volatile
        var liveTestTranscriptListener: ((text: String, engineTag: String) -> Unit)? = null
    }
}
