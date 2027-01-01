package com.fadil.obdhud.obd

import com.fadil.obdhud.data.TelemetryData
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
}
