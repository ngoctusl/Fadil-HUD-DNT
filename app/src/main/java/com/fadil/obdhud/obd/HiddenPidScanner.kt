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

data class EcuModuleProbe(
    val header: String,
    val label: String,
    val probeCmd: String = "3E00"
)

/**
 * Thư viện quét tối đa PID ẩn & dò hộp ECU (GM Global A / VinFast Fadil / Opel Karl / Spark M400 + SAE Mode 01):
 * - Dò 12 hộp ECU HS-CAN (7E0, 7E2, 7E1, 241..24B) bằng UDS 3E00 chỉ đọc an toàn.
 * - Giải mã bitmask chuẩn SAE Mode 01 (0100/0120/0140/0160) để liệt kê 100% PID chuẩn xe hỗ trợ.
 * - Quét 70+ mã mở rộng GM Mode 22 (ECM 7E0, TCM CVT 7E2, BCM 241, EPS 242, ABS 243, IPC 244, HVAC 245)
 *   và tự bỏ qua các hộp không phản hồi để quét nhanh, không treo Vgate.
 */
object HiddenPidScanner {

    val GM_ECU_MODULES = listOf(
        EcuModuleProbe("7E0", "ECM Động cơ"),
        EcuModuleProbe("7E2", "TCM Hộp số CVT"),
        EcuModuleProbe("7E1", "TCM/BCM phụ"),
        EcuModuleProbe("241", "BCM Thân xe (Gateway)"),
        EcuModuleProbe("242", "EPS Trợ lực lái"),
        EcuModuleProbe("243", "ABS/ESC Phanh"),
        EcuModuleProbe("244", "IPC Đồng hồ táp-lô"),
        EcuModuleProbe("245", "HVAC Điều hòa"),
        EcuModuleProbe("246", "IMM Chìa khóa"),
        EcuModuleProbe("247", "SDM Túi khí"),
        EcuModuleProbe("248", "PDM/DDM Cửa"),
        EcuModuleProbe("24A", "Gateway / Cảm biến")
    )

    val SAE_MODE01_NAMES: Map<Int, String> = mapOf(
        0x01 to "Trạng thái MIL & số mã lỗi",
        0x03 to "Trạng thái vòng nhiên liệu",
        0x04 to "Tải động cơ tính toán",
        0x05 to "Nhiệt độ nước làm mát (ECT)",
        0x06 to "Hòa khí ngắn hạn STFT B1",
        0x07 to "Hòa khí dài hạn LTFT B1",
        0x0A to "Áp suất nhiên liệu",
        0x0B to "Áp suất cổ hút MAP",
        0x0C to "Vòng tua động cơ (RPM)",
        0x0D to "Tốc độ xe (VSS)",
        0x0E to "Góc đánh lửa sớm",
        0x0F to "Nhiệt độ khí nạp (IAT)",
        0x10 to "Lưu lượng khí nạp MAF",
        0x11 to "Vị trí bướm ga (TPS)",
        0x13 to "Cấu hình cảm biến Oxy",
        0x14 to "Cảm biến Oxy B1S1",
        0x15 to "Cảm biến Oxy B1S2",
        0x1C to "Chuẩn OBD của xe",
        0x1F to "Thời gian máy nổ",
        0x21 to "Quãng đường chạy khi sáng đèn lỗi",
        0x23 to "Áp suất ống Rail nhiên liệu",
        0x2E to "Lệnh van hồi hơi xăng EVAP",
        0x2F to "Mức xăng còn lại (%)",
        0x30 to "Số lần làm nóng sau xóa lỗi",
        0x31 to "Quãng đường sau xóa lỗi",
        0x32 to "Áp suất hơi bình xăng EVAP",
        0x33 to "Áp suất khí quyển",
        0x3C to "Nhiệt độ bầu xúc tác B1S1",
        0x3E to "Nhiệt độ bầu xúc tác B1S2",
        0x41 to "Trạng thái giám sát chuyến đi",
        0x42 to "Điện áp mô-đun ECU",
        0x43 to "Tải tuyệt đối động cơ",
        0x44 to "Hệ số hòa khí mục tiêu Lambda",
        0x45 to "Vị trí bướm ga tương đối",
        0x46 to "Nhiệt độ môi trường ngoài xe",
        0x47 to "Bướm ga tuyệt đối B",
        0x49 to "Vị trí bàn đạp ga D",
        0x4A to "Vị trí bàn đạp ga E",
        0x4C to "Lệnh mở bướm ga điện tử",
        0x4D to "Thời gian chạy khi sáng đèn lỗi",
        0x4E to "Thời gian từ lúc xóa mã lỗi",
        0x51 to "Loại nhiên liệu",
        0x52 to "Tỷ lệ cồn Ethanol (%)",
        0x5A to "Vị trí bàn đạp ga tương đối",
        0x5C to "Nhiệt độ dầu động cơ",
        0x5E to "Lưu lượng tiêu thụ xăng (L/h)"
    )

    /**
     * Giải mã phản hồi bitmask Mode 01 (0100 -> base=0x01, 0120 -> base=0x21, 0140 -> base=0x41, 0160 -> base=0x61).
     */
    fun decodeMode01Bitmask(raw: String, expectedBasePid: Int): List<Int> {
        val hexRespPrefix = String.format(Locale.US, "41%02X", expectedBasePid - 1)
        val clean = raw.uppercase(Locale.ROOT).replace(Regex("[^0-9A-F]"), "")
        val idx = clean.indexOf(hexRespPrefix)
        if (idx < 0 || idx + 12 > clean.length) return emptyList()
        val maskHex = clean.substring(idx + 4, idx + 12)
        val mask = maskHex.toLongOrNull(16) ?: return emptyList()
        val supported = mutableListOf<Int>()
        for (bit in 0 until 32) {
            if (((mask ushr (31 - bit)) and 1L) == 1L) {
                val pid = expectedBasePid + bit
                if (pid != 0x20 && pid != 0x40 && pid != 0x60 && pid != 0x80) {
                    supported.add(pid)
                }
            }
        }
        return supported
    }

    val CANDIDATES = listOf(
        // === 1. VINFAST FADIL / GM GLOBAL A / OPEL KARL / SPARK M400 — ECM (7E0 / mặc định) ===
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số CVT (GM/Fadil)", "", "221940", "A-40", "°C"), "Nhiệt độ dầu hộp số CVT chuẩn GM/Fadil", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tuổi thọ dầu máy (GM)", "", "22005C", "A*100/255", "%"), "Tuổi thọ dầu động cơ GM/Fadil", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Áp suất gas điều hòa A/C", "", "221144", "A*10", "kPa"), "Áp suất cảm biến gas lạnh điều hòa", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Quạt két nước PWM (GM)", "7E0", "221192", "A*100/255", "%"), "Tỷ lệ % tốc độ quạt làm mát két nước", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Lệnh quạt két nước (GM)", "7E0", "2211A1", "A*100/255", "%"), "Lệnh điều khiển quạt két nước", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Rơ-le quạt cấp 1 (GM)", "7E0", "221141", "A", ""), "Trạng thái rơ-le quạt két nước cấp 1", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Rơ-le quạt cấp 2 (GM)", "7E0", "221142", "A", ""), "Trạng thái rơ-le quạt két nước cấp 2", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Chống gõ máy Knock Retard", "7E0", "22119E", "A*22.5/256", "°"), "Giảm góc đánh lửa chống kích nổ khi leo đèo", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Cảm biến gõ máy Knock V", "7E0", "2211A6", "A*5/255", "V"), "Điện áp cảm biến gõ máy", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Ly hợp lốc điều hòa A/C", "7E0", "221198", "A", ""), "Trạng thái đóng/ngắt lốc điều hòa", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Yêu cầu bật A/C (GM)", "7E0", "221206", "A", ""), "Tín hiệu yêu cầu bật điều hòa", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Nhiệt độ giàn lạnh A/C", "7E0", "2211A5", "A-40", "°C"), "Cảm biến nhiệt giàn lạnh điều hòa", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Nhiệt dầu máy ước tính (GM)", "7E0", "22115C", "A-40", "°C"), "Nhiệt độ dầu động cơ tính toán từ ECU", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Độ rộng xung kim phun", "7E0", "22114F", "(A*256+B)/1000", "ms"), "Thời gian phun nhiên liệu kim phun", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tỷ lệ xăng gió AFR (GM)", "7E0", "221153", "A/10", ":1"), "Tỷ lệ hòa khí AFR thực tế", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Mức xăng % (GM)", "7E0", "22125A", "A*100/255", "%"), "Mức nhiên liệu đọc qua Mode 22 GM", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Điện áp phao xăng (GM)", "7E0", "22129D", "A*5/255", "V"), "Điện áp cảm biến phao báo xăng", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Đếm bỏ máy hiện tại", "7E0", "221154", "A", "lần"), "Tổng số lần bỏ máy (Misfire hiện tại)", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Đếm bỏ máy lịch sử", "7E0", "221155", "A", "lần"), "Tổng số lần bỏ máy (Misfire lịch sử)", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Bỏ máy Xy-lanh 1", "7E0", "2211EA", "A", "lần"), "Đếm bỏ máy xy-lanh 1", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Bỏ máy Xy-lanh 2", "7E0", "2211EB", "A", "lần"), "Đếm bỏ máy xy-lanh 2", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Bỏ máy Xy-lanh 3", "7E0", "2211EC", "A", "lần"), "Đếm bỏ máy xy-lanh 3", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Bỏ máy Xy-lanh 4", "7E0", "2211ED", "A", "lần"), "Đếm bỏ máy xy-lanh 4", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Lịch sử bỏ máy Xy-lanh 1", "7E0", "221201", "A", "lần"), "Lịch sử bỏ máy xy-lanh 1", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Lịch sử bỏ máy Xy-lanh 2", "7E0", "221202", "A", "lần"), "Lịch sử bỏ máy xy-lanh 2", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Lịch sử bỏ máy Xy-lanh 3", "7E0", "221203", "A", "lần"), "Lịch sử bỏ máy xy-lanh 3", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Lịch sử bỏ máy Xy-lanh 4", "7E0", "221204", "A", "lần"), "Lịch sử bỏ máy xy-lanh 4", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Cam nạp mục tiêu VVT", "7E0", "22115A", "A*0.5-64", "°"), "Góc cam nạp mục tiêu", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Cam nạp thực tế VVT", "7E0", "22115B", "A*0.5-64", "°"), "Góc cam nạp thực tế", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Cam xả thực tế VVT", "7E0", "22115E", "A*0.5-64", "°"), "Góc cam xả thực tế", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Van hồi hơi xăng EVAP", "7E0", "22116D", "A*100/255", "%"), "Lệnh mở van EVAP", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tua cầm chừng mục tiêu", "7E0", "221172", "(A*256+B)/4", "RPM"), "Vòng tua không tải ECU yêu cầu", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tải máy phát điện PWM", "7E0", "221191", "A*100/255", "%"), "Phần trăm tải máy phát sạc ắc quy", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Điện áp tại ECU (7E0)", "7E0", "221941", "A*0.1", "V"), "Điện áp cấp trực tiếp hộp động cơ", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Công tắc chân phanh (7E0)", "7E0", "22114A", "A", ""), "Trạng thái đạp/nhả chân phanh", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Công tắc áp suất dầu máy", "7E0", "22142F", "A", ""), "Trạng thái công tắc áp suất dầu động cơ", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Cảm biến chân ga 1 (V)", "7E0", "221170", "A*5/255", "V"), "Điện áp cảm biến bàn đạp ga kênh 1", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Cảm biến chân ga 2 (V)", "7E0", "221171", "A*5/255", "V"), "Điện áp cảm biến bàn đạp ga kênh 2", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Oxy trước bầu xúc tác (GM)", "7E0", "221151", "A*4.44", "mV"), "Cảm biến Oxy B1S1", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Oxy sau bầu xúc tác (GM)", "7E0", "221152", "A*4.44", "mV"), "Cảm biến Oxy B1S2 kiểm tra bầu xúc tác", "FADIL_GM"),

        // === 1B. HỘP SỐ CVT7 (TCM 7E2) ===
        PidScanCandidate(CustomPidConfig(true, "Dầu CVT (TCM 7E2)", "7E2", "221940", "A-40", "°C"), "Nhiệt độ dầu hộp số CVT hỏi trực tiếp TCM 7E2", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Dầu CVT phụ (TCM 7E2)", "7E2", "2211BD", "A-40", "°C"), "Mã phụ dầu hộp số CVT", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tốc độ trục sơ cấp CVT", "7E2", "221942", "(A*256+B)/4", "RPM"), "Vòng tua trục vào hộp số CVT", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tốc độ trục thứ cấp CVT", "7E2", "22199F", "(A*256+B)/4", "RPM"), "Vòng tua trục ra hộp số CVT", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Vị trí cần số P/R/N/D/L", "7E2", "221993", "A", ""), "Mã vị trí cần số hộp số CVT", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tỷ số truyền CVT", "7E2", "221994", "(A*256+B)/1000", ""), "Tỷ số truyền thực tế hộp số CVT", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Áp suất dầu puly sơ cấp CVT", "7E2", "22193E", "(A*256+B)/10", "kPa"), "Áp suất dầu puly sơ cấp CVT", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Áp suất dầu puly thứ cấp CVT", "7E2", "22193F", "(A*256+B)/10", "kPa"), "Áp suất dầu puly thứ cấp CVT", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Lệnh áp suất puly CVT", "7E2", "221970", "(A*256+B)/10", "kPa"), "Lệnh điều khiển áp suất puly CVT", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Trượt biến mô TCC", "7E2", "2219A0", "(A*256+B)/4", "RPM"), "Độ trượt ly hợp khóa biến mô CVT", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Lệnh khóa biến mô TCC", "7E2", "2219A1", "A*100/255", "%"), "Tỷ lệ khóa biến mô CVT", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Điện áp hộp số TCM", "7E2", "221941", "A*0.1", "V"), "Điện áp cấp cho hộp số CVT", "FADIL_GM"),

        // === 1C. HỘP PHỤ GM GLOBAL A (chỉ quét nếu hộp tương ứng trả lời probe 3E00) ===
        PidScanCandidate(CustomPidConfig(true, "Trạng thái cửa/thân xe (BCM 241)", "241", "224041", "A", ""), "Cổng gateway BCM 241", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Đèn/Xi-nhan (BCM 241)", "241", "224075", "A", ""), "Tín hiệu đèn/xi-nhan BCM 241", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Dây an toàn (BCM 241)", "241", "224055", "A", ""), "Trạng thái dây an toàn BCM 241", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Gạt mưa (BCM 241)", "241", "224063", "A", ""), "Trạng thái gạt mưa BCM 241", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Khóa điện/nguồn (BCM 241)", "241", "224001", "A", ""), "Trạng thái nguồn BCM 241", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Góc vô-lăng (EPS 242)", "242", "224010", "(A*256+B)/10", "°"), "Cảm biến góc lái trợ lực EPS 242", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Mô-men trợ lực lái (EPS 242)", "242", "224011", "A", "Nm"), "Mô-men mô-tơ trợ lực lái", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Dòng mô-tơ EPS (242)", "242", "224012", "A", "A"), "Dòng điện trợ lực lái điện", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tốc độ bánh trước trái (ABS 243)", "243", "222801", "A", "km/h"), "Cảm biến tốc độ bánh FL", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tốc độ bánh trước phải (ABS 243)", "243", "222802", "A", "km/h"), "Cảm biến tốc độ bánh FR", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tốc độ bánh sau trái (ABS 243)", "243", "222803", "A", "km/h"), "Cảm biến tốc độ bánh RL", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Tốc độ bánh sau phải (ABS 243)", "243", "222804", "A", "km/h"), "Cảm biến tốc độ bánh RR", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Áp suất dầu phanh (ABS 243)", "243", "222810", "(A*256+B)/10", "bar"), "Cảm biến áp suất phanh ESC", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Odo táp-lô (IPC 244)", "244", "224101", "A*256+B", "km"), "Đồng hồ công-tơ-mét IPC 244", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Nhiệt độ cabin (HVAC 245)", "245", "224201", "A-40", "°C"), "Cảm biến nhiệt độ trong xe HVAC 245", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Dây an toàn (BCM 7E1)", BodyStatusParser.BCM_HEADER, BodyStatusParser.SEATBELT_CMD, "A", ""), "Trạng thái dây an toàn BCM 7E1", "FADIL_GM"),
        PidScanCandidate(CustomPidConfig(true, "Cửa đóng mở (BCM 7E1)", BodyStatusParser.BCM_HEADER, BodyStatusParser.DOOR_AJAR_CMD, "A", ""), "Trạng thái cửa xe BCM 7E1", "FADIL_GM"),

        // === 2. CHUẨN SAE MODE 01 (DÙNG CHUNG MỌI DÒNG XE) ===
        PidScanCandidate(CustomPidConfig(true, "Nhiệt độ bầu xúc tác khí thải", "", "013C", "(A*256+B)/10-40", "°C"), "Nhiệt độ bầu xúc tác B1S1", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Điện áp mô-đun ECU", "", "0142", "(A*256+B)/1000", "V"), "Điện áp chuẩn xác từ hộp ECU", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Tải tuyệt đối động cơ", "", "0143", "(A*256+B)*100/255", "%"), "Tải thực tuyệt đối của động cơ", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Hệ số hòa khí Lambda mục tiêu", "", "0144", "(A*256+B)*2/65536", "λ"), "Tỷ lệ hòa khí mục tiêu ECU", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Vị trí bướm ga tương đối", "", "0145", "A*100/255", "%"), "Góc mở bướm ga tương đối", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Lệnh mở bướm ga điện tử", "", "014C", "A*100/255", "%"), "Lệnh ECU điều khiển mô-tơ bướm ga", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Nhiệt độ dầu máy (SAE)", "", "015C", "A-40", "°C"), "PID chuẩn SAE Mode 01 5C", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Góc đánh lửa sớm", "", "010E", "A/2-64", "°"), "Soi góc đánh lửa sớm", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Độ mở bàn đạp ga D", "", "0149", "A*100/255", "%"), "Vị trí chân ga điện tử kênh D", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Độ mở bàn đạp ga E", "", "014A", "A*100/255", "%"), "Vị trí chân ga điện tử kênh E", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Áp suất khí quyển", "", "0133", "A", "kPa"), "Cảm biến áp suất khí trời", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Lệnh van EVAP (SAE)", "", "012E", "A*100/255", "%"), "Lệnh van xả hơi xăng EVAP", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Áp suất ống Rail nhiên liệu", "", "0123", "(A*256+B)*10", "kPa"), "Áp suất phun trực tiếp", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Thời gian máy nổ", "", "011F", "A*256+B", "s"), "Tổng thời gian động cơ chạy từ lúc đề nổ", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Quãng đường sau xóa lỗi", "", "0131", "A*256+B", "km"), "Số km chạy sau lần xóa lỗi gần nhất", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Số lần làm nóng sau xóa lỗi", "", "0130", "A", "lần"), "Chu kỳ làm nóng sau xóa lỗi", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Cảm biến Oxy B1S1", "", "0114", "A/200", "V"), "Điện áp cảm biến oxy trước bầu xúc tác", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Cảm biến Oxy B1S2", "", "0115", "A/200", "V"), "Điện áp cảm biến oxy sau bầu xúc tác", "UNIVERSAL"),
        PidScanCandidate(CustomPidConfig(true, "Lưu lượng tiêu thụ xăng", "", "015E", "(A*256+B)/20", "L/h"), "Tốc độ tiêu thụ xăng trực tiếp từ ECU", "UNIVERSAL"),

        // === 3. TOYOTA / LEXUS ===
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số AT/CVT (Toyota 7E0)", "7E0", "2182", "A-40", "°C"), "Nhiệt độ dầu hộp số Toyota/Lexus (ECU 7E0)", "TOYOTA"),
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số AT/CVT (Toyota 7E1)", "7E1", "2182", "A-40", "°C"), "Nhiệt độ dầu hộp số Toyota/Lexus (TCM 7E1)", "TOYOTA"),
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số AT/CVT (Toyota 700)", "700", "2182", "A-40", "°C"), "Nhiệt độ dầu hộp số Toyota đời mới (Header 700)", "TOYOTA"),

        // === 4. HYUNDAI / KIA ===
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số AT/CVT (Hyundai/Kia 7E1)", "7E1", "2102", "A-40", "°C"), "Nhiệt độ dầu hộp số Hyundai/Kia", "HYUNDAI_KIA"),
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số DCT/AT (Hyundai/Kia 7E0)", "7E0", "220101", "A-40", "°C"), "Thông số hộp số/động cơ mở rộng Hyundai/Kia", "HYUNDAI_KIA"),

        // === 5. HONDA ===
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số CVT (Honda 7E1)", "7E1", "221940", "A-40", "°C"), "Nhiệt độ dầu hộp số Honda CAN 11-bit", "HONDA"),
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số CVT (Honda 29-bit)", "18DA18F1", "221940", "A-40", "°C"), "Nhiệt độ dầu hộp số Honda CAN 29-bit", "HONDA"),

        // === 6. FORD / MAZDA ===
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số AT/DCT (Ford/Mazda 7E0)", "7E0", "221E1C", "(A*256+B)/16", "°C"), "Nhiệt độ dầu hộp số Ford/Mazda", "FORD_MAZDA"),
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số AT/DCT (Ford/Mazda 7E1)", "7E1", "221E1C", "(A*256+B)/16", "°C"), "Nhiệt độ dầu hộp số Ford/Mazda TCM 7E1", "FORD_MAZDA"),
        PidScanCandidate(CustomPidConfig(true, "Áp suất tăng áp Turbo (Ford/Mazda)", "7E0", "22033E", "(A*256+B)/100", "kPa"), "Áp suất nạp Turbo", "FORD_MAZDA"),

        // === 7. MITSUBISHI / SUZUKI ===
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số AT/CVT (Mitsubishi 7E1)", "7E1", "2110", "A-40", "°C"), "Nhiệt độ dầu hộp số Mitsubishi", "MITSUBISHI_SUZUKI"),
        PidScanCandidate(CustomPidConfig(true, "Dầu hộp số AT/CVT (Suzuki 7E1)", "7E1", "2103", "A-40", "°C"), "Nhiệt độ dầu hộp số Suzuki", "MITSUBISHI_SUZUKI")
    )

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
