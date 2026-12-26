package com.fadil.obdhud.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class TripRecord(
    val timestampMs: Long,
    val monthKey: String,
    val dateLabel: String,
    val distanceKm: Double,
    val durationSec: Long,
    val fuelLiters: Double,
    val fuelCostVnd: Long,
    val peakEctC: Int?,
    val ecoScore: Int
)

data class MonthlySummary(
    val monthKey: String,
    val tripCount: Int,
    val totalDistanceKm: Double,
    val totalFuelLiters: Double,
    val totalFuelCostVnd: Long,
    val avgEcoScore: Int
)

/**
 * Sổ lịch sử chuyến đi & thống kê tiền xăng theo tháng (lưu JSON cục bộ tại filesDir/trip_history.json).
 */
class TripHistoryRepository(context: Context) {

    private val file = File(context.applicationContext.filesDir, "trip_history.json")
    private val monthFmt = SimpleDateFormat("yyyy-MM", Locale.US)
    private val dateFmt = SimpleDateFormat("dd/MM HH:mm", Locale.US)

    @Synchronized
    fun saveTrip(stats: TripStats, nowMs: Long = System.currentTimeMillis()): TripRecord {
        val date = Date(nowMs)
        val record = TripRecord(
            timestampMs = nowMs,
            monthKey = monthFmt.format(date),
            dateLabel = dateFmt.format(date),
            distanceKm = stats.distanceKm,
            durationSec = stats.durationSec,
            fuelLiters = stats.tripFuelLiters,
            fuelCostVnd = stats.tripFuelCostVnd,
            peakEctC = stats.peakEctC,
            ecoScore = stats.ecoScore
        )
        val existing = loadAll().toMutableList()
        existing.add(0, record)
        val trimmed = existing.take(300)
        persist(trimmed)
        return record
    }

    @Synchronized
    fun loadAll(): List<TripRecord> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        TripRecord(
                            timestampMs = o.optLong("ts"),
                            monthKey = o.optString("month"),
                            dateLabel = o.optString("date"),
                            distanceKm = o.optDouble("km", 0.0),
                            durationSec = o.optLong("sec", 0L),
                            fuelLiters = o.optDouble("liters", 0.0),
                            fuelCostVnd = o.optLong("cost", 0L),
                            peakEctC = if (o.has("peakEct") && !o.isNull("peakEct")) o.optInt("peakEct") else null,
                            ecoScore = o.optInt("eco", 100)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun getMonthlySummaries(): List<MonthlySummary> {
        return loadAll()
            .groupBy { it.monthKey }
            .entries
            .sortedByDescending { it.key }
            .map { (month, list) ->
                val avgEco = if (list.isNotEmpty()) list.map { it.ecoScore }.average().toInt() else 100
                MonthlySummary(
                    monthKey = month,
                    tripCount = list.size,
                    totalDistanceKm = list.sumOf { it.distanceKm },
                    totalFuelLiters = list.sumOf { it.fuelLiters },
                    totalFuelCostVnd = list.sumOf { it.fuelCostVnd },
                    avgEcoScore = avgEco
                )
            }
    }

    fun formatReportText(): String {
        val months = getMonthlySummaries()
        val recent = loadAll().take(15)
        if (months.isEmpty()) {
            return "Chưa có chuyến đi nào được lưu.\nKhi xe chạy >= 1 km rồi dừng hẳn hoặc ngắt kết nối, app sẽ tự hiện thẻ tổng kết 8 giây và lưu vào sổ tháng."
        }
        return buildString {
            appendLine("=== THỐNG KÊ TIỀN XĂNG THEO THÁNG ===")
            months.take(6).forEach { m ->
                val costStr = String.format(Locale.US, "%,d", m.totalFuelCostVnd).replace(',', '.')
                val kmStr = String.format(Locale.US, "%.1f", m.totalDistanceKm)
                val lStr = String.format(Locale.US, "%.2f", m.totalFuelLiters)
                appendLine("• Tháng ${m.monthKey}: ${m.tripCount} chuyến | ${kmStr} km | ${lStr}L | ${costStr}đ | Eco ${m.avgEcoScore}")
            }
            appendLine("\n=== 15 CHUYẾN GẦN NHẤT ===")
            recent.forEach { t ->
                val costStr = String.format(Locale.US, "%,d", t.fuelCostVnd).replace(',', '.')
                val kmStr = String.format(Locale.US, "%.1f", t.distanceKm)
                val lStr = String.format(Locale.US, "%.2f", t.fuelLiters)
                val ectStr = t.peakEctC?.let { "${it}°C" } ?: "--"
                appendLine("• ${t.dateLabel}: ${kmStr} km • ${lStr}L (${costStr}đ) • Đỉnh $ectStr • Eco ${t.ecoScore}")
            }
        }.trim()
    }

    @Synchronized
    fun clearAll() {
        runCatching { if (file.exists()) file.delete() }
    }

    private fun persist(list: List<TripRecord>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { r ->
                arr.put(
                    JSONObject().apply {
                        put("ts", r.timestampMs)
                        put("month", r.monthKey)
                        put("date", r.dateLabel)
                        put("km", r.distanceKm)
                        put("sec", r.durationSec)
                        put("liters", r.fuelLiters)
                        put("cost", r.fuelCostVnd)
                        if (r.peakEctC != null) put("peakEct", r.peakEctC) else put("peakEct", JSONObject.NULL)
                        put("eco", r.ecoScore)
                    }
                )
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString(2), Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }
    }
}
