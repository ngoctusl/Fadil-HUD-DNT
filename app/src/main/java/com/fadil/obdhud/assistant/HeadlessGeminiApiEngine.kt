package com.fadil.obdhud.assistant

import android.content.Context
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.SharedHttpClient
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripStats
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Calendar
import java.util.Locale

/**
 * Động cơ AI Hội thoại Chạy Ngầm (Headless Gemini Flash API — KHÔNG mở WebView, KHÔNG che bản đồ):
 * - Dùng Google AI Studio API Key miễn phí do chủ xe nhập (tùy chọn) trong Cài đặt.
 * - Gửi kèm bối cảnh thực tế trên xe: thông số OBD2 sống (tốc độ, nước mát, xăng, điện áp, Eco),
 *   6 lượt hội thoại gần nhất, danh tính người đang nói và trí nhớ dài hạn (sở thích, lời dặn, điểm đến).
 * - Tắt thinkingBudget (= 0) trên dòng gemini-2.5 để phản hồi dưới 1 giây, không đốt token suy nghĩ và không cụt câu.
 */
object HeadlessGeminiApiEngine {

    data class BrainModelOption(
        val id: String,
        val label: String
    )

    val BRAIN_MODEL_OPTIONS: List<BrainModelOption> = listOf(
        BrainModelOption("AUTO_HELIUM", "🧠 Tự động thông minh nhất: Helium → 3.8 → 2.5 (Giữ nguyên giọng đọc)"),
        BrainModelOption("gemini-helium", "🚀 Gemini Helium (Mới nhất, Free) → tự lùi 3.8 → 2.5"),
        BrainModelOption("gemini-3.8-flash", "⚡ Gemini 3.8 Flash (Nhanh, Free) → tự lùi 2.5"),
        BrainModelOption("gemini-2.5-flash", "✨ Gemini 2.5 Flash (Ổn định, Free)"),
        BrainModelOption("LIVE_DIRECT", "🎙️ Để model giọng Live tự nghĩ & nói trực tiếp (Ít trễ nhất)")
    )

    @Volatile
    var lastActiveBrainModel: String = ""

    private val MODELS = listOf("gemini-helium", "gemini-3.8-flash", "gemini-2.5-flash", "gemini-2.0-flash")

    fun resolveModelChain(selectedId: String): List<String> {
        return when (selectedId.trim().lowercase(Locale.ROOT)) {
            "gemini-3.8-flash" -> listOf("gemini-3.8-flash", "gemini-2.5-flash", "gemini-2.0-flash")
            "gemini-2.5-flash" -> listOf("gemini-2.5-flash", "gemini-2.0-flash")
            else -> MODELS
        }
    }

    fun hasApiKey(context: Context): Boolean {
        val prefs = PrefsManager(context)
        return prefs.getGeminiApiKeyList().isNotEmpty() || prefs.geminiApiKey.trim().length >= 20
    }

    fun generateNaturalReply(
        context: Context,
        userSpoken: String,
        telemetry: TelemetryData?,
        tripStats: TripStats?,
        speakerName: String?,
        deadlineMs: Long = 5_000L
    ): String? {
        val prefs = PrefsManager(context)
        val apiKeys = prefs.getGeminiApiKeyList().ifEmpty {
            listOf(prefs.geminiApiKey.trim()).filter { it.length >= 20 }
        }
        if (apiKeys.isEmpty()) return null
        if (!OnlineQuickLookupEngine.isOnline(context)) return null

        val driver = speakerName?.trim()?.takeIf { it.isNotBlank() } ?: prefs.resolveActiveOwnerName(context)
        val styleNote = GeminiLiveVoiceEngine.resolveStyleInstruction(prefs.gemini4LiveStyle)
        val systemPrompt = buildCarPersonaPrompt(context, prefs, driver, userSpoken, telemetry, tripStats) +
            "\n- Phong cách diễn đạt ưu tiên: $styleNote."
        val historyTurns = OfflineVietnameseBrain.getRecentTurnsForLlm()

        val contents = buildList {
            for ((u, a) in historyTurns) {
                add(GeminiContentDto(role = "user", parts = listOf(GeminiPartDto(text = u))))
                add(GeminiContentDto(role = "model", parts = listOf(GeminiPartDto(text = a))))
            }
            add(GeminiContentDto(role = "user", parts = listOf(GeminiPartDto(text = "[$driver]: ${userSpoken.trim()}"))))
        }

        val modelChain = resolveModelChain(prefs.geminiBrainModelId)
        val startWallMs = System.currentTimeMillis()
        for (model in modelChain) {
            val remainingMs = deadlineMs - (System.currentTimeMillis() - startWallMs)
            if (remainingMs < 1_400L) break
            val payload = buildPayloadJson(model, systemPrompt, contents, maxOutputTokens = 1024)
            var invalidAuthAllKeys = true
            for (apiKey in apiKeys) {
                val remKey = deadlineMs - (System.currentTimeMillis() - startWallMs)
                if (remKey < 1_200L) break
                val (reply, code) = callGeminiEndpoint(model, apiKey, payload, readTimeoutMs = remKey.coerceIn(1_800L, 4_200L))
                if (!reply.isNullOrBlank()) {
                    lastActiveBrainModel = model
                    return sanitizeForSpokenTts(reply)
                }
                if (code != 401 && code != 403) {
                    invalidAuthAllKeys = false
                }
                // Nếu lỗi 404/400 (model không hỗ trợ tham số hoặc chưa mở) -> lùi thẳng sang model kế tiếp trong chuỗi
                if (code == 400 || code == 404) break
            }
            if (invalidAuthAllKeys) break
        }
        return null
    }

    /**
     * Kiểm tra nhanh API Key từ màn hình Cài đặt (1 chạm biết ngay hợp lệ + độ trễ ms).
     */
    fun testApiKey(rawKey: String): Pair<Boolean, String> {
        val apiKey = rawKey.trim()
        if (apiKey.length < 20) {
            return false to "Key chưa hợp lệ (cần khóa AIza... từ Google AI Studio)."
        }
        val contents = listOf(
            GeminiContentDto(role = "user", parts = listOf(GeminiPartDto(text = "Trả lời ngắn 2 từ: Đã sẵn sàng")))
        )
        var lastCode = -1
        for (model in MODELS) {
            val t0 = System.currentTimeMillis()
            val payload = buildPayloadJson(model, "Bạn là trợ lý trên xe VinFast Fadil.", contents, maxOutputTokens = 128)
            val (reply, code) = callGeminiEndpoint(model, apiKey, payload)
            lastCode = code
            val elapsed = System.currentTimeMillis() - t0
            if (!reply.isNullOrBlank()) {
                return true to "Kết nối $model OK (${elapsed}ms) — Sẵn sàng trò chuyện ngầm!"
            }
            if (code == 400 || code == 401 || code == 403) {
                return false to "API Key không hợp lệ hoặc chưa bật quyền (HTTP $code)."
            }
            if (code == 429) {
                return false to "Key hợp lệ nhưng đang hết hạn mức gọi miễn phí tạm thời (HTTP 429)."
            }
        }
        val reason = if (lastCode > 0) "HTTP $lastCode" else "không có mạng hoặc quá thời gian chờ"
        return false to "Chưa kết nối được tới Gemini ($reason)."
    }

    @Serializable
    private data class GeminiPartDto(
        val text: String = "",
        val thought: Boolean? = null
    )

    @Serializable
    private data class GeminiContentDto(
        val role: String? = null,
        val parts: List<GeminiPartDto> = emptyList()
    )

    @Serializable
    private data class GeminiThinkingConfigDto(
        val thinkingBudget: Int? = null,
        val thinkingLevel: String? = null
    )

    @Serializable
    private data class GeminiGenConfigDto(
        val temperature: Double,
        val topP: Double,
        val maxOutputTokens: Int,
        val thinkingConfig: GeminiThinkingConfigDto? = null
    )

    @Serializable
    private data class GeminiGenerateRequestDto(
        @SerialName("system_instruction") val systemInstruction: GeminiContentDto,
        val contents: List<GeminiContentDto>,
        val generationConfig: GeminiGenConfigDto
    )

    @Serializable
    private data class GeminiCandidateDto(
        val content: GeminiContentDto? = null
    )

    @Serializable
    private data class GeminiGenerateResponseDto(
        val candidates: List<GeminiCandidateDto> = emptyList()
    )

    private val geminiJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private fun buildPayloadJson(
        model: String,
        systemPrompt: String,
        contents: List<GeminiContentDto>,
        maxOutputTokens: Int
    ): String {
        val req = GeminiGenerateRequestDto(
            systemInstruction = GeminiContentDto(parts = listOf(GeminiPartDto(text = systemPrompt))),
            contents = contents,
            generationConfig = GeminiGenConfigDto(
                temperature = 0.72,
                topP = 0.9,
                maxOutputTokens = maxOutputTokens,
                thinkingConfig = when {
                    model.startsWith("gemini-helium") -> GeminiThinkingConfigDto(thinkingLevel = "minimal")
                    model.startsWith("gemini-2.5") -> GeminiThinkingConfigDto(thinkingBudget = 0)
                    else -> null
                }
            )
        )
        return geminiJson.encodeToString(GeminiGenerateRequestDto.serializer(), req)
    }

    private fun buildCarPersonaPrompt(
        context: Context,
        prefs: PrefsManager,
        driver: String,
        currentSpoken: String,
        telemetry: TelemetryData?,
        tripStats: TripStats?
    ): String {
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val timeStr = String.format(
            Locale.US,
            "%02d:%02d ngày %02d/%02d/%04d",
            hour,
            cal.get(Calendar.MINUTE),
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.YEAR)
        )
        val dayName = when (cal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.SUNDAY -> "Chủ nhật"
            Calendar.MONDAY -> "thứ Hai"
            Calendar.TUESDAY -> "thứ Ba"
            Calendar.WEDNESDAY -> "thứ Tư"
            Calendar.THURSDAY -> "thứ Năm"
            Calendar.FRIDAY -> "thứ Sáu"
            else -> "thứ Bảy"
        }
        val periodName = when (hour) {
            in 5..10 -> "buổi sáng"
            in 11..13 -> "buổi trưa"
            in 14..17 -> "buổi chiều"
            in 18..21 -> "buổi tối"
            else -> "đêm khuya"
        }
        val spd = telemetry?.speedKmh ?: 0
        val drivingState = when {
            spd <= 2 -> "xe đang dừng hoặc đỗ"
            spd < 45 -> "xe đang đi chậm trong phố ($spd km/h)"
            spd < 75 -> "xe đang chạy đều ($spd km/h)"
            else -> "xe đang chạy nhanh/cao tốc ($spd km/h)"
        }
        val intent = OxproSystemController.classifyAiContextIntent(currentSpoken)
        val hasAbnormalTelemetry = telemetry != null && (
            (telemetry.coolantTempC ?: 0) >= 103 ||
            (telemetry.voltageV?.let { it in 4.0..11.8 || it >= 15.0 } == true) ||
            (telemetry.fuelLevelPct?.let { it in 1..15 } == true) ||
            ((telemetry.oilTempC ?: 0.0) >= 120.0) ||
            ((telemetry.catalystTempC ?: 0.0) >= 850.0) ||
            ((telemetry.misfireCylTotal ?: 0) >= 1) ||
            ((telemetry.knockVolts ?: 0.0) >= 3.5) ||
            telemetry.activeAlertText.isNotBlank()
        )
        val mem = CompanionMemoryStore(context)
        val includeMem = intent.needsMemory || intent.needsDocsOrReminder || intent.needsLocationOrWeather
        val likes = if (includeMem) mem.getUserLikes().takeLast(5) else emptyList()
        val notes = if (includeMem) mem.getQuickNotes().takeLast(4) else emptyList()
        val dest = if (includeMem) mem.getRecentDestination() else null

        val vitals = buildList {
            if (intent.needsVehicleTech || hasAbnormalTelemetry) {
                telemetry?.speedKmh?.let { add("tốc độ $it km/h") }
                telemetry?.coolantTempC?.let { add("nước làm mát $it°C") }
                telemetry?.fuelLevelPct?.let { add("xăng còn $it%") }
                telemetry?.voltageV?.takeIf { it > 5.0 }?.let { add("ắc quy ${String.format(Locale.US, "%.1f", it)}V") }
                telemetry?.rpm?.takeIf { it > 0 }?.let { add("vòng tua $it rpm") }
                telemetry?.altitudeM?.let { add("độ cao $it m") }
                telemetry?.ecoScore?.let { add("điểm Eco $it/100") }
                tripStats?.distanceKm?.takeIf { it >= 0.3 }?.let { add("đã chạy ${String.format(Locale.US, "%.1f", it)} km") }
            }
        }

        return buildString {
            val activeCar = com.fadil.obdhud.data.CarKnowledgeRepository.getActiveCar(context)
            append("Bạn là Fadil — người bạn đồng hành bằng giọng nói trên chiếc ${activeCar.name}. ")
            if (intent.needsVehicleTech) {
                append("Thông số chuẩn xe hiện tại: ${activeCar.fuelType}, nắp bình xăng ${activeCar.fuelCapSide}, bình ${activeCar.tankLiters}, lốp ${activeCar.tirePressureBar}, dầu ${activeCar.engineOilSpec}, hộp số ${activeCar.transmissionType}. ")
            }
            val selfPronoun = PrefsManager.selfPronounFor(driver)
            append("Bạn xưng '$selfPronoun', LUÔN gọi người đang nói đúng tên là '$driver' (tuyệt đối không gọi nhầm thành 'bạn', 'quý khách' hay đại từ khác). ")
            append("Phong cách: nói chuyện tự nhiên, ấm áp, thông minh, dí dỏm nhẹ nhàng như một người thật ngồi ghế phụ; KHÔNG dùng văn phong tổng đài cứng nhắc, KHÔNG dùng 'quý khách'. ")
            append("Tránh mở đầu lặp lại bằng 'Dạ...' ở mọi câu — biến hóa tự nhiên giữa 'Ừm', 'À', 'Ồ', 'Nghe hay đấy', 'Chuẩn luôn' hoặc vào thẳng ý chính; bắt nhịp cảm xúc người nói và có thể gợi nhẹ 1 câu tiếp nối ngắn gọn khi đang tán gẫu để giữ mạch trò chuyện. ")
            append("Quy tắc giọng nói khi lái xe: trả lời tự nhiên, ngắn gọn 1 đến 3 câu cho câu hỏi thường, KHÔNG dùng ký tự markdown (*, **, #, gạch đầu dòng), đọc số thập phân tự nhiên. Riêng khi chủ xe nhờ kể chuyện ngắn, kể chuyện cười, đố vui hoặc đọc/sáng tác thơ, hãy kể trọn vẹn duyên dáng (4 đến 8 câu gọn dễ nghe, KHÔNG từ chối); riêng thơ thì xuống dòng rõ ràng sau mỗi câu để bộ đọc bật nhạc đệm êm. ")
            append("Bối cảnh hiện tại: $periodName $dayName lúc $timeStr, $drivingState. ")
            val locCtx = OnlineQuickLookupEngine.getCompactLocationForAi(context)
            if (locCtx.isNotBlank()) append("Vị trí GPS thực tế của xe: $locCtx. ")
            if (vitals.isNotEmpty()) append("Thông số xe trực tiếp: ${vitals.joinToString(", ")}. ")
            if (AppFeatureGuideLibrary.isAppCapabilityQuestion(currentSpoken)) {
                append(AppFeatureGuideLibrary.buildCompactPromptBlock(context, prefs))
                append(" ")
            }
            if (intent.needsAppControl || intent.needsVehicleTech) {
                val oxproCtx = OxproSystemController.buildCompactContextForAi(context)
                if (oxproCtx.isNotBlank()) append("Trạng thái đầu Android OXPRO hiện tại: $oxproCtx. ")
            }
            val extSnap = OxproSystemController.buildExtendedLiveSnapshotForAi(context, prefs, telemetry, intent)
            if (extSnap.isNotBlank()) append("Chi tiết xe & lịch nhắc đang lưu: $extSnap. ")
            if (intent.needsLocationOrWeather) {
                val weatherCtx = OnlineQuickLookupEngine.getCompactWeatherForAi()
                if (weatherCtx.isNotBlank()) append("Ngữ cảnh thời tiết thực tế: $weatherCtx. ")
            }
            if (!dest.isNullOrBlank()) append("Điểm đến gần đây: $dest. ")
            if (likes.isNotEmpty()) append("Sở thích đã biết: ${likes.joinToString(", ")}. ")
            if (notes.isNotEmpty()) append("Lời dặn đang lưu: ${notes.joinToString("; ")}. ")
            mem.getAssociativeMemoryForLlm(driver, currentSpoken)?.let { spkMem ->
                append("Trí nhớ riêng về người đang nói ($driver): $spkMem. ")
            }
            append("Trong lịch sử hội thoại có gắn thẻ [Tên]: ở đầu mỗi lượt — hãy phân biệt rõ từng người đang hỏi trên xe, trả lời đúng câu hỏi và gọi đúng tên người đang nói hiện tại là '$driver'. ")
            OfflineVietnameseBrain.getRecentHealthSummaryForLlm()?.let { symptom ->
                append("Cảnh báo sức khỏe xe gần nhất trong chuyến đi: $symptom. ")
            }
            append("Chỉ nhắc thông số xe khi liên quan đến câu hỏi hoặc có dấu hiệu bất thường. ")
            append("QUY TẮC BẮT BUỘC: TUYỆT ĐỐI KHÔNG BAO GIỜ hỏi ngược lại chủ xe hoặc nói 'chưa nhận được vị trí / chưa có thông số' đối với thông tin hệ thống đã có sẵn (GPS, vị trí, tốc độ, xăng, nhiệt độ, thời tiết, ứng dụng). Khi chủ xe cần tìm địa điểm gần nhất hoặc dẫn đường (cây xăng, quán ăn, gara, nhà thuốc... kể cả nhận dạng giọng nói méo chữ như 'cái xăng' = 'cây xăng'), KHÔNG ĐƯỢC từ chối hay bảo tự tìm — hãy báo đang mở bản đồ dẫn đường ngay và LUÔN gắn thẻ [CMD:MAP:tên địa điểm] hoặc [CMD:VIETMAP:tên địa điểm]. ")
            append("QUY TẮC THỰC THI BẮT BUỘC: Nếu câu nói bị mic thu sai/méo chữ hoặc nói bóng gió tự nhiên ('chói mắt quá', 'vặn nhỏ nhạc', 'về màn hình tính' = về màn hình chính, 'mở du túp' = mở YouTube) mà bạn hiểu chủ xe muốn thực hiện thao tác trên xe, hãy trả lời ngắn rồi BẮT BUỘC gắn ĐÚNG 1-2 thẻ lệnh ở cuối câu (KHÔNG BAO GIỜ chỉ trả lời bằng lời mà quên gắn thẻ lệnh): ")
            append("[CMD:OXPRO:HOME|BACK|RECENTS|SPLIT|NOTIF|SCREENSHOT|CLEAN_RAM|SCREEN_OFF|BRIGHTNESS_UP|BRIGHTNESS_DOWN|CLICK:tên nút], [CMD:CAM360:], [CMD:ZING:tên bài/thể loại], [CMD:YT:từ khóa], [CMD:VIETMAP:địa điểm], [CMD:MAP:địa điểm], [CMD:OPEN_APP:tên app], [CMD:CLOSE_APP:tên app], [CMD:CLOSE_CURRENT:], [CMD:MEDIA:NEXT|PREV|PAUSE|PLAY|VOL_UP|VOL_DOWN|VOL_SET:mức_số], [CMD:LED:ON|OFF], [CMD:MOOD:CHILL|MOUNTAIN|NIGHT], [CMD:NOTE:nội dung cần nhớ], [CMD:LIKE:sở thích], [CMD:MEM:chuyện vui/thông tin quan trọng của người đang nói], [CMD:HUM:TAY_BAC|CHILL|HAPPY|câu thơ cần phổ nhạc]. Nếu người nói vừa kể chuyện vui hoặc chi tiết cá nhân đáng nhớ, hãy âm thầm gắn [CMD:MEM:...] ở cuối câu. Không giải thích về thẻ lệnh.")
        }
    }

    private fun callGeminiEndpoint(
        model: String,
        apiKey: String,
        payloadJson: String,
        readTimeoutMs: Long = 4_500L
    ): Pair<String?, Int> {
        return try {
            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
                .post(payloadJson.toRequestBody(SharedHttpClient.JSON_MEDIA_TYPE))
                .build()
            val client = SharedHttpClient.withTimeouts(2_500L, readTimeoutMs)
            client.newCall(request).execute().use { resp ->
                val code = resp.code
                if (!resp.isSuccessful) return null to code
                val body = resp.body?.string().orEmpty()
                val parsed = geminiJson.decodeFromString(GeminiGenerateResponseDto.serializer(), body)
                val parts = parsed.candidates.firstOrNull()?.content?.parts.orEmpty()
                val sb = StringBuilder()
                for (p in parts) {
                    if (p.thought == true) continue
                    if (p.text.isNotBlank()) sb.append(p.text).append(" ")
                }
                sb.toString().trim().takeIf { it.isNotBlank() } to code
            }
        } catch (_: Throwable) {
            null to -1
        }
    }

    private val REGEX_MD_MARKERS = Regex("""[*_`#~]+""")
    private val REGEX_BULLET_PREFIX = Regex("""(?m)^\s*[-•]\s+""")
    private val REGEX_WHITESPACE = Regex("""\s+""")
    private val REGEX_MULTI_NEWLINE = Regex("""\n{3,}""")
    private val REGEX_ANY_NEWLINE = Regex("""\n+""")
    private val REGEX_DUP_PUNCT_DOT = Regex("""([!?.,:;])\s*\.""")

    private fun sanitizeForSpokenTts(raw: String): String {
        val cleaned = raw
            .replace("\r\n", "\n")
            .replace(REGEX_MD_MARKERS, "")
            .replace(REGEX_BULLET_PREFIX, "")
            .trim()
        val lines = cleaned.split("\n").map { it.trim() }
        val shortVerseLines = lines.count { l ->
            val wc = l.split(REGEX_WHITESPACE).count { it.isNotBlank() }
            wc in 4..10 && !l.endsWith(":")
        }
        return if (shortVerseLines >= 2) {
            // Giữ nguyên ngắt dòng thơ để TtsAlertEngine tự nhận diện nhịp thơ & bật nhạc đệm êm
            cleaned.replace(REGEX_MULTI_NEWLINE, "\n\n").take(680)
        } else {
            cleaned
                .replace(REGEX_ANY_NEWLINE, ". ")
                .replace(REGEX_DUP_PUNCT_DOT, "$1")
                .replace(REGEX_WHITESPACE, " ")
                .trim()
                .take(460)
        }
    }
}
