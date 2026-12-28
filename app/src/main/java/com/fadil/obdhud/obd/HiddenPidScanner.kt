package com.fadil.obdhud.obd

import com.fadil.obdhud.data.CustomPidConfig
import java.util.Locale

data class PidScanCandidate(
    val config: CustomPidConfig,
    val note: String,
    val brandTag: String = "UNIVERSAL"
)

data class PidScanResult(
    val candidate: PidScanCandidate,
    val rawResponse: String,
    val parsedValue: Double?,
    val supported: Boolean
)

/**
 * Thư viện PID mở rộng & chuẩn SAE đa hãng tối ưu cho cục Vgate iCar Pro (BT/BLE/Wi-Fi):
 * - Tự động ưu tiên nhóm PID của đúng hãng xe đang chọn + nhóm chuẩn SAE dùng chung cho mọi xe.
 * - Hỗ trợ cả CAN 11-bit (Fadil/GM, Toyota, Hyundai/Kia, Ford/Mazda, Mitsubishi/Suzuki) lẫn 29-bit (Honda).
 */
object HiddenPidScanner {

    val CANDIDATES = listOf(
        // === 1. VINFAST FADIL / GM / OPEL / CHEVROLET ===
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số CVT (GM/Fadil)", "", "221940", "A-40", "°C"),
            "Nhiệt độ dầu hộp số chuẩn GM/Opel/Fadil (ECU mặc định)",
            "FADIL_GM"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dầu CVT (TCM 7E2)", "7E2", "221940", "A-40", "°C"),
            "Nhiệt độ dầu hộp số hỏi trực tiếp hộp TCM 7E2",
            "FADIL_GM"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dầu CVT phụ (TCM 7E2)", "7E2", "2211BD", "A-40", "°C"),
            "Mã phụ dầu hộp số CVT một số đời GM/Opel",
            "FADIL_GM"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Tuổi thọ dầu máy (GM)", "", "22005C", "A*100/255", "%"),
            "Ước lượng tuổi thọ dầu động cơ GM/Fadil",
            "FADIL_GM"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Áp suất gas điều hòa A/C", "", "221144", "A*10", "kPa"),
            "Áp suất cảm biến gas lạnh điều hòa (GM/Opel)",
            "FADIL_GM"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dây an toàn (BCM 7E1)", BodyStatusParser.BCM_HEADER, BodyStatusParser.SEATBELT_CMD, "A", ""),
            "Trạng thái dây an toàn từ hộp BCM 7E1",
            "FADIL_GM"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Cửa đóng mở (BCM 7E1)", BodyStatusParser.BCM_HEADER, BodyStatusParser.DOOR_AJAR_CMD, "A", ""),
            "Trạng thái cửa xe từ hộp BCM 7E1",
            "FADIL_GM"
        ),

        // === 2. CHUẨN SAE MODE 01 (DÙNG CHUNG MỌI DÒNG XE) ===
        PidScanCandidate(
            CustomPidConfig(true, "Nhiệt độ dầu máy", "", "015C", "A-40", "°C"),
            "PID chuẩn SAE Mode 01 5C (Engine Oil Temp)",
            "UNIVERSAL"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Góc đánh lửa sớm", "", "010E", "A/2-64", "°"),
            "Soi góc đánh lửa sớm (phát hiện gõ máy/xăng kém)",
            "UNIVERSAL"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Độ mở bàn đạp ga", "", "0149", "A*100/255", "%"),
            "Vị trí chân ga điện tử (so sánh với bướm ga)",
            "UNIVERSAL"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Áp suất khí quyển", "", "0133", "A", "kPa"),
            "Cảm biến áp suất khí trời (hữu ích khi leo đèo cao)",
            "UNIVERSAL"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Áp suất ống Rail nhiên liệu", "", "0123", "(A*256+B)*10", "kPa"),
            "Áp suất phun trực tiếp GDI / Diesel Common-Rail",
            "UNIVERSAL"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Thời gian máy nổ", "", "011F", "A*256+B", "s"),
            "Tổng thời gian động cơ chạy từ lúc đề nổ",
            "UNIVERSAL"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Quãng đường sau xóa lỗi", "", "0131", "A*256+B", "km"),
            "Số km xe đã chạy kể từ lần xóa mã lỗi gần nhất",
            "UNIVERSAL"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Cảm biến Oxy B1S1", "", "0114", "A/200", "V"),
            "Điện áp cảm biến oxy trước bầu xúc tác",
            "UNIVERSAL"
        ),

        // === 3. TOYOTA / LEXUS (Vios, Innova, Fortuner, Cross, Veloz, Raize, Camry) ===
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số AT/CVT (Toyota 7E0)", "7E0", "2182", "A-40", "°C"),
            "Nhiệt độ dầu hộp số Toyota/Lexus (ECU 7E0 Mode 21)",
            "TOYOTA"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số AT/CVT (Toyota 7E1)", "7E1", "2182", "A-40", "°C"),
            "Nhiệt độ dầu hộp số Toyota/Lexus (TCM 7E1 Mode 21)",
            "TOYOTA"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số AT/CVT (Toyota 700)", "700", "2182", "A-40", "°C"),
            "Nhiệt độ dầu hộp số Toyota đời mới (Header 700)",
            "TOYOTA"
        ),

        // === 4. HYUNDAI / KIA (Accent, i10, Creta, Tucson, SantaFe, Seltos, Morning) ===
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số AT/CVT (Hyundai/Kia 7E1)", "7E1", "2102", "A-40", "°C"),
            "Nhiệt độ dầu hộp số Hyundai/Kia (TCM 7E1 Mode 21)",
            "HYUNDAI_KIA"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số DCT/AT (Hyundai/Kia 7E0)", "7E0", "220101", "A-40", "°C"),
            "Thông số hộp số/động cơ mở rộng Hyundai/Kia (UDS 22)",
            "HYUNDAI_KIA"
        ),

        // === 5. HONDA (City, Civic, CR-V, HR-V, BR-V, Brio) ===
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số CVT (Honda 7E1)", "7E1", "221940", "A-40", "°C"),
            "Nhiệt độ dầu hộp số Honda CAN 11-bit",
            "HONDA"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số CVT (Honda 29-bit)", "18DA18F1", "221940", "A-40", "°C"),
            "Nhiệt độ dầu hộp số Honda CAN 29-bit (TCM 18DA18F1)",
            "HONDA"
        ),

        // === 6. FORD / MAZDA (Ranger, Everest, Territory, Mazda 2/3/CX-5/CX-8) ===
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số AT/DCT (Ford/Mazda 7E0)", "7E0", "221E1C", "(A*256+B)/16", "°C"),
            "Nhiệt độ dầu hộp số Ford/Mazda chuẩn UDS 221E1C",
            "FORD_MAZDA"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số AT/DCT (Ford/Mazda 7E1)", "7E1", "221E1C", "(A*256+B)/16", "°C"),
            "Nhiệt độ dầu hộp số Ford/Mazda hộp TCM 7E1",
            "FORD_MAZDA"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Áp suất tăng áp Turbo (Ford/Mazda)", "7E0", "22033E", "(A*256+B)/100", "kPa"),
            "Áp suất nạp Turbo trên xe máy dầu/EcoBoost/SkyActiv",
            "FORD_MAZDA"
        ),

        // === 7. MITSUBISHI / SUZUKI (Xpander, Attrage, Outlander, XL7, Swift, Ertiga) ===
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số AT/CVT (Mitsubishi 7E1)", "7E1", "2110", "A-40", "°C"),
            "Nhiệt độ dầu hộp số Mitsubishi (Xpander/Attrage/Outlander)",
            "MITSUBISHI_SUZUKI"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số AT/CVT (Suzuki 7E1)", "7E1", "2103", "A-40", "°C"),
            "Nhiệt độ dầu hộp số Suzuki (XL7/Ertiga/Swift)",
            "MITSUBISHI_SUZUKI"
        )
    )

    /**
     * Lọc danh sách PID quét thông minh theo dòng xe đang chọn để quét nhanh, tránh gửi header sai hãng gây chậm adapter.
     */
    fun candidatesForCar(selectedCarId: String): List<PidScanCandidate> {
        val low = selectedCarId.lowercase(Locale.ROOT)
        val primaryTag = when {
            low.contains("fadil") || low.contains("gm") || low.contains("chevrolet") || low.contains("opel") || low.contains("vinfast") -> "FADIL_GM"
            low.contains("toyota") || low.contains("vios") || low.contains("innova") || low.contains("fortuner") || low.contains("cross") || low.contains("veloz") || low.contains("camry") || low.contains("raize") || low.contains("lexus") -> "TOYOTA"
            low.contains("hyundai") || low.contains("kia") || low.contains("accent") || low.contains("i10") || low.contains("creta") || low.contains("tucson") || low.contains("santafe") || low.contains("seltos") || low.contains("morning") || low.contains("carnival") -> "HYUNDAI_KIA"
            low.contains("honda") || low.contains("city") || low.contains("civic") || low.contains("crv") || low.contains("hrv") || low.contains("brv") || low.contains("brio") -> "HONDA"
            low.contains("ford") || low.contains("mazda") || low.contains("ranger") || low.contains("everest") || low.contains("cx5") || low.contains("cx8") || low.contains("territory") -> "FORD_MAZDA"
            low.contains("mitsubishi") || low.contains("xpander") || low.contains("attrage") || low.contains("outlander") || low.contains("suzuki") || low.contains("xl7") || low.contains("ertiga") || low.contains("swift") -> "MITSUBISHI_SUZUKI"
            else -> null
        }
        return if (primaryTag != null) {
            CANDIDATES.filter { it.brandTag == primaryTag || it.brandTag == "UNIVERSAL" }
        } else {
            CANDIDATES
        }
    }
}
