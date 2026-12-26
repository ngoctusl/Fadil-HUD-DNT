package com.fadil.obdhud.obd

import android.content.Context
import com.fadil.obdhud.data.TelemetryData
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ghi nhật ký chuyến đi ra file CSV trong filesDir/trip_logs/ (100% offline).
 * Tự động xoay vòng chỉ giữ tối đa 10 chuyến gần nhất để không chiếm bộ nhớ đầu ô tô.
 */
class TripCsvLogger(context: Context) {

    private val logsDir = File(context.applicationContext.filesDir, "trip_logs").apply { mkdirs() }
    private val writeLock = Any()
    private var currentFile: File? = null
    private var lastWriteMs = 0L
    private val fileFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun startNewTrip() {
        synchronized(writeLock) {
            val file = File(logsDir, "fadil_trip_${fileFmt.format(Date())}.csv")
            runCatching {
                file.writeText(
                    "time,ect_c,volt_v,rpm,speed_kmh,load_pct,throttle_pct,iat_c,map_kpa,stft_pct,ltft_pct,custom_val,alert\n",
                    Charsets.UTF_8
                )
                currentFile = file
                trimOldLogs(maxKeep = 10)
            }
        }
    }

    fun appendSample(data: TelemetryData, enabled: Boolean) {
        if (!enabled) return
        val now = System.currentTimeMillis()
        synchronized(writeLock) {
            if (now - lastWriteMs < 2000L) return // Ghi mỗi 2 giây để file gọn nhẹ
            lastWriteMs = now

            val file = currentFile ?: run {
                startNewTrip()
                currentFile ?: return
            }

            val cleanAlert = data.activeAlertText
                .replace(",", ";")
                .replace("\r", " ")
                .replace("\n", " ")
                .trim()
            val row = listOf(
                timeFmt.format(Date(now)),
                data.coolantTempC?.toString() ?: "",
                data.voltageV?.let { String.format(Locale.US, "%.2f", it) } ?: "",
                data.rpm?.toString() ?: "",
                data.speedKmh?.toString() ?: "",
                data.engineLoadPct?.let { String.format(Locale.US, "%.1f", it) } ?: "",
                data.throttlePct?.let { String.format(Locale.US, "%.1f", it) } ?: "",
                data.intakeTempC?.toString() ?: "",
                data.mapKpa?.toString() ?: "",
                data.stftPct?.let { String.format(Locale.US, "%.1f", it) } ?: "",
                data.ltftPct?.let { String.format(Locale.US, "%.1f", it) } ?: "",
                data.customPidValue?.let { String.format(Locale.US, "%.1f", it) } ?: "",
                cleanAlert
            ).joinToString(",") + "\n"

            runCatching { file.appendText(row, Charsets.UTF_8) }
        }
    }

    fun listRecentLogs(): List<File> {
        return logsDir.listFiles { f -> f.isFile && f.name.endsWith(".csv") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun getLogsFolderPath(): String = logsDir.absolutePath

    private fun trimOldLogs(maxKeep: Int) {
        val sorted = listRecentLogs()
        if (sorted.size > maxKeep) {
            sorted.drop(maxKeep).forEach { runCatching { it.delete() } }
        }
    }
}
