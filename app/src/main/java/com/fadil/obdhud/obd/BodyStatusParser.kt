package com.fadil.obdhud.obd

/**
 * Hỗ trợ đọc trạng thái dây an toàn (Seatbelt) & cửa đóng chưa chặt (Door Ajar)
 * từ hộp BCM/IPC (GM/Opel Karl/VinFast Fadil) nếu dongle ELM327 hỗ trợ truy cập.
 * Nếu ECU/adapter không phản hồi (chỉ có HS-CAN động cơ), Elm327Manager sẽ tự dừng thăm dò
 * để không làm chậm vòng polling chính.
 */
object BodyStatusParser {
    // Header & UDS Mode 22 phổ biến trên nền tảng GM/Opel (BCM = 241/7E1, IPC = 247)
    const val BCM_HEADER = "7E1"
    const val SEATBELT_CMD = "224055"
    const val DOOR_AJAR_CMD = "224056"

    fun parseSeatbeltUnbuckled(raw: String): Boolean? {
        val bytes = PidParser.extractBytes(raw, "624055") ?: return null
        // Quy ước bit 0 = 0 (chưa thắt) hoặc byte == 0x00
        return (bytes[0] and 0x01) == 0
    }

    fun parseDoorAjar(raw: String): Boolean? {
        val bytes = PidParser.extractBytes(raw, "624056") ?: return null
        // Bất kỳ bit cửa nào (0..3) = 1 nghĩa là có cửa đóng chưa chặt
        return (bytes[0] and 0x0F) != 0
    }
}
