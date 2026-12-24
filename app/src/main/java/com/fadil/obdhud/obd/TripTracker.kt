package com.fadil.obdhud.obd

import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripStats
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bộ theo dõi hành trình, đỉnh thông số (Peak Recorder), tốc độ tăng nhiệt dT/dt khi leo đèo
 * và nhật ký cảnh báo chuyến đi (100% offline).
 */
class TripTracker {

    private var tripStartMs: Long = System.currentTimeMillis()
    private var lastSampleMs: Long = 0L
    private var distanceKm: Double = 0.0
    private var peakEct: Int? = null
    private var minVolt: Double? = null
    private var maxVolt: Double? = null
    private var peakRpm: Int? = null
    private var peakLoad: Double? = null

    // Lưu lịch sử (timestampMs, ectC) để tính tốc độ tăng nhiệt dT/dt trong 60 giây gần nhất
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

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun reset() {
        tripStartMs = System.currentTimeMillis()
        lastSampleMs = 0L
        distanceKm = 0.0
        peakEct = null
        minVolt = null
        maxVolt = null
        peakRpm = null
        peakLoad = null
        ectWindow.clear()
        ectSparkline.clear()
        alertLogs.clear()
        heavyClimbStartMs = 0L
        downhillStartMs = 0L
        lastSparklineMs = 0L
    }

    fun recordAlertEvent(message: String) {
        if (message.isBlank()) return
        val entry = "[${timeFmt.format(Date())}] $message"
        if (alertLogs.firstOrNull()?.endsWith(message) == true) return
        alertLogs.addFirst(entry)
        while (alertLogs.size > 30) alertLogs.removeLast()
    }

    /**
     * Cập nhật mẫu telemetry mới, trả về cặp (TelemetryData đã bổ sung dT/dt & heavyClimb, TripStats).
     */
    fun onSample(raw: TelemetryData): Pair<TelemetryData, TripStats> {
        val now = if (raw.lastUpdatedMs > 0L) raw.lastUpdatedMs else System.currentTimeMillis()
        if (lastSampleMs > 0L && now - lastSampleMs > 30 * 60 * 1000L) {
            // Nghỉ quá 30 phút -> tự bắt đầu hành trình mới
            reset()
        }

        if (lastSampleMs > 0L) {
            val dtSec = ((now - lastSampleMs) / 1000.0).coerceIn(0.0, 10.0)
            val spd = raw.speedKmh ?: 0
            if (spd > 0) {
                distanceKm += spd * (dtSec / 3600.0)
            }
        }
        lastSampleMs = now

        val ect = raw.coolantTempC
        var riseRatePerMin = 0.0
        if (ect != null) {
            if (peakEct == null || ect > peakEct!!) peakEct = ect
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
            if (minVolt == null || volt < minVolt!!) minVolt = volt
            if (maxVolt == null || volt > maxVolt!!) maxVolt = volt
        }
        val rpm = raw.rpm
        if (rpm != null && (peakRpm == null || rpm > peakRpm!!)) peakRpm = rpm

        val load = raw.engineLoadPct
        if (load != null && (peakLoad == null || load > peakLoad!!)) peakLoad = load

        // Phát hiện leo đèo tải nặng (Load >= 75% & RPM >= 2800 liên tục > 12 giây)
        val climbingNow = (load ?: 0.0) >= 75.0 && (rpm ?: 0) >= 2800
        if (climbingNow) {
            if (heavyClimbStartMs == 0L) heavyClimbStartMs = now
        } else {
            heavyClimbStartMs = 0L
        downhillStartMs = 0L
        }
        val isHeavyClimb = heavyClimbStartMs > 0L && (now - heavyClimbStartMs) >= 12_000L

        val durationSec = ((now - tripStartMs) / 1000L).coerceAtLeast(1L)
        val avgSpd = if (durationSec > 5L) distanceKm / (durationSec / 3600.0) else 0.0


        // Phát hiện sụt áp khi đề nổ (Cranking Voltage): bắt đáy điện áp khi chuyển từ tắt máy -> nổ máy
        val curRpm = raw.rpm ?: 0
        val curVolt = raw.voltageV
        if (curRpm == 0) {
            wasEngineOff = true
            crankingActive = false
            crankingMinVolt = null
        } else if (wasEngineOff && curRpm in 100..900) {
            crankingActive = true
            if (curVolt != null && curVolt in 6.0..13.5) {
                if (crankingMinVolt == null || curVolt < crankingMinVolt!!) {
                    crankingMinVolt = curVolt
                }
            }
        } else if (crankingActive && curRpm > 650) {
            wasEngineOff = false
            crankingActive = false
            lastCapturedCrankingVolt = crankingMinVolt
        }

        // Phát hiện đổ đèo dài ở số D (Tốc độ >= 35 km/h, bướm ga <= 3%, RPM < 2000 kéo dài > 45 giây)
        val spdNow = raw.speedKmh ?: 0
        val thrNow = raw.throttlePct ?: 100.0
        val coastingDownhill = spdNow >= 35 && thrNow <= 3.0 && curRpm in 900..1999
        if (coastingDownhill) {
            if (downhillStartMs == 0L) downhillStartMs = now
        } else {
            downhillStartMs = 0L
        }
        val isLongDownhillD = downhillStartMs > 0L && (now - downhillStartMs) >= 45_000L

        val enriched = raw.copy(
            ectRiseRatePerMin = riseRatePerMin,
            isHeavyClimb = isHeavyClimb,
            isLongDownhillD = isLongDownhillD,
            crankingMinVoltV = lastCapturedCrankingVolt,
            tripDurationSec = durationSec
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
            ectHistory = ectSparkline.toList(),
            alertLog = alertLogs.toList()
        )
        return enriched to stats
    }
}
