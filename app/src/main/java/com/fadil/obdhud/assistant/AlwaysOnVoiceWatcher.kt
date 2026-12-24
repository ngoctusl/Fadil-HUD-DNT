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
 *    - AI Zipformer Vi 30M INT8: chuyển trọn câu thành chữ Tiếng Việt 100% offline.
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
    private val onVoicePcmFrame: (pcm: ShortArray, len: Int, rms: Float, noiseFloor: Float) -> Unit = { _, _, _, _ -> }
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
    @Volatile private var pausedForActiveVoice = false
    @Volatile private var pausedForEnrollment = false
    private var watchJob: Job? = null
    private var lastTriggerMs = 0L

    private val sileroVad = SileroVadOnnx(VoiceModelDownloader.sileroFile(context))
    private val camPlus = CamPlusSpeakerOnnx(VoiceModelDownloader.camPlusFile(context))
    private val zipformerAsr = ZipformerViAsrOnnx(VoiceModelDownloader.viAsrDir(context))

    fun setPausedForTts(paused: Boolean) {
        pausedForTts = paused
    }

    fun setPausedForActiveVoice(paused: Boolean) {
        pausedForActiveVoice = paused
    }

    fun setPausedForEnrollment(paused: Boolean) {
        pausedForEnrollment = paused
    }

    /**
     * Nạp lại bộ 3 mô hình AI ONNX (Silero VAD + CAM++ 192D + Zipformer Vi 30M).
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
        watchJob?.cancel()
        watchJob = null
        sileroVad.close()
        camPlus.close()
        zipformerAsr.close()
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
        var ns: NoiseSuppressor? = null
        var agc: AutomaticGainControl? = null
        var hpPrevIn = 0f
        var hpPrevOut = 0f
        var noiseFloor = 260f

        var inSpeech = false
        var speechFrames = 0
        var silenceFrames = 0
        var bargeInStreak = 0
        var utterancePos = 0
        var zeroFramesStreak = 0
        var lastZeroRecoveryMs = 0L

        fun releaseRecorder() {
            runCatching { aec?.release() }
            aec = null
            runCatching { ns?.release() }
            ns = null
            runCatching { agc?.release() }
            agc = null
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
                    inPhoneOrVoipCall ||
                    (pausedForTts && !prefs.bargeInPriorityListenEnabled)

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
                    // Ưu tiên VOICE_RECOGNITION trước để đầu Android ô tô FYT/OXPRO không bị giảm chất lượng nhạc
                    val rec = runCatching {
                        AudioRecord(
                            MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            SpeakerVoiceprintEngine.SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            minBuf * 2
                        )
                    }.getOrNull() ?: runCatching {
                        AudioRecord(
                            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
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
                    if (NoiseSuppressor.isAvailable()) {
                        ns = runCatching {
                            NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                        }.getOrNull()
                    }
                    if (AutomaticGainControl.isAvailable()) {
                        agc = runCatching {
                            AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = true }
                        }.getOrNull()
                    }
                    val started = runCatching { rec.startRecording() }.isSuccess
                    if (!started || rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        runCatching { aec?.release() }; aec = null
                        runCatching { ns?.release() }; ns = null
                        runCatching { agc?.release() }; agc = null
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

                // Nếu chip đầu Android không có NoiseSuppressor phần cứng -> lọc thông cao ~85Hz cắt tiếng ù máy/lốp xe siêu nhẹ
                if (ns == null || ns?.enabled != true) {
                    val alpha = 0.967f // fc ~ 85Hz tại 16kHz
                    for (i in 0 until read) {
                        val x = frameBuf[i].toFloat()
                        val y = alpha * (hpPrevOut + x - hpPrevIn)
                        hpPrevIn = x
                        hpPrevOut = y
                        frameBuf[i] = y.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    }
                }

                val rms = computeRms(frameBuf, read)
                // Phát hiện Android/FYT tự tắt tiếng mic về 0 tuyệt đối khi chạy nền (~3.5s liên tục) -> tự khôi phục
                if (rms < 0.5f) {
                    zeroFramesStreak++
                    if (zeroFramesStreak >= 110) {
                        zeroFramesStreak = 0
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastZeroRecoveryMs >= 6_000L) {
                            lastZeroRecoveryMs = nowMs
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

                // Phát mức âm thanh giọng nói trực tiếp (0..1) ra HUD để nhận biết ngay khi mic đang bắt tiếng
                val levelRef = (noiseFloor * 1.45f).coerceAtLeast(240f)
                val visualVoiceLvl = if (pausedForTts) {
                    0f
                } else if (rms > levelRef) {
                    ((rms - levelRef) / 1850f).coerceIn(0.08f, 1f)
                } else {
                    0f
                }
                emitMicLevel(visualVoiceLvl)
                val musicActive = audioManager?.isMusicActive == true
                if (!pausedForTts && !musicActive && visualVoiceLvl > 0f) {
                    onVoicePcmFrame(frameBuf, read, rms, noiseFloor)
                }
                val sileroProb = if (sileroVad.isReady) sileroVad.speechProbability(frameBuf) else null

                // Chế độ Gemini Live Barge-In: khi Fadil đang nói TTS, nếu có người thật nói chen rõ ràng -> ngắt TTS nghe ngay!
                if (pausedForTts) {
                    val strongVoice = if (sileroProb != null) {
                        sileroProb >= 0.80f && rms >= 1250f
                    } else {
                        val fa = SpeakerVoiceprintEngine.analyzeFrame(frameBuf, 0, read, noiseFloor, true)
                        fa.isHumanVoice && rms >= 1500f
                    }
                    if (strongVoice) {
                        bargeInStreak++
                        System.arraycopy(frameBuf, 0, preRing[preRingIdx], 0, chunkSamples)
                        preRingIdx = (preRingIdx + 1) % preRingCount
                        if (preRingFilled < preRingCount) preRingFilled++
                        if (bargeInStreak >= 10) { // ~320ms tiếng người nói thật -> ngắt TTS ưu tiên nghe người
                            bargeInStreak = 0
                            pausedForTts = false
                            onBargeInInterrupt()
                            inSpeech = true
                            speechFrames = preRingFilled
                            silenceFrames = 0
                            utterancePos = copyPreRingToUtterance(preRing, preRingIdx, preRingFilled, utteranceBuf)
                        }
                    } else {
                        bargeInStreak = (bargeInStreak - 1).coerceAtLeast(0)
                    }
                    continue
                }

                val isHumanVoice = if (sileroProb != null) {
                    val vadThresh = if (musicActive) 0.62f else 0.50f
                    sileroProb >= vadThresh && rms >= (if (musicActive) 550f else 280f)
                } else {
                    val fa = SpeakerVoiceprintEngine.analyzeFrame(frameBuf, 0, read, noiseFloor, musicActive)
                    if (!fa.isHumanVoice) {
                        noiseFloor = (noiseFloor * 0.96f + fa.rms * 0.04f).coerceIn(120f, 1800f)
                    }
                    fa.isHumanVoice
                }

                if (!inSpeech) {
                    // Lưu liên tục vào bộ đệm vòng 320ms
                    System.arraycopy(frameBuf, 0, preRing[preRingIdx], 0, chunkSamples)
                    preRingIdx = (preRingIdx + 1) % preRingCount
                    if (preRingFilled < preRingCount) preRingFilled++

                    if (isHumanVoice) {
                        speechFrames++
                        if (speechFrames >= 4) { // ~128ms tiếng người -> bắt đầu gom trọn câu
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
                    System.arraycopy(frameBuf, 0, utteranceBuf, utterancePos, copyLen)
                    utterancePos += copyLen
                }

                if (isHumanVoice) {
                    speechFrames++
                    silenceFrames = 0
                } else {
                    silenceFrames++
                }

                // Nếu chưa có Zipformer offline ASR -> fallback sang Android SpeechRecognizer khi đủ ~450ms giọng nói
                if (!zipformerAsr.isReady && speechFrames >= 14 && utterancePos >= chunkSamples * 12) {
                    val now = System.currentTimeMillis()
                    if (now - lastTriggerMs >= TRIGGER_COOLDOWN_MS) {
                        val sample = SpeakerVoiceprintEngine.extractVoiceprintSmart(utteranceBuf, utterancePos, camPlus)
                        resetCapture()
                        if (sample != null) {
                            val match = voiceprintStore.matchOrAutoEnroll(
                                embedding = sample.embedding,
                                pitchHz = sample.pitchHz,
                                autoLearnNewVoices = prefs.autoLearnNewVoices
                            )
                            val profile = match.profile
                            val hasNamed = voiceprintStore.hasAnyNamedProfile()
                            val allowed = when {
                                profile != null && !profile.allowReply -> false
                                prefs.onlyReplyNamedVoices && hasNamed -> profile != null && profile.isNamed && profile.allowReply
                                else -> profile == null || profile.allowReply
                            }
                            if (allowed) {
                                releaseRecorder()
                                sileroVad.resetState()
                                lastTriggerMs = now
                                pausedForActiveVoice = true
                                val speakerName = profile?.takeIf { it.isNamed }?.name
                                val newlyEnrolled = if (match.newlyAutoEnrolled && profile != null) profile.name else null
                                onLegacySpeakerDetected(speakerName, newlyEnrolled)
                            } else {
                                lastTriggerMs = now
                            }
                        }
                    } else {
                        resetCapture()
                    }
                    continue
                }

                // Chờ người nói dứt câu hoàn toàn (~770ms im lặng = 24 khung) hoặc đạt giới hạn 10 giây
                val utteranceComplete = silenceFrames >= END_OF_SPEECH_SILENCE_FRAMES || utterancePos >= maxUtteranceSamples - chunkSamples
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

                    // Trích vân giọng CAM++ 192D & nhận dạng câu thoại Tiếng Việt trên CÙNG 1 đoạn âm thanh trọn câu
                    reportMicState(MicVisualState.ACTIVE_MIC)
                    emitMicLevel(0f, force = true)
                    val sample = SpeakerVoiceprintEngine.extractVoiceprintSmart(utteranceBuf, capturedLen, camPlus)
                    if (sample == null) {
                        reportMicState(MicVisualState.STANDBY)
                        continue
                    }
                    val spokenText = zipformerAsr.transcribe(utteranceBuf, capturedLen)?.trim().orEmpty()
                    if (spokenText.length < 2) {
                        reportMicState(MicVisualState.STANDBY)
                        continue
                    }

                    // Khớp giọng nói (nếu đang bật chế độ tò mò hỏi Chủ xe đặt tên thì KHÔNG tự tạo "Giọng nói #N" trước)
                    val shouldAutoCreateUnnamed = prefs.autoLearnNewVoices &&
                        !(prefs.curiousStrangerNamingEnabled && voiceprintStore.hasOwner())
                    val match = voiceprintStore.matchOrAutoEnroll(
                        embedding = sample.embedding,
                        pitchHz = sample.pitchHz,
                        autoLearnNewVoices = shouldAutoCreateUnnamed
                    )

                    lastTriggerMs = now
                    onUnifiedUtterance(spokenText, sample, match)
                    if (recorder != null && !pausedForActiveVoice && !pausedForEnrollment) {
                        reportMicState(MicVisualState.STANDBY)
                    }
                }
            }
        } finally {
            releaseRecorder()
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

    private fun computeRms(buf: ShortArray, len: Int): Float {
        var sumSq = 0.0
        for (i in 0 until len) {
            val s = buf[i].toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / len.coerceAtLeast(1)).toFloat()
    }

    companion object {
        private const val END_OF_SPEECH_SILENCE_FRAMES = 24 // ~770ms im lặng -> chắc chắn người đã nói hết câu
        private const val MIN_VOICED_FRAMES = 10            // ~320ms giọng nói thật tối thiểu
        private const val TRIGGER_COOLDOWN_MS = 2_800L
        private const val UNIFIED_COOLDOWN_MS = 900L
    }
}
