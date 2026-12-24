package com.fadil.obdhud.assistant

import android.content.Context
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import org.json.JSONArray
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bộ não Hội thoại & Hỏi đáp Tiếng Việt 100% OFFLINE (< 5ms) cho VinFast Fadil 2019 & OXPRO X360:
 * - Đọc kho hội thoại mở rộng từ `assets/offline_chat_vi.json` (có ngữ cảnh đa lượt 90 giây & chống lặp).
 * - Nguyên tắc cốt lõi: MỌI cuộc trò chuyện, hỏi thăm, tâm sự, thông số xe, bảo dưỡng, tính nhẩm,
 *   luật giao thông, lái đèo, giải trí đều trả lời TỨC THÌ OFFLINE như người thật.
 * - CHỈ trả về `null` (nhường sang Gemini Pro WebView) khi người dùng thực sự cần tra cứu thông tin
 *   ONLINE thời gian thực / kiến thức mở / hoặc gọi trực tiếp "hỏi Gemini...".
 */
object OfflineVietnameseBrain {

    private data class ChatTopic(
        val id: String,
        val followUpTopic: String,
        val triggers: List<String>,
        val replies: List<String>
    )

    @Volatile private var cachedTopics: List<ChatTopic>? = null
    private val recentReplyKeys = ArrayDeque<String>()
    private var lastFollowUpTopic: String = "none"
    private var lastTurnTimeMs: Long = 0L

    private val DIACRITICS_REGEX = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val NON_ALNUM_REGEX = Regex("""[^a-z0-9\s.+\-*/]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")
    private val MATH_EXPR_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*(cong|\+|tru|-|nhan|x|\*|chia|/)\s*(\d+(?:[.,]\d+)?)""")
    private val FUEL_KM_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*(km|cay|cay so)""")
    private val BAR_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*(bar|ky|can)""")
    private val PSI_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*psi""")

    fun tryReply(
        context: Context,
        rawText: String,
        telemetry: TelemetryData? = null
    ): String? {
        val raw = rawText.trim()
        if (raw.isBlank()) return null
        val norm = foldVi(raw)

        // 0. CHỈ chuyển sang Gemini Pro khi thực sự cần tra cứu thông tin ONLINE / kiến thức mở
        if (needsOnlineLookup(norm)) {
            lastFollowUpTopic = "none"
            return null
        }

        val prefs = PrefsManager(context)
        val driver = prefs.driverName.ifBlank { "quý khách" }
        val now = System.currentTimeMillis()
        val isRecentContext = lastFollowUpTopic != "none" && (now - lastTurnTimeMs) <= 90_000L

        // 1. Máy tính nhẩm & quy đổi nhanh (PSI/bar, tiền xăng theo km)
        tryMathOrConversion(norm, prefs)?.let {
            recordTurn("none")
            return it
        }

        // 2. Tra cứu trực tiếp lịch bảo dưỡng, dầu máy, dầu hộp số CVT, đăng kiểm, bảo hiểm
        tryMaintenanceLookup(norm, prefs, driver)?.let {
            recordTurn("none")
            return it
        }

        // 3. Chuyên gia kỹ thuật VinFast Fadil 2019 (1.4L + CVT7 JF015E)
        tryFadilSpecs(norm, driver)?.let {
            recordTurn("none")
            return it
        }

        // 4. Cố vấn kỹ năng lái đèo dốc, sương mù, mưa to, an toàn
        tryMountainAndSafetyTips(norm, driver)?.let {
            recordTurn("none")
            return it
        }

        // 5. Luật giao thông cơ bản (tốc độ, khoảng cách, nồng độ cồn)
        tryTrafficRules(norm, driver)?.let {
            recordTurn("none")
            return it
        }

        // 6. Tiếp nối hội thoại đa lượt tự nhiên (khi quý khách trả lời ngắn: "ừ", "có", "không", "nữa đi"...)
        if (isRecentContext) {
            tryContextualFollowUp(context, norm, driver, lastFollowUpTopic)?.let { (reply, nextTopic) ->
                recordTurn(nextTopic)
                return reply
            }
        }

        // 7. Khớp kho hội thoại tự nhiên offline_chat_vi.json bằng chấm điểm trọng số
        val topics = loadTopics(context)
        var bestTopic: ChatTopic? = null
        var bestScore = 0
        for (topic in topics) {
            var score = 0
            for (trig in topic.triggers) {
                if (norm == trig) {
                    score = maxOf(score, trig.length * 3 + 20)
                } else if (containsWholePhrase(norm, trig)) {
                    score = maxOf(score, trig.length * 2 + 8)
                }
            }
            if (score > bestScore) {
                bestScore = score
                bestTopic = topic
            }
        }
        if (bestTopic != null && bestScore > 0) {
            val formatted = renderTemplate(pickUnique(bestTopic.id, bestTopic.replies), driver)
            recordTurn(bestTopic.followUpTopic)
            return formatted
        }

        // 8. Phản hồi trò chuyện tự nhiên 100% OFFLINE cho mọi câu tán gẫu đời thường
        // (Không đẩy câu nói chuyện bình thường sang Gemini gây chậm trễ!)
        val casualReply = buildNaturalOfflineConversation(norm, driver, telemetry)
        recordTurn("casual_chat")
        return casualReply
    }

    /**
     * Xác định các câu hỏi THỰC SỰ cần tra cứu Internet / dữ liệu thời gian thực / kiến thức mở sâu.
     */
    private fun needsOnlineLookup(norm: String): Boolean {
        return containsAny(
            norm,
            // Gọi trực tiếp AI / tra mạng
            "hoi gemini", "gemini oi", "tra mang", "tim tren mang", "len mang",
            "google", "tra cuu", "tim hieu ve",
            // Dữ liệu thời gian thực
            "du bao thoi tiet", "thoi tiet hom nay", "thoi tiet ngay mai", "thoi tiet tuan",
            "gia vang", "ty gia", "gia xang hom nay", "chung khoan", "bitcoin",
            "ket qua bong da", "ty so", "lich thi dau", "xo so", "tin tuc", "bao moi",
            // Kiến thức bách khoa / dịch thuật / viết nội dung / địa điểm cụ thể
            "dich sang tieng", "tieng anh la gi", "viet bai", "soan van", "giai thich chi tiet",
            "lich su cua", "ai la nguoi", "tong thong", "thu tuong", "dan so", "thu do cua",
            "cach nau", "cong thuc lam", "dia chi quan", "nha hang nao ngon", "khach san nao",
            "quan an nao ngon", "benh vien nao", "review xe"
        )
    }

    private fun tryContextualFollowUp(
        context: Context,
        norm: String,
        driver: String,
        topic: String
    ): Pair<String, String>? {
        val isYes = norm in setOf("co", "u", "uh", "vang", "da", "ok", "duoc", "duoc day", "dung roi", "chuan", "dong y", "nha", "nhe")
        val isNo = norm in setOf("khong", "khong can", "thoi", "ke", "binh thuong", "chua", "khong sao", "khong met")
        val isMore = containsAny(norm, "ke tiep", "nua di", "tiep di", "cau khac", "them cau")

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

    private fun buildNaturalOfflineConversation(
        norm: String,
        driver: String,
        telemetry: TelemetryData?
    ): String {
        val speed = telemetry?.speedKmh ?: 0
        // Câu hỏi nhẹ nhàng nhưng không phải tra mạng
        if (containsAny(norm, "khong", "nhi", "phai khong", "dung khong", "sao", "the nao")) {
            return pickUnique(
                "casual_q",
                listOf(
                    "Em cũng nghĩ vậy đấy $driver ạ! Miễn là $driver thấy thoải mái và lái xe an toàn là chuẩn nhất rồi.",
                    "Nghe hợp lý lắm $driver ơi! Nếu cần tra thêm thông tin mới trên mạng thì $driver cứ nói hỏi Gemini nhé.",
                    "Đúng rồi $driver ạ! Đi đường có chuyện nói qua nói lại thế này đỡ buồn ngủ hẳn luôn."
                )
            )
        }
        if (speed >= 25) {
            return pickUnique(
                "casual_driving",
                listOf(
                    "Dạ em nghe rõ rồi $driver ạ! Hiện xe đang chạy êm ở $speed cây một giờ, $driver cứ tập trung đường phía trước nhé.",
                    "Vâng $driver ơi, em vẫn đang lắng nghe $driver đây! Cần mở nhạc, chuyển bài hay kể chuyện cười cho vui thì cứ bảo em nhé.",
                    "Nghe $driver kể chuyện thú vị quá! Cứ giữ đều tay lái nhé $driver, có em ngồi đồng hành suốt chặng đường rồi ạ."
                )
            )
        }
        return pickUnique(
            "casual_idle",
            listOf(
                "Dạ em nghe rõ rồi $driver ạ! Có chuyện gì hay $driver cứ kể tiếp cho em nghe với nhé.",
                "Vâng $driver ơi! Em luôn sẵn sàng trò chuyện cùng $driver. Còn nếu cần tra tin tức hay kiến thức trên mạng thì $driver cứ nói hỏi Gemini nhé.",
                "Hiểu ý $driver rồi ạ! Hôm nay $driver muốn mở chút nhạc, nghe đố vui hay trò chuyện tiếp ạ?"
            )
        )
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

    private fun tryMathOrConversion(norm: String, prefs: PrefsManager): String? {
        if (containsAny(norm, "tien xang", "het bao nhieu xang", "ton bao nhieu xang")) {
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
        }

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
                    if (abs(b) < 1e-9) return "Không thể chia cho 0 được quý khách ạ."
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
}
