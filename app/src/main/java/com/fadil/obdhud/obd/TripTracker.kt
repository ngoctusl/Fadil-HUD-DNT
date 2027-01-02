package com.fadil.obdhud.obd

import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripStats
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Bộ theo dõi hành trình, đỉnh thông số, tốc độ tăng nhiệt dT/dt, ước tính xăng Speed-Density (Fadil 1.4L),
 * điểm lái mượt Eco Score, theo dõi nổ máy đứng yên (Idling), nhắc giải nhiệt (Cooldown Assist)
 * và chấm điểm sức khỏe xe nhanh (Vehicle Health Score) - 100% offline.
 */
class TripTracker {

    private var tripStartMs: Long = System.currentTimeMillis()
    private var tripActiveStarted: Boolean = false
    private var lastSampleMs: Long = 0L
    private var distanceKm: Double = 0.0
    private var peakEct: Int? = null
    private var minVolt: Double? = null
    private var maxVolt: Double? = null
    private var peakRpm: Int? = null
    private var peakLoad: Double? = null

    private var tripFuelLiters: Double = 0.0
    private var ecoScoreFloat: Double = 100.0
    private var prevSpeedKmh: Int? = null

    private var idlingStartMs: Long = 0L
    private var lastHotEngineMs: Long = 0L

    private val ectWindow = ArrayDeque<Pair<Long, Int>>()
    private val ectSparkline = ArrayDeque<Int>()
    private val alertLogs = ArrayDeque<String>()
    private var heavyClimbStartMs: Long = 0L
    private var downhillStartMs: Long = 0L
    private var wasEngineOff = true
    private var crankingActive = false
    private var crankingMinVolt: Double? = null
    private var lastCapturedCrankingVolt: Double? = null
    private var lastSparklineMs: Long = 0L
    private var sprintArmed: Boolean = false
    private var sprintStartMs: Long = 0L
    private var sprintHit60: Boolean = false
    private var best0To60Sec: Double? = null
    private var best0To100Sec: Double? = null

    private val timeFmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
    private var alertPrefs: android.content.SharedPreferences? = null
    private val lastAlertTimeByMsg = LinkedHashMap<String, Long>()

    @Synchronized
    fun attachPersistence(context: android.content.Context) {
        if (alertPrefs != null) return
        val sp = context.applicationContext.getSharedPreferences("fadil_alert_history_store", android.content.Context.MODE_PRIVATE)
        alertPrefs = sp
        val raw = sp.getString("entries_v1", null).orEmpty()
        if (raw.isNotBlank() && alertLogs.isEmpty()) {
            raw.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(150)
                .forEach { alertLogs.addLast(it) }
        }
    }

    private fun saveAlertLogsLocked() {
        val sp = alertPrefs ?: return
        val serialized = alertLogs.joinToString("\n")
        sp.edit().putString("entries_v1", serialized).apply()
    }

    @Synchronized
    fun getAlertHistory(): List<String> = alertLogs.toList()

    @Synchronized
    fun clearAlertHistory() {
        alertLogs.clear()
        lastAlertTimeByMsg.clear()
        alertPrefs?.edit()?.remove("entries_v1")?.apply()
    }

    @Synchronized
    fun reset() {
        tripStartMs = System.currentTimeMillis()
        tripActiveStarted = false
        lastSampleMs = 0L
        distanceKm = 0.0
        peakEct = null
        minVolt = null
        maxVolt = null
        peakRpm = null
        peakLoad = null
        tripFuelLiters = 0.0
        ecoScoreFloat = 100.0
        prevSpeedKmh = null
        idlingStartMs = 0L
        lastHotEngineMs = 0L
        ectWindow.clear()
        ectSparkline.clear()
        // Giữ nguyên alertLogs lâu dài qua các chuyến đi / nghỉ 30 phút (chỉ xóa khi người dùng bấm Xóa nhật ký)
        heavyClimbStartMs = 0L
        downhillStartMs = 0L
        lastSparklineMs = 0L
        sprintArmed = false
        sprintStartMs = 0L
        sprintHit60 = false
        best0To60Sec = null
        best0To100Sec = null
    }

    @Synchronized
    fun recordAlertEvent(message: String) {
        val clean = message.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        if (clean.isBlank()) return
        val now = System.currentTimeMillis()
        val prevMs = lastAlertTimeByMsg[clean]
        if (prevMs != null && now - prevMs < 90_000L) return
        lastAlertTimeByMsg[clean] = now
        if (lastAlertTimeByMsg.size > 80) {
            val firstKey = lastAlertTimeByMsg.keys.firstOrNull()
            if (firstKey != null) lastAlertTimeByMsg.remove(firstKey)
        }
        val entry = "[${timeFmt.format(Date(now))}] $clean"
        alertLogs.addFirst(entry)
        while (alertLogs.size > 150) alertLogs.removeLast()
        saveAlertLogsLocked()
    }

    /**
     * Cập nhật mẫu telemetry mới, trả về cặp (TelemetryData đã làm giàu, TripStats).
     */
    @Synchronized
    fun onSample(
        raw: TelemetryData,
        fuelPriceVndPerLiter: Int = 21500,
        gpsAltitudeM: Int? = null,
        gpsSlopePct: Double? = null,
        activeDtcCount: Int = 0,
        fuelVeMultiplier: Float = 1.0f
    ): Pair<TelemetryData, TripStats> {
        val now = if (raw.lastUpdatedMs > 0L) raw.lastUpdatedMs else System.currentTimeMillis()
        if (lastSampleMs > 0L && now - lastSampleMs > 30 * 60 * 1000L) {
            reset()
        }

        val dtSec = if (lastSampleMs > 0L) {
            ((now - lastSampleMs) / 1000.0).coerceIn(0.0, 10.0)
        } else {
            0.0
        }
        if (dtSec > 0.0) {
            val spd = raw.speedKmh ?: 0
            if (spd > 0) {
                distanceKm += spd * (dtSec / 3600.0)
            }
        }
        lastSampleMs = now

        val ect = raw.coolantTempC
        var riseRatePerMin = 0.0
        if (ect != null) {
            val curPeakEct = peakEct
            if (curPeakEct == null || ect > curPeakEct) peakEct = ect
            ectWindow.addLast(now to ect)
            while (ectWindow.isNotEmpty() && now - ectWindow.first().first > 65_000L) {
                ectWindow.removeFirst()
            }
            if (ectWindow.size >= 2) {
                val oldest = ectWindow.first()
                val elapsedMin = (now - oldest.first) / 60_000.0
                if (elapsedMin >= 0.35) {
                    riseRatePerMin = (ect - oldest.second) / elapsedMin
                }
            }
            if (now - lastSparklineMs >= 2500L) {
                lastSparklineMs = now
                ectSparkline.addLast(ect)
                while (ectSparkline.size > 60) ectSparkline.removeFirst()
            }
        }

        val volt = raw.voltageV
        if (volt != null && volt > 5.0) {
            val curMinVolt = minVolt
            if (curMinVolt == null || volt < curMinVolt) minVolt = volt
            val curMaxVolt = maxVolt
            if (curMaxVolt == null || volt > curMaxVolt) maxVolt = volt
        }
        val rpm = raw.rpm
        val curPeakRpm = peakRpm
        if (rpm != null && (curPeakRpm == null || rpm > curPeakRpm)) peakRpm = rpm

        val load = raw.engineLoadPct
        val curPeakLoad = peakLoad
        if (load != null && (curPeakLoad == null || load > curPeakLoad)) peakLoad = load

        // Phát hiện leo đèo tải nặng (Load >= 75% & RPM >= 2800 liên tục > 12 giây)
        val climbingNow = (load ?: 0.0) >= 75.0 && (rpm ?: 0) >= 2800
        if (climbingNow) {
            if (heavyClimbStartMs == 0L) heavyClimbStartMs = now
        } else {
            heavyClimbStartMs = 0L
        }
        val isHeavyClimb = heavyClimbStartMs > 0L && (now - heavyClimbStartMs) >= 12_000L

        val isActivelyDriving = (raw.rpm ?: 0) >= 450 || (raw.speedKmh ?: 0) >= 3 || distanceKm >= 0.05
        if (!tripActiveStarted) {
            if (isActivelyDriving) {
                tripActiveStarted = true
                tripStartMs = now
            } else {
                tripStartMs = now
            }
        }
        val durationSec = if (tripActiveStarted) ((now - tripStartMs) / 1000L).coerceAtLeast(1L) else 0L
        val avgSpd = if (durationSec > 5L) distanceKm / (durationSec / 3600.0) else 0.0

        // Phát hiện sụt áp khi đề nổ (Cranking Voltage)
        val curRpm = raw.rpm ?: 0
        val curVolt = raw.voltageV
        if (curRpm == 0) {
            wasEngineOff = true
            crankingActive = false
            crankingMinVolt = null
        } else if (wasEngineOff && curRpm in 100..900) {
            crankingActive = true
            if (curVolt != null && curVolt in 6.0..13.5) {
                val prevCrankMin = crankingMinVolt
                if (prevCrankMin == null || curVolt < prevCrankMin) {
                    crankingMinVolt = curVolt
                }
            }
        } else if (crankingActive && curRpm > 650) {
            wasEngineOff = false
            crankingActive = false
            lastCapturedCrankingVolt = crankingMinVolt
        }

        // Phát hiện đổ đèo dài ở số D
        val spdNow = raw.speedKmh ?: 0
        // Đồng hồ đo tăng tốc 0-60 & 0-100 km/h tự động (v2.9.0)
        if (spdNow == 0 && (curRpm >= 450 || raw.isOxproStandalone)) {
            sprintArmed = true
            sprintStartMs = 0L
            sprintHit60 = false
        } else if (sprintArmed && sprintStartMs == 0L && spdNow in 2..20) {
            sprintStartMs = now
        } else if (sprintStartMs > 0L) {
            val elapsedSec = (now - sprintStartMs) / 1000.0
            if (elapsedSec > 25.0) {
                sprintArmed = false
                sprintStartMs = 0L
            } else {
                if (!sprintHit60 && spdNow >= 60 && elapsedSec in 2.0..20.0) {
                    sprintHit60 = true
                    val curBest60 = best0To60Sec
                    if (curBest60 == null || elapsedSec < curBest60) {
                        best0To60Sec = elapsedSec
                    }
                }
                if (spdNow >= 100 && elapsedSec in 5.0..25.0) {
                    val curBest100 = best0To100Sec
                    if (curBest100 == null || elapsedSec < curBest100) {
                        best0To100Sec = elapsedSec
                    }
                    sprintArmed = false
                    sprintStartMs = 0L
                }
            }
        }
        // --- NHÓM 2.2: Độ cao & Độ dốc (ưu tiên dữ liệu có sẵn trong raw nếu đang Demo, ngược lại lấy GPS) ---
        val effAltM = raw.altitudeM ?: gpsAltitudeM
        val effSlopePct = raw.slopePct ?: gpsSlopePct

        val thrNow = raw.throttlePct ?: 100.0
        val slopeAllowsDownhill = effSlopePct == null || effSlopePct <= -2.5
        val coastingDownhill = spdNow >= 35 && thrNow <= 3.0 && curRpm in 900..1999 && slopeAllowsDownhill
        if (coastingDownhill) {
            if (downhillStartMs == 0L) downhillStartMs = now
        } else {
            downhillStartMs = 0L
        }
        val isLongDownhillD = downhillStartMs > 0L && (now - downhillStartMs) >= 45_000L

        // --- NHÓM 2.1: Ước tính xăng Speed-Density (Fadil 1.4L / 1399cc) & Eco Score ---
        var instantLPerHour: Double? = null
        var instantLPer100Km: Double? = null
        val mapKpa = raw.mapKpa
        val iatC = raw.intakeTempC ?: 35
        if (curRpm >= 400 && mapKpa != null && mapKpa > 10) {
            val isFuelCut = spdNow >= 20 && thrNow <= 3.0 && mapKpa <= 26
            val lph = if (isFuelCut) {
                0.0
            } else {
                val baseVe = (78.0 + ((load ?: 35.0) * 0.08)).coerceIn(74.0, 86.0)
                val vePct = (baseVe * fuelVeMultiplier.toDouble()).coerceIn(55.0, 115.0)
                val imap = (curRpm.toDouble() * mapKpa.toDouble()) / (iatC.toDouble() + 273.15)
                val mafGps = (imap / 120.0) * (vePct / 100.0) * 1.399 * (28.97 / 8.314)
                ((mafGps * 3600.0) / (14.7 * 745.0)).coerceIn(0.3, 28.0)
            }
            instantLPerHour = lph
            if (dtSec > 0.0) {
                tripFuelLiters += lph * (dtSec / 3600.0)
            }
            if (spdNow >= 5) {
                instantLPer100Km = ((lph / spdNow.toDouble()) * 100.0).coerceIn(0.0, 35.0)
            }
        }
        val tripFuelCostVnd = (tripFuelLiters * fuelPriceVndPerLiter.toDouble()).roundToLong()

        // Điểm lái mượt Eco Score (0..100)
        if (dtSec > 0.0 && (curRpm >= 450 || (raw.isOxproStandalone && spdNow > 0))) {
            val prevSpd = prevSpeedKmh
            if (prevSpd != null) {
                val accelMps2 = ((spdNow - prevSpd) / 3.6) / dtSec
                if (accelMps2 > 3.2) ecoScoreFloat -= 1.2
                if (accelMps2 < -3.8) ecoScoreFloat -= 1.5
            }
            if (curRpm > 3800) ecoScoreFloat -= 0.45 * dtSec
            if (spdNow >= 15 && raw.gForce >= 0.55) ecoScoreFloat -= 0.8 * dtSec
            if (spdNow in 25..90 && curRpm in 1100..2700 && (load ?: 0.0) < 75.0) {
                ecoScoreFloat += 0.08 * dtSec
            }
            ecoScoreFloat = ecoScoreFloat.coerceIn(0.0, 100.0)
        }
        prevSpeedKmh = spdNow

        // --- NHÓM 2.3: Theo dõi nổ máy đứng yên (Idling) ---
        if ((curRpm >= 450 || (raw.isOxproStandalone && distanceKm >= 0.2)) && spdNow == 0) {
            if (idlingStartMs == 0L) idlingStartMs = now
        } else if (spdNow >= 3 || (!raw.isOxproStandalone && curRpm < 300)) {
            idlingStartMs = 0L
        }
        val idlingDurationSec = if (idlingStartMs > 0L) (now - idlingStartMs) / 1000L else 0L

        // --- NHÓM 2.4: Nhắc giải nhiệt trước khi tắt máy (Cooldown Assist) ---
        if ((ect != null && ect >= 98) || isHeavyClimb) {
            lastHotEngineMs = now
        }
        val recentlyHot = lastHotEngineMs > 0L && (now - lastHotEngineMs) <= 180_000L
        val needsCooldownAssist = recentlyHot && curRpm >= 450 && spdNow == 0 && (ect ?: 0) >= 96

        // --- NHÓM 2.5: Điểm sức khỏe xe nhanh (Vehicle Health Score 0..100%) ---
        val (healthScore, healthSummary) = computeVehicleHealth(
            volt = volt,
            rpm = curRpm,
            crankV = lastCapturedCrankingVolt,
            ect = ect,
            peakEct = peakEct,
            stft = raw.stftPct,
            ltft = raw.ltftPct,
            dtcCount = activeDtcCount
        )

        val enriched = raw.copy(
            ectRiseRatePerMin = riseRatePerMin,
            isHeavyClimb = isHeavyClimb,
            isLongDownhillD = isLongDownhillD,
            crankingMinVoltV = lastCapturedCrankingVolt,
            tripDurationSec = durationSec,
            instantFuelLPer100Km = instantLPer100Km,
            instantFuelLPerHour = instantLPerHour,
            tripFuelLiters = tripFuelLiters,
            tripFuelCostVnd = tripFuelCostVnd,
            ecoScore = ecoScoreFloat.toInt(),
            altitudeM = effAltM,
            slopePct = effSlopePct,
            idlingDurationSec = idlingDurationSec,
            needsCooldownAssist = needsCooldownAssist,
            vehicleHealthScore = healthScore,
            vehicleHealthSummary = healthSummary
        )
        val stats = TripStats(
            distanceKm = distanceKm,
            durationSec = durationSec,
            avgSpeedKmh = avgSpd,
            peakEctC = peakEct,
            minVoltV = minVolt,
            maxVoltV = maxVolt,
            peakRpm = peakRpm,
            peakLoadPct = peakLoad,
            tripFuelLiters = tripFuelLiters,
            tripFuelCostVnd = tripFuelCostVnd,
            ecoScore = ecoScoreFloat.toInt(),
            ectHistory = ectSparkline.toList(),
            alertLog = alertLogs.toList(),
            best0To60Sec = best0To60Sec,
            best0To100Sec = best0To100Sec
        )
        return enriched to stats
    }

    private fun computeVehicleHealth(
        volt: Double?,
        rpm: Int,
        crankV: Double?,
        ect: Int?,
        peakEct: Int?,
        stft: Double?,
        ltft: Double?,
        dtcCount: Int
    ): Pair<Int, String> {
        var score = 100
        val parts = mutableListOf<String>()

        // 1. Ắc quy & máy phát
        var battStatus = "Ắc quy tốt"
        if (crankV != null && crankV in 5.5..8.59) {
            score -= 15
            battStatus = "Đề yếu ${String.format(Locale.US, "%.1fV", crankV)}"
        } else if (volt != null && volt > 5.0) {
            if (rpm >= 450 && (volt < 12.8 || volt > 15.2)) {
                score -= 20
                battStatus = "Sạc bất thường"
            } else if (rpm == 0 && volt in 10.2..11.39) {
                score -= 15
                battStatus = "Bình yếu"
            }
        }
        parts.add(battStatus)

        // 2. Hệ thống làm mát
        val refEct = peakEct ?: ect
        val coolStatus = when {
            refEct == null -> "Làm mát --"
            refEct >= 105 -> {
                score -= 25
                "Quá nhiệt (${refEct}°C)"
            }
            refEct >= 100 -> {
                score -= 12
                "Nhiệt cao (${refEct}°C)"
            }
            else -> "Làm mát ổn"
        }
        parts.add(coolStatus)

        // 3. Hòa khí Fuel Trim
        val trimStatus = if (stft != null && ltft != null) {
            val total = abs(stft + ltft)
            when {
                total >= 15.0 -> {
                    score -= 15
                    "Lệch hòa khí"
                }
                total >= 10.0 -> {
                    score -= 8
                    "Hòa khí hơi lệch"
                }
                else -> "Hòa khí chuẩn"
            }
        } else {
            "Hòa khí --"
        }
        parts.add(trimStatus)

        // 4. Mã lỗi động cơ
        if (dtcCount > 0) {
            score -= (dtcCount * 15).coerceAtMost(30)
            parts.add("$dtcCount mã lỗi")
        } else {
            parts.add("0 lỗi")
        }

        val finalScore = score.coerceIn(0, 100)
        return finalScore to parts.joinToString(" • ")
    }
}
