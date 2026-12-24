package com.fadil.obdhud.obd

import com.fadil.obdhud.data.CustomPidConfig

data class PidScanCandidate(
    val config: CustomPidConfig,
    val note: String
)

data class PidScanResult(
    val candidate: PidScanCandidate,
    val rawResponse: String,
    val parsedValue: Double?,
    val supported: Boolean
)

/**
 * Danh sách các mã PID mở rộng phổ biến trên nền tảng GM / Opel Karl / VinFast Fadil
 * để tự động quét 1 chạm và kiểm tra ECU/TCM xe thực tế hỗ trợ mã nào.
 */
object HiddenPidScanner {

    val CANDIDATES = listOf(
        PidScanCandidate(
            CustomPidConfig(true, "Dầu hộp số CVT (GM)", "", "221940", "A-40", "°C"),
            "Nhiệt độ dầu hộp số chuẩn GM/Opel (ECU mặc định)"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dầu CVT (TCM 7E2)", "7E2", "221940", "A-40", "°C"),
            "Nhiệt độ dầu hộp số hỏi trực tiếp hộp TCM 7E2"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dầu CVT (Mode 01/22)", "7E2", "2211BD", "A-40", "°C"),
            "Mã phụ dầu hộp số CVT một số đời GM"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Tuổi thọ dầu máy", "", "22005C", "A*100/255", "%"),
            "Ước lượng tuổi thọ dầu động cơ"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Nhiệt độ dầu máy", "", "015C", "A-40", "°C"),
            "PID chuẩn Mode 01 5C (Engine Oil Temp)"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Áp suất khí quyển", "", "0133", "A", "kPa"),
            "Cảm biến áp suất khí trời (hữu ích khi leo đèo cao)"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Dây an toàn (BCM)", BodyStatusParser.BCM_HEADER, BodyStatusParser.SEATBELT_CMD, "A", ""),
            "Thử đọc trạng thái dây an toàn từ hộp BCM 7E1"
        ),
        PidScanCandidate(
            CustomPidConfig(true, "Cửa đóng mở (BCM)", BodyStatusParser.BCM_HEADER, BodyStatusParser.DOOR_AJAR_CMD, "A", ""),
            "Thử đọc trạng thái cửa xe từ hộp BCM 7E1"
        )
    )
}
