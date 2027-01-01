package com.fadil.obdhud.obd

import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripStats
import kotlin.math.abs
import kotlin.math.roundToInt
import java.util.Locale

enum class SensorHealthStatus(val badge: String, val colorInt: Int) {
    OK("Ổn định", 0xFF4ADE80.toInt()),
    WARN("Lưu ý", 0xFFFBBF24.toInt()),
    DANGER("Bất thường", 0xFFFB7185.toInt()),
    IDLE("Chờ dữ liệu", 0xFF94A3B8.toInt())
}

enum class SensorPollTier(val title: String, val subtitle: String) {
    FAST("⚡ TẦNG 1: ĐỌC LIÊN TỤC (1–3 giây/lần)", "Ưu tiên cao nhất cho HUD mượt và cảnh báo tức thời"),
    MEDIUM("🔄 TẦNG 2: GIÃN CÁCH TRUNG BÌNH (15–30 giây/lần)", "Theo dõi nhiệt dầu, điều hòa, khí thải, đánh lửa & cảm biến Oxy"),
    SLOW("🕒 TẦNG 3: GIÃN CÁCH CHẬM (1–5 phút hoặc lúc khởi động)", "Đọc nhẹ khi mở máy hoặc vài phút/lần để không làm chậm CAN bus")
}

data class ObdSensorInfo(
    val pid: String,
    val name: String,
    val tier: SensorPollTier,
    val normalRange: String,
    val shortExplain: String,
    val deepGuide: String,
    val valueProvider: (TelemetryData?) -> String,
    val statusProvider: (TelemetryData?) -> SensorHealthStatus
)


data class ObdDiagnosticGuide(
    val id: String,
    val icon: String,
    val title: String,
    val subtitle: String,
    val body: String
)

object ObdSensorCatalog {

    val allSensors: List<ObdSensorInfo> = listOf(
        // ==================== TẦNG 1: NHANH (1–3s) ====================
        ObdSensorInfo(
            pid = "0105",
            name = "Nhiệt độ nước làm mát (ECT)",
            tier = SensorPollTier.FAST,
            normalRange = "Chuẩn nổ máy: 85 – 98°C",
            shortExplain = "Đo nhiệt độ két nước động cơ. Vượt 102°C là dấu hiệu quá nhiệt cần chú ý ngay.",
            deepGuide = "• Ý nghĩa: Theo dõi sức khỏe hệ thống làm mát máy.\n• Ngưỡng chuẩn: Mới nổ máy 25–60°C, chạy ổn định 85–98°C.\n• Bất thường: Lên >= 102°C là nóng máy; >= 108°C nguy hiểm (dễ thổi gioăng mặt máy).\n• Cách xử lý: Tắt điều hòa A/C, giảm ga, tấp lề kiểm tra quạt két nước và mực nước bình phụ (tuyệt đối không mở nắp két khi đang nóng).",
            valueProvider = { t -> t?.coolantTempC?.let { "${it}°C" } ?: "--" },
            statusProvider = { t ->
                val v = t?.coolantTempC ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    v >= 105 -> SensorHealthStatus.DANGER
                    v >= 100 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),
        ObdSensorInfo(
            pid = "0142",
            name = "Điện áp hệ thống / ECU",
            tier = SensorPollTier.FAST,
            normalRange = "Nổ máy: 13.6 – 14.6V | Khóa ON: 11.5 – 12.4V",
            shortExplain = "Kiểm tra sức khỏe bình ắc quy và máy phát điện.",
            deepGuide = "• Ý nghĩa: Giám sát máy phát sạc có đủ điện hay bị quá áp không.\n• Ngưỡng chuẩn: Nổ máy 13.6–14.6V; chỉ bật khóa ON tại chân ECU thường tụt còn 11.5–12.3V do tải rơ-le chính.\n• Bất thường: Đang nổ máy mà tụt < 13.0V (máy phát sạc yếu/chùng dây curoa) hoặc vọt > 15.0V (hỏng tiết chế máy phát).\n• Cách xử lý: Tắt bớt phụ tải điện và ghé gara điện kiểm tra máy phát/ắc quy.",
            valueProvider = { t -> t?.voltageV?.let { String.format(Locale.US, "%.1f V", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.voltageV ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                val run = (t.rpm ?: 0) > 400
                when {
                    run && (v < 12.8 || v > 15.0) -> SensorHealthStatus.DANGER
                    !run && v < 11.4 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),
        ObdSensorInfo(
            pid = "010C",
            name = "Vòng tua động cơ (RPM)",
            tier = SensorPollTier.FAST,
            normalRange = "Không tải ấm máy: 700 – 900 rpm",
            shortExplain = "Số vòng quay trục khuỷu mỗi phút. Cho biết máy đang tắt, nổ cầm chừng hay leo dốc tải cao.",
            deepGuide = "• Ý nghĩa: Đo tốc độ quay của động cơ.\n• Ngưỡng chuẩn: Mới đề nổ máy nguội ~1100–1300 rpm, sau khi ấm máy hạ về 700–900 rpm; đi đều 60–80 km/h khoảng 1500–2200 rpm.\n• Bất thường: Không tải rung giật hoặc nhảy loạn trên 1200 rpm khi đã nóng máy (bẩn họng ga, hở cổ hút).\n• Cách xử lý: Vệ sinh họng ga, van không tải hoặc kiểm tra ống chân không.",
            valueProvider = { t -> t?.rpm?.let { "$it rpm" } ?: "--" },
            statusProvider = { t ->
                val v = t?.rpm ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    v >= 4500 -> SensorHealthStatus.DANGER
                    v >= 3500 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),
        ObdSensorInfo(
            pid = "010D",
            name = "Tốc độ xe OBD2",
            tier = SensorPollTier.FAST,
            normalRange = "0 – 120 km/h",
            shortExplain = "Tốc độ thực tế từ cảm biến hộp số/ABS gửi về ECU.",
            deepGuide = "• Ý nghĩa: Tốc độ chuẩn từ hệ truyền động, dùng để tính quãng đường ODO, mức tiêu hao xăng và điểm Eco.\n• Lưu ý: Thường chuẩn xác hơn đồng hồ kim taplo (đồng hồ kim hay báo dư 3–5 km/h).",
            valueProvider = { t -> t?.speedKmh?.let { "$it km/h" } ?: "--" },
            statusProvider = { t -> if (t?.speedKmh != null) SensorHealthStatus.OK else SensorHealthStatus.IDLE }
        ),
        ObdSensorInfo(
            pid = "0104",
            name = "Tải động cơ tính toán",
            tier = SensorPollTier.FAST,
            normalRange = "Không tải: 18 – 38% | Chạy đều: 30 – 65%",
            shortExplain = "Mức độ gồng sức của động cơ. Leo dốc trên 85% lâu dễ làm nóng máy.",
            deepGuide = "• Ý nghĩa: Tỷ lệ công suất máy đang sử dụng so với tối đa ở vòng tua hiện tại.\n• Bất thường: Đứng yên không bật A/C mà tải > 45% (máy bị ghì, kẹt phanh hoặc cảm biến gió sai).\n• Cách xử lý: Khi leo dốc dài > 85%, nên chuyển số L hoặc tắt tạm điều hòa A/C cho máy nhẹ tải.",
            valueProvider = { t -> t?.engineLoadPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.engineLoadPct ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    v >= 90.0 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),
        ObdSensorInfo(
            pid = "0111",
            name = "Vị trí bướm ga (TPS)",
            tier = SensorPollTier.FAST,
            normalRange = "Không tải: 12 – 22% (hoặc 30–35% khi tắt máy)",
            shortExplain = "Độ mở của họng ga. Giúp phát hiện sớm họng ga đóng muội bẩn.",
            deepGuide = "• Ý nghĩa: Đo góc mở cánh bướm ga điều tiết lượng gió vào máy.\n• Dấu hiệu bẩn họng ga: Độ mở không tải tăng cao bất thường, thả chân ga vòng tua hạ chậm hoặc xe giật cục nhẹ ở tốc độ thấp.\n• Cách xử lý: Vệ sinh họng ga định kỳ mỗi 20.000 km.",
            valueProvider = { t -> t?.throttlePct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--" },
            statusProvider = { t -> if (t?.throttlePct != null) SensorHealthStatus.OK else SensorHealthStatus.IDLE }
        ),
        ObdSensorInfo(
            pid = "010F",
            name = "Nhiệt độ khí nạp (IAT)",
            tier = SensorPollTier.FAST,
            normalRange = "Cao hơn ngoài trời 5 – 20°C (dưới 55°C)",
            shortExplain = "Nhiệt độ luồng gió hút vào máy. Quá nóng (> 58°C) máy sẽ hơi ì hơn bình thường.",
            deepGuide = "• Ý nghĩa: ECU dựa vào nhiệt độ gió nạp để tính mật độ Oxy và lượng xăng phun.\n• Bất thường: Kẹt xe trưa nắng có thể lên 55–65°C (hiện tượng Heat-Soak), chạy thoáng sẽ tự giảm xuống.",
            valueProvider = { t -> t?.intakeTempC?.let { "${it}°C" } ?: "--" },
            statusProvider = { t ->
                val v = t?.intakeTempC ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                if (v >= 58) SensorHealthStatus.WARN else SensorHealthStatus.OK
            }
        ),
        ObdSensorInfo(
            pid = "010B",
            name = "Áp suất cổ hút (MAP)",
            tier = SensorPollTier.FAST,
            normalRange = "Nổ không tải: 28 – 42 kPa | Tắt máy: ~93 kPa",
            shortExplain = "Đo độ chân không cổ hút. Rất nhạy để phát hiện hở gioăng cổ hút hoặc tắc pô.",
            deepGuide = "• Ý nghĩa: Khi máy nổ không tải, pít-tông hút mạnh nên áp suất tụt xuống 28–42 kPa; khi tắt máy áp suất bằng khí quyển (~93 kPa ở Sơn La).\n• Bất thường: Đang nổ không tải mà MAP > 50 kPa có thể do hở ống chân không, bẩn bướm ga hoặc sai cam.",
            valueProvider = { t -> t?.mapKpa?.let { "$it kPa" } ?: "--" },
            statusProvider = { t ->
                val v = t?.mapKpa ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                val idleHot = (t.rpm ?: 0) in 600..1000 && (t.speedKmh ?: 0) == 0 && (t.coolantTempC ?: 0) >= 75
                if (idleHot && v > 52) SensorHealthStatus.WARN else SensorHealthStatus.OK
            }
        ),
        ObdSensorInfo(
            pid = "0110",
            name = "Lưu lượng khí nạp (MAF)",
            tier = SensorPollTier.FAST,
            normalRange = "Không tải ấm máy: 1.8 – 3.8 g/s",
            shortExplain = "Đo chính xác khối lượng gió vào máy. Giúp tính mức ăn xăng và phát hiện lọc gió bẩn.",
            deepGuide = "• Ý nghĩa: Cảm biến đếm lượng gió (gam/giây) đi qua lọc gió vào động cơ.\n• Ngưỡng chuẩn: Không tải ấm máy Fadil 1.4L khoảng 1.8–3.8 g/s, đạp ga mạnh vọt lên 30–70 g/s.\n• Bất thường: Đứng nổ máy mà MAF = 0 hoặc vọt > 6 g/s không tải → cần vệ sinh cảm biến MAF bằng dung dịch chuyên dụng và kiểm tra lọc gió động cơ.",
            valueProvider = { t -> t?.mafGramsPerSec?.let { String.format(Locale.US, "%.2f g/s", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.mafGramsPerSec ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                val run = (t.rpm ?: 0) > 500
                if (run && v <= 0.2) SensorHealthStatus.WARN else SensorHealthStatus.OK
            }
        ),
        ObdSensorInfo(
            pid = "0106",
            name = "Hòa khí ngắn hạn (STFT)",
            tier = SensorPollTier.FAST,
            normalRange = "Chuẩn: -10% đến +10%",
            shortExplain = "Mức ECU tự tăng/giảm lượng phun xăng tức thời để máy chạy êm và tiết kiệm.",
            deepGuide = "• Ý nghĩa: Số dương (+) nghĩa là ECU đang phải phun thêm xăng (thiếu xăng/dư gió); số âm (-) là đang cắt bớt xăng (dư xăng).\n• Bất thường: Vượt quá ±15% kéo dài là dấu hiệu hở ống gió, lọc xăng nghẹt hoặc kim phun bẩn.",
            valueProvider = { t -> t?.stftPct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.stftPct ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    kotlin.math.abs(v) >= 20.0 -> SensorHealthStatus.DANGER
                    kotlin.math.abs(v) >= 12.0 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),
        ObdSensorInfo(
            pid = "0107",
            name = "Hòa khí dài hạn (LTFT)",
            tier = SensorPollTier.FAST,
            normalRange = "Chuẩn: -8% đến +8%",
            shortExplain = "Chỉ số đánh giá tổng thể độ chuẩn của hệ thống xăng-gió theo thời gian dài.",
            deepGuide = "• Ý nghĩa: ECU ghi nhớ độ lệch hòa khí lâu dài để tự cân chỉnh máy.\n• Ngưỡng đẹp: Quanh -5% đến +5% là máy đốt rất chuẩn.\n• Bất thường: > +12% (hở đường hút gió, yếu bơm xăng, nghẹt kim phun) hoặc < -12% (lọc gió quá bẩn, rò kim phun, áp xăng cao).",
            valueProvider = { t -> t?.ltftPct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.ltftPct ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    kotlin.math.abs(v) >= 18.0 -> SensorHealthStatus.DANGER
                    kotlin.math.abs(v) >= 10.0 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),

        // ==================== TẦNG 2: TRUNG BÌNH (15–30s) ====================
        ObdSensorInfo(
            pid = "221940",
            name = "Nhiệt độ dầu hộp số CVT",
            tier = SensorPollTier.MEDIUM,
            normalRange = "Chạy bình thường: 60 – 95°C (Cảnh báo >= 105°C)",
            shortExplain = "Nhiệt độ dầu hộp số tự động CVT. Rất quan trọng khi leo đèo dốc dài.",
            deepGuide = "• Ý nghĩa: Bảo vệ dây đai thép hộp số CVT khỏi quá nhiệt và trượt số.\n• Lưu ý: Khi tắt máy (0 rpm), hộp số ngủ nên app tự ẩn thành '--'.\n• Bất thường: >= 105°C cần giảm ga/chuyển số L khi leo dốc; >= 115°C nên dừng nghỉ cho nguội dầu số.",
            valueProvider = { t ->
                val isTemp = t?.customPidUnit?.contains("°C", ignoreCase = true) == true
                val raw = t?.customPidValue?.takeUnless { isTemp && (it <= -39.5 || ((t.rpm ?: 0) <= 50 && it <= -35.0)) }
                raw?.let { String.format(Locale.US, "%.0f°C", it) } ?: "--"
            },
            statusProvider = { t ->
                val isTemp = t?.customPidUnit?.contains("°C", ignoreCase = true) == true
                val raw = t?.customPidValue?.takeUnless { isTemp && (it <= -39.5 || ((t.rpm ?: 0) <= 50 && it <= -35.0)) }
                    ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    raw >= 115.0 -> SensorHealthStatus.DANGER
                    raw >= 105.0 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),
        ObdSensorInfo(
            pid = "22005C",
            name = "Nhiệt độ dầu máy ECU",
            tier = SensorPollTier.MEDIUM,
            normalRange = "Chạy ổn định: 80 – 110°C (Cảnh báo >= 120°C)",
            shortExplain = "Nhiệt độ thực tế của dầu nhớt bôi trơn động cơ (công thức A-40°C).",
            deepGuide = "• Ý nghĩa: Dầu máy nóng chậm hơn nước làm mát nhưng giữ nhiệt lâu hơn. Khi dầu đủ ấm (> 70°C), độ bôi trơn đạt tối ưu.\n• Bất thường: >= 120°C là dầu máy đang nóng (leo dốc gắt/tải nặng), >= 130°C là quá nhiệt cần dừng nghỉ và kiểm tra mực nhớt.",
            valueProvider = { t -> t?.oilTempC?.let { String.format(Locale.US, "%.0f°C", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.oilTempC ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    v >= 130.0 -> SensorHealthStatus.DANGER
                    v >= 120.0 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),
        ObdSensorInfo(
            pid = "221144",
            name = "Áp suất gas điều hòa A/C",
            tier = SensorPollTier.MEDIUM,
            normalRange = "Tắt A/C: 400–650 kPa | Bật A/C: 900–1900 kPa",
            shortExplain = "Đo áp suất gas lạnh R134a. Phát hiện sớm thiếu gas hoặc quạt giàn nóng yếu.",
            deepGuide = "• Ý nghĩa: Giám sát hệ thống lạnh mà không cần cắm đồng hồ đo cơ.\n• Bất thường: < 180 kPa là hụt gas nặng/rò rỉ (lốc sẽ tự ngắt bảo vệ); >= 2400 kPa là quá áp (bẩn giàn nóng hoặc quạt làm mát kém).",
            valueProvider = { t -> t?.acPressureKpa?.let { String.format(Locale.US, "%.0f kPa", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.acPressureKpa ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    v < 180.0 || v >= 2400.0 -> SensorHealthStatus.DANGER
                    v < 300.0 || v >= 2100.0 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),
        ObdSensorInfo(
            pid = "013C",
            name = "Nhiệt độ bầu xúc tác khí thải",
            tier = SensorPollTier.MEDIUM,
            normalRange = "Nổ máy bình thường: 300 – 750°C",
            shortExplain = "Nhiệt độ bầu lọc khí thải (Catalytic). Tăng quá 880°C là dấu hiệu đốt dư xăng/bỏ máy.",
            deepGuide = "• Ý nghĩa: Theo dõi hiệu quả đốt cháy và độ thông thoáng của ống xả.\n• Bất thường: >= 880°C dễ làm chảy lõi gốm bầu xúc tác (thường do bỏ máy khiến xăng sống lọt ra ống xả cháy tiếp).",
            valueProvider = { t -> t?.catalystTempC?.let { String.format(Locale.US, "%.0f°C", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.catalystTempC ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    v >= 900.0 -> SensorHealthStatus.DANGER
                    v >= 820.0 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),
        ObdSensorInfo(
            pid = "2211A1",
            name = "Lệnh quạt két nước ECU",
            tier = SensorPollTier.MEDIUM,
            normalRange = "0% khi máy mát | 30–100% khi máy nóng hoặc bật A/C",
            shortExplain = "Mức tốc độ ECU ra lệnh cho quạt két nước quay để giải nhiệt.",
            deepGuide = "• Ý nghĩa: Giúp phát hiện lỗi quạt không quay ngay cả khi nước làm mát đã nóng.\n• Bất thường: Nước làm mát >= 102°C nhưng lệnh quạt vẫn 0% (lỗi cảm biến nhiệt hoặc mạch điều khiển) hoặc lệnh 100% mà nước vẫn tiếp tục tăng (chết mô-tơ quạt / cháy cầu chì quạt).",
            valueProvider = { t -> t?.coolingFanPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.coolingFanPct ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                val ect = t.coolantTempC ?: 0
                if (ect >= 102 && v < 5.0) SensorHealthStatus.DANGER else SensorHealthStatus.OK
            }
        ),
        ObdSensorInfo(
            pid = "2211EA..ED",
            name = "Bỏ máy hiện tại (4 xi-lanh)",
            tier = SensorPollTier.MEDIUM,
            normalRange = "Chuẩn: 0 lần",
            shortExplain = "Đếm trực tiếp số lần đánh lửa hụt trên cả 4 xi-lanh khi đang nổ máy.",
            deepGuide = "• Ý nghĩa: Phát hiện sớm hiện tượng rung giật, yếu máy trước cả khi nổi đèn Check Engine.\n• Bất thường: Tăng liên tục >= 5 lần khi đang chạy → kiểm tra bugi, bô-bin đánh lửa hoặc kim phun.",
            valueProvider = { t -> t?.misfireCylTotal?.let { "$it lần" } ?: "--" },
            statusProvider = { t ->
                val v = t?.misfireCylTotal ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    v >= 5 -> SensorHealthStatus.DANGER
                    v > 0 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        ),
        ObdSensorInfo(
            pid = "010E",
            name = "Góc đánh lửa sớm",
            tier = SensorPollTier.MEDIUM,
            normalRange = "Không tải: +5° đến +18° | Chạy đều: +15° đến +38°",
            shortExplain = "Thời điểm bugi đánh lửa. Tụt âm sâu khi đạp ga là dấu hiệu xăng kém hoặc kích nổ.",
            deepGuide = "• Ý nghĩa: ECU liên tục chỉnh góc đánh lửa sớm để máy bốc và tiết kiệm xăng nhất.\n• Bất thường: Khi đạp ga mà góc đánh lửa tụt về âm (< -5°), có thể động cơ đang bị kích nổ do đổ phải xăng RON thấp/kém chất lượng hoặc muội than buồng đốt dày.",
            valueProvider = { t -> t?.timingAdvanceDeg?.let { String.format(Locale.US, "%+.1f°", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.timingAdvanceDeg ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                val run = (t.rpm ?: 0) > 1200
                if (run && v <= -6.0) SensorHealthStatus.WARN else SensorHealthStatus.OK
            }
        ),
        ObdSensorInfo(
            pid = "0114",
            name = "Cảm biến Oxy trước bầu lọc (B1S1)",
            tier = SensorPollTier.MEDIUM,
            normalRange = "Nổ ấm máy: dao động 0.10 – 0.90 V",
            shortExplain = "Cảm biến đo lượng Oxy khí xả chính để ECU chỉnh tỷ lệ xăng-gió.",
            deepGuide = "• Ý nghĩa: Đây là cảm biến quan trọng nhất quyết định xe có hao xăng hay không.\n• Lưu ý: Lúc tắt máy thường hiện ~1.2–1.3V; khi nổ ấm máy phải dao động lên xuống liên tục giữa 0.1V và 0.9V.\n• Bất thường: Đứng chết dí ở 0.0V hoặc > 1.1V khi máy đã nóng lâu → cảm biến Oxy yếu/đứt dây.",
            valueProvider = { t -> t?.o2B1S1Volts?.let { String.format(Locale.US, "%.2f V", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.o2B1S1Volts ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                val hotRun = (t.rpm ?: 0) > 500 && (t.coolantTempC ?: 0) >= 75
                if (hotRun && (v < 0.03 || v > 1.15)) SensorHealthStatus.WARN else SensorHealthStatus.OK
            }
        ),
        ObdSensorInfo(
            pid = "0115",
            name = "Cảm biến Oxy sau bầu lọc (B1S2)",
            tier = SensorPollTier.MEDIUM,
            normalRange = "Nổ ấm máy: ổn định quanh 0.55 – 0.80 V",
            shortExplain = "Kiểm tra xem bầu xúc tác khí thải có còn lọc sạch khí xả hay đã xuống cấp.",
            deepGuide = "• Ý nghĩa: Nằm phía sau bầu xúc tác. Nếu bầu xúc tác còn tốt, điện áp B1S2 sẽ khá ổn định (ít dao động mạnh như B1S1).\n• Bất thường: Dao động biên độ rộng y hệt B1S1 liên tục → hiệu suất bầu xúc tác đã giảm.",
            valueProvider = { t -> t?.o2B1S2Volts?.let { String.format(Locale.US, "%.2f V", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.o2B1S2Volts ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                val hotRun = (t.rpm ?: 0) > 500 && (t.coolantTempC ?: 0) >= 75
                if (hotRun && (v < 0.03 || v > 1.15)) SensorHealthStatus.WARN else SensorHealthStatus.OK
            }
        ),
        ObdSensorInfo(
            pid = "012F / 0146",
            name = "Mức xăng (%) & Nhiệt ngoài trời",
            tier = SensorPollTier.MEDIUM,
            normalRange = "Xăng > 15% | Nhiệt ngoài trời thực tế",
            shortExplain = "Theo dõi phao xăng để nhắc đổ xăng sớm và đo nhiệt độ môi trường bên ngoài xe.",
            deepGuide = "• Ý nghĩa: Tự động nhắc bạn tìm cây xăng khi mức xăng tụt dưới 15% (và báo khẩn dưới 8%).\n• Nhiệt độ ngoài trời (0146) giúp đối chiếu với nhiệt khí nạp IAT và gợi ý bật sấy kính khi trời lạnh.",
            valueProvider = { t ->
                val f = t?.fuelLevelPct?.let { "Xăng $it%" }
                val a = t?.ambientTempC?.let { "Ngoài ${it}°C" }
                listOfNotNull(f, a).joinToString(" • ").ifBlank { "--" }
            },
            statusProvider = { t ->
                val f = t?.fuelLevelPct
                when {
                    f != null && f <= 8 -> SensorHealthStatus.DANGER
                    f != null && f <= 15 -> SensorHealthStatus.WARN
                    f != null || t?.ambientTempC != null -> SensorHealthStatus.OK
                    else -> SensorHealthStatus.IDLE
                }
            }
        ),

        // ==================== TẦNG 3: CHẬM / KHỞI ĐỘNG (1–5 phút) ====================
        ObdSensorInfo(
            pid = "0133",
            name = "Áp suất khí quyển (Baro)",
            tier = SensorPollTier.SLOW,
            normalRange = "Đồng bằng ~101 kPa | Sơn La (~700m) ~93 kPa",
            shortExplain = "Áp suất không khí môi trường theo độ cao địa lý, đọc giãn cách 3 phút/lần.",
            deepGuide = "• Ý nghĩa: ECU dùng áp suất khí quyển để tự bù lượng xăng khi bạn chạy lên đèo núi cao không khí loãng.\n• Mẹo: Càng lên cao áp suất càng giảm (mỗi 100m giảm ~1.1 kPa).",
            valueProvider = { t -> t?.baroKpa?.let { "$it kPa" } ?: "--" },
            statusProvider = { t -> if (t?.baroKpa != null) SensorHealthStatus.OK else SensorHealthStatus.IDLE }
        ),
        ObdSensorInfo(
            pid = "0131",
            name = "Quãng đường sau lần xóa lỗi",
            tier = SensorPollTier.SLOW,
            normalRange = "Càng lớn càng tốt (chứng tỏ xe chạy ổn định lâu dài)",
            shortExplain = "Số km xe đã đi kể từ lần gần nhất xóa mã lỗi hoặc tháo cọc bình ắc quy.",
            deepGuide = "• Ý nghĩa: Nếu xe không có lỗi nào trong hàng nghìn km chứng tỏ động cơ hoạt động cực kỳ ổn định.\n• Mẹo mua/kiểm tra xe: Nếu thấy con số này bằng 0 hoặc vài chục km dù không tháo bình, nghĩa là xe vừa mới bị xóa lỗi.",
            valueProvider = { t -> t?.distSinceClearKm?.let { "$it km" } ?: "--" },
            statusProvider = { t -> if (t?.distSinceClearKm != null) SensorHealthStatus.OK else SensorHealthStatus.IDLE }
        ),
        ObdSensorInfo(
            pid = "0130",
            name = "Số lần làm nóng sau xóa lỗi",
            tier = SensorPollTier.SLOW,
            normalRange = "Tăng +1 sau mỗi chuyến đi máy đủ ấm",
            shortExplain = "Đếm số chu kỳ khởi động máy nguội lên nóng kể từ lần xóa lỗi gần nhất.",
            deepGuide = "• Ý nghĩa: Kết hợp với mã 0131 để xác nhận ECU đã hoàn tất đủ chu kỳ tự kiểm tra khí thải và cảm biến.",
            valueProvider = { t -> t?.warmupsSinceClear?.let { "$it lần" } ?: "--" },
            statusProvider = { t -> if (t?.warmupsSinceClear != null) SensorHealthStatus.OK else SensorHealthStatus.IDLE }
        ),
        ObdSensorInfo(
            pid = "012E",
            name = "Lệnh van hồi hơi xăng (EVAP)",
            tier = SensorPollTier.SLOW,
            normalRange = "0% khi mới nổ/tắt máy | 10–60% khi chạy đều ấm máy",
            shortExplain = "Điều khiển van thu hồi hơi xăng từ bình nhiên liệu vào đốt lại cho đỡ hao & không hôi xăng.",
            deepGuide = "• Ý nghĩa: Giúp tiết kiệm xăng và ngăn mùi xăng sống quanh xe.\n• Bất thường: Nếu xe có mùi xăng sống hoặc khó nổ sau khi vừa đổ đầy bình, có thể van EVAP bị kẹt mở.",
            valueProvider = { t -> t?.evapPurgePct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--" },
            statusProvider = { t -> if (t?.evapPurgePct != null) SensorHealthStatus.OK else SensorHealthStatus.IDLE }
        ),
        ObdSensorInfo(
            pid = "2211A6",
            name = "Cảm biến gõ máy (Knock)",
            tier = SensorPollTier.SLOW,
            normalRange = "Không tải / chạy êm: 0.0 – 1.5 V",
            shortExplain = "Phát hiện tiếng gõ kích nổ bên trong xi-lanh để bảo vệ pít-tông.",
            deepGuide = "• Ý nghĩa: Cảm biến gắn trên thân máy để nghe rung động kích nổ bất thường.\n• Bất thường: Tăng vọt liên tục kèm góc đánh lửa tụt sâu → nên đổi cây xăng uy tín (xăng RON 95 sạch).",
            valueProvider = { t -> t?.knockVolts?.let { String.format(Locale.US, "%.2f V", it) } ?: "--" },
            statusProvider = { t ->
                val v = t?.knockVolts ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                if (v >= 3.5) SensorHealthStatus.WARN else SensorHealthStatus.OK
            }
        ),
        ObdSensorInfo(
            pid = "221201..04",
            name = "Lịch sử bỏ máy 4 xi-lanh",
            tier = SensorPollTier.SLOW,
            normalRange = "Chuẩn: 0 lần",
            shortExplain = "Tổng số lần bỏ máy được ECU lưu trong lịch sử, đọc 1 lần lúc khởi động & mỗi 5 phút.",
            deepGuide = "• Ý nghĩa: Ngay cả khi hiện tại máy đang êm, lịch sử này cho biết các chuyến trước có bị đánh lửa hụt không.\n• Bất thường: >= 10 lần → nên kiểm tra bugi, bô-bin ở kỳ bảo dưỡng gần nhất.",
            valueProvider = { t -> t?.misfireHistoryTotal?.let { "$it lần" } ?: "--" },
            statusProvider = { t ->
                val v = t?.misfireHistoryTotal ?: return@ObdSensorInfo SensorHealthStatus.IDLE
                when {
                    v >= 20 -> SensorHealthStatus.DANGER
                    v > 0 -> SensorHealthStatus.WARN
                    else -> SensorHealthStatus.OK
                }
            }
        )
    )

    val diagnosticGuides: List<ObdDiagnosticGuide> = listOf(
        ObdDiagnosticGuide(
            id = "fuel_trim",
            icon = "⚗️",
            title = "Cách đọc Hòa khí STFT & LTFT (đoán sớm bệnh xăng-gió)",
            subtitle = "Phân biệt dư xăng, thiếu xăng, hở cổ hút và lọc gió bẩn",
            body = "• STFT (ngắn hạn, 0106) là mức ECU chỉnh xăng tức thời từng giây; LTFT (dài hạn, 0107) là mức ECU nhớ lâu dài.\n" +
                "• Ngưỡng đẹp: Cả hai dao động trong khoảng -8% đến +8% (tổng STFT + LTFT trong ±10%) là máy đốt chuẩn, tiết kiệm xăng.\n" +
                "• Nếu LTFT dương cao (> +12%): Máy đang bị thiếu xăng / dư gió → kiểm tra hở ống chân không cổ hút, lọc xăng nghẹt, bơm xăng yếu hoặc kim phun bẩn.\n" +
                "• Nếu LTFT âm sâu (< -12%): Máy đang bị dư xăng / thiếu gió → kiểm tra lọc gió động cơ bị bí bẩn, cảm biến MAF bẩn hoặc kim phun bị đái.\n" +
                "• Mẹo hỏi trợ lý: Nói \"hòa khí xe thế nào\" hoặc \"STFT LTFT là gì\"."
        ),
        ObdDiagnosticGuide(
            id = "maf_throttle",
            icon = "🌬️",
            title = "Nhận biết sớm Lọc gió, Họng ga & Cảm biến MAF bẩn",
            subtitle = "Đối chiếu MAF (0110), MAP (010B) và Bướm ga TPS (0111)",
            body = "• Khi nổ không tải ấm máy (700–900 rpm, tắt A/C): MAF chuẩn của Fadil 1.4L khoảng 1.8 – 3.8 g/s; MAP khoảng 28 – 42 kPa; Bướm ga TPS khoảng 12 – 22%.\n" +
                "• Dấu hiệu bẩn họng ga: Không tải vòng tua chập chờn, thả ga vòng tua tụt chậm, xe hơi giật nhẹ lúc rà phanh tốc độ thấp.\n" +
                "• Dấu hiệu bẩn lọc gió / MAF: Xe lì hơn khi vượt, tiêu hao L/100km tăng, LTFT lệch âm sâu.\n" +
                "• Khuyến nghị: Xịt/thay lọc gió động cơ mỗi 10.000 km; vệ sinh họng ga và cảm biến MAF (bằng chai xịt chuyên dụng) mỗi 20.000 km."
        ),
        ObdDiagnosticGuide(
            id = "o2_catalyst",
            icon = "🔥",
            title = "Đọc cặp Cảm biến Oxy (S1/S2) & Bầu xúc tác (013C)",
            subtitle = "Kiểm tra hệ thống khí thải và phát hiện bầu xúc tác yếu",
            body = "• Oxy B1S1 (0114, trước bầu xúc tác): Khi máy nóng phải dao động liên tục lên xuống 0.1V – 0.9V (báo ECU chỉnh xăng liên tục).\n" +
                "• Oxy B1S2 (0115, sau bầu xúc tác): Khi bầu xúc tác còn tốt, S2 đứng tương đối êm quanh 0.5V – 0.8V. Nếu S2 dao động mạnh y hệt S1 thì bầu xúc tác đã giảm hiệu quả (dễ báo lỗi P0420).\n" +
                "• Nhiệt độ bầu xúc tác (013C): Nổ máy ấm thường 350 – 750°C. Nếu vọt >= 850°C kèm bỏ máy là dấu hiệu xăng sống lọt ra ống xả, cần giảm ga kiểm tra bugi/bô-bin ngay."
        ),
        ObdDiagnosticGuide(
            id = "battery_charging",
            icon = "🔋",
            title = "Hiểu đúng Điện áp Ắc quy, Sạc thông minh RVC & Nấc phụ kiện",
            subtitle = "Tại sao nổ máy về 12.4V vẫn khỏe & đọc thẳng CAN[203] ở nấc ACC?",
            body = "• Nấc phụ kiện / Khóa ON (0 rpm): App ưu tiên đọc trực tiếp điện áp thật từ hộp Canbus/OXPRO (CAN[203]) để khớp chính xác từng 0.1V với đồng hồ xe; nếu không có Canbus mới dùng chế độ tự bù +1.0V cho sụt áp cổng OBD2.\n" +
                "• Lúc đề nổ máy: Bình DIN45 + màn OXPRO + cam 360 sụt thoáng về 8.8–9.6V rồi bật lên 14.5V là hoàn toàn bình thường. App chỉ nhắc kiểm tra bình khi tụt sâu dưới 8.6V.\n" +
                "• Cơ chế sạc thông minh RVC (GM/Fadil): Mới nổ máy sạc 14.2–14.6V để bù dòng đề; chạy một lúc bình no, ít tải điện thì ECU tự hạ về 12.4–12.9V để tiết kiệm xăng — hoàn toàn bình thường! Mẹo thử 5 giây: bật đèn pha + A/C, nếu áp vọt lên ~14V là máy phát khỏe 100%.\n" +
                "• Cảnh báo thật: Đang nổ máy mà tụt dưới 12.2V kéo dài (kể cả khi bật đèn/A/C) hoặc vọt trên 15.0V mới cần kiểm tra máy phát/tiết chế."
        ),
        ObdDiagnosticGuide(
            id = "mountain_cooling",
            icon = "⛰️",
            title = "Theo dõi Nhiệt nước, Dầu máy, Dầu CVT & Quạt két khi leo đèo",
            subtitle = "Bộ 4 chỉ số sống còn cho đường đèo dốc Sơn La",
            body = "• Nước làm mát (0105): Chuẩn 85–98°C. Quạt két nước (2211A1) sẽ tự tăng tốc khi nước lên ~96–100°C hoặc khi bật A/C. Nếu nước >= 102°C mà quạt vẫn 0% là bất thường rơ-le/quạt!\n" +
                "• Dầu máy ECU (22005C): Ấm chậm hơn nước nhưng giữ nhiệt lâu hơn (chuẩn 80–110°C, cảnh báo >= 120°C).\n" +
                "• Dầu hộp số CVT (221940): Chuẩn 60–95°C. Khi leo đèo dốc dài thấy tải > 85% và dầu CVT >= 105°C, hãy chuyển cần số về L (hoặc chạy dịu ga, tắt tạm A/C) để hạ nhiệt.\n" +
                "• Đổ đèo dài: Gạt sang số L hãm máy, không rà phanh liên tục và tuyệt đối không về số N thả trôi."
        ),
        ObdDiagnosticGuide(
            id = "misfire_knock",
            icon = "⚡",
            title = "Phân biệt Bỏ máy (Misfire) & Gõ máy (Knock)",
            subtitle = "Đoán nhanh bệnh bugi, bô-bin hay đổ phải xăng kém chất lượng",
            body = "• Bỏ máy 4 xi-lanh (2211EA..ED hiện tại & 221201..04 lịch sử): Chuẩn luôn bằng 0. Nếu 1 xi-lanh nhảy số liên tục kèm xe rung giật là dấu hiệu bugi mòn, hỏng bô-bin hoặc nghẹt kim phun ở đúng máy đó.\n" +
                "• Cảm biến gõ máy Knock (2211A6) & Góc đánh lửa (010E): Khi đổ phải xăng kém/RON 92 đi leo dốc, động cơ dễ kích nổ nhẹ → Knock tăng và ECU tự lùi góc đánh lửa để bảo vệ pít-tông.\n" +
                "• Khuyến nghị: Fadil tỷ số nén cao, luôn ưu tiên xăng RON 95-III chuẩn và kiểm tra/thay bugi định kỳ mỗi 40.000 km."
        ),
        ObdDiagnosticGuide(
            id = "fuel_ve_range",
            icon = "⛽",
            title = "Cách App tính Xăng L/100km, Số km còn đi được & Hiệu chỉnh VE",
            subtitle = "Vì sao càng ghi sổ đổ xăng app tính càng chính xác",
            body = "• Tiêu hao tức thời & trung bình chuyến: Tính theo thuật toán Speed-Density (dung tích 1.4L Fadil, áp suất MAP, nhiệt khí nạp IAT, vòng tua RPM).\n" +
                "• Số km còn đi được (Tầm chạy): Lấy Mức xăng OBD2 (012F) × 32 lít (bình chuẩn Fadil) chia cho L/100km trung bình (hoặc mức chuẩn 6.8 L/100km khi mới xuất phát).\n" +
                "• Giá xăng & tự hiệu chỉnh VE: Mặc định giá offline 21.500 đ/lít. Mỗi lần bạn vào Sổ xăng & VE bấm \"Ghi đổ xăng\" (nhập tiền + số lít thực đổ), app tự cập nhật đơn giá mới nhất và sau >= 2 lần đổ sẽ tự hiệu chỉnh hệ số VE để L/100km khớp sát thực tế xe bạn."
        ),
        ObdDiagnosticGuide(
            id = "since_clear_evap",
            icon = "🔍",
            title = "Dùng mã 0131, 0130 & Van EVAP (012E) kiểm tra xe sau sửa",
            subtitle = "Kiểm tra độ ổn định dài hạn và hệ thống hồi hơi xăng",
            body = "• Quãng đường sau xóa lỗi (0131) & Số lần làm nóng (0130): Cho biết xe đã chạy ổn định bao nhiêu km và bao nhiêu chu kỳ máy nóng kể từ lần xóa lỗi/tháo cọc bình gần nhất. Con số càng lớn chứng tỏ xe càng ổn định.\n" +
                "• Mẹo đi gara / xem xe cũ: Nếu xe không tháo bình mà 0131 chỉ báo vài chục km, nghĩa là lỗi vừa mới được xóa gần đây.\n" +
                "• Van hồi hơi xăng EVAP (012E): Lúc mới nổ = 0%, khi chạy đều ấm máy mở 10–60% để hút hơi xăng từ bình vào đốt lại giúp tiết kiệm nhiên liệu và không có mùi xăng sống."
        ),
        ObdDiagnosticGuide(
            id = "auto_alerts_map",
            icon = "🔔",
            title = "Tổng hợp 17 Cảnh báo & Chẩn đoán tự động từ OBD2",
            subtitle = "Những tình huống app tự phát hiện và nhắc bằng giọng nói",
            body = "• Nhiệt độ sống còn: Nước làm mát (>=100°C / >=108°C), Dầu hộp số CVT (>=105°C / >=115°C), Dầu máy ECU 22005C (>=120°C / >=130°C), Quạt két nước 0% khi nước >=102°C, Van hằng nhiệt kẹt mở (chạy >=10 phút mà nước vẫn <=65°C).\n" +
                "• Điện & Năng lượng: Sụt áp đề yếu (<8.6V), Sạc yếu RVC (<12.2V sau 12s ổn định), Quá áp (>15.0V), Sắp hết xăng (<=15% và <=8% kèm gợi ý tìm cây xăng).\n" +
                "• Động cơ & Khí thải: Bỏ máy 4 xi-lanh trực tiếp (>=5 lần) & lịch sử (>=10 lần), Gõ máy Knock (>=3.5V) & Đánh lửa trễ (<=-6°), Hở cổ hút MAP (>=54 kPa không tải), Lỗi MAF (0 g/s), Họng ga bẩn (TPS >=26% không tải), Hòa khí STFT/LTFT lệch chuẩn, Oxy S1 lỗi & Oxy S2 dao động mạnh (bầu xúc tác yếu), Bầu xúc tác quá nóng (>=880°C), Van EVAP kẹt đóng & Gas A/C thiếu/quá áp.\n" +
                "• Vận hành: Kéo tua cao khi máy còn nguội, Đổ đèo dài nhắc về số L, Cooldown giải nhiệt sau leo dốc, Chống buồn ngủ đường dài."
        ),
        ObdDiagnosticGuide(
            id = "oxpro_canbus_scan",
            icon = "🔌",
            title = "Hướng dẫn Quét sâu Canbus / MCU trên đầu OXPRO X360",
            subtitle = "Quét toàn diện 6 module ở Tab 1 Kết nối & tự động đọc Điện áp + Đèn pha",
            body = "• Tín hiệu đã tích hợp sẵn từ OXPRO X360: Điện áp ắc quy thật (CAN[203]) dùng chuẩn ở nấc ACC, Trạng thái bật/tắt đèn pha ILL (MAIN[4]) giúp nhắc đèn buổi tối chính xác tuyệt đối, Cửa xe, Góc vô lăng & Loa MCU.\n" +
                "• Cách quét từng bước: Vào Cài đặt → Tab 1 Kết nối → mục Canbus/MCU OXPRO → bấm Quét từng bước Canbus / MCU OXPRO.\n" +
                "• Không đếm giây, không loạn mã: App tự học nền 2 giây để lọc sạch nhiễu tự nhảy (CAN[203], MAIN[41], gói nhịp tim 0x7D) và tách riêng từng khung lệnh 0x2E của hộp GM-RZ-09.\n" +
                "• App hướng dẫn chi tiết từng thao tác (dây an toàn, phanh tay, số R, vô lăng...): bắt được tín hiệu là tự thông báo và chuyển bước; thử không có thì tự bấm Chuyển bước!\n" +
                "• Ngoài ra có nút Đọc bảng tên mã gốc từ com.syu.canbus ngay dưới đó để trích xuất thẳng tên tiếng Anh chuẩn của hộp GM-RZ-09 trên ROM đầu OXPRO mà không cần đoán."
        )
    )

    /**
     * Tóm tắt ĐẦY ĐỦ tất cả 27 thông số OBD2 sống (chỉ gồm các mã đang có dữ liệu hợp lệ)
     * để bơm trực tiếp vào Gemini API, Groq API và Gemini Live Voice khi chủ xe hỏi đáp.
     */
    fun buildFullAiTelemetrySummary(telemetry: TelemetryData?, tripStats: TripStats? = null): String {
        if (telemetry == null) return ""
        val parts = mutableListOf<String>()
        telemetry.coolantTempC?.let { parts.add("Nước mát(0105):${it}°C") }
        telemetry.voltageV?.takeIf { it > 4.0 }?.let { parts.add(String.format(Locale.US, "Điện áp:%.1fV", it)) }
        telemetry.rpm?.let { parts.add("RPM(010C):$it") }
        telemetry.speedKmh?.let { parts.add("Tốc độ(010D):${it}km/h") }
        telemetry.engineLoadPct?.let { parts.add(String.format(Locale.US, "Tải(0104):%.0f%%", it)) }
        telemetry.throttlePct?.let { parts.add(String.format(Locale.US, "Bướm ga(0111):%.0f%%", it)) }
        telemetry.intakeTempC?.let { parts.add("Khí nạp IAT(010F):${it}°C") }
        telemetry.mapKpa?.let { parts.add("MAP(010B):${it}kPa") }
        telemetry.mafGramsPerSec?.let { parts.add(String.format(Locale.US, "MAF(0110):%.2fg/s", it)) }
        telemetry.stftPct?.let { parts.add(String.format(Locale.US, "STFT(0106):%+.1f%%", it)) }
        telemetry.ltftPct?.let { parts.add(String.format(Locale.US, "LTFT(0107):%+.1f%%", it)) }

        val isTempCustom = telemetry.customPidUnit.contains("°C", ignoreCase = true) || telemetry.customPidUnit.equals("C", ignoreCase = true)
        val safeCvt = telemetry.customPidValue?.takeUnless { isTempCustom && (it <= -39.5 || ((telemetry.rpm ?: 0) <= 50 && it <= -35.0)) }
        if (safeCvt != null && telemetry.customPidLabel.isNotBlank()) {
            parts.add(String.format(Locale.US, "%s:%.0f%s", telemetry.customPidLabel, safeCvt, telemetry.customPidUnit))
        }
        telemetry.oilTempC?.let { parts.add(String.format(Locale.US, "Dầu máy(22005C):%.0f°C", it)) }
        telemetry.acPressureKpa?.let { parts.add(String.format(Locale.US, "Gas A/C(221144):%.0fkPa", it)) }
        telemetry.coolingFanPct?.let { parts.add(String.format(Locale.US, "Quạt két(2211A1):%.0f%%", it)) }
        telemetry.catalystTempC?.let { parts.add(String.format(Locale.US, "Bầu xúc tác(013C):%.0f°C", it)) }
        telemetry.misfireCylTotal?.let { parts.add("Bỏ máy hiện tại(2211EA-ED):${it} lần") }
        telemetry.misfireHistoryTotal?.let { parts.add("Lịch sử bỏ máy(221201-04):${it} lần") }
        telemetry.timingAdvanceDeg?.let { parts.add(String.format(Locale.US, "Đánh lửa(010E):%.1f°", it)) }
        telemetry.o2B1S1Volts?.let { parts.add(String.format(Locale.US, "Oxy S1(0114):%.2fV", it)) }
        telemetry.o2B1S2Volts?.let { parts.add(String.format(Locale.US, "Oxy S2(0115):%.2fV", it)) }

        val tripAvgL100 = if (tripStats != null && tripStats.distanceKm >= 0.3 && tripStats.tripFuelLiters > 0.01) {
            (tripStats.tripFuelLiters / tripStats.distanceKm) * 100.0
        } else null
        telemetry.instantFuelLPer100Km?.takeIf { it > 0.3 && it < 50.0 }?.let {
            parts.add(String.format(Locale.US, "Xăng tức thời:%.1fL/100km", it))
        } ?: telemetry.instantFuelLPerHour?.takeIf { it > 0.05 }?.let {
            parts.add(String.format(Locale.US, "Xăng không tải:%.1fL/h", it))
        }
        tripAvgL100?.let { parts.add(String.format(Locale.US, "Xăng TB chuyến:%.1fL/100km", it)) }
        telemetry.fuelLevelPct?.let { pct ->
            val avgForRange = tripAvgL100?.coerceIn(4.5, 14.0) ?: 6.8
            val estKm = ((pct / 100.0) * 32.0 / avgForRange * 100.0).roundToInt().coerceAtLeast(0)
            parts.add("Xăng còn(012F):$pct% (~${estKm}km)")
        }
        telemetry.ambientTempC?.let { parts.add("Nhiệt ngoài(0146):${it}°C") }
        telemetry.baroKpa?.let { parts.add("Baro(0133):${it}kPa") }
        telemetry.distSinceClearKm?.let { parts.add("Sau xóa lỗi(0131):${it}km") }
        telemetry.warmupsSinceClear?.let { parts.add("Làm nóng(0130):${it} lần") }
        telemetry.evapPurgePct?.let { parts.add(String.format(Locale.US, "EVAP(012E):%.0f%%", it)) }
        telemetry.knockVolts?.let { parts.add(String.format(Locale.US, "Knock(2211A6):%.2fV", it)) }
        FytSyuCanbusBridge.getFreshBatteryVolt()?.let { parts.add(String.format(Locale.US, "Áp_OXPRO(CAN203):%.1fV", it)) }
        FytSyuCanbusBridge.getFreshHeadlightsOn()?.let { parts.add("Đèn_xe(MAIN4):${if (it) "ĐANG BẬT" else "Đang tắt"}") }
        if (FytSyuCanbusBridge.hasDoorUpdate) {
            val dStr = if (FytSyuCanbusBridge.anyDoorOpen == true) "MỞ(${FytSyuCanbusBridge.buildOpenDoorsSummary()})" else "Đóng kín"
            parts.add("Cửa_xe(CAN):$dStr")
        }
        return parts.joinToString(" | ")
    }

    /**
     * Hỏi đáp giọng nói OFFLINE (0ms) cho TOÀN BỘ 27 cảm biến + tầm chạy + xăng trung bình + giải thích.
     */
    fun tryAnswerSensorQuestion(
        norm: String,
        telemetry: TelemetryData?,
        driver: String,
        tripStats: TripStats? = null
    ): String? {
        fun has(vararg keys: String): Boolean = keys.any { norm.contains(it) }
        val wantsExplain = has("la gi", "y nghia", "giai thich", "tac dung", "de lam gi", "the nao", "bao nhieu", "kiem tra", "doc", "binh thuong", "co sao", "on khong", "hien tai", "dang")
        if (!wantsExplain) return null

        // 0A. Hỏi trạng thái đèn xe thật từ OXPRO Canbus MAIN[4]
        if (has("den pha", "den xe", "den cos", "den cot", "quen tat den", "bat den chua", "den dang bat", "den tat chua")) {
            return when (FytSyuCanbusBridge.getFreshHeadlightsOn()) {
                true -> "Đèn xe hiện đang bật $driver nhé! Khi trời tối hoặc mưa app đã biết đèn bật nên sẽ không nhắc lại nữa, còn lúc tắt máy quên tắt đèn em sẽ nhắc ngay ạ."
                false -> "Đèn xe hiện đang tắt $driver ạ."
                null -> "Hiện tại đầu OXPRO chưa gửi tín hiệu đèn MAIN 4 nên $driver nhìn giúp em biểu tượng đèn trên bảng đồng hồ taplo nhé."
            }
        }

        // 0B. Hỏi trạng thái cửa xe từ OXPRO Canbus
        if (has("cua xe", "dong cua", "cua dong", "cua mo", "cua chua dong")) {
            return when {
                !FytSyuCanbusBridge.isConnected -> "Hiện chưa kết nối được Canbus OXPRO để kiểm tra cửa, $driver nhìn giúp em đèn báo cửa trên đồng hồ taplo nhé."
                !FytSyuCanbusBridge.hasDoorUpdate || FytSyuCanbusBridge.anyDoorOpen != true -> "Tất cả các cửa xe đang đóng kín rồi $driver nhé!"
                else -> "Cảnh báo! ${FytSyuCanbusBridge.buildOpenDoorsSummary()} đang mở kìa $driver, mình kiểm tra đóng chặt lại nhé!"
            }
        }

        // 0C. Hỏi về hộp Canbus trên xe
        if (has("hop canbus", "canbus xe", "gm rz", "canbox")) {
            val vOx = FytSyuCanbusBridge.getFreshBatteryVolt()?.let { String.format(Locale.US, "%.1f", it).replace(".", " phẩy ") + " vôn" } ?: "chưa đọc được"
            val ill = when (FytSyuCanbusBridge.getFreshHeadlightsOn()) { true -> "đang bật"; false -> "đang tắt"; null -> "chưa rõ" }
            return "Xe mình đang kết nối hộp Canbus OXPRO (dòng GM R Z 09): hiện đọc trực tiếp điện áp $vOx, đèn xe $ill và trạng thái đóng mở cửa. Nếu muốn xem toàn bộ bảng tên mã gốc hoặc quét từng bước, $driver vào Cài đặt, Tab 1 Kết nối nhé!"
        }

        // 0. Giải thích sạc thông minh RVC 12.4V–12.9V trên VinFast Fadil
        if (has("rvc", "sac thong minh", "12 phay 4", "12 4", "ve 12 von", "xuong 12 von", "dien ap ha", "tut ve 12")) {
            val vNow = telemetry?.voltageV?.let { String.format(Locale.US, "%.1f", it).replace(".", " phẩy ") + " vôn" } ?: "chưa có số liệu"
            return "Điện áp hiện tại là $vNow. Trên VinFast Fadil có cơ chế sạc thông minh RVC: mới nổ máy sạc 14 phẩy 2 đến 14 phẩy 6 vôn, chạy một lúc bình no thì ECU tự hạ về 12 phẩy 4 đến 12 phẩy 9 vôn để tiết kiệm xăng — hoàn toàn bình thường $driver ạ! Muốn thử chắc chắn chỉ cần bật đèn pha và điều hòa, thấy áp nhảy lên quanh 14 vôn là máy phát khỏe 100 phần trăm nhé."
        }

        // 1. Tầm chạy còn lại / Xăng còn đi được bao nhiêu km / Xăng trung bình
        if (has("con di duoc", "di duoc bao nhieu km", "di duoc may cay", "tam chay", "xang con bao nhieu", "muc xang")) {
            val pct = telemetry?.fuelLevelPct
            val tripAvg = if (tripStats != null && tripStats.distanceKm >= 0.3 && tripStats.tripFuelLiters > 0.01) {
                (tripStats.tripFuelLiters / tripStats.distanceKm) * 100.0
            } else null
            return if (pct != null) {
                val avgUse = tripAvg?.coerceIn(4.5, 14.0) ?: 6.8
                val estKm = ((pct / 100.0) * 32.0 / avgUse * 100.0).roundToInt().coerceAtLeast(0)
                val lit = String.format(Locale.US, "%.1f", (pct / 100.0) * 32.0).replace(".", " phẩy ")
                val avgTxt = if (tripAvg != null) {
                    " (tính theo mức trung bình chuyến ${String.format(Locale.US, "%.1f", tripAvg).replace(".", " phẩy ")} lít trên 100 cây)"
                } else " (ước tính theo mức chuẩn 6 phẩy 8 lít trên 100 cây)"
                "Bình xăng hiện còn $pct phần trăm, khoảng $lit lít, ước tính đi được tầm $estKm ki-lô-mét nữa $driver ạ$avgTxt."
            } else {
                "Hiện chưa đọc được mức xăng từ cổng OBD2 mã 012F. Khi cắm Vgate và bật khóa điện, em sẽ tự tính số ki-lô-mét còn đi được theo bình 32 lít cho $driver nhé."
            }
        }
        if (has("xang trung binh", "tieu hao trung binh", "an bao nhieu xang", "tieu thu xang", "may lit mot tram")) {
            val inst = telemetry?.instantFuelLPer100Km
            val lph = telemetry?.instantFuelLPerHour
            val tripAvg = if (tripStats != null && tripStats.distanceKm >= 0.3 && tripStats.tripFuelLiters > 0.01) {
                (tripStats.tripFuelLiters / tripStats.distanceKm) * 100.0
            } else null
            val parts = mutableListOf<String>()
            tripAvg?.let { parts.add("trung bình chuyến này khoảng ${String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")} lít trên 100 cây") }
            inst?.takeIf { it > 0.3 && it < 50.0 }?.let {
                parts.add("tức thời đang ${String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")} lít trên 100 cây")
            } ?: lph?.takeIf { it > 0.05 }?.let {
                parts.add("nổ không tải đang ăn ${String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")} lít một giờ")
            }
            return if (parts.isNotEmpty()) {
                "Mức tiêu thụ xăng hiện tại: ${parts.joinToString(", ")}. $driver cứ ghi sổ đổ xăng 2 lần là app tự hiệu chỉnh hệ số VE cho khớp sát thực tế luôn ạ."
            } else {
                "Xe mới xuất phát hoặc chưa có dữ liệu OBD2 đủ 300 mét nên chưa tính được mức trung bình chuyến $driver ạ."
            }
        }

        // 2. Bầu xúc tác (013C)
        if (has("bau xuc tac", "xuc tac", "catalyst", "013c")) {
            val s = allSensors.firstOrNull { it.pid == "013C" }
            val v = telemetry?.catalystTempC
            val liveTxt = if (v != null) "hiện đang ${v.roundToInt()} độ C (${s?.statusProvider?.invoke(telemetry)?.badge ?: ""})" else "hiện chưa có số liệu sống"
            return "Bầu xúc tác khí thải mã 013C $liveTxt. Chuẩn khi máy ấm từ 350 đến 750 độ, tác dụng đốt sạch khí độc trước khi ra ống xả. Nếu lên trên 850 độ cần kiểm tra bỏ máy hoặc dư xăng sớm $driver nhé."
        }

        // 3. Quạt két nước (2211A1)
        if (has("quat ket nuoc", "quat lam mat", "quat giai nhiet", "2211a1")) {
            val v = telemetry?.coolingFanPct
            val liveTxt = if (v != null) "đang chạy ở mức ${v.roundToInt()} phần trăm" else "hiện chưa đọc được dữ liệu"
            return "Lệnh quạt két nước mã 2211A1 $liveTxt. Khi máy nguội và tắt điều hòa quạt sẽ bằng 0 phần trăm; khi bật A/C hoặc nước mát lên quanh 96 đến 100 độ quạt sẽ tự tăng tốc để giải nhiệt cho máy ạ."
        }

        // 4. Bỏ máy 4 xi-lanh (2211EA..ED & 221201..04)
        if (has("bo may", "misfire", "bo lua", "4 xi lanh", "xi lanh", "2211ea", "221201")) {
            val now = telemetry?.misfireCylTotal
            val hist = telemetry?.misfireHistoryTotal
            val livePart = when {
                now != null && hist != null -> "hiện tại ghi nhận $now lần, lịch sử lưu $hist lần"
                now != null -> "hiện tại ghi nhận $now lần"
                hist != null -> "lịch sử lưu $hist lần"
                else -> "hiện chưa có số liệu sống từ Vgate"
            }
            val advice = if ((now ?: 0) > 0 || (hist ?: 0) >= 10) {
                " Có dấu hiệu bỏ lửa, $driver nên kiểm tra bugi và bô-bin sớm nhé."
            } else {
                " Chuẩn bằng 0 là cả 4 xi-lanh đánh lửa đều và máy rất êm ạ."
            }
            return "Theo dõi bỏ máy 4 xi-lanh $livePart.$advice"
        }

        // 5. Lưu lượng khí nạp MAF (0110)
        if (has("maf", "luu luong khi nap", "cam bien gio", "0110")) {
            val v = telemetry?.mafGramsPerSec
            val liveTxt = if (v != null) "đang đo được ${String.format(Locale.US, "%.2f", v).replace(".", " phẩy ")} gam trên giây" else "chưa có số liệu sống"
            return "Cảm biến lưu lượng khí nạp MAF mã 0110 $liveTxt. Nó đo lượng gió đi qua lọc gió vào máy; nổ không tải ấm máy của Fadil chuẩn từ 1 phẩy 8 đến 3 phẩy 8 gam trên giây. MAF lệch hoặc lọc gió bẩn sẽ làm xe ì và hao xăng ạ."
        }

        // 6. Áp suất cổ hút MAP (010B)
        if (has("map", "ap suat co hut", "co hut", "010b") && !has("vietmap", "google map", "mo map")) {
            val v = telemetry?.mapKpa
            val liveTxt = if (v != null) "hiện đang $v kPa" else "chưa có số liệu sống"
            return "Áp suất cổ hút MAP mã 010B $liveTxt. Khi nổ không tải chuẩn từ 28 đến 42 kPa, còn lúc tắt máy sẽ bằng áp suất khí quyển quanh 93 kPa ở Sơn La. Nếu đang nổ êm mà MAP vượt 52 kPa có thể bị hở ống chân không hoặc bẩn họng ga ạ."
        }

        // 7. Hòa khí STFT / LTFT (0106 / 0107)
        if (has("stft", "ltft", "hoa khi", "fuel trim", "0106", "0107")) {
            val st = telemetry?.stftPct
            val lt = telemetry?.ltftPct
            val liveTxt = if (st != null || lt != null) {
                val stS = st?.let { String.format(Locale.US, "%+.1f%%", it).replace(".", " phẩy ") } ?: "chưa có"
                val ltS = lt?.let { String.format(Locale.US, "%+.1f%%", it).replace(".", " phẩy ") } ?: "chưa có"
                "hiện ngắn hạn STFT là $stS, dài hạn LTFT là $ltS"
            } else "hiện chưa có số liệu sống"
            return "Hòa khí xăng gió $liveTxt. Chuẩn đẹp nằm trong khoảng âm 8 đến dương 8 phần trăm. Dương cao là máy thiếu xăng hoặc hở gió, âm sâu là dư xăng hoặc lọc gió bẩn $driver nhé."
        }

        // 8. Cảm biến Oxy B1S1 / B1S2 (0114 / 0115)
        if (has("cam bien oxy", "oxy", "o2", "b1s1", "b1s2", "0114", "0115")) {
            val s1 = telemetry?.o2B1S1Volts
            val s2 = telemetry?.o2B1S2Volts
            val liveTxt = if (s1 != null || s2 != null) {
                val s1t = s1?.let { String.format(Locale.US, "%.2f", it).replace(".", " phẩy ") + " vôn" } ?: "chưa có"
                val s2t = s2?.let { String.format(Locale.US, "%.2f", it).replace(".", " phẩy ") + " vôn" } ?: "chưa có"
                "hiện S1 trước bầu xúc tác là $s1t, S2 sau bầu xúc tác là $s2t"
            } else "hiện chưa có số liệu sống"
            return "Cặp cảm biến Oxy $liveTxt. S1 phải dao động liên tục từ 0 phẩy 1 đến 0 phẩy 9 vôn để ECU cân xăng, còn S2 đứng êm quanh 0 phẩy 5 đến 0 phẩy 8 vôn chứng tỏ bầu xúc tác lọc khí thải còn rất tốt ạ."
        }

        // 9. Góc đánh lửa sớm (010E)
        if (has("danh lua", "goc danh lua", "timing", "010e")) {
            val v = telemetry?.timingAdvanceDeg
            val liveTxt = if (v != null) "hiện đang ${String.format(Locale.US, "%.1f", v).replace(".", " phẩy ")} độ" else "chưa có số liệu sống"
            return "Góc đánh lửa sớm mã 010E $liveTxt. Nổ không tải thường quanh 5 đến 15 độ, chạy đều lên 15 đến 35 độ. Nếu tụt âm sâu khi đạp ga là ECU đang tự lùi lửa để chống kích nổ do xăng kém ạ."
        }

        // 10. Van hồi hơi xăng EVAP (012E)
        if (has("evap", "hoi xang", "van hoi", "012e")) {
            val v = telemetry?.evapPurgePct
            val liveTxt = if (v != null) "đang mở ${v.roundToInt()} phần trăm" else "chưa có số liệu sống"
            return "Van hồi hơi xăng EVAP mã 012E $liveTxt. Van này hút hơi xăng từ bình vào đốt lại cho tiết kiệm và tránh mùi xăng sống; tắt máy hoặc mới nổ là 0 phần trăm, chạy đều ấm máy mở 10 đến 60 phần trăm ạ."
        }

        // 11. Cảm biến gõ máy Knock (2211A6)
        if (has("knock", "go may", "kich no", "2211a6")) {
            val v = telemetry?.knockVolts
            val liveTxt = if (v != null) "đang ở mức ${String.format(Locale.US, "%.2f", v).replace(".", " phẩy ")} vôn" else "chưa có số liệu sống"
            return "Cảm biến gõ máy Knock mã 2211A6 $liveTxt. Chuẩn chạy êm từ 0 đến 1 phẩy 5 vôn. Nếu tăng vọt trên 3 phẩy 5 vôn kèm máy gõ lách tách khi leo dốc thì nên đổi sang xăng RON 95 sạch hơn $driver nhé."
        }

        // 12. Áp suất khí quyển Baro (0133)
        if (has("baro", "khi quyen", "0133")) {
            val v = telemetry?.baroKpa
            val liveTxt = if (v != null) "đang đo là $v kPa" else "chưa có số liệu sống"
            return "Áp suất khí quyển Baro mã 0133 $liveTxt. Ở đồng bằng khoảng 101 kPa, còn lên vùng núi cao như Sơn La không khí loãng hơn nên khoảng 90 đến 95 kPa, ECU dùng số này để tự bù xăng khi leo đèo ạ."
        }

        // 13. Quãng đường & số lần làm nóng sau xóa lỗi (0131 / 0130)
        if (has("sau xoa loi", "quang duong xoa loi", "lam nong", "0131", "0130")) {
            val km = telemetry?.distSinceClearKm
            val wu = telemetry?.warmupsSinceClear
            val liveTxt = if (km != null || wu != null) {
                "xe đã đi ${km ?: 0} ki-lô-mét và qua ${wu ?: 0} chu kỳ làm nóng máy kể từ lần xóa lỗi gần nhất"
            } else "chưa có số liệu sống từ Vgate"
            return "Chỉ số theo dõi sau xóa lỗi mã 0131 và 0130: $liveTxt. Con số càng lớn chứng tỏ động cơ hoạt động ổn định lâu dài không phát sinh lỗi ạ."
        }

        // 14. Bướm ga TPS / Tải động cơ / Khí nạp IAT
        if (has("buom ga", "hong ga", "tps", "0111")) {
            val v = telemetry?.throttlePct
            val liveTxt = if (v != null) "đang mở ${v.roundToInt()} phần trăm" else "chưa có số liệu sống"
            return "Vị trí bướm ga TPS mã 0111 $liveTxt. Khi nổ không tải chuẩn 12 đến 22 phần trăm (tắt máy khoảng 30 đến 35 phần trăm). Nên vệ sinh họng ga mỗi 2 vạn cây để chân ga mượt ạ."
        }
        if (has("nhiet do khi nap", "khi nap", "iat", "010f")) {
            val v = telemetry?.intakeTempC
            val liveTxt = if (v != null) "hiện là $v độ C" else "chưa có số liệu sống"
            return "Nhiệt độ khí nạp IAT mã 010F $liveTxt. Chuẩn cao hơn ngoài trời 5 đến 20 độ và dưới 55 độ; nếu kẹt xe nắng gắt lên trên 58 độ máy sẽ hơi ì hơn một chút rồi tự mát lại khi chạy thoáng ạ."
        }
        if (has("tai dong co", "engine load", "0104")) {
            val v = telemetry?.engineLoadPct
            val liveTxt = if (v != null) "đang ở mức ${v.roundToInt()} phần trăm" else "chưa có số liệu sống"
            return "Tải động cơ mã 0104 $liveTxt. Nổ không tải chuẩn 18 đến 38 phần trăm, chạy đều 30 đến 65 phần trăm. Khi leo dốc dài thấy tải trên 85 phần trăm nên về số L hoặc tắt tạm A/C cho nhẹ máy ạ."
        }

        return null
    }

    /**
     * Tạo nội dung hộp thoại giải thích chi tiết khi người dùng chạm vào 1 ô trên màn hình chính.
     */
    fun formatTileGuideDialog(
        title: String,
        pids: List<String>,
        telemetry: TelemetryData?,
        extraNote: String? = null
    ): Pair<String, String> {
        val sb = StringBuilder()
        pids.forEachIndexed { idx, pid ->
            val s = allSensors.firstOrNull { it.pid.equals(pid, ignoreCase = true) }
            if (s != null) {
                if (idx > 0) sb.append("\n\n")
                val valStr = s.valueProvider(telemetry)
                val st = s.statusProvider(telemetry)
                sb.append("▪ ${s.name} [${s.pid}]\n")
                sb.append("Hiện tại: $valStr (${st.badge})\n")
                sb.append("${s.normalRange}\n")
                sb.append(s.deepGuide)
            }
        }
        if (!extraNote.isNullOrBlank()) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append(extraNote)
        }
        sb.append("\n\n💡 Mẹo: Bạn có thể bấm nút Mic hỏi trực tiếp trợ lý về thông số này bất cứ lúc nào!")
        return title to sb.toString()
    }
}
