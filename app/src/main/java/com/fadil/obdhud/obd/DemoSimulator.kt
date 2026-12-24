package com.fadil.obdhud.obd

import com.fadil.obdhud.data.TelemetryData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sin

/**
 * Chế độ Mô phỏng leo đèo trực tiếp (không cần cắm dongle ELM327):
 * Giúp người dùng test HUD nổi trên Vietmap Live, kiểm tra màu cảnh báo và giọng nói TTS ngay tại nhà.
 */
class DemoSimulator(
    private val onTelemetry: (TelemetryData) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    val isRunning: Boolean
        get() = job?.isActive == true

    fun start() {
        if (isRunning) return
        job = scope.launch {
            var tick = 0
            while (isActive) {
                tick++
                // Kịch bản 50 giây lặp lại: bình thường (89°C) -> leo đèo (101°C) -> quá nhiệt (106°C) -> hạ nhiệt
                val phase = tick % 55
                val ect = when {
                    phase < 15 -> 88 + (phase / 2)
                    phase < 30 -> 96 + ((phase - 15) / 2) // Chạm 100-103°C (cảnh báo vàng)
                    phase < 40 -> 104 + ((phase - 30) / 3) // Chạm 105-107°C (cảnh báo đỏ)
                    else -> (106 - (phase - 40)).coerceAtLeast(89)
                }
                val rpm = when {
                    phase in 15..39 -> 3200 + (sin(tick * 0.4) * 500).toInt()
                    else -> 1850 + (sin(tick * 0.3) * 350).toInt()
                }
                val load = if (phase in 15..39) 82.0 + sin(tick * 0.5) * 10.0 else 36.0 + sin(tick * 0.3) * 8.0
                val volt = if (phase in 44..49) 12.5 else 14.1 - (sin(tick * 0.2) * 0.1)
                val speed = if (phase in 15..39) 38 + (phase % 7) else 56 + (phase % 9)

                onTelemetry(
                    TelemetryData(
                        coolantTempC = ect,
                        voltageV = volt,
                        voltageSource = "DEMO",
                        rpm = rpm,
                        speedKmh = speed,
                        engineLoadPct = load.coerceIn(10.0, 99.0),
                        throttlePct = (load * 0.72).coerceIn(8.0, 92.0),
                        intakeTempC = 34 + (phase % 4),
                        mapKpa = if (phase in 15..39) 88 else 46,
                        stftPct = sin(tick * 0.3) * 3.2,
                        ltftPct = 1.6,
                        customPidLabel = "Dầu CVT",
                        customPidValue = (ect - 4).toDouble(),
                        customPidUnit = "°C",
                        seatbeltUnbuckled = (phase in 5..9),
                        doorAjar = (phase in 11..13),
                        altitudeM = 640 + (phase * 11).coerceAtMost(540),
                        slopePct = when {
                            phase in 15..39 -> 7.2 + sin(tick * 0.3) * 1.8
                            phase >= 40 -> -5.5
                            else -> 1.2
                        },
                        lastUpdatedMs = System.currentTimeMillis()
                    )
                )
                delay(1000L)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
