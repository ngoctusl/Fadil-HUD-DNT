package com.fadil.obdhud.assistant

import android.content.Context
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripStats
import org.json.JSONArray
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bộ não Hội thoại & Hỏi đáp Tiếng Việt 100% OFFLINE (< 5ms) cho VinFast Fadil 2019 & OXPRO X360:
 * - Hoạt động hoàn toàn không cần mạng & không cần mở tab trình duyệt.
 * - Hỗ trợ: thông số xe thời gian thực, đồng hồ/lịch, bảo dưỡng, kỹ thuật Fadil 2019, đèn báo lỗi táp-lô,
 *   xử lý sự cố trên đường, luật giao thông, lái đèo dốc, tính nhẩm/quy đổi/chia tiền/ước lượng xăng,
 *   trò chơi đố vui đa lượt có chấm đáp án, kho 46+ chủ đề trò chuyện đời thường với khớp mờ chịu lỗi mic.
 * - CHỈ trả về `null` (chuyển sang Gemini WebView) khi người dùng thực sự yêu cầu tra mạng / tin tức thời gian thực.
 */
object OfflineVietnameseBrain {

    private data class ChatTopic(
        val id: String,
        val followUpTopic: String,
        val triggers: List<String>,
        val replies: List<String>
    )

    private data class RiddleItem(
        val question: String,
        val answerText: String,
        val answerKeywords: List<String>
    )

    private val RIDDLES = listOf(
        RiddleItem(
            "Con gì càng chạy càng đứng yên một chỗ ạ?",
            "Đáp án là cái đồng hồ đó {driver} ạ, kim chạy liên tục mà máy vẫn đứng yên!",
            listOf("dong ho", "kim dong ho")
        ),
        RiddleItem(
            "Cái gì của mình nhưng người khác lại dùng nhiều hơn mình ạ?",
            "Đáp án là cái tên của mình đó {driver} ơi!",
            listOf("ten", "cai ten")
        ),
        RiddleItem(
            "Cái gì có bốn bánh mà không bao giờ chạy trên đường?",
            "Đáp án là chiếc bánh chưng, bánh tét hoặc cái bàn có bốn chân bánh xe... đùa thôi, đáp án kinh điển là xe đồ chơi hết pin hoặc xe đang đỗ ạ!",
            listOf("xe do choi", "xe dang do", "banh")
        ),
        RiddleItem(
            "Con gì đầu dê mình ốc ạ?",
            "Đáp án là con dốc đó {driver} ạ — đầu chữ Dê, mình chữ Ốc, đi Tây Bắc gặp suốt luôn!",
            listOf("con doc", "doc")
        ),
        RiddleItem(
            "Cái gì càng rửa càng bẩn ạ?",
            "Đáp án là nước đó {driver} ạ, rửa đồ càng nhiều nước càng bẩn!",
            listOf("nuoc")
        ),
        RiddleItem(
            "Bệnh gì bác sĩ bó tay ạ?",
            "Đáp án là bệnh gãy tay đó {driver} ơi!",
            listOf("gay tay", "benh gay tay")
        ),
        RiddleItem(
            "Cái gì đi nằm, đứng nằm, ngủ cũng nằm, chỉ có lúc nhảy mới đứng ạ?",
            "Đáp án là bàn chân đó {driver} ạ!",
            listOf("ban chan", "chan")
        ),
        RiddleItem(
            "Lịch nào dài nhất ạ?",
            "Đáp án là lịch sử đó {driver} ơi!",
            listOf("lich su")
        ),
        RiddleItem(
            "Quần gì rộng nhất ạ?",
            "Đáp án là quần đảo đó {driver} ạ!",
            listOf("quan dao")
        ),
        RiddleItem(
            "Cái gì có cổ nhưng không có miệng ạ?",
            "Đáp án là cái áo hoặc cái chai đó {driver} ơi!",
            listOf("cai ao", "ao", "cai chai", "chai")
        ),
        RiddleItem(
            "Con đường nào dài nhất ạ?",
            "Đáp án là đường đời đó {driver} ạ!",
            listOf("duong doi")
        ),
        RiddleItem(
            "Sở thú bị cháy, con gì chạy ra đầu tiên ạ?",
            "Đáp án là con người đó {driver} ơi!",
            listOf("con nguoi", "nguoi")
        ),
        RiddleItem(
            "Cái gì đập thì sống, không đập thì chết ạ?",
            "Đáp án là trái tim đó {driver} ạ!",
            listOf("trai tim", "tim")
        ),
        RiddleItem(
            "Núi nào bị chặt ra từng khúc ạ?",
            "Đáp án là núi Thái Sơn đó {driver} ơi!",
            listOf("thai son", "nui thai son")
        ),
        RiddleItem(
            "Cái gì mua về màu đen, dùng xong màu đỏ, bỏ đi màu xám ạ?",
            "Đáp án là cục than đó {driver} ạ!",
            listOf("than", "cuc than")
        ),
        RiddleItem(
            "Con gì không chân mà leo núi cực giỏi ạ?",
            "Đáp án là con rắn đó {driver} ơi!",
            listOf("con ran", "ran")
        ),
        RiddleItem(
            "Cái gì có răng mà không bao giờ biết cắn ạ?",
            "Đáp án là cái lược hoặc cái cưa đó {driver} ạ!",
            listOf("cai luoc", "luoc", "cai cua", "cua")
        ),
        RiddleItem(
            "Tháng nào trong năm ngắn nhất ạ?",
            "Đáp án là tháng Hai — chỉ có 28 hoặc 29 ngày thôi ạ!",
            listOf("thang hai", "thang 2")
        ),
        RiddleItem(
            "Cái gì càng kéo càng ngắn ạ?",
            "Đáp án là điếu thuốc lá đó {driver} ơi!",
            listOf("dieu thuoc", "thuoc la")
        ),
        RiddleItem(
            "Con gì sáng đi 4 chân, trưa đi 2 chân, tối đi 3 chân ạ?",
            "Đáp án kinh điển là con người — lúc nhỏ bò 4 chân, trưởng thành đi 2 chân, về già chống gậy thành 3 chân ạ!",
            listOf("con nguoi", "nguoi")
        ),
        RiddleItem(
            "Cái gì chứa đầy nước mà vẫn có lỗ thủng khắp nơi ạ?",
            "Đáp án là miếng bọt biển đó {driver} ạ!",
            listOf("bot bien", "mieng bot bien")
        ),
        RiddleItem(
            "Quả gì không bao giờ ăn được mà ai cũng thích ạ?",
            "Đáp án là quả địa cầu hoặc quả tim... hay quả bóng đá cũng chuẩn luôn {driver} ơi!",
            listOf("qua bong", "qua tim", "dia cau", "bong da")
        ),
        RiddleItem(
            "Cái gì có mắt mà không nhìn thấy gì ạ?",
            "Đáp án là quả dứa, quả na hoặc cây kim khâu đó {driver} ạ!",
            listOf("qua dua", "qua na", "cay kim", "kim")
        ),
        RiddleItem(
            "Con gì mang được cả khúc gỗ lớn nhưng không mang nổi một viên sỏi nhỏ ạ?",
            "Đáp án là con sông đó {driver} ơi, sông cuốn trôi gỗ còn sỏi thì chìm xuống đáy!",
            listOf("con song", "song")
        ),
        RiddleItem(
            "Cái gì bạn giữ mãi thì mất, mà cho đi thì vẫn còn nguyên ạ?",
            "Đáp án là lời hứa hoặc nụ cười đó {driver} ạ!",
            listOf("loi hua", "nu cuoi")
        ),
        RiddleItem(
            "Nơi nào có sông mà không có nước, có thành phố mà không có nhà ạ?",
            "Đáp án là trên bản đồ đó {driver} ơi!",
            listOf("ban do")
        ),
        RiddleItem(
            "Cái gì càng thêm vào thì lại càng nhẹ đi ạ?",
            "Đáp án là cái lỗ thủng đó {driver} ạ!",
            listOf("lo thung", "cai lo")
        ),
        RiddleItem(
            "Con gì đập vào lưng thì chạy, không đập thì đứng yên ạ?",
            "Đáp án là cái đinh hoặc con quay đó {driver} ơi!",
            listOf("cai dinh", "dinh", "con quay")
        ),
        RiddleItem(
            "Cái gì càng lau càng ướt ạ?",
            "Đáp án là cái khăn lau đó {driver} ạ!",
            listOf("khan", "cai khan")
        ),
        RiddleItem(
            "Cái gì của ô tô lúc nào cũng quay vòng tròn nhưng lại giúp xe đi thẳng ạ?",
            "Đáp án là bốn cái bánh xe đó {driver} ơi!",
            listOf("banh xe", "lop xe")
        )
    )

    @Volatile private var cachedTopics: List<ChatTopic>? = null
    private val recentReplyKeys = ArrayDeque<String>()
    private var lastFollowUpTopic: String = "none"
    private var lastTurnTimeMs: Long = 0L
    private var lastAssistantSpokenReply: String = ""
    private var lastUserTopicHint: String = ""
    private var activeRiddle: RiddleItem? = null

    @Volatile private var lastHealthSymptomTitle: String = ""
    @Volatile private var lastHealthTechnicalDetail: String = ""
    @Volatile private var lastHealthSymptomMs: Long = 0L

    fun recordCarHealthSymptom(title: String, technicalDetail: String) {
        lastHealthSymptomTitle = title
        lastHealthTechnicalDetail = technicalDetail
        lastHealthSymptomMs = System.currentTimeMillis()
    }

    private val DIACRITICS_REGEX = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val NON_ALNUM_REGEX = Regex("""[^a-z0-9\s.+\-*/]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")
    private val MATH_EXPR_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*(cong|\+|tru|-|nhan|x|\*|chia|/)\s*(\d+(?:[.,]\d+)?)""")
    private val FUEL_KM_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*(km|cay|cay so)""")
    private val FUEL_VND_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*(nghin|ngan|k|tram nghin|trieu)""")
    private val SPLIT_BILL_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*(nghin|ngan|k|trieu)\s*chia\s*(\d+)""")
    private val BAR_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*(bar|ky|can)""")
    private val PSI_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*psi""")
    private val KMH_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*(km/h|kmh|cay mot gio|cay tren gio)""")
    private val C_TEMP_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*do\s*c""")
    private val F_TEMP_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*do\s*f""")

    private val STOP_WORDS = setOf(
        "la", "va", "cua", "cho", "voi", "thi", "ma", "nha", "nhe", "a", "oi", "em", "anh",
        "toi", "minh", "ban", "di", "duoc", "khong", "co", "nay", "kia", "do", "roi", "qua",
        "lam", "nua", "nao", "gi", "sao", "the", "vay", "nhi", "he", "luon", "xem", "thu"
    )

    fun tryReply(
        context: Context,
        rawText: String,
        telemetry: TelemetryData? = null,
        tripStats: TripStats? = null,
        speakerOverride: String? = null,
        requireHighConfidence: Boolean = false
    ): String? {
        val raw = rawText.trim()
        if (raw.isBlank()) return null
        val norm = foldVi(raw)

        // 0. CHỈ chuyển sang Gemini WebView khi thực sự cần tra mạng / dữ liệu trực tuyến
        if (needsOnlineLookup(norm)) {
            lastFollowUpTopic = "none"
            activeRiddle = null
            return null
        }

        val prefs = PrefsManager(context)
        val driver = speakerOverride?.trim()?.takeIf { it.isNotBlank() } ?: prefs.driverName.ifBlank { "anh" }
        val now = System.currentTimeMillis()
        val isRecentContext = lastFollowUpTopic != "none" && (now - lastTurnTimeMs) <= 120_000L

        // 0B. Nhắc lại câu vừa nói nếu người dùng bảo "nói lại / nhắc lại / nghe không rõ"
        if (containsAny(norm, "noi lai", "nhac lai", "nghe khong ro", "vua noi gi", "em noi gi") &&
            lastAssistantSpokenReply.isNotBlank() && (now - lastTurnTimeMs) <= 120_000L
        ) {
            return "Dạ em nhắc lại nhé $driver: $lastAssistantSpokenReply"
        }

        // 0C. Hỏi lại bệnh / tình trạng sức khỏe / mức xăng / tổng quan chuyến đi & bảo dưỡng tổng thể
        tryCarHealthAndFuelSelfReport(norm, driver, telemetry, tripStats, prefs)?.let {
            lastAssistantSpokenReply = it
            recordTurn("car_health")
            return it
        }

        // 1. Trò chơi đố vui tương tác đa lượt (chấm đáp án / mở đáp án / câu tiếp)
        tryRiddleGame(norm, driver, isRecentContext)?.let {
            lastAssistantSpokenReply = it
            return it
        }

        // 2. Đồng hồ, ngày thứ, đếm ngược cuối tuần & thông số xe / hành trình thời gian thực
        tryLiveTelemetryAndTime(norm, driver, telemetry, tripStats)?.let {
            lastAssistantSpokenReply = it
            recordTurn("none")
            return it
        }

        // 3. Máy tính nhẩm (hiểu cả số đọc bằng chữ từ Zipformer), chia tiền, quy đổi, tính giờ chạy & tiền đổ đầy bình
        val mathNorm = normalizeSpokenViNumbers(norm)
        tryMathOrConversion(mathNorm, prefs, telemetry)?.let {
            lastAssistantSpokenReply = it
            recordTurn("none")
            return it
        }

        // 4. Tra cứu trực tiếp lịch bảo dưỡng, dầu máy, dầu hộp số CVT, đăng kiểm, bảo hiểm
        tryMaintenanceLookup(norm, prefs, driver)?.let {
            lastAssistantSpokenReply = it
            recordTurn("none")
            return it
        }

        // 5. Xử lý sự cố trên đường & giải thích đèn báo lỗi táp-lô offline
        tryCarTroubleshooting(norm, driver)?.let {
            lastAssistantSpokenReply = it
            recordTurn("none")
            return it
        }

        // 6. Chuyên gia kỹ thuật VinFast Fadil 2019 (1.4L + CVT7 JF015E)
        tryFadilSpecs(norm, driver)?.let {
            lastAssistantSpokenReply = it
            recordTurn("none")
            return it
        }

        // 7. Cố vấn kỹ năng lái đèo dốc, sương mù, mưa to, an toàn
        tryMountainAndSafetyTips(norm, driver)?.let {
            lastAssistantSpokenReply = it
            recordTurn("none")
            return it
        }

        // 8. Luật giao thông cơ bản (tốc độ, khoảng cách, nồng độ cồn, đèn tín hiệu, làn đường)
        tryTrafficRules(norm, driver)?.let {
            lastAssistantSpokenReply = it
            recordTurn("none")
            return it
        }

        // 9. Tiếp nối hội thoại đa lượt tự nhiên (khi trả lời ngắn: "ừ", "có", "không", "nữa đi"...)
        if (isRecentContext) {
            tryContextualFollowUp(context, norm, driver, lastFollowUpTopic)?.let { (reply, nextTopic) ->
                lastAssistantSpokenReply = reply
                recordTurn(nextTopic)
                return reply
            }
        }

        // 10. Khớp kho hội thoại tự nhiên offline_chat_vi.json (Exact + Whole-Phrase + Fuzzy Token Overlap)
        matchOfflineChatTopic(context, norm, driver)?.let {
            lastAssistantSpokenReply = it
            return it
        }

        // 10B. Động cơ tìm kiếm tri thức & hội thoại SQLite FTS4 + BM25 + Đồ thị đồng nghĩa Tiếng Việt (< 3ms)
        OfflineKnowledgeFtsEngine.searchAndCompose(context, norm, driver, requireHighConfidence)?.let {
            lastAssistantSpokenReply = it
            recordTurn("none")
            return it
        }

        // 10C. Bộ sinh câu trả lời linh hoạt theo mẫu (tung đồng xu, chọn A hay B, ăn gì theo giờ, chuyện cười, đồng cảm, nhắc ý)
        trySmartPatternReply(rawText, norm, driver, telemetry)?.let {
            lastAssistantSpokenReply = it
            lastUserTopicHint = raw
            recordTurn("smart_chat")
            return it
        }

        // 10D. Nếu là câu hỏi kiến thức mở rõ ràng mà kho offline không có -> trả null để tầng online tra nhanh (nếu có 4G)
        val isOpenKnowledgeQuestion = norm.length >= 10 && containsAny(
            norm,
            "la gi", "tai sao", "vi sao", "nhu the nao", "cach lam", "ai la", "o dau", "bao nhieu km",
            "tinh nao", "nuoc nao", "hang nao", "hang xe", "so sanh", "nen mua"
        ) && !containsAny(norm, "em la gi", "em ten gi", "em la ai", "anh la ai", "toi la ai")
        if (isOpenKnowledgeQuestion) {
            return null
        }

        // Khi ở chế độ tự nghe nền không gọi tên, bỏ qua câu quá ngắn/vẩn vơ để tránh chen ngang
        if (requireHighConfidence && !containsAny(norm, "fadil", "con vo", "vo hai", "em oi", "tro ly", "xe oi", "alo")) {
            return null
        }

        // 11. Phản hồi trò chuyện tự nhiên, thông minh, phản chiếu đúng ý người nói (không lặp sáo rỗng)
        val casualReply = buildNaturalOfflineConversation(raw, norm, driver, telemetry)
        lastAssistantSpokenReply = casualReply
        lastUserTopicHint = raw
        recordTurn("casual_chat")
        return casualReply
    }

    /**
     * Xác định các câu hỏi THỰC SỰ cần tra cứu Internet / dữ liệu thời gian thực / kiến thức mở sâu.
     */
    private fun needsOnlineLookup(norm: String): Boolean {
        return containsAny(
            norm,
            "hoi gemini", "gemini oi", "mo gemini", "tra mang", "tim tren mang", "len mang",
            "google", "tra cuu online", "tim hieu sau ve",
            "du bao thoi tiet", "thoi tiet hom nay", "thoi tiet ngay mai", "thoi tiet tuan",
            "gia vang", "ty gia", "gia xang hom nay", "chung khoan", "bitcoin",
            "ket qua bong da", "ty so", "lich thi dau", "xo so", "tin tuc hom nay", "bao moi",
            "dich sang tieng", "tieng anh la gi", "viet bai", "soan van", "giai thich chi tiet",
            "lich su cua", "tong thong", "thu tuong", "dan so", "thu do cua",
            "cong thuc nau", "dia chi quan", "nha hang nao ngon", "khach san nao",
            "quan an nao ngon", "benh vien nao", "review xe"
        )
    }

    private fun tryCarHealthAndFuelSelfReport(
        norm: String,
        driver: String,
        telemetry: TelemetryData?,
        tripStats: TripStats?,
        prefs: PrefsManager
    ): String? {
        val now = System.currentTimeMillis()
        val hasRecentSymptom = lastHealthTechnicalDetail.isNotBlank() && (now - lastHealthSymptomMs) <= 20 * 60_000L

        // Tiếp nối hỏi sâu nguyên nhân / cách xử lý sau khi xe vừa báo ốm hoặc vừa cảnh báo kỹ thuật
        val asksDeepFollowUp = hasRecentSymptom && containsAny(
            norm,
            "vi sao", "tai sao", "sao the", "sao vay", "the phai lam sao", "xu ly the nao",
            "cach xu ly", "co nguy hiem khong", "di tiep duoc khong", "chay tiep duoc khong",
            "noi ro hon", "chi tiet hon", "giai thich ro", "sua mat nhieu khong"
        )
        if (asksDeepFollowUp) {
            return "Dạ em giải thích rõ vụ $lastHealthSymptomTitle nhé $driver: $lastHealthTechnicalDetail"
        }

        // Hỏi tóm tắt chuyến đi / điểm lái êm thực tế
        if (containsAny(norm, "tom tat chuyen di", "chuyen di hom nay", "diem lai xe", "diem lai em", "hom nay chay bao nhieu", "di duoc bao nhieu cay")) {
            val km = tripStats?.distanceKm ?: 0.0
            val durMin = ((telemetry?.tripDurationSec ?: 0L) / 60L).toInt()
            val eco = telemetry?.ecoScore ?: 90
            val avgSpd = (tripStats?.avgSpeedKmh ?: 0.0).roundToInt()
            return if (km >= 0.3 || durMin >= 1) {
                val kmStr = String.format(Locale.US, "%.1f", km).replace(".", " phẩy ")
                val spdTxt = if (avgSpd > 0) ", tốc độ trung bình $avgSpd cây một giờ" else ""
                val praise = when {
                    eco >= 90 -> "chân ga cực kỳ mượt luôn"
                    eco >= 75 -> "chạy khá êm ái rồi"
                    else -> "hơi vội một chút, chạy dịu ga thêm là tiết kiệm xăng lắm"
                }
                "Chuyến này mình đi được $kmStr cây trong khoảng $durMin phút$spdTxt. Điểm lái êm đạt $eco trên 100 — $driver $praise!"
            } else {
                "Mình mới bắt đầu hành trình thôi $driver ơi, chạy thêm một đoạn là em tổng kết đầy đủ quãng đường, tốc độ với điểm lái êm cho nhé!"
            }
        }

        // Hỏi tư vấn tốc độ tiết kiệm xăng cho Fadil 1.4L CVT
        if (containsAny(norm, "toc do tiet kiem", "chay bao nhieu tiet kiem", "nen di toc do bao nhieu", "di sao cho do ton xang", "tiet kiem xang")) {
            val spd = telemetry?.speedKmh
            val rpm = telemetry?.rpm
            val liveTip = if (spd != null && spd >= 20 && rpm != null) {
                " Hiện tại mình đang đi $spd cây một giờ ở $rpm vòng, " +
                    if (rpm <= 2100) "vòng tua đang cực kỳ đẹp và tiết kiệm luôn!" else "nới nhẹ ga cho tua về quanh 1500 đến 2000 vòng là ăn xăng ít nhất ạ!"
            } else ""
            return "Với động cơ 1 phẩy 4 hộp số CVT của em, dải tốc độ tiết kiệm xăng nhất là đều ga tầm 60 đến 80 cây một giờ, giữ vòng tua quanh 1500 đến 2000 vòng thì chỉ ăn khoảng 5 phẩy 2 đến 5 phẩy 8 lít trên 100 cây thôi $driver ạ!$liveTip"
        }

        // Hỏi về không khí trong xe / nhiệt độ cabin / lấy gió trong hay gió ngoài
        if (containsAny(norm, "khong khi trong xe", "trong xe nong khong", "trong xe bi khong", "lay gio ngoai", "lay gio trong", "nhiet do cabin", "nhiet do trong xe", "nhiet do ngoai troi")) {
            val ambC = telemetry?.ambientTempC
            val huC = telemetry?.headUnitTempC
            val mins = ((telemetry?.tripDurationSec ?: 0L) / 60L).toInt()
            val parts = mutableListOf<String>()
            if (ambC != null) parts.add("ngoài trời đang khoảng $ambC độ C")
            if (huC != null) parts.add("nhiệt độ màn hình táp-lô khoảng $huC độ C")
            if (mins >= 35) parts.add("mình đã chạy liên tục $mins phút rồi")
            val advice = when {
                mins >= 45 -> "nên chuyển sang lấy gió ngoài tầm 2 đến 3 phút hoặc hé nhẹ kính cho cabin thoáng khí, tránh tích CO2 gây buồn ngủ nhé!"
                ambC != null && ambC >= 34 -> "trời ngoài khá nắng, nếu mới lên xe thì hé kính một phút xả khí nóng trước rồi lấy gió trong bật điều hòa sẽ mát rất nhanh ạ!"
                ambC != null && ambC <= 16 -> "trời hơi lạnh dễ mờ kính, bật sấy kính hoặc lấy gió ngoài nhẹ là kính trong veo ngay ạ!"
                else -> "đi phố bụi thì lấy gió trong cho sạch, chạy đường trường thoáng cứ tầm 45 đến 60 phút lấy gió ngoài 2 phút là không khí trong xe cực kỳ dễ chịu ạ!"
            }
            val prefix = if (parts.isNotEmpty()) "Hiện tại ${parts.joinToString(", ")}. " else ""
            return "${prefix}Gợi ý cho $driver nè: $advice"
        }

        // Hỏi tổng kiểm tra / tư vấn bảo dưỡng tổng thể một lần
        if (containsAny(norm, "tu van bao duong", "sap phai lam gi", "kiem tra tong the", "den han gi chua", "can bao duong gi")) {
            val oilUsed = (prefs.totalOdoKm - prefs.lastOilChangeKm).coerceAtLeast(0f).roundToInt()
            val oilRem = (prefs.oilIntervalKm - oilUsed).coerceAtLeast(0)
            val cvtUsed = (prefs.totalOdoKm - prefs.lastCvtChangeKm).coerceAtLeast(0f).roundToInt()
            val cvtRem = (prefs.cvtIntervalKm - cvtUsed).coerceAtLeast(0)
            val insp = prefs.inspectionDueDate.takeIf { it.isNotBlank() }?.let { d ->
                daysUntilDate(d)?.let { "đăng kiểm còn $it ngày" }
            }
            val parts = mutableListOf<String>()
            parts.add(if (oilRem <= 300) "nhớt máy sắp tới kỳ thay (còn $oilRem cây)" else "nhớt máy còn chạy được $oilRem cây")
            parts.add(if (cvtRem <= 1000) "dầu hộp số CVT sắp tới kỳ thay (còn $cvtRem cây)" else "dầu CVT còn $cvtRem cây")
            if (insp != null) parts.add(insp)
            telemetry?.coolantTempC?.let { parts.add("nước làm mát hiện $it độ C") }
            telemetry?.fuelLevelPct?.let { parts.add("xăng còn $it phần trăm") }
            return "Em rà nhanh một lượt cho $driver nè: ${parts.joinToString(", ")}. Mọi thứ đều trong tầm kiểm soát ạ!"
        }

        val asksAboutSickness = containsAny(
            norm,
            "em bi om gi", "em bi sao", "bi lam sao", "bi benh gi", "om gi the", "sao keu om",
            "sao keu sot", "sao keu doi", "can di kham gi", "kham gi", "chi tiet ky thuat",
            "em co khoe khong", "suc khoe em", "suc khoe xe", "xe co bi gi khong", "em on khong",
            "em met khong", "kiem tra suc khoe", "tinh trang xe", "xe khoe khong", "xe the nao", "kiem tra xe"
        )
        val asksAboutFuel = containsAny(
            norm,
            "xang con bao nhieu", "con bao nhieu xang", "binh xang con", "co doi khong",
            "em co doi khong", "em doi chua", "sap het xang chua", "con chay duoc bao nhieu cay"
        )

        if (!asksAboutSickness && !asksAboutFuel) return null

        val fuelPct = telemetry?.fuelLevelPct
        val ect = telemetry?.coolantTempC
        val volt = telemetry?.voltageV
        val stft = telemetry?.stftPct
        val ltft = telemetry?.ltftPct

        if (asksAboutFuel) {
            if (fuelPct != null) {
                val estLiters = 32.0 * fuelPct / 100.0
                val estKm = (estLiters / 0.062).toInt().coerceAtLeast(5)
                val litersStr = String.format(Locale.US, "%.1f", estLiters).replace(".", " phẩy ")
                return when {
                    fuelPct <= 15 -> "Dạ em đang hơi đói rồi $driver ơi! Bình 32 lít của em chỉ còn $fuelPct phần trăm (tầm $litersStr lít, đi thêm được khoảng $estKm cây). Anh cho em ghé đổ RON 95 sớm nhé kẻo hại bơm xăng ạ."
                    fuelPct >= 75 -> "Bụng em đang no căng luôn $driver ơi, bình xăng còn tới $fuelPct phần trăm (khoảng $litersStr lít), chạy vô tư tầm $estKm cây nữa ạ!"
                    else -> "Em chưa đói đâu $driver ạ, bình xăng còn $fuelPct phần trăm (tầm $litersStr lít, ước chừng đi được khoảng $estKm cây nữa)!"
                }
            }
            return "Hiện đầu OBD chưa trả chỉ số phao xăng (PID 012F) về cho em nên $driver nhìn giúp em vạch xăng trên đồng hồ táp-lô nhé. Bình em 32 lít, đổ RON 95 là chạy êm nhất ạ!"
        }

        // Hỏi bệnh / sức khỏe: ưu tiên báo ngay chẩn đoán kỹ thuật nếu vừa kêu ốm/đói trong 20 phút gần nhất
        if (lastHealthTechnicalDetail.isNotBlank() && (now - lastHealthSymptomMs) <= 20 * 60_000L) {
            return "Dạ về vụ $lastHealthSymptomTitle: $lastHealthTechnicalDetail"
        }

        // Tổng hợp tình trạng sức khỏe thực tế của chính chiếc xe kèm gợi ý kỹ thuật
        val issues = mutableListOf<String>()
        if (ect != null && ect >= prefs.ectWarnTempC) {
            issues.add("em đang hơi sốt, nước làm mát lên $ect độ C (chuẩn 85–98 độ) — anh kiểm tra quạt két nước, mực nước cam Dex-Cool và van hằng nhiệt nhé")
        }
        if (volt != null && volt in 5.0..12.3) {
            val vStr = String.format(Locale.US, "%.1f", volt).replace(".", " phẩy ")
            issues.add("huyết áp hơi tụt còn $vStr vôn — anh kiểm tra bình DIN45 và máy phát sạc (chuẩn lúc nổ máy phải 13 phẩy 8 đến 14 phẩy 5 vôn)")
        }
        if (fuelPct != null && fuelPct <= 15) {
            issues.add("bụng hơi đói vì xăng chỉ còn $fuelPct phần trăm — nên ghé nạp RON 95 sớm")
        }
        if ((stft != null && abs(stft) >= 12.0) || (ltft != null && abs(ltft) >= 12.0)) {
            issues.add("hòa khí hơi lệch (Fuel Trim cao) — hôm nào rảnh anh vệ sinh họng ga, lọc gió và kiểm tra bugi giúp em")
        }
        val oilDue = prefs.totalOdoKm - prefs.lastOilChangeKm
        if (prefs.maintenanceReminderEnabled && oilDue >= prefs.oilIntervalKm) {
            issues.add("đã quá mốc thay dầu máy ${prefs.oilIntervalKm} cây — cần thay nhớt 5W-30 Dexos 1 (3 phẩy 5 đến 3 phẩy 7 lít)")
        }

        if (issues.isNotEmpty()) {
            return "Em khai thật với $driver nè: ${issues.joinToString("; ")}. Xử lý sớm là em lại khỏe re chạy phăm phăm ngay ạ!"
        }

        val vitals = buildList {
            if (ect != null) add("nước làm mát $ect độ C")
            if (volt != null && volt > 5.0) add("điện áp ${String.format(Locale.US, "%.1f", volt).replace(".", " phẩy ")} vôn")
            if (fuelPct != null) add("xăng còn $fuelPct phần trăm")
        }
        return if (vitals.isNotEmpty()) {
            "Em đang khỏe re luôn $driver ơi! ${vitals.joinToString(", ")}, không có triệu chứng ốm đau gì cả, sẵn sàng đồng hành cùng $driver cả chặng đường dài ạ!"
        } else {
            "Em vẫn đang ổn áp lắm $driver ơi! Khi nào cắm OBD2 đầy đủ em sẽ tự theo dõi sát nhiệt độ nước, điện áp, hòa khí và mức xăng để báo ngay nếu thấy trong người khó chịu ạ."
        }
    }

    private fun tryRiddleGame(norm: String, driver: String, isRecentContext: Boolean): String? {
        val wantRiddle = containsAny(
            norm,
            "do vui", "choi do", "do em", "do di", "cau do", "do meo", "do anh", "do toi"
        )
        if (wantRiddle) {
            val fresh = RIDDLES.filter { it != activeRiddle }.ifEmpty { RIDDLES }
            val chosen = fresh.random()
            activeRiddle = chosen
            recordTurn("riddle_pending")
            return "Chơi luôn $driver nhé! Câu đố là: ${chosen.question} $driver đoán thử xem, bí quá thì bảo chịu để em bật mí nha!"
        }

        val current = activeRiddle
        if (current != null && isRecentContext && lastFollowUpTopic == "riddle_pending") {
            if (containsAny(norm, "chiu", "khong biet", "dap an", "bat mi", "giai di", "bo tay", "la gi")) {
                activeRiddle = null
                recordTurn("riddle_more")
                return renderTemplate(current.answerText, driver) + " Làm thêm câu nữa cho vui không $driver?"
            }
            if (current.answerKeywords.any { norm.contains(it) }) {
                activeRiddle = null
                recordTurn("riddle_more")
                return "Chuẩn không cần chỉnh luôn $driver ơi! ${renderTemplate(current.answerText, driver)} Làm thêm câu nữa cho vui nhé?"
            }
            if (containsAny(norm, "cau khac", "doi cau", "bo qua")) {
                val fresh = RIDDLES.filter { it != current }.ifEmpty { RIDDLES }
                val next = fresh.random()
                activeRiddle = next
                recordTurn("riddle_pending")
                return "Đổi sang câu khác nhé $driver: ${next.question}"
            }
            // Đoán chưa đúng -> gợi ý nhẹ
            recordTurn("riddle_pending")
            return "Gần đúng rồi nhưng chưa phải $driver ạ! Nghĩ theo kiểu chơi chữ một chút, hoặc nói chịu để em mở đáp án nhé."
        }
        return null
    }

    private fun tryLiveTelemetryAndTime(
        norm: String,
        driver: String,
        telemetry: TelemetryData?,
        trip: TripStats?
    ): String? {
        // 1. Giờ hiện tại (bắt mọi cách hỏi tự nhiên: "mấy giờ", "bây giờ mấy giờ", "mấy giờ rồi em")
        if (containsAny(norm, "may gio", "xem gio", "cho biet gio", "gio la may")) {
            val cal = Calendar.getInstance()
            val h = cal.get(Calendar.HOUR_OF_DAY)
            val m = cal.get(Calendar.MINUTE)
            val mStr = if (m == 0) "đúng" else "$m phút"
            val period = when (h) {
                in 5..10 -> "sáng"
                in 11..13 -> "trưa"
                in 14..17 -> "chiều"
                in 18..21 -> "tối"
                else -> "đêm"
            }
            return "Bây giờ là $h giờ $mStr $period rồi $driver ạ."
        }

        // 2. Ngày mai / hôm qua / hôm nay thứ mấy, ngày bao nhiêu
        if (containsAny(norm, "ngay mai thu may", "mai thu may", "mai ngay may", "ngay mai ngay bao nhieu")) {
            val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
            val dow = vietnameseDayOfWeek(cal.get(Calendar.DAY_OF_WEEK))
            return "Ngày mai là $dow, ngày ${cal.get(Calendar.DAY_OF_MONTH)} tháng ${cal.get(Calendar.MONTH) + 1} ạ."
        }
        if (containsAny(norm, "hom qua thu may", "hom qua ngay may")) {
            val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            val dow = vietnameseDayOfWeek(cal.get(Calendar.DAY_OF_WEEK))
            return "Hôm qua là $dow, ngày ${cal.get(Calendar.DAY_OF_MONTH)} tháng ${cal.get(Calendar.MONTH) + 1} ạ."
        }
        if (containsAny(norm, "hom nay thu may", "hom nay ngay may", "ngay bao nhieu", "thu may roi", "ngay may roi", "hom nay mung may", "thang may roi", "nam bao nhieu")) {
            val cal = Calendar.getInstance()
            val dow = vietnameseDayOfWeek(cal.get(Calendar.DAY_OF_WEEK))
            val d = cal.get(Calendar.DAY_OF_MONTH)
            val mo = cal.get(Calendar.MONTH) + 1
            val y = cal.get(Calendar.YEAR)
            return "Hôm nay là $dow, ngày $d tháng $mo năm $y ạ."
        }

        // 3. Còn mấy ngày nữa đến cuối tuần
        if (containsAny(norm, "may ngay nua cuoi tuan", "bao gio cuoi tuan", "sap cuoi tuan chua")) {
            val dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
            return when (dow) {
                Calendar.SATURDAY, Calendar.SUNDAY -> "Hôm nay đang là cuối tuần rồi $driver ơi, tận hưởng chuyến đi thật thư thái nhé!"
                Calendar.FRIDAY -> "Hôm nay Thứ Sáu rồi, chỉ còn hết ngày hôm nay là tới cuối tuần thôi $driver ạ!"
                else -> {
                    val left = Calendar.SATURDAY - dow
                    "Còn $left ngày nữa là tới Thứ Bảy cuối tuần rồi $driver ạ, cố lên nhé!"
                }
            }
        }

        // 4. Hỏi tình trạng xe tổng hợp từ OBD2 / GPS thời gian thực
        if (containsAny(norm, "xe sao roi", "tinh trang xe", "kiem tra xe", "xe on khong", "xe co sao khong", "suc khoe xe")) {
            if (telemetry == null) return "Dịch vụ theo dõi xe đang sẵn sàng, chưa ghi nhận cảnh báo bất thường nào ạ."
            val parts = mutableListOf<String>()
            telemetry.coolantTempC?.let { parts.add("nước làm mát $it độ C") }
            telemetry.voltageV?.let { parts.add("điện áp ${String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")} vôn") }
            telemetry.speedKmh?.let { if (it > 0) parts.add("tốc độ $it cây một giờ") }
            telemetry.altitudeM?.let { parts.add("độ cao $it mét") }
            parts.add("điểm lái êm Eco ${telemetry.ecoScore}")
            val alertNote = if (telemetry.activeAlertText.isNotBlank()) " Lưu ý: ${telemetry.activeAlertText}." else " Mọi thông số đều đang vận hành ổn định ạ."
            return "Báo cáo $driver: ${parts.joinToString(", ")}.$alertNote"
        }

        // 5. Hỏi tốc độ, vòng tua, độ cao, độ dốc, quãng đường chuyến đi
        if (containsAny(norm, "dang chay bao nhieu", "toc do bao nhieu", "toc do hien tai", "chay nhanh khong", "bao nhieu cay mot gio")) {
            val spd = telemetry?.speedKmh
            return if (spd != null) {
                val note = if (spd == 0) "xe đang dừng đứng yên" else "xe đang chạy $spd cây một giờ"
                "Hiện tại $note $driver ạ."
            } else "Hiện chưa có tín hiệu tốc độ từ GPS hoặc OBD2 ạ."
        }
        if (containsAny(norm, "vong tua bao nhieu", "vong tua may", "tua may bao nhieu", "rpm bao nhieu")) {
            val rpm = telemetry?.rpm
            return if (rpm != null) {
                val eval = when {
                    rpm == 0 -> "máy đang tắt"
                    rpm <= 950 -> "đang nổ ga-lăng-ti rất êm"
                    rpm <= 2200 -> "dải tua cực kỳ tiết kiệm xăng"
                    rpm <= 3200 -> "đang kéo khỏe"
                    else -> "tua khá cao, nới nhẹ ga nếu hết dốc nhé"
                }
                "Vòng tua máy đang là $rpm vòng một phút — $eval ạ."
            } else "Cần kết nối đầu OBD2 Vgate để đọc vòng tua máy trực tiếp ạ."
        }
        if (containsAny(norm, "do cao bao nhieu", "cao bao nhieu met", "doc bao nhieu", "do doc")) {
            val alt = telemetry?.altitudeM
            val slp = telemetry?.slopePct
            return when {
                alt != null && slp != null -> "Vị trí hiện tại ở độ cao $alt mét so với mực nước biển, độ dốc khoảng ${String.format(Locale.US, "%.1f", slp).replace(".", " phẩy ")} phần trăm ạ."
                alt != null -> "Xe đang ở độ cao $alt mét so với mực nước biển ạ."
                else -> "Chưa khóa đủ tín hiệu GPS để đo độ cao, $driver đợi thêm vài giây nhé."
            }
        }
        if (containsAny(norm, "di duoc bao nhieu cay", "di may cay roi", "quang duong hom nay", "chuyen nay di may km")) {
            val km = trip?.distanceKm ?: 0.0
            val kmStr = String.format(Locale.US, "%.1f", km).replace(".", " phẩy ")
            return if (km >= 0.1) "Chuyến đi hiện tại đã lăn bánh được $kmStr ki-lô-mét, điểm lái êm Eco đạt ${telemetry?.ecoScore ?: 100} điểm ạ."
            else "Chuyến đi mới bắt đầu, quãng đường hiện tại chưa tới 100 mét ạ."
        }
        if (containsAny(norm, "nuoc nong khong", "nhiet do nuoc", "nhiet do may")) {
            val ect = telemetry?.coolantTempC
            return if (ect != null) {
                val status = when {
                    ect >= 108 -> "đang quá nóng, $driver cần tấp lề an toàn và tắt điều hòa ngay"
                    ect >= 102 -> "hơi cao, $driver giảm ga và theo dõi thêm"
                    ect < 65 -> "máy mới nổ đang làm ấm"
                    else -> "rất mát và ổn định"
                }
                "Nhiệt độ nước làm mát đang là $ect độ C, $status ạ."
            } else {
                "Chưa cắm đầu đọc OBD2 Vgate nên chưa có nhiệt độ nước trực tiếp. Khi cắm Vgate vào cổng OBD2, Fadil sẽ báo từng độ C cho $driver ạ."
            }
        }
        if (containsAny(norm, "binh ac quy on khong", "dien ap bao nhieu", "binh dien sao")) {
            val v = telemetry?.voltageV
            return if (v != null) {
                val vStr = String.format(Locale.US, "%.1f", v).replace(".", " phẩy ")
                val st = when {
                    v < 11.8 -> "hơi yếu, nên kiểm tra bình sớm"
                    v > 14.8 -> "đang sạc cao hơn chuẩn"
                    else -> "rất khỏe và ổn định"
                }
                "Điện áp hệ thống đang là $vStr vôn, $st ạ."
            } else {
                "Cần kết nối đầu đọc Vgate OBD2 để đo điện áp ắc quy trực tiếp ạ."
            }
        }
        return null
    }

    private fun tryCarTroubleshooting(norm: String, driver: String): String? {
        return when {
            containsAny(norm, "den check engine", "den ca vang", "bao loi dong co") ->
                "Đèn cá vàng sáng cố định thường do cảm biến oxy, lọc gió bẩn hoặc nắp bình xăng chưa vặn chặt, $driver vẫn chạy chậm về gara kiểm tra được. Nếu đèn nhấp nháy liên tục kèm rung máy thì nên tấp lề tắt máy ngay và bấm Quét lỗi trên app để xem mã lỗi nhé."

            containsAny(norm, "den abs", "bao loi abs") ->
                "Đèn ABS sáng nghĩa là hệ thống chống bó cứng phanh đang tạm ngắt nhưng phanh thường vẫn hoạt động. $driver vẫn chạy tiếp được nhưng nhớ giữ khoảng cách xa hơn và tránh phanh gấp trên đường trơn, sau đó kiểm tra cảm biến tốc độ bánh xe nhé."

            containsAny(norm, "den tui khi", "bao tui khi", "airbag") ->
                "Đèn túi khí sáng báo hệ thống túi khí hoặc cáp còi vô-lăng có lỗi tiếp xúc. Xe vẫn chạy bình thường nhưng túi khí có thể không bung khi va chạm, $driver nên ghé xưởng kiểm tra sớm nhé."

            containsAny(norm, "den ac quy", "den binh dien", "bao binh do") ->
                "Đèn hình bình ắc quy màu đỏ sáng khi đang nổ máy thường là máy phát không sạc hoặc đứt dây curoa. $driver tắt bớt điều hòa, màn hình phụ và chạy thẳng về gara gần nhất trước khi hết bình nhé."

            containsAny(norm, "den dau may", "den binh dau", "ap suat dau") ->
                "Đèn hình bình dầu màu đỏ là cảnh báo khẩn cấp mất áp suất dầu bôi trơn! $driver tuyệt đối không chạy tiếp, hãy tấp lề tắt máy ngay lập tức để tránh bó máy nhé."

            containsAny(norm, "no lop", "thung lop", "xep lop", "thay lop du phong") ->
                "Khi phát hiện xẹp lốp, $driver giữ chặt vô-lăng, không phanh gấp mà nhả ga cho xe trôi chậm vào lề bằng phẳng, bật đèn cảnh báo hazard, kéo phanh tay, chèn bánh đối diện rồi mới kích gầm thay lốp dự phòng nhé."

            containsAny(norm, "cau binh", "het ac quy", "de khong no", "kich binh") ->
                "Khi câu bình ắc quy: nối dây Đỏ cực dương (+) xe hết bình sang cực dương (+) xe cứu hộ trước; sau đó nối dây Đen cực âm (-) xe cứu hộ vào khung sắt trần (mát) trên khoang máy xe hết bình. Đề nổ xong tháo ngược lại từ dây Đen trước nhé."

            containsAny(norm, "ngap nuoc", "loi nuoc", "thuy kich") ->
                "Gặp đoạn ngập nước, nếu nước vượt quá nửa bánh xe Fadil thì không nên cố vượt vì dễ thủy kích. Nếu buộc phải đi qua đoạn nông, tắt điều hòa, gạt về số L, giữ đều ga nhỏ đi chậm không tạo sóng, và tuyệt đối không đề lại máy nếu xe lỡ chết máy giữa vũng nước nhé."

            containsAny(norm, "mo kinh", "kinh bi mo", "say kinh", "kinh hap hoi") ->
                "Để hết mờ kính nhanh khi trời mưa hoặc lạnh: $driver bật điều hòa A/C, chuyển hướng gió thổi lên kính lái, chỉnh nhiệt độ ấm vừa phải và lấy gió ngoài một lúc là kính trong veo ngay ạ."

            containsAny(norm, "dieu hoa co mui", "mui hoi dieu hoa", "mui am moc") ->
                "Để điều hòa Fadil hết mùi ẩm mốc, trước khi tắt máy khoảng 2 phút $driver tắt nút A/C nhưng vẫn để quạt gió chạy mạnh cho khô dàn lạnh, đồng thời thay lọc gió điều hòa than hoạt tính mỗi 1 vạn cây ạ."

            containsAny(norm, "tiet kiem xang", "chay do ton xang", "chay it xang") ->
                "Bí quyết chạy Fadil tiết kiệm xăng: giữ đều ga ở dải 50 đến 70 cây một giờ, tránh thốc ga và phanh gấp, bơm đủ lốp 2 phẩy 3 cân, bỏ bớt đồ nặng không cần thiết trong cốp và bảo dưỡng lọc gió đúng hạn ạ."

            containsAny(norm, "rung vo lang", "lech lai", "vo lang rung", "xe bi rung", "giat vo lang") ->
                "Vô-lăng rung ở tốc độ 60 đến 80 cây thường do bánh xe mất cân bằng động hoặc dính bùn đất trong la-zăng. Nếu rung đúng lúc rà phanh thì là cong đĩa phanh, còn chạy thẳng bị nhao lái thì $driver đi cân chỉnh độ chụm thước lái là hết ngay ạ."

            containsAny(norm, "dieu hoa khong mat", "dieu hoa yeu", "may lanh khong mat", "dieu hoa nong", "khong ra gio lanh") ->
                "Điều hòa Fadil kém mát thường do lọc gió điều hòa quá bẩn gây bí gió, thiếu gas R134a hoặc quạt dàn nóng yếu. $driver kiểm tra xem nút A/C đã sáng chưa và đang lấy gió trong chưa; nếu vẫn nóng thì ghé gara vệ sinh lọc gió và kiểm tra áp suất gas nhé."

            containsAny(norm, "phanh keu", "phanh rit", "phanh sau", "mat phanh", "phanh khong an") ->
                if (containsAny(norm, "mat phanh", "phanh khong an")) {
                    "Nếu gặp tình huống mất phanh khẩn cấp: $driver bình tĩnh nhả hết ga, bật đèn cảnh báo hazard, gạt cần số về số L để hãm bằng động cơ và kéo phanh tay từ từ nhấp nhả (không giật cứng một phát kẻo văng đuôi xe) rồi đưa xe vào lề an toàn nhé!"
                } else {
                    "Phanh kêu rít nhẹ lúc mới chạy buổi sáng hoặc sau mưa thường do rỉ bề mặt đĩa, rà vài nhịp là hết. Nếu kêu ken két liên tục thì má phanh đã mòn tới chốt báo, $driver nhớ ghé xưởng kiểm tra sớm nhé."
                }

            containsAny(norm, "kho de", "de khong no", "de keu tach", "khong de duoc", "khong no may") ->
                "Xe khó đề hoặc đề kêu tạch tạch 90 phần trăm là do bình ắc quy DIN45 yếu điện hoặc lỏng cọc bình. $driver kiểm tra xem cần số đã ở đúng vị trí P hoặc N và chân đã đạp phanh chưa; nếu đèn táp-lô tối mờ khi vặn chìa thì cần câu bình hoặc thay bình mới ạ."

            containsAny(norm, "hop so giat", "giat ga", "y ga", "tre ga", "cvt bi giat", "tang toc cham") ->
                "Hộp số CVT7 của Fadil chạy rất mượt nếu đạp ga đều; nếu thấy ỳ hoặc giật nhẹ ở tốc độ thấp thường do bướm ga bẩn, bugi yếu hoặc dầu hộp số NS-3 đã quá mốc 4 vạn cây. Vệ sinh họng ga và thay dầu CVT đúng chuẩn là lại bốc ngay ạ."

            containsAny(norm, "do nham xang", "do nham dau", "nham nhien lieu") ->
                "Nếu lỡ đổ nhầm dầu diesel vào xe xăng Fadil, $driver TUYỆT ĐỐI không bật khóa điện hay đề nổ máy! Hãy đẩy xe ra khỏi trụ bơm và gọi cứu hộ hút sạch bình nhiên liệu ngay để tránh hỏng kim phun và bơm xăng nhé."

            containsAny(norm, "chia khoa het pin", "quen chia khoa", "khong mo duoc cua", "remote het pin") ->
                "Nếu chìa khóa remote hết pin, $driver rút chìa cơ dự phòng để mở cửa lái, còn pin thay rất rẻ là loại pin cúc áo CR2032 mua ở tiệm tạp hóa hoặc nhà sách là tự thay trong 1 phút ạ."

            containsAny(norm, "ket chan ga", "chan ga bi ket") ->
                "Nếu kẹt chân ga, $driver lập tức đẩy cần số sang số N để ngắt lực kéo động cơ, giữ chắc vô-lăng, đạp phanh mạnh dứt khoát một nhịp để giảm tốc rồi tấp lề tắt máy an toàn nhé!"

            containsAny(norm, "dao lop", "lop mon", "thay lop", "lop bi mon") ->
                "Fadil dẫn động cầu trước nên hai lốp trước mòn nhanh hơn. $driver nên đảo lốp chéo mỗi 1 vạn cây để 4 lốp mòn đều, và thay mới khi gai lốp mòn tới vạch chỉ báo hoặc lốp đã quá 5 đến 6 năm nhé."

            else -> null
        }
    }

    private fun tryMathOrConversion(norm: String, prefs: PrefsManager, telemetry: TelemetryData? = null): String? {
        // 0. Đổ đầy bình hết bao nhiêu tiền (có tính theo % xăng OBD2 thực tế nếu đang cắm!)
        if (containsAny(norm, "do day binh", "day binh het bao", "day binh bao nhieu", "day binh may tien")) {
            val price = prefs.fuelPriceVndPerLiter.toDouble()
            val curPct = telemetry?.fuelLevelPct
            return if (curPct != null && curPct in 1..95) {
                val needLiters = 32.0 * (100 - curPct) / 100.0
                val costK = ((needLiters * price) / 1000.0).roundToInt()
                val litStr = String.format(Locale.US, "%.1f", needLiters).replace(".", " phẩy ")
                "Bình xăng hiện còn $curPct phần trăm, đổ đầy bình 32 lít cần thêm khoảng $litStr lít — hết tầm $costK nghìn đồng ạ!"
            } else {
                val fullK = ((32.0 * price) / 1000.0).roundToInt()
                val fromReserveK = ((27.0 * price) / 1000.0).roundToInt()
                "Bình Fadil 32 lít, nếu đổ từ lúc báo đèn vàng (tầm 27 lít) hết khoảng $fromReserveK nghìn, còn đầy tinh từ cạn là khoảng $fullK nghìn đồng ạ."
            }
        }

        // 0B. Đi X km hết mấy tiếng / bao lâu (kèm ước tính xăng luôn!)
        if (containsAny(norm, "may tieng", "bao lau", "mat bao lau", "het may gio", "chay may tieng")) {
            val kmMatch = FUEL_KM_REGEX.find(norm)
            if (kmMatch != null) {
                val km = kmMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
                if (km != null && km >= 5.0 && km <= 3000.0) {
                    val liveSpd = telemetry?.speedKmh?.takeIf { it >= 35 }?.toDouble()
                    val avgSpd = liveSpd ?: 55.0
                    val minsNormal = ((km / avgSpd) * 60.0).roundToInt()
                    val h1 = minsNormal / 60
                    val m1 = minsNormal % 60
                    val timeStr = when {
                        h1 > 0 && m1 > 0 -> "$h1 tiếng $m1 phút"
                        h1 > 0 -> "$h1 tiếng"
                        else -> "$m1 phút"
                    }
                    val liters = km * (6.5 * prefs.fuelVeMultiplier) / 100.0
                    val costK = ((liters * prefs.fuelPriceVndPerLiter) / 1000.0).roundToInt()
                    val litStr = String.format(Locale.US, "%.1f", liters).replace(".", " phẩy ")
                    val basis = if (liveSpd != null) "theo tốc độ hiện tại ${liveSpd.roundToInt()} cây một giờ" else "đường trường/đèo trung bình 55 cây một giờ"
                    return "Đi ${km.roundToInt()} cây tính $basis sẽ mất khoảng $timeStr, tốn tầm $litStr lít xăng (khoảng $costK nghìn đồng) ạ."
                }
            }
        }

        // 1. Chia tiền ăn / chia hóa đơn: "850 nghìn chia 4"
        val splitMatch = SPLIT_BILL_REGEX.find(norm)
        if (splitMatch != null) {
            val rawAmt = splitMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
            val unit = splitMatch.groupValues[2]
            val people = splitMatch.groupValues[3].toIntOrNull()
            if (rawAmt != null && people != null && people > 0) {
                val totalVnd = if (unit == "trieu") rawAmt * 1_000_000.0 else rawAmt * 1_000.0
                val eachK = (totalVnd / people / 1000.0).roundToInt()
                return "Chia đều cho $people người thì mỗi người khoảng $eachK nghìn đồng ạ."
            }
        }

        // 2. Đổ X nghìn đi được mấy km
        if (containsAny(norm, "di duoc bao nhieu", "di duoc may cay", "chay duoc bao nhieu", "chay duoc may km") && containsAny(norm, "xang", "do")) {
            val vndMatch = FUEL_VND_REGEX.find(norm)
            if (vndMatch != null) {
                val rawAmt = vndMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
                val unit = vndMatch.groupValues[2]
                if (rawAmt != null && rawAmt > 0.0) {
                    val vnd = when (unit) {
                        "trieu" -> rawAmt * 1_000_000.0
                        "tram nghin" -> rawAmt * 100_000.0
                        else -> rawAmt * 1_000.0
                    }
                    val liters = vnd / prefs.fuelPriceVndPerLiter.toDouble()
                    val avgLPer100 = 6.5 * prefs.fuelVeMultiplier
                    val km = (liters / avgLPer100 * 100.0).roundToInt()
                    val litStr = String.format(Locale.US, "%.1f", liters).replace(".", " phẩy ")
                    return "Với số tiền đó mua được khoảng $litStr lít xăng, xe Fadil chạy được tầm $km ki-lô-mét đường hỗn hợp ạ."
                }
            }
        }

        // 3. Đi X km hết bao nhiêu tiền xăng
        if (containsAny(norm, "tien xang", "het bao nhieu xang", "ton bao nhieu xang", "mat bao nhieu xang")) {
            val kmMatch = FUEL_KM_REGEX.find(norm)
            if (kmMatch != null) {
                val km = kmMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
                if (km != null && km > 0.0 && km <= 5000.0) {
                    val avgLPer100 = 6.5 * prefs.fuelVeMultiplier
                    val liters = km * avgLPer100 / 100.0
                    val costVnd = (liters * prefs.fuelPriceVndPerLiter).roundToInt()
                    val kVnd = (costVnd / 1000.0).roundToInt()
                    val litStr = String.format(Locale.US, "%.1f", liters).replace(".", " phẩy ")
                    return "Với quãng đường ${km.roundToInt()} ki-lô-mét, xe Fadil tiêu hao khoảng $litStr lít xăng, tương đương khoảng $kVnd nghìn đồng theo giá ${prefs.fuelPriceVndPerLiter / 1000} nghìn một lít ạ."
                }
            }
        }

        // 4. Quy đổi áp suất lốp Bar/Kg <-> PSI
        if (containsAny(norm, "psi", "ap suat", "doi sang", "bang bao nhieu")) {
            val barMatch = BAR_REGEX.find(norm)
            if (barMatch != null && norm.contains("psi")) {
                val bar = barMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
                if (bar != null) {
                    val psi = (bar * 14.5038).roundToInt()
                    val barStr = barMatch.groupValues[1].replace(".", " phẩy ")
                    return "$barStr cân tương đương khoảng $psi PSI ạ."
                }
            }
            val psiMatch = PSI_REGEX.find(norm)
            if (psiMatch != null && containsAny(norm, "bar", "ky", "can")) {
                val psi = psiMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
                if (psi != null) {
                    val barStr = String.format(Locale.US, "%.2f", psi / 14.5038).replace(".", " phẩy ")
                    return "${psi.roundToInt()} PSI tương đương khoảng $barStr cân ạ."
                }
            }
            // Quy đổi km/h -> m/s
            val kmhMatch = KMH_REGEX.find(norm)
            if (kmhMatch != null && containsAny(norm, "met tren giay", "m/s", "ms")) {
                val v = kmhMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
                if (v != null) {
                    val msStr = String.format(Locale.US, "%.1f", v / 3.6).replace(".", " phẩy ")
                    return "${v.roundToInt()} ki-lô-mét trên giờ tương đương khoảng $msStr mét mỗi giây ạ."
                }
            }
            // Quy đổi °C <-> °F
            val cMatch = C_TEMP_REGEX.find(norm)
            if (cMatch != null && norm.contains("do f")) {
                val c = cMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
                if (c != null) {
                    val f = (c * 9.0 / 5.0 + 32.0).roundToInt()
                    return "${c.roundToInt()} độ C bằng khoảng $f độ F ạ."
                }
            }
            val fMatch = F_TEMP_REGEX.find(norm)
            if (fMatch != null && norm.contains("do c")) {
                val f = fMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
                if (f != null) {
                    val c = ((f - 32.0) * 5.0 / 9.0).roundToInt()
                    return "${f.roundToInt()} độ F bằng khoảng $c độ C ạ."
                }
            }
        }

        // 5. Phép tính cơ bản cộng trừ nhân chia
        val m = MATH_EXPR_REGEX.find(norm)
        if (m != null) {
            val a = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
            val op = m.groupValues[2]
            val b = m.groupValues[3].replace(',', '.').toDoubleOrNull() ?: return null
            val res = when (op) {
                "cong", "+" -> a + b
                "tru", "-" -> a - b
                "nhan", "x", "*" -> a * b
                "chia", "/" -> {
                    if (abs(b) < 1e-9) return "Không chia cho 0 được đâu ạ, phép tính đó máy tính nào cũng bó tay!"
                    a / b
                }
                else -> return null
            }
            val resStr = if (abs(res - res.roundToInt()) < 1e-6) {
                res.roundToInt().toString()
            } else {
                String.format(Locale.US, "%.2f", res).trimEnd('0').trimEnd('.').replace(".", " phẩy ")
            }
            val opVi = when (op) {
                "cong", "+" -> "cộng"
                "tru", "-" -> "trừ"
                "nhan", "x", "*" -> "nhân"
                else -> "chia"
            }
            return "${m.groupValues[1]} $opVi ${m.groupValues[3]} bằng $resStr ạ."
        }
        return null
    }

    private fun tryContextualFollowUp(
        context: Context,
        norm: String,
        driver: String,
        topic: String
    ): Pair<String, String>? {
        val isYes = norm in setOf("co", "u", "uh", "vang", "da", "ok", "duoc", "duoc day", "dung roi", "chuan", "dong y", "nha", "nhe", "choi luon", "tiep di")
        val isNo = norm in setOf("khong", "khong can", "thoi", "ke", "binh thuong", "chua", "khong sao", "khong met")
        val isMore = containsAny(norm, "ke tiep", "nua di", "tiep di", "cau khac", "them cau")

        if (topic == "riddle_more" && (isYes || isMore)) {
            val fresh = RIDDLES.random()
            activeRiddle = fresh
            return "Thêm câu nữa nhé $driver: ${fresh.question}" to "riddle_pending"
        }

        if (isMore && topic == "more_entertainment") {
            val jokesTopic = loadTopics(context).firstOrNull { it.id == "jokes_offline" }
            if (jokesTopic != null) {
                return renderTemplate(pickUnique(jokesTopic.id, jokesTopic.replies), driver) to "more_entertainment"
            }
        }

        return when (topic) {
            "driver_wellbeing" -> when {
                isNo -> "Thế thì quá tuyệt rồi $driver ạ! Giữ tinh thần thoải mái thế này chạy xe cực kỳ êm ái luôn." to "none"
                isYes || containsAny(norm, "hoi met", "cung met", "binh thuong") ->
                    "Thế $driver chạy thong thả thôi nhé, về nhà nghỉ ngơi sớm lấy lại sức. Có muốn em mở chút nhạc nhẹ trên Zing MP3 không ạ?" to "music_offer"
                else -> null
            }
            "music_offer", "comfort_chat", "sleepy_chat" -> when {
                isYes -> {
                    val opened = LocalVoiceCommandRouter.tryHandleLocalCommand(context, "mở nhạc", null).handled
                    val msg = if (opened) {
                        "Dạ em mở Zing MP3 ngay cho $driver nghe cho thư giãn đây ạ!"
                    } else {
                        "Dạ $driver cứ nói tên bài hát muốn nghe để em mở ngay nhé!"
                    }
                    msg to "none"
                }
                isNo -> "Vâng ạ, vậy mình cứ giữ không gian yên tĩnh hoặc nói chuyện nhẹ nhàng dọc đường nhé $driver." to "none"
                else -> null
            }
            "work_chat", "home_chat", "trip_chat", "destination_ask" -> when {
                isYes -> "Vâng ạ, chúc $driver mọi việc thật suôn sẻ và lái xe thật bình an nhé!" to "none"
                isNo -> "Thế thì thoải mái quá rồi $driver ạ, cứ thong thả tận hưởng chuyến đi thôi!" to "none"
                else -> null
            }
            else -> null
        }
    }

    private fun matchOfflineChatTopic(context: Context, norm: String, driver: String): String? {
        val topics = loadTopics(context)
        val normTokens = tokenizeMeaningful(norm)
        var bestTopic: ChatTopic? = null
        var bestScore = 0

        for (topic in topics) {
            var score = 0
            for (trig in topic.triggers) {
                when {
                    norm == trig -> score = maxOf(score, trig.length * 4 + 30)
                    containsWholePhrase(norm, trig) -> score = maxOf(score, trig.length * 2 + 12)
                    else -> {
                        // Khớp mờ theo tỷ lệ từ trùng nhau (chịu lỗi mic trên xe hơi)
                        val trigTokens = tokenizeMeaningful(trig)
                        if (trigTokens.size >= 2 && normTokens.isNotEmpty()) {
                            val overlap = trigTokens.count { it in normTokens }
                            val ratio = overlap.toDouble() / trigTokens.size.toDouble()
                            if (overlap >= 2 && ratio >= 0.66) {
                                score = maxOf(score, overlap * 7 + (ratio * 10).roundToInt())
                            }
                        }
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score
                bestTopic = topic
            }
        }

        val looksFactual = containsAny(norm, "la gi", "tai sao", "vi sao", "o dau", "bao nhieu", "ai la", "nhu the nao", "cach lam")
        val minChatScore = if (looksFactual) 36 else 22
        if (bestTopic != null && bestScore >= minChatScore) {
            val formatted = renderTemplate(pickUnique(bestTopic.id, bestTopic.replies), driver)
            recordTurn(bestTopic.followUpTopic)
            return formatted
        }
        return null
    }

    private fun tokenizeMeaningful(norm: String): Set<String> {
        return norm.split(' ')
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .toSet()
    }

    private fun buildNaturalOfflineConversation(
        raw: String,
        norm: String,
        driver: String,
        telemetry: TelemetryData?
    ): String {
        val speed = telemetry?.speedKmh ?: 0

        // 1. Yêu cầu im lặng / bớt nói -> tôn trọng ngay lập tức, không nói dài
        if (containsAny(norm, "im di", "im lang", "dung noi nua", "thoi dung noi", "lam mom", "noi nhieu qua", "tat tieng")) {
            lastFollowUpTopic = "none"
            return "Dạ em im liền ạ, cần gì $driver cứ gọi em nhé!"
        }

        // 2. Chê / trêu "ngu quá / chậm thế / điếc à / không hiểu" -> tự trào duyên dáng, nhận lỗi thật lòng
        if (containsAny(norm, "ngu qua", "ngu the", "con ngu", "chan the", "cham the", "diec a", "khong hieu", "noi linh tinh", "ngao a", "do hoi", "vo dung")) {
            return pickUnique(
                "casual_roast",
                listOf(
                    "Hihi em nhận lỗi luôn $driver ơi, não em đang luyện thêm từng ngày! $driver nói gọn lại một chút em trả lời chuẩn ngay ạ.",
                    "Ui $driver mắng oan... à mà đúng thật, câu vừa rồi em hơi ngố! $driver thử hỏi lại xem em có khôn hơn chưa nào.",
                    "Dạ em xin rút kinh nghiệm sâu sắc ạ! $driver nói lại yêu cầu cụ thể hơn để em phục vụ chuẩn đét nhé."
                )
            )
        }

        // 3. Tâm trạng tiêu cực / bực mình / mệt mỏi / xui xẻo -> ĐỒNG CẢM THẬT, tuyệt đối không "nghe thú vị phết"!
        if (containsAny(norm, "buc minh", "tuc qua", "chan qua", "buon qua", "xui qua", "ton tien", "mat tien", "hong roi", "ap luc", "cai nhau", "kho chiu", "phat dien")) {
            return pickUnique(
                "casual_empathy",
                listOf(
                    "Nghe $driver đang hơi căng thẳng rồi. Thôi hít sâu một hơi cho nhẹ đầu đã $driver nhé, lái xe cứ thong thả thôi, có em ngồi cạnh nghe $driver xả stress đây.",
                    "Thôi đừng bực nữa $driver ơi, chuyện gì rồi cũng có cách gỡ. Để em bật chút nhạc êm hoặc tám chuyện vui cho đỡ nặng đầu nhé?",
                    "Chia sẻ với $driver nhé! Đang cầm vô-lăng cứ giữ tâm lý thật thoải mái, mọi chuyện khó để giải quyết từ từ sau ạ."
                )
            )
        }

        // 4. Lời khen / cảm ơn
        if (containsAny(norm, "gioi qua", "thong minh", "hay qua", "tuyet voi", "xinh", "de thuong", "yeu qua", "ngon lanh", "khon qua")) {
            return pickUnique(
                "casual_praise",
                listOf(
                    "Hihi được $driver khen thế này em phổng mũi mất thôi!",
                    "Cảm ơn $driver nhé, nghe khen là em có thêm năng lượng đồng hành cả chặng đường rồi ạ!",
                    "Dạ em sẽ cố gắng ngày càng khôn hơn để phục vụ $driver thật chu đáo ạ!"
                )
            )
        }
        if (containsAny(norm, "cam on", "thank", "tuyet")) {
            return pickUnique(
                "casual_thanks",
                listOf(
                    "Không có chi đâu $driver ơi, việc của em mà!",
                    "Dạ có gì đâu ạ, $driver cứ lái xe thật vui vẻ nhé!",
                    "Luôn sẵn lòng vì $driver ạ!"
                )
            )
        }

        // 5. Câu hỏi xác nhận / xin ý kiến tích cực ("đúng không", "ổn không", "được không")
        if (containsAny(norm, "dung khong", "phai khong", "on khong", "duoc khong", "hop ly khong")) {
            return pickUnique(
                "casual_q2",
                listOf(
                    "Em thấy hợp lý đấy $driver ạ, cứ phương án nào tiện và an toàn nhất là triển thôi!",
                    "Nghe ổn áp lắm $driver ơi, em ủng hộ phương án của $driver luôn!",
                    "Chuẩn luôn $driver ạ, quyết vậy cho gọn nhé!"
                )
            )
        }

        // 6. Tiếp nối ngắn ("nữa đi", "kể tiếp", "còn gì nữa không")
        if (containsAny(norm, "nua di", "ke tiep", "noi tiep", "con gi nua khong", "ke them")) {
            return pickUnique(
                "casual_more_facts",
                listOf(
                    "Kể $driver nghe một mẹo hay về Fadil nhé: khi dừng đèn đỏ lâu trên 30 giây, $driver cứ giữ phanh ở số D hoặc về N kéo phanh tay sẽ đỡ nóng dầu hộp số CVT hơn đấy ạ!",
                    "Một sự thật thú vị cho đỡ buồn ngủ nè $driver: trung bình một chiếc ô tô có hơn 30 nghìn chi tiết, nhưng thứ quyết định an toàn lớn nhất lại chỉ là 4 mảnh cao su lốp tiếp xúc mặt đường bằng bàn tay thôi!",
                    "Bật mí nhẹ cho $driver: giữ đều ga ở vòng tua 1500 đến 2000 vòng trên Fadil giúp tiết kiệm tới 15 đến 20 phần trăm xăng so với kiểu đạp thốc ga rồi phanh gấp đấy ạ!"
                )
            )
        }

        // 7. Phản hồi tự nhiên, thông minh, ngắn gọn không nhại lại sáo rỗng
        if (speed >= 25) {
            return pickUnique(
                "casual_drv3",
                listOf(
                    "Em nghe rõ rồi $driver ạ! Đang chạy đều $speed cây một giờ, $driver cần em xem thông số xe, tính đường hay kể chuyện cho tỉnh táo cứ bảo nhé.",
                    "Dạ em vẫn đang lắng nghe đây $driver ơi, có cần em hỗ trợ gì trên chặng đường này không ạ?",
                    "Rõ luôn $driver ạ! Cứ cầm lái thật êm nhé, cần tra gì hay mở nhạc cứ ới em."
                )
            )
        }

        return pickUnique(
            "casual_idle3",
            listOf(
                "Dạ em nghe rõ rồi $driver ạ! Cần em kiểm tra xe, tính toán nhanh, gợi ý ăn uống hay tra cứu gì cứ bảo em nhé.",
                "Em đây $driver ơi! Hôm nay mình đi đâu đấy ạ, cần em kiểm tra xe trước khi xuất phát không?",
                "Dạ vâng $driver! Có câu hỏi gì về xe, đường đi hay muốn nghe đố vui cứ nói em nghe nhé."
            )
        )
    }

    private fun vietnameseDayOfWeek(dow: Int): String = when (dow) {
        Calendar.SUNDAY -> "Chủ nhật"
        Calendar.MONDAY -> "Thứ Hai"
        Calendar.TUESDAY -> "Thứ Ba"
        Calendar.WEDNESDAY -> "Thứ Tư"
        Calendar.THURSDAY -> "Thứ Năm"
        Calendar.FRIDAY -> "Thứ Sáu"
        else -> "Thứ Bảy"
    }

    /**
     * Chuyển số đọc bằng chữ Tiếng Việt (từ Zipformer ASR) sang chữ số để tính nhẩm, chia tiền, tính giờ chạy:
     * VD: "hai tram nam muoi nghin chia bon" -> "250 nghin chia 4", "mot tram hai muoi cay" -> "120 cay".
     */
    private fun normalizeSpokenViNumbers(norm: String): String {
        val digitWords = mapOf(
            "khong" to 0, "mot" to 1, "mots" to 1, "hai" to 2, "ba" to 3, "bon" to 4, "tu" to 4,
            "nam" to 5, "lam" to 5, "sau" to 6, "bay" to 7, "tam" to 8, "chin" to 9
        )
        val numTokens = digitWords.keys + setOf("muoi", "tram", "linh", "le", "ruoi")
        val words = norm.split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return norm

        val out = mutableListOf<String>()
        var i = 0
        while (i < words.size) {
            if (words[i] !in numTokens || words[i] == "ruoi" || words[i] == "linh" || words[i] == "le") {
                out.add(words[i])
                i++
                continue
            }
            val start = i
            while (i < words.size && words[i] in numTokens) i++
            val slice = words.subList(start, i)
            val nextWord = words.getOrNull(i)
            val prevWord = out.lastOrNull()
            val mathContext = setOf(
                "cong", "tru", "nhan", "chia", "bang", "nghin", "ngan", "k", "trieu",
                "km", "cay", "tieng", "gio", "phut", "nguoi", "bar", "psi", "can", "ky", "do"
            )
            if (slice.size == 1 && nextWord !in mathContext && prevWord !in mathContext) {
                out.addAll(slice)
                continue
            }
            val parsed = parseViNumberPhrase(slice, digitWords)
            if (parsed != null) {
                if (parsed % 1.0 == 0.0) out.add(parsed.toInt().toString())
                else out.add(parsed.toString())
            } else {
                out.addAll(slice)
            }
        }
        return out.joinToString(" ")
            .replace(Regex("""(\d+)\s+trieu\s+ruoi""")) { "${it.groupValues[1]}.5 trieu" }
            .replace(Regex("""(\d+)\s+nghin\s+ruoi""")) { "${it.groupValues[1]}.5 nghin" }
    }

    private fun parseViNumberPhrase(tokens: List<String>, digits: Map<String, Int>): Double? {
        var total = 0.0
        var idx = 0
        val n = tokens.size
        while (idx < n) {
            val t = tokens[idx]
            when {
                t == "muoi" -> {
                    total += 10
                    idx++
                    if (idx < n && tokens[idx] in digits) {
                        total += digits[tokens[idx]]!!
                        idx++
                    }
                }
                t in digits -> {
                    val d = digits[t]!!
                    val nxt = tokens.getOrNull(idx + 1)
                    when (nxt) {
                        "tram" -> {
                            total += d * 100
                            idx += 2
                            if (idx < n && tokens[idx] == "ruoi") {
                                total += 50
                                idx++
                            } else if (idx < n && (tokens[idx] == "linh" || tokens[idx] == "le")) {
                                idx++
                                if (idx < n && tokens[idx] in digits) {
                                    total += digits[tokens[idx]]!!
                                    idx++
                                }
                            } else if (idx < n && tokens[idx] in digits && tokens.getOrNull(idx + 1) != "muoi") {
                                total += digits[tokens[idx]]!! * 10
                                idx++
                            }
                        }
                        "muoi" -> {
                            total += d * 10
                            idx += 2
                            if (idx < n && tokens[idx] in digits) {
                                total += digits[tokens[idx]]!!
                                idx++
                            } else if (idx < n && tokens[idx] == "ruoi") {
                                total += 5
                                idx++
                            }
                        }
                        "ruoi" -> {
                            total += d + 0.5
                            idx += 2
                        }
                        else -> {
                            total += d
                            idx++
                        }
                    }
                }
                t == "tram" -> {
                    total += 100
                    idx++
                }
                else -> return null
            }
        }
        return if (total > 0 || tokens == listOf("khong")) total else null
    }

    private fun loadTopics(context: Context): List<ChatTopic> {
        cachedTopics?.let { return it }
        val loaded = runCatching {
            val raw = context.assets.open("offline_chat_vi.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = JSONArray(raw)
            val list = mutableListOf<ChatTopic>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val id = obj.optString("id", "topic_$i")
                val followUp = obj.optString("followUpTopic", "none")
                val trigArr = obj.optJSONArray("triggers") ?: JSONArray()
                val repArr = obj.optJSONArray("replies") ?: JSONArray()
                val triggers = mutableListOf<String>()
                for (j in 0 until trigArr.length()) {
                    val t = trigArr.optString(j).trim()
                    if (t.isNotBlank()) triggers.add(t)
                }
                val replies = mutableListOf<String>()
                for (j in 0 until repArr.length()) {
                    val r = repArr.optString(j).trim()
                    if (r.isNotBlank()) replies.add(r)
                }
                if (triggers.isNotEmpty() && replies.isNotEmpty()) {
                    list.add(ChatTopic(id, followUp, triggers, replies))
                }
            }
            list
        }.getOrDefault(emptyList())
        cachedTopics = loaded
        return loaded
    }

    private fun renderTemplate(template: String, driver: String): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val period = when (hour) {
            in 5..10 -> "buổi sáng"
            in 11..13 -> "buổi trưa"
            in 14..17 -> "buổi chiều"
            else -> "buổi tối"
        }
        return template
            .replace("{driver}", driver)
            .replace("{period}", period)
    }

    private fun recordTurn(nextTopic: String) {
        lastFollowUpTopic = nextTopic
        lastTurnTimeMs = System.currentTimeMillis()
    }

    private fun tryMaintenanceLookup(norm: String, prefs: PrefsManager, driver: String): String? {
        if (containsAny(norm, "bao gio thay dau", "khi nao thay dau", "dau may di duoc", "con bao nhieu km thay dau", "lich thay dau", "thay nhot")) {
            val used = (prefs.totalOdoKm - prefs.lastOilChangeKm).coerceAtLeast(0f).roundToInt()
            val remain = (prefs.oilIntervalKm - used).coerceAtLeast(0)
            return if (remain <= 300) {
                "Dầu máy đã chạy $used trên ${prefs.oilIntervalKm} ki-lô-mét, sắp đến hạn rồi. $driver nên đặt lịch thay nhớt 5W-30 và lọc dầu sớm nhé."
            } else {
                "Dầu máy hiện đã chạy $used ki-lô-mét, còn khoảng $remain ki-lô-mét nữa mới tới kỳ thay tiếp theo ở mốc ${prefs.oilIntervalKm} ki-lô-mét ạ."
            }
        }
        if (containsAny(norm, "dau hop so", "dau cvt", "thay dau so")) {
            val used = (prefs.totalOdoKm - prefs.lastCvtChangeKm).coerceAtLeast(0f).roundToInt()
            val remain = (prefs.cvtIntervalKm - used).coerceAtLeast(0)
            return "Dầu hộp số CVT hiện đã chạy $used trên ${prefs.cvtIntervalKm} ki-lô-mét, còn $remain ki-lô-mét nữa mới tới kỳ thay. Xe Fadil dùng hộp số CVT7 nên thay chuẩn dầu NS-3 mỗi 4 vạn cây ạ."
        }
        if (containsAny(norm, "dang kiem", "han dang kiem")) {
            val due = prefs.inspectionDueDate
            return if (due.isBlank()) {
                "$driver chưa nhập ngày hết hạn đăng kiểm trong Cài đặt. Vào tab Bảo dưỡng nhập ngày là Fadil sẽ tự đếm ngược nhắc sớm 15 ngày ạ."
            } else {
                val days = daysUntilDate(due)
                if (days != null) "Hạn đăng kiểm của xe là ngày $due, còn $days ngày nữa ạ."
                else "Hạn đăng kiểm đã lưu là $due ạ."
            }
        }
        if (containsAny(norm, "bao hiem", "han bao hiem")) {
            val due = prefs.insuranceDueDate
            return if (due.isBlank()) {
                "$driver chưa lưu ngày hết hạn bảo hiểm trách nhiệm dân sự trong Cài đặt ạ."
            } else {
                val days = daysUntilDate(due)
                if (days != null) "Hạn bảo hiểm xe là ngày $due, còn $days ngày nữa ạ."
                else "Hạn bảo hiểm đã lưu là $due ạ."
            }
        }
        return null
    }

    private fun tryFadilSpecs(norm: String, driver: String): String? {
        return when {
            containsAny(norm, "ap suat lop", "bom lop", "lop may can", "lop bao nhieu", "cang lop") ->
                "Áp suất lốp chuẩn cho VinFast Fadil là 2 phẩy 2 đến 2 phẩy 3 cân, tương đương 32 đến 33 PSI cho cả bốn bánh. Nếu chở đủ 4 đến 5 người hoặc đi đường trường, $driver có thể bơm 2 phẩy 4 cân ạ."

            containsAny(norm, "nhot may", "dau may loai nao", "thay nhot gi", "may lit nhot", "dung tich nhot") ->
                "VinFast Fadil động cơ 1 phẩy 4 lít dùng nhớt chuẩn 5W-30 đạt tiêu chuẩn Dexos 1. Dung tích thay khoảng 3 phẩy 5 lít, nếu thay cả lọc nhớt là 3 phẩy 7 lít ạ."

            containsAny(norm, "nuoc lam mat", "nuoc mat", "nhiet do nuoc bao nhieu", "soi nuoc") ->
                "Nhiệt độ nước làm mát chuẩn của Fadil từ 85 đến 98 độ C. Lên 102 độ là bắt đầu nóng, trên 108 độ cần tấp lề an toàn và tắt điều hòa ngay. Nhớ dùng nước làm mát màu cam chuẩn Dex-Cool, tuyệt đối không châm nước lã ạ."

            containsAny(norm, "ac quy", "binh dien", "thay binh", "dien ap chuan") ->
                "Fadil dùng ắc quy loại DIN45, 12 vôn 45 am-pe giờ. Điện áp tắt máy khỏe từ 12 phẩy 4 đến 12 phẩy 7 vôn, lúc nổ máy máy phát sạc chuẩn từ 13 phẩy 8 đến 14 phẩy 5 vôn ạ."

            containsAny(norm, "xang 92", "xang 95", "do xang gi", "binh xang bao nhieu lit", "dung tich binh xang") ->
                "VinFast Fadil nên đổ xăng RON 95 để máy êm và tránh kích nổ khi leo dốc. Dung tích bình xăng là 32 lít, chạy đường trường khoảng 5 phẩy 5 đến 6 lít trên 100 cây ạ."

            containsAny(norm, "bugi", "bu gi", "loc gio", "ma phanh", "gat mua") ->
                when {
                    containsAny(norm, "bugi", "bu gi") ->
                        "Bugi zin theo xe Fadil nên kiểm tra mỗi 2 vạn và thay định kỳ ở mốc 4 vạn cây, nếu lên bugi Iridium thì chạy êm và bền tới 8 đến 10 vạn cây ạ."
                    containsAny(norm, "loc gio") ->
                        "Lọc gió động cơ và lọc gió điều hòa Fadil nên xịt bụi mỗi 5 nghìn cây và thay mới mỗi 1 đến 2 vạn cây để máy thoáng và điều hòa mát sâu ạ."
                    containsAny(norm, "gat mua") ->
                        "Gạt mưa trước của VinFast Fadil dùng kích thước 24 inch bên lái và 14 inch bên phụ, gạt sau 10 inch ạ."
                    else ->
                        "Má phanh trước Fadil thường bền khoảng 4 đến 6 vạn cây tùy đường đèo dốc. Nếu nghe tiếng rít nhẹ khi rà phanh, $driver nên kiểm tra sớm ở gara nhé."
                }

            else -> null
        }
    }

    private fun tryMountainAndSafetyTips(norm: String, driver: String): String? {
        return when {
            containsAny(norm, "do deo", "xuong doc", "so l", "chay phanh", "phanh dong co") ->
                "Khi đổ đèo bằng Fadil hộp số CVT, $driver hãy gạt cần số sang chế độ L sớm ngay từ đầu dốc để ghìm máy bằng động cơ. Kết hợp rà phanh nhấp nhả dứt khoát, tuyệt đối không rà phanh liên tục gây cháy phanh nhé."

            containsAny(norm, "mu qua", "di suong mu") ->
                "Đi đường sương mù, $driver nhớ bật đèn cốt và đèn sương mù, không bật đèn pha vì ánh sáng sẽ dội ngược làm lóa mắt. Giữ tốc độ vừa phải và bám vạch kẻ đường bên phải nhé."

            containsAny(norm, "mua to", "duong tron") ->
                "Trời mưa đường trơn, $driver giảm tốc độ, tăng gấp đôi khoảng cách với xe trước và bật sấy kính để giữ tầm nhìn thật rõ. Tránh phanh gấp hoặc đánh lái đột ngột khi qua vũng nước nhé."

            containsAny(norm, "leo deo", "len doc", "vuot xe") ->
                "Khi leo dốc cao hoặc vượt xe trên đèo, $driver đạp ga dứt khoát để hộp số CVT hạ tỷ số truyền tăng lực kéo, đồng thời theo dõi nhiệt độ nước làm mát trên HUD để máy luôn khỏe ạ."

            else -> null
        }
    }

    private fun tryTrafficRules(norm: String, driver: String): String? {
        return when {
            containsAny(norm, "toc do trong khu dan cu", "toc do khu dan cu", "duong doi", "toc do toi da") ->
                "Với ô tô con: trong khu dân cư, đường đôi có dải phân cách cứng tối đa 60 ki-lô-mét trên giờ, đường hai chiều không dải phân cách tối đa 50. Ngoài khu dân cư lần lượt là 90 và 80 ki-lô-mét trên giờ ạ."

            containsAny(norm, "khoang cach an toan") ->
                "Khoảng cách an toàn tối thiểu trên đường khô ráo là: 35 mét khi chạy 60, 55 mét khi chạy 80, 70 mét khi chạy 100 và 100 mét khi chạy 120 ki-lô-mét trên giờ ạ."

            containsAny(norm, "nong do con", "uong ruou", "uong bia") ->
                "Luật quy định nồng độ cồn khi lái xe bằng 0 tuyệt đối. Đã uống rượu bia thì $driver nhất định không cầm lái để đảm bảo an toàn và tránh bị phạt rất nặng nhé."

            containsAny(norm, "vuot den do", "den vang") ->
                "Gặp đèn vàng là phải dừng lại trước vạch dừng, trừ trường hợp xe đã đi quá vạch dừng thì được đi tiếp. Vượt đèn đỏ ô tô hiện bị phạt rất nặng và trừ điểm bằng lái, $driver cứ thong thả chờ nhịp đèn nhé."

            containsAny(norm, "bat den xe may gio", "gio bat den") ->
                "Quy định bắt buộc bật đèn chiếu sáng trên ô tô là từ 18 giờ hôm trước đến 6 giờ sáng hôm sau, hoặc bất kỳ lúc nào trời sương mù, mưa lớn hạn chế tầm nhìn ạ."

            else -> null
        }
    }

    private fun daysUntilDate(dateStr: String): Long? {
        return runCatching {
            val fmt = SimpleDateFormat("dd/MM/yyyy", Locale.US).apply { isLenient = false }
            val target = fmt.parse(dateStr.trim()) ?: return null
            val diff = target.time - System.currentTimeMillis()
            (diff / (24L * 3600L * 1000L))
        }.getOrNull()
    }

    private fun pickUnique(category: String, options: List<String>): String {
        val indexed = options.mapIndexed { idx, text -> "${category}_$idx" to text }
        val fresh = indexed.filterNot { it.first in recentReplyKeys }.ifEmpty { indexed }
        val chosen = fresh.random()
        recentReplyKeys.addLast(chosen.first)
        while (recentReplyKeys.size > 30) recentReplyKeys.removeFirst()
        return chosen.second
    }

    private fun containsWholePhrase(text: String, phrase: String): Boolean {
        val idx = text.indexOf(phrase)
        if (idx < 0) return false
        val beforeOk = idx == 0 || text[idx - 1] == ' '
        val afterIdx = idx + phrase.length
        val afterOk = afterIdx == text.length || text[afterIdx] == ' '
        return beforeOk && afterOk
    }

    private fun containsAny(text: String, vararg keywords: String): Boolean {
        for (k in keywords) {
            if (text.contains(k)) return true
        }
        return false
    }

    private fun foldVi(input: String): String {
        val lower = input.lowercase(Locale.ROOT).replace('đ', 'd')
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
        val stripped = DIACRITICS_REGEX.replace(decomposed, "")
        return MULTI_SPACE_REGEX.replace(NON_ALNUM_REGEX.replace(stripped, " "), " ").trim()
    }

    private fun trySmartPatternReply(rawText: String, norm: String, driver: String, telemetry: TelemetryData? = null): String? {
        // 0. Kể chuyện cười ngắn duyên dáng, tự nhiên cho đỡ buồn ngủ
        if (containsAny(norm, "ke chuyen cuoi", "chuyen cuoi", "ke chuyen gi vui", "cho do buon ngu", "noi gi vui")) {
            val jokes = listOf(
                "Có hai ông bạn đi ô tô, ông phụ bảo: Ê xe hết xăng rồi! Ông lái cười tỉnh bơ: Lo gì, còn tận 20 cây nữa là... xuống dốc rồi!",
                "Vợ hỏi chồng: Anh ơi giữa em với chiếc Fadil anh thương ai hơn? Chồng đáp ngay: Thương em hơn chứ, nhưng xe thì không giận dỗi khi anh về muộn!",
                "Đi khám bác sĩ bảo: Anh phải kiêng đồ ngọt và bớt thức khuya. Bệnh nhân gật gù: Thế em đổi sang uống trà đá với ngủ gật ban ngày được không bác sĩ?",
                "Có anh mới mua xe, bạn hỏi: Xe chạy có tốn xăng không? Anh bảo: Không hề, tháng nào vợ giữ chìa khóa là chẳng tốn giọt nào luôn!",
                "Thầy giáo hỏi: Tại sao cá không bao giờ nói chuyện? Trò đáp nhanh: Thầy thử ngậm đầy nước trong miệng xem có nói nổi không ạ!",
                "Người lái xe giỏi nhất thế giới là ai $driver biết không? Là người ngồi ghế phụ — vì chưa cần cầm vô lăng đã biết hết mọi ổ gà và đèn đỏ phía trước!"
            )
            return pickUnique("short_jokes", jokes)
        }

        // 0B. Gợi ý ăn gì / uống gì theo đúng khung giờ thực tế trong ngày
        if (containsAny(norm, "an gi", "doi qua", "doi bung", "uong gi", "di an")) {
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val suggestion = when (hour) {
                in 5..9 -> "Sáng nay làm bát phở bò nóng hổi, bún riêu hoặc ổ bánh mì giòn kèm ly cà phê sữa đá là tỉnh táo cả ngày luôn $driver ơi!"
                in 10..13 -> "Trưa nay $driver thử làm suất cơm rang dưa bò, bún chả nướng hoặc cơm văn phòng canh chua cá kho cho chắc bụng nhé!"
                in 14..16 -> "Tầm xế chiều thế này làm cốc trà chanh, cà phê sữa hoặc chút bánh ngọt lót dạ là chuẩn bài rồi $driver ạ!"
                in 17..20 -> "Tối nay mà rảnh làm nồi lẩu ấm cúng, đồ nướng hoặc về ăn bữa cơm nhà nóng sốt là hết nước chấm luôn $driver ơi!"
                else -> "Khuya rồi $driver ăn nhẹ thôi nhé, bát cháo nóng, phở đêm hoặc hộp sữa ấm cho êm bụng dễ ngủ ạ!"
            }
            return suggestion
        }

        // 0C. Đồng cảm thực tế khi mệt / buồn ngủ / kẹt xe / nóng / lạnh / chán
        if (containsAny(norm, "buon ngu", "met qua", "met moi", "dau dau", "cang thang")) {
            val spd = telemetry?.speedKmh ?: 0
            return if (spd >= 20) {
                "Nghe $driver hơi mệt rồi đấy! Đang chạy $spd cây một giờ, $driver hạ kính lấy gió trời hoặc ghé trạm nghỉ rửa mặt 5 phút cho thật tỉnh táo nhé. Có muốn em mở nhạc sôi động hay kể chuyện cười cho tỉnh ngủ không ạ?"
            } else {
                "$driver vất vả rồi! Ngả ghế nghỉ mắt tầm 10 phút cho hồi sức rồi hãy chạy tiếp nhé, sức khỏe và an toàn là trên hết ạ."
            }
        }

        if (containsAny(norm, "tac duong", "ket xe", "dong qua", "cham qua")) {
            return pickUnique(
                "traffic_jam",
                listOf(
                    "Đường đông quá $driver cứ bình tĩnh giữ khoảng cách nhé, bật chút nhạc nhẹ nghe cho đỡ sốt ruột ạ!",
                    "Kẹt xe thế này đúng là thử thách kiên nhẫn luôn $driver nhỉ! Thôi cứ thong thả nhích từng chút một cho an toàn, có em ngồi tám chuyện cùng rồi đây."
                )
            )
        }

        if (containsAny(norm, "em ten gi", "em la ai", "gioi thieu ve em", "em bao nhieu tuoi")) {
            return "Em là trợ lý Fadil — vợ hai thông minh trên chiếc VinFast Fadil của $driver đấy ạ! Tuổi thì lúc nào cũng đôi mươi, chuyên canh nhiệt độ máy, chỉ đường và trò chuyện cùng $driver trên mọi cung đường!"
        }
        // 1. Tung đồng xu sấp / ngửa
        if (norm.contains("tung dong xu") || norm.contains("sap hay ngua") || norm.contains("sap ngua")) {
            val side = if (kotlin.random.Random.nextBoolean()) "mặt Sấp" else "mặt Ngửa"
            return "Tung đồng xu xong rồi — ra $side đó $driver ơi!"
        }

        // 2. Chọn số ngẫu nhiên từ A đến B
        if (norm.contains("so ngau nhien") || norm.contains("boc tham so") || norm.contains("chon mot so")) {
            val m = Regex("""(\d+)\s*(?:den|toi|-)\s*(\d+)""").find(norm)
            val a = m?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val b = m?.groupValues?.get(2)?.toIntOrNull() ?: 10
            val lo = minOf(a, b)
            val hi = maxOf(a, b).coerceAtLeast(lo + 1)
            val picked = kotlin.random.Random.nextInt(lo, hi + 1)
            return "Em chọn ngẫu nhiên từ $lo đến $hi thì ra số $picked nhé $driver!"
        }

        // 3. Phân vân chọn giữa A hay B ("chọn giúp anh phở hay bún", "nên ăn cơm hay phở")
        val choiceMatch = Regex("""(?i)(?:chọn giúp|chọn|nên|ăn|uống|đi|mua)\s+(?:anh|em|mình|cho anh|cho em|giữa)?\s*(.{2,35}?)\s+(?:hay là|hay|hoặc)\s+(.{2,35}?)(?:[?!.]|$)""").find(rawText.trim())
        if (choiceMatch != null) {
            val optA = choiceMatch.groupValues[1].trim().trim(',', '.', '?', '!')
            val optB = choiceMatch.groupValues[2].trim().trim(',', '.', '?', '!')
            if (optA.length >= 2 && optB.length >= 2 && !optA.equals(optB, ignoreCase = true)) {
                val chosen = if (kotlin.random.Random.nextBoolean()) optA else optB
                val variants = listOf(
                    "Nếu phân vân giữa $optA và $optB thì em bỏ phiếu cho $chosen nhé $driver ơi — nghe là thấy hợp lý rồi!",
                    "Giữa $optA với $optB, em chọn $chosen cho $driver nha! Triển luôn khỏi phải nghĩ nhiều ạ!",
                    "Thử $chosen đi $driver ơi, hôm sau mình quay lại làm nốt $optA hoặc $optB là vẹn cả đôi đường!"
                )
                return variants.random()
            }
        }

        // 4. Người nói chia sẻ sở thích ("anh thích...", "tôi thích...", "mình thích...")
        val likeMatch = Regex("""(?i)(?:anh|em|tôi|mình)\s+(?:rất\s+|cực\s+)?thích\s+(.{3,45})""").find(rawText.trim())
        if (likeMatch != null) {
            val thing = likeMatch.groupValues[1].trim().trim(',', '.', '?', '!')
            if (thing.length >= 3) {
                return "Ồ, $driver thích $thing à! Gu đỉnh đấy, hôm nào rảnh làm ngay cho thoải mái nhé!"
            }
        }

        // 5. Người nói kể đang đi / sắp đi đâu ("anh đang đi...", "mình chuẩn bị đi...")
        val tripMatch = Regex("""(?i)(?:anh|em|tôi|mình)\s+(?:đang|sắp|chuẩn bị)\s+đi\s+(.{2,40})""").find(rawText.trim())
        if (tripMatch != null) {
            val place = tripMatch.groupValues[1].trim().trim(',', '.', '?', '!')
            if (place.length >= 2 && !norm.contains("dan duong") && !norm.contains("chi duong")) {
                return "Đi $place thích quá còn gì! $driver cứ cầm lái thật êm, em luôn theo dõi xe và trò chuyện cùng $driver nhé!"
            }
        }

        return null
    }

}
