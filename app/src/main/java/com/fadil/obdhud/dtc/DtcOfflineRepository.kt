package com.fadil.obdhud.dtc

import android.content.Context
import com.fadil.obdhud.data.DtcItem
import org.json.JSONObject

/**
 * Kho tra cứu mã lỗi OBD2 tiếng Việt hoàn toàn offline (đọc từ assets/dtc_vi.json).
 */
class DtcOfflineRepository(context: Context) {

    private data class DtcRecord(
        val title: String,
        val desc: String,
        val severity: String
    )

    private val records: Map<String, DtcRecord> by lazy {
        val map = mutableMapOf<String, DtcRecord>()
        runCatching {
            val jsonText = context.assets.open("dtc_vi.json").bufferedReader().use { it.readText() }
            val root = JSONObject(jsonText)
            val keys = root.keys()
            while (keys.hasNext()) {
                val code = keys.next().uppercase()
                val obj = root.getJSONObject(code)
                map[code] = DtcRecord(
                    title = obj.optString("title", "Mã lỗi $code"),
                    desc = obj.optString("desc", ""),
                    severity = obj.optString("severity", "Trung bình")
                )
            }
        }
        map
    }

    fun lookup(code: String, isPending: Boolean): DtcItem {
        val upper = code.uppercase()
        val found = records[upper]
        if (found != null) {
            return DtcItem(
                code = upper,
                isPending = isPending,
                titleVi = found.title,
                descriptionVi = found.desc,
                severity = found.severity
            )
        }
        val fallbackCategory = when {
            upper.startsWith("P01") || upper.startsWith("P02") -> "Hệ thống nhiên liệu & cảm biến khí nạp/nhiệt độ"
            upper.startsWith("P03") -> "Hệ thống đánh lửa / bỏ máy (Misfire)"
            upper.startsWith("P04") -> "Hệ thống kiểm soát khí thải / bộ xúc tác / EVAP"
            upper.startsWith("P05") -> "Hệ thống tốc độ xe / không tải / điện áp"
            upper.startsWith("P06") -> "Mạch điều khiển hộp ECU / PCM"
            upper.startsWith("P07") || upper.startsWith("P08") -> "Hệ thống hộp số tự động / CVT"
            upper.startsWith("C") -> "Hệ thống khung gầm / phanh ABS / ESP"
            upper.startsWith("B") -> "Hệ thống thân xe / túi khí / tiện nghi"
            upper.startsWith("U") -> "Lỗi mất giao tiếp mạng CAN giữa các hộp điều khiển"
            else -> "Mã lỗi mở rộng theo hãng xe (GM / Opel / VinFast)"
        }
        return DtcItem(
            code = upper,
            isPending = isPending,
            titleVi = fallbackCategory,
            descriptionVi = "Chưa có mô tả chi tiết offline cho mã $upper. Khi có sóng 4G, hãy bấm 'Giải thích bằng AI' để xem nguyên nhân cụ thể cho VinFast Fadil.",
            severity = "Cần kiểm tra"
        )
    }
}
