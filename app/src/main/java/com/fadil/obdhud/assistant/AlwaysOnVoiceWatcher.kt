package com.fadil.obdhud.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.obd.FytSyuCanbusBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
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
        match: SpeakerVoiceprintStore.MatchResult,
        isMusicPlaying: Boolean,
        capturedDuringTts: Boolean
    ) -> Unit,
    private val onLegacySpeakerDetected: (speakerName: String?, newlyEnrolledName: String?) -> Unit,
    private val onMicStateChanged: (MicVisualState) -> Unit = {},
    private val onMicLevelChanged: (Float) -> Unit = {},
    private val onVoicePcmFrame: (pcm: ShortArray, len: Int, rms: Float, noiseFloor: Float) -> Unit = { _, _, _, _ -> },
    private val onCabinRmsSample: (Double) -> Unit = {},
    private val onUnclearUtterance: (rawFragment: String, voicedFrames: Int) -> Unit = { _, _ -> },
    private val onEarlyVoiceOnset: () -> Unit = {}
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
    @Volatile private var currentSpeedKmh: Int = 0
    @Volatile private var noiseFloorNudgeRms: Float = 0f
    private var lastOxproMediaCheckMs: Long = 0L
    private var cachedOxproExternalMediaActive: Boolean = false
    private var lastAmPollMs: Long = 0L
    private var cachedStreamMutedOrZero: Boolean = false
    private var cachedAmMusicActive: Boolean = false
    private var lastMusicActiveMs: Long = 0L
    private val asrDecodeBusy = AtomicBoolean(false)
    private var watchJob: Job? = null
    @Volatile private var lastTriggerMs = 0L

    fun updateVehicleSpeed(speedKmh: Int?) {
        currentSpeedKmh = (speedKmh ?: 0).coerceAtLeast(0)
    }

    @Volatile private var audioRefCapturer: SystemAudioRefCapturer? = null
    private val musicAecEngine = TwoChannelMusicAecEngine()

    fun attachAudioRefCapturer(capturer: SystemAudioRefCapturer?) {
        audioRefCapturer = capturer
        musicAecEngine.reset()
    }

    fun getMusicAecTelemetry(): TwoChannelMusicAecEngine.AecTelemetry = musicAecEngine.getTelemetry()

    private val sileroVad = SileroVadOnnx(VoiceModelDownloader.sileroFile(context))
    private val gtcrnEnhancer = GtcrnSpeechEnhancerOnnx(VoiceModelDownloader.gtcrnFile(context))
    private val dpdfNetEnhancer = DpdfNetSpeechEnhancerOnnx(
        primaryModelFile = VoiceModelDownloader.dpdfNet8File(context),
        fallbackModelFile = VoiceModelDownloader.dpdfNet4File(context),
        attenuationLimitDb = 12.0f
    )
    private val carMicFrontEndDsp = CarMicFrontEndDsp()
    @Volatile private var forcePttRequestedMs: Long = 0L
    @Volatile private var forcePttActiveUntilMs: Long = 0L

    /**
     * Kích hoạt thu âm cưỡng bức Push-to-Talk (từ phím vô-lăng SWC hoặc nút mic HUD):
     * Bỏ qua độ trễ VAD, vào thẳng trạng thái LISTENING trong 6.5 giây để chủ xe nói ngay kể cả khi ồn gầm/nhạc to!
     */
    fun triggerPushToTalkCapture(): Boolean {
        if (!isRunning() || !zipformerAsr.isReady) return false
        val now = System.currentTimeMillis()
        forcePttRequestedMs = now
        forcePttActiveUntilMs = now + 6_500L
        pausedForTts = false
        ttsMuteUntilMs = 0L
        return true
    }
    private val camPlus = CamPlusSpeakerOnnx(VoiceModelDownloader.camPlusFile(context))
    private val zipformerAsr = ZipformerViAsrOnnx { VoiceModelDownloader.activeViAsrDir(context) }

    /**
     * Được gọi khi VoiceConversationCoordinator xác nhận câu vừa nghe trong lúc TTS đang đọc
     * là lệnh dừng/đổi ý quan trọng và đã chủ động ngắt TTS -> chặn onStart trễ khóa ngược mic.
     */
    fun notifyExternalInterruptAccepted() {
        lastBargeInMs = System.currentTimeMillis()
        pausedForTts = false
        ttsMuteUntilMs = 0L
    }

    fun setPausedForTts(paused: Boolean) {
        if (paused) {
            // Chặn callback onStart trễ từ câu TTS vừa bị người dùng ngắt lời (barge-in) làm khóa ngược mic
            if ((System.currentTimeMillis() - lastBargeInMs) < 1_500L) return
            if (!pausedForTts) ttsStartedAtMs = System.currentTimeMillis()
            pausedForTts = true
            ttsMuteUntilMs = Long.MAX_VALUE
        } else {
            pausedForTts = false
            // Đuôi vang 520ms (tính cả độ trễ buffer 100-250ms khi âm thanh đi qua app lọc âm/EQ/DSP trên Android)
            val justBargedIn = (System.currentTimeMillis() - lastBargeInMs) < 1_500L
            ttsMuteUntilMs = if (justBargedIn) 0L else System.currentTimeMillis() + 520L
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
            gtcrnEnhancer.init()
            dpdfNetEnhancer.init()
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
            runCatching { gtcrnEnhancer.close() }
            runCatching { dpdfNetEnhancer.close() }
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
        val aecOutBuf = ShortArray(chunkSamples)
        val speechBuf = ShortArray(chunkSamples)
        val cleanSpeechBuf = ShortArray(chunkSamples)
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
        var hp2PrevIn = 0f
        var hp2PrevOut = 0f
        // Trạng thái bộ lọc thông thấp Butterworth bậc 2 (tạo bộ lọc thông dải chuẩn giọng người ~110Hz - 4.4kHz)
        var lpfZ1 = 0f
        var lpfZ2 = 0f
        var smoothAgcGain = 1.0f
        // v3.55.39: Khởi tạo nền ồn thấp (25f thay vì 90f) để không khóa chết giọng nhỏ trong cabin yên tĩnh trên mic lỗ OXPRO
        var noiseFloor = 25f

        var inSpeech = false
        var capturedDuringTts = false
        var speechFrames = 0
        var silenceFrames = 0
        var bargeInStreak = 0
        var ttsEchoRms = 240f
        var ttsPauseFrames = 0
        var utterancePos = 0
        var lastVoicedUtterancePos = 0
        var zeroFramesStreak = 0
        var shortReadStreak = 0
        var lastZeroRecoveryMs = 0L
        var musicNoiseFloor = 180f
        var musicSeenInUtterance = false
        var maxSileroProbInUtterance = 0f
        var idleVadFrames = 0
        var audioSourceIdx = 0

        fun releaseRecorder() {
            runCatching { aec?.release() }
            aec = null
            runCatching { agc?.release() }
            agc = null
            runCatching { ns?.release() }
            ns = null
            hpPrevIn = 0f
            hpPrevOut = 0f
            hp2PrevIn = 0f
            hp2PrevOut = 0f
            lpfZ1 = 0f
            lpfZ2 = 0f
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            recorder = null
        }

        fun resetCapture() {
            inSpeech = false
            capturedDuringTts = false
            speechFrames = 0
            silenceFrames = 0
            bargeInStreak = 0
            utterancePos = 0
            lastVoicedUtterancePos = 0
            preRingFilled = 0
            musicSeenInUtterance = false
            maxSileroProbInUtterance = 0f
            if (recorder != null && !pausedForActiveVoice && !pausedForEnrollment) {
                reportMicState(MicVisualState.STANDBY)
            }
        }

        try {
            while (scope.isActive && prefs.alwaysOnVoiceEnabled) {
                val audioMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
                val btScoActive = runCatching { audioManager?.isBluetoothScoOn == true }.getOrDefault(false)
                // Đầu OXPRO X360 / FYT khi bật Camera 360 hoặc AVM thường bật MODE_IN_COMMUNICATION dù không gọi điện -> chỉ tạm dừng mic khi có cuộc gọi thật hoặc BT SCO đang chạy!
                val inPhoneOrVoipCall = audioMode == AudioManager.MODE_IN_CALL ||
                    audioMode == AudioManager.MODE_RINGTONE ||
                    (audioMode == AudioManager.MODE_IN_COMMUNICATION && btScoActive)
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
                    // Xoay vòng 3 nguồn mic (VOICE_RECOGNITION -> MIC -> VOICE_COMMUNICATION) để nếu Camera 360 / AVM trên OXPRO khóa 1 luồng thì tự chuyển sang luồng còn sống ngay
                    val sourceOrder = listOf(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        MediaRecorder.AudioSource.MIC,
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        MediaRecorder.AudioSource.UNPROCESSED
                    )
                    var rec: AudioRecord? = null
                    for (offset in 0 until sourceOrder.size) {
                        val src = sourceOrder[(audioSourceIdx + offset) % sourceOrder.size]
                        val candidate = runCatching {
                            AudioRecord(
                                src,
                                SpeakerVoiceprintEngine.SAMPLE_RATE,
                                AudioFormat.CHANNEL_IN_MONO,
                                AudioFormat.ENCODING_PCM_16BIT,
                                minBuf * 2
                            )
                        }.getOrNull()
                        if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                            rec = candidate
                            audioSourceIdx = (audioSourceIdx + offset) % sourceOrder.size
                            break
                        } else {
                            runCatching { candidate?.release() }
                        }
                    }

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

                    // Giữ AutomaticGainControl phần cứng để khuếch đại mic lỗ nhỏ trên táp-lô OXPRO (cách người lái 70-90cm) luôn bắt giọng rõ nhạy
                    if (AutomaticGainControl.isAvailable()) {
                        agc = runCatching {
                            AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = true }
                        }.getOrNull()
                    }
                    // KHÔNG bật NoiseSuppressor phần cứng trên đầu OXPRO/FYT (chip Unisoc UIS7862):
                    // Bộ lọc NS 1-mic của HAL thường nuốt luôn giọng người nói xa mic ngay khi xe lăn bánh có tiếng ồn đường!
                    // Đã có bộ lọc thông cao 2 tầng 120Hz + AI Silero VAD chuyên trị tiếng ồn đường sạch hơn nhiều.
                    ns = null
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
                    shortReadStreak = 0
                    sileroVad.resetState()
                    reportMicState(MicVisualState.STANDBY)
                }

                val activeRec = recorder ?: continue
                if (activeRec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    shortReadStreak = 0
                    releaseRecorder()
                    resetCapture()
                    reportMicState(MicVisualState.DISCONNECTED)
                    emitMicLevel(0f, force = true)
                    delay(800L)
                    continue
                }

                val read = activeRec.read(frameBuf, 0, frameBuf.size)
                if (read < 0) {
                    // Mic bị Camera 360 / hệ thống thu hồi -> xoay sang nguồn mic kế tiếp & tự kết nối lại ngay
                    com.fadil.obdhud.diagnostics.RuntimeHealthMonitor.recordEvent("MIC_RECOVERY", "Mic bị thu hồi (read=$read), tự xoay nguồn mic", autoHealed = true)
                    shortReadStreak = 0
                    audioSourceIdx = (audioSourceIdx + 1) % 4
                    releaseRecorder()
                    resetCapture()
                    reportMicState(MicVisualState.DISCONNECTED)
                    emitMicLevel(0f, force = true)
                    delay(800L)
                    continue
                }
                if (read < chunkSamples) {
                    shortReadStreak++
                    if (shortReadStreak >= 40) {
                        // Audio HAL trả 0 liên tục sau cuộc gọi Bluetooth / ZLink / Cam 360 -> tự khởi tạo lại AudioRecord
                        shortReadStreak = 0
                        audioSourceIdx = (audioSourceIdx + 1) % 4
                        releaseRecorder()
                        resetCapture()
                        reportMicState(MicVisualState.DISCONNECTED)
                        emitMicLevel(0f, force = true)
                        delay(700L)
                    } else {
                        delay(35L)
                    }
                    continue
                }
                shortReadStreak = 0

                // 1) Giữ nguyên luồng mic thô tự nhiên (KHÔNG lọc, KHÔNG cắt ngưỡng) cho hiệu ứng LED/HUD khi không bật nhạc
                val rawRms = computeRms(frameBuf, read)
                onCabinRmsSample(rawRms.toDouble())
                val mcuMutedOrZero = FytSyuCanbusBridge.liveMcuMuted || FytSyuCanbusBridge.liveMcuVolume == 0
                val nowMediaMs = System.currentTimeMillis()
                // Tín hiệu số trực tiếp từ Audio Output Mix (Visualizer(0)): nhận đúng nhạc đang phát kể cả khi đi qua app EQ/DSP lọc âm Android, và = false khi EQ chạy ngầm lúc tạm dừng!
                val activeRefCap = audioRefCapturer
                val refMusicAudible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    activeRefCap?.isDigitalMusicAudible(1_200L) == true
                val directDigitalMixPlaying = com.fadil.obdhud.overlay.EdgeLedOverlayController.isDirectDigitalAudioActive(1_200L) || refMusicAudible
                if (nowMediaMs - lastAmPollMs >= 400L) {
                    lastAmPollMs = nowMediaMs
                    cachedStreamMutedOrZero = runCatching {
                        audioManager != null && (
                            audioManager.isStreamMute(AudioManager.STREAM_MUSIC) ||
                                audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) <= 0
                            )
                    }.getOrDefault(false)
                    cachedAmMusicActive = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
                }
                val streamMutedOrZero = cachedStreamMutedOrZero
                if (nowMediaMs - lastOxproMediaCheckMs >= 900L) {
                    lastOxproMediaCheckMs = nowMediaMs
                    val sessionPlaying = com.fadil.obdhud.service.OxproNotificationListenerService.isAnyMediaPlayingNow(context)
                    // Với nguồn phần cứng MCU (Radio/BT A2DP): chỉ tính là đang phát nếu loa thực sự đang có âm lượng nền rõ rệt (rawRms >= 220f), không khóa khi im lặng!
                    val mcuHardwareAudible = FytSyuCanbusBridge.isMcuMediaSourceActive() && !inSpeech && rawRms >= 220f
                    cachedOxproExternalMediaActive = ((sessionPlaying || directDigitalMixPlaying) && !mcuMutedOrZero) || mcuHardwareAudible
                }
                // Khi đầu Android cài thêm phần mềm lọc âm / EQ / DSP: AudioManager.isMusicActive có thể giữ true ngay cả lúc nhạc đã tạm dừng (idle AudioTrack/Effect)!
                // Do đó nếu chỉ có isMusicActive=true (chưa có MediaSession/Visualizer xác nhận), đối chiếu thêm mức âm thanh thực tế để không khóa nhầm mic lúc xe yên tĩnh.
                val amMusicFlag = cachedAmMusicActive && !streamMutedOrZero && !mcuMutedOrZero
                val refCapturerRunningSilent = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    activeRefCap?.isActive == true && !refMusicAudible
                val amMusicVerified = amMusicFlag && !refCapturerRunningSilent && (
                    cachedOxproExternalMediaActive ||
                    directDigitalMixPlaying ||
                    (rawRms >= 320f && musicNoiseFloor >= 280f)
                )
                val rawMusicNow = amMusicVerified ||
                    cachedOxproExternalMediaActive ||
                    (directDigitalMixPlaying && !mcuMutedOrZero) ||
                    FadilMelodyHumEngine.isHumming
                if (rawMusicNow) lastMusicActiveMs = nowMediaMs
                // Đuôi giữ ngắn 1.5 giây để vừa tránh lọt nhịp vừa cho phép nói chuyện ngay khi vừa tắt/tạm dừng nhạc
                val musicActive = rawMusicNow || (nowMediaMs - lastMusicActiveMs in 1L..1_500L)
                // Luôn đẩy khung PCM sang EdgeLedOverlayController: nếu Visualizer(0) có nhạc số thật thì nó tự ưu tiên nhạc số 100%;
                // còn trên đầu Android ô tô OXPRO/FYT (nơi Visualizer(0) trả về 0 do MCU trộn âm), LED sẽ tự động nháy mượt theo nhạc loa xe!
                onVoicePcmFrame(frameBuf, read, rawRms, noiseFloor)

                // 2) Tách riêng bản sao speechBuf có lọc thông cao (115Hz khi bật Thu xa toàn cabin để cắt ù lốp/điều hòa, 85Hz khi thường)
                //    và áp dụng trực tiếp hệ số Độ nhạy Mic người dùng chỉnh (50%..300%, có bộ giới hạn mềm chống vỡ tiếng)
                val farField = prefs.farFieldCabinMicEnabled
                val isDriving = currentSpeedKmh >= 15
                val sensMult = (prefs.micSensitivityPercent / 100f).coerceIn(0.5f, 3.5f)
                // Lọc thông cao 2 tầng tối ưu giọng nam & tiếng Việt (~120Hz khi xe chạy >=15 km/h):
                // Cắt sạch tiếng ù lốp/gầm 20-85Hz nhưng KHÔNG làm hụt tần số gốc giọng nam (110-180Hz) & thanh huyền/nặng!
                val alpha1 = when {
                    isDriving -> 0.952f
                    farField -> 0.956f
                    else -> 0.965f
                }
                val alpha2 = when {
                    isDriving -> 0.958f
                    farField -> 0.960f
                    else -> 0.968f
                }
                val pendingNudge = noiseFloorNudgeRms
                if (pendingNudge > 0f) {
                    noiseFloor = maxOf(noiseFloor, pendingNudge).coerceIn(14f, 1600f)
                    noiseFloorNudgeRms = 0f
                }
                // Bộ lọc thông thấp Butterworth bậc 2 (16kHz): 4.1kHz khi xe chạy (cắt rít gió/lốp/quạt), 4.4kHz khi đứng yên (giữ sắc nét phụ âm s/x/ch/tr)
                val lpfB0 = if (isDriving) 0.304489f else 0.340448f
                val lpfB1 = if (isDriving) 0.608979f else 0.680896f
                val lpfB2 = if (isDriving) 0.304489f else 0.340448f
                val lpfA1 = if (isDriving) 0.046010f else 0.184214f
                val lpfA2 = if (isDriving) 0.171947f else 0.177578f
                val aecApplied = if (prefs.twoChannelMusicAecEnabled && refMusicAudible && read == chunkSamples) {
                    musicAecEngine.processFrame(frameBuf, activeRefCap, aecOutBuf)
                } else {
                    false
                }
                val procSrc = if (aecApplied) aecOutBuf else frameBuf
                for (i in 0 until read) {
                    val x = procSrc[i].toFloat()
                    val y1 = alpha1 * (hpPrevOut + x - hpPrevIn)
                    hpPrevIn = x
                    hpPrevOut = y1
                    val yHp = alpha2 * (hp2PrevOut + y1 - hp2PrevIn)
                    hp2PrevIn = y1
                    hp2PrevOut = yHp
                    val y = lpfB0 * yHp + lpfZ1
                    lpfZ1 = lpfB1 * yHp - lpfA1 * y + lpfZ2
                    lpfZ2 = lpfB2 * yHp - lpfA2 * y
                    speechBuf[i] = y.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                carMicFrontEndDsp.processFrameInPlace(
                    frame = speechBuf,
                    length = read,
                    sensMult = sensMult,
                    noiseFloorRms = noiseFloor,
                    musicActive = musicActive,
                    agcEnabled = prefs.adaptiveAgc2Enabled
                )
                System.arraycopy(speechBuf, 0, cleanSpeechBuf, 0, read)

                val rms = computeRms(speechBuf, read)
                // Phát hiện Android/FYT tự tắt tiếng mic về 0 tuyệt đối khi chạy nền (~3.5s liên tục) -> tự khôi phục
                if (rms < 0.5f) {
                    zeroFramesStreak++
                    if (zeroFramesStreak >= 45) {
                        zeroFramesStreak = 0
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastZeroRecoveryMs >= 2_500L) {
                            com.fadil.obdhud.diagnostics.RuntimeHealthMonitor.recordEvent("MIC_RECOVERY", "Mic trả về toàn 0 (>3.5s), tự khởi tạo lại luồng thu", autoHealed = true)
                            lastZeroRecoveryMs = nowMs
                            audioSourceIdx = (audioSourceIdx + 1) % 4
                            releaseRecorder()
                            resetCapture()
                            reportMicState(MicVisualState.DISCONNECTED)
                            emitMicLevel(0f, force = true)
                            delay(350L)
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
                if (inTtsGuard && !(inSpeech && capturedDuringTts)) {
                    val ttsElapsedMs = nowGuardMs - ttsStartedAtMs
                    // Trong 320ms đầu khi loa xe vừa phát TTS -> đo nền vang loa thực tế
                    if (pausedForTts && ttsElapsedMs < 320L) {
                        val floorRef = (noiseFloor * 1.35f).coerceAtLeast(90f)
                        if (ttsElapsedMs < 96L) {
                            ttsEchoRms = maxOf(floorRef, rms)
                        } else {
                            ttsEchoRms = (ttsEchoRms * 0.72f + maxOf(floorRef, rms) * 0.28f).coerceIn(floorRef, 3500f)
                        }
                        ttsPauseFrames = 0
                        bargeInStreak = 0
                    }

                    // Lắng nghe song công KHÔNG cắt ngang TTS vội:
                    // Vẫn để TTS nói trọn câu trong khi thu ngầm câu người lái -> nhận diện xong ASR mới quyết định:
                    // (1) Lệnh dừng/đổi ý quan trọng -> ngắt TTS ngay; (2) Câu hỏi có nghĩa -> xếp hàng trả lời nối tiếp sau khi đọc xong; (3) Tiếng ồn/nhiễu -> bỏ qua im lặng!
                    if (pausedForTts && prefs.bargeInPriorityListenEnabled && ttsElapsedMs >= 320L && zipformerAsr.isReady) {
                        val bargeGain = when {
                            farField && rms in 40f..950f -> (1200f / rms).coerceIn(1.0f, 2.4f)
                            !farField && rms in 60f..950f -> (1100f / rms).coerceIn(1.0f, 1.9f)
                            else -> 1.0f
                        }
                        if (bargeGain > 1.05f) {
                            for (i in 0 until read) {
                                val boosted = speechBuf[i].toFloat() * bargeGain
                                speechBuf[i] = boosted.toInt()
                                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                            }
                        }

                        System.arraycopy(speechBuf, 0, preRing[preRingIdx], 0, chunkSamples)
                        preRingIdx = (preRingIdx + 1) % preRingCount
                        if (preRingFilled < preRingCount) preRingFilled++

                        val bargeProb = if (sileroVad.isReady) sileroVad.speechProbability(speechBuf) else null
                        val minBargeRms = if (farField) {
                            maxOf(160f, noiseFloor * 1.75f)
                        } else {
                            maxOf(220f, noiseFloor * 1.95f)
                        }
                        val overEchoThreshold = if (musicActive) {
                            maxOf(minBargeRms, ttsEchoRms * 1.50f, musicNoiseFloor * 1.40f)
                        } else {
                            maxOf(minBargeRms, ttsEchoRms * 1.32f)
                        }
                        val inTtsBreathGap = !musicActive && rms < ttsEchoRms * 0.65f
                        if (inTtsBreathGap) {
                            ttsPauseFrames = (ttsPauseFrames + 1).coerceAtMost(20)
                        }

                        val isBreathGapVoice = ttsPauseFrames >= 2 &&
                            rms >= minBargeRms &&
                            (bargeProb != null && bargeProb >= 0.62f)
                        val requiredBargeProb = if (musicActive) 0.68f else 0.56f
                        val isOverSpeechVoice = rms >= overEchoThreshold &&
                            (bargeProb == null || bargeProb >= requiredBargeProb)
                        val isStrongUserVoice = isOverSpeechVoice || isBreathGapVoice

                        if (isStrongUserVoice) {
                            bargeInStreak++
                        } else {
                            val floorRef = (noiseFloor * 1.25f).coerceAtLeast(85f)
                            ttsEchoRms = if (rms > ttsEchoRms && rms < 3800f) {
                                (ttsEchoRms * 0.90f + rms * 0.10f).coerceIn(floorRef, 3500f)
                            } else {
                                (ttsEchoRms * 0.94f + maxOf(floorRef, rms) * 0.06f).coerceIn(floorRef, 3500f)
                            }
                            if (!inTtsBreathGap) ttsPauseFrames = 0
                            bargeInStreak = (bargeInStreak - 1).coerceAtLeast(0)
                        }

                        val isVeryClearVoice = (bargeProb != null && bargeProb >= 0.74f && rms >= overEchoThreshold * 1.15f) || isBreathGapVoice
                        val requiredFrames = if (isVeryClearVoice) 4 else 5 // ~128ms - 160ms giọng thật vượt vang loa -> bắt đầu thu ngầm
                        if (bargeInStreak >= requiredFrames) {
                            if (musicActive) onEarlyVoiceOnset()
                            bargeInStreak = 0
                            ttsPauseFrames = 0
                            // KHÔNG gọi onBargeInInterrupt() ở đây để TTS không bị cắt cụt vì tiếng ồn/lời đệm!
                            inSpeech = true
                            capturedDuringTts = true
                            speechFrames = 4
                            silenceFrames = 0
                            maxSileroProbInUtterance = maxOf(0.75f, bargeProb ?: 0.75f)
                            musicSeenInUtterance = musicActive
                            utterancePos = copyPreRingToUtterance(preRing, preRingIdx, preRingFilled, utteranceBuf, maxFrames = 6)
                            lastVoicedUtterancePos = utterancePos
                            preRingFilled = 0
                            emitMicLevel(0.65f, force = true)
                            continue
                        }
                        val liveDuringTts = if (rms > ttsEchoRms * 1.08f) {
                            ((rms - ttsEchoRms) / (ttsEchoRms * 1.2f + 350f)).coerceIn(0.08f, 0.55f)
                        } else {
                            0f
                        }
                        emitMicLevel(liveDuringTts)
                        continue
                    }

                    // Xả sạch bộ đệm vòng & trạng thái VAD trong suốt lúc loa xe đang phát TTS (nếu tắt chen ngang) + 350ms đuôi vang
                    if (inSpeech || preRingFilled > 0 || speechFrames > 0) {
                        resetCapture()
                        sileroVad.resetState()
                    }
                    bargeInStreak = 0
                    ttsPauseFrames = 0
                    emitMicLevel(0f)
                    continue
                }

                // Tùy chọn người dùng: tắt trả lời khi xe đang bật nhạc -> tạm nghỉ VAD/ASR hoàn toàn lúc loa đang phát nhạc (chống nghe nhầm lời ca sĩ & tiết kiệm CPU)
                if (musicActive && !prefs.replyWhileMusicPlayingEnabled) {
                    if (inSpeech || preRingFilled > 0 || speechFrames > 0) {
                        resetCapture()
                        sileroVad.resetState()
                        reportMicState(MicVisualState.STANDBY)
                    }
                    emitMicLevel(0f)
                    continue
                }

                // Phát mức âm thanh giọng nói trực tiếp (0..1) ra HUD nhạy cả với giọng nhỏ để chủ xe thấy ngay mic đang bắt tiếng
                val levelRef = (noiseFloor * 1.25f).coerceAtLeast(30f)
                val levelSpan = if (farField) 850f else 1500f
                val visualVoiceLvl = if (rms > levelRef) {
                    ((rms - levelRef) / levelSpan).coerceIn(0.10f, 1f)
                } else {
                    0f
                }
                emitMicLevel(visualVoiceLvl)
                if (isMicTestModeActive) {
                    liveTestLevelListener?.invoke(visualVoiceLvl, rms, inSpeech)
                }
                val musicDuckedNow = com.fadil.obdhud.alert.SmoothMusicDuckController.isCurrentlyDucked
                if (musicActive && !inSpeech) {
                    // Khi nhạc vừa được hạ nhanh xuống để nghe chủ xe -> hạ musicNoiseFloor nhanh gấp 5 lần để mic bắt giọng nhạy ngay!
                    val floorAlpha = if (musicDuckedNow && rms < musicNoiseFloor) 0.30f else 0.06f
                    musicNoiseFloor = (musicNoiseFloor * (1f - floorAlpha) + rms * floorAlpha).coerceIn(30f, 1800f)
                }
                // Khuếch đại mềm mượt (Smart Soft-Voice AGC + soft-limiter) riêng cho speechBuf:
                // Chỉ tăng gain vừa phải (tối đa 3.2x) khi có tín hiệu vượt nhẹ nền ồn hoặc đang nói -> tránh thổi phồng tiếng quạt gió/nền ồn làm méo Silero & Zipformer!
                val agcFloorMult = when {
                    musicActive -> 1.08f
                    isDriving -> 1.22f
                    else -> 1.04f
                }
                val signalAboveFloor = inSpeech || rms >= (if (musicActive) musicNoiseFloor * agcFloorMult else noiseFloor * agcFloorMult)
                // Khi người dùng kéo Độ nhạy Mic xuống thấp (<100%), KHÔNG cho AGC tự khuếch đại ngược lại làm mất tác dụng thanh trượt!
                val agcAllowed = sensMult >= 0.90f && !prefs.adaptiveAgc2Enabled && !musicActive
                val agcMaxScale = when {
                    sensMult < 0.90f -> 1.0f
                    sensMult < 1.15f -> 0.85f
                    sensMult >= 2.0f -> 1.25f
                    else -> 1.0f
                }
                val targetGain = when {
                    !agcAllowed || !signalAboveFloor -> 1.0f
                    isDriving && !musicActive && rms >= 12f -> (1350f / rms).coerceIn(1.0f, (if (farField) 2.6f else 2.1f) * agcMaxScale)
                    farField && !musicActive && rms >= 10f -> (1400f / rms).coerceIn(1.0f, 3.2f * agcMaxScale)
                    farField && musicActive && rms in 20f..1200f -> (1400f / rms).coerceIn(1.0f, 2.4f * agcMaxScale)
                    !musicActive && rms in 16f..900f -> (1250f / rms).coerceIn(1.0f, 2.4f * agcMaxScale)
                    musicActive && rms in 30f..1000f -> (1250f / rms).coerceIn(1.0f, 2.0f * agcMaxScale)
                    else -> 1.0f
                }
                val agcCoeff = if (targetGain < smoothAgcGain) 0.38f else 0.28f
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
                // Tự làm mới trạng thái RNN của Silero VAD định kỳ (~25 giây lúc rảnh/im lặng) để không bị trôi/bão hòa khi chạy cao tốc hoặc bật nhạc lâu!
                if (!inSpeech && speechFrames == 0 && sileroProb != null) {
                    if (sileroProb < 0.25f) {
                        idleVadFrames++
                        if (idleVadFrames >= 780) {
                            sileroVad.resetState()
                            idleVadFrames = 0
                        }
                    } else {
                        idleVadFrames = 0
                    }
                } else {
                    idleVadFrames = 0
                }

                // Kiểm tra yêu cầu Push-to-Talk (phím vô-lăng SWC / nút mic HUD) -> vào thẳng LISTENING không chờ VAD!
                if (forcePttRequestedMs > 0L) {
                    forcePttRequestedMs = 0L
                    inSpeech = true
                    capturedDuringTts = false
                    speechFrames = 4
                    silenceFrames = 0
                    maxSileroProbInUtterance = 0.80f
                    utterancePos = copyPreRingToUtterance(preRing, preRingIdx, preRingFilled, utteranceBuf)
                    lastVoicedUtterancePos = utterancePos
                    preRingFilled = 0
                    reportMicState(MicVisualState.LISTENING)
                }

                val effectiveMusicStrict = musicActive && !musicDuckedNow
                // Bộ cộng hưởng Dual-Detector: chỉ bổ trợ Silero VAD khi KHÔNG đang phát nhạc chưa hạ (tránh giọng ca sĩ trong bài hát tự kích mic liên tục!)
                val vocalBandBoost = if (effectiveMusicStrict) 0f else computeVocalBandBoost(speechBuf, read)
                val boostedSileroProb = sileroProb?.let { p ->
                    if (!effectiveMusicStrict && vocalBandBoost >= 0.58f && p in 0.22f..0.55f) (p + 0.08f).coerceAtMost(0.95f) else p
                }

                // Phản xạ sớm khi chủ xe thực sự cất tiếng VƯỢT TRỘI lên trên nền nhạc:
                // Yêu cầu năng lượng phải vượt rõ rệt nền nhạc hiện tại (>= 1.38x musicNoiseFloor) để tiếng ca sĩ không tự kích hoạt hạ nhạc liên tục!
                if (effectiveMusicStrict && !inSpeech) {
                    val aecDoubleTalk = aecApplied && musicAecEngine.getTelemetry().doubleTalkActive
                    val strongSpikeOverMusic = rms >= maxOf(95f, musicNoiseFloor * 1.38f)
                    val earlyProbHit = boostedSileroProb != null && (
                        (boostedSileroProb >= 0.62f && strongSpikeOverMusic) ||
                        (aecDoubleTalk && boostedSileroProb >= 0.48f && rms >= maxOf(70f, musicNoiseFloor * 1.20f))
                    )
                    if (earlyProbHit) {
                        onEarlyVoiceOnset()
                    }
                }

                val isHumanVoice = if (sileroProb != null) {
                    val baseVadThresh = when {
                        effectiveMusicStrict -> if (farField) 0.56f else 0.62f
                        musicActive -> if (farField) 0.30f else 0.34f
                        farField -> 0.22f
                        else -> 0.24f
                    }
                    // Độ nhạy Mic (50%..350%) tác động TRỰC TIẾP và RÕ RỆT lên cả 3 cửa: ngưỡng Silero VAD, ngưỡng năng lượng tối thiểu, và độ vượt nền ồn!
                    val sensVadDelta = when {
                        sensMult >= 2.6f -> -0.11f
                        sensMult >= 2.0f -> -0.08f
                        sensMult >= 1.4f -> -0.04f
                        sensMult <= 0.60f -> 0.24f
                        sensMult <= 0.75f -> 0.16f
                        sensMult < 0.95f -> 0.08f
                        else -> 0f
                    }
                    val vadThresh = (baseVadThresh + sensVadDelta).coerceIn(0.16f, 0.78f)
                    // Ngưỡng RMS tối thiểu nghịch đảo theo độ nhạy (50% đòi hỏi tiếng to hơn ~3 lần, 250-350% bắt cả giọng rất nhỏ/xa)
                    val sensRmsScale = (1.0f / (sensMult * sensMult)).coerceIn(0.22f, 3.8f)
                    val baseMinRms = when {
                        effectiveMusicStrict -> if (farField) 34f else 60f
                        musicActive -> if (farField) 18f else 28f
                        farField -> 10f
                        else -> 14f
                    }
                    val minRmsGate = (baseMinRms * sensRmsScale).coerceIn(5f, 380f)
                    // Hệ số vượt nền ồn cũng thay đổi theo độ nhạy để noiseFloor không triệt tiêu thanh trượt
                    val floorMarginAdd = when {
                        sensMult <= 0.60f -> 0.55f
                        sensMult <= 0.75f -> 0.32f
                        sensMult < 0.95f -> 0.14f
                        sensMult >= 2.2f -> -0.05f
                        else -> 0f
                    }
                    val confProbMusic = ((if (musicDuckedNow) 0.44f else 0.54f) + sensVadDelta).coerceIn(0.30f, 0.85f)
                    val confProbQuiet = (0.42f + sensVadDelta).coerceIn(0.26f, 0.82f)
                    val softProbMusic = ((if (musicDuckedNow) 0.38f else 0.48f) + sensVadDelta).coerceIn(0.26f, 0.82f)
                    val softProbDrive = (0.35f + sensVadDelta).coerceIn(0.22f, 0.78f)
                    // v3.55.27: Dùng boostedSileroProb (đã cộng hưởng formant giọng nói khi không phải nhạc chưa duck)
                    // để bắt tốt giọng khàn/nhỏ lúc ốm, và khi nhạc đã duck nhỏ (PTT/đối thoại) thì so năng lượng với noiseFloor yên tĩnh thay vì musicNoiseFloor cũ!
                    val boostedProb = boostedSileroProb ?: sileroProb
                    val activeMusicFloor = if (musicDuckedNow) noiseFloor else musicNoiseFloor
                    val neuralVoiceConfident = if (musicActive) {
                        boostedProb >= confProbMusic && rms >= maxOf(minRmsGate, activeMusicFloor * (1.08f + floorMarginAdd))
                    } else {
                        // v3.55.39: Khi cabin yên tĩnh & AI Silero chắc chắn có tiếng người -> ưu tiên tin Silero để không bị nền ồn cũ chặn chết giọng nhỏ
                        (boostedProb >= (confProbQuiet + 0.14f) && rms >= minRmsGate) ||
                            (boostedProb >= confProbQuiet && rms >= maxOf(minRmsGate, noiseFloor * (1.01f + floorMarginAdd * 0.5f)))
                    }
                    val highConfSoftVoice = neuralVoiceConfident || if (musicActive) {
                        boostedProb >= softProbMusic && rms >= maxOf(minRmsGate, activeMusicFloor * (1.04f + floorMarginAdd))
                    } else if (isDriving) {
                        boostedProb >= softProbDrive && rms >= maxOf(minRmsGate, noiseFloor * (1.02f + floorMarginAdd * 0.6f))
                    } else {
                        boostedProb >= confProbQuiet && rms >= maxOf(minRmsGate, noiseFloor * (1.02f + floorMarginAdd * 0.6f))
                    }
                    val passesEnergy = highConfSoftVoice || if (musicActive) {
                        rms >= maxOf(minRmsGate, activeMusicFloor * (1.18f + floorMarginAdd))
                    } else {
                        rms >= maxOf(minRmsGate, noiseFloor * ((if (isDriving) 1.16f else 1.10f) + floorMarginAdd))
                    }
                    val detected = boostedProb >= vadThresh && passesEnergy
                    if ((!detected || sileroProb < 0.42f || rms < noiseFloor) && !inSpeech && !musicActive) {
                        // Khi xe đang tăng tốc/chạy đường nhám -> nền ồn thích ứng tăng nhanh gấp 4 lần (<0.8s) để không bị tiếng lốp kích hoạt giả inSpeech
                        val riseAlpha = if (isDriving) 0.06f else 0.012f
                        noiseFloor = if (rms < noiseFloor) {
                            (noiseFloor * 0.82f + rms * 0.18f).coerceIn(8f, 1600f)
                        } else {
                            (noiseFloor * (1f - riseAlpha) + rms * riseAlpha).coerceIn(8f, 1600f)
                        }
                    }
                    detected
                } else {
                    val fa = SpeakerVoiceprintEngine.analyzeFrame(speechBuf, 0, read, noiseFloor, musicActive)
                    if (!fa.isHumanVoice) {
                        noiseFloor = if (fa.rms < noiseFloor) {
                            (noiseFloor * 0.88f + fa.rms * 0.12f).coerceIn(14f, 1400f)
                        } else {
                            (noiseFloor * 0.985f + fa.rms * 0.015f).coerceIn(14f, 1400f)
                        }
                    }
                    fa.isHumanVoice
                }

                if (!inSpeech) {
                    // Lưu vào bộ đệm vòng 320ms (khi xe đứng yên dùng speechBuf đã khuếch đại mềm cho giọng nhỏ; khi xe chạy dùng cleanSpeechBuf chống bơm ồn lốp)
                    val srcBuf = if (isDriving) cleanSpeechBuf else speechBuf
                    System.arraycopy(srcBuf, 0, preRing[preRingIdx], 0, chunkSamples)
                    preRingIdx = (preRingIdx + 1) % preRingCount
                    if (preRingFilled < preRingCount) preRingFilled++

                    if (isHumanVoice) {
                        speechFrames++
                        if (musicActive && speechFrames == 1) {
                            onEarlyVoiceOnset()
                        }
                        val minStartFrames = when {
                            effectiveMusicStrict -> 3
                            musicActive -> 2
                            sileroProb != null && sileroProb >= 0.34f -> 2
                            else -> 2
                        }
                        if (speechFrames >= minStartFrames) { // ~96-128ms tiếng người -> bắt nhạy từ gọi ngắn nhưng không nháy widget vì tiếng trống nhạc
                            inSpeech = true
                            silenceFrames = 0
                            maxSileroProbInUtterance = sileroProb ?: 0f
                            utterancePos = copyPreRingToUtterance(preRing, preRingIdx, preRingFilled, utteranceBuf)
                            lastVoicedUtterancePos = utterancePos
                            reportMicState(MicVisualState.LISTENING)
                        }
                    } else {
                        speechFrames = 0
                    }
                    continue
                }

                // Đang gom trọn câu nói (đứng yên: speechBuf rõ giọng nhỏ; chạy xe: cleanSpeechBuf sạch tiếng lốp)
                if (musicActive) musicSeenInUtterance = true
                val copyLen = read.coerceAtMost(utteranceBuf.size - utterancePos)
                if (copyLen > 0) {
                    val srcBuf = if (isDriving) cleanSpeechBuf else speechBuf
                    System.arraycopy(srcBuf, 0, utteranceBuf, utterancePos, copyLen)
                    utterancePos += copyLen
                }

                // Khi xe đang di chuyển và câu đã kéo dài > 1.6s (hoặc > 3.2s khi dừng), nếu Silero không còn chắc chắn -> ngắt đuôi ồn đường ngay để không kẹt 10s!
                val tailMinChunks = if (isDriving) 50 else 100
                val tailProbCutoff = if (isDriving) 0.42f else 0.36f
                val weakTailOnRoadNoise = utterancePos >= chunkSamples * tailMinChunks &&
                    sileroProb != null && sileroProb < tailProbCutoff && rms < noiseFloor * 1.45f
                if (sileroProb != null && sileroProb > maxSileroProbInUtterance) {
                    maxSileroProbInUtterance = sileroProb
                }
                // Khi đang thu ngầm trong lúc loa TTS vẫn đang phát: chỉ tính là người lái còn đang nói khi năng lượng vượt nền vang loa TTS
                val overTtsFloorWhileSpeaking = !(capturedDuringTts && pausedForTts) ||
                    rms >= maxOf(if (farField) 150f else 210f, ttsEchoRms * 1.15f)
                if (isHumanVoice && !weakTailOnRoadNoise && overTtsFloorWhileSpeaking) {
                    speechFrames++
                    silenceFrames = 0
                    lastVoicedUtterancePos = utterancePos
                } else {
                    silenceFrames++
                }

                // Nếu chưa có Zipformer offline ASR -> fallback nhanh (~224ms) sang Android SpeechRecognizer để không hụt đầu câu
                // Tuyệt đối KHÔNG tự kích hoạt SpeechRecognizer khi loa OXPRO đang phát nhạc (tránh tự nghe lời hát rồi trả lời!)
                if (!zipformerAsr.isReady && speechFrames >= 7 && utterancePos >= chunkSamples * 8) {
                    if (musicActive || musicSeenInUtterance) {
                        resetCapture()
                        continue
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastTriggerMs >= TRIGGER_COOLDOWN_MS) {
                        val sample = SpeakerVoiceprintEngine.extractVoiceprintSmart(utteranceBuf, utterancePos, camPlus)
                        resetCapture()
                        val match = if (sample != null) {
                            voiceprintStore.matchOrAutoEnroll(
                                embedding = sample.embedding,
                                pitchHz = sample.pitchHz,
                                autoLearnNewVoices = prefs.autoLearnNewVoices,
                                dspEmbedding = sample.dspEmbedding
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

                // Cửa sổ kết thúc câu thích ứng: câu ngắn/lệnh nhanh ~0.96s (phản hồi nhạy tức thì), câu dài ~1.22s để không cắt ngang lúc lấy hơi
                val effectiveEndSilenceFrames = when {
                    capturedDuringTts && pausedForTts -> 20 // ~0.64s để tách nhanh lệnh dừng/đổi ý hoặc câu hỏi nối tiếp trong lúc TTS đang nói
                    musicActive -> if (utterancePos >= chunkSamples * 100) 16 else 22
                    utterancePos >= chunkSamples * 90 -> END_OF_SPEECH_SILENCE_LONG_FRAMES
                    else -> END_OF_SPEECH_SILENCE_FRAMES
                }
                val drivingLongCut = isDriving && !musicActive &&
                    utterancePos >= chunkSamples * 170 &&
                    (silenceFrames >= 10 || (sileroProb != null && sileroProb < 0.38f))
                val utteranceComplete = silenceFrames >= effectiveEndSilenceFrames ||
                    drivingLongCut ||
                    utterancePos >= maxUtteranceSamples - chunkSamples
                if (utteranceComplete) {
                    val rawCapturedLen = utterancePos
                    val voicedEndPos = lastVoicedUtterancePos
                    val voicedTotal = speechFrames
                    val peakSileroProb = maxSileroProbInUtterance
                    val wasMusicPlaying = musicActive || musicSeenInUtterance
                    val wasCapturedDuringTts = capturedDuringTts
                    resetCapture()
                    sileroVad.resetState()

                    if (voicedTotal < MIN_VOICED_FRAMES || rawCapturedLen < chunkSamples * 12) {
                        continue
                    }
                    // Chỉ chặn xung tiếng ồn cực ngắn & xác suất Silero rất thấp (ổ gà, xi-nhan); giữ trọn câu hỏi ngắn/giọng nhỏ
                    if (sileroVad.isReady && peakSileroProb < 0.34f && voicedTotal < 7) {
                        continue
                    }
                    // Cắt bớt đuôi im lặng/ồn mặt đường (giữ lại ~192ms đệm tự nhiên sau tiếng nói cuối) -> ASR nhanh hơn 30-50% & CAM++ chính xác hơn!
                    val capturedLen = if (voicedEndPos > 0) {
                        (voicedEndPos + chunkSamples * 6).coerceIn(chunkSamples * 12, rawCapturedLen)
                    } else {
                        rawCapturedLen
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastTriggerMs < UNIFIED_COOLDOWN_MS) {
                        continue
                    }

                    // Đẩy giải mã Zipformer + CAM++ sang luồng nền không chặn AudioRecord (khi xe chạy không bị đơ mic 1-2 giây)
                    if (!asrDecodeBusy.compareAndSet(false, true)) {
                        continue
                    }
                    val pcmSnapshot = utteranceBuf.copyOf(capturedLen)
                    val rmsAtComplete = rms
                    val drivingSnapshot = isDriving
                    if (!wasCapturedDuringTts) {
                        reportMicState(MicVisualState.ACTIVE_MIC)
                    }
                    emitMicLevel(0f, force = true)
                    scope.launch(Dispatchers.Default) {
                        try {
                            // Khử tạp âm khoang lái bằng AI GTCRN 16kHz ONNX trước khi đưa vào Zipformer ASR
                            // (giữ nguyên pcmSnapshot cho CAM++ để không làm lệch vân giọng chủ xe đã lưu)
                            val needHeavyDenoise = drivingSnapshot || wasMusicPlaying || rmsAtComplete >= 240f
                            val useDpdf = prefs.dpdfNetHeavyEnhancerEnabled && dpdfNetEnhancer.isReady && needHeavyDenoise
                            val asrPcm = when {
                                useDpdf -> dpdfNetEnhancer.enhanceUtterance(pcmSnapshot, capturedLen).also {
                                    normalizeUtteranceInPlace(it, it.size)
                                }
                                gtcrnEnhancer.isReady && needHeavyDenoise -> gtcrnEnhancer.enhanceUtterance(pcmSnapshot, capturedLen).also {
                                    normalizeUtteranceInPlace(it, it.size)
                                }
                                else -> {
                                    normalizeUtteranceInPlace(pcmSnapshot, capturedLen)
                                    pcmSnapshot
                                }
                            }
                            if (asrPcm !== pcmSnapshot) {
                                normalizeUtteranceInPlace(pcmSnapshot, capturedLen)
                            }
                            // Đa tầng thử lại (Multi-Pass ASR Retry):
                            // Tầng 1: Zipformer 68M trên luồng lọc ồn sâu (DPDFNet8/4 hoặc GTCRN)
                            var asrSourceTag = if (useDpdf) "${dpdfNetEnhancer.activeModelLabel} + 68M" else "Offline AI 68M"
                            var spokenText = zipformerAsr.transcribe(asrPcm, asrPcm.size)?.trim().orEmpty()
                            // Tầng 2: Nếu lọc ồn sâu cắt quá tay -> thử lại tức thì trên luồng AEC/gốc
                            if (spokenText.length < 2 && asrPcm !== pcmSnapshot) {
                                spokenText = zipformerAsr.transcribe(pcmSnapshot, capturedLen)?.trim().orEmpty()
                                if (spokenText.length >= 2) asrSourceTag = "Offline AI 68M (AEC)"
                            }
                            // Tầng 3: Cứu hộ siêu nhận dạng Cloud Whisper 809M (Groq) / Gemini Audio khi xe ồn hoặc mở nhạc làm offline đọc thiếu/rỗng
                            // Chỉ gọi Cloud Whisper cứu hộ khi Zipformer offline trả về RỖNG (< 2 ký tự) -> tuyệt đối không làm khựng lệnh ngắn!
                            val shouldTryCloudRescue = spokenText.length < 2 && CloudWhisperAsrRescue.isAvailable(context)
                            if (shouldTryCloudRescue) {
                                val cloudInput = if (asrPcm !== pcmSnapshot && spokenText.length < 2) asrPcm else pcmSnapshot
                                val rescued = CloudWhisperAsrRescue.transcribePcm(context, cloudInput, cloudInput.size)
                                    ?: if (cloudInput !== pcmSnapshot) CloudWhisperAsrRescue.transcribePcm(context, pcmSnapshot, capturedLen) else null
                                if (rescued != null && rescued.first.length >= spokenText.length) {
                                    spokenText = rescued.first
                                    asrSourceTag = rescued.second
                                }
                            }
                            if (isMicTestModeActive) {
                                if (spokenText.isNotBlank()) {
                                    liveTestTranscriptListener?.invoke(spokenText, asrSourceTag)
                                } else if (voicedTotal >= MIN_VOICED_FRAMES) {
                                    liveTestTranscriptListener?.invoke("(Có tiếng nhưng chưa rõ chữ — thử kéo tăng độ nhạy Mic lên)", "Chưa rõ")
                                }
                                return@launch
                            }
                            if (spokenText.length < 2) {
                                // Nếu xe đang di chuyển mà tiếng ồn đường kích hoạt giả ra chuỗi rỗng -> nâng nhanh noiseFloor chống lặp kẹt
                                if (drivingSnapshot && rmsAtComplete > 40f) {
                                    noiseFloorNudgeRms = rmsAtComplete * 0.95f
                                }
                                if (!wasCapturedDuringTts && !drivingSnapshot && voicedTotal >= MIN_VOICED_FRAMES + 8) {
                                    onUnclearUtterance(spokenText, voicedTotal)
                                }
                                return@launch
                            }
                            val extractedSample = SpeakerVoiceprintEngine.extractVoiceprintSmart(pcmSnapshot, capturedLen, camPlus)
                            val spokenWordCount = spokenText.split(REGEX_WHITESPACE).count { it.isNotBlank() }
                            val hasClearSpokenWords = spokenWordCount >= 2 || spokenText.length >= 5
                            if (extractedSample == null && !hasClearSpokenWords && peakSileroProb < 0.52f) {
                                return@launch
                            }
                            val effectiveSample = extractedSample ?: SpeakerVoiceprintEngine.VoiceprintSample(
                                embedding = FloatArray(192),
                                pitchHz = 0f,
                                voicedFrames = voicedTotal,
                                isNeural = false
                            )
                            val shouldAutoCreateUnnamed = !wasMusicPlaying &&
                                prefs.autoLearnNewVoices &&
                                !(prefs.curiousStrangerNamingEnabled && voiceprintStore.hasOwner())
                            val match = if (extractedSample != null) {
                                voiceprintStore.matchOrAutoEnroll(
                                    embedding = extractedSample.embedding,
                                    pitchHz = extractedSample.pitchHz,
                                    autoLearnNewVoices = shouldAutoCreateUnnamed,
                                    dspEmbedding = extractedSample.dspEmbedding,
                                    allowAdaptiveUpdate = !wasMusicPlaying
                                )
                            } else {
                                SpeakerVoiceprintStore.MatchResult(
                                    profile = null,
                                    score = 0f,
                                    newlyAutoEnrolled = false
                                )
                            }
                            lastTriggerMs = System.currentTimeMillis()
                            onUnifiedUtterance(spokenText, effectiveSample, match, wasMusicPlaying, wasCapturedDuringTts)
                        } finally {
                            asrDecodeBusy.set(false)
                            if (recorder != null && !pausedForActiveVoice && !pausedForEnrollment) {
                                reportMicState(MicVisualState.STANDBY)
                            }
                        }
                    }
                }
            }
        } finally {
            releaseRecorder()
            if (watchJob == null) {
                runCatching { sileroVad.close() }
                runCatching { gtcrnEnhancer.close() }
                runCatching { dpdfNetEnhancer.close() }
                runCatching { camPlus.close() }
                runCatching { zipformerAsr.close() }
            }
        }
    }

    private fun copyPreRingToUtterance(
        ring: Array<ShortArray>,
        ringIdx: Int,
        filled: Int,
        dst: ShortArray,
        maxFrames: Int = ring.size
    ): Int {
        var pos = 0
        val count = filled.coerceAtMost(maxFrames).coerceAtLeast(0)
        val oldest = if (filled < ring.size) 0 else ringIdx
        val start = (oldest + (filled - count)) % ring.size
        for (i in 0 until count) {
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
        val sensMult = (prefs.micSensitivityPercent / 100f).coerceIn(0.5f, 3.5f)
        val baseMinPeak = if (farField) 75 else 180
        val minPeak = (baseMinPeak / sensMult).toInt().coerceIn(40, 400)
        val maxGain = if (farField) 12.0f else 7.5f
        if (peak in minPeak..18000) {
            val gain = (22000f / peak).coerceIn(1.1f, maxGain)
            for (i in 0 until len) {
                val boosted = buf[i].toFloat() * gain
                val limited = if (kotlin.math.abs(boosted) > 24000f) {
                    val sign = if (boosted >= 0f) 1f else -1f
                    val over = (kotlin.math.abs(boosted) - 24000f) / 8767f
                    sign * (24000f + 8767f * kotlin.math.tanh(over.toDouble()).toFloat())
                } else boosted
                buf[i] = limited.toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
    }

    /**
     * Ước lượng nhanh mức độ mang đặc trưng giọng nói người (ổn định tần số cơ bản & tỷ lệ vượt 0 vùng 300-3400Hz)
     * chạy <0.08ms/khung để cộng hưởng cùng Silero VAD khi xe ồn gầm hoặc đang bật nhạc.
     */
    private fun computeVocalBandBoost(buf: ShortArray, len: Int): Float {
        if (len < 64) return 0f
        var zcr = 0
        var prev = buf[0].toInt()
        var energy = 0.0
        var diffEnergy = 0.0
        for (i in 1 until len) {
            val cur = buf[i].toInt()
            if ((cur >= 0 && prev < 0) || (cur < 0 && prev >= 0)) zcr++
            val d = (cur - prev).toDouble()
            energy += cur.toDouble() * cur.toDouble()
            diffEnergy += d * d
            prev = cur
        }
        if (energy < 1e4) return 0f
        val zcrRatio = zcr.toFloat() / len
        val hiRatio = (diffEnergy / (energy + 1.0)).toFloat()
        val zScore = if (zcrRatio in 0.035f..0.30f) 1.0f else 0.25f
        val hScore = if (hiRatio in 0.08f..1.45f) 1.0f else 0.30f
        return (zScore * 0.55f + hScore * 0.45f)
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
        private val REGEX_WHITESPACE = Regex("\\s+")
        private const val END_OF_SPEECH_SILENCE_FRAMES = 22 // ~0.70s im lặng cho câu ngắn/lệnh tự nhiên -> phản xạ gọn như Gemini Live
        private const val END_OF_SPEECH_SILENCE_LONG_FRAMES = 28 // ~0.90s im lặng cho câu kể/hỏi dài -> không cắt ngang khi lấy hơi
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
