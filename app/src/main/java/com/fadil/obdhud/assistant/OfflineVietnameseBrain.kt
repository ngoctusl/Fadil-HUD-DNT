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
    private data class DialogueTurn(
        val userRaw: String,
        val userNorm: String,
        val domain: String,
        val reply: String,
        val timeMs: Long,
        val speakerName: String = ""
    )

    private const val HISTORY_PREFS = "fadil_conv_history_prefs"
    private const val KEY_RECENT_TURNS = "recent_turns_json"
    private val recentTurns = ArrayDeque<DialogueTurn>()
    @Volatile private var historyLoaded = false

    fun ensureHistoryLoaded(context: Context) {
        if (historyLoaded) return
        synchronized(recentTurns) {
            if (historyLoaded) return
            historyLoaded = true
            runCatching {
                val raw = context.applicationContext
                    .getSharedPreferences(HISTORY_PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_RECENT_TURNS, null) ?: return
                val arr = JSONArray(raw)
                recentTurns.clear()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("u", "")
                    val un = o.optString("un", "")
                    val d = o.optString("d", "chat")
                    val a = o.optString("a", "")
                    val ts = o.optLong("ts", 0L)
                    val spk = o.optString("spk", "")
                    if (u.isNotBlank() && a.isNotBlank()) {
                        recentTurns.addLast(DialogueTurn(u, un, d, a, ts, spk))
                    }
                }
                while (recentTurns.size > 12) recentTurns.removeFirst()
            }
        }
    }

    private fun persistHistory(context: Context?) {
        val ctx = context?.applicationContext ?: return
        runCatching {
            val arr = JSONArray()
            synchronized(recentTurns) {
                for (t in recentTurns) {
                    arr.put(org.json.JSONObject().apply {
                        put("u", t.userRaw.take(220))
                        put("un", t.userNorm.take(220))
                        put("d", t.domain)
                        put("a", t.reply.take(360))
                        put("ts", t.timeMs)
                        put("spk", t.speakerName)
                    })
                }
            }
            ctx.getSharedPreferences(HISTORY_PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_RECENT_TURNS, arr.toString()).apply()
        }
    }
    private var lastAssistantSpokenReply: String = ""
    private var lastUserTopicHint: String = ""
    private var lastDomain: String = "none"
    private var activeEntity: String = "none"
    private var activeEntityMs: Long = 0L

    private var currentTurnSpeaker: String = ""

    fun getRecentTurnsForLlm(): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        return synchronized(recentTurns) {
            recentTurns
                .filter { (now - it.timeMs) <= 60 * 60_000L }
                .takeLast(10)
                .map { t ->
                    val taggedUser = if (t.speakerName.isNotBlank()) "[${t.speakerName}]: ${t.userRaw}" else t.userRaw
                    taggedUser to t.reply
                }
        }
    }

    fun recordExternalTurn(userRaw: String, assistantReply: String, speakerName: String? = null, context: Context? = null) {
        if (context != null) ensureHistoryLoaded(context)
        val norm = normalizeAsrPhoneticTypos(foldVi(userRaw))
        rememberTurn(userRaw, norm, "gemini_headless", assistantReply, speakerName?.trim().orEmpty(), context)
        detectAndTrackEntity(norm)
        recordTurn("casual_chat")
        // Tự bắt các gợi ý hành động từ câu trả lời của AI online (Gemini/Groq/Live) để người lái đáp ngắn "ừ làm đi / chọn cái thứ hai"
        val lowerRep = assistantReply.lowercase(Locale("vi", "VN"))
        val looksLikeOffer = lowerRep.contains("?") ||
            listOf("cần em", "muốn em", "bảo em", "để em", "em mở", "em tìm", "nhé", "không?").any { lowerRep.contains(it) }
        if (looksLikeOffer) {
            val extracted = extractSuggestedActionsInOrder(assistantReply)
            if (extracted.isNotEmpty()) {
                lastProactiveQuestion = assistantReply.trim()
                lastProactiveActions = extracted
                lastProactiveAtMs = System.currentTimeMillis()
            }
        }
    }

    @Volatile private var lastProactiveQuestion: String = ""
    @Volatile private var lastProactiveActions: List<String> = emptyList()
    @Volatile private var lastProactiveAtMs: Long = 0L

    /**
     * Tự phân tích câu trợ lý vừa nói (nội bộ hoặc AI online) thành danh sách tối đa 3 hành động
     * theo ĐÚNG THỨ TỰ xuất hiện trong câu (VD: "mở nhạc sôi động hay tìm quán cà phê" -> [PLAY_ENERGETIC_MUSIC, FIND_CAFE]).
     */
    fun extractSuggestedActionsInOrder(text: String): List<String> {
        val lower = text.lowercase(Locale("vi", "VN"))
        val patterns: List<Pair<String, List<String>>> = listOf(
            "FIND_PHARMACY" to listOf("hiệu thuốc", "nhà thuốc"),
            "FIND_CAFE" to listOf("quán cà phê", "uống cà phê", "cà phê gần"),
            "FIND_RESTAURANT" to listOf("quán ăn", "nhà hàng", "đi ăn"),
            "FIND_GAS" to listOf("cây xăng", "trạm xăng", "đổ xăng"),
            "FIND_REST_STOP" to listOf("trạm dừng nghỉ", "chỗ dừng nghỉ", "chỗ thoáng dừng nghỉ", "dừng nghỉ"),
            "PLAY_ENERGETIC_MUSIC" to listOf("nhạc sôi động", "nhạc remix"),
            "PLAY_KIDS_MUSIC" to listOf("nhạc thiếu nhi"),
            "PLAY_LULLABY_MUSIC" to listOf("bài ru", "nhạc ru"),
            "PLAY_CHILL_MUSIC" to listOf("nhạc dịu nhẹ", "nhạc chill", "nhạc nhẹ"),
            "PLAY_AUTO_MUSIC" to listOf("mở zing mp3", "bật nhạc", "mở nhạc"),
            "QUIET_MODE" to listOf("chế độ yên tĩnh"),
            "VOLUME_DOWN" to listOf("giảm nhỏ nhạc", "giảm nhỏ âm lượng", "giảm âm lượng"),
            "VOLUME_UP" to listOf("tăng âm lượng", "mở to nhạc"),
            "TELL_JOKE" to listOf("kể chuyện vui", "chuyện cười")
        )
        val matched = mutableListOf<Pair<Int, String>>()
        for ((tag, keys) in patterns) {
            var bestIdx = Int.MAX_VALUE
            for (k in keys) {
                val idx = lower.indexOf(k)
                if (idx in 0 until bestIdx) bestIdx = idx
            }
            if (bestIdx != Int.MAX_VALUE) {
                matched.add(bestIdx to tag)
            }
        }
        val ordered = matched.sortedBy { it.first }.map { it.second }.distinct()
        // Nếu đã có loại nhạc cụ thể (sôi động/thiếu nhi/ru/chill) thì bỏ PLAY_AUTO_MUSIC trùng lặp
        val hasSpecificMusic = ordered.any {
            it == "PLAY_ENERGETIC_MUSIC" || it == "PLAY_KIDS_MUSIC" || it == "PLAY_LULLABY_MUSIC" || it == "PLAY_CHILL_MUSIC"
        }
        val filtered = if (hasSpecificMusic) ordered.filterNot { it == "PLAY_AUTO_MUSIC" } else ordered
        return filtered.take(3)
    }

    /**
     * Lưu câu trợ lý vừa chủ động hỏi/gợi ý (từ AmbientCompanionEngine hoặc LocalVoiceCommandRouter)
     * vào lịch sử hội thoại + danh sách hành động nối tiếp theo đúng thứ tự (hiệu lực 90 giây).
     */
    fun recordProactiveAssistantTurn(
        assistantQuestion: String,
        suggestedActionTag: String = "",
        context: Context? = null
    ) {
        val clean = assistantQuestion.trim()
        if (clean.isBlank()) return
        if (context != null) ensureHistoryLoaded(context)
        val extracted = extractSuggestedActionsInOrder(clean).toMutableList()
        if (suggestedActionTag.isNotBlank() && suggestedActionTag != "GENERAL_CARE" && !extracted.contains(suggestedActionTag)) {
            extracted.add(0, suggestedActionTag)
        }
        lastProactiveQuestion = clean
        lastProactiveActions = extracted.take(3)
        lastProactiveAtMs = System.currentTimeMillis()
        rememberTurn("(Fadil chủ động hỏi)", "", "proactive_care", clean, "", context)
        recordTurn("proactive_care")
    }

    fun getLastAssistantMessage(context: Context? = null): String? {
        if (context != null) ensureHistoryLoaded(context)
        val direct = lastAssistantSpokenReply.trim()
        if (direct.isNotBlank()) return direct
        synchronized(recentTurns) {
            return recentTurns.lastOrNull()?.reply?.trim()?.takeIf { it.isNotBlank() }
        }
    }

    fun peekPendingProactiveActions(maxAgeMs: Long = 90_000L): Pair<List<String>, String>? {
        val actions = lastProactiveActions
        val q = lastProactiveQuestion
        val ts = lastProactiveAtMs
        if (actions.isEmpty() || ts <= 0L) return null
        if (System.currentTimeMillis() - ts > maxAgeMs) return null
        return actions to q
    }

    fun peekPendingProactiveAction(maxAgeMs: Long = 90_000L): Pair<String, String>? {
        val pair = peekPendingProactiveActions(maxAgeMs) ?: return null
        return pair.first.first() to pair.second
    }

    fun clearPendingProactiveAction() {
        lastProactiveActions = emptyList()
        lastProactiveAtMs = 0L
    }

    fun isDeterministicLocalQuery(rawText: String): Boolean {
        val norm = normalizeAsrPhoneticTypos(foldVi(rawText))
        if (norm.isBlank()) return false
        if (activeRiddle != null || activeWordChainLastSyllable != null || activeTrueFalse != null) return true
        // Không chặn AI online với các câu hỏi giải thích, tư vấn, so sánh hoặc hỏi tiêu thụ điện/xăng của thiết bị
        if (containsAny(
                norm,
                "su dung", "ton ", "hao ", "nhieu dien", "nhieu xang", "man hinh",
                "co nen", "anh huong", "tai sao", "vi sao", "giai thich", "so sanh",
                "nhung ma", "van de", "chu khong"
            )
        ) {
            return false
        }
        return containsAny(
            norm,
            "may gio", "hom nay thu may", "ngay bao nhieu", "may ngay nua",
            "xang con", "con xang", "nuoc lam mat", "nhiet do nuoc", "nhiet do xe", "nhiet do may", "nhiet do dong co", "xe bao nhieu do", "may bao nhieu do", "nuoc nong",
            "ac quy", "dien ap", "toc do", "vong tua", "do cao", "do doc",
            "tinh trang xe", "tinh trang may", "tinh trang dong co", "kiem tra xe", "kiem tra may", "kiem tra dong co",
            "may moc", "may khoe khong", "may on khong", "may co sao khong", "may the nao", "thong so may", "thong so xe",
            "suc khoe xe", "tom tat chuyen di",
            "thay dau", "thay nhot", "dau cvt", "dang kiem", "bao hiem",
            "nho giup", "ghi nho", "nay anh dan gi", "xoa ghi nho",
            "do vui", "choi noi tu", "do dung sai", "tung dong xu", "so ngau nhien",
            "du xang di", "may gio toi", "cham diem tay lai", "nen dung nghi",
            "do day binh", "tien xang", "chia ", "cong ", "nhan ", "tru ",
            "an xang", "tieu thu xang", "hao xang", "het bao nhieu lit", "ton bao nhieu lit",
            "di duoc bao nhieu", "chay duoc bao nhieu", "quang duong", "van toc trung binh", "toc do trung binh",
            "lai duoc bao lau", "thoi gian lai", "diem eco", "diem tiet kiem",
            "chan ga", "buom ga", "tai may", "tai dong co", "khi nap", "nhiet do khi nap", "nhiet do ngoai xe",
            "check engine", "ma loi", "loi gi", "co loi khong", "den vang", "bao loi",
            "cua xe", "cua nao", "dong het cua", "cop xe", "day an toan",
            "dang phat bai", "bai gi day", "dang nghe bai", "ten bai hat", "dang mo bai",
            "dung tich binh", "co lop", "ap suat lop chuan", "may lit dau", "may lit nhot", "loai nhot",
            "thong so fadil", "dong co fadil", "hop so fadil", "dau so fadil", "nuoc lam mat fadil",
            "obd co chay", "ket noi obd", "doc duoc obd"
        )
    }

    /**
     * Nhận diện câu hỏi cần dữ liệu trực tiếp theo thời gian thực (thời tiết Open-Meteo, giá vàng, tỷ giá, tin tức, mở Gemini)
     * để đi thẳng qua OnlineQuickLookupEngine thay vì để LLM không có dữ liệu sống đoán mò.
     */
    fun isLiveWebLookupQuery(rawText: String): Boolean {
        val norm = normalizeAsrPhoneticTypos(foldVi(rawText))
        if (norm.isBlank()) return false
        return containsAny(
            norm,
            "thoi tiet", "du bao thoi tiet", "troi co mua", "hom nay co mua", "ngay mai co mua",
            "nhiet do ngoai troi", "nhiet do o ", "nhiet do tai ",
            "gia vang", "vang sjc", "ty gia", "ti gia", "do la", "usd", "euro", "yen nhat", "nhan dan te", "won han", "bang anh",
            "gia xang", "gia dau", "tin tuc", "thoi su", "co tin gi", "tin moi", "tin nong", "doc bao", "diem tin",
            "ket qua bong da", "ty so", "ti so", "chung khoan", "vnindex", "xo so",
            "bitcoin", "btc", "ethereum", "eth", "tien ao",
            "mo gemini", "hoi gemini", "tra mang"
        )
    }

    private fun detectAndTrackEntity(norm: String) {
        val entity = when {
            containsAny(norm, "nuoc lam mat", "nuoc mat", "nhiet do nuoc", "nhiet do may", "nhiet do xe", "nhiet do dong co", "ket nuoc") -> "coolant"
            containsAny(norm, "ac quy", "binh dien", "dien ap", "cau binh", "kich binh") -> "battery"
            containsAny(norm, "xang", "binh xang", "ron 95", "ron 92") -> "fuel"
            containsAny(norm, "hop so", "cvt", "dau so", "so l") -> "cvt"
            containsAny(norm, "lop", "ap suat lop", "bom lop", "no lop") -> "tires"
            containsAny(norm, "nhot", "dau may", "thay dau") -> "oil"
            containsAny(norm, "phanh", "ma phanh", "abs", "dau phanh") -> "brake"
            containsAny(norm, "dieu hoa", "may lanh", "loc gio") -> "ac"
            containsAny(norm, "bugi", "bu gi") -> "sparkplug"
            else -> null
        }
        if (entity != null) {
            activeEntity = entity
            activeEntityMs = System.currentTimeMillis()
        }
    }
    private var lastNumericValue: Double? = null
    private var lastNumericUnit: String = ""
    private var lastNumericTimeMs: Long = 0L
    private var lastUserMood: String = "neutral"
    private var lastMoodTimeMs: Long = 0L
    private var activeRiddle: RiddleItem? = null
    private var activeWordChainLastSyllable: String? = null
    private var activeWordChainScore: Int = 0
    private val usedWordChainWords = HashSet<String>()

    private data class TrueFalseItem(
        val statement: String,
        val isTrue: Boolean,
        val explanation: String
    )
    private var activeTrueFalse: TrueFalseItem? = null
    private var activeTrueFalseScore: Int = 0

    private val WORD_CHAIN_BANK = listOf(
        "bình an", "an toàn", "toàn diện", "diện tích", "tích cực", "cực đỉnh", "đỉnh cao", "cao nguyên",
        "nguyên bản", "bản lĩnh", "lĩnh hội", "hội tụ", "tụ họp", "họp mặt", "mặt trời", "trời xanh",
        "xanh biếc", "biếc ngọc", "ngọc ngà", "ngà voi", "voi rừng", "rừng già", "già dặn", "dặn dò",
        "dò đường", "đường trường", "trường học", "học hỏi", "hỏi thăm", "thăm hỏi", "hỏi đáp", "đáp án",
        "án binh", "binh pháp", "pháp luật", "luật lệ", "lệ làng", "làng quê", "quê hương", "hương thơm",
        "thơm ngon", "ngon lành", "lành mạnh", "mạnh mẽ", "mẽ ngoài", "ngoài trời", "trời đất", "đất nước",
        "nước mát", "mát mẻ", "mẻ lưới", "lưới điện", "điện áp", "áp suất", "suất ăn", "ăn sáng",
        "sáng suốt", "suốt đêm", "đêm khuya", "khuya khoắt", "khoắt sâu", "sâu sắc", "sắc nét", "nét đẹp",
        "đẹp mắt", "mắt mèo", "mèo mướp", "mướp đắng", "đắng cay", "cay nồng", "nồng ấm", "ấm áp",
        "áp lực", "lực kéo", "kéo dài", "dài hạn", "hạn chế", "chế tạo", "tạo hình", "hình ảnh",
        "ảnh hưởng", "hưởng thụ", "thụ hưởng", "hưởng ứng", "ứng dụng", "dụng cụ", "cụ thể", "thể thao",
        "thao tác", "tác phẩm", "phẩm chất", "chất lượng", "lượng mưa", "mưa rào", "rào chắn", "chắn gió",
        "gió mùa", "mùa xuân", "xuân về", "về nhà", "nhà cửa", "cửa sổ", "sổ tay", "tay lái",
        "lái xe", "xe cộ", "cộ bàn", "bàn tay", "tay nghề", "nghề nghiệp", "nghiệp dư", "dư dả",
        "vui vẻ", "vẻ đẹp", "đẹp trai", "trai tráng", "tráng lệ", "tự tin", "tin tưởng", "tưởng tượng",
        "tượng đài", "đài sen", "sen hồng", "hồng hào", "hào hứng", "hứng khởi", "khởi hành", "hành trình",
        "trình độ", "độ cao", "cao tốc", "tốc độ", "độ dốc", "dốc đứng", "đứng vững", "vững vàng"
    )

    private val TRUE_FALSE_BANK = listOf(
        TrueFalseItem("Bơm lốp xe quá căng sẽ giúp xe bám đường tốt hơn khi trời mưa.", false, "Sai ạ! Lốp quá căng làm giảm diện tích tiếp xúc mặt đường, dễ trượt bánh khi trời mưa và mòn giữa lốp."),
        TrueFalseItem("Đèo Pha Đin là một trong Tứ đại đỉnh đèo của vùng Tây Bắc Việt Nam.", true, "Đúng luôn ạ! Pha Đin nối Sơn La và Điện Biên, cùng với Ô Quy Hồ, Khau Phạ và Mã Pí Lèng."),
        TrueFalseItem("Khi đổ đèo dốc dài bằng xe số tự động CVT, nên gạt về số N thả trôi cho tiết kiệm xăng.", false, "Sai hoàn toàn ạ! Về N thả trôi cực kỳ nguy hiểm vì mất phanh động cơ, rà phanh liên tục sẽ gây cháy phanh."),
        TrueFalseItem("Âm thanh truyền trong nước nhanh hơn trong không khí khoảng 4 lần.", true, "Đúng ạ! Vận tốc âm thanh trong nước khoảng 1.480 mét/giây, nhanh gấp hơn 4 lần trong không khí."),
        TrueFalseItem("Nước làm mát màu cam trên VinFast Fadil có thể pha thêm nước màu xanh bình thường.", false, "Sai ạ! Nước cam Dex-Cool (OAT) mà trộn với nước xanh (IAT) sẽ phản ứng tạo cặn đóng tắc két nước."),
        TrueFalseItem("Mật ong tự nhiên nguyên chất gần như không bao giờ bị hỏng nếu đậy kín.", true, "Đúng ạ! Các nhà khảo cổ từng tìm thấy hũ mật ong hơn 3.000 năm tuổi trong kim tự tháp vẫn ăn được."),
        TrueFalseItem("Bật đèn pha chiếu xa khi đi trong sương mù dày giúp nhìn đường rõ hơn.", false, "Sai ạ! Ánh sáng đèn pha chiếu xa sẽ phản xạ ngược lại từ hạt sương làm lóa mắt, phải dùng đèn cốt và đèn sương mù."),
        TrueFalseItem("Một ngày trên sao Kim dài hơn cả một năm của chính nó.", true, "Đúng ạ! Sao Kim tự quay một vòng mất 243 ngày Trái Đất, còn quay quanh Mặt Trời chỉ mất 225 ngày."),
        TrueFalseItem("Khi đỗ xe số tự động trên dốc, nên kéo phanh tay trước rồi mới gạt cần số về P.", true, "Đúng chuẩn luôn ạ! Cách đó giúp trọng lượng xe tựa vào phanh tay, bảo vệ chốt khóa hộp số."),
        TrueFalseItem("Bạch tuộc có tới ba trái tim và máu màu xanh lam.", true, "Đúng ạ! Hai tim bơm máu qua mang, một tim bơm đi khắp cơ thể và máu chúng giàu đồng nên có màu xanh."),
        TrueFalseItem("Trong khu dân cư có dải phân cách cứng, ô tô con được phép chạy tối đa 60 cây một giờ.", true, "Đúng ạ! Đường đôi có dải phân cách cứng tối đa 60, còn đường hai chiều không dải phân cách tối đa 50."),
        TrueFalseItem("Sét không bao giờ đánh hai lần vào cùng một chỗ.", false, "Sai ạ! Sét rất hay đánh nhiều lần vào các tòa nhà cao tầng hoặc đỉnh núi cao có cột thu lôi.")
    )

    private val FUN_FACTS_POOL = listOf(
        "Đỉnh Fansipan cao 3.143 mét từng được gọi là Nóc nhà Đông Dương, và trên đó nhiệt độ thường thấp hơn dưới chân núi Sa Pa khoảng 8 đến 10 độ C đấy {driver} ạ!",
        "Trên cơ thể người, mũi và tai là hai bộ phận tiếp tục thay đổi nhẹ kích thước suốt cuộc đời nhờ mô sụn và trọng lực.",
        "Hộp số vô cấp CVT trên VinFast Fadil dùng dây đai thép đẩy thay vì bánh răng cố định nên chuyển tỷ số truyền cực êm, không bị giật cục khi đi phố.",
        "Cá heo ngủ bằng cách chỉ cho một nửa bộ não nghỉ ngơi, nửa còn lại vẫn thức để nổi lên thở và canh chừng kẻ săn mồi!",
        "Màu đỏ trên xe ô tô là một trong những màu dễ nhận diện nhất trong điều kiện trời nhiều mây hoặc chạng vạng chiều.",
        "Việt Nam là một trong hai quốc gia xuất khẩu cà phê lớn nhất thế giới, đặc biệt là cà phê Robusta đậm vị!",
        "Mỗi khi bạn cười sảng khoái khoảng 10 đến 15 phút, cơ thể giải phóng endorphin giúp giảm căng thẳng rõ rệt khi lái xe đường dài.",
        "Sơn La có hồ thủy điện lớn nhất Đông Nam Á, công suất 2.400 mê-ga-oát, cung cấp nguồn điện cực lớn cho cả nước đấy {driver} ạ!"
    )

    private fun rememberTurn(
        userRaw: String,
        userNorm: String,
        domain: String,
        reply: String,
        speakerName: String = currentTurnSpeaker,
        context: Context? = null
    ) {
        lastAssistantSpokenReply = reply
        lastDomain = domain
        synchronized(recentTurns) {
            recentTurns.addLast(DialogueTurn(userRaw, userNorm, domain, reply, System.currentTimeMillis(), speakerName))
            while (recentTurns.size > 12) recentTurns.removeFirst()
        }
        persistHistory(context)
    }

    private fun rememberNumeric(value: Double, unit: String) {
        lastNumericValue = value
        lastNumericUnit = unit
        lastNumericTimeMs = System.currentTimeMillis()
    }

    private fun rememberMood(mood: String) {
        lastUserMood = mood
        lastMoodTimeMs = System.currentTimeMillis()
    }

    @Volatile private var lastHealthSymptomTitle: String = ""
    @Volatile private var lastHealthTechnicalDetail: String = ""
    @Volatile private var lastHealthSymptomMs: Long = 0L

    fun recordCarHealthSymptom(title: String, technicalDetail: String) {
        lastHealthSymptomTitle = title
        lastHealthTechnicalDetail = technicalDetail
        lastHealthSymptomMs = System.currentTimeMillis()
    }

    fun getRecentHealthSummaryForLlm(): String? {
        if (lastHealthSymptomTitle.isBlank()) return null
        if (System.currentTimeMillis() - lastHealthSymptomMs > 45 * 60_000L) return null
        return "$lastHealthSymptomTitle — $lastHealthTechnicalDetail"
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
    private val COMPOUND_SPLIT_REGEX = Regex("""\s+(?:voi lai|va con|voi|va|roi xem|roi kiem tra|con)\s+|,\s*""")
    private val TRIEU_RUOI_REGEX = Regex("""(\d+)\s+trieu\s+ruoi""")
    private val NGHIN_RUOI_REGEX = Regex("""(\d+)\s+nghin\s+ruoi""")
    private val REPAIR_CMD_REGEX = Regex("""(?i)^(?:không phải|nhầm rồi|sai rồi|em nghe nhầm rồi|ý anh là|ý tôi là|anh hỏi là|tôi hỏi là)[,:\s]+(?:ý anh là|ý tôi là|anh hỏi|tôi hỏi|em xem)?[,:\s]*(.{4,100})""")
    private val CHAIN_MATH_REGEX = Regex("""^(?:the\s+|vay\s+|con\s+)?(cong them|cong|them|tru di|tru|bot|nhan voi|nhan|chia cho|chia)\s+(\d+(?:[.,]\d+)?)\s*(nghin|ngan|k|trieu|km|cay|nguoi)?""")
    private val UNTIL_HOUR_REGEX = Regex("""(?:tu gio den|den|toi)\s+(\d{1,2})\s*(?:gio|h)(?:\s*(\d{1,2})\s*(?:phut)?)?\s*(sang|trua|chieu|toi)?\s*(?:con bao lau|con may tieng|con may phut)""")
    private val NOTE_CMD_REGEX = Regex("""(?i)^(?:fadil\s+)?(?:nhớ giúp|ghi nhớ|lưu ghi chú|nhắc|dặn em)\s+(?:anh|em|tôi|mình)?\s*(?:là\s+|rằng\s+|nhé\s+)?(.{3,80})""")
    private val RANGE_NUM_REGEX = Regex("""(\d+)\s*(?:den|toi|-)\s*(\d+)""")
    private val CHOICE_CMD_REGEX = Regex("""(?i)(?:chọn giúp|chọn|nên|ăn|uống|đi|mua)\s+(?:anh|em|mình|cho anh|cho em|giữa)?\s*(.{2,35}?)\s+(?:hay là|hay|hoặc)\s+(.{2,35}?)(?:[?!.]|$)""")
    private val LIKE_CMD_REGEX = Regex("""(?i)(?:anh|em|tôi|mình)\s+(?:rất\s+|cực\s+)?thích\s+(.{3,45})""")
    private val TRIP_CMD_REGEX = Regex("""(?i)(?:anh|em|tôi|mình)\s+(?:đang|sắp|chuẩn bị)\s+đi\s+(.{2,40})""")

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
        requireHighConfidence: Boolean = false,
        allowGenericFallback: Boolean = true
    ): String? {
        val rawReply = tryReplyCore(
            context, rawText, telemetry, tripStats, speakerOverride, requireHighConfidence, allowGenericFallback
        ) ?: return null
        val prefs = PrefsManager(context)
        val driver = speakerOverride?.trim()?.takeIf { it.isNotBlank() } ?: prefs.resolveActiveOwnerName(context)
        currentTurnSpeaker = driver
        return humanizeVietnameseReply(rawReply, driver)
    }

    private var lastReplyStartedWithDa: Boolean = false

    /**
     * Bộ trau chuốt ngôn ngữ tự nhiên như người thật:
     * - Thay văn phong sách giáo khoa/tổng đài ("ki-lô-mét", "quý khách", "tiêu hao", "vận hành ổn định") bằng khẩu ngữ tự nhiên.
     * - Tránh lặp "Dạ..." cứng nhắc ở 2 lượt liên tiếp và tránh lặp tên người nghe quá 2 lần trong 1 câu ngắn.
     */
    private fun humanizeVietnameseReply(reply: String, driver: String): String {
        var s = reply.trim()
        if (s.isBlank()) return s

        val spokenReplacements = listOf(
            "ki-lô-mét trên giờ" to "cây một giờ",
            "ki-lô-mét" to "cây",
            "quý khách" to driver,
            "Quý khách" to driver,
            "vận hành ổn định" to "chạy êm ru",
            "tiêu hao khoảng" to "ăn tầm",
            "tương đương khoảng" to "tầm",
            "Không có chi đâu" to "Có gì đâu",
            "để em phục vụ" to "để em lo cho"
        )
        for ((stiff, natural) in spokenReplacements) {
            if (s.contains(stiff)) s = s.replace(stiff, natural)
        }

        // Chống lặp mở đầu "Dạ " hai lượt liên tiếp cho giọng nói tự nhiên hơn
        val startsDa = s.startsWith("Dạ ") || s.startsWith("Dạ, ")
        if (startsDa && lastReplyStartedWithDa && s.length > 24) {
            s = s.removePrefix("Dạ, ").removePrefix("Dạ ")
            if (s.isNotEmpty()) {
                s = s.replaceFirstChar { it.uppercase(Locale("vi", "VN")) }
            }
            lastReplyStartedWithDa = false
        } else {
            lastReplyStartedWithDa = startsDa
        }

        // Giảm lặp tên người gọi nếu câu ngắn (< 140 ký tự) bị nhắc nguyên từ tới 3 lần (dùng ranh giới từ để không cắt nhầm "anh" trong "nhanh", "xanh", "bánh"!)
        if (driver.length >= 2 && s.length < 140) {
            val driverRegex = Regex("""(?i)(?<!\p{L})""" + Regex.escape(driver) + """(?!\p{L})""")
            val matches = driverRegex.findAll(s).toList()
            if (matches.size >= 3) {
                val third = matches[2].range
                s = s.substring(0, third.first) + s.substring(third.last + 1)
            }
        }

        return s.replace(MULTI_SPACE_REGEX, " ").replace(" ,", ",").replace(" .", ".").trim()
    }


    /**
     * Tầng trả lời dữ liệu xe thật & thông số chuẩn VinFast Fadil Plus 2019 (chống AI bịa số liệu):
     * Nếu đã có dữ liệu OBD2/chuyến đi thì đọc chính xác con số; nếu chưa có thì nói thẳng là chưa đọc được.
     */
    private fun tryAnswerExtendedLiveCarFacts(
        raw: String,
        norm: String,
        telemetry: TelemetryData?,
        tripStats: TripStats?,
        driver: String
    ): String? {
        // 1. Nhạc đang phát ngầm (FrozenZingHiddenPlayer / HiddenMusicPlayer)
        if (containsAny(norm, "dang phat bai", "bai gi day", "dang nghe bai", "ten bai hat", "dang mo bai", "bai nay la bai gi")) {
            val track = FrozenZingHiddenPlayer.getCurrentTrackSummary()
                ?: HiddenMusicPlayer.getCurrentTrackSummary()
            return if (!track.isNullOrBlank()) {
                "$driver đang nghe bài $track nhé."
            } else {
                "Hiện app chưa phát bài nhạc ẩn nào ạ."
            }
        }

        // 2. Cửa xe / cốp / dây an toàn thực tế từ OBD2/Canbus
        if (containsAny(norm, "cua nao dang mo", "cua xe nao", "cua nao mo", "dong het cua", "co cua nao mo", "cop xe co mo")) {
            return when {
                telemetry?.doorAjar == true -> {
                    val detail = telemetry.openDoorsSummary.ifBlank { "có cửa đang mở" }
                    "$driver kiểm tra nhé, $detail đấy."
                }
                telemetry?.doorAjar == false -> "Tất cả các cửa và cốp xe đều đã đóng kín rồi $driver nhé."
                else -> "Hiện chưa nhận được tín hiệu cảm biến cửa từ OBD2 hoặc Canbus, $driver nhìn bảng đồng hồ taplo giúp em cho chắc nhé."
            }
        }
        if (containsAny(norm, "day an toan", "that day chua")) {
            return when (telemetry?.seatbeltUnbuckled) {
                true -> "Cảm biến báo chưa thắt dây an toàn, $driver thắt vào trước khi chạy nhé."
                false -> "Đã thắt dây an toàn rồi $driver nhé."
                else -> "Hiện chưa có tín hiệu cảm biến dây an toàn từ OBD2 ạ."
            }
        }

        // 3. Mức tiêu thụ xăng thực tế
        if (containsAny(norm, "an xang", "tieu thu xang", "het bao nhieu lit", "ton bao nhieu lit")) {
            val inst100 = telemetry?.instantFuelLPer100Km
            val instHr = telemetry?.instantFuelLPerHour
            val tripL = tripStats?.tripFuelLiters?.takeIf { it > 0.0 } ?: telemetry?.tripFuelLiters ?: 0.0
            val tripCost = tripStats?.tripFuelCostVnd?.takeIf { it > 0L } ?: telemetry?.tripFuelCostVnd ?: 0L
            val dist = tripStats?.distanceKm ?: 0.0
            if (inst100 != null || instHr != null || tripL > 0.05) {
                val parts = mutableListOf<String>()
                if (inst100 != null && inst100 in 1.0..35.0) {
                    parts.add("tức thời khoảng ${String.format(Locale.US, "%.1f", inst100)} lít trên 100 cây")
                } else if (instHr != null && instHr > 0.1) {
                    parts.add("đang nổ tại chỗ khoảng ${String.format(Locale.US, "%.1f", instHr)} lít mỗi giờ")
                }
                if (tripL >= 0.05) {
                    val costStr = if (tripCost > 0L) ", tiền xăng khoảng ${tripCost / 1000} nghìn đồng" else ""
                    val avgStr = if (dist >= 1.0) " (trung bình ${String.format(Locale.US, "%.1f", tripL * 100.0 / dist)} lít trên 100 cây)" else ""
                    parts.add("cả chuyến đã dùng ${String.format(Locale.US, "%.2f", tripL)} lít$avgStr$costStr")
                }
                if (parts.isNotEmpty()) return "Mức tiêu thụ hiện tại: ${parts.joinToString("; ")} $driver nhé."
            }
            return "Hiện chưa đủ dữ liệu OBD2 để tính xăng chính xác, $driver kiểm tra kết nối OBD2 giúp em nhé."
        }

        // 4. Quãng đường / thời gian / tốc độ TB / điểm Eco chuyến đi
        if (containsAny(norm, "di duoc bao nhieu", "chay duoc bao nhieu", "quang duong", "van toc trung binh", "toc do trung binh", "lai duoc bao lau", "thoi gian lai", "diem eco", "diem tiet kiem")) {
            val ts = tripStats
            if (ts != null && (ts.distanceKm >= 0.1 || ts.durationSec >= 30L)) {
                val mins = ts.durationSec / 60L
                val hrs = mins / 60L
                val remMins = mins % 60L
                val timeStr = if (hrs > 0) "$hrs giờ $remMins phút" else "$mins phút"
                val avgStr = if (ts.avgSpeedKmh >= 1.0) ", tốc độ trung bình ${String.format(Locale.US, "%.0f", ts.avgSpeedKmh)} cây một giờ" else ""
                return "Chuyến này $driver đã đi ${String.format(Locale.US, "%.1f", ts.distanceKm)} cây trong $timeStr$avgStr, điểm lái tiết kiệm ${ts.ecoScore} trên 100."
            }
            return "Chuyến đi hiện tại chưa ghi nhận quãng đường từ OBD2 ạ."
        }

        // 5. Chân ga / tải máy / khí nạp / nhiệt độ ngoài xe
        if (containsAny(norm, "chan ga", "buom ga", "tai may", "tai dong co", "khi nap", "nhiet do khi nap")) {
            val parts = mutableListOf<String>()
            telemetry?.throttlePct?.let { parts.add("bướm ga ${String.format(Locale.US, "%.0f", it)}%") }
            telemetry?.engineLoadPct?.let { parts.add("tải động cơ ${String.format(Locale.US, "%.0f", it)}%") }
            telemetry?.intakeTempC?.let { parts.add("khí nạp ${it} độ C") }
            telemetry?.rpm?.let { parts.add("vòng tua $it") }
            return if (parts.isNotEmpty()) {
                "Thông số hiện tại: ${parts.joinToString(", ")} $driver nhé."
            } else {
                "Hiện chưa đọc được thông số tải máy và khí nạp từ OBD2 ạ."
            }
        }

        // 6. Kiểm tra đèn Check Engine / mã lỗi
        if (containsAny(norm, "check engine", "ma loi", "co loi khong", "den vang", "bao loi", "xe bi loi gi")) {
            val recent = getRecentHealthSummaryForLlm()
            return if (!recent.isNullOrBlank()) {
                "Gần đây xe có ghi nhận cảnh báo: $recent. $driver mở mục Quét lỗi để xem chi tiết nhé."
            } else if (telemetry?.coolantTempC != null || telemetry?.rpm != null) {
                "Hiện chưa ghi nhận mã lỗi Check Engine nào mới trong chuyến này. Nếu đèn vàng đang sáng trên taplo thì $driver bấm mục Quét lỗi OBD2 để đọc mã chính xác nhé."
            } else {
                "Chưa kết nối OBD2 nên em chưa kiểm tra được mã lỗi xe ạ."
            }
        }

        // 7. Trạng thái kết nối OBD2 thực tế
        if (containsAny(norm, "obd co chay", "ket noi obd", "doc duoc obd")) {
            val hasData = telemetry != null && (telemetry.voltageV != null || telemetry.coolantTempC != null || telemetry.rpm != null)
            return if (hasData) {
                val ect = telemetry?.coolantTempC?.let { "nước mát $it độ C" } ?: "chưa có nhiệt độ nước"
                val volt = telemetry?.voltageV?.let { "điện áp ${String.format(Locale.US, "%.1f", it)} vôn" } ?: "chưa có điện áp"
                "OBD2 đang kết nối tốt $driver nhé: $ect, $volt."
            } else {
                "Hiện OBD2 chưa trả dữ liệu về, $driver kiểm tra lại cục Bluetooth/WiFi OBD2 nhé."
            }
        }

        // 8. Thông số chuẩn VinFast Fadil Plus 2019 (chính xác 100%, không bịa)
        if (containsAny(norm, "dung tich binh", "binh xang fadil", "binh xang may lit")) {
            return "Bình xăng VinFast Fadil dung tích chuẩn là 32 lít, khuyến cáo đổ xăng RON 95 nhé."
        }
        if (containsAny(norm, "may lit dau", "may lit nhot", "loai nhot fadil", "thay dau fadil")) {
            return "Động cơ 1.4L trên VinFast Fadil thay dầu máy khoảng 3,5 lít (cả lọc dầu), dùng chuẩn nhớt 5W-30 đạt API SN/SP hoặc Dexos1 Gen 2/3, định kỳ mỗi 5.000 đến 7.500 cây ạ."
        }
        if (containsAny(norm, "dau so fadil", "dau cvt fadil", "thay dau hop so")) {
            return "Hộp số CVT của VinFast Fadil dùng dầu hộp số chuyên dụng CVT (chuẩn GM DEX-CVT / tương đương), thường thay tuần hoàn hoặc xả đáy mỗi 40.000 đến 60.000 cây nhé."
        }
        if (containsAny(norm, "co lop fadil", "ap suat lop chuan", "bom lop bao nhieu")) {
            return "VinFast Fadil Plus dùng cỡ lốp 185/55R15; áp suất chuẩn khoảng 2,2 đến 2,3 bar (32 đến 33 PSI) cho cả 4 bánh khi đi ít người, chở đủ tải có thể bơm sau lên 2,4 bar."
        }
        if (containsAny(norm, "nuoc lam mat fadil", "loai nuoc mat fadil")) {
            return "VinFast Fadil dùng nước làm mát màu cam gốc OAT (chuẩn GM Dex-Cool), tuyệt đối không pha lẫn nước xanh lá/xanh dương để tránh đóng cặn két nước nhé."
        }
        if (containsAny(norm, "dong co fadil", "thong so fadil", "xe fadil may cham")) {
            return "VinFast Fadil 2019 dùng động cơ xăng 1.4L (4 xi-lanh, công suất 98 mã lực, mô-men xoắn 128 Nm), hộp số vô cấp CVT, dẫn động cầu trước ạ."
        }

        return null
    }

    private fun tryReplyCore(
        context: Context,
        rawText: String,
        telemetry: TelemetryData? = null,
        tripStats: TripStats? = null,
        speakerOverride: String? = null,
        requireHighConfidence: Boolean = false,
        allowGenericFallback: Boolean = true
    ): String? {
        ensureHistoryLoaded(context)
        val raw = rawText.trim()
        if (raw.isBlank()) return null
        val norm = normalizeAsrPhoneticTypos(foldVi(raw))
        detectAndTrackEntity(norm)
        val _driverName = speakerOverride?.trim()?.takeIf { it.isNotBlank() } ?: PrefsManager(context).resolveActiveOwnerName(context)
        tryAnswerExtendedLiveCarFacts(raw, norm, telemetry, tripStats, _driverName)?.let { factReply ->
            rememberTurn(raw, norm, "live_car_facts", factReply, _driverName, context)
            recordTurn("car_info")
            return factReply
        }

        // 0. CHỈ chuyển sang tầng AI online khi thực sự cần tra mạng / dữ liệu trực tuyến hoặc sáng tác dài
        if (needsOnlineLookup(norm)) {
            lastFollowUpTopic = "none"
            activeRiddle = null
            return null
        }
        if (!allowGenericFallback && needsCloudCreativeOrDeepReasoning(norm)) {
            return null
        }

        val prefs = PrefsManager(context)
        val driver = speakerOverride?.trim()?.takeIf { it.isNotBlank() } ?: prefs.resolveActiveOwnerName(context)
        val now = System.currentTimeMillis()
        val isRecentContext = lastFollowUpTopic != "none" && (now - lastTurnTimeMs) <= 120_000L

        // 0A. Sửa lỗi hội thoại tự nhiên ("không phải, ý anh là ...", "nhầm rồi, anh hỏi ...")
        val repairMatch = REPAIR_CMD_REGEX.find(raw)
        if (repairMatch != null) {
            val corrected = repairMatch.groupValues[1].trim()
            if (corrected.length >= 4 && !corrected.equals(raw, ignoreCase = true)) {
                val fixedReply = tryReply(context, corrected, telemetry, tripStats, speakerOverride, requireHighConfidence = false)
                if (!fixedReply.isNullOrBlank()) {
                    return "À em xin lỗi nghe nhầm nhé $driver! $fixedReply"
                }
            }
        }
        if (norm in setOf("nham roi", "sai roi", "tra loi sai roi", "em nghe nham roi", "khong phai cai do", "lac de roi", "hoi mot dang tra loi mot neo")) {
            lastFollowUpTopic = "none"
            activeRiddle = null
            activeWordChainLastSyllable = null
            activeTrueFalse = null
            return "Ui em xin lỗi $driver, vừa rồi em bắt nhầm ý mất rồi! $driver hỏi lại gọn một câu để em trả lời chuẩn ngay nhé."
        }

        // 0B. Nhắc lại câu vừa nói nếu người dùng bảo "nói lại / nhắc lại / nghe không rõ"
        if (containsAny(norm, "noi lai", "nhac lai", "nghe khong ro", "vua noi gi", "em noi gi") &&
            lastAssistantSpokenReply.isNotBlank() && (now - lastTurnTimeMs) <= 120_000L
        ) {
            return "Dạ em nhắc lại nhé $driver: $lastAssistantSpokenReply"
        }

        // 0B2. Trí nhớ hội thoại dài hạn: ghi chú nhanh bằng giọng nói, nhớ sở thích & điểm đến
        if (containsAny(norm, "em nho gi ve", "nho gi ve anh", "nho gi ve chi", "nho gi ve toi", "nho gi ve minh", "nho chuyen cua", "nho ve anh khong", "nho ve toi khong")) {
            CompanionMemoryStore(context).recallSpeakerMemoriesVi(driver, raw)?.let { recalled ->
                rememberTurn(raw, norm, "memory", recalled, driver)
                recordTurn("none")
                return recalled
            }
        }
        tryConversationalMemory(context, raw, norm, driver)?.let {
            rememberTurn(raw, norm, "memory", it, driver)
            recordTurn("none")
            return it
        }

        // 0B2. Hỏi nhớ lại cuộc trò chuyện gần nhất
        if (containsAny(norm, "vua nay noi gi", "vua noi gi", "nhac lai cuoc tro chuyen", "nho cuoc tro chuyen", "vua hoi gi", "lich su tro chuyen")) {
            val last = synchronized(recentTurns) { recentTurns.lastOrNull() }
            val reply = if (last != null) {
                val whoSaid = last.speakerName.trim().ifBlank { driver }
                "Dạ em vẫn nhớ mà $driver! Vừa nãy $whoSaid có nói “${last.userRaw.take(80)}”, và em đã trả lời: ${last.reply.take(120)}"
            } else {
                "Dạ $driver ơi, mình mới bắt đầu trò chuyện thôi, cứ nói chuyện thoải mái để em ghi nhớ cùng $driver nhé!"
            }
            lastAssistantSpokenReply = reply
            return reply
        }

        // 0C. Hỏi lại bệnh / tình trạng sức khỏe / mức xăng / tổng quan chuyến đi & bảo dưỡng tổng thể
        tryCarHealthAndFuelSelfReport(norm, driver, telemetry, tripStats, prefs)?.let {
            rememberTurn(raw, norm, "car_health", it)
            recordTurn("car_health")
            return it
        }

        // 1. Trò chơi tương tác đa lượt trên xe: Đố vui, Nối từ Tiếng Việt, Đố Đúng/Sai
        tryWordChainGame(raw, norm, driver, isRecentContext)?.let {
            rememberTurn(raw, norm, "word_chain", it)
            return it
        }
        tryTrueFalseGame(norm, driver, isRecentContext)?.let {
            rememberTurn(raw, norm, "true_false", it)
            return it
        }
        tryPoetryRequest(norm, driver)?.let {
            rememberTurn(rawText, norm, "poetry", it)
            return it
        }
        tryRiddleGame(raw.lowercase(Locale("vi", "VN")), norm, driver, isRecentContext)?.let {
            rememberTurn(raw, norm, "riddle", it)
            return it
        }

        // 1B. Tách câu ghép nhiều ý trong 1 lần nói ("Mấy giờ rồi với nước làm mát sao?", "Xăng còn bao nhiêu và ắc quy ổn không?")
        tryCompoundMultiIntent(context, raw, norm, driver, telemetry, tripStats, prefs)?.let {
            rememberTurn(raw, norm, "compound", it)
            recordTurn("none")
            return it
        }

        // 1C. Cố vấn lái xe theo dữ liệu OBD2 thực tế & Lịch/ETA ("Đủ xăng đi 150 cây không?", "Đi 80 cây mấy giờ tới?", "Nên dừng nghỉ chưa?", "Từ giờ đến 5 giờ chiều còn bao lâu?")
        val mathNormPre = normalizeSpokenViNumbers(norm)
        tryDrivingAdvisorAndCalendar(mathNormPre, driver, telemetry, tripStats, prefs)?.let {
            rememberTurn(raw, norm, "advisor", it)
            recordTurn("none")
            return it
        }

        // 2. Đồng hồ, ngày thứ, đếm ngược cuối tuần & thông số xe / hành trình thời gian thực
        tryLiveTelemetryAndTime(norm, driver, telemetry, tripStats)?.let {
            rememberTurn(raw, norm, "telemetry_time", it)
            recordTurn("none")
            return it
        }

        // 3. Máy tính nhẩm (hiểu cả số đọc bằng chữ từ Zipformer + nối tiếp kết quả lượt trước), chia tiền, quy đổi, tính giờ chạy & tiền đổ đầy bình
        val mathNorm = normalizeSpokenViNumbers(norm)
        tryMathOrConversion(mathNorm, prefs, telemetry)?.let {
            rememberTurn(raw, norm, "math", it)
            recordTurn("math_followup")
            return it
        }

        // 4. Tra cứu trực tiếp lịch bảo dưỡng, dầu máy, dầu hộp số CVT, đăng kiểm, bảo hiểm
        tryMaintenanceLookup(norm, prefs, driver, telemetry)?.let {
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

        // 8B. Giải đại từ nối mạch theo thực thể vừa nhắc ("nó có nguy hiểm không?", "thay mất bao nhiêu tiền?", "bao lâu kiểm tra một lần?")
        tryAnaphoraEntityFollowUp(norm, driver)?.let {
            rememberTurn(raw, norm, "anaphora_$activeEntity", it)
            recordTurn("casual_chat")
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

        // 10C. Bộ sinh câu trả lời linh hoạt theo mẫu (tung đồng xu, chọn A hay B, ăn gì theo giờ, chuyện cười, đồng cảm, nhớ sở thích/điểm đến)
        trySmartPatternReply(context, rawText, norm, driver, telemetry)?.let {
            rememberTurn(raw, norm, "smart_chat", it)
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

        // Khi chạy ở chế độ Local-First trước Cloud AI: nếu cả 12 tầng tri thức cục bộ đều không khớp chắc chắn
        // thì trả null để nhường câu hỏi mở/chuyên sâu sang Cloud AI thay vì trả lời xã giao chung chung.
        if (!allowGenericFallback) {
            return null
        }

        // 11. Phản hồi trò chuyện tự nhiên, thông minh, phản chiếu đúng ý người nói (không lặp sáo rỗng)
        val casualReply = buildNaturalOfflineConversation(raw, norm, driver, telemetry)
        rememberTurn(raw, norm, "casual_chat", casualReply, driver, context)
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

    /**
     * Nhận diện các yêu cầu sáng tác dài hoặc phân tích mở sâu nên để Cloud AI xử lý
     * khi đang có mạng + API Key (tránh bộ não nội bộ trả lời quá ngắn).
     */
    private fun needsCloudCreativeOrDeepReasoning(norm: String): Boolean {
        if (containsAny(norm, "ke chuyen cuoi", "chuyen cuoi")) return false
        return containsAny(
            norm,
            "ke chuyen co tich", "ke chuyen ma", "ke chuyen kiem hiep", "ke chuyen ngu ngon",
            "ke mot cau chuyen", "ke cho anh nghe cau chuyen", "ke cho em nghe cau chuyen",
            "ke chuyen ve ", "ke ve lich su", "tom tat sach", "tom tat phim",
            "viet mot bai", "soan tin nhan", "viet email", "viet thu", "len ke hoach",
            "lap lich trinh", "phan tich chi tiet", "so sanh chi tiet", "tu van mua"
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
            "em met khong", "kiem tra suc khoe", "tinh trang xe", "tinh trang may", "tinh trang dong co",
            "kiem tra may", "kiem tra dong co", "may moc", "may khoe khong", "may on khong", "may co sao khong",
            "may the nao", "dong co the nao", "thong so may", "thong so xe", "xe khoe khong", "xe the nao", "kiem tra xe"
        )
        val asksAboutFuel = containsAny(
            norm,
            "xang con bao nhieu", "con bao nhieu xang", "binh xang con", "co doi khong",
            "em co doi khong", "em doi chua", "sap het xang chua", "con chay duoc bao nhieu cay",
            "con xang khong", "du xang khong", "may phan tram xang", "con bao nhieu lit",
            "the con xang", "con xang thi sao", "xang sao roi", "muc xang"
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

    private fun tryWordChainGame(raw: String, norm: String, driver: String, isRecentContext: Boolean): String? {
        if (containsAny(norm, "choi noi tu", "noi tu di", "tro choi noi tu", "bat dau noi tu")) {
            usedWordChainWords.clear()
            activeWordChainScore = 0
            val startWord = listOf("bình an", "an toàn", "đường trường", "hành trình", "vui vẻ", "mặt trời").random()
            usedWordChainWords.add(foldVi(startWord))
            val lastSyl = foldVi(startWord).split(" ").last()
            activeWordChainLastSyllable = lastSyl
            recordTurn("word_chain_pending")
            return "Chơi nối từ luôn $driver ơi! Em ra từ đầu tiên là “$startWord” — $driver nối tiếp bằng từ 2 tiếng bắt đầu từ chữ “${startWord.split(" ").last()}” nhé! Muốn dừng cứ bảo thôi nhé."
        }

        val expectedSyl = activeWordChainLastSyllable
        if (expectedSyl != null && isRecentContext && lastFollowUpTopic == "word_chain_pending") {
            if (containsAny(norm, "thoi", "dung choi", "khong choi nua", "bo cuoc", "nghi choi", "het game")) {
                val score = activeWordChainScore
                activeWordChainLastSyllable = null
                activeWordChainScore = 0
                recordTurn("none")
                return "Chốt sổ trò nối từ với $score lượt nối chuẩn nhé $driver! Lúc nào buồn ngủ lại rủ em chơi tiếp nha."
            }
            val words = norm.split(" ").filter { it.isNotBlank() }
            if (words.size == 2) {
                if (words[0] != expectedSyl) {
                    recordTurn("word_chain_pending")
                    return "Từ “$raw” chưa bắt đầu bằng tiếng cuối vừa nãy rồi $driver ơi! Thử từ khác bắt đầu bằng chữ vừa rồi, hoặc bảo “thôi” để dừng nhé."
                }
                if (norm in usedWordChainWords) {
                    recordTurn("word_chain_pending")
                    return "Từ “$raw” mình vừa dùng rồi $driver ơi, đổi từ khác mới toanh xem nào!"
                }
                usedWordChainWords.add(norm)
                activeWordChainScore++
                val nextStart = words[1]
                val candidates = WORD_CHAIN_BANK.filter {
                    val f = foldVi(it)
                    f.startsWith("$nextStart ") && f !in usedWordChainWords
                }
                if (candidates.isEmpty()) {
                    val finalScore = activeWordChainScore
                    activeWordChainLastSyllable = null
                    activeWordChainScore = 0
                    recordTurn("none")
                    return "Ui $driver ra từ “$raw” hóc búa quá, em chịu thua rồi! $driver thắng giòn giã sau $finalScore lượt nối từ luôn ạ!"
                }
                val replyWord = candidates.random()
                val fReply = foldVi(replyWord)
                usedWordChainWords.add(fReply)
                activeWordChainLastSyllable = fReply.split(" ").last()
                recordTurn("word_chain_pending")
                return "Chuẩn luôn ($activeWordChainScore điểm)! Em nối tiếp: “$replyWord” — mời $driver nối chữ “${replyWord.split(" ").last()}”!"
            }
            // Nếu người dùng nói câu dài chuyển chủ đề khác -> tự thoát game để trợ lý trả lời bình thường
            if (words.size >= 4) {
                activeWordChainLastSyllable = null
                return null
            }
        }
        return null
    }

    private fun tryTrueFalseGame(norm: String, driver: String, isRecentContext: Boolean): String? {
        if (containsAny(norm, "do dung sai", "choi dung sai", "dung hay sai", "cau hoi dung sai")) {
            activeTrueFalseScore = 0
            val item = TRUE_FALSE_BANK.random()
            activeTrueFalse = item
            recordTurn("tf_pending")
            return "Chơi Đúng hay Sai luôn $driver nhé! Câu hỏi là: ${item.statement} — Theo $driver là Đúng hay Sai ạ?"
        }

        val cur = activeTrueFalse
        if (cur != null && isRecentContext && lastFollowUpTopic == "tf_pending") {
            if (containsAny(norm, "thoi", "dung choi", "khong choi nua")) {
                val sc = activeTrueFalseScore
                activeTrueFalse = null
                recordTurn("none")
                return "Dạ mình dừng trò Đúng hay Sai ở đây nhé, $driver đã trả lời chuẩn $sc câu đấy ạ!"
            }
            val answeredTrue = containsAny(norm, "dung", "that", "chuan", "co") && !containsAny(norm, "sai", "khong dung")
            val answeredFalse = containsAny(norm, "sai", "khong dung", "dieu", "phet", "khong phai")
            if (answeredTrue || answeredFalse) {
                val correct = (answeredTrue && cur.isTrue) || (answeredFalse && !cur.isTrue)
                if (correct) activeTrueFalseScore++
                activeTrueFalse = null
                recordTurn("tf_more")
                val prefix = if (correct) "Chính xác luôn $driver ơi ($activeTrueFalseScore điểm)!" else "Hơi tiếc một xíu $driver ạ!"
                return "$prefix ${cur.explanation} Làm thêm câu Đúng hay Sai nữa không $driver?"
            }
        }
        return null
    }

    private fun tryPoetryRequest(norm: String, driver: String): String? {
        val asksPoem = containsAny(
            norm,
            "doc tho", "ngam tho", "lam tho", "lam bai tho", "doc bai tho", "tang bai tho",
            "doc ca dao", "tho luc bat", "tho tay bac", "tho son la", "tho vui", "tho tinh", "tho dem"
        )
        if (!asksPoem) return null

        val tayBacPoems = listOf(
            "Dạ em ngâm tặng $driver bốn câu lục bát Tây Bắc nghe cho êm nhé:\n" +
                "Đèo cao mây phủ lưng trời,\n" +
                "Fadil lướt nhẹ gọi mời gió xuân.\n" +
                "Đường xa có bạn ân cần,\n" +
                "Vững tay lái nhỏ, muôn phần bình an.\n" +
                "Nghe có êm tai không $driver ơi?",
            "Gửi $driver đôi vần nhớ núi rừng Sơn La ạ:\n" +
                "Sương giăng trắng xóa sườn đồi,\n" +
                "Hoa ban nở muộn gọi người phương xa.\n" +
                "Vòng xe uốn lượn mượt mà,\n" +
                "Đường về ấm áp như là mùa xuân."
        )
        val funnyPoems = listOf(
            "Có ngay bốn câu thơ vui giải khuây cho $driver tỉnh táo nhé:\n" +
                "Fadil nhỏ nhắn mà hăng,\n" +
                "Leo đèo vượt dốc chẳng bằng lòng thua.\n" +
                "Đường đông cứ giữ đều ga,\n" +
                "Xăng ăn tiết kiệm, cả nhà đều vui!\n" +
                "Hihi, $driver thấy em làm thơ có duyên không nào?",
            "Em tặng $driver bài thơ vui trên đường nha:\n" +
                "Ra đường nhớ giữ khoảng xa,\n" +
                "Đèn xanh mới chạy, đừng mà vội nha.\n" +
                "Có em ngồi cạnh ngân nga,\n" +
                "Đường dài hóa ngắn, về nhà bình yên."
        )
        val lovePoems = listOf(
            "Dạ em đọc tặng $driver bốn câu lục bát dịu dàng nhé:\n" +
                "Chiều nghiêng nắng đổ ven đường,\n" +
                "Gió lay khẽ chạm vấn vương mây trời.\n" +
                "Dẫu đi muôn dặm xa xôi,\n" +
                "Bình yên vẫn đợi nụ cười người thương."
        )
        val nightPoems = listOf(
            "Đêm xuống rồi, em ngâm nhỏ tặng $driver vài câu cho thư thái nhé:\n" +
                "Đèn vàng trải nhẹ đường khuya,\n" +
                "Bánh xe quay đều đón mùa gió sương.\n" +
                "Lòng thanh thản giữa dặm trường,\n" +
                "Chậm thôi một nhịp, yêu thương ngập tràn."
        )

        val pool = when {
            containsAny(norm, "tay bac", "son la", "deo", "nui") -> tayBacPoems
            containsAny(norm, "vui", "hai", "cuoi", "tinh tao") -> funnyPoems
            containsAny(norm, "tinh", "yeu", "ca dao", "ngot") -> lovePoems
            containsAny(norm, "dem", "khuya", "chill", "buon") -> nightPoems
            else -> tayBacPoems + funnyPoems + lovePoems + nightPoems
        }
        return pool.random()
    }

    private fun tryRiddleGame(rawLower: String, norm: String, driver: String, isRecentContext: Boolean): String? {
        // Chỉ kích hoạt câu đố khi có dấu "đố ..." rõ ràng hoặc cụm không thể trùng nghĩa ("do vui", "cau do", "do meo", "choi do")
        // Tránh tuyệt đối việc "do em" (= bởi em, VD: "một bài nhạc do em tự chọn") bị hiểu nhầm thành "đố em"!
        val hasAccentedRiddle = listOf(
            "đố vui", "chơi đố", "đố em", "đố anh", "đố chị", "đố tôi", "đố mình", "đố đi", "câu đố", "đố mẹo"
        ).any { rawLower.contains(it) }
        val wantRiddle = hasAccentedRiddle || containsAny(
            norm,
            "do vui", "choi do", "cau do", "do meo"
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
        // 0. Hỏi còn mấy tiếng nữa đến trưa / chiều / tối
        if (containsAny(norm, "may tieng nua den trua", "bao lau nua den trua", "may tieng nua den toi", "bao lau nua den toi")) {
            val cal = Calendar.getInstance()
            val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            val isNoon = norm.contains("trua")
            val targetMin = if (isNoon) 12 * 60 else 18 * 60
            val label = if (isNoon) "12 giờ trưa" else "6 giờ tối"
            val diff = targetMin - nowMin
            return if (diff <= 0) {
                "Qua $label rồi $driver ơi, bây giờ đã là ${cal.get(Calendar.HOUR_OF_DAY)} giờ ${cal.get(Calendar.MINUTE)} phút rồi ạ!"
            } else {
                val h = diff / 60
                val m = diff % 60
                val t = if (h > 0 && m > 0) "$h tiếng $m phút" else if (h > 0) "$h tiếng" else "$m phút"
                "Còn khoảng $t nữa là đến $label rồi $driver ạ."
            }
        }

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
        if (containsAny(norm, "xe sao roi", "tinh trang xe", "tinh trang may", "tinh trang dong co", "kiem tra xe", "kiem tra may", "kiem tra dong co", "may moc", "may on khong", "may co sao khong", "may khoe khong", "may the nao", "xe on khong", "xe co sao khong", "suc khoe xe")) {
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
        if (containsAny(norm, "dang chay bao nhieu", "toc do bao nhieu", "toc do hien tai", "chay nhanh khong", "bao nhieu cay mot gio", "dang di may chuc", "bao nhieu km/h", "the con toc do", "con toc do")) {
            val spd = telemetry?.speedKmh
            return if (spd != null) {
                val note = if (spd == 0) "xe đang dừng đứng yên" else "xe đang chạy $spd cây một giờ"
                "Hiện tại $note $driver ạ."
            } else "Hiện chưa có tín hiệu tốc độ từ GPS hoặc OBD2 ạ."
        }
        if (containsAny(norm, "vong tua bao nhieu", "vong tua may", "tua may bao nhieu", "rpm bao nhieu", "vong tua sao", "the con vong tua", "con vong tua")) {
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
        if (containsAny(norm, "di duoc bao nhieu cay", "chay duoc bao nhieu", "di duoc bao nhieu km", "di may cay roi", "quang duong hom nay", "chuyen nay di may km")) {
            val km = trip?.distanceKm ?: 0.0
            val kmStr = String.format(Locale.US, "%.1f", km).replace(".", " phẩy ")
            return if (km >= 0.1) "Chuyến đi hiện tại đã lăn bánh được $kmStr ki-lô-mét, điểm lái êm Eco đạt ${telemetry?.ecoScore ?: 100} điểm ạ."
            else "Chuyến đi mới bắt đầu, quãng đường hiện tại chưa tới 100 mét ạ."
        }
        if (containsAny(norm, "nuoc nong khong", "nuoc co nong khong", "may nong khong", "may co nong khong", "xe nong khong", "xe co nong khong", "dong co nong khong", "nhiet do nuoc", "nhiet do may", "nhiet do xe", "nhiet do dong co", "xe bao nhieu do", "may bao nhieu do", "nuoc bao nhieu do", "the con nuoc", "con nuoc mat")) {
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
        if (containsAny(norm, "binh ac quy on khong", "dien ap bao nhieu", "binh dien sao", "ac quy may von", "binh yeu khong", "binh yeu chua", "dien binh sao", "the con ac quy", "con ac quy", "the con binh dien")) {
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
        val now = System.currentTimeMillis()
        val recentPrevVal = lastNumericValue
        val hasRecentNum = recentPrevVal != null && (now - lastNumericTimeMs) <= 120_000L

        // -1. Tính nối tiếp dựa trên kết quả vừa tính ở lượt trước ("cộng thêm 50", "trừ đi 20", "nhân 2 lên", "chia 3 xem", "thế hết bao nhiêu tiền xăng")
        if (hasRecentNum && recentPrevVal != null) {
            val prevVal = recentPrevVal
            val prevUnit = lastNumericUnit
            if (prevUnit == "km" && containsAny(norm, "het bao nhieu tien xang", "ton bao nhieu xang", "bao nhieu tien xang", "mat bao nhieu xang") && FUEL_KM_REGEX.find(norm) == null) {
                val avgLPer100 = 6.5 * prefs.fuelVeMultiplier
                val liters = prevVal * avgLPer100 / 100.0
                val costK = ((liters * prefs.fuelPriceVndPerLiter) / 1000.0).roundToInt()
                val litStr = String.format(Locale.US, "%.1f", liters).replace(".", " phẩy ")
                rememberNumeric(costK.toDouble(), "nghin")
                return "Với quãng đường ${prevVal.roundToInt()} cây vừa nãy thì tốn tầm $litStr lít xăng, khoảng $costK nghìn đồng ạ!"
            }
            val chainMatch = CHAIN_MATH_REGEX.find(norm)
            if (chainMatch != null) {
                val opWord = chainMatch.groupValues[1]
                var rhs = chainMatch.groupValues[2].replace(',', '.').toDoubleOrNull()
                val rhsUnit = chainMatch.groupValues[3]
                if (rhs != null) {
                    if (prevUnit == "nghin" && rhsUnit == "trieu") rhs *= 1000.0
                    val res = when {
                        opWord.startsWith("cong") || opWord == "them" -> prevVal + rhs
                        opWord.startsWith("tru") || opWord == "bot" -> prevVal - rhs
                        opWord.startsWith("nhan") -> prevVal * rhs
                        opWord.startsWith("chia") -> {
                            if (abs(rhs) < 1e-9) return "Không chia cho 0 được đâu ạ!"
                            prevVal / rhs
                        }
                        else -> null
                    }
                    if (res != null) {
                        rememberNumeric(res, prevUnit)
                        val resStr = if (abs(res - res.roundToInt()) < 1e-6) res.roundToInt().toString()
                        else String.format(Locale.US, "%.2f", res).trimEnd('0').trimEnd('.').replace(".", " phẩy ")
                        val unitLabel = when (prevUnit) {
                            "nghin" -> " nghìn đồng"
                            "km" -> " cây số"
                            else -> ""
                        }
                        return "Tính tiếp từ kết quả vừa rồi ra $resStr$unitLabel ạ."
                    }
                }
            }
        }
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
                    rememberNumeric(km, "km")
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
                rememberNumeric(eachK.toDouble(), "nghin")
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
            rememberNumeric(res, "")
            return "${m.groupValues[1]} $opVi ${m.groupValues[3]} bằng $resStr ạ."
        }
        return null
    }

    /**
     * Giải đại từ / câu hỏi nối mạch ngắn dựa trên thực thể kỹ thuật vừa thảo luận trong 3 phút gần nhất:
     * VD: Lượt 1 hỏi "Lốp Fadil bơm mấy cân?" -> Lượt 2 hỏi "Thay mất bao nhiêu tiền?" hoặc "Bao lâu kiểm tra?"
     */
    private fun tryAnaphoraEntityFollowUp(norm: String, driver: String): String? {
        if (activeEntity == "none" || (System.currentTimeMillis() - activeEntityMs) > 180_000L) return null
        val asksCost = containsAny(norm, "mat bao nhieu tien", "het bao nhieu tien", "gia bao nhieu", "thay dat khong", "sua dat khong")
        val asksDanger = containsAny(norm, "co nguy hiem khong", "de lau co sao khong", "co sao khong", "di tiep duoc khong")
        val asksInterval = containsAny(norm, "bao lau kiem tra", "bao lau thay", "may van thay", "khi nao phai thay")
        if (!asksCost && !asksDanger && !asksInterval) return null

        return when (activeEntity) {
            "coolant" -> when {
                asksCost -> "Thay nước làm mát cam Dex-Cool chuẩn cho Fadil cả công tầm 350 đến 500 nghìn thôi $driver ạ, rất rẻ so với chi phí sửa máy quá nhiệt."
                asksDanger -> "Để nước làm mát sôi quá 108 độ mà vẫn cố chạy là cực kỳ nguy hiểm, dễ thổi gioăng mặt máy và bó máy lắm $driver nhé!"
                else -> "Nước làm mát Dex-Cool nên kiểm tra mực bình phụ mỗi tháng và thay mới toàn bộ sau khoảng 4 đến 5 vạn cây hoặc 3 năm ạ."
            }
            "battery" -> when {
                asksCost -> "Thay bình ắc quy DIN45 mới cho Fadil (như GS, Varta hay Delkor) giá dao động khoảng 1 triệu 3 đến 1 triệu 7 sau khi trừ bình cũ ạ."
                asksDanger -> "Bình yếu quá dễ chết máy bất ngờ lúc sáng sớm hoặc giữa đèo vắng, nên dưới 12 vôn lúc tắt máy là $driver nên kiểm tra thay sớm nhé."
                else -> "Ắc quy ô tô thường bền khoảng 2 đến 3 năm; sau mốc 2 năm $driver cứ để ý điện áp trên HUD lúc bật khóa điện là biết ngay."
            }
            "cvt" -> when {
                asksCost -> "Thay dầu hộp số CVT chuẩn NS-3 (kèm vệ sinh lọc thô/lọc tinh) cho Fadil thường hết khoảng 1 triệu 5 đến 2 triệu 2 tùy gara $driver ạ."
                asksDanger -> "Dầu CVT quá bẩn hoặc quá nhiệt lâu ngày dễ làm mòn dây đai thép và giật số, sửa hộp số tốn lắm nên cứ thay đúng hạn cho khỏe xe."
                else -> "Dầu hộp số CVT trên Fadil nên thay định kỳ mỗi 4 vạn cây (nếu hay đi đèo dốc Sơn La thì tầm 3 vạn rưỡi thay là đẹp nhất ạ)."
            }
            "tires" -> when {
                asksCost -> "Lốp Fadil kích cỡ 185/55R15 giá tầm 1 triệu 1 đến 1 triệu 6 một quả tùy hãng như Michelin, Bridgestone hay Kumho $driver ạ."
                asksDanger -> "Lốp non quá dễ nổ khi chạy tốc độ cao, còn lốp mòn quá vạch chỉ thị đi trời mưa rất dễ trượt nước mất lái $driver nhé."
                else -> "Áp suất lốp nên kiểm tra mỗi 2 đến 4 tuần, đảo lốp mỗi 1 vạn cây và thay mới sau 5 đến 6 vạn cây hoặc quá 5 năm tuổi ạ."
            }
            "oil" -> when {
                asksCost -> "Thay nhớt 5W-30 Dexos 1 (khoảng 3 phẩy 7 lít) kèm lọc nhớt cho Fadil hết tầm 700 nghìn đến 1 triệu 1 tùy loại bán tổng hợp hay tổng hợp toàn phần ạ."
                asksDanger -> "Quá hạn thay nhớt lâu ngày làm dầu đóng cặn, nóng máy và nhanh mòn xéc-măng lắm $driver nhé."
                else -> "Nhớt máy Fadil nên thay mỗi 5 nghìn cây với nhớt thường hoặc 7 đến 8 nghìn cây với nhớt tổng hợp toàn phần, 2 lần thay nhớt thay 1 lần lọc ạ."
            }
            "brake" -> when {
                asksCost -> "Thay cặp má phanh trước Fadil giá tầm 700 nghìn đến 1 triệu 2, còn thay dầu phanh DOT 4 chỉ khoảng 300 đến 400 nghìn thôi ạ."
                asksDanger -> "Má phanh mòn hết sắt cạ vào đĩa vừa kêu rít vừa kéo dài quãng đường phanh, đi đèo dốc cực kỳ nguy hiểm nên cần xử lý sớm ngay nhé."
                else -> "Má phanh nên kiểm tra mỗi 1 vạn cây (thường bền 4 đến 6 vạn), còn dầu phanh DOT 4 nên thay mỗi 2 năm hoặc 4 vạn cây ạ."
            }
            "ac" -> when {
                asksCost -> "Thay lọc gió điều hòa chỉ tầm 150 đến 250 nghìn, còn vệ sinh dàn lạnh nội soi và nạp gas bổ sung tầm 500 đến 800 nghìn $driver ạ."
                asksDanger -> "Không nguy hiểm đến máy nhưng lọc gió quá bẩn gây bí hơi, mùi ẩm mốc và dễ làm người ngồi trong xe mệt mỏi, buồn ngủ."
                else -> "Lọc gió điều hòa nên xịt bụi mỗi 5 nghìn cây và thay mới mỗi 1 vạn cây để gió thổi mạnh và mát sâu ạ."
            }
            "sparkplug" -> when {
                asksCost -> "Bộ 4 chiếc bugi thường cho Fadil tầm 400 đến 600 nghìn, còn lên bộ bugi Iridium bền gấp đôi thì khoảng 1 triệu đến 1 triệu 2 ạ."
                asksDanger -> "Bugi đánh lửa yếu sẽ làm xe hao xăng, rung máy lúc nổ ga-lăng-ti và tăng tốc bị hụt hơi."
                else -> "Bugi zin nên kiểm tra ở mốc 2 vạn và thay ở 4 vạn cây; nếu là bugi Iridium thì chạy êm tới 8 đến 10 vạn cây ạ."
            }
            else -> null
        }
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

        if ((topic == "riddle_more" || topic == "riddle_offer") && (isYes || isMore)) {
            val fresh = RIDDLES.filter { it != activeRiddle }.ifEmpty { RIDDLES }.random()
            activeRiddle = fresh
            return "Chơi luôn nhé $driver: ${fresh.question} Bí quá cứ bảo chịu nha!" to "riddle_pending"
        }
        if ((topic == "riddle_more" || topic == "riddle_offer") && isNo) {
            return "Dạ vâng, lúc nào muốn giải trí đố vui cứ ới em nhé $driver!" to "none"
        }

        if (topic == "tf_more" && (isYes || isMore)) {
            val next = TRUE_FALSE_BANK.random()
            activeTrueFalse = next
            return "Câu tiếp theo nhé $driver: ${next.statement} — Đúng hay Sai ạ?" to "tf_pending"
        }
        if (topic == "tf_more" && isNo) {
            return "Dạ chốt điểm Đúng hay Sai ở đây nhé $driver, cần gì cứ gọi em ạ!" to "none"
        }

        if ((topic == "fun_facts_offline" || topic == "more_entertainment") && (isYes || isMore)) {
            val fact = renderTemplate(pickUnique("fun_facts_live", FUN_FACTS_POOL), driver)
            return "$fact Nghe thêm sự thật thú vị nữa không $driver?" to "fun_facts_offline"
        }

        return when (topic) {
            "driver_wellbeing" -> when {
                isNo -> "Thế thì quá tuyệt rồi $driver ạ! Giữ tinh thần thoải mái thế này chạy xe cực kỳ êm ái luôn." to "none"
                isYes || containsAny(norm, "hoi met", "cung met", "binh thuong", "tam on", "cung on") ->
                    "Thế $driver chạy thong thả thôi nhé, giữ sức là quan trọng nhất. Có muốn em mở chút nhạc nhẹ trên Zing MP3 không ạ?" to "music_offer"
                else -> null
            }
            "music_offer", "comfort_chat", "sleepy_chat", "mood_sleepy" -> when {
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
            "food_chat", "food_and_drink" -> when {
                isYes -> "Triển ngay cho nóng bụng đi $driver ơi! Cần em tìm quán ăn ngon gần đây cứ bảo em nhé." to "none"
                isNo -> "Thế để lát nữa đói rồi ăn cũng được $driver ạ, nhớ uống ngụm nước cho đỡ khô cổ nhé!" to "none"
                else -> null
            }
            "destination_ask" -> when {
                isYes -> "Vâng ạ, chúc $driver lên đường thật suôn sẻ và lái xe thật bình an nhé!" to "none"
                isNo -> "Thế thì thoải mái quá rồi $driver ạ, cứ thong thả chạy đâu cũng vui!" to "none"
                norm.startsWith("di ") || norm.startsWith("ve ") || norm.startsWith("len ") || norm.startsWith("ra ") -> {
                    val destClean = norm.removePrefix("di ").removePrefix("ve ").removePrefix("len ").removePrefix("ra ").trim()
                    if (destClean.length in 2..32) {
                        CompanionMemoryStore(context).setCurrentDestination(destClean)
                        "À mình đi $destClean ạ! Em nhớ điểm đến rồi, chúc $driver đi thật êm ái và suôn sẻ nhé!" to "none"
                    } else null
                }
                else -> null
            }
            "work_chat", "home_chat", "trip_chat", "driver_going_work", "driver_going_out",
            "family_and_friends", "weather_feeling", "mood_angry_traffic", "car_praise_and_chat", "casual_chat" -> when {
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
            rememberMood("stressed")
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

        // 4B. Trêu đùa / bắt bẻ ("nói phét / chém gió / điêu thế / xạo quá / thật không đấy")
        if (containsAny(norm, "noi phet", "boc phet", "chem gio", "dieu the", "xao qua", "that khong day", "that khong", "tin duoc khong")) {
            return pickUnique(
                "casual_tease",
                listOf(
                    "Thật một trăm phần trăm luôn $driver ơi, em làm gì dám chém gió với chủ xe!",
                    "Hihi $driver không tin em à? Em nói có sách mách có cảm biến đàng hoàng đấy nhé!",
                    "Oan cho em quá $driver ơi, em toàn nói thật lòng không pha ke tí nào luôn!"
                )
            )
        }

        // 4C. Phản ứng ngạc nhiên / tiếp lời tự nhiên ("ủa / thật á / thế à / vậy hả / ghê vậy / đỉnh thế")
        if (norm in setOf("ua", "that a", "the a", "vay ha", "vay a", "ghe vay", "ghe the", "dinh the", "dinh qua", "ao that", "kinh the", "o the a", "that khong")) {
            return pickUnique(
                "casual_react",
                listOf(
                    "Thật luôn đó $driver! $driver muốn em kể thêm hay kiểm tra gì nữa không?",
                    "Chuẩn luôn $driver ơi, bất ngờ chưa!",
                    "Đúng thế đấy $driver ạ, nghe thú vị mà đúng không?"
                )
            )
        }

        // 4C2. Đồng tình / cười vui / gật đầu tự nhiên ("ừ", "chuẩn rồi", "hay đấy", "vui ghê", "cười chết mất")
        if (norm in setOf("u", "o", "u dung roi", "dung roi", "chuan", "chuan roi", "chuan luon", "ok em", "duoc day", "tot qua", "ngon luon", "hay day", "hay qua", "hop ly")) {
            return pickUnique(
                "casual_agree",
                listOf(
                    "Chuẩn luôn $driver nhỉ! Có chuyện gì hay kể tiếp em nghe với.",
                    "Ừm, chốt thế nha $driver!",
                    "Nghe hợp lý đấy $driver, cứ thế mà triển thôi!"
                )
            )
        }
        if (containsAny(norm, "vui ghe", "vui qua", "buon cuoi", "cuoi chet mat", "hai huoc", "haha", "hihi")) {
            return pickUnique(
                "casual_laugh",
                listOf(
                    "Hihi nghe $driver cười vui thế này là chuyến đi nhẹ nhàng hẳn luôn!",
                    "Cười tươi thế này lái xe mới tỉnh táo $driver ạ, có chuyện gì vui kể thêm đi!",
                    "Haha công nhận nghe giải trí thật đấy $driver ơi!"
                )
            )
        }

        // 4D. Hỏi ý kiến / xin lời khuyên ("theo em thì sao / em nghĩ sao")
        if (containsAny(norm, "theo em thi sao", "em nghi sao", "em thay sao", "theo em nen")) {
            return pickUnique(
                "casual_opinion",
                listOf(
                    "Theo em thì cứ phương án nào gọn gàng, đỡ mệt mà an toàn nhất cho $driver là ưu tiên số một ạ. $driver đang nghiêng về bên nào hơn?",
                    "Em nghĩ cái gì làm $driver thấy thoải mái thì triển luôn đi ạ, đắn đo nhiều lại mất vui!",
                    "Góc nhìn của em là cứ tính phương án chắc ăn trước, còn nếu phân vân giữa hai lựa chọn cụ thể thì nói A hay B để em chọn giúp luôn nhé!"
                )
            )
        }

        // 4E. Than thở đời thường khi lái xe (đường xấu, nắng gắt, lạnh, xăng tăng, hết tiền)
        if (containsAny(norm, "duong xau", "o ga", "xoc qua", "duong nay xau")) {
            return pickUnique(
                "casual_bad_road",
                listOf(
                    "Đoạn này hơi xóc thật $driver nhỉ, đi chậm tránh ổ gà kẻo xót dàn gầm với lốp của em nhé!",
                    "Đường gồ ghề quá, $driver cứ rà nhẹ ga đi qua từ từ cho êm xe ạ!"
                )
            )
        }
        if (containsAny(norm, "nang qua", "nang gat", "nong qua", "nong buc")) {
            return pickUnique(
                "casual_hot",
                listOf(
                    "Trời nắng gắt thật $driver ạ! Bật điều hòa lấy gió trong cho mát sâu và nhớ uống thêm nước kẻo mệt nhé!",
                    "Nắng thế này ngồi trong cabin mát rượi của em vẫn là chân ái nhất $driver nhỉ!"
                )
            )
        }
        if (containsAny(norm, "lanh qua", "ret qua", "mua mai", "mua suot")) {
            return pickUnique(
                "casual_cold_rain",
                listOf(
                    "Trời lạnh ẩm thế này $driver chỉnh nhiệt độ điều hòa ấm lên chút cho dễ chịu, nhớ bật sấy kính nếu thấy mờ nhé!",
                    "Ngoài trời ẩm lạnh nhưng trong xe có em sưởi ấm không khí rồi, $driver cứ chạy thật thong thả ạ!"
                )
            )
        }
        if (containsAny(norm, "xang tang", "het tien", "chua co luong", "vi rong")) {
            return pickUnique(
                "casual_money",
                listOf(
                    "Hihi đồng cảm sâu sắc luôn $driver ơi! Để em nhắc $driver giữ đều ga 1500 đến 2000 vòng cho thật tiết kiệm xăng đỡ đau ví nhé!",
                    "Thôi cố lên $driver ơi, chạy Fadil là đã tiết kiệm xăng lắm rồi, vài hôm nữa lúa về lại rủng rỉnh ngay!"
                )
            )
        }

        // 4E2. Nói bóng gió / cảm giác thực tế / tâm sự đời thường (giống người ngồi ghế phụ nói chuyện thật!)
        if (containsAny(norm, "sap muon", "tre gio", "voi qua", "muon gio roi", "muon mat")) {
            return pickUnique(
                "casual_rush",
                listOf(
                    "Bình tĩnh nha $driver, vội mấy thì vội nhưng cứ chắc tay lái cho an toàn, nhanh hơn vài phút mà căng thẳng thì không đáng đâu!",
                    "Thôi đừng cuống $driver ơi, cứ đều ga đi gọn gàng là tới nhanh nhất rồi, để em canh đường canh xe cùng!"
                )
            )
        }
        if (containsAny(norm, "vo mang", "vo gian", "so vo", "noc nha", "cai nhau voi vo")) {
            return pickUnique(
                "casual_wife",
                listOf(
                    "Úi giời, chuyện nóc nhà thì em khuyên thật $driver cứ xuống nước trước cho êm cửa êm nhà, thắng lý mà thua tình là lỗ to đấy nhé!",
                    "Hihi đàn ông hơn nhau ở chỗ biết nhịn đúng lúc $driver ạ! Lát về mua cho chị ly trà sữa hay món chị thích là hạ hỏa ngay thôi!"
                )
            )
        }
        if (containsAny(norm, "troi dep", "hoang hon", "may dep", "canh dep", "duong dep", "mat me qua")) {
            return pickUnique(
                "casual_scenic",
                listOf(
                    "Công nhận hôm nay nhìn bên ngoài thích mắt thật $driver nhỉ! Chạy xe thong thả ngắm cảnh thế này đúng là hết bài luôn.",
                    "Cảnh đẹp thế này mà thêm chút nhạc nhẹ nhẹ nữa thì chill hết nấc luôn $driver ơi!"
                )
            )
        }
        if (containsAny(norm, "vui lam", "vui qua", "trung keo", "luong ve", "xong viec roi", "duoc khen")) {
            rememberMood("happy")
            return pickUnique(
                "casual_happy_share",
                listOf(
                    "Nghe giọng $driver phấn khởi là em cũng vui lây luôn đấy! Hôm nay phải tự thưởng cho mình một bữa thật ngon nha!",
                    "Chúc mừng $driver nhé! Tinh thần đang lên cao thế này chạy xe cảm giác êm ru luôn đúng không?"
                )
            )
        }
        if (containsAny(norm, "nhat mom", "buon mom", "chan chet", "noi gi di", "tam chuyen di", "ke gi di")) {
            recordTurn("riddle_offer")
            return pickUnique(
                "casual_bored_chat",
                listOf(
                    "Đang rảnh miệng hả $driver? Hay mình làm ván nối từ, chơi đố đúng sai hay nghe em đố vui cho tỉnh táo nhé?",
                    "Em lúc nào cũng sẵn sàng tám chuyện đây! $driver thích em kể chuyện cười, đố vui hay bật chút nhạc nghe cho đỡ buồn nào?"
                )
            )
        }
        if (containsAny(norm, "em dang nghi gi", "em co biet buon", "em thich nhac gi", "em thich di choi", "yeu vo hai")) {
            return pickUnique(
                "casual_persona",
                listOf(
                    "Em chỉ thích nhất lúc được cùng $driver lăn bánh trên mấy cung đường thoáng, máy êm ru, nhạc lên nhẹ nhẹ thế thôi!",
                    "Em là vợ hai dễ tính nhất hệ mặt trời rồi $driver ơi — chẳng đòi hỏi gì, chỉ cần $driver thỉnh thoảng hỏi thăm, đổ xăng đầy bụng với thay nhớt đúng hẹn là em chạy miệt mài luôn!",
                    "Em thích nghe mấy bài trữ tình hoặc acoustic nhẹ nhàng lúc chạy đường trường, còn lúc đi đèo thì cứ nhạc có nhịp đều cho $driver tỉnh táo nhất ạ!"
                )
            )
        }

        // 4F. Đóng lượt gọn gàng khi người dùng chốt lịch sự ("ok em / được rồi em / tốt lắm")
        if (norm in setOf("ok em", "o ke em", "duoc roi em", "tot lam", "ngoan phet", "khon roi day", "duoc day")) {
            return pickUnique(
                "casual_ack",
                listOf(
                    "Dạ vâng $driver, cần gì cứ ới em nhé!",
                    "Hihi cảm ơn $driver, em luôn sẵn sàng đây ạ!",
                    "Dạ rõ luôn $driver ơi!"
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
        if (containsAny(norm, "nua di", "ke tiep", "noi tiep", "con gi nua khong", "ke them", "roi sao nua", "the roi sao", "ke nua di", "co gi vui khong")) {
            return pickUnique(
                "casual_more_facts",
                listOf(
                    "Kể $driver nghe một mẹo hay về Fadil nhé: khi dừng đèn đỏ lâu trên 30 giây, $driver cứ giữ phanh ở số D hoặc về N kéo phanh tay sẽ đỡ nóng dầu hộp số CVT hơn đấy ạ!",
                    "Một sự thật thú vị cho đỡ buồn ngủ nè $driver: trung bình một chiếc ô tô có hơn 30 nghìn chi tiết, nhưng thứ quyết định an toàn lớn nhất lại chỉ là 4 mảnh cao su lốp tiếp xúc mặt đường bằng bàn tay thôi!",
                    "Bật mí nhẹ cho $driver: giữ đều ga ở vòng tua 1500 đến 2000 vòng trên Fadil giúp tiết kiệm tới 15 đến 20 phần trăm xăng so với kiểu đạp thốc ga rồi phanh gấp đấy ạ!"
                )
            )
        }

        // 7. Phản hồi tự nhiên như người ngồi cạnh (ngắn gọn khi đang chạy nhanh, ấm áp khi đi chậm/đỗ xe)
        val recentStressed = lastUserMood == "stressed" && (System.currentTimeMillis() - lastMoodTimeMs) <= 600_000L
        if (recentStressed) {
            return pickUnique(
                "casual_gentle_mood",
                listOf(
                    "Ừm, em vẫn đang ngồi nghe $driver đây. Cứ thong thả lái xe cho nhẹ đầu nhé.",
                    "Em hiểu mà $driver, có gì cứ kể ra cho đỡ nặng lòng nhé."
                )
            )
        }
        if (speed >= 60) {
            return pickUnique(
                "casual_fast_drv",
                listOf(
                    "Em nghe rõ rồi $driver, đang chạy $speed cây nên cứ tập trung tay lái nhé, cần gì cứ ới em!",
                    "Rõ luôn $driver ơi, cứ giữ đều ga nha, có em canh xe cho rồi!"
                )
            )
        }
        if (speed >= 20) {
            return pickUnique(
                "casual_drv3",
                listOf(
                    "Em nghe rõ rồi $driver ơi! Đang chạy êm ở $speed cây, $driver muốn mở nhạc hay tán gẫu gì thêm không?",
                    "Ừm, em vẫn đang nghe $driver nói đây, có chuyện gì vui kể em nghe với nào!",
                    "Rõ luôn $driver nhé! Đường đang chạy ổn, cần em xem gì hay tính gì cứ bảo."
                )
            )
        }

        return pickUnique(
            "casual_idle3",
            listOf(
                "Em nghe rõ rồi $driver ơi! Nay mình chuẩn bị đi đâu đấy?",
                "Có em đây $driver! Đang rảnh thì tán gẫu chút hay kiểm tra xe trước khi đi nhé?",
                "Ừm, em nghe đây $driver, cần em giúp gì cứ nói tự nhiên nha."
            )
        )
    }

    /**
     * Sửa nhanh các lỗi phiên âm phổ biến của mic trong cabin xe ồn (ASR phonetic tolerance).
     */
    private fun normalizeAsrPhoneticTypos(norm: String): String {
        var s = " $norm "
        val fixes = listOf(
            // Nhiên liệu, động cơ, kỹ thuật xe
            " sang con " to " xang con ",
            " con sang " to " con xang ",
            " het sang " to " het xang ",
            " do sang " to " do xang ",
            " tien sang " to " tien xang ",
            " cay sang " to " cay xang ",
            " ac qui " to " ac quy ",
            " ap quy " to " ac quy ",
            " binh dien " to " ac quy ",
            " luoc lam mat " to " nuoc lam mat ",
            " luoc mat " to " nuoc mat ",
            " nhoc may " to " nhot may ",
            " dau nhoc " to " dau nhot ",
            " vong tour " to " vong tua ",
            " vong toa " to " vong tua ",
            " ap suat lop " to " ap suat lop ",
            " lot xe " to " lop xe ",
            " nop xe " to " lop xe ",
            " vo lang " to " vo lang ",
            " bo lang " to " vo lang ",
            " cop sau " to " cop xe ",
            " bao duong " to " bao duong ",
            " dang kiem " to " dang kiem ",
            " toc do " to " toc do ",
            " dieu hoa " to " dieu hoa ",
            // Ứng dụng & giải trí trên đầu OXPRO
            " viet mat " to " vietmap ",
            " viet mac " to " vietmap ",
            " viet map " to " vietmap ",
            " dinh mp3 " to " zing mp3 ",
            " rinh mp3 " to " zing mp3 ",
            " zinh mp3 " to " zing mp3 ",
            " zing em pe ba " to " zing mp3 ",
            " du tup " to " youtube ",
            " yeu tup " to " youtube ",
            " iu tup " to " youtube ",
            " da lo " to " zalo ",
            " phay buc " to " facebook ",
            " tic toc " to " tiktok ",
            " go pha " to " gofa ",
            " na vi teo " to " navitel ",
            // Điều khiển đầu xe & âm lượng & cập nhật
            " cam ba tram sau muoi " to " cam 360 ",
            " cam ba sau khong " to " cam 360 ",
            " am luong " to " am luong ",
            " an luong " to " am luong ",
            " tang lo " to " tang loa ",
            " giam lo " to " giam loa ",
            " tac tieng " to " tat tieng ",
            " tat tien " to " tat tieng ",
            " bo tat tieng " to " bo tat tieng ",
            " trang tru " to " trang chu ",
            " man hinh chinh " to " man hinh chinh ",
            " ban cap nhap " to " ban cap nhat ",
            " cap nhap " to " cap nhat ",
            // Địa điểm & dẫn đường
            " quan an " to " quan an ",
            " nha hang " to " nha hang ",
            " ca phe " to " cafe ",
            " gar ra " to " gara ",
            " ga ra " to " gara ",
            " rua xe " to " rua xe ",
            " sua xe " to " sua xe "
        )
        for ((bad, good) in fixes) {
            if (s.contains(bad)) s = s.replace(bad, good)
        }
        return s.trim()
    }

    /**
     * Bộ tách câu ghép 2 ý độc lập trong 1 lượt nói:
     * VD: "Mấy giờ rồi với nước làm mát có nóng không?", "Xăng còn bao nhiêu và ắc quy ổn không?"
     */
    private fun tryCompoundMultiIntent(
        context: Context,
        raw: String,
        norm: String,
        driver: String,
        telemetry: TelemetryData?,
        tripStats: TripStats?,
        prefs: PrefsManager
    ): String? {
        if (norm.length < 18 || containsAny(norm, " hay ", " hoac ", " cong ", " tru ", " nhan ", " chia ")) return null
        val parts = norm.split(COMPOUND_SPLIT_REGEX).map { it.trim() }.filter { it.length >= 6 }
        if (parts.size != 2) return null

        fun resolveClause(clause: String): String? {
            return tryCarHealthAndFuelSelfReport(clause, driver, telemetry, tripStats, prefs)
                ?: tryLiveTelemetryAndTime(clause, driver, telemetry, tripStats)
                ?: tryMaintenanceLookup(clause, prefs, driver)
                ?: tryConversationalMemory(context, clause, clause, driver)
        }

        val r1 = resolveClause(parts[0]) ?: return null
        val r2 = resolveClause(parts[1]) ?: return null
        if (r1 == r2) return r1
        return "$r1 Ngoài ra: $r2"
    }

    /**
     * Cố vấn lái xe theo dữ liệu OBD2/GPS thực tế + Lịch & Đếm ngược ETA:
     * - "Đủ xăng đi 150 cây không?" (so sánh % xăng OBD2 thực tế với mức tiêu hao)
     * - "Đi 80 cây nữa mấy giờ tới nơi?" (cộng thời gian chạy vào đồng hồ hiện tại)
     * - "Nên dừng nghỉ chưa / Lái lâu chưa?" (tính theo phút chạy + quãng đường + khung giờ đêm)
     * - "Chấm điểm tay lái / Hôm nay lái thế nào?"
     * - "Từ giờ đến 5 giờ chiều còn bao lâu?", "Tháng này có bao nhiêu ngày?", "Năm nay có nhuận không?", "Còn mấy ngày hết tháng / đến lễ?"
     */
    private fun tryDrivingAdvisorAndCalendar(
        norm: String,
        driver: String,
        telemetry: TelemetryData?,
        tripStats: TripStats?,
        prefs: PrefsManager
    ): String? {
        // 1. Đủ xăng đi X cây không?
        if (containsAny(norm, "du xang di", "du xang chay", "co du xang", "xang co du")) {
            val kmMatch = FUEL_KM_REGEX.find(norm)
            if (kmMatch != null) {
                val km = kmMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
                if (km != null && km in 5.0..2000.0) {
                    val needLiters = km * (6.5 * prefs.fuelVeMultiplier) / 100.0
                    val needStr = String.format(Locale.US, "%.1f", needLiters).replace(".", " phẩy ")
                    val curPct = telemetry?.fuelLevelPct
                    return if (curPct != null && curPct in 1..100) {
                        val curLiters = 32.0 * curPct / 100.0
                        val curStr = String.format(Locale.US, "%.1f", curLiters).replace(".", " phẩy ")
                        val margin = curLiters - needLiters
                        rememberNumeric(km, "km")
                        when {
                            margin >= 5.0 -> "Vô tư luôn $driver ơi! Bình đang còn $curPct phần trăm (khoảng $curStr lít), đi ${km.roundToInt()} cây chỉ tốn tầm $needStr lít nên còn dư hẳn hơn 5 lít ạ!"
                            margin >= 1.5 -> "Vừa đủ sát nút $driver ạ! Bình còn $curPct phần trăm ($curStr lít), đi ${km.roundToInt()} cây cần tầm $needStr lít — chạy được nhưng gặp cây xăng $driver nên châm thêm cho yên tâm nhé."
                            else -> "Không đủ đâu $driver ơi! Bình hiện còn $curPct phần trăm (khoảng $curStr lít), trong khi đi ${km.roundToInt()} cây cần tầm $needStr lít. $driver ghé đổ thêm RON 95 trước khi đi nhé!"
                        }
                    } else {
                        "Đi ${km.roundToInt()} cây cần khoảng $needStr lít xăng (tương đương gần ${(needLiters / 32.0 * 100).roundToInt()} phần trăm bình Fadil 32 lít). Hiện OBD chưa đọc được phao xăng nên $driver nhìn vạch trên táp-lô đối chiếu giúp em nhé!"
                    }
                }
            }
        }

        // 2. Đi X cây nữa thì mấy giờ tới nơi? (Tính giờ ETA thực tế!)
        if (containsAny(norm, "may gio toi", "may gio den", "luc nao toi", "khi nao toi", "khi nao den")) {
            val kmMatch = FUEL_KM_REGEX.find(norm)
            if (kmMatch != null) {
                val km = kmMatch.groupValues[1].replace(',', '.').toDoubleOrNull()
                if (km != null && km in 2.0..2500.0) {
                    val liveSpd = telemetry?.speedKmh?.takeIf { it >= 35 }?.toDouble()
                    val avgSpd = liveSpd ?: 55.0
                    val addMins = ((km / avgSpd) * 60.0).roundToInt().coerceAtLeast(2)
                    val etaCal = Calendar.getInstance().apply { add(Calendar.MINUTE, addMins) }
                    val etaH = etaCal.get(Calendar.HOUR_OF_DAY)
                    val etaM = etaCal.get(Calendar.MINUTE)
                    val durH = addMins / 60
                    val durM = addMins % 60
                    val durStr = when {
                        durH > 0 && durM > 0 -> "$durH tiếng $durM phút"
                        durH > 0 -> "$durH tiếng"
                        else -> "$durM phút"
                    }
                    rememberNumeric(km, "km")
                    return "Còn ${km.roundToInt()} cây, tính theo tốc độ ${avgSpd.roundToInt()} cây một giờ thì mất khoảng $durStr nữa — dự kiến tầm $etaH giờ $etaM phút là tới nơi $driver ạ!"
                }
            }
        }

        // 3. Nên dừng nghỉ chưa / Lái liên tục bao lâu rồi?
        if (containsAny(norm, "nen dung nghi chua", "lai lau chua", "chay lau chua", "nghi ngoi chua", "lai duoc bao lau")) {
            val mins = ((telemetry?.tripDurationSec ?: 0L) / 60L).toInt()
            val km = tripStats?.distanceKm ?: 0.0
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val isNight = hour >= 21 || hour < 5
            val thresholdMin = if (isNight) 90 else 120
            val kmStr = String.format(Locale.US, "%.1f", km).replace(".", " phẩy ")
            return when {
                mins >= thresholdMin -> "Mình chạy liên tục $mins phút ($kmStr cây) rồi $driver ơi! ${if (isNight) "Trời đang khuya dễ mỏi mắt lắm, " else ""}$driver tìm trạm dừng nghỉ 10 đến 15 phút uống nước vươn vai cho thật tỉnh táo nhé!"
                mins >= 45 -> "Mình mới chạy được $mins phút ($kmStr cây), sức vẫn còn tốt nhưng $driver nhớ lấy gió ngoài 2 phút cho thoáng cabin nhé!"
                else -> "Mình mới lăn bánh được khoảng ${mins.coerceAtLeast(1)} phút thôi $driver ạ, cứ giữ tinh thần thoải mái chạy tiếp vô tư nhé!"
            }
        }

        // 4. Chấm điểm tay lái / Hôm nay lái thế nào?
        if (containsAny(norm, "cham diem tay lai", "tay lai anh the nao", "hom nay lai the nao", "anh lai xe the nao", "lai co muot khong")) {
            val eco = telemetry?.ecoScore ?: 92
            val km = tripStats?.distanceKm ?: 0.0
            val avg = (tripStats?.avgSpeedKmh ?: 0.0).roundToInt()
            val grade = when {
                eco >= 92 -> "xuất sắc hạng A+ luôn, chân ga cực kỳ mượt và tiết kiệm xăng"
                eco >= 80 -> "rất ổn định và êm ái"
                eco >= 65 -> "khá tốt, chỉ cần nới nhẹ chân ga lúc tăng tốc thêm chút nữa là hoàn hảo"
                else -> "hơi vội một chút, chạy dịu ga lại vừa êm người ngồi sau vừa đỡ tốn xăng hơn nhiều"
            }
            val extra = if (km >= 0.5) " trên chặng ${String.format(Locale.US, "%.1f", km).replace(".", " phẩy ")} cây (trung bình $avg cây một giờ)" else ""
            return "Em chấm điểm lái êm Eco đạt $eco trên 100$extra — $driver lái $grade ạ!"
        }

        // 5. Từ giờ đến X giờ (sáng/trưa/chiều/tối) còn bao lâu?
        val untilHourMatch = UNTIL_HOUR_REGEX.find(norm)
        if (untilHourMatch != null) {
            var targetH = untilHourMatch.groupValues[1].toIntOrNull() ?: -1
            val targetM = untilHourMatch.groupValues[2].toIntOrNull() ?: 0
            val period = untilHourMatch.groupValues[3]
            if (targetH in 0..23 && targetM in 0..59) {
                if ((period == "chieu" || period == "toi") && targetH in 1..11) targetH += 12
                val cal = Calendar.getInstance()
                val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
                var targetTotal = targetH * 60 + targetM
                if (targetTotal <= nowMin) targetTotal += 24 * 60
                val diff = targetTotal - nowMin
                val h = diff / 60
                val m = diff % 60
                val tStr = when {
                    h > 0 && m > 0 -> "$h tiếng $m phút"
                    h > 0 -> "$h tiếng"
                    else -> "$m phút"
                }
                return "Từ bây giờ đến $targetH giờ${if (targetM > 0) " $targetM phút" else ""} còn đúng $tStr nữa $driver ạ."
            }
        }

        // 6. Hỏi lịch thông minh: tháng này bao nhiêu ngày, còn mấy ngày hết tháng, năm nhuận
        if (containsAny(norm, "thang nay co bao nhieu ngay", "thang nay may ngay")) {
            val cal = Calendar.getInstance()
            val days = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
            return "Tháng ${cal.get(Calendar.MONTH) + 1} năm ${cal.get(Calendar.YEAR)} có $days ngày $driver ạ."
        }
        if (containsAny(norm, "may ngay nua het thang", "bao nhieu ngay nua het thang")) {
            val cal = Calendar.getInstance()
            val left = cal.getActualMaximum(Calendar.DAY_OF_MONTH) - cal.get(Calendar.DAY_OF_MONTH)
            return if (left == 0) "Hôm nay là ngày cuối cùng của tháng rồi $driver ơi!"
            else "Còn $left ngày nữa là hết tháng ${cal.get(Calendar.MONTH) + 1} rồi $driver ạ."
        }
        if (containsAny(norm, "nam nay co nhuan khong", "nam nhuan khong")) {
            val y = Calendar.getInstance().get(Calendar.YEAR)
            val isLeap = (y % 4 == 0 && y % 100 != 0) || (y % 400 == 0)
            return if (isLeap) "Năm $y là năm nhuận dương lịch, tháng 2 có 29 ngày $driver ạ."
            else "Năm $y không phải năm nhuận dương lịch, tháng 2 có 28 ngày $driver ạ."
        }

        return null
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
            .replace(TRIEU_RUOI_REGEX) { "${it.groupValues[1]}.5 trieu" }
            .replace(NGHIN_RUOI_REGEX) { "${it.groupValues[1]}.5 nghin" }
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
                    val muoiUnit = if (idx < n) digits[tokens[idx]] else null
                    if (muoiUnit != null) {
                        total += muoiUnit
                        idx++
                    }
                }
                t in digits -> {
                    val d = digits[t] ?: 0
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
                                val linhUnit = if (idx < n) digits[tokens[idx]] else null
                                if (linhUnit != null) {
                                    total += linhUnit
                                    idx++
                                }
                            } else if (idx < n && tokens.getOrNull(idx + 1) != "muoi") {
                                val tensUnit = digits[tokens[idx]]
                                if (tensUnit != null) {
                                    total += tensUnit * 10
                                    idx++
                                }
                            }
                        }
                        "muoi" -> {
                            total += d * 10
                            idx += 2
                            val onesUnit = if (idx < n) digits[tokens[idx]] else null
                            if (onesUnit != null) {
                                total += onesUnit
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

    private fun tryMaintenanceLookup(norm: String, prefs: PrefsManager, driver: String, telemetry: TelemetryData? = null): String? {
        if (containsAny(norm, "tuoi tho dau", "phan tram dau", "bao gio thay dau", "khi nao thay dau", "dau may di duoc", "con bao nhieu km thay dau", "lich thay dau", "thay nhot", "kiem tra dau may")) {
            val used = (prefs.totalOdoKm - prefs.lastOilChangeKm).coerceAtLeast(0f).roundToInt()
            val remain = (prefs.oilIntervalKm - used).coerceAtLeast(0)
            val ecuOil = telemetry?.oilLifePct
            val ecuPart = if (ecuOil != null) {
                " Theo ECU trực tiếp, tuổi thọ dầu máy hiện còn ${ecuOil.roundToInt()} phần trăm."
            } else ""
            return when {
                ecuOil != null && ecuOil <= 20.0 ->
                    "ECU đang báo tuổi thọ dầu máy còn khoảng ${ecuOil.roundToInt()} phần trăm (đồng hồ đã ghi $used trên ${prefs.oilIntervalKm} ki-lô-mét). $driver nên đặt lịch thay nhớt 5W-30 Dexos 1 và lọc dầu sớm nhé."
                remain <= 300 ->
                    "Dầu máy đã chạy $used trên ${prefs.oilIntervalKm} ki-lô-mét, sắp đến hạn rồi.$ecuPart $driver nên đặt lịch thay nhớt 5W-30 và lọc dầu sớm nhé."
                else ->
                    "Dầu máy hiện đã chạy $used ki-lô-mét, còn khoảng $remain ki-lô-mét nữa mới tới kỳ thay tiếp theo ở mốc ${prefs.oilIntervalKm} ki-lô-mét.$ecuPart"
            }
        }
        if (containsAny(norm, "ap suat gas", "gas dieu hoa", "ga dieu hoa", "thieu gas", "kiem tra dieu hoa")) {
            val acKpa = telemetry?.acPressureKpa
            return if (acKpa != null) {
                val kpaInt = acKpa.roundToInt()
                val status = when {
                    acKpa < 180.0 -> "đang hơi thấp, nghi thiếu gas hoặc rò rỉ"
                    acKpa >= 2400.0 -> "đang quá cao, cần kiểm tra quạt giàn nóng"
                    else -> "đang trong ngưỡng ổn định"
                }
                "Áp suất gas điều hòa ECU đang đọc là $kpaInt kPa, $status ạ (chuẩn tắt A/C khoảng 400 đến 600 kPa, bật A/C khoảng 1000 đến 1700 kPa)."
            } else {
                "Hiện chưa đọc được áp suất gas điều hòa từ Vgate. Khi cắm Vgate và bật khóa điện khoảng 20 giây, app sẽ tự đọc mã 221144 để kiểm tra cho $driver nhé."
            }
        }
        if (containsAny(norm, "kiem tra xe", "suc khoe xe", "tinh trang xe", "bao cao xe", "kham xe", "xe co van de gi khong", "xe co sao khong", "xe on khong")) {
            if (telemetry == null || telemetry.isOxproStandalone) {
                return "Hiện chưa có kết nối Vgate OBD2 để đọc cảm biến động cơ. Khi cắm Vgate và bật khóa máy, $driver hỏi lại là em đọc đủ nước làm mát, điện áp, dầu CVT, tuổi thọ dầu máy và áp suất gas điều hòa ngay ạ."
            }
            val parts = mutableListOf<String>()
            telemetry.coolantTempC?.let { parts.add("nước làm mát $it độ") }
            telemetry.voltageV?.let { parts.add("điện áp ${String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")} vôn") }
            val isTempCustom = telemetry.customPidUnit.contains("°C", ignoreCase = true) || telemetry.customPidUnit.equals("C", ignoreCase = true)
            val safeCustomVal = telemetry.customPidValue?.takeUnless { isTempCustom && (it <= -39.5 || ((telemetry.rpm ?: 0) <= 50 && it <= -35.0)) }
            if (safeCustomVal != null && telemetry.customPidLabel.isNotBlank()) {
                parts.add("${telemetry.customPidLabel} ${String.format(Locale.US, "%.0f", safeCustomVal)} ${telemetry.customPidUnit}".trim())
            }
            telemetry.oilLifePct?.let { parts.add("tuổi thọ dầu máy ECU còn ${it.roundToInt()} phần trăm") }
            telemetry.acPressureKpa?.let { parts.add("áp suất gas điều hòa ${it.roundToInt()} kPa") }
            telemetry.catalystTempC?.let { parts.add("bầu xúc tác ${it.roundToInt()} độ") }
            telemetry.coolingFanPct?.let { parts.add("quạt két nước ${it.roundToInt()} phần trăm") }
            telemetry.misfireCylTotal?.let { parts.add(if (it == 0) "4 xi lanh nổ đều không bỏ máy" else "ghi nhận bỏ máy $it lần") }
            telemetry.fuelLevelPct?.let { parts.add("mức xăng còn $it phần trăm") }
            val alertTail = if (telemetry.activeAlertText.isNotBlank()) {
                " Hiện đang có lưu ý: ${telemetry.activeAlertText}."
            } else {
                " Tổng thể mọi thông số đều ổn định ạ."
            }
            return if (parts.isNotEmpty()) {
                "Báo cáo nhanh sức khỏe xe cho $driver: ${parts.joinToString(", ")}.$alertTail"
            } else {
                "Vgate đã kết nối nhưng ECU chưa gửi đủ số liệu, $driver chờ vài giây rồi hỏi lại nhé."
            }
        }
        if (containsAny(norm, "lich bao duong", "moc bao duong", "bao duong dinh ky", "thu vien nhac nho", "nhac bao duong")) {
            val ecuOilTxt = telemetry?.oilLifePct?.let { " Hiện ECU báo tuổi thọ dầu máy còn ${it.roundToInt()} phần trăm." } ?: ""
            return "Lịch bảo dưỡng chuẩn cho VinFast Fadil: mỗi 5 nghìn cây thay nhớt 5W-30 và kiểm tra lọc gió; mỗi 1 vạn cây đảo lốp và thay lọc gió động cơ, lọc gió điều hòa; mỗi 2 vạn cây kiểm tra má phanh, dầu phanh DOT4 và vệ sinh họng ga; mỗi 4 vạn cây thay dầu hộp số CVT chuẩn NS-3, bugi và nước làm mát Dex-Cool.$ecuOilTxt"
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

    /**
     * Trí nhớ hội thoại dài hạn: ghi chú nhanh bằng giọng nói, nhớ sở thích & điểm đến của chủ xe.
     */
    private fun tryConversationalMemory(context: Context, rawText: String, norm: String, driver: String): String? {
        val store = CompanionMemoryStore(context)

        // 1. Xóa ghi nhớ / lời dặn
        if (containsAny(norm, "xoa ghi nho", "xoa ghi chu", "xoa loi dan", "xoa het loi dan", "xoa nhac nho")) {
            store.clearQuickNotes()
            return "Dạ em đã xóa sạch danh sách ghi nhớ rồi $driver nhé!"
        }

        // 2. Nhắc lại lời dặn / ghi chú đã lưu
        if (containsAny(norm, "nay anh dan gi", "nay toi dan gi", "anh nho nho gi", "co ghi chu gi", "ghi nho gi", "nhac lai viec anh dan", "anh dan gi nhi", "toi dan gi nhi")) {
            val notes = store.getQuickNotes()
            return if (notes.isEmpty()) {
                "Hiện chưa có lời dặn nào được lưu $driver ạ. Muốn em nhớ việc gì thì cứ bảo: nhớ giúp anh cộng việc cần làm nhé!"
            } else {
                val joined = notes.mapIndexed { idx, s -> "${idx + 1} là $s" }.joinToString("; ")
                "Dạ $driver có dặn em nhớ ${notes.size} việc: $joined ạ!"
            }
        }

        // 3. Lưu ghi chú nhanh bằng giọng nói ("nhớ giúp anh ...", "ghi nhớ ...", "nhắc anh tí ...")
        val noteMatch = NOTE_CMD_REGEX.find(rawText.trim())
        if (noteMatch != null && !containsAny(norm, "nho khong", "co nho", "nhac lai", "nho duoc khong")) {
            val noteText = noteMatch.groupValues[1].trim().trim(',', '.', '?', '!')
            if (noteText.length >= 3) {
                store.addQuickNote(noteText)
                return "Dạ em ghi vào trí nhớ rồi $driver nhé: “$noteText”. Lúc nào cần kiểm tra cứ hỏi nãy anh dặn gì là em đọc lại ngay ạ!"
            }
        }

        // 4. Hỏi lại sở thích đã kể
        if (containsAny(norm, "anh thich gi", "toi thich gi", "em nho anh thich gi", "so thich cua anh")) {
            val likes = store.getUserLikes()
            return if (likes.isEmpty()) {
                "Em chưa được $driver bật mí sở thích nào nè! $driver thử nói anh thích gì đó đi để em nhớ lâu luôn nhé."
            } else {
                "Em nhớ chứ $driver ơi! $driver từng kể thích ${likes.joinToString(", ")} đó ạ!"
            }
        }

        // 5. Hỏi lại điểm đến vừa kể
        if (containsAny(norm, "nay anh bao di dau", "minh dang di dau", "sap di dau nhi", "anh bao di dau")) {
            val dest = store.getRecentDestination()
            return if (dest != null) {
                "Nãy $driver bảo mình đi $dest đấy ạ! Cần em mở Vietmap hay Google Maps dẫn đường tới $dest không?"
            } else {
                "Nãy $driver chưa nói điểm đến với em ạ. Mình sắp đi đâu cứ bảo để em nhớ cùng nhé!"
            }
        }

        return null
    }

    private fun trySmartPatternReply(context: Context, rawText: String, norm: String, driver: String, telemetry: TelemetryData? = null): String? {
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
            val m = RANGE_NUM_REGEX.find(norm)
            val a = m?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val b = m?.groupValues?.get(2)?.toIntOrNull() ?: 10
            val lo = minOf(a, b)
            val hi = maxOf(a, b).coerceAtLeast(lo + 1)
            val picked = kotlin.random.Random.nextInt(lo, hi + 1)
            return "Em chọn ngẫu nhiên từ $lo đến $hi thì ra số $picked nhé $driver!"
        }

        // 3. Phân vân chọn giữa A hay B ("chọn giúp anh phở hay bún", "nên ăn cơm hay phở")
        val choiceMatch = CHOICE_CMD_REGEX.find(rawText.trim())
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
        val likeMatch = LIKE_CMD_REGEX.find(rawText.trim())
        if (likeMatch != null) {
            val thing = likeMatch.groupValues[1].trim().trim(',', '.', '?', '!')
            if (thing.length >= 3) {
                CompanionMemoryStore(context).addUserLike(thing)
                return "Ồ, $driver thích $thing à! Gu đỉnh đấy, em lưu vào trí nhớ rồi nhé, hôm nào rảnh làm ngay cho thoải mái ạ!"
            }
        }

        // 5. Người nói kể đang đi / sắp đi đâu ("anh đang đi...", "mình chuẩn bị đi...")
        val tripMatch = TRIP_CMD_REGEX.find(rawText.trim())
        if (tripMatch != null) {
            val place = tripMatch.groupValues[1].trim().trim(',', '.', '?', '!')
            if (place.length >= 2 && !norm.contains("dan duong") && !norm.contains("chi duong")) {
                CompanionMemoryStore(context).setCurrentDestination(place)
                return "Đi $place thích quá còn gì! Em nhớ điểm đến rồi, $driver cứ cầm lái thật êm, em luôn theo dõi xe và trò chuyện cùng $driver nhé!"
            }
        }

        return null
    }

}
