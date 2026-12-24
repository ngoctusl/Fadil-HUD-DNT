package com.fadil.obdhud.alert

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.fadil.obdhud.data.AlertLevel
import com.fadil.obdhud.data.DateReminderHelper
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import java.util.Calendar
import java.util.Locale
import java.util.UUID

/**
 * Động cơ giọng nói tiếng Việt v2.0.1:
 * - Chào theo buổi (Sáng/Trưa/Chiều/Tối) + lời chúc bình an + nhắc thắt dây an toàn & kiểm tra cửa khi khởi động xe.
 * - Cảnh báo ngay nếu cảm biến BCM báo dây an toàn chưa thắt hoặc cửa đóng chưa chặt khi xe di chuyển.
 * - Cảnh báo nhiệt độ nước (Vàng/Đỏ + tăng nhiệt nhanh dT/dt), điện áp (yếu/quá áp), vòng tua cao & báo máy đủ ấm.
 * - AudioFocus AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK + Hysteresis + Cooldown chống đọc lặp.
 */
class TtsAlertEngine(
    context: Context,
    private val prefs: PrefsManager
) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = TextToSpeech(appContext, this)
    private var isTtsReady = false

    private val audioAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(audioAttrs)
        .setAcceptsDelayedFocusGain(false)
        .setOnAudioFocusChangeListener { }
        .build()

    private var ectAlertState: AlertLevel = AlertLevel.NORMAL
    private var lastEctSpokenMs: Long = 0L
    private var lastRapidHeatSpokenMs: Long = 0L

    private var voltRunningLowActive = false
    private var voltOverActive = false
    private var voltAccLowActive = false
    private var lastVoltSpokenMs: Long = 0L
    private var lowVoltConsecutiveHits = 0

    private var highRpmHits = 0
    private var lastHighRpmSpokenMs = 0L

    private var startedCold = false
    private var warmupAnnounced = false

    // Trạng thái chào khởi động & nhắc an toàn đầu chuyến
    private var greetingSpokenThisTrip = false
    private var rolloffReminderSpokenThisTrip = false
    private var lastSeatbeltSpokenMs = 0L
    private var lastDoorSpokenMs = 0L
    private var engineStoppedSinceMs = 0L
    private var lastDownhillSpokenMs = 0L
    private var crankingWarnedThisTrip = false
    private var maintenanceWarnedThisTrip = false
    private var fanFailStartMs = 0L
    private var lastFanTempC = 0
    private var lastFanWarnMs = 0L
    private var thermostatWarnedThisTrip = false
    private var lastAcWarnMs = 0L
    private var fuelTrimAbnormalHits = 0
    private var lastFuelTrimWarnMs = 0L
    private var lastFatigueWarnMs = 0L
    private var lastOverheatGuideMs = 0L
    private var lastCooldownAssistMs = 0L
    private var lastIdlingAlertMs = 0L

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val engine = tts ?: return
        val langResult = engine.setLanguage(Locale("vi", "VN"))
        isTtsReady = langResult != TextToSpeech.LANG_MISSING_DATA &&
            langResult != TextToSpeech.LANG_NOT_SUPPORTED
        engine.setAudioAttributes(audioAttrs)
        engine.setSpeechRate(1.02f)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = abandonFocus()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = abandonFocus()
            override fun onError(utteranceId: String?, errorCode: Int) = abandonFocus()
        })
    }

    fun buildGreetingMessage(data: TelemetryData? = null): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val period = when (hour) {
            in 5..10 -> "buổi sáng"
            in 11..13 -> "buổi trưa"
            in 14..17 -> "buổi chiều"
            else -> "buổi tối"
        }
        val name = prefs.driverName
        val healthPart = buildString {
            val v = data?.voltageV
            val ect = data?.coolantTempC
            if (v != null && v > 5.0) {
                val vStr = String.format(Locale.US, "%.1f", v).replace(".", " phẩy ")
                append(" Điện áp $vStr vôn.")
            }
            if (ect != null) {
                append(" Nước làm mát $ect độ C.")
            }
        }
        return "Chào $period $name!$healthPart Nhớ kiểm tra thắt dây an toàn, đóng chặt cửa xe và hạ phanh tay trước khi di chuyển. Chúc $name thượng lộ bình an!"
    }

    fun evaluateAndAlert(data: TelemetryData): Pair<AlertLevel, String> {
        val now = System.currentTimeMillis()
        val cooldownMs = prefs.alertCooldownSec * 1000L

        var overallLevel = AlertLevel.NORMAL
        val activeMessages = mutableListOf<String>()

        val rpm = data.rpm
        val speed = data.speedKmh ?: 0
        val isEngineRunning = (rpm ?: 0) > 450

        // Reset trạng thái chuyến mới nếu tắt máy > 2 phút
        if (!isEngineRunning) {
            if (engineStoppedSinceMs == 0L) engineStoppedSinceMs = now
            if (now - engineStoppedSinceMs > 120_000L) {
                greetingSpokenThisTrip = false
                rolloffReminderSpokenThisTrip = false
                crankingWarnedThisTrip = false
        thermostatWarnedThisTrip = false
        fanFailStartMs = 0L
        fuelTrimAbnormalHits = 0
                maintenanceWarnedThisTrip = false
            }
        } else {
            engineStoppedSinceMs = 0L
        }

        // 0A. Lời chào + Lời chúc + Nhắc an toàn ngay khi đề nổ máy
        if (prefs.startupGreetingEnabled && isEngineRunning && !greetingSpokenThisTrip) {
            greetingSpokenThisTrip = true
            speak(buildGreetingMessage(data))
        }

        // 0B. Cảnh báo Cửa đóng chưa chặt (nếu đọc được từ cảm biến BCM/IPC khi xe đang chạy)
        if (data.doorAjar == true && (speed >= 5 || isEngineRunning)) {
            overallLevel = AlertLevel.DANGER
            activeMessages.add("Cửa đóng chưa chặt!")
            if (now - lastDoorSpokenMs >= 15_000L) {
                speak("Nguy hiểm! Có cửa xe đóng chưa chặt, vui lòng dừng xe kiểm tra ngay.")
                lastDoorSpokenMs = now
            }
        }

        // 0C. Cảnh báo Dây an toàn chưa thắt (nếu đọc được từ cảm biến BCM/IPC khi xe chạy >= 8 km/h)
        if (data.seatbeltUnbuckled == true && speed >= 8) {
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Chưa thắt dây an toàn")
            if (now - lastSeatbeltSpokenMs >= 25_000L) {
                speak("Cảnh báo, dây an toàn chưa được thắt. Vui lòng cài dây an toàn để đảm bảo an toàn.")
                lastSeatbeltSpokenMs = now
            }
        } else if (prefs.rolloffReminderEnabled && !rolloffReminderSpokenThisTrip && speed >= 5 && data.seatbeltUnbuckled == null) {
            // Dự phòng thông minh khi adapter không có SW-CAN: nhắc nhẹ 1 lần duy nhất lúc xe vừa lăn bánh
            rolloffReminderSpokenThisTrip = true
            if (!prefs.startupGreetingEnabled) {
                speak("Xe bắt đầu di chuyển. Nhớ thắt dây an toàn và kiểm tra cửa xe đã đóng chặt nhé!")
            }
        }


        // 0D. Cảnh báo sức khỏe ắc quy khi đề nổ (Cranking Voltage < 9.8V)
        val crankV = data.crankingMinVoltV
        if (prefs.crankingMonitorEnabled && crankV != null && !crankingWarnedThisTrip && isEngineRunning) {
            crankingWarnedThisTrip = true
            prefs.lastCrankingVoltV = crankV.toFloat()
            if (crankV < 9.8) {
                val cStr = String.format(Locale.US, "%.1f", crankV).replace(".", " phẩy ")
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Ắc quy đề yếu ${String.format(Locale.US, "%.1f", crankV)}V")
                speak("Lưu ý, điện áp ắc quy lúc đề nổ tụt xuống $cStr vôn. Nên kiểm tra bình sớm để tránh khó đề giữa đường.")
            }
        }

        // 0E. Nhắc lịch bảo dưỡng offline theo km OBD2 (dầu máy / dầu CVT) + Đếm ngược Đăng kiểm / Bảo hiểm TNDS
        if ((prefs.maintenanceReminderEnabled || prefs.dateCountdownEnabled) && isEngineRunning && !maintenanceWarnedThisTrip) {
            maintenanceWarnedThisTrip = true
            val reminders = mutableListOf<String>()
            if (prefs.dateCountdownEnabled) {
                DateReminderHelper.buildDueVoiceReminder("đăng kiểm", prefs.inspectionDueDate)?.let { reminders.add(it) }
                DateReminderHelper.buildDueVoiceReminder("bảo hiểm trách nhiệm dân sự", prefs.insuranceDueDate)?.let { reminders.add(it) }
            }
            if (prefs.maintenanceReminderEnabled) {
                val oilDue = prefs.totalOdoKm - prefs.lastOilChangeKm
                val cvtDue = prefs.totalOdoKm - prefs.lastCvtChangeKm
                when {
                    oilDue >= prefs.oilIntervalKm -> {
                        reminders.add("Xe đã chạy quá ${prefs.oilIntervalKm} ki-lô-mét từ lần thay dầu máy gần nhất.")
                    }
                    cvtDue >= prefs.cvtIntervalKm -> {
                        reminders.add("Đã đến hạn kiểm tra và thay dầu hộp số CVT.")
                    }
                }
            }
            if (reminders.isNotEmpty()) {
                speak(reminders.joinToString(" "))
            }
        }

        // 0F. Cảnh báo đổ đèo dài ở số D -> nhắc chuyển số L tránh cháy phanh
        if (prefs.downhillAlertEnabled && data.isLongDownhillD) {
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Đổ đèo dài - cân nhắc số L")
            if (now - lastDownhillSpokenMs >= cooldownMs * 2) {
                speak("Đang đổ dốc dài, bạn nên cân nhắc chuyển sang số L để phanh bằng động cơ, tránh quá nhiệt phanh.")
                lastDownhillSpokenMs = now
            }
        }

        // 1. Nhiệt độ nước làm mát (ECT) + Báo đủ ấm + Tăng nhiệt nhanh dT/dt
        val ect = data.coolantTempC
        if (ect != null) {
            if (ect < 50) startedCold = true
            if (prefs.warmupAlertEnabled && startedCold && !warmupAnnounced && ect >= 65 && isEngineRunning) {
                warmupAnnounced = true
                speak("Động cơ đã đủ ấm, có thể vận hành bình thường.")
            }

            val warnC = prefs.ectWarnTempC
            val dangerC = prefs.ectDangerTempC
            val hyst = prefs.ectHysteresisC
            val prevState = ectAlertState

            ectAlertState = when {
                ect >= dangerC -> AlertLevel.DANGER
                ect >= warnC -> {
                    if (prevState == AlertLevel.DANGER && ect > dangerC - hyst) AlertLevel.DANGER
                    else AlertLevel.WARNING
                }
                else -> {
                    if (prevState != AlertLevel.NORMAL && ect > warnC - hyst) prevState
                    else AlertLevel.NORMAL
                }
            }

            if (ectAlertState == AlertLevel.DANGER) {
                overallLevel = AlertLevel.DANGER
                activeMessages.add("Nước quá nóng ${ect}°C!")
                if (prevState != AlertLevel.DANGER || now - lastEctSpokenMs >= cooldownMs) {
                    if (prefs.overheatGuideEnabled && now - lastOverheatGuideMs >= cooldownMs * 2) {
                        speak("Nguy hiểm! Nước làm mát đạt $ect độ C. Hãy tắt điều hòa, bật sưởi cabin mức cao để tản nhiệt tạm, dừng xe an toàn và tuyệt đối không mở nắp két nước khi máy còn nóng.")
                        lastOverheatGuideMs = now
                    } else {
                        speak("Nguy hiểm! Nhiệt độ nước làm mát đang là $ect độ C. Hãy giảm tải và dừng xe an toàn ngay.")
                    }
                    lastEctSpokenMs = now
                }
            } else if (ectAlertState == AlertLevel.WARNING) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Nước cao ${ect}°C")
                if (prevState == AlertLevel.NORMAL || now - lastEctSpokenMs >= cooldownMs) {
                    speak("Cảnh báo, nhiệt độ nước làm mát đạt $ect độ C. Chú ý theo dõi khi leo dốc.")
                    lastEctSpokenMs = now
                }
            } else if (prefs.rapidHeatAlertEnabled && ect >= 93 && data.ectRiseRatePerMin >= 6.0) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Nhiệt tăng nhanh (${ect}°C)")
                if (now - lastRapidHeatSpokenMs >= cooldownMs * 2) {
                    speak("Chú ý, nhiệt độ nước làm mát đang tăng nhanh, hiện là $ect độ C.")
                    lastRapidHeatSpokenMs = now
                }
            }
        }

        // 2. Điện áp hệ thống (sạc yếu, quá áp sạc, ắc quy yếu)
        val volt = data.voltageV
        if (volt != null && volt > 5.0) {
            val hystV = prefs.voltHysteresisV.toDouble()
            val voltStr = String.format(Locale.US, "%.1f", volt).replace(".", " phẩy ")

            if (isEngineRunning) {
                voltAccLowActive = false
                val minRun = prefs.voltRunningMin.toDouble()
                val maxRun = prefs.voltRunningMax.toDouble()

                if (volt > maxRun) {
                    val newlyOver = !voltOverActive
                    voltOverActive = true
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("Quá áp ${String.format(Locale.US, "%.1f", volt)}V")
                    if (newlyOver || now - lastVoltSpokenMs >= cooldownMs) {
                        speak("Cảnh báo điện áp sạc quá cao $voltStr vôn, nghi ngờ lỗi tiết chế máy phát.")
                        lastVoltSpokenMs = now
                    }
                } else if (voltOverActive && volt <= maxRun - hystV) {
                    voltOverActive = false
                }

                if (volt < minRun) {
                    lowVoltConsecutiveHits++
                    if (lowVoltConsecutiveHits >= 3) {
                        val newlyLow = !voltRunningLowActive
                        voltRunningLowActive = true
                        if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                        activeMessages.add("Sạc yếu ${String.format(Locale.US, "%.1f", volt)}V")
                        if (newlyLow || now - lastVoltSpokenMs >= cooldownMs) {
                            speak("Cảnh báo điện áp khi đang nổ máy chỉ còn $voltStr vôn. Nghi ngờ máy phát sạc yếu.")
                            lastVoltSpokenMs = now
                        }
                    }
                } else {
                    lowVoltConsecutiveHits = 0
                    if (voltRunningLowActive && volt >= minRun + hystV) {
                        voltRunningLowActive = false
                    } else if (voltRunningLowActive) {
                        if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                        activeMessages.add("Sạc yếu ${String.format(Locale.US, "%.1f", volt)}V")
                    }
                }
            } else if (rpm != null && rpm == 0) {
                voltRunningLowActive = false
                voltOverActive = false
                val minAcc = prefs.voltAccMin.toDouble()
                if (volt < minAcc) {
                    lowVoltConsecutiveHits++
                    if (lowVoltConsecutiveHits >= 2) {
                        val newlyLow = !voltAccLowActive
                        voltAccLowActive = true
                        if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                        activeMessages.add("Bình yếu ${String.format(Locale.US, "%.1f", volt)}V")
                        if (newlyLow || now - lastVoltSpokenMs >= cooldownMs) {
                            speak("Cảnh báo ắc quy yếu, điện áp hiện tại là $voltStr vôn.")
                            lastVoltSpokenMs = now
                        }
                    }
                } else {
                    lowVoltConsecutiveHits = 0
                    if (voltAccLowActive && volt >= minAcc + hystV) {
                        voltAccLowActive = false
                    } else if (voltAccLowActive) {
                        if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                        activeMessages.add("Bình yếu ${String.format(Locale.US, "%.1f", volt)}V")
                    }
                }
            }
        }

        // 3. Cảnh báo vòng tua cao kéo dài
        val highRpmLimit = prefs.highRpmAlertThreshold
        if (prefs.highRpmAlertEnabled && rpm != null && highRpmLimit >= 3500 && rpm >= highRpmLimit) {
            highRpmHits++
            if (highRpmHits >= 5) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Vòng tua cao $rpm")
                if (now - lastHighRpmSpokenMs >= cooldownMs) {
                    speak("Chú ý vòng tua máy đang cao ở mức $rpm vòng trên phút.")
                    lastHighRpmSpokenMs = now
                }
            }
        } else {
            highRpmHits = 0
        }


        // 4. Chẩn đoán sớm quạt két nước / giắc quạt lỏng (đặc thù Fadil) & van hằng nhiệt
        if (prefs.fanThermostatWatchEnabled && ect != null && isEngineRunning) {
            if (speed < 15 && ect >= 102) {
                if (fanFailStartMs == 0L || ect < lastFanTempC) {
                    fanFailStartMs = now
                    lastFanTempC = ect
                } else if (now - fanFailStartMs >= 25_000L && now - lastFanWarnMs >= cooldownMs * 2) {
                    overallLevel = AlertLevel.DANGER
                    activeMessages.add("Nghi lỗi quạt két nước!")
                    speak("Chú ý! Xe chạy chậm nhưng nhiệt độ nước cứ tăng qua 102 độ mà không giảm. Nghi ngờ quạt két nước không chạy hoặc lỏng giắc quạt.")
                    lastFanWarnMs = now
                }
            } else {
                fanFailStartMs = 0L
            }

            if (!thermostatWarnedThisTrip && data.tripDurationSec >= 720L && ect in 20..74) {
                thermostatWarnedThisTrip = true
                activeMessages.add("Nghi kẹt mở van hằng nhiệt")
                speak("Lưu ý, xe đã chạy hơn 12 phút nhưng nhiệt độ nước vẫn thấp dưới 75 độ C. Nghi ngờ van hằng nhiệt bị kẹt mở.")
            }
        }

        // 5. Cảnh báo sớm nguy cơ tải nhiệt cao / ECU sắp cắt điều hòa khi leo đèo
        if (prefs.acCutoffEarlyWarnEnabled && ect != null && (data.engineLoadPct ?: 0.0) >= 80.0 && ect >= 97 && data.ectRiseRatePerMin >= 3.5) {
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Tải nhiệt đèo cao (${ect}°C)")
            if (now - lastAcWarnMs >= cooldownMs * 2) {
                speak("Cảnh báo tải nhiệt cao khi leo dốc, nên giảm bớt điều hòa để hỗ trợ làm mát động cơ.")
                lastAcWarnMs = now
            }
        }

        // 6. Phân tích Fuel Trim (STFT + LTFT) phát hiện sớm rò khí nạp / cảm biến MAF-MAP / nhiên liệu kém
        val stft = data.stftPct
        val ltft = data.ltftPct
        if (prefs.fuelTrimWatchEnabled && stft != null && ltft != null && rpm in 1200..3500 && (data.engineLoadPct ?: 0.0) in 20.0..70.0) {
            val totalTrim = stft + ltft
            if (kotlin.math.abs(totalTrim) >= 15.0) {
                fuelTrimAbnormalHits++
                if (fuelTrimAbnormalHits >= 12) {
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("Lệch Fuel Trim ${String.format(Locale.US, "%+.0f%%", totalTrim)}")
                    if (now - lastFuelTrimWarnMs >= cooldownMs * 4) {
                        val stateVi = if (totalTrim > 0) "nghèo xăng hoặc hở gió" else "giàu xăng"
                        speak("Lưu ý, chỉ số hòa khí lệch cao, nghi ngờ $stateVi. Nên kiểm tra lọc gió, cảm biến hoặc kim phun khi về gara.")
                        lastFuelTrimWarnMs = now
                    }
                }
            } else {
                fuelTrimAbnormalHits = 0
            }
        }

        // 7. Nhắc nghỉ ngơi lái đường dài (mỗi 2 giờ liên tục để cả tài xế & hộp số CVT hạ nhiệt)
        if (prefs.fatigueReminderEnabled && data.tripDurationSec >= 7200L && now - lastFatigueWarnMs >= 30 * 60_000L) {
            lastFatigueWarnMs = now
            speak("Bạn đã lái xe liên tục hơn 2 giờ. Hãy dừng nghỉ ít phút để lấy lại tỉnh táo và giúp động cơ, hộp số hạ nhiệt nhé.")
        }

        // 8. Nhắc giải nhiệt trước khi tắt máy sau khi vừa leo dốc nóng (Cooldown Assist)
        if (prefs.cooldownAssistEnabled && data.needsCooldownAssist) {
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            val ectNow = data.coolantTempC ?: 96
            activeMessages.add("Chờ hạ nhiệt 30-60s (${ectNow}°C)")
            if (now - lastCooldownAssistMs >= 180_000L) {
                speak("Động cơ vừa chạy nóng $ectNow độ C. Anh nên để máy nổ cầm chừng khoảng 30 đến 60 giây cho quạt hạ nhiệt trước khi tắt khóa.")
                lastCooldownAssistMs = now
            }
        }

        // 9. Cảnh báo nổ máy đứng yên quá lâu (Idling Alert)
        val idleLimitSec = prefs.idlingAlertMinutes * 60L
        if (prefs.idlingAlertEnabled && data.idlingDurationSec >= idleLimitSec) {
            val idleMins = data.idlingDurationSec / 60L
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Nổ máy chờ ${idleMins} phút")
            if (now - lastIdlingAlertMs >= 300_000L) {
                speak("Xe đã nổ máy đứng yên hơn $idleMins phút. Nên tắt máy nếu còn chờ lâu để tiết kiệm xăng và tránh nóng máy.")
                lastIdlingAlertMs = now
            }
        }

        // 10. Chú thích độ cao vùng núi khi nước nóng
        if (prefs.altitudeSlopeEnabled && (data.altitudeM ?: 0) >= 800 && (ect ?: 0) >= prefs.ectWarnTempC) {
            activeMessages.add("Độ cao ${data.altitudeM}m")
        }

        if (data.isHeavyClimb && overallLevel == AlertLevel.NORMAL) {
            activeMessages.add("Đang leo dốc tải nặng")
        }

        return overallLevel to activeMessages.joinToString(" • ")
    }

    fun speak(message: String, force: Boolean = false) {
        if (!force && !prefs.ttsEnabled) return
        if (!isTtsReady) return
        runCatching { audioManager.requestAudioFocus(focusRequest) }
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        tts?.speak(message, TextToSpeech.QUEUE_FLUSH, params, UUID.randomUUID().toString())
    }

    fun resetStates() {
        ectAlertState = AlertLevel.NORMAL
        voltRunningLowActive = false
        voltOverActive = false
        voltAccLowActive = false
        lowVoltConsecutiveHits = 0
        highRpmHits = 0
        greetingSpokenThisTrip = false
        rolloffReminderSpokenThisTrip = false
        crankingWarnedThisTrip = false
        thermostatWarnedThisTrip = false
        fanFailStartMs = 0L
        fuelTrimAbnormalHits = 0
    }

    private fun abandonFocus() {
        runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
    }

    fun shutdown() {
        abandonFocus()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
    }
}
