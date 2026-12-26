package com.fadil.obdhud.dtc

import android.content.Context
import com.fadil.obdhud.data.DtcItem
import org.json.JSONObject

/**
 * Kho tra cứu mã lỗi OBD2 & hướng dẫn xử lý tiếng Việt 100% offline (đọc từ assets/dtc_vi.json).
 */
class DtcOfflineRepository(context: Context) {

    companion object {
        private val REGEX_DTC_CODE = Regex("^[pcbu][0-9a-f]{4}$")
    }

    private data class DtcRecord(
        val code: String,
        val title: String,
        val desc: String,
        val action: String,
        val canDrive: String,
        val severity: String
    )

    private val records: Map<String, DtcRecord> by lazy {
        val map = linkedMapOf<String, DtcRecord>()
        runCatching {
            val jsonText = context.assets.open("dtc_vi.json").bufferedReader().use { it.readText() }
            val root = JSONObject(jsonText)
            val keys = root.keys()
            while (keys.hasNext()) {
                val code = keys.next().uppercase()
                val obj = root.getJSONObject(code)
                map[code] = DtcRecord(
                    code = code,
                    title = obj.optString("title", "Mã lỗi $code"),
                    desc = obj.optString("desc", ""),
                    action = obj.optString("action", ""),
                    canDrive = obj.optString("canDrive", ""),
                    severity = obj.optString("severity", "Trung bình")
                )
            }
        }
        map
    }

    fun totalCount(): Int = records.size

    fun lookup(code: String, isPending: Boolean = false): DtcItem {
        val upper = code.trim().uppercase()
        val found = records[upper]
        if (found != null) {
            return DtcItem(
                code = upper,
                isPending = isPending,
                titleVi = found.title,
                descriptionVi = found.desc,
                severity = found.severity,
                actionVi = found.action,
                canDriveVi = found.canDrive
            )
        }
        val (fallbackCategory, fallbackAction, fallbackDrive) = when {
            upper.startsWith("P01") || upper.startsWith("P02") -> Triple(
                "Hệ thống nhiên liệu, khí nạp & nhiệt độ",
                "Kiểm tra lọc gió, ống hút gió, mức nước làm mát và giắc cảm biến liên quan. Theo dõi nhiệt độ nước trên HUD.",
                "Hạn chế tải / về gara kiểm tra sớm"
            )
            upper.startsWith("P03") -> Triple(
                "Hệ thống đánh lửa / bỏ máy / trục cam - trục cơ",
                "Nếu máy rung mạnh hoặc đèn Check Engine nhấp nháy phải dừng xe ngay; nếu nhẹ hãy chạy chậm về gara kiểm tra bugi, bô-bin và cảm biến.",
                "Hạn chế tải / không leo đèo, về gara sớm"
            )
            upper.startsWith("P04") -> Triple(
                "Hệ thống khí thải, hơi xăng EVAP hoặc quạt làm mát",
                "Kiểm tra nắp bình xăng đã vặn chặt chưa và quan sát nhiệt độ nước trên HUD xem quạt két nước có chạy bình thường không.",
                "Có thể đi tiếp về gara kiểm tra"
            )
            upper.startsWith("P05") -> Triple(
                "Hệ thống tốc độ xe, không tải, điện áp hoặc van hằng nhiệt",
                "Kiểm tra điện áp ắc quy và nhiệt độ nước làm mát trên HUD; kiểm tra cọc bình ắc quy và họng ga tại gara.",
                "Hạn chế tải / về gara kiểm tra sớm"
            )
            upper.startsWith("P06") -> Triple(
                "Mạch điều khiển hộp ECU / PCM & rơ-le nguồn",
                "Kiểm tra cọc bình ắc quy, cầu chì và rơ-le trong hộp cầu chì khoang máy (X50A). Đưa xe về gara kiểm tra nguồn cấp ECU.",
                "Hạn chế tải / kiểm tra sớm"
            )
            upper.startsWith("P07") || upper.startsWith("P08") || upper.startsWith("P17") || upper.startsWith("P27") -> Triple(
                "Hệ thống hộp số tự động / CVT",
                "Không thốc ga hay leo đèo gắt! Đưa xe đi kiểm tra mức dầu hộp số CVT và đọc sâu hộp TCM tại gara chuyên hộp số.",
                "Hạn chế tải / không leo đèo, về gara sớm"
            )
            upper.startsWith("P21") -> Triple(
                "Hệ thống bướm ga / bàn đạp ga điện tử",
                "Nếu xe vào chế độ đi chậm (Limp Mode), tấp lề tắt máy đợi 2 phút nổ lại rồi chạy chậm về gara vệ sinh họng ga và kiểm tra giắc chân ga.",
                "Hạn chế tải / về gara kiểm tra sớm"
            )
            upper.startsWith("C") -> Triple(
                "Hệ thống khung gầm, phanh ABS / cân bằng điện tử / trợ lực lái",
                "Phanh cơ vẫn hoạt động nhưng có thể mất ABS/ESC. Lái chậm, giữ khoảng cách an toàn trên đường trơn và về gara kiểm tra cảm biến bánh xe.",
                "Hạn chế tốc độ, về gara kiểm tra"
            )
            upper.startsWith("B") -> Triple(
                "Hệ thống thân xe BCM / túi khí SRS / tiện nghi",
                "Kiểm tra điện áp ắc quy và giắc cắm dưới gầm ghế (khi đã tắt khóa). Nếu báo đèn túi khí nên kiểm tra sớm để đảm bảo an toàn.",
                "Có thể đi tiếp về gara kiểm tra"
            )
            upper.startsWith("U") -> Triple(
                "Lỗi mất giao tiếp mạng CAN giữa các hộp điều khiển",
                "Kiểm tra cọc bình ắc quy, cầu chì liên quan và tắt máy đợi 5 phút khởi động lại; nếu đang cắm thiết bị chia OBD2 hãy tháo thử.",
                "Kiểm tra điện áp bình & về gara"
            )
            else -> Triple(
                "Mã lỗi mở rộng theo hãng xe (GM / Opel / VinFast)",
                "Kiểm tra giắc cắm, cầu chì liên quan và theo dõi nhiệt độ nước/điện áp trên HUD; nếu máy rung giật hoặc đèn Check Engine nhấp nháy hãy dừng xe an toàn.",
                "Theo dõi HUD & về gara kiểm tra"
            )
        }
        return DtcItem(
            code = upper,
            isPending = isPending,
            titleVi = fallbackCategory,
            descriptionVi = "Mã $upper thuộc nhóm $fallbackCategory (chưa có mô tả chi tiết riêng trong kho).",
            severity = "Cần kiểm tra",
            actionVi = fallbackAction,
            canDriveVi = fallbackDrive
        )
    }

    fun search(query: String, limit: Int = 20): List<DtcItem> {
        val q = query.trim().lowercase()
        if (q.isBlank()) return emptyList()
        val exact = records[q.uppercase()]
        if (exact != null) {
            return listOf(
                DtcItem(
                    code = exact.code,
                    isPending = false,
                    titleVi = exact.title,
                    descriptionVi = exact.desc,
                    severity = exact.severity,
                    actionVi = exact.action,
                    canDriveVi = exact.canDrive
                )
            )
        }
        val matches = records.values.filter { rec ->
            rec.code.lowercase().contains(q) ||
                rec.title.lowercase().contains(q) ||
                rec.desc.lowercase().contains(q) ||
                rec.action.lowercase().contains(q)
        }.take(limit).map { rec ->
            DtcItem(
                code = rec.code,
                isPending = false,
                titleVi = rec.title,
                descriptionVi = rec.desc,
                severity = rec.severity,
                actionVi = rec.action,
                canDriveVi = rec.canDrive
            )
        }
        if (matches.isEmpty() && REGEX_DTC_CODE.matches(q)) {
            return listOf(lookup(q.uppercase(), isPending = false))
        }
        return matches
    }
}
