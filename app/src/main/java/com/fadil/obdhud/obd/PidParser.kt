package com.fadil.obdhud.obd

/**
 * Bộ phân tích dữ liệu OBD2 Mode 01, ATRV và công thức PID mở rộng tùy chỉnh.
 */
object PidParser {

    private val ERROR_TOKENS = listOf(
        "NO DATA", "UNABLE TO CONNECT", "BUS INIT: ERROR", "BUS INIT: ...ERROR", "BUS ERROR", "CAN ERROR", "ERROR", "STOPPED", "?"
    )
    private val BUS_INIT_OK_REGEX = Regex("BUS INIT[^\r\n]*")
    private val NON_HEX_REGEX = Regex("[^0-9A-F]")
    private val ATRV_VOLT_REGEX = Regex("""(\d{1,2}\.\d{1,2})""")
    private val ISOTP_FRAME_PREFIX = Regex("""^[0-9A-F]{1,2}:""")
    private val ISOTP_LEN_LINE = Regex("""^[0-9A-F]{3}$""")
    private val UDS_NEG_RESP_REGEX = Regex("""(?:^|\s)7F\s*[0-9A-F]{2}\s*[0-9A-F]{2}(?:\s|$)""")

    fun isErrorResponse(raw: String): Boolean {
        val upper = raw.uppercase().trim()
        if (upper.isBlank() || ERROR_TOKENS.any { upper.contains(it) }) return true
        val compact = upper.replace(" ", "")
        if (compact.startsWith("7F") && compact.length == 6 && compact.all { it in '0'..'9' || it in 'A'..'F' }) return true
        return UDS_NEG_RESP_REGEX.containsMatchIn(upper)
    }

    /**
     * Trích xuất các byte dữ liệu (A..H) sau header phản hồi (ví dụ "41 05", "62 19 40", "61 82").
     * Hỗ trợ ghép khung ISO-TP đa dòng (0:..., 1:..., 2:...) cho xe Toyota, Hyundai/Kia, Honda, Ford/Mazda.
     */
    fun extractBytes(raw: String, expectedPrefixHex: String): List<Int>? {
        if (isErrorResponse(raw)) return null
        val normalizedLines = raw.uppercase()
            .replace("SEARCHING...", "")
            .replace(BUS_INIT_OK_REGEX, "")
            .split('\r', '\n')
            .map { it.trim() }
            .filter { it.isNotBlank() && !ISOTP_LEN_LINE.matches(it) }
            .map { line -> ISOTP_FRAME_PREFIX.replaceFirst(line, "") }
        val cleaned = normalizedLines.joinToString("").replace(NON_HEX_REGEX, "")
        val prefix = expectedPrefixHex.uppercase().replace(" ", "")
        val idx = cleaned.indexOf(prefix)
        if (idx < 0) return null

        val dataHex = cleaned.substring(idx + prefix.length)
        if (dataHex.length < 2) return null

        val bytes = mutableListOf<Int>()
        var i = 0
        while (i + 1 < dataHex.length) {
            val b = dataHex.substring(i, i + 2).toIntOrNull(16) ?: break
            bytes.add(b)
            i += 2
        }
        return bytes.ifEmpty { null }
    }

    // 01 05: Nhiệt độ nước làm mát ECT (°C) = A - 40 (chặn glitch 0x00=-40°C / 0xFF=215°C của ELM327 dỏm)
    fun parseCoolantTemp(raw: String): Int? {
        val b = extractBytes(raw, "4105") ?: return null
        val c = b[0] - 40
        return if (c in -30..145) c else null
    }

    // 01 42: Điện áp mô-đun điều khiển (V) = ((A * 256) + B) / 1000 (chặn glitch 0.0V / 65.5V)
    fun parseControlModuleVoltage(raw: String): Double? {
        val b = extractBytes(raw, "4142") ?: return null
        if (b.size < 2) return null
        val v = ((b[0] * 256) + b[1]) / 1000.0
        return if (v in 6.0..18.5) v else null
    }

    // ATRV: Điện áp đọc trực tiếp từ chân OBD2 (dự phòng), ví dụ "14.1V"
    fun parseAtrvVoltage(raw: String): Double? {
        if (isErrorResponse(raw)) return null
        val match = ATRV_VOLT_REGEX.find(raw) ?: return null
        val v = match.groupValues[1].toDoubleOrNull() ?: return null
        return if (v in 6.0..18.5) v else null
    }

    // 01 0C: Vòng tua máy RPM = ((A * 256) + B) / 4 (chặn glitch 0xFFFF=16383 RPM)
    fun parseRpm(raw: String): Int? {
        val b = extractBytes(raw, "410C") ?: return null
        if (b.size < 2) return null
        val rpm = ((b[0] * 256) + b[1]) / 4
        return if (rpm in 0..10_000) rpm else null
    }

    // 01 0D: Tốc độ xe (km/h) = A (chặn glitch 0xFF=255 km/h)
    fun parseSpeed(raw: String): Int? {
        val b = extractBytes(raw, "410D") ?: return null
        val spd = b[0]
        return if (spd in 0..240) spd else null
    }

    // 01 04: Tải động cơ (%) = A * 100 / 255
    fun parseEngineLoad(raw: String): Double? {
        val b = extractBytes(raw, "4104") ?: return null
        return b[0] * 100.0 / 255.0
    }

    // 01 11: Vị trí bướm ga (%) = A * 100 / 255
    fun parseThrottle(raw: String): Double? {
        val b = extractBytes(raw, "4111") ?: return null
        return b[0] * 100.0 / 255.0
    }


    // 01 0F: Nhiệt độ khí nạp IAT (°C) = A - 40
    fun parseIntakeTemp(raw: String): Int? {
        val b = extractBytes(raw, "410F") ?: return null
        val c = b[0] - 40
        return if (c in -30..120) c else null
    }

    // 01 0B: Áp suất cổ hút MAP (kPa) = A
    fun parseMapKpa(raw: String): Int? {
        val b = extractBytes(raw, "410B") ?: return null
        return b[0]
    }

    // 01 06 / 01 07: Short/Long Term Fuel Trim (%) = (A - 128) * 100 / 128
    fun parseFuelTrim(raw: String, pidHex: String): Double? {
        val b = extractBytes(raw, "41${pidHex.uppercase()}") ?: return null
        return (b[0] - 128) * 100.0 / 128.0
    }

    // 01 2F: Mức xăng trong bình (%) = A * 100 / 255
    fun parseFuelLevelPct(raw: String): Int? {
        val b = extractBytes(raw, "412F") ?: return null
        return ((b[0] * 100.0) / 255.0).toInt().coerceIn(0, 100)
    }

    // 01 46: Nhiệt độ môi trường bên ngoài xe (°C) = A - 40
    fun parseAmbientTemp(raw: String): Int? {
        val b = extractBytes(raw, "4146") ?: return null
        val c = b[0] - 40
        return if (c in -30..65) c else null
    }

    // 01 01: Trạng thái đèn Check Engine (MIL = bit 7 byte A) & số mã lỗi DTC (bits 0..6)
    fun parseMilAndDtcCount(raw: String): Pair<Boolean, Int>? {
        val b = extractBytes(raw, "4101") ?: return null
        val a = b[0]
        val milOn = (a and 0x80) != 0
        val count = a and 0x7F
        return milOn to count
    }

    /**
     * Giải mã PID mở rộng tùy chỉnh (ví dụ lệnh "221940" -> phản hồi "621940...")
     * và tính toán theo công thức đơn giản như "A-40", "(A*256+B)/10", "A*0.5-40".
     */
    fun parseCustomPid(raw: String, commandHex: String, formula: String): Double? {
        val cleanCmd = commandHex.uppercase().replace(" ", "")
        if (cleanCmd.length < 4) return null
        val mode = cleanCmd.substring(0, 2).toIntOrNull(16) ?: return null
        val respMode = (mode + 0x40).toString(16).uppercase().padStart(2, '0')
        val expectedPrefix = respMode + cleanCmd.substring(2)

        val bytes = extractBytes(raw, expectedPrefix) ?: return null
        val vars = mapOf(
            'A' to (bytes.getOrNull(0)?.toDouble() ?: 0.0),
            'B' to (bytes.getOrNull(1)?.toDouble() ?: 0.0),
            'C' to (bytes.getOrNull(2)?.toDouble() ?: 0.0),
            'D' to (bytes.getOrNull(3)?.toDouble() ?: 0.0),
            'E' to (bytes.getOrNull(4)?.toDouble() ?: 0.0),
            'F' to (bytes.getOrNull(5)?.toDouble() ?: 0.0),
            'G' to (bytes.getOrNull(6)?.toDouble() ?: 0.0),
            'H' to (bytes.getOrNull(7)?.toDouble() ?: 0.0)
        )
        return runCatching { SimpleFormulaEvaluator.evaluate(formula, vars) }.getOrNull()
    }
}

/**
 * Bộ tính toán biểu thức số học nhẹ (hỗ trợ +, -, *, /, dấu ngoặc, biến A/B/C/D).
 */
object SimpleFormulaEvaluator {

    private class Parser(private val expr: String, private val vars: Map<Char, Double>) {
        private var pos = 0

        private fun peek(): Char? = if (pos < expr.length) expr[pos] else null

        fun parseExpression(): Double {
            var value = parseTerm()
            while (true) {
                when (peek()) {
                    '+' -> { pos++; value += parseTerm() }
                    '-' -> { pos++; value -= parseTerm() }
                    else -> return value
                }
            }
        }

        private fun parseTerm(): Double {
            var value = parseFactor()
            while (true) {
                when (peek()) {
                    '*' -> { pos++; value *= parseFactor() }
                    '/' -> {
                        pos++
                        val d = parseFactor()
                        value = if (d == 0.0) 0.0 else value / d
                    }
                    else -> return value
                }
            }
        }

        private fun parseFactor(): Double {
            val ch = peek() ?: return 0.0
            if (ch == '+') { pos++; return parseFactor() }
            if (ch == '-') { pos++; return -parseFactor() }
            if (ch == '(') {
                pos++
                val v = parseExpression()
                if (peek() == ')') pos++
                return v
            }
            if (ch in 'A'..'H') {
                pos++
                return vars[ch] ?: 0.0
            }
            val start = pos
            while (peek()?.let { it.isDigit() || it == '.' } == true) {
                pos++
            }
            return expr.substring(start, pos).toDoubleOrNull() ?: 0.0
        }
    }

    fun evaluate(expression: String, vars: Map<Char, Double>): Double {
        val expr = expression.uppercase().replace(" ", "")
        return Parser(expr, vars).parseExpression()
    }
}
