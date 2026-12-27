package com.fadil.obdhud.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Sổ chi phí xăng & bảo dưỡng tự động (Fuel & Maintenance Ledger - SQLite WAL mode 100% offline):
 * - Lưu bền vững lịch sử đổ xăng (ngày, số lít, tiền đổ, ODO thực tế, ghi chú) trong `fadil_hud_dnt.db`.
 * - Tự động chuyển đổi 1 lần từ file `fuel_ledger.json` cũ sang SQLite để không mất dữ liệu cũ.
 * - Tự tính mức tiêu hao thực tế (L/100km), chi phí mỗi km (đ/km), tổng tiền xăng tháng này.
 * - Tự hiệu chỉnh hệ số VE (fuelVeMultiplier, 0.75..1.35) cho công thức Speed-Density trên xe Fadil 1.4L.
 */
class FuelLedgerRepository(context: Context) {

    data class FuelEntry(
        val timestampMs: Long,
        val liters: Double,
        val totalVnd: Long,
        val odoKm: Double,
        val note: String = ""
    )

    private val appContext = context.applicationContext
    private val dbHelper = FadilHudDatabaseHelper.getInstance(appContext)
    private val legacyJsonFile = File(appContext.filesDir, "fuel_ledger.json")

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
                        put("timestamp_ms", o.optLong("ts", 0L))
                        put("liters", o.optDouble("liters", 0.0))
                        put("total_vnd", o.optLong("vnd", 0L))
                        put("odo_km", o.optDouble("odo", 0.0))
                        put("note", o.optString("note", ""))
                    }
                    db.insertWithOnConflict(
                        FadilHudDatabaseHelper.TABLE_FUEL,
                        null,
                        cv,
                        SQLiteDatabase.CONFLICT_IGNORE
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            val backup = File(legacyJsonFile.parentFile, "fuel_ledger.json.migrated")
            if (!legacyJsonFile.renameTo(backup)) {
                legacyJsonFile.delete()
            }
        }
    }

    @Synchronized
    fun loadAll(): List<FuelEntry> {
        return runCatching {
            val db = dbHelper.readableDatabase
            val list = mutableListOf<FuelEntry>()
            db.query(
                FadilHudDatabaseHelper.TABLE_FUEL,
                null,
                null,
                null,
                null,
                null,
                "timestamp_ms DESC",
                "200"
            ).use { c ->
                val iTs = c.getColumnIndexOrThrow("timestamp_ms")
                val iLiters = c.getColumnIndexOrThrow("liters")
                val iVnd = c.getColumnIndexOrThrow("total_vnd")
                val iOdo = c.getColumnIndexOrThrow("odo_km")
                val iNote = c.getColumnIndexOrThrow("note")
                while (c.moveToNext()) {
                    list.add(
                        FuelEntry(
                            timestampMs = c.getLong(iTs),
                            liters = c.getDouble(iLiters),
                            totalVnd = c.getLong(iVnd),
                            odoKm = c.getDouble(iOdo),
                            note = c.getString(iNote)
                        )
                    )
                }
            }
            list
        }.getOrDefault(emptyList())
    }

    /**
     * Thêm 1 lần đổ xăng mới, đồng thời tự cập nhật ODO, giá xăng/lít và hiệu chỉnh hệ số VE nếu đủ >= 2 lần đổ.
     * Trả về thông báo ngắn gọn về kết quả hiệu chỉnh VE (nếu có).
     */
    @Synchronized
    fun addFillUp(
        prefs: PrefsManager,
        liters: Double,
        totalVnd: Long,
        odoKm: Double,
        note: String = ""
    ): String {
        val prev = loadAll().firstOrNull()
        val entry = FuelEntry(
            timestampMs = System.currentTimeMillis(),
            liters = liters,
            totalVnd = totalVnd,
            odoKm = odoKm,
            note = note.trim()
        )
        runCatching {
            val db = dbHelper.writableDatabase
            val cv = ContentValues().apply {
                put("timestamp_ms", entry.timestampMs)
                put("liters", entry.liters)
                put("total_vnd", entry.totalVnd)
                put("odo_km", entry.odoKm)
                put("note", entry.note)
            }
            db.insertWithOnConflict(
                FadilHudDatabaseHelper.TABLE_FUEL,
                null,
                cv,
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.execSQL(
                """
                DELETE FROM ${FadilHudDatabaseHelper.TABLE_FUEL}
                WHERE timestamp_ms NOT IN (
                    SELECT timestamp_ms FROM ${FadilHudDatabaseHelper.TABLE_FUEL}
                    ORDER BY timestamp_ms DESC LIMIT 200
                )
                """.trimIndent()
            )
        }

        if (odoKm > prefs.totalOdoKm) {
            prefs.totalOdoKm = odoKm.toFloat()
        }
        if (liters > 0.5 && totalVnd > 10_000L) {
            val unitPrice = (totalVnd / liters).toInt().coerceIn(10_000, 50_000)
            prefs.fuelPriceVndPerLiter = unitPrice
        }

        // Tự hiệu chỉnh hệ số VE dựa trên quãng đường thực giữa 2 lần đổ gần nhất
        if (prev != null && odoKm > prev.odoKm + 25.0 && liters in 3.0..42.0) {
            val distKm = odoKm - prev.odoKm
            val realLPer100 = (liters / distKm) * 100.0
            // Mức cơ sở Speed-Density mặc định của Fadil 1.4L ở VE=1.0 khoảng ~6.8 L/100km hỗn hợp
            val estBaseline = 6.8 * prefs.fuelVeMultiplier.toDouble()
            if (realLPer100 in 3.5..15.0 && estBaseline > 0.0) {
                val ratio = realLPer100 / estBaseline
                // Làm mượt EMA 50/50 để tránh nhảy vọt khi có 1 lần đổ chưa đầy bình
                val updated = (prefs.fuelVeMultiplier * (0.5 + 0.5 * ratio)).toFloat().coerceIn(0.75f, 1.35f)
                prefs.fuelVeMultiplier = updated
                return String.format(
                    Locale.US,
                    "Tiêu hao thực: %.2f L/100km (%.0f km). Đã tự hiệu chỉnh hệ số VE -> %.2fx.",
                    realLPer100,
                    distKm,
                    updated
                )
            }
        }
        return "Đã lưu lần đổ xăng mới vào sổ."
    }

    fun getCurrentMonthTotalVnd(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val monthStartMs = cal.timeInMillis
        cal.add(Calendar.MONTH, 1)
        val nextMonthStartMs = cal.timeInMillis

        return runCatching {
            val db = dbHelper.readableDatabase
            db.rawQuery(
                "SELECT COALESCE(SUM(total_vnd), 0) FROM ${FadilHudDatabaseHelper.TABLE_FUEL} WHERE timestamp_ms >= ? AND timestamp_ms < ?",
                arrayOf(monthStartMs.toString(), nextMonthStartMs.toString())
            ).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        }.getOrDefault(0L)
    }

    fun formatLedgerReport(prefs: PrefsManager): String {
        val entries = loadAll()
        if (entries.isEmpty()) {
            return "Chưa có dữ liệu đổ xăng nào.\nBấm \"⛽ Ghi đổ xăng\" để lưu lần đổ đầu tiên, Fadil sẽ tự tính chi phí và hiệu chỉnh hệ số VE cho đúng xe của ông chủ."
        }
        val monthVnd = getCurrentMonthTotalVnd()
        val totalVnd = entries.sumOf { it.totalVnd }
        val totalLiters = entries.sumOf { it.liters }
        val df = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())

        var avgL100Str = "--"
        var costPerKmStr = "--"
        if (entries.size >= 2) {
            val newest = entries.first()
            val oldest = entries.last()
            val totalDist = newest.odoKm - oldest.odoKm
            val litersBetween = entries.dropLast(1).sumOf { it.liters }
            val vndBetween = entries.dropLast(1).sumOf { it.totalVnd }
            if (totalDist >= 25.0 && litersBetween > 0.0) {
                avgL100Str = String.format(Locale.US, "%.2f L/100km", (litersBetween / totalDist) * 100.0)
                costPerKmStr = String.format(Locale.US, "%,d đ/km", (vndBetween / totalDist).toLong()).replace(',', '.')
            }
        }

        return buildString {
            appendLine("Tổng tiền xăng tháng này: ${formatVnd(monthVnd)} đ")
            appendLine("Tổng đã ghi (${entries.size} lần): ${String.format(Locale.US, "%.1f", totalLiters)} L • ${formatVnd(totalVnd)} đ")
            appendLine("Tiêu hao thực tế: $avgL100Str  |  Chi phí: $costPerKmStr")
            appendLine(String.format(Locale.US, "Hệ số hiệu chỉnh VE hiện tại: %.2fx", prefs.fuelVeMultiplier))
            appendLine()
            appendLine("5 lần đổ gần nhất:")
            entries.take(5).forEach { e ->
                val notePart = if (e.note.isNotBlank()) " (${e.note})" else ""
                appendLine("• ${df.format(Date(e.timestampMs))}: ${String.format(Locale.US, "%.1fL", e.liters)} • ${formatVnd(e.totalVnd)}đ • ODO ${e.odoKm.toInt()} km$notePart")
            }
        }.trim()
    }

    fun formatVnd(amount: Long): String {
        return String.format(Locale.US, "%,d", amount).replace(',', '.')
    }
}
