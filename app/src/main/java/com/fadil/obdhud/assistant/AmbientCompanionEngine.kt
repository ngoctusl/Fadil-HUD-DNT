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
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.AlertLevel
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripStats
import java.util.Calendar
import java.util.Locale
import kotlin.math.sqrt

/**
 * Động cơ đồng hành & chủ động trò chuyện theo bối cảnh lái xe (Proactive Ambient Companion Engine):
 * - Phân biệt rõ trạng thái xe: ĐANG DỪNG / ĐỖ NỔ MÁY / TẮC ĐƯỜNG / VỪA LĂN BÁNH / CHẠY ĐỀU / TỐC ĐỘ CAO / LEO DỐC.
 * - Kết hợp dữ liệu tốc độ, vòng tua, chân ga, điểm Eco, lực G (phanh gấp, cua gắt, đường xóc),
 *   độ cao, thời lượng lái, tình trạng đầu OXPRO, trạng thái nhạc, khung giờ và tiếng ồn cabin.
 * - Chủ động phát lời nhắc nhở, hỏi thăm, gợi ý, khen ngợi hoặc nhắc khéo hợp lý mà không cần chờ người lái hỏi.
 * - Tôn trọng tuyệt đối không gian cabin: không chen ngang khi đang gọi điện, đang nói chuyện với trợ lý,
 *   đang có cảnh báo an toàn ưu tiên, hoặc khi người trên xe đang trò chuyện sôi nổi.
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

    // Trạng thái hành trình & phân biệt đi / dừng / tốc độ
    private var quietCruiseStartMs = 0L
    private var lastBoredomSpokenMs = 0L
    private var boredomCountThisTrip = 0
    private var lastSpikeCheckInMs = 0L

    private var lastProactiveAnyMs = 0L
    private var isCurrentlyMoving = false
    private var hasMovedThisTrip = false
    private var movingSinceMs = 0L
    private var stoppedSinceMs = 0L
    private var smoothCruiseSinceMs = 0L
    private var highSpeedSinceMs = 0L
    private var rollOffGreetedThisTrip = false

    // Đếm sự kiện lái xe trong chuyến để khen / nhắc khéo chính xác
    private val stopGoTimestamps = ArrayDeque<Long>()
    private var lastHandledHardBrakeMs = 0L
    private var lastHandledSharpCornerMs = 0L
    private var lastHandledRoughRoadMs = 0L
    private var hardBrakeCountThisTrip = 0
    private var sharpCornerCountThisTrip = 0
    private var lastMilestoneKmSpoken = 0
    private var lastDriveHourSpoken = 0
    private var mealCheckInDoneKey = ""
    private var lateNightCheckInMs = 0L
    private var variantCursor = 0

    // Cooldown riêng theo từng nhóm chủ đề (chống lặp & chống nói nhiều)
    private val categoryCooldowns = HashMap<String, Long>()
    private val cabinCareDetector = CabinCareSoundDetector(sampleRate = 16000)
    @Volatile private var pendingCareEvent: CabinCareSoundDetector.DetectionEvent? = null
    @Volatile private var lastKnownMusicActive = false
    @Volatile private var lastKnownReversing = false
    @Volatile private var lastCabinMoodTag: String = ""
    @Volatile private var lastCabinMoodAtMs: Long = 0L

    fun getRecentCabinMoodTag(maxAgeMs: Long = 5 * 60_000L): String? {
        val tag = lastCabinMoodTag
        val ts = lastCabinMoodAtMs
        if (tag.isBlank() || ts <= 0L) return null
        if (System.currentTimeMillis() - ts > maxAgeMs) return null
        return tag
    }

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

    /**
     * Nhận trực tiếp khung PCM 16kHz từ AlwaysOnVoiceWatcher để phân tích tiếng ho, hắt xì, khóc, ngáp, cười
     * mà không cần mở thêm AudioRecord thứ 2.
     */
    fun onExternalPcmFrame(pcm: ShortArray, len: Int, rms: Float, noiseFloor: Float, isReversing: Boolean = false) {
        lastKnownReversing = isReversing
        if (!prefs.companionModeEnabled || !prefs.cabinCareSoundEnabled) return
        if (voiceTurnActive || lastKnownMusicActive || isReversing) return
        val now = System.currentTimeMillis()
        if (prefs.quietUntilMs > now) return
        val audioMode = runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }.getOrDefault(AudioManager.MODE_NORMAL)
        if (audioMode == AudioManager.MODE_IN_CALL ||
            audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            audioMode == AudioManager.MODE_RINGTONE
        ) return

        val evt = cabinCareDetector.processFrame(pcm, len, rms, noiseFloor, now)
        if (evt != null) {
            pendingCareEvent = evt
            val mood = when (evt.type) {
                CabinCareSoundDetector.CareSoundType.CRYING -> "BABY_CALM"
                CabinCareSoundDetector.CareSoundType.SIGH_OR_YAWN -> "WAKE_UP"
                CabinCareSoundDetector.CareSoundType.SNORE,
                CabinCareSoundDetector.CareSoundType.SHUSH -> "SLEEP_SOFT"
                CabinCareSoundDetector.CareSoundType.WHISTLING,
                CabinCareSoundDetector.CareSoundType.FLUTE,
                CabinCareSoundDetector.CareSoundType.APPLAUSE_OR_CLAP -> "HAPPY_VIBES"
                else -> ""
            }
            if (mood.isNotBlank()) {
                lastCabinMoodTag = mood
                lastCabinMoodAtMs = now
            }
        }
    }

    fun resetTrip() {
        quietCruiseStartMs = 0L
        boredomCountThisTrip = 0
        isCurrentlyMoving = false
        hasMovedThisTrip = false
        movingSinceMs = 0L
        stoppedSinceMs = 0L
        smoothCruiseSinceMs = 0L
        highSpeedSinceMs = 0L
        rollOffGreetedThisTrip = false
        stopGoTimestamps.clear()
        hardBrakeCountThisTrip = 0
        sharpCornerCountThisTrip = 0
        lastMilestoneKmSpoken = 0
        lastDriveHourSpoken = 0
        categoryCooldowns.clear()
        cabinCareDetector.reset()
        pendingCareEvent = null
    }

    fun getCabinNoiseLevelVi(): String {
        return when {
            !running && currentCabinRms <= 1.0 -> "đang tắt"
            currentCabinRms >= 1800.0 -> "rất sôi nổi"
            currentCabinRms >= 650.0 -> "có tiếng trò chuyện"
            else -> "yên tĩnh"
        }
    }

    private fun pickVariant(options: List<String>): String {
        if (options.isEmpty()) return ""
        val idx = (variantCursor++) % options.size
        return options[idx]
    }

    private fun canSpeakCategory(category: String, now: Long, categoryCooldownMs: Long, globalCooldownMs: Long): Boolean {
        if (now - lastProactiveAnyMs < globalCooldownMs) return false
        val lastCat = categoryCooldowns[category] ?: 0L
        return now - lastCat >= categoryCooldownMs
    }

    private fun emitProactive(category: String, now: Long, message: String) {
        if (message.isBlank()) return
        lastProactiveAnyMs = now
        categoryCooldowns[category] = now
        onSpeakCompanionMessage(message)
    }

    /**
     * Đánh giá bối cảnh tổng hợp (tốc độ, đi/dừng, phong cách lái, địa hình, đầu OXPRO, nhạc, giờ giấc & micro cabin)
     * để chủ động đưa ra lời nhắc nhở, hỏi thăm, gợi ý, khen ngợi hoặc nhắc khéo đúng lúc.
     */
    fun onTelemetryTick(data: TelemetryData, stats: TripStats) {
        if (!prefs.companionModeEnabled) return
        val now = System.currentTimeMillis()
        val audioMode = runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }.getOrDefault(AudioManager.MODE_NORMAL)
        val inPhoneCall = audioMode == AudioManager.MODE_IN_CALL ||
            audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            audioMode == AudioManager.MODE_RINGTONE
        if (inPhoneCall || voiceTurnActive) {
            quietCruiseStartMs = 0L
            return
        }

        val speed = data.speedKmh ?: 0
        val mcuMutedOrZero = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveMcuMuted ||
            com.fadil.obdhud.obd.FytSyuCanbusBridge.liveMcuVolume == 0
        val sessionMusic = com.fadil.obdhud.service.OxproNotificationListenerService.isAnyMediaPlayingNow(appContext)
        val directDigitalMusic = com.fadil.obdhud.overlay.EdgeLedOverlayController.isDirectDigitalAudioActive(1_200L)
        val amMusicVerified = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false) &&
            (sessionMusic || directDigitalMusic || currentCabinRms >= 175.0)
        val mcuHardwareMusic = com.fadil.obdhud.obd.FytSyuCanbusBridge.isMcuMediaSourceActive() && currentCabinRms >= 220.0
        val musicActive = (!mcuMutedOrZero && (amMusicVerified || sessionMusic || directDigitalMusic)) || mcuHardwareMusic
        lastKnownMusicActive = musicActive
        val who = prefs.resolveActiveOwnerName(appContext)

        // Ưu tiên phản hồi quan tâm khi phát hiện tiếng ho, hắt xì, tiếng khóc, ngáp/thở dài hoặc tiếng cười trong cabin
        val careEvt = pendingCareEvent
        if (careEvt != null) {
            val ageMs = now - careEvt.detectedAtMs
            if (ageMs > 12_000L || !prefs.cabinCareSoundEnabled || prefs.quietUntilMs > now || lastKnownReversing) {
                pendingCareEvent = null
            } else if (ageMs >= 1_200L && !musicActive && !voiceTurnActive) {
                pendingCareEvent = null
                handleCabinCareSound(careEvt, who, now, stats)
                return
            }
        }
        val hasLiveMicFeed = running || (lastExternalRmsMs > 0L && (now - lastExternalRmsMs) <= 10_000L)
        val cabinBusyChatting = hasLiveMicFeed && (now - lastLoudVoiceMs < 45_000L) && currentCabinRms >= 750.0
        val cabinQuiet = !hasLiveMicFeed || (now - lastLoudVoiceMs >= 3 * 60_000L && currentCabinRms < 650.0)

        // Cập nhật máy trạng thái ĐI / DỪNG / TỐC ĐỘ CAO / CHẠY MƯỢT
        if (speed >= 8) {
            if (!isCurrentlyMoving) {
                isCurrentlyMoving = true
                movingSinceMs = now
                if (hasMovedThisTrip && stoppedSinceMs > 0L && (now - stoppedSinceMs) in 4_000L..120_000L) {
                    stopGoTimestamps.addLast(now)
                    while (stopGoTimestamps.isNotEmpty() && now - stopGoTimestamps.first() > 6 * 60_000L) {
                        stopGoTimestamps.removeFirst()
                    }
                }
                stoppedSinceMs = 0L
            }
            if (speed >= 15) hasMovedThisTrip = true
        } else if (speed <= 2) {
            if (isCurrentlyMoving || stoppedSinceMs == 0L) {
                isCurrentlyMoving = false
                stoppedSinceMs = now
                movingSinceMs = 0L
                smoothCruiseSinceMs = 0L
                highSpeedSinceMs = 0L
            }
        }

        if (speed >= 85) {
            if (highSpeedSinceMs == 0L) highSpeedSinceMs = now
        } else if (speed < 78) {
            highSpeedSinceMs = 0L
        }

        val recentAnyHardEvent = (data.hardBrakeEventMs > 0L && now - data.hardBrakeEventMs <= 12_000L) ||
            (data.sharpCornerEventMs > 0L && now - data.sharpCornerEventMs <= 12_000L)
        if (speed in 35..78 && !recentAnyHardEvent && data.gForce < 0.25) {
            if (smoothCruiseSinceMs == 0L) smoothCruiseSinceMs = now
        } else if (recentAnyHardEvent || speed < 20 || speed > 88) {
            smoothCruiseSinceMs = 0L
        }

        // Nhường tuyệt đối khi hệ thống đang có cảnh báo an toàn khẩn cấp (nước nóng, ắc quy yếu, cửa mở...)
        if (data.alertLevel != AlertLevel.NORMAL) {
            quietCruiseStartMs = 0L
            return
        }

        // =========================================================================
        // NHÓM 1: PHẢN HỒI TỨC THÌ THEO TÌNH HUỐNG LÁI XE (Phanh gấp, Cua gắt, Xóc)
        // =========================================================================

        // 1A. Tiếng động lớn đột ngột + phanh gấp (chỉ kích hoạt khi xe đang chạy hoặc vừa phanh dừng trong <= 5 giây, tránh đóng cửa khi đỗ)
        val wasMovingForBrake = hasMovedThisTrip && (isCurrentlyMoving || speed >= 15 || (stoppedSinceMs > 0L && now - stoppedSinceMs <= 5_000L))
        val recentSpike = lastSuddenSpikeMs > 0L && (now - lastSuddenSpikeMs) <= 4_000L
        val recentHardBrake = data.hardBrakeEventMs > 0L && (now - data.hardBrakeEventMs) <= 4_500L
        if (wasMovingForBrake && recentSpike && recentHardBrake && now - lastSpikeCheckInMs >= 300_000L) {
            lastSpikeCheckInMs = now
            lastHandledHardBrakeMs = data.hardBrakeEventMs
            hardBrakeCountThisTrip++
            emitProactive(
                "spike_brake",
                now,
                "Úi $who ơi, em vừa nghe thấy tiếng động mạnh kèm phanh gấp! $who có ổn không ạ? Cứ bình tĩnh chạy chậm lại kiểm tra một chút nhé!"
            )
            return
        }

        // 1B. Phanh gấp đơn thuần (nhắc khéo & hỏi thăm khi xe thực sự đang di chuyển / vừa phanh dừng)
        if (wasMovingForBrake && recentHardBrake && data.hardBrakeEventMs != lastHandledHardBrakeMs) {
            lastHandledHardBrakeMs = data.hardBrakeEventMs
            hardBrakeCountThisTrip++
            if (canSpeakCategory("hard_brake", now, categoryCooldownMs = 4 * 60_000L, globalCooldownMs = 75_000L)) {
                val msg = if (hardBrakeCountThisTrip >= 2) {
                    "Chuyến này mình phanh hơi gắt $hardBrakeCountThisTrip lần rồi đó $who ơi! Nhắc khéo nhẹ một câu: ngớt ga sớm từ xa vừa đỡ giật mình vừa giữ má phanh bền hơn nhiều ạ."
                } else {
                    pickVariant(
                        listOf(
                            "Úi phanh hơi gắt một chút $who ơi! Phía trước có tình huống bất ngờ ạ? Giữ thêm chút khoảng cách cho an tâm nhé!",
                            "Vừa rồi đạp phanh hơi sâu đấy $who ạ, may mà phản xạ nhanh! Mình đi chậm lại xíu cho nhẹ nhàng nhé."
                        )
                    )
                }
                emitProactive("hard_brake", now, msg)
                return
            }
        }

        // 1C. Vào cua gắt ở tốc độ đáng kể (chê khéo / nhắc êm ái)
        val recentSharpCorner = data.sharpCornerEventMs > 0L && (now - data.sharpCornerEventMs) <= 4_500L
        if (recentSharpCorner && data.sharpCornerEventMs != lastHandledSharpCornerMs && speed >= 22) {
            lastHandledSharpCornerMs = data.sharpCornerEventMs
            sharpCornerCountThisTrip++
            if (canSpeakCategory("sharp_corner", now, categoryCooldownMs = 5 * 60_000L, globalCooldownMs = 80_000L)) {
                val msg = pickVariant(
                    listOf(
                        "Khúc cua vừa rồi hơi gắt tay một xíu đấy $who! Giảm nhẹ ga trước khi ôm cua cho người ngồi trên xe đỡ bị nghiêng nhé.",
                        "Ôm cua khá thể thao luôn $who ơi, nhưng nhớ hạ nhẹ tốc độ trước cua cho bám đường và êm ái hơn ạ!"
                    )
                )
                emitProactive("sharp_corner", now, msg)
                return
            }
        }

        // 1D. Đường xóc / ổ gà mạnh
        val recentRoughRoad = data.roughRoadEventMs > 0L && (now - data.roughRoadEventMs) <= 4_500L
        if (recentRoughRoad && data.roughRoadEventMs != lastHandledRoughRoadMs && speed >= 18) {
            lastHandledRoughRoadMs = data.roughRoadEventMs
            if (canSpeakCategory("rough_road", now, categoryCooldownMs = 7 * 60_000L, globalCooldownMs = 90_000L)) {
                val msg = pickVariant(
                    listOf(
                        "Ui đoạn đường này xóc quá $who ơi! Đi chậm lại chút cho êm gầm và giữ bộ lốp nhé.",
                        "Đường hơi nhiều ổ gà đấy $who ạ, mình rà nhẹ chân phanh qua đoạn này cho đỡ xót xe nhé!"
                    )
                )
                emitProactive("rough_road", now, msg)
                return
            }
        }

        // Nếu mọi người trên xe đang nói chuyện sôi nổi -> giữ yên lặng lịch sự cho các nhóm trò chuyện chủ động dưới đây
        if (cabinBusyChatting) {
            quietCruiseStartMs = 0L
            return
        }

        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val minute = Calendar.getInstance().get(Calendar.MINUTE)

        // =========================================================================
        // NHÓM 2: PHÂN BIỆT RÕ TRẠNG THÁI ĐANG DỪNG / ĐỖ XE / TẮC ĐƯỜNG
        // =========================================================================

        // 2.0. Nhắc trả thẳng lái khi đỗ xe (nếu Canbus báo góc vô lăng lệch >= 90 độ trên 15 giây)
        val steerDeg = data.steeringAngleDeg
        if (speed <= 2 && data.steeringSource == "Canbus" && steerDeg != null && kotlin.math.abs(steerDeg) >= 90) {
            val parkedSec = if (stoppedSinceMs > 0L) (now - stoppedSinceMs) / 1000L else 0L
            if (parkedSec >= 15L && canSpeakCategory("crooked_wheel_park", now, categoryCooldownMs = 15 * 60_000L, globalCooldownMs = 120_000L)) {
                val dir = if (steerDeg < 0) "trái" else "phải"
                emitProactive(
                    "crooked_wheel_park",
                    now,
                    "Nhắc nhỏ $who ơi, vô lăng đang đánh lệch sang $dir khoảng ${kotlin.math.abs(steerDeg)} độ đấy! Nếu đỗ xe lâu $who nhớ trả thẳng lái để giữ bền thước lái và lốp nhé."
                )
                return
            }
        }

        // 2A. Đỗ nổ máy tại chỗ lâu (>= 5 phút) -> nhắc tiết kiệm xăng & mát máy
        if (speed <= 2 && data.idlingDurationSec >= 300L) {
            if (canSpeakCategory("long_idle", now, categoryCooldownMs = 15 * 60_000L, globalCooldownMs = 180_000L)) {
                val mins = (data.idlingDurationSec / 60L).coerceAtLeast(5L)
                emitProactive(
                    "long_idle",
                    now,
                    "Xe đang nổ máy đứng yên khoảng $mins phút rồi $who ơi. Nếu còn chờ lâu thì $who cân nhắc tắt máy hoặc chỉnh điều hòa nhẹ cho đỡ tốn xăng và mát máy nhé!"
                )
                return
            }
        }

        // 2B. Vừa dừng xe tạm thời sau một chặng chạy (>= 40 giây dừng, đã đi >= 5 km) -> hỏi thăm / khen chặng vừa rồi
        val stoppedSec = if (!isCurrentlyMoving && stoppedSinceMs > 0L) (now - stoppedSinceMs) / 1000L else 0L
        if (!isCurrentlyMoving && hasMovedThisTrip && stoppedSec in 40L..120L && stats.distanceKm >= 5.0) {
            if (canSpeakCategory("stop_checkin", now, categoryCooldownMs = 18 * 60_000L, globalCooldownMs = 210_000L)) {
                val kmStr = String.format(Locale.US, "%.1f", stats.distanceKm)
                val msg = if (data.ecoScore >= 88) {
                    "Đang dừng xe rồi, $who tranh thủ thả lỏng tay uống ngụm nước nhé! Chặng vừa rồi đi được $kmStr cây mà điểm lái êm tận ${data.ecoScore} trên 100, quá đỉnh luôn ạ!"
                } else {
                    "Đang dừng xe rồi $who ơi, tranh thủ nghỉ tay một lát nhé! Nếu cần em đọc tin nhắn, kiểm tra thời tiết hay mở nhạc thì cứ gọi em ạ."
                }
                emitProactive("stop_checkin", now, msg)
                return
            }
        }

        // 2C. Phát hiện tắc đường / đi dừng liên tục (>= 4 nhịp dừng-chạy trong 6 phút, tốc độ chậm)
        if (stopGoTimestamps.size >= 4 && speed <= 25) {
            if (canSpeakCategory("traffic_jam", now, categoryCooldownMs = 20 * 60_000L, globalCooldownMs = 210_000L)) {
                val musicHint = if (!musicActive) " Để em mở chút nhạc nhẹ cho đỡ sốt ruột nhé?" else " Nghe nhạc thư giãn chờ thông đường thôi ạ!"
                emitProactive(
                    "traffic_jam",
                    now,
                    "Đoạn này có vẻ đông xe phải đi dừng liên tục nhỉ $who? Cứ bình tĩnh giữ khoảng cách an toàn nhé.$musicHint"
                )
                return
            }
        }

        // =========================================================================
        // NHÓM 3: PHÂN BIỆT THEO TỐC ĐỘ, PHONG CÁCH LÁI & THÔNG SỐ XE KHI ĐANG CHẠY
        // =========================================================================

        // 3A. Vừa bắt đầu lăn bánh chuyến mới (chạy >= 15s, tốc độ >= 15 km/h) -> lời chúc & gợi ý hợp giờ
        if (!rollOffGreetedThisTrip && isCurrentlyMoving && speed >= 15 && movingSinceMs > 0L && (now - movingSinceMs) >= 15_000L) {
            rollOffGreetedThisTrip = true
            if (canSpeakCategory("roll_off", now, categoryCooldownMs = 45 * 60_000L, globalCooldownMs = 120_000L)) {
                val msg = when {
                    hour >= 22 || hour <= 4 ->
                        "Xe lăn bánh rồi, giờ đã khuya $who nhớ kiểm tra đèn và giữ tốc độ vừa phải nhé. Cần em mở nhạc cho tỉnh táo không ạ?"
                    !musicActive ->
                        "Lên đường thôi $who ơi! Xe chạy ổn áp rồi, $who có muốn em mở chút nhạc hay dẫn đường đi đâu không ạ?"
                    else ->
                        "Xe bắt đầu lăn bánh mượt mà rồi, chúc $who một chuyến đi thật vui và thượng lộ bình an nhé!"
                }
                emitProactive("roll_off", now, msg)
                return
            }
        }

        // 3B. Chạy tốc độ cao kéo dài (>= 85 km/h liên tục >= 45 giây) -> nhắc an toàn tinh tế
        if (highSpeedSinceMs > 0L && (now - highSpeedSinceMs) >= 45_000L && speed >= 85) {
            if (canSpeakCategory("high_speed_tip", now, categoryCooldownMs = 15 * 60_000L, globalCooldownMs = 180_000L)) {
                emitProactive(
                    "high_speed_tip",
                    now,
                    "Xe đang lướt ở mức $speed cây một giờ khá nhanh rồi $who ạ. Đường thoáng nhưng nhớ cầm chắc vô lăng hai tay và chú ý biển báo tốc độ nhé!"
                )
                return
            }
        }

        // 3C. Vòng tua cao / thốc ga mạnh khi không leo dốc nặng (nhắc khéo tiết kiệm xăng & bảo vệ hộp số)
        val rpm = data.rpm ?: 0
        val throttle = data.throttlePct ?: 0.0
        if (rpm >= 3600 && throttle >= 62.0 && speed in 15..75 && !data.isHeavyClimb) {
            if (canSpeakCategory("high_rpm_tip", now, categoryCooldownMs = 10 * 60_000L, globalCooldownMs = 150_000L)) {
                emitProactive(
                    "high_rpm_tip",
                    now,
                    "Vòng tua vừa vọt lên $rpm đấy $who ơi, hơi thốc ga một chút rồi! Đạp ga từ từ mượt hơn thì hộp số êm mà lại tiết kiệm xăng lắm ạ."
                )
                return
            }
        }

        // 3D. Leo đèo / dốc cao chủ động đồng hành (CHỈ báo khi thực sự đang leo dốc >= +4.5% hoặc isHeavyClimb, KHÔNG dựa vào độ cao tuyệt đối >= 600m vì vùng núi Sơn La đường bằng cũng trên 600m!)
        val alt = data.altitudeM ?: 0
        val slopeVal = data.slopePct ?: 0.0
        val isActuallyClimbing = data.isHeavyClimb || slopeVal >= 4.5
        if (speed >= 15 && isActuallyClimbing) {
            if (canSpeakCategory("mountain_climb", now, categoryCooldownMs = 25 * 60_000L, globalCooldownMs = 210_000L)) {
                val slopeText = if (slopeVal >= 4.5) " khoảng ${slopeVal.toInt()} phần trăm" else ""
                val altText = if (alt >= 300) " ở độ cao $alt mét" else ""
                emitProactive(
                    "mountain_climb",
                    now,
                    "Mình đang leo dốc$slopeText$altText rồi $who ạ! $who cứ giữ đều chân ga nhé, em đang canh sát nhiệt độ nước làm mát và vòng tua giúp $who đây."
                )
                return
            }
        }

        // 3E. Khen ngợi lái siêu mượt & tiết kiệm xăng (chạy đều >= 6 phút, ecoScore >= 90)
        if (smoothCruiseSinceMs > 0L && (now - smoothCruiseSinceMs) >= 6 * 60_000L && stats.distanceKm >= 4.0 && data.ecoScore >= 90) {
            if (canSpeakCategory("smooth_praise", now, categoryCooldownMs = 22 * 60_000L, globalCooldownMs = 210_000L)) {
                val fuel = data.instantFuelLPer100Km
                val fuelPraise = if (fuel != null && fuel in 3.0..6.8) {
                    val fStr = String.format(Locale.US, "%.1f", fuel)
                    " mức tiêu thụ chỉ quanh $fStr lít trên trăm cây,"
                } else {
                    ""
                }
                val msg = pickVariant(
                    listOf(
                        "Phải khen thật lòng, $who giữ chân ga đều và mượt quá!$fuelPraise Điểm lái êm đang đạt ${data.ecoScore} trên 100 luôn đấy ạ!",
                        "Tay lái $who hôm nay cực kỳ điềm tĩnh luôn, chạy êm ru với điểm Eco ${data.ecoScore} trên 100. Ngồi bên cạnh thấy dễ chịu thật sự!"
                    )
                )
                emitProactive("smooth_praise", now, msg)
                smoothCruiseSinceMs = now
                return
            }
        }

        // 3F. Mốc quãng đường / thời gian lái dài -> khen + nhắc nghỉ ngơi chống buồn ngủ
        val driveHours = (stats.durationSec / 3600L).toInt()
        if (driveHours >= 1 && driveHours > lastDriveHourSpoken && isCurrentlyMoving) {
            if (canSpeakCategory("drive_hour_milestone", now, categoryCooldownMs = 50 * 60_000L, globalCooldownMs = 180_000L)) {
                lastDriveHourSpoken = driveHours
                val kmInt = stats.distanceKm.toInt()
                val kmClause = if (kmInt >= 10) " qua $kmInt cây số" else ""
                emitProactive(
                    "drive_hour_milestone",
                    now,
                    "$who đã cầm lái liên tục $driveHours tiếng$kmClause rồi đấy ạ! Tay lái rất vững, nhưng gặp điểm dừng chân thuận tiện $who nhớ ghé rửa mặt, vươn vai vài phút cho tỉnh táo nhé."
                )
                return
            }
        }
        val milestoneKm = when {
            stats.distanceKm >= 100.0 && lastMilestoneKmSpoken < 100 -> 100
            stats.distanceKm >= 50.0 && lastMilestoneKmSpoken < 50 -> 50
            stats.distanceKm >= 25.0 && lastMilestoneKmSpoken < 25 -> 25
            else -> 0
        }
        if (milestoneKm > 0 && isCurrentlyMoving) {
            if (canSpeakCategory("km_milestone", now, categoryCooldownMs = 20 * 60_000L, globalCooldownMs = 210_000L)) {
                lastMilestoneKmSpoken = milestoneKm
                emitProactive(
                    "km_milestone",
                    now,
                    "Mình vừa cán mốc $milestoneKm cây số trong chuyến này rồi $who ơi! Điểm lái êm đang là ${data.ecoScore} trên 100, tiếp tục phong độ này nhé!"
                )
                return
            }
        }

        // =========================================================================
        // NHÓM 4: THÔNG TIN KHÁC (Đầu OXPRO RAM/nhiệt, giờ ăn uống, lái đêm, cabin yên ắng)
        // =========================================================================

        // 4.0. Nhắc chủ động theo THỜI TIẾT thực tế (mưa đường trơn, sương mù, nắng gắt) khi đang chạy
        val weather = OnlineQuickLookupEngine.getCachedWeatherContext()
        if (weather != null && isCurrentlyMoving && speed >= 15) {
            val isRain = weather.weatherCode in 51..67 || weather.weatherCode in 80..99
            val isFog = weather.weatherCode in 45..48
            val isHot = weather.tempC >= 36
            if (isRain || isFog || isHot) {
                if (canSpeakCategory("weather_tip", now, categoryCooldownMs = 45 * 60_000L, globalCooldownMs = 210_000L)) {
                    val msg = when {
                        isRain -> "Ngoài trời đang có mưa $who ơi, đường dễ trơn trượt nên nhớ giữ khoảng cách xa hơn và kiểm tra cần gạt mưa nhé!"
                        isFog -> "Khu vực này đang có sương mù đấy $who ạ, nhớ bật đèn gầm sương mù và chạy chậm quan sát kỹ nhé!"
                        else -> "Ngoài trời đang nắng gắt khoảng ${weather.tempC} độ C $who ạ, nhớ chỉnh điều hòa dễ chịu và uống đủ nước nhé!"
                    }
                    emitProactive("weather_tip", now, msg)
                    return
                }
            }
        }

        // 4.0B. Nhắc đổ xăng chủ động kèm gợi ý tìm cây xăng khi mức nhiên liệu thấp (<= 15%)
        val fuelPct = data.fuelLevelPct
        if (fuelPct != null && fuelPct in 1..15) {
            if (canSpeakCategory("low_fuel_suggest", now, categoryCooldownMs = 25 * 60_000L, globalCooldownMs = 180_000L)) {
                emitProactive(
                    "low_fuel_suggest",
                    now,
                    "Xăng trong bình chỉ còn khoảng $fuelPct phần trăm thôi $who ơi! Cần em chỉ đường tới cây xăng gần nhất không ạ?"
                )
                return
            }
        }

        // 4A. Đầu OXPRO RAM thấp hoặc hơi nóng -> gợi ý dọn bộ nhớ chủ động
        val freeRam = data.freeRamPct
        val huTemp = data.headUnitTempC
        if ((freeRam != null && freeRam in 1..15) || (huTemp != null && huTemp >= 72)) {
            if (canSpeakCategory("oxpro_health_tip", now, categoryCooldownMs = 25 * 60_000L, globalCooldownMs = 210_000L)) {
                val msg = if (freeRam != null && freeRam in 1..15) {
                    "Đầu màn hình OXPRO đang còn hơi ít RAM, chỉ khoảng $freeRam phần trăm thôi $who ạ. Nếu thấy hơi chậm $who cứ nói 'dọn bộ nhớ' để em dọn sạch ngay cho mượt nhé!"
                } else {
                    "Chip đầu màn hình OXPRO đang hơi ấm ở mức $huTemp độ C $who ạ. $who có thể giảm nhẹ độ sáng hoặc đóng bớt ứng dụng chạy nền cho mát máy nhé!"
                }
                emitProactive("oxpro_health_tip", now, msg)
                return
            }
        }

        // 4B. Hỏi thăm theo khung giờ ăn uống / lái đêm khuya (khi đã chạy >= 12 phút)
        if (stats.durationSec >= 12 * 60L && isCurrentlyMoving) {
            val todayKey = "${Calendar.getInstance().get(Calendar.DAY_OF_YEAR)}"
            val isLunchWindow = (hour == 11 && minute >= 30) || hour == 12
            val isDinnerWindow = (hour == 18 && minute >= 30) || hour == 19
            val mealKey = when {
                isLunchWindow -> "${todayKey}_lunch"
                isDinnerWindow -> "${todayKey}_dinner"
                else -> ""
            }
            if (mealKey.isNotBlank() && mealKey != mealCheckInDoneKey) {
                if (canSpeakCategory("meal_checkin", now, categoryCooldownMs = 120 * 60_000L, globalCooldownMs = 240_000L)) {
                    mealCheckInDoneKey = mealKey
                    val mealWord = if (isLunchWindow) "ăn trưa" else "ăn tối"
                    emitProactive(
                        "meal_checkin",
                        now,
                        "Cũng đến giờ $mealWord rồi đấy $who ơi! Lái thêm đoạn nữa nhớ tìm quán nghỉ ngơi nạp năng lượng, đừng để đói bụng nhé!"
                    )
                    return
                }
            }

            // Lái đêm khuya (22h30 - 4h30) -> hỏi thăm tỉnh táo & gợi ý mở nhạc
            val isLateNight = (hour == 22 && minute >= 30) || hour >= 23 || hour <= 4
            if (isLateNight && now - lateNightCheckInMs >= 30 * 60_000L) {
                if (canSpeakCategory("late_night_checkin", now, categoryCooldownMs = 30 * 60_000L, globalCooldownMs = 240_000L)) {
                    lateNightCheckInMs = now
                    val hint = if (!musicActive) " Nếu hơi buồn ngủ cứ bảo em mở nhạc sôi động hoặc trò chuyện cùng nhé!" else " Cố gắng giữ tỉnh táo và chú ý quan sát $who nhé!"
                    emitProactive(
                        "late_night_checkin",
                        now,
                        "Trời khuya rồi mà $who vẫn đang cầm lái, $who có thấy mỏi mắt không ạ?$hint"
                    )
                    return
                }
            }
        }

        // 4C. Không khí yên ắng kéo dài khi đang chạy đều không mở nhạc -> gợi ý giải trí thông minh
        val isCruisingQuietly = speed >= 22 && !musicActive && cabinQuiet
        if (isCruisingQuietly) {
            if (quietCruiseStartMs == 0L) quietCruiseStartMs = now
            val quietMinutes = (now - quietCruiseStartMs) / 60_000L
            val cooldownOk = now - lastBoredomSpokenMs >= 16 * 60_000L
            if (quietMinutes >= 10L && cooldownOk && boredomCountThisTrip < 3 && canSpeakCategory("boredom_breaker", now, 16 * 60_000L, 210_000L)) {
                lastBoredomSpokenMs = now
                quietCruiseStartMs = now
                boredomCountThisTrip++
                val msg = memoryStore.pickBoredomBreaker(stats.distanceKm, data.ecoScore, data.altitudeM, who)
                emitProactive("boredom_breaker", now, msg)
            }
        } else {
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
    private fun handleCabinCareSound(
        event: CabinCareSoundDetector.DetectionEvent,
        who: String,
        now: Long,
        stats: TripStats
    ) {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val isNight = hour >= 20 || hour < 6
        val isPoorWeather = OnlineQuickLookupEngine.getPoorVisibilityWeatherLabel() != null
        val (cat, catCooldownMs, variants) = when (event.type) {
            CabinCareSoundDetector.CareSoundType.COUGH -> Triple(
                "care_cough",
                4 * 60_000L,
                if (isPoorWeather || isNight) {
                    listOf(
                        "Ơ $who vừa ho đấy à? Ngoài trời đang lạnh ẩm dễ rát cổ lắm, $who tăng nhẹ điều hòa cho ấm và nhấp ngụm nước ấm nhé!",
                        "Nghe tiếng $who ho hơi khan rồi đấy. $who nhớ giữ ấm cổ, cần em tìm hiệu thuốc gần đây cứ bảo em ngay nhé!"
                    )
                } else {
                    listOf(
                        "Ơ $who vừa ho đấy à? Ngồi điều hòa lâu dễ khô cổ lắm, $who nhấp ngụm nước ấm hoặc giảm gió điều hòa một chút cho đỡ rát họng nhé!",
                        "Nghe tiếng $who ho hơi rát cổ rồi đấy. Nếu cần em tìm hiệu thuốc gần đây hoặc tăng nhẹ nhiệt độ cho ấm xe thì cứ bảo em nhé!",
                        "$who có bị lạnh hay khát nước không mà ho thế? Đợi chỗ tiện dừng mình uống chút nước ấm cho êm họng nhé!"
                    )
                }
            )
            CabinCareSoundDetector.CareSoundType.COUGH_BOUT -> Triple(
                "care_cough_bout",
                5 * 60_000L,
                listOf(
                    "$who ho mấy tiếng liền nghe xót quá! $who có bị lạnh cổ hay viêm họng không? Nếu cần tìm hiệu thuốc gần nhất dẫn đường tới ngay thì bảo em nhé!",
                    "Nghe $who ho cả cơn rồi đấy, đừng cố quá nhé! $who chỉnh điều hòa ấm hơn một chút, lấy gió trong tránh bụi và dừng nghỉ uống nước ấm nếu thấy khó chịu nhé!"
                )
            )
            CabinCareSoundDetector.CareSoundType.SNEEZE -> Triple(
                "care_sneeze",
                3 * 60_000L,
                listOf(
                    "Ái chà, hắt xì to thế! $who có bị lạnh điều hòa hay dị ứng bụi không? Em chúc $who sức khỏe nhé, nhớ giữ ấm đấy!",
                    "Trộm vía, $who vừa hắt xì xong à? Chắc gió điều hòa thổi thẳng mặt hoặc trời đổi gió rồi, $who chỉnh hướng gió lên kính một chút cho đỡ lạnh mũi nhé!",
                    "Hắt xì một cái tỉnh cả người luôn $who nhỉ! Nhưng cẩn thận kẻo cảm lạnh đấy, nếu thấy hơi se lạnh thì tăng nhiệt độ điều hòa lên một hai độ nhé!"
                )
            )
            CabinCareSoundDetector.CareSoundType.CRYING -> Triple(
                "care_crying",
                4 * 60_000L,
                listOf(
                    "Em nghe như trên xe có tiếng em bé khóc hay ai đang buồn thế $who? $who cứ bình tĩnh giữ vững tay lái nhé, cần em mở nhạc thiếu nhi vui nhộn hoặc giảm nhỏ âm lượng cho dễ dỗ cứ bảo em!",
                    "Hình như có tiếng khóc trên xe phải không $who? Nếu bé khó chịu thì mình tìm chỗ an toàn tấp vào nghỉ một chút, hoặc bảo em bật bài ru nhẹ nhàng cho bé nhé!",
                    "Có chuyện gì làm mọi người trên xe buồn hay bé đang quấy thế $who? Em luôn ở đây, cần em mở nhạc dịu nhẹ hay tìm chỗ dừng nghỉ cứ nói em nhé!"
                )
            )
            CabinCareSoundDetector.CareSoundType.SIGH_OR_YAWN -> {
                val tiredContext = isNight || stats.durationSec >= 20 * 60L
                if (!tiredContext) return
                Triple(
                    "care_sigh_yawn",
                    10 * 60_000L,
                    listOf(
                        "$who vừa ngáp hay thở dài đấy à? Chạy xe lâu dễ mỏi mắt buồn ngủ lắm, cần em mở chút nhạc sôi động cho tỉnh táo hay tìm quán cà phê gần đây nghỉ 5 phút không?",
                        "Nghe tiếng thở dài hơi mệt rồi đấy $who ơi. Nếu thấy buồn ngủ hay căng thẳng thì cứ bảo em kể chuyện vui hoặc mở nhạc chill thư giãn nhé!"
                    )
                )
            }
            CabinCareSoundDetector.CareSoundType.SNORE -> Triple(
                "care_snore",
                20 * 60_000L,
                listOf(
                    "Hình như có người trên xe ngủ say rồi thì phải $who ơi! Nếu muốn giữ yên tĩnh cho mọi người ngủ ngon, $who bảo em bật chế độ Yên tĩnh hoặc giảm nhỏ nhạc nhé!",
                    "Nghe êm ái quá, chắc hành khách trên xe đang chợp mắt rồi $who nhỉ! $who chạy êm đều ga thôi nhé, cần em tắt bớt lời nhắc thì cứ nói chế độ yên tĩnh!"
                )
            )
            CabinCareSoundDetector.CareSoundType.HICCUP -> Triple(
                "care_hiccup",
                8 * 60_000L,
                listOf(
                    "Hình như trên xe có ai đang bị nấc cụt đúng không $who? Uống từng ngụm nước nhỏ hoặc nín thở nhẹ vài giây là hết ngay đấy nhé!",
                    "Ơ nghe như có tiếng nấc cụt đều đều thì phải $who nhỉ! Đợi lúc dừng đèn đỏ nhấp một ngụm nước chậm là dịu ngay nhé!"
                )
            )
            CabinCareSoundDetector.CareSoundType.SNIFFLE_OR_NOSE_BLOW -> Triple(
                "care_sniffle",
                4 * 60_000L,
                listOf(
                    "Ơ $who đang bị sổ mũi hay ngạt mũi phải không? Nghe tiếng xịt mũi thương quá, $who tăng nhẹ điều hòa cho ấm và lấy gió trong tránh bụi nhé!",
                    "Hình như $who vừa hỉ mũi hay khụt khịt rồi đấy! Trời Sơn La hay đổi gió dễ cảm lắm, cần em tìm hiệu thuốc gần nhất cứ bảo em ngay nhé!",
                    "Mũi hơi khó chịu rồi $who nhỉ? $who chỉnh hướng gió điều hòa lên kính cho đỡ lạnh mặt và giữ ấm nhé!"
                )
            )
            CabinCareSoundDetector.CareSoundType.THROAT_CLEAR -> Triple(
                "care_throat_clear",
                8 * 60_000L,
                listOf(
                    "$who vừa hắng giọng đấy à? Ngồi máy lạnh lâu dễ khô cổ lắm, tranh thủ nhấp ngụm nước ấm cho thông họng nhé!",
                    "Nghe $who đằng hắng hơi khàn cổ rồi đấy! $who muốn nói gì với em hay cần giảm gió điều hòa nhẹ xuống không ạ?"
                )
            )
            CabinCareSoundDetector.CareSoundType.WHISTLING -> Triple(
                "care_whistle",
                5 * 60_000L,
                listOf(
                    "Ôi $who huýt sáo nghe yêu đời thế! Tâm trạng hôm nay phấn khởi quá nhỉ, cần em bật thêm chút nhạc chill phụ họa không ạ?",
                    "Tiếng huýt sáo ngân vang luôn $who ơi! Đúng kiểu lái xe thư thái rồi, chúc $who cả ngày vui vẻ nhé!",
                    "Huýt sáo hay quá $who ơi! Nghe mà em cũng muốn nhún nhảy theo luôn ấy, có muốn mở bài tủ nào nghe cùng không ạ?"
                )
            )
            CabinCareSoundDetector.CareSoundType.FLUTE -> Triple(
                "care_flute",
                6 * 60_000L,
                listOf(
                    "Ơ tiếng thổi sáo nghe du dương thế $who ơi! Trên xe mình có nghệ sĩ hay đang nghe điệu sáo trúc Tây Bắc đấy ạ?",
                    "Tiếng sáo nghe êm tai và có hồn quá $who nhỉ! Lái xe giữa núi rừng mà nghe tiếng sáo thế này thì hết nước chấm luôn!"
                )
            )
            CabinCareSoundDetector.CareSoundType.HORN_OR_TRUMPET -> Triple(
                "care_horn",
                4 * 60_000L,
                listOf(
                    "Úi nghe tiếng còi kèn vang khá to đấy $who ơi! Đường phía trước hay hai bên có xe xin vượt thì $who cứ bình tĩnh quan sát gương nhé!",
                    "Nghe tiếng kèn kêu rõ mồn một luôn $who ạ! Nếu là còi xe ngoài đường thì $who giữ chắc tay lái và giữ khoảng cách an toàn nhé!"
                )
            )
            CabinCareSoundDetector.CareSoundType.APPLAUSE_OR_CLAP -> Triple(
                "care_clap",
                6 * 60_000L,
                listOf(
                    "Vỗ tay rào rào luôn! Trên xe mình vừa có tin gì vui hay vừa vượt qua pha nào xuất sắc thế $who ơi?",
                    "Nghe tiếng vỗ tay phấn khởi quá! Cho em góp một tràng pháo tay cổ vũ tinh thần cả xe mình luôn nhé!"
                )
            )
            CabinCareSoundDetector.CareSoundType.FINGER_SNAP -> Triple(
                "care_snap",
                4 * 60_000L,
                listOf(
                    "Tách tách! Nghe tiếng búng tay cực nghệ luôn $who ơi, đang có ý tưởng gì hay hay cần em giúp gì cứ gọi em nhé!",
                    "Ui tiếng búng tay giòn thế $who! Đang bắt nhịp theo điệu nhạc hay định ra lệnh cho em đấy ạ?"
                )
            )
            CabinCareSoundDetector.CareSoundType.SHUSH -> Triple(
                "care_shush",
                6 * 60_000L,
                listOf(
                    "Suỵt, em hiểu rồi ạ! Em giữ im lặng ngay đây, nếu muốn tắt hẳn lời nhắc cho yên tĩnh thì $who bảo em bật chế độ yên tĩnh nhé.",
                    "Dạ em nghe tiếng suỵt rồi, em hạ tông yên lặng liền để mọi người trên xe nghỉ ngơi ạ!"
                )
            )
            CabinCareSoundDetector.CareSoundType.SIREN_EMERGENCY -> Triple(
                "care_siren",
                90_000L,
                listOf(
                    "Chú ý $who ơi! Em nghe có tiếng còi hú xe ưu tiên ở gần đây, $who quan sát gương chiếu hậu và chủ động giảm tốc nhường đường an toàn nhé!",
                    "Có tiếng còi xe cấp cứu hoặc xe ưu tiên đang hú gần mình đấy $who ơi! $who để ý gương và nép phải nhường đường nếu cần nhé!"
                )
            )
            CabinCareSoundDetector.CareSoundType.LAUGHTER -> Triple(
                "care_laughter",
                20 * 60_000L,
                listOf(
                    "Nghe mọi người trên xe cười vui quá, em cũng thấy vui lây luôn! Chúc cả xe mình có một chuyến đi thật nhiều tiếng cười nhé!",
                    "Trên xe có chuyện gì vui mà cười giòn tan thế $who? Không khí thế này đi đường xa mấy cũng thấy nhanh tới nơi nhỉ!"
                )
            )
        }
        if (canSpeakCategory(cat, now, categoryCooldownMs = catCooldownMs, globalCooldownMs = 45_000L)) {
            emitProactive(cat, now, pickVariant(variants))
        }
    }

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
                    if (prefs.cabinCareSoundEnabled && !voiceTurnActive && !lastKnownMusicActive && !lastKnownReversing && prefs.quietUntilMs <= now) {
                        val evt = cabinCareDetector.processFrame(readBuf, count, rms.toFloat(), 0f, now)
                        if (evt != null) pendingCareEvent = evt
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
