package com.fadil.obdhud.dtc

import com.fadil.obdhud.obd.PidParser

/**
 * Bộ giải mã mã lỗi OBD2 Mode 03 (lỗi đã lưu) và Mode 07 (lỗi chờ).
 * Hỗ trợ cả khung đơn và đa khung ISO-TP (CAN).
 */
object DtcParser {
    private val REGEX_NON_HEX_COLON = Regex("[^0-9A-F:]")

    private val PREFIX_MAP = charArrayOf('P', 'C', 'B', 'U')

    fun parseDtcCodes(raw: String, modeResponseByte: String): List<String> {
        if (PidParser.isErrorResponse(raw)) return emptyList()

        val lines = raw.uppercase()
            .replace("SEARCHING...", "")
            .split("\n")
            .map { it.replace(REGEX_NON_HEX_COLON, "").trim() }
            .filter { it.isNotBlank() }

        // Ghép payload từ các dòng (xử lý đa khung dạng "0:4302..." / "1:0115...")
        val payloadBuilder = StringBuilder()
        var foundHeader = false
        val target = modeResponseByte.uppercase()

        for (line in lines) {
            val clean = if (line.contains(":")) line.substringAfter(":") else line
            // Bỏ qua dòng độ dài khung đơn lẻ (3 ký tự hex kiểu "00A")
            if (clean.length <= 3) continue

            if (!foundHeader) {
                val idx = clean.indexOf(target)
                if (idx >= 0) {
                    foundHeader = true
                    var after = clean.substring(idx + 2)
                    // Trên chuẩn CAN ISO 15765-4, byte đầu tiên sau 43/47 là số lượng mã lỗi (nếu độ dài lẻ cặp)
                    if (after.length >= 2 && (after.length / 2) % 2 == 1) {
                        after = after.substring(2)
                    }
                    payloadBuilder.append(after)
                }
            } else {
                payloadBuilder.append(clean)
            }
        }

        val hex = payloadBuilder.toString()
        val codes = linkedSetOf<String>()
        var i = 0
        while (i + 3 < hex.length) {
            val chunk = hex.substring(i, i + 4)
            i += 4
            if (chunk == "0000") continue
            decodeFourHexToDtc(chunk)?.let { codes.add(it) }
        }
        return codes.toList()
    }

    private fun decodeFourHexToDtc(fourHex: String): String? {
        val firstByte = fourHex.substring(0, 2).toIntOrNull(16) ?: return null
        val typeIdx = (firstByte and 0xC0) shr 6
        val secondDigit = (firstByte and 0x30) shr 4
        val thirdChar = (firstByte and 0x0F).toString(16).uppercase()
        val rest = fourHex.substring(2, 4).uppercase()
        return "${PREFIX_MAP[typeIdx]}$secondDigit$thirdChar$rest"
    }
}
