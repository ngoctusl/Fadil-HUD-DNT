package com.fadil.obdhud.dtc

import com.fadil.obdhud.obd.PidParser

/**
 * Bộ giải mã mã lỗi OBD2 Mode 03 (lỗi đã lưu) và Mode 07 (lỗi chờ).
 * Hỗ trợ đầy đủ xe đa ECU (VD: Fadil có cả ECU động cơ 7E8 + hộp số 7E9 trả nhiều dòng "43 00")
 * cũng như khung đơn và đa khung ISO-TP (CAN 0:/1:/2:).
 */
object DtcParser {
    private val REGEX_NON_HEX_COLON = Regex("[^0-9A-F:]")
    private val PREFIX_MAP = charArrayOf('P', 'C', 'B', 'U')

    fun parseDtcCodes(raw: String, modeResponseByte: String): List<String> {
        if (PidParser.isErrorResponse(raw)) return emptyList()

        val target = modeResponseByte.uppercase()
        val lines = raw.uppercase()
            .replace("\r", "\n")
            .replace("SEARCHING...", "")
            .split("\n")
            .map { it.replace(REGEX_NON_HEX_COLON, "").trim() }
            .filter { it.isNotBlank() }

        // Gom từng phản hồi độc lập của từng ECU / từng chuỗi đa khung ISO-TP (0:, 1:, 2:...)
        // KHÔNG bao giờ nối dòng phản hồi "43 00" của ECU thứ 2 vào payload của ECU thứ 1 (tránh lỗi ảo C0300 / C0700)!
        val ecuPayloads = mutableListOf<String>()
        var currentMultiFrame: StringBuilder? = null

        fun flushMultiFrame() {
            currentMultiFrame?.let { sb ->
                if (sb.isNotEmpty()) ecuPayloads.add(sb.toString())
            }
            currentMultiFrame = null
        }

        for (line in lines) {
            if (line.contains(":")) {
                val framePrefix = line.substringBefore(":")
                val frameBody = line.substringAfter(":")
                if (framePrefix == "0" || framePrefix.endsWith("0")) {
                    flushMultiFrame()
                    currentMultiFrame = StringBuilder(frameBody)
                } else if (currentMultiFrame != null) {
                    currentMultiFrame?.append(frameBody)
                } else {
                    currentMultiFrame = StringBuilder(frameBody)
                }
            } else {
                // Bỏ qua dòng độ dài khung đơn lẻ (3 ký tự hex kiểu "00A")
                if (line.length <= 3) continue
                flushMultiFrame()
                ecuPayloads.add(line)
            }
        }
        flushMultiFrame()

        val codes = linkedSetOf<String>()
        for (payload in ecuPayloads) {
            parseSingleEcuPayload(payload, target, codes)
        }
        return codes.toList()
    }

    private fun parseSingleEcuPayload(clean: String, target: String, outCodes: MutableSet<String>) {
        // Hỗ trợ cả định dạng không header ("4300", "43010217") và có CAN header ("7E8024300", "7E90443010217")
        val idx = when {
            clean.startsWith(target) -> 0
            clean.length >= 7 && clean.startsWith("7E") && clean.substring(5, 7) == target -> 5
            else -> clean.indexOf(target)
        }
        if (idx < 0 || idx + 2 > clean.length) return

        var after = clean.substring(idx + 2)
        if (after.isEmpty()) return

        // Chuẩn CAN ISO 15765-4: byte đầu tiên sau 43/47 là số lượng mã lỗi (VD: "43 00" => 0 mã lỗi)
        if (after.length >= 2) {
            val countByte = after.substring(0, 2).toIntOrNull(16)
            if (countByte == 0 && (after.length == 2 || after.substring(2).all { it == '0' })) {
                return
            }
            if (countByte != null && countByte in 1..25 && after.length >= 2 + countByte * 4) {
                after = after.substring(2, 2 + countByte * 4)
            } else if ((after.length / 2) % 2 == 1) {
                after = after.substring(2)
            }
        }

        var i = 0
        while (i + 3 < after.length) {
            val chunk = after.substring(i, i + 4)
            i += 4
            if (chunk == "0000") continue
            decodeFourHexToDtc(chunk)?.let { outCodes.add(it) }
        }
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
