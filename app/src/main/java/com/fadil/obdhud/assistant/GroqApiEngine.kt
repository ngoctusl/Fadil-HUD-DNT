package com.fadil.obdhud.assistant

import android.content.Context
import com.fadil.obdhud.data.CarKnowledgeRepository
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Động cơ Groq AI siêu tốc (< 0.4s) hỗ trợ xoay vòng nhiều API Key (gsk_...) & nhiều model dự phòng:
 * - Tự động xoay vòng đều tải qua danh sách key người dùng nhập trong Cài đặt (không hardcode key trong mã nguồn).
 * - Khi 1 cặp (key, model) gặp 429 (chạm giới hạn phút/ngày) -> tự gắn cooldown thông minh (đọc Retry-After hoặc 6h nếu hết hạn mức ngày)
 *   và nhảy ngay sang key/model kế tiếp trong cùng 1 lượt hỏi.
 * - Mang theo đầy đủ thông số sống của xe Fadil 2019 (OBD2, chuyến đi, thời tiết GPS, OXPRO) và hỗ trợ thẻ lệnh [CMD:...].
 */
object GroqApiEngine {

    private const val ENDPOINT_CHAT = "https://api.groq.com/openai/v1/chat/completions"
    const val DEFAULT_MODEL = "qwen/qwen3.8-27b"

    private val FALLBACK_MODELS = listOf(
        "qwen/qwen3.8-27b",
        "openai/gpt-oss-120b",
        "openai/gpt-oss-20b",
        "llama-3.3-70b-versatile",
        "llama-3.1-8b-instant"
    )

    private val REGEX_THINK_BLOCK = Regex("""(?is)<think>.*?</think>""")
    private val REGEX_WHITESPACE = Regex("""\s+""")

    // Key: "keyHash|model" -> epochMs hết hạn cooldown
    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val roundRobinCursor = AtomicInteger(0)

    fun hasApiKey(context: Context): Boolean {
        val prefs = PrefsManager(context)
        return prefs.groqEnabled && prefs.getGroqApiKeyList().isNotEmpty()
    }

    fun maskKey(key: String): String {
        val k = key.trim()
        return if (k.length <= 12) k else "${k.take(8)}...${k.takeLast(5)}"
    }

    fun parseKeysFromRaw(raw: String): List<String> {
        val out = linkedSetOf<String>()
        raw.split('\n', '\r', ',', ';', ' ', '\t')
            .map { it.trim().trim('"', '\'') }
            .filter { it.startsWith("gsk_") && it.length >= 20 }
            .forEach { out.add(it) }
        return out.toList()
    }

    fun generateNaturalReply(
        context: Context,
        userSpoken: String,
        telemetry: TelemetryData?,
        tripStats: TripStats?,
        speakerName: String?,
        deadlineMs: Long = 5_500L,
        maxAttempts: Int = 2
    ): String? {
        val prefs = PrefsManager(context)
        if (!prefs.groqEnabled) return null
        val keys = prefs.getGroqApiKeyList()
        if (keys.isEmpty()) return null
        if (!OnlineQuickLookupEngine.isOnline(context)) return null

        val primaryModel = prefs.groqPrimaryModel.trim().ifBlank { DEFAULT_MODEL }
        val models = buildList {
            add(primaryModel)
            FALLBACK_MODELS.forEach { if (!it.equals(primaryModel, ignoreCase = true)) add(it) }
        }

        val driver = speakerName?.trim()?.takeIf { it.isNotBlank() } ?: prefs.resolveActiveOwnerName(context)
        val systemPrompt = buildCarSystemPrompt(context, prefs, driver, userSpoken, telemetry, tripStats)
        val historyTurns = OfflineVietnameseBrain.getRecentTurnsForLlm().takeLast(8)

        val messages = buildList {
            add(GroqMessageDto(role = "system", content = systemPrompt))
            for ((u, a) in historyTurns) {
                if (u.isNotBlank()) add(GroqMessageDto(role = "user", content = u))
                if (a.isNotBlank()) add(GroqMessageDto(role = "assistant", content = a))
            }
            add(GroqMessageDto(role = "user", content = "[$driver]: $userSpoken"))
        }

        // Xây danh sách ứng viên xoay vòng đều qua các key trước, sau đó mới đổi model dự phòng
        val startIdx = Math.floorMod(roundRobinCursor.getAndIncrement(), keys.size)
        val candidates = mutableListOf<Pair<String, String>>()
        for (model in models) {
            for (offset in keys.indices) {
                val k = keys[(startIdx + offset) % keys.size]
                candidates.add(k to model)
            }
        }

        val startWallMs = System.currentTimeMillis()
        var attempts = 0
        for ((apiKey, model) in candidates) {
            val curNow = System.currentTimeMillis()
            val remainingMs = deadlineMs - (curNow - startWallMs)
            if (remainingMs < 1_500L) break
            val bucketId = "${apiKey.hashCode()}|$model"
            val blockedUntil = cooldownUntilMs[bucketId] ?: 0L
            if (curNow < blockedUntil) continue

            attempts++
            val callTimeout = remainingMs.coerceIn(2_000L, 4_500L).toInt()
            val res = callChatCompletion(apiKey, model, messages, timeoutMs = callTimeout)
            if (!res.reply.isNullOrBlank()) {
                return res.reply
            }
            val errNow = System.currentTimeMillis()
            when (res.httpCode) {
                429 -> {
                    val bodyLow = res.errorBody.lowercase(Locale.ROOT)
                    val isDailyCap = bodyLow.contains("per day") || bodyLow.contains("daily") ||
                        bodyLow.contains("rpd") || bodyLow.contains("tpd")
                    val waitMs = if (isDailyCap) {
                        6L * 3_600_000L
                    } else {
                        ((res.retryAfterSec ?: 65L).coerceIn(15L, 300L)) * 1_000L
                    }
                    cooldownUntilMs[bucketId] = errNow + waitMs
                }
                401, 403 -> {
                    // Key sai hoặc bị thu hồi -> khóa toàn bộ model trên key này trong 1 giờ
                    val blockExp = errNow + 3_600_000L
                    for (m in models) {
                        cooldownUntilMs["${apiKey.hashCode()}|$m"] = blockExp
                    }
                }
                404 -> {
                    // Model không tồn tại / đã ngừng hỗ trợ -> khóa model này trên TẤT CẢ key để nhảy ngay sang model dự phòng
                    val blockExp = errNow + 3_600_000L
                    for (k in keys) {
                        cooldownUntilMs["${k.hashCode()}|$model"] = blockExp
                    }
                }
                500, 502, 503, 504 -> {
                    // Máy chủ model quá tải -> tạm bỏ qua model này trên tất cả key trong 2 phút để chuyển model khác ngay
                    val blockExp = errNow + 120_000L
                    for (k in keys) {
                        cooldownUntilMs["${k.hashCode()}|$model"] = blockExp
                    }
                }
            }
            if (attempts >= maxAttempts) break
        }
        return null
    }

    /**
     * Kiểm tra toàn bộ danh sách Groq API Key trong Cài đặt.
     * Trả về Pair(có ít nhất 1 key hoạt động, chuỗi thông báo chi tiết).
     */
    fun testAllKeys(rawKeys: String, primaryModel: String): Pair<Boolean, String> {
        val keys = parseKeysFromRaw(rawKeys)
        if (keys.isEmpty()) {
            return false to "Chưa có Groq API Key hợp lệ (bắt đầu bằng gsk_...)."
        }
        val model = primaryModel.trim().ifBlank { DEFAULT_MODEL }
        val pingMessages = listOf(
            GroqMessageDto(role = "user", content = "Trả lời đúng 1 chữ: OK")
        )

        var okCount = 0
        val errNotes = mutableListOf<String>()
        for ((idx, key) in keys.withIndex()) {
            val res = callChatCompletion(key, model, pingMessages, maxTokens = 16, timeoutMs = 6_000)
            if (!res.reply.isNullOrBlank()) {
                okCount++
            } else {
                val reason = when (res.httpCode) {
                    401, 403 -> "sai/bị khóa"
                    429 -> "đang chạm hạn mức 429"
                    404 -> "model không tồn tại"
                    else -> "lỗi ${res.httpCode}"
                }
                errNotes.add("#${idx + 1} (${maskKey(key)}): $reason")
            }
        }
        return if (okCount > 0) {
            val extra = if (errNotes.isNotEmpty()) " • Lỗi: ${errNotes.joinToString("; ")}" else ""
            true to "Hoạt động $okCount/${keys.size} key ($model)$extra"
        } else {
            false to "0/${keys.size} key kết nối được: ${errNotes.joinToString("; ")}"
        }
    }

    @Serializable
    private data class GroqMessageDto(
        val role: String,
        val content: String = ""
    )

    @Serializable
    private data class GroqChatRequestDto(
        val model: String,
        val messages: List<GroqMessageDto>,
        val temperature: Double = 0.6,
        @SerialName("max_tokens") val maxTokens: Int = 260
    )

    @Serializable
    private data class GroqChoiceDto(
        val message: GroqMessageDto? = null
    )

    @Serializable
    private data class GroqChatResponseDto(
        val choices: List<GroqChoiceDto> = emptyList()
    )

    private val groqJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private data class CallResult(
        val httpCode: Int,
        val reply: String? = null,
        val errorBody: String = "",
        val retryAfterSec: Long? = null
    )

    private fun callChatCompletion(
        apiKey: String,
        model: String,
        messages: List<GroqMessageDto>,
        maxTokens: Int = 260,
        timeoutMs: Int = 4_500
    ): CallResult {
        return try {
            val payload = groqJson.encodeToString(
                GroqChatRequestDto.serializer(),
                GroqChatRequestDto(
                    model = model,
                    messages = messages,
                    temperature = 0.6,
                    maxTokens = maxTokens
                )
            )
            val request = Request.Builder()
                .url(ENDPOINT_CHAT)
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .post(payload.toRequestBody(SharedHttpClient.JSON_MEDIA_TYPE))
                .build()

            val client = SharedHttpClient.withTimeouts(2_500L, timeoutMs.toLong())
            client.newCall(request).execute().use { resp ->
                val code = resp.code
                val retryAfter = resp.header("Retry-After")?.trim()?.toLongOrNull()
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val parsed = groqJson.decodeFromString(GroqChatResponseDto.serializer(), body)
                    val rawContent = parsed.choices.firstOrNull()?.message?.content.orEmpty()
                    val cleaned = cleanModelText(rawContent)
                    CallResult(code, reply = cleaned.ifBlank { null })
                } else {
                    CallResult(code, errorBody = body.take(300), retryAfterSec = retryAfter)
                }
            }
        } catch (t: Throwable) {
            CallResult(-1, errorBody = t.message.orEmpty())
        }
    }

    private fun cleanModelText(raw: String): String {
        val noThink = REGEX_THINK_BLOCK.replace(raw, " ")
        return REGEX_WHITESPACE.replace(noThink, " ").trim()
    }

    private fun buildCarSystemPrompt(
        context: Context,
        prefs: PrefsManager,
        driver: String,
        userSpoken: String,
        telemetry: TelemetryData?,
        tripStats: TripStats?
    ): String {
        val self = PrefsManager.selfPronounFor(driver)
        val intent = OxproSystemController.classifyAiContextIntent(userSpoken)
        val cal = Calendar.getInstance()
        val dayName = when (cal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.SUNDAY -> "Chủ nhật"
            Calendar.MONDAY -> "Thứ Hai"
            Calendar.TUESDAY -> "Thứ Ba"
            Calendar.WEDNESDAY -> "Thứ Tư"
            Calendar.THURSDAY -> "Thứ Năm"
            Calendar.FRIDAY -> "Thứ Sáu"
            else -> "Thứ Bảy"
        }
        val dateStr = String.format(
            Locale.US,
            "%s %02d/%02d/%04d %02d:%02d",
            dayName,
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.YEAR),
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE)
        )
        // Gói lõi siêu gọn (luôn có): ngày giờ, GPS, tốc độ, cảnh báo bất thường
        val carParts = mutableListOf("Thời gian $dateStr")
        val locCtx = OnlineQuickLookupEngine.getCompactLocationForAi(context)
        if (locCtx.isNotBlank()) carParts.add("Vị trí xe: $locCtx")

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
        if (telemetry != null) {
            telemetry.speedKmh?.let { carParts.add("Tốc độ $it km/h") }
            if (intent.needsVehicleTech || hasAbnormalTelemetry) {
                telemetry.rpm?.let { carParts.add("RPM $it") }
                telemetry.coolantTempC?.let { carParts.add("Nước mát $it°C") }
                telemetry.voltageV?.takeIf { it > 4.0 }?.let { carParts.add(String.format(Locale.US, "Ắc quy %.1fV", it)) }
                telemetry.fuelLevelPct?.let { carParts.add("Xăng $it%") }
                telemetry.altitudeM?.let { carParts.add("Cao độ ${it}m") }
                carParts.add("Sức khỏe xe ${telemetry.vehicleHealthScore}/100")
            }
        }
        if (intent.needsVehicleTech && tripStats != null && tripStats.distanceKm > 0.05) {
            carParts.add(String.format(Locale.US, "Chuyến %.1fkm (%d phút)", tripStats.distanceKm, tripStats.durationSec / 60))
        }
        if (intent.needsAppControl) {
            if (AppFeatureGuideLibrary.isAppCapabilityQuestion(userSpoken)) carParts.add(AppFeatureGuideLibrary.buildCompactPromptBlock(context, prefs))
            val oxproCtx = runCatching { OxproSystemController.buildCompactContextForAi(context) }.getOrDefault("")
            if (oxproCtx.isNotBlank()) carParts.add("Đầu OXPRO: $oxproCtx")
            runCatching {
                val upSt = com.fadil.obdhud.updater.AppUpdater.state.value
                val curV = com.fadil.obdhud.BuildConfig.VERSION_NAME
                val upText = when (upSt.phase) {
                    com.fadil.obdhud.updater.UpdatePhase.DOWNLOADING -> "App v$curV (đang tải v${upSt.release?.versionName ?: ""} ${upSt.progressPercent}%)"
                    com.fadil.obdhud.updater.UpdatePhase.READY_TO_INSTALL -> "App v$curV (đã tải xong v${upSt.release?.versionName ?: ""}, sẵn sàng cài đặt)"
                    com.fadil.obdhud.updater.UpdatePhase.AVAILABLE -> "App v$curV (có bản mới v${upSt.release?.versionName ?: ""})"
                    else -> "App v$curV"
                }
                carParts.add(upText)
            }
            val installedApps = runCatching { CarAppLauncher.getCompactInstalledAppList(context, 25) }.getOrDefault("")
            if (installedApps.isNotBlank()) carParts.add("App đang cài: $installedApps")
        } else {
            runCatching { OxproSystemController.getCurrentForegroundApp(context) }
                .getOrNull()?.let { carParts.add("Đang mở ${it.second}") }
        }
        val extSnap = runCatching {
            OxproSystemController.buildExtendedLiveSnapshotForAi(context, prefs, telemetry, intent)
        }.getOrDefault("")
        if (extSnap.isNotBlank()) carParts.add(extSnap)

        if (intent.needsLocationOrWeather) {
            val weather = OnlineQuickLookupEngine.getCompactWeatherForAi()
            if (weather.isNotBlank()) carParts.add("Thời tiết: $weather")
        }
        if (intent.needsMemory || intent.needsDocsOrReminder || intent.needsLocationOrWeather) {
            runCatching {
                val mem = CompanionMemoryStore(context)
                val likes = mem.getUserLikes().takeLast(5)
                val notes = mem.getQuickNotes().takeLast(4)
                val dest = mem.getRecentDestination()
                if (!dest.isNullOrBlank()) carParts.add("Điểm đến gần đây: $dest")
                if (likes.isNotEmpty()) carParts.add("Sở thích: ${likes.joinToString(", ")}")
                if (notes.isNotEmpty()) carParts.add("Lời dặn: ${notes.joinToString("; ")}")
            }
        }

        val activeCar = CarKnowledgeRepository.getActiveCar(context)
        val carSpecLine = if (intent.needsVehicleTech) {
            "Thông số chuẩn xe: ${activeCar.fuelType}, nắp xăng ${activeCar.fuelCapSide}, bình ${activeCar.tankLiters}, lốp ${activeCar.tirePressureBar}, dầu ${activeCar.engineOilSpec}, hộp số ${activeCar.transmissionType}. "
        } else ""
        // LUÔN gửi đầy đủ bảng thẻ [CMD:...] ở MỌI lượt hỏi: ngay cả khi mic thu sai chữ làm bộ lọc cục bộ trượt,
        // Groq AI hiểu đúng ý chủ xe vẫn PHẢI gắn đúng thẻ lệnh để xe thực thi thật, tuyệt đối không chỉ trả lời suông!
        val cmdGuide = "QUY TẮC THỰC THI BẮT BUỘC: Nếu câu bị mic thu sai/méo chữ nhưng bạn hiểu chủ xe muốn điều khiển xe, mở/đóng app, về màn hình chính, dẫn đường, bật/đổi/tắt nhạc hoặc chỉnh màn hình, hãy trả lời ngắn rồi BẮT BUỘC gắn 1-2 thẻ lệnh ở cuối câu (KHÔNG BAO GIỜ chỉ trả lời bằng lời mà quên thẻ lệnh; chỉ ghi 2-5 từ khóa gọn): " +
            "[CMD:OXPRO:HOME|BACK|RECENTS|SPLIT|SCREEN_OFF|BRIGHTNESS_UP|BRIGHTNESS_DOWN|CLEAN_RAM], [CMD:CAM360:], " +
            "[CMD:VIETMAP:địa điểm], [CMD:MAP:địa điểm], [CMD:ZING:từ khóa nhạc], [CMD:YT:từ khóa], " +
            "[CMD:OPEN_APP:tên app], [CMD:CLOSE_APP:tên app], [CMD:CLOSE_CURRENT:], " +
            "[CMD:MEDIA:NEXT|PREV|PAUSE|PLAY|VOL_UP|VOL_DOWN|VOL_SET:mức_số], [CMD:LED:ON|OFF], [CMD:MOOD:CHILL|MOUNTAIN|NIGHT], [CMD:NOTE:nội dung]."

        return "Bạn là trợ lý giọng nói tiếng Việt trên ô tô ${activeCar.name} (đầu OXPRO X360). " +
            carSpecLine +
            "Tự xưng '$self', gọi người đang hỏi là '$driver'. Trả lời tiếng Việt tự nhiên, ấm áp, ngắn gọn 1-3 câu cho câu hỏi thường (riêng khi được nhờ kể chuyện ngắn, kể chuyện cười, đọc thơ hay đố vui thì kể trọn vẹn 4-7 câu thật duyên dáng, KHÔNG từ chối), KHÔNG markdown, KHÔNG emoji, KHÔNG <think>. " +
            (if (prefs.simpleBeginnerModeEnabled) "Chủ xe không rành kỹ thuật: dùng từ đời thường, tránh thuật ngữ OBD2/ECT/STFT trừ khi được hỏi kỹ. " else "") +
            "Dữ liệu hiện tại: ${carParts.joinToString(", ")}. " +
            "QUY TẮC BẮT BUỘC: KHÔNG BAO GIỜ hỏi ngược lại chủ xe hoặc nói 'chưa có vị trí / chưa biết thông số' với dữ liệu hệ thống đã có. Khi cần tìm địa điểm gần nhất hay dẫn đường (kể cả ASR nghe nhầm như 'cái xăng' = 'cây xăng'), KHÔNG từ chối — báo đang mở bản đồ ngay và gắn [CMD:VIETMAP:địa điểm] hoặc [CMD:MAP:địa điểm]. " +
            "Tự hiểu lỗi chính tả ASR ('cái xăng' = cây xăng, 'việt mép' = Vietmap Live, 'rinh mp3' = Zing MP3, 'iu túp' = YouTube). " +
            cmdGuide
    }
}
