package com.fadil.obdhud.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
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
 * Sổ lịch sử chuyến đi & thống kê tiền xăng theo tháng (SQLite WAL mode tại `fadil_hud_dnt.db`).
 * - Chống hỏng dữ liệu khi tắt khóa điện ACC đột ngột trên ô tô.
 * - Tự động chuyển đổi 1 lần duy nhất từ file `trip_history.json` cũ sang SQLite để không mất dữ liệu cũ.
 */
class TripHistoryRepository(context: Context) {

    private val appContext = context.applicationContext
    private val dbHelper = FadilHudDatabaseHelper.getInstance(appContext)
    private val legacyJsonFile = File(appContext.filesDir, "trip_history.json")
    private val monthFmt = SimpleDateFormat("yyyy-MM", Locale.US)
    private val dateFmt = SimpleDateFormat("dd/MM HH:mm", Locale.US)

    init {
        migrateLegacyJsonIfNeeded()
    }

    @Synchronized
    private fun migrateLegacyJsonIfNeeded() {
        if (!legacyJsonFile.exists()) return
        runCatching {
            val arr = JSONArray(legacyJsonFile.readText(Charsets.UTF_8))
            val db = dbHelper.writableDatabase
            db.beginTransaction()
            try {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val cv = ContentValues().apply {
                        put("timestamp_ms", o.optLong("ts"))
                        put("month_key", o.optString("month"))
                        put("date_label", o.optString("date"))
                        put("distance_km", o.optDouble("km", 0.0))
                        put("duration_sec", o.optLong("sec", 0L))
                        put("fuel_liters", o.optDouble("liters", 0.0))
                        put("fuel_cost_vnd", o.optLong("cost", 0L))
                        if (o.has("peakEct") && !o.isNull("peakEct")) {
                            put("peak_ect_c", o.optInt("peakEct"))
                        } else {
                            putNull("peak_ect_c")
                        }
                        put("eco_score", o.optInt("eco", 100))
                    }
                    db.insertWithOnConflict(
                        FadilHudDatabaseHelper.TABLE_TRIPS,
                        null,
                        cv,
                        SQLiteDatabase.CONFLICT_IGNORE
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            val backup = File(legacyJsonFile.parentFile, "trip_history.json.migrated")
            if (!legacyJsonFile.renameTo(backup)) {
                legacyJsonFile.delete()
            }
        }
    }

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
        runCatching {
            val db = dbHelper.writableDatabase
            val cv = ContentValues().apply {
                put("timestamp_ms", record.timestampMs)
                put("month_key", record.monthKey)
                put("date_label", record.dateLabel)
                put("distance_km", record.distanceKm)
                put("duration_sec", record.durationSec)
                put("fuel_liters", record.fuelLiters)
                put("fuel_cost_vnd", record.fuelCostVnd)
                if (record.peakEctC != null) put("peak_ect_c", record.peakEctC) else putNull("peak_ect_c")
                put("eco_score", record.ecoScore)
            }
            db.insertWithOnConflict(
                FadilHudDatabaseHelper.TABLE_TRIPS,
                null,
                cv,
                SQLiteDatabase.CONFLICT_REPLACE
            )
            // Giữ tối đa 500 chuyến gần nhất để DB luôn gọn nhẹ
            db.execSQL(
                """
                DELETE FROM ${FadilHudDatabaseHelper.TABLE_TRIPS}
                WHERE timestamp_ms NOT IN (
                    SELECT timestamp_ms FROM ${FadilHudDatabaseHelper.TABLE_TRIPS}
                    ORDER BY timestamp_ms DESC LIMIT 500
                )
                """.trimIndent()
            )
        }
        return record
    }

    @Synchronized
    fun loadAll(): List<TripRecord> {
        return runCatching {
            val db = dbHelper.readableDatabase
            val list = mutableListOf<TripRecord>()
            db.query(
                FadilHudDatabaseHelper.TABLE_TRIPS,
                null,
                null,
                null,
                null,
                null,
                "timestamp_ms DESC",
                "500"
            ).use { c ->
                val iTs = c.getColumnIndexOrThrow("timestamp_ms")
                val iMonth = c.getColumnIndexOrThrow("month_key")
                val iDate = c.getColumnIndexOrThrow("date_label")
                val iKm = c.getColumnIndexOrThrow("distance_km")
                val iSec = c.getColumnIndexOrThrow("duration_sec")
                val iLiters = c.getColumnIndexOrThrow("fuel_liters")
                val iCost = c.getColumnIndexOrThrow("fuel_cost_vnd")
                val iPeak = c.getColumnIndexOrThrow("peak_ect_c")
                val iEco = c.getColumnIndexOrThrow("eco_score")
                while (c.moveToNext()) {
                    list.add(
                        TripRecord(
                            timestampMs = c.getLong(iTs),
                            monthKey = c.getString(iMonth),
                            dateLabel = c.getString(iDate),
                            distanceKm = c.getDouble(iKm),
                            durationSec = c.getLong(iSec),
                            fuelLiters = c.getDouble(iLiters),
                            fuelCostVnd = c.getLong(iCost),
                            peakEctC = if (c.isNull(iPeak)) null else c.getInt(iPeak),
                            ecoScore = c.getInt(iEco)
                        )
                    )
                }
            }
            list
        }.getOrDefault(emptyList())
    }

    fun getMonthlySummaries(): List<MonthlySummary> {
        return runCatching {
            val db = dbHelper.readableDatabase
            val list = mutableListOf<MonthlySummary>()
            db.rawQuery(
                """
                SELECT month_key,
                       COUNT(*) AS trip_count,
                       SUM(distance_km) AS total_km,
                       SUM(fuel_liters) AS total_liters,
                       SUM(fuel_cost_vnd) AS total_cost,
                       AVG(eco_score) AS avg_eco
                FROM ${FadilHudDatabaseHelper.TABLE_TRIPS}
                GROUP BY month_key
                ORDER BY month_key DESC
                """.trimIndent(),
                null
            ).use { c ->
                while (c.moveToNext()) {
                    list.add(
                        MonthlySummary(
                            monthKey = c.getString(0),
                            tripCount = c.getInt(1),
                            totalDistanceKm = c.getDouble(2),
                            totalFuelLiters = c.getDouble(3),
                            totalFuelCostVnd = c.getLong(4),
                            avgEcoScore = c.getDouble(5).toInt()
                        )
                    )
                }
            }
            list
        }.getOrDefault(emptyList())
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
        runCatching {
            dbHelper.writableDatabase.delete(FadilHudDatabaseHelper.TABLE_TRIPS, null, null)
            if (legacyJsonFile.exists()) legacyJsonFile.delete()
        }
    }
}
