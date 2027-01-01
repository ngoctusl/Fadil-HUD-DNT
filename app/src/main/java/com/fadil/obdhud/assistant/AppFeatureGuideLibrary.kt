package com.fadil.obdhud.assistant

import android.content.Context
import com.fadil.obdhud.BuildConfig
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.service.OxproAccessibilityService

/**
 * Thư viện chức năng chính thức (Single Source of Truth) của Fadil-HUD-DNT.
 * Dùng chung cho:
 * 1) LocalVoiceCommandRouter: trả lời tức thì (0 token, offline) các câu hỏi "có làm được X không?", "bật X ở đâu?".
 * 2) HeadlessGeminiApiEngine & GroqApiEngine: bơm ngữ cảnh chức năng thật vào system prompt
 *    để AI không bao giờ trả lời sai "Em không có chức năng..." cho tính năng app đã lập trình sẵn.
 */
object AppFeatureGuideLibrary {

    private data class FeatureEntry(
        val keywords: List<String>,
        val questionHints: List<String>,
        val answerProvider: (Context, PrefsManager, Boolean) -> String
    )

    private val entries: List<FeatureEntry> = listOf(
        FeatureEntry(
            keywords = listOf("bo qua quang cao", "chan quang cao", "skip ad", "tat quang cao"),
            questionHints = listOf("youtube", "quang cao", "qc", "tu dong", "co the", "duoc khong", "dc khong", "lam sao", "cach bat", "o dau", "chuc nang", "tinh nang"),
            answerProvider = { _, prefs, accOk ->
                when {
                    prefs.autoSkipYouTubeAdsEnabled && accOk ->
                        "Có chứ! App đang bật sẵn Tự động bỏ qua quảng cáo YouTube và đã có quyền Trợ năng. Cứ thấy nút Bỏ qua là em tự bấm ngay, không cần chạm tay."
                    !accOk ->
                        "Có nhé! App có sẵn tính năng tự động bỏ qua quảng cáo YouTube, nhưng hiện chưa bật quyền Trợ năng OXPRO. Ông chủ vào Cài đặt, bấm bật Trợ năng cho Fadil-HUD-DNT là em tự bấm quảng cáo ngay!"
                    else ->
                        "Có nhé! App có sẵn tính năng tự động bỏ qua quảng cáo YouTube, nhưng công tắc đang tắt. Ông chủ vào Cài đặt, bật mục Tự động bỏ qua quảng cáo YouTube là dùng được ngay!"
                }
            }
        ),
        FeatureEntry(
            keywords = listOf("phat nhac an", "nhac chay nen", "zing mp3", "phat nhac nen", "khong mo app zing"),
            questionHints = listOf("co the", "duoc khong", "dc khong", "lam sao", "cach", "chuc nang", "tinh nang", "tai sao"),
            answerProvider = { _, _, _ ->
                "Có ạ! App phát nhạc nền ẩn hoàn toàn kiểu Kiki (hỗ trợ cả Zing MP3 và nguồn dự phòng YouTube), tự chuyển bài kế tiếp và không bị tắt khi Vietmap Live đọc dẫn đường. Cứ nói mở bài kèm tên bài hát là phát liền!"
            }
        ),
        FeatureEntry(
            keywords = listOf("nut mic vo lang", "nut vo lang", "bam vo lang", "phim vo lang"),
            questionHints = listOf("the nao", "lam sao", "co tat", "dung nghe", "chuc nang", "cach", "dung"),
            answerProvider = { _, prefs, _ ->
                val modeText = if (prefs.steeringWheelPttOnlyEnabled) "đang bật chế độ chỉ dùng nút vô lăng" else "đang dùng song song với mic rảnh tay"
                "Nút mic trên vô lăng ($modeText) đã có chống kích đúp 1,2 giây và bấm lại lần nữa sẽ nghe lại từ đầu chứ không tắt mic. Nếu cần học lại mã phím cứng, ông chủ vào Phòng Thử nghiệm (Feature Lab) chọn học phím vô lăng nhé!"
            }
        ),
        FeatureEntry(
            keywords = listOf("vien led", "led 4 canh", "song nhac", "equalizer", "cuc quang", "song lua", "do sang led"),
            questionHints = listOf("chinh", "o dau", "lam sao", "cach", "co the", "duoc khong", "dc khong", "lag", "nang", "do sang"),
            answerProvider = { _, prefs, _ ->
                val status = if (prefs.edgeLedEnabled) "đang bật" else "đang tắt"
                "App có 6 hiệu ứng LED 4 cạnh ($status): Viền RGB, Cột sóng Equalizer 96 cột tối ưu Shader, Sóng lụa 7 màu, Cực quang Maybach, Tia sao chổi và Theo vòng tua máy. Vào Cài đặt, mục Hiển thị và LED 4 cạnh để chỉnh riêng độ sáng từng hiệu ứng tới 300% và xem trước trực tiếp!"
            }
        ),
        FeatureEntry(
            keywords = listOf("dong han app", "buoc dung", "force stop", "chia doi man hinh", "tat app"),
            questionHints = listOf("co the", "duoc khong", "dc khong", "lam sao", "cach", "chuc nang"),
            answerProvider = { _, _, accOk ->
                if (accOk) {
                    "Có nhé! Quyền Trợ năng đang bật nên em có thể đóng hẳn ứng dụng, về trang chủ, quay lại, chia đôi màn hình và bấm nút trên màn hình giúp ông chủ bằng giọng nói."
                } else {
                    "Có nhé! Nhưng cần bật quyền Trợ năng OXPRO cho Fadil-HUD-DNT trong Cài đặt trước thì em mới đóng hẳn ứng dụng, chia đôi màn hình và bấm nút thay tay được."
                }
            }
        ),
        FeatureEntry(
            keywords = listOf("xem truoc cai dat", "live preview", "khong luu"),
            questionHints = listOf("co", "khong", "duoc", "cach", "lam sao", "o dau"),
            answerProvider = { _, _, _ ->
                "Có ạ! Trong Cài đặt, mọi thay đổi về kiểu HUD, cỡ khung, cỡ chữ, độ rõ, chế độ và độ sáng LED 4 cạnh đều hiện trực tiếp ngay lúc chỉnh. Bấm Lưu và Áp dụng để giữ lại, còn thoát mà không lưu thì tự về đúng như cũ!"
            }
        ),
        FeatureEntry(
            keywords = listOf("tu cap nhat", "cap nhat app", "phien ban may", "phien ban nao"),
            questionHints = listOf("co", "khong", "duoc", "dang dung", "hien tai", "o dau", "cach"),
            answerProvider = { _, _, _ ->
                "App đang ở phiên bản v${BuildConfig.VERSION_NAME} và có sẵn tính năng tự kiểm tra, tải và cài đặt bản cập nhật mới ngay trong mục Cài đặt."
            }
        ),
        FeatureEntry(
            keywords = listOf("che do yen tinh", "be dang ngu", "im lang"),
            questionHints = listOf("co", "khong", "duoc", "cach", "bat", "lam sao"),
            answerProvider = { _, _, _ ->
                "Có ạ! Ông chủ chỉ cần nói bé đang ngủ hoặc bật chế độ yên tĩnh là em im các nhắc vặt 60 phút nhưng vẫn giữ cảnh báo đỏ nguy hiểm. Nói tắt yên tĩnh để bật lại bình thường."
            }
        ),
        FeatureEntry(
            keywords = listOf("guong chieu hau", "obd", "nhiet do nuoc", "ac quy", "bao duong", "dang kiem", "cam bien", "thong so", "canbus", "quet canbus"),
            questionHints = listOf("canh bao", "nhac", "chuc nang", "tinh nang", "co the", "duoc khong", "giai thich", "huong dan", "o dau"),
            answerProvider = { _, _, _ ->
                "App theo dõi 27 cảm biến OBD2 cập nhật số sống từng giây với 4 đồng hồ tròn lớn (nước mát, điện áp chuẩn RVC, dầu máy/CVT, mức xăng kèm km còn lại), 16 ô ưu tiên thông số quan trọng lên trên, tự đọc báo cáo thông số lúc khởi động, tích hợp Canbus OXPRO GM-RZ-09 đọc điện áp thật CAN 203, đèn pha thật MAIN 4 (nhắc bật đèn buổi tối & nhắc quên tắt đèn khi tắt máy chính xác), cửa xe, kèm trình Quét từng bước và Đọc bảng mã gốc com.syu.canbus ngay ở Tab 1 Kết nối!"
            }
        )
    )

    private val generalCapabilityTriggers = listOf(
        "em lam duoc gi", "may lam duoc gi", "ban lam duoc gi", "app lam duoc gi",
        "co nhung chuc nang gi", "co chuc nang gi", "co tinh nang gi",
        "hoi duoc gi", "hoi nhung gi", "lenh giong noi", "huong dan giong noi",
        "noi duoc cau gi", "tro ly lam duoc gi"
    )

    private fun isQuestionAboutFeature(norm: String, hints: List<String>): Boolean {
        return norm.contains("?") ||
            norm.contains("co the") ||
            norm.contains("duoc khong") ||
            norm.contains("dc khong") ||
            norm.contains("duoc k") ||
            norm.contains("dc k") ||
            norm.contains("co khong") ||
            norm.contains("co chuc nang") ||
            norm.contains("co tinh nang") ||
            norm.contains("lam sao") ||
            norm.contains("nhu the nao") ||
            norm.contains("cach bat") ||
            norm.contains("o dau") ||
            norm.contains("huong dan") ||
            (hints.any { norm.contains(it) } && (norm.contains("co ") || norm.contains("khong") || norm.contains(" k")))
    }

    /**
     * Trả lời tức thì (0 token, offline) các câu hỏi về khả năng/chức năng của app Fadil-HUD-DNT.
     */
    fun tryAnswerLocally(context: Context, rawLower: String): String? {
        val norm = CarAppLauncher.foldVietnamese(rawLower)
            .replace(Regex("""[^\p{L}\p{N}\s?]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (norm.length < 4) return null

        val prefs = PrefsManager(context)
        val accOk = OxproAccessibilityService.isConnected

        if (generalCapabilityTriggers.any { norm.contains(it) }) {
            val skipState = if (prefs.autoSkipYouTubeAdsEnabled && accOk) "đang bật" else "cần bật Trợ năng/công tắc trong Cài đặt"
            return "App Fadil-HUD-DNT v${BuildConfig.VERSION_NAME} làm được 5 nhóm chính: " +
                "Một, đọc thông số OBD2 và cảnh báo an toàn (nhiệt độ nước, ắc quy, quá tốc độ, bảo dưỡng, đăng kiểm). " +
                "Hai, phát nhạc nền ẩn kiểu Kiki từ Zing MP3 và điều khiển đầu OXPRO bằng giọng nói. " +
                "Ba, tự động bỏ qua quảng cáo YouTube ($skipState), đóng hẳn ứng dụng và chia đôi màn hình qua Trợ năng. " +
                "Bốn, hiển thị HUD nổi và 6 hiệu ứng LED 4 cạnh theo nhạc (chỉnh độ sáng riêng tới 300%, xem trước trực tiếp trong Cài đặt). " +
                "Năm, tiện ích chống quên, bấm giờ gửi xe, tìm cây xăng/gara, gửi vị trí cứu hộ và chế độ yên tĩnh khi chở bé ngủ!"
        }

        for (entry in entries) {
            if (entry.keywords.any { norm.contains(it) } && isQuestionAboutFeature(norm, entry.questionHints)) {
                return entry.answerProvider(context, prefs, accOk)
            }
        }
        return null
    }

    private val capabilityTopicKeywords = listOf(
        "chuc nang", "tinh nang", "lam duoc gi", "cai dat", "tro nang", "accessibility",
        "quang cao", "skip ad", "bo qua", "zing", "mp3", "led", "equalizer", "cuc quang",
        "song lua", "vo lang", "hud", "widget", "obd", "cap nhat", "phien ban", "yen tinh",
        "chia doi", "dong han", "force stop", "cam 360", "cam360"
    )

    fun isAppCapabilityQuestion(rawSpoken: String): Boolean {
        val norm = CarAppLauncher.foldVietnamese(rawSpoken.lowercase(java.util.Locale("vi", "VN")))
        return capabilityTopicKeywords.any { norm.contains(it) }
    }

    /**
     * Bản tóm tắt nhỏ gọn chỉ đính kèm vào System Prompt khi người dùng hỏi liên quan tới tính năng/cài đặt app.
     */
    fun buildCompactPromptBlock(context: Context, prefs: PrefsManager): String {
        val accState = if (OxproAccessibilityService.isConnected) "ĐÃ BẬT" else "CHƯA BẬT"
        val skipState = when {
            prefs.autoSkipYouTubeAdsEnabled && OxproAccessibilityService.isConnected -> "ĐANG BẬT & HOẠT ĐỘNG"
            !prefs.autoSkipYouTubeAdsEnabled -> "ĐANG TẮT (bật trong Cài đặt)"
            else -> "CẦN BẬT TRỢ NĂNG OXPRO"
        }
        val ledState = if (prefs.edgeLedEnabled) "BẬT" else "TẮT"
        val pttState = if (prefs.steeringWheelPttOnlyEnabled) "Chỉ nút vô-lăng" else "Rảnh tay + Vô-lăng"

        return "Thông tin tính năng có sẵn trên Fadil-HUD-DNT v${BuildConfig.VERSION_NAME}: " +
            "Bỏ qua quảng cáo YouTube tự động ($skipState); " +
            "Trợ năng OXPRO ($accState: đóng hẳn app, chia đôi màn hình, Home/Back/Đa nhiệm, bấm nút trên màn hình); " +
            "Phát nhạc nền ẩn Zing MP3/Audio-Only kiểu Kiki; " +
            "Nút mic vô-lăng ($pttState, bấm lại nghe lại từ đầu không tắt); " +
            "HUD nổi & 6 hiệu ứng LED 4 cạnh ($ledState, chỉnh độ sáng riêng tới 300%, xem trước trực tiếp trong Cài đặt); " +
            "OBD2 27 cảm biến cập nhật từng giây (4 đồng hồ tròn lớn + 16 ô ưu tiên thông số quan trọng + tự đọc thông số khởi động + 17 cảnh báo tự động + 10 cẩm nang chẩn đoán + Canbus OXPRO GM-RZ-09 đọc điện áp thật CAN 203, đèn pha thật MAIN 4 & cửa xe + quét từng bước & đọc bảng mã gốc ở Tab 1), nhắc bảo dưỡng/đăng kiểm, chế độ yên tĩnh 60 phút, tự cập nhật app. " +
            "Ngoài điều khiển xe, bạn vẫn thoải mái trò chuyện, kể chuyện ngắn/cười, làm thơ, đố vui và giải đáp mọi kiến thức."
    }
}
