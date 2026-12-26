package com.fadil.obdhud.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripStats
import kotlin.math.sqrt

/**
 * Động cơ lắng nghe không gian cabin 100% OFFLINE (Ambient Companion Engine):
 * - Lấy mẫu micro siêu nhẹ (8kHz mono PCM, ~1% CPU) để cảm nhận bầu không khí trong xe:
 *   + Đang trò chuyện / hát hò sôi nổi -> giữ yên lặng lịch sự, không chen ngang.
 *   + Có tiếng động đột ngột lớn kèm phanh gấp -> hỏi thăm quý khách ngay.
 *   + Xe chạy đều >= 12 phút, không bật nhạc và cabin yên ắng kéo dài -> tự động gợi ý thông minh
 *     (mở Zing MP3, đố vui, khen điểm lái mượt, trò chuyện) với trí nhớ chống lặp.
 * - Tự động NHƯỜNG micro ngay lập tức khi SpeechRecognizer (Co-Pilot) đang nghe hoặc TTS đang nói.
 */
class AmbientCompanionEngine(
    context: Context,
    private val prefs: PrefsManager,
    private val memoryStore: CompanionMemoryStore,
    private val onSpeakCompanionMessage: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Volatile private var running = false
    @Volatile private var pausedForVoice = false
    @Volatile private var voiceTurnActive = false
    @Volatile private var currentCabinRms = 0.0
    @Volatile private var lastLoudVoiceMs = System.currentTimeMillis()
    @Volatile private var lastSuddenSpikeMs = 0L
    @Volatile private var lastExternalRmsMs = 0L

    private var monitorThread: Thread? = null
    private var quietCruiseStartMs = 0L
    private var lastBoredomSpokenMs = 0L
    private var boredomCountThisTrip = 0
    private var lastSpikeCheckInMs = 0L

    fun start() {
        if (running) return
        if (!prefs.companionModeEnabled || !prefs.ambientMicWatchEnabled) return
        if (!hasMicPermission()) return
        running = true
        monitorThread = Thread({ runAudioLoop() }, "FadilAmbientMic").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        monitorThread?.interrupt()
        monitorThread = null
    }

    fun setPausedForVoice(paused: Boolean) {
        pausedForVoice = paused
    }

    fun setVoiceTurnActive(active: Boolean) {
        voiceTurnActive = active
        if (active) {
            lastLoudVoiceMs = System.currentTimeMillis()
            quietCruiseStartMs = 0L
        }
    }

    fun notifyConversationActivity() {
        lastLoudVoiceMs = System.currentTimeMillis()
        quietCruiseStartMs = 0L
    }

    /**
     * Nhận mức RMS trực tiếp từ AlwaysOnVoiceWatcher (16kHz) để không phải mở thêm AudioRecord thứ 2
     * gây tranh chấp phần cứng micro trên đầu Android FYT/OXPRO, đồng thời vẫn cảm nhận được bầu không khí cabin & tiếng va chạm đột ngột.
     */
    fun onExternalRmsSample(rms: Double) {
        if (!prefs.companionModeEnabled) return
        currentCabinRms = currentCabinRms * 0.75 + rms * 0.25
        val now = System.currentTimeMillis()
        lastExternalRmsMs = now
        if (rms >= 950.0) {
            lastLoudVoiceMs = now
        }
        if (rms >= 4200.0) {
            lastSuddenSpikeMs = now
        }
    }

    fun resetTrip() {
        quietCruiseStartMs = 0L
        boredomCountThisTrip = 0
    }

    fun getCabinNoiseLevelVi(): String {
        return when {
            !running && currentCabinRms <= 1.0 -> "đang tắt"
            currentCabinRms >= 1800.0 -> "rất sôi nổi"
            currentCabinRms >= 650.0 -> "có tiếng trò chuyện"
            else -> "yên tĩnh"
        }
    }

    /**
     * Đánh giá bối cảnh cabin kết hợp dữ liệu xe (tốc độ, lực G, trạng thái nhạc, âm thanh micro).
     */
    fun onTelemetryTick(data: TelemetryData, stats: TripStats) {
        if (!prefs.companionModeEnabled) return
        val now = System.currentTimeMillis()
        val audioMode = runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }.getOrDefault(AudioManager.MODE_NORMAL)
        val inPhoneCall = audioMode == AudioManager.MODE_IN_CALL ||
            audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            audioMode == AudioManager.MODE_RINGTONE
        if (inPhoneCall) {
            quietCruiseStartMs = 0L
            return
        }
        val speed = data.speedKmh ?: 0
        val musicActive = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)

        // 1. Sự kiện bất ngờ trong cabin: tiếng động lớn đột ngột + phanh gấp
        val recentSpike = lastSuddenSpikeMs > 0L && (now - lastSuddenSpikeMs) <= 4000L
        val recentHardBrake = data.hardBrakeEventMs > 0L && (now - data.hardBrakeEventMs) <= 4000L
        if (recentSpike && recentHardBrake && now - lastSpikeCheckInMs >= 300_000L) {
            lastSpikeCheckInMs = now
            val who = prefs.resolveActiveOwnerName(appContext)
            onSpeakCompanionMessage("Úi $who ơi, em vừa nghe thấy tiếng động mạnh kèm phanh gấp! $who có ổn không ạ? Cứ bình tĩnh chạy chậm lại kiểm tra một chút nhé!")
            return
        }

        // 2. Phát hiện không khí yên ắng / nhàm chán kéo dài khi đang chạy đều
        val hasLiveMicFeed = running || (lastExternalRmsMs > 0L && (now - lastExternalRmsMs) <= 10_000L)
        val cabinQuiet = !hasLiveMicFeed || (now - lastLoudVoiceMs >= 3 * 60_000L && currentCabinRms < 650.0)
        val isCruisingQuietly = speed >= 22 && !musicActive && cabinQuiet && !voiceTurnActive

        if (isCruisingQuietly) {
            if (quietCruiseStartMs == 0L) quietCruiseStartMs = now
            val quietMinutes = (now - quietCruiseStartMs) / 60_000L
            val cooldownOk = now - lastBoredomSpokenMs >= 18 * 60_000L
            if (quietMinutes >= 12L && cooldownOk && boredomCountThisTrip < 2 && data.alertLevel.name == "NORMAL") {
                lastBoredomSpokenMs = now
                quietCruiseStartMs = now
                boredomCountThisTrip++
                val msg = memoryStore.pickBoredomBreaker(stats.distanceKm, data.ecoScore, data.altitudeM, prefs.resolveActiveOwnerName(appContext))
                onSpeakCompanionMessage(msg)
            }
        } else {
            // Có nhạc hoặc có người trò chuyện -> tôn trọng không gian, reset bộ đếm nhàm chán
            quietCruiseStartMs = 0L
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    private fun runAudioLoop() {
        val sampleRate = 8000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(2048)
        val readBuf = ShortArray(1024)
        var recorder: AudioRecord? = null
        var consecutiveReadErrors = 0

        try {
        while (running) {
            if (pausedForVoice || !prefs.companionModeEnabled || !prefs.ambientMicWatchEnabled) {
                if (recorder != null) {
                    runCatching { recorder?.stop(); recorder?.release() }
                    recorder = null
                }
                try {
                    Thread.sleep(120L)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }

            if (recorder == null) {
                recorder = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf
                    ).also {
                        if (it.state == AudioRecord.STATE_INITIALIZED) it.startRecording()
                    }
                }.getOrNull()
                val initRec = recorder
                if (initRec == null || initRec.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { recorder?.release() }
                    recorder = null
                    try {
                        Thread.sleep(3000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
            }

            val activeRec = recorder ?: continue
            val count = runCatching { activeRec.read(readBuf, 0, readBuf.size) }.getOrDefault(-1)
            if (count > 0) {
                consecutiveReadErrors = 0
                var sumSq = 0.0
                for (i in 0 until count) {
                    val v = readBuf[i].toDouble()
                    sumSq += v * v
                }
                val rms = sqrt(sumSq / count)
                currentCabinRms = currentCabinRms * 0.6 + rms * 0.4
                val now = System.currentTimeMillis()
                if (rms >= 950.0) {
                    lastLoudVoiceMs = now
                }
                if (rms >= 4200.0) {
                    lastSuddenSpikeMs = now
                }
            } else {
                consecutiveReadErrors++
                if (count < 0 || consecutiveReadErrors >= 5) {
                    runCatching { recorder?.stop(); recorder?.release() }
                    recorder = null
                    consecutiveReadErrors = 0
                }
            }
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                break
            }
        }
        } finally {
            runCatching { recorder?.stop(); recorder?.release() }
        }
    }
}
