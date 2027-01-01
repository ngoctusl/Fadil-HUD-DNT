package com.fadil.obdhud.assistant

import com.fadil.obdhud.BuildConfig
import com.fadil.obdhud.updater.AppUpdater
import com.fadil.obdhud.updater.UpdatePhase
import java.io.File

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.KeyEvent
import com.fadil.obdhud.data.DateReminderHelper
import com.fadil.obdhud.data.DriveMood
import com.fadil.obdhud.data.EdgeLedMode
import com.fadil.obdhud.data.CarKnowledgeRepository
import com.fadil.obdhud.data.FuelLedgerRepository
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.diagnostics.RuntimeHealthMonitor
import com.fadil.obdhud.service.ObdForegroundService
import com.fadil.obdhud.alert.TtsAlertEngine
import com.fadil.obdhud.obd.FytSyuCanbusBridge
import com.fadil.obdhud.service.OxproAccessibilityService
import com.fadil.obdhud.service.OxproNotificationListenerService
import com.fadil.obdhud.data.SharedHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Calendar
import java.util.Locale
import org.json.JSONObject

/**
 * Tầng 1 của Trợ lý Co-Pilot:
 * - Xử lý tức thì (<0.1s) các lệnh điều khiển kiểu Kiki: mở Zing MP3, YouTube, Vietmap Live,
 *   Google Maps, chuyển bài, tăng/giảm âm lượng, hỏi tình trạng xe offline, bật/tắt đèn viền LED.
 * - Đồng thời bắt & thực thi các thẻ lệnh [CMD:TYPE:ARG] do Gemini Pro trả về trong lúc tâm sự.
 */
object LocalVoiceCommandRouter {

    data class CommandResult(
        val handled: Boolean,
        val spokenReply: String = "",
        val shouldAutoMinimize: Boolean = false
    )

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val CMD_REGEX = Regex("\\[CMD[\\s:_]+([A-Za-z0-9_]+)(?:\\s*:\\s*([^\\]]*))?\\]", RegexOption.IGNORE_CASE)
    private val REGEX_DUCK_PCT = Regex("""(?<!\d)(\d{1,3})\s*(%|phần trăm)?(?![\p{L}\p{N}])""")
    private val REGEX_SPLIT_TWO = Regex("""(?i)(?:chia đôi|chia màn hình|mở song song)\s+(.+?)\s+(?:và|với|cùng)\s+(.+)""")
    private val REGEX_SPLIT_APP1_CLEAN = Regex("""(?i)(?<![\p{L}\p{N}])(?:màn hình|ứng dụng|app)(?![\p{L}\p{N}])""")
    private val REGEX_STOP_REMINDER_PREFIX_1 = Regex("^(anh|em|mình|tôi|chú|bác|bạn|nhớ|giúp|hộ|với)\\s+", RegexOption.IGNORE_CASE)
    private val REGEX_STOP_REMINDER_PREFIX_2 = Regex("^(anh|em|mình|tôi|nhớ)\\s+", RegexOption.IGNORE_CASE)
    private val REGEX_SPLIT_APP2_CLEAN = Regex("""(?i)(?<![\p{L}\p{N}])(?:ứng dụng|app|nhé|nha|ạ|giúp anh|giúp em)(?![\p{L}\p{N}])""")
    private val REGEX_NUM_2_3 = Regex("""\d{2,3}""")
    private val REGEX_NUM_1_3 = Regex("""\d{1,3}""")
    private val REGEX_TIME_DURATION = Regex("""(\d+)\s*(giờ|tiếng|phút|giây)""")
    private val REGEX_MD_CHARS = Regex("[*#`_]")
    private val REGEX_WHITESPACE = Regex("""\s+""")
    private val REGEX_CONTROL_CHARS = Regex("""[\p{Cc}\p{Cf}]+""")
    private val REGEX_VOICE_FUEL_VND = Regex("""(\d+(?:[.,]\d+)?)\s*(nghìn|ngàn|k|trăm|triệu)""")
    private val REGEX_VOICE_FUEL_LITER = Regex("""(\d+(?:[.,]\d+)?)\s*(lít|lit)""")
    private val REGEX_VOICE_DATE = Regex("""(\d{1,2})[/\-.](\d{1,2})[/\-.](\d{2,4})""")
    private val REGEX_MUSIC_VERB_STRIP = Regex("""(?i)(?<![\p{L}\p{N}])(bằng|trên|qua|mở|bật)\s*(zing\s*mp3|zingmp3|zing|youtube|spotify)?(?![\p{L}\p{N}])""")
    private val REGEX_MUSIC_APP_STRIP = Regex("""(?i)(?<![\p{L}\p{N}])((?:zing|zinh|zin|dinh|rinh|jing|ring)\s*(?:em\s*)?(?:m\s*p\s*ba|mp3|mờ\s*pê\s*ba|em\s*pê\s*ba|pê\s*ba|bê\s*ba)?|em\s*m\s*p\s*ba|m\s*p\s*ba|em\s*p\s*ba|mờ\s*p\s*ba|mờ\s*pê\s*ba|em\s*pê\s*ba|pê\s*ba|bê\s*ba|mp3|ở\s*chế\s*độ\s*nền|chế\s*độ\s*nền|chạy\s*ẩn\s*dưới\s*nền|chạy\s*dưới\s*nền|ở\s*dưới\s*nền|dưới\s*nền|chạy\s*nền|chạy\s*ẩn|phát\s*nền|nhạc\s*nền|ở\s*nền|bây\s*giờ|một\s*bài\s*hát|một\s*bài|một\s*bản\s*nhạc)(?![\p{L}\p{N}])""")
    private val REGEX_YT_VIDEO_ID = Regex("\"videoId\":\"([A-Za-z0-9_-]{11})\"")
    private val REGEX_ASR_VOL_TYPO = Regex("(?i)\\b(?:tâm lượng|ầm lượng|âm lương|âm lượn|âm nượng|âm lường|ấm lượng)\\b")
    private val REGEX_ASR_BRIGHT_TYPO = Regex("(?i)\\bđộ sang\\b")
    // v3.55.33: Tách vế sửa sai khi người dùng nói nhầm rồi tự đính chính ngay trong câu ("mở youtube à nhầm mở zing mp3")
    private val REGEX_SELF_CORRECTION = Regex("(?i)^(.+?)\\b(?:à\\s+nhầm|nhầm\\s+rồi|thôi\\s+nhầm|ủa\\s+lộn|à\\s+lộn|lộn\\s+rồi|không\\s+phải|ý\\s+(?:anh|em|tôi|mình|bác|chú|bà|ông)\\s+là)\\b[\\s,.:;-]+(.+)$")

    // v3.55.23: Chuẩn hóa các lỗi nghe nhầm kinh điển của ASR offline trong cabin ồn trước khi khớp lệnh local/music-gate
    private val ASR_TYPO_RULES: List<Pair<Regex, String>> = listOf(
        Regex("(?i)\\b(?:màn hình|màn)\\s+(?:tính|kính|trình|chích|chỉnh|chín|tỉnh)\\b") to "màn hình chính",
        Regex("(?i)\\b(?:về|ra)\\s+trang\\s+(?:chú|chữ|chử|trủ)\\b") to "về trang chủ",
        Regex("(?i)\\b(?:về|ra|bấm|ấn)\\s+hôm\\b") to "về home",
        Regex("(?i)\\b(?:du|iu|giu|diu|nhu|dư|ju)\\s*t[úuủũụ]p\\b") to "youtube",
        Regex("(?i)\\b(?:việt|vịt|diệt)\\s*(?:mép|mát|mác|máp|mếp)\\b") to "vietmap",
        Regex("(?i)\\bnùi\\s+lại\\b") to "lùi lại",
        Regex("(?i)\\bdề\\s+(?:màn hình chính|trang chủ|home|hôm)\\b") to "về màn hình chính",
        Regex("(?i)\\b(?:mở|bật)\\s+(?:cái\\s+)?đài\\b") to "bật nhạc",
        Regex("(?i)\\b(?:mở|bật)\\s+(?:cái\\s+)?(?:ti\\s*vi|tivi)\\b") to "mở youtube",
        Regex("(?i)\\b(?:cho\\s+)?lớn\\s+tiếng(?:\\s+lên)?\\b") to "tăng âm lượng",
        Regex("(?i)\\b(?:cho\\s+)?nhỏ\\s+tiếng(?:\\s+lại|\\s+xuống)?\\b") to "giảm âm lượng",
        Regex("(?i)\\b(?:rinh|dinh|ginh|ring|xinh|rính)\\s*(?:m\\s*p\\s*3|mp3)\\b") to "zing mp3",
        Regex("(?i)\\b(?:căm|kem|cam)\\s*(?:360|ba\\s*trăm\\s*sáu(?:\\s*mươi)?|ba\\s*sáu(?:\\s*mươi)?)\\b") to "cam 360",
        Regex("(?i)\\b(?:đối|đội)\\s+bài\\b") to "đổi bài",
        Regex("(?i)\\bqua\\s+vài\\b") to "qua bài",
        Regex("(?i)\\bchuyển\\s+vài\\b") to "chuyển bài",
        Regex("(?i)\\bcái\\s+xăng\\b") to "cây xăng",
        // v3.55.32: Khôi phục lỗi ASR khi mic kém / rè / gió cửa / mưa to / giọng ốm khản / Bắc-Nam
        Regex("(?i)\\b(?:bàn|bạn)\\s+đồ\\b") to "bản đồ",
        Regex("(?i)\\bmờ\\s+bản\\s+đồ\\b") to "mở bản đồ",
        Regex("(?i)\\b(mở|bật|phát|tắt|dừng)\\s+nhạt\\b") to "$1 nhạc",
        Regex("(?i)\\b(?:tất|tắc)\\s+nhạc\\b") to "tắt nhạc",
        Regex("(?i)\\b(?:mờ|bất)\\s+nhạc\\b") to "mở nhạc",
        Regex("(?i)\\b(?:dảm|rảm)\\s+âm\\s+lượng\\b") to "giảm âm lượng",
        Regex("(?i)\\bvặn\\s+(?:to|lớn)\\s+(?:loa|tiếng)(?:\\s+lên)?\\b") to "tăng âm lượng",
        Regex("(?i)\\bvặn\\s+nhỏ\\s+(?:loa|tiếng)(?:\\s+lại|\\s+xuống)?\\b") to "giảm âm lượng",
        Regex("(?i)\\b(?:chí|trỉ)\\s+đường\\b") to "chỉ đường",
        Regex("(?i)\\b(?:dẩn|giẫn)\\s+đường\\b") to "dẫn đường",
        Regex("(?i)\\b(nhiệt\\s+độ|kiểm\\s+tra|xem)\\s+nước\\s+mắt\\b") to "$1 nước mát",
        Regex("(?i)\\b(?:ác\\s+quy|ắc\\s+qui)\\b") to "ắc quy",
        Regex("(?i)\\bđiện\\s+ấp\\b") to "điện áp",
        Regex("(?i)\\b(?:cây\\s+sang|cấy\\s+xăng)\\b") to "cây xăng",
        Regex("(?i)\\bđổ\\s+sang\\b") to "đổ xăng",
        Regex("(?i)\\b(?:qua\\s+bày|nếch\\s+bài|nét\\s+bài)\\b") to "qua bài",
        Regex("(?i)\\bđổi\\s+bày\\b") to "đổi bài",
        Regex("(?i)\\bchuyển\\s+bày\\b") to "chuyển bài",
        Regex("(?i)\\btạm\\s+(?:rừng|dưng)\\b") to "tạm dừng",
        Regex("(?i)\\b(?:gợi|cọi)\\s+điện\\b") to "gọi điện",
        Regex("(?i)\\bbề\\s+màn\\s+hình\\s+chính\\b") to "về màn hình chính",
        Regex("(?i)\\bmàn\\s+hình\\s+dính\\b") to "màn hình chính",
        // v3.55.33: Nói ngọng Bắc/Nam (n/l, s/x, ch/tr, v/d/gi), gọi sai tên app, và nói thiếu cộc lốc
        Regex("(?i)\\bnên\\s+nhạc\\b") to "mở nhạc",
        Regex("(?i)\\bnùi\\s+bài\\b") to "lùi bài",
        Regex("(?i)\\bnớn\\s+tiếng\\b") to "tăng âm lượng",
        Regex("(?i)\\bbản\\s+nồ\\b") to "bản đồ",
        Regex("(?i)\\bmở\\s+nạc\\b") to "mở nhạc",
        Regex("(?i)\\bcây\\s+săng\\b") to "cây xăng",
        Regex("(?i)\\bđổ\\s+săng\\b") to "đổ xăng",
        Regex("(?i)\\bsăng\\s+còn\\b") to "xăng còn",
        Regex("(?i)\\bhết\\s+săng\\b") to "hết xăng",
        Regex("(?i)\\btruyển\\s+bài\\b") to "chuyển bài",
        Regex("(?i)\\btrang\\s+trủ\\b") to "trang chủ",
        Regex("(?i)\\bdô\\s+youtube\\b") to "mở youtube",
        Regex("(?i)\\bdô\\s+zing\\b") to "mở zing",
        Regex("(?i)\\bdề\\s+nhà\\b") to "về nhà",
        Regex("(?i)\\bdặn\\s+(?:nhỏ|nhỏ\\s+loa|nhỏ\\s+tiếng)(?:\\s+(?:loa|tiếng))?(?:\\s+(?:lại|xuống))?\\b") to "giảm âm lượng",
        Regex("(?i)\\bdặn\\s+(?:to|lớn)(?:\\s+(?:loa|tiếng))?(?:\\s+lên)?\\b") to "tăng âm lượng",
        Regex("(?i)\\bmở\\s+(?:rinh|dờ\\s*inh)\\b") to "mở zing mp3",
        Regex("(?i)\\b(?:gúc\\s*gồ|gu\\s*gồ)\\s*(?:mép|map|máp)\\b") to "google maps",
        Regex("(?i)\\b(?:(?:camera|cam)\\s+xung\\s+quanh|cam\\s+lùi)\\b") to "cam 360",
        Regex("(?i)\\bbài\\s+sau\\b") to "bài tiếp theo",
        Regex("(?i)(?<!zoom\\s)(?<!phóng\\s)\\bto\\s+lên\\b") to "tăng âm lượng",
        Regex("(?i)(?<!zoom\\s)(?<!thu\\s)\\bnhỏ\\s+(?:lại|xuống)\\b") to "giảm âm lượng"
    )

    fun normalizeVietnameseAsrTypos(raw: String): String {
        var out = raw
            .replace(REGEX_CONTROL_CHARS, " ")
            .replace(REGEX_WHITESPACE, " ")
            .trim()
            .take(320)
        if (out.isEmpty()) return ""
        val corrMatch = REGEX_SELF_CORRECTION.find(out)
        if (corrMatch != null) {
            val prevPart = corrMatch.groupValues[1].trim().lowercase(Locale("vi", "VN"))
            val correctedPart = corrMatch.groupValues[2].trim()
            if (correctedPart.length >= 4) {
                val corrLow = correctedPart.lowercase(Locale("vi", "VN"))
                out = if ((prevPart.contains("chỉ đường") || prevPart.contains("dẫn đường")) &&
                    !corrLow.contains("chỉ đường") && !corrLow.contains("dẫn đường") &&
                    (corrLow.startsWith("về ") || corrLow.startsWith("đến ") || corrLow.startsWith("tới ") || corrLow.startsWith("ra "))
                ) {
                    "chỉ đường $correctedPart"
                } else {
                    correctedPart
                }
            }
        }
        out = out
            .replace(REGEX_ASR_VOL_TYPO, "âm lượng")
            .replace(REGEX_ASR_BRIGHT_TYPO, "độ sáng")
        for ((regex, replacement) in ASR_TYPO_RULES) {
            out = out.replace(regex, replacement)
        }
        return out
    }
    private val REGEX_COMPOUND_SPLIT = Regex(
        """(?i)(?:\s+(?:và|rồi|sau\s+đó|xong\s+rồi|xong|tiếp\s+theo|đồng\s+thời|kèm(?:\s+theo)?)\s+|[,;]\s+)(?=(?:mở|bật|phát|đóng|tắt|thoát|dừng|tạm\s+dừng|tiếp\s+tục|tìm|chỉ\s+đường|dẫn\s+đường|nhắc|gọi|tăng|giảm|chỉnh|đặt|vặn|hạ|cho\s+to|cho\s+nhỏ|trở\s+về|về\s+màn|về\s+trang|về\s+home|ra\s+màn|ra\s+trang|quay\s+lại|lùi\s+lại|dọn|xóa|giải\s+phóng|chuyển|đổi|qua\s+bài|lùi\s+bài|chụp|chia\s+đôi|bấm|nhấn|kéo|cuộn|vuốt|kiểm\s+tra|xem)\b)"""
    )
    private val REGEX_NON_LETTER_SPACE = Regex("""[^\p{L}\s]""")
    private val REGEX_QUERY_LEAD_STRIP = Regex("(?i)^(?:nhưng mà|nhưng|vấn đề là|bây giờ|anh muốn em|em ơi|trợ lý ơi|cho anh|giúp anh|hãy|làm ơn)\\s+")
    private val REGEX_QUERY_TAIL_STRIP = Regex("(?i)\\s+(?:chứ không phải|không phải|thay vì|nhé|nha|đi|ạ|giúp anh|cho anh).*$")
    private val REGEX_YT_VIDEO_RENDERER = Regex("\"videoRenderer\"\\s*:\\s*\\{\\s*\"videoId\"\\s*:\\s*\"([a-zA-Z0-9_-]{11})\"")
    private val REGEX_YT_HEX_VIDEO_ID = Regex("""\\x22videoId\\x22:\\x22([a-zA-Z0-9_-]{11})\\x22""")
    private val prefixRegexCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()
    private val routerIoExecutor = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "Fadil-RouterIO").apply { isDaemon = true }
    }
    @Volatile
    private var activeMediaBrowser: MediaBrowser? = null
    @Volatile
    private var activeMediaController: MediaController? = null
    private val musicRequestGen = java.util.concurrent.atomic.AtomicLong(0L)

    fun tryHandleLocalCommand(
        context: Context,
        rawText: String,
        telemetry: TelemetryData? = null,
        onAsyncStatus: ((header: String, body: String, speakNow: Boolean) -> Unit)? = null
    ): CommandResult {
        val normalized = normalizeVietnameseAsrTypos(rawText)
        return try {
            val res = tryHandleLocalCommandInternal(context, rawText, telemetry, onAsyncStatus, allowCompoundSplit = true)
            if (res.handled) {
                val isFail = RuntimeHealthMonitor.isCommandFailureReply(res.spokenReply)
                RuntimeHealthMonitor.recordCommandVerification(
                    context = context,
                    rawCommand = rawText,
                    normalizedCommand = normalized,
                    success = !isFail,
                    detail = res.spokenReply.ifBlank { "(Phản hồi trống sau khi thực thi lệnh)" }
                )
            }
            res
        } catch (t: Throwable) {
            val errDetail = "${t.javaClass.simpleName}: ${t.message ?: "không rõ"}"
            RuntimeHealthMonitor.recordCommandVerification(
                context = context,
                rawCommand = rawText,
                normalizedCommand = normalized,
                success = false,
                detail = "Ngoại lệ khi thực thi lệnh: $errDetail"
            )
            CommandResult(
                handled = true,
                spokenReply = "Lệnh vừa rồi gặp trục trặc kỹ thuật, em đã ghi nhận và gửi báo lỗi về Gemini để sửa ạ."
            )
        }
    }

    private fun tryHandleLocalCommandInternal(
        context: Context,
        rawText: String,
        telemetry: TelemetryData? = null,
        onAsyncStatus: ((header: String, body: String, speakNow: Boolean) -> Unit)? = null,
        allowCompoundSplit: Boolean = true
    ): CommandResult {
        val text = normalizeVietnameseAsrTypos(rawText)
        val lower = text.lowercase(Locale("vi", "VN"))
        if (lower.isBlank()) return CommandResult(false)

        // 0A. Tách chuỗi nhiều lệnh liên tiếp (2-4 yêu cầu trong 1 câu: "trở về màn hình chính và đóng hết các ứng dụng không cần thiết rồi tăng âm lượng...")
        if (allowCompoundSplit) {
            val parts = REGEX_COMPOUND_SPLIT.split(text)
                .map { it.trim().trim(',', ';', '.') }
                .filter { it.length >= 3 }
                .take(4)
            if (parts.size >= 2) {
                val p1Low = parts[0].lowercase(Locale("vi", "VN"))
                val p1HasAction = listOf(
                    "đóng", "tắt", "thoát", "mở", "bật", "phát", "dừng", "tạm dừng", "tiếp tục",
                    "tìm", "chỉ đường", "dẫn đường", "tăng", "giảm", "chỉnh", "đặt", "vặn", "hạ", "nhắc", "gọi",
                    "trở về", "về màn", "về trang", "về home", "ra màn", "ra trang", "quay lại", "lùi lại",
                    "dọn", "xóa", "giải phóng", "chuyển", "đổi", "qua bài", "lùi bài",
                    "chụp", "chia đôi", "bấm", "nhấn", "kéo", "cuộn", "vuốt", "kiểm tra", "xem"
                ).any { p1Low.contains(it) }
                if (p1HasAction) {
                    val handledResults = mutableListOf<CommandResult>()
                    val isMainThread = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
                    for ((idx, part) in parts.withIndex()) {
                        if (idx > 0 && !isMainThread) {
                            runCatching { Thread.sleep(260L) }
                        }
                        val r = tryHandleLocalCommandInternal(context, part, telemetry, onAsyncStatus, allowCompoundSplit = false)
                        if (r.handled) {
                            handledResults.add(r)
                        }
                    }
                    if (handledResults.size >= 2) {
                        val combinedReply = handledResults.mapIndexedNotNull { idx, r ->
                            val clean = r.spokenReply.trim()
                            if (clean.isBlank()) null
                            else if (idx > 0) clean.replaceFirst(Regex("""(?i)^(?:dạ\s+)?(?:vâng\s+)?"""), "")
                            else clean
                        }.joinToString(" ")
                        return CommandResult(
                            handled = true,
                            spokenReply = combinedReply,
                            shouldAutoMinimize = handledResults.any { it.shouldAutoMinimize }
                        )
                    }
                }
            }
        }

        // 0B. Tùy chỉnh chế độ tự hạ nhỏ nhạc khi trợ lý trả lời (bằng giọng nói khi đang lái xe)
        val isDuckMusicContext = (
            (lower.contains("nhỏ nhạc") || lower.contains("hạ nhạc") || lower.contains("giảm nhạc")) &&
                (lower.contains("khi nói") || lower.contains("khi trả lời") || lower.contains("lúc nói") || lower.contains("lúc trả lời"))
            ) || listOf(
                "tắt hạ nhỏ nhạc", "tắt nhỏ nhạc khi", "không nhỏ nhạc khi", "đừng nhỏ nhạc khi",
                "bật hạ nhỏ nhạc", "bật nhỏ nhạc khi", "nhỏ nhạc khi nói", "hạ nhỏ nhạc khi nói"
            ).any { lower.contains(it) }
        if (isDuckMusicContext) {
            val prefs = PrefsManager(context)
            val pctMatch = REGEX_DUCK_PCT.find(lower)
            val turnOff = listOf("tắt", "không", "đừng", "giữ nguyên", "bỏ").any { lower.contains(it) } && pctMatch == null
            return when {
                turnOff -> {
                    prefs.ttsDuckMusicEnabled = false
                    CommandResult(true, "Dạ em đã tắt tự hạ nhỏ nhạc khi trả lời, nhạc sẽ giữ nguyên âm lượng ạ.", shouldAutoMinimize = true)
                }
                pctMatch != null -> {
                    val pct = (pctMatch.groupValues[1].toIntOrNull() ?: 30).coerceIn(0, 100)
                    prefs.ttsDuckMusicEnabled = pct < 100
                    prefs.ttsDuckMusicPercent = pct
                    val msg = when {
                        pct == 0 -> "Dạ em đã chỉnh khi trả lời sẽ tạm dừng hẳn nhạc (0 phần trăm) ạ."
                        pct >= 100 -> "Dạ em đã chỉnh giữ nguyên âm lượng nhạc 100 phần trăm khi trả lời ạ."
                        else -> "Dạ em đã chỉnh khi trả lời sẽ hạ nhạc xuống còn $pct phần trăm ạ."
                    }
                    CommandResult(true, msg, shouldAutoMinimize = true)
                }
                else -> {
                    prefs.ttsDuckMusicEnabled = true
                    CommandResult(true, "Dạ em đã bật tự hạ nhỏ nhạc xuống còn ${prefs.ttsDuckMusicPercent} phần trăm khi trả lời ạ.", shouldAutoMinimize = true)
                }
            }
        }

        // 1. Hỏi & điều khiển âm lượng thông minh (hiểu số nói tiếng Việt, nấc, mức cụ thể, %, báo đúng mức hiện tại)
        val mentionsVolume = lower.contains("âm lượng") || lower.contains("volume") || lower.contains("tiếng loa")
        if (mentionsVolume && listOf("bao nhiêu", "mức mấy", "mấy phần trăm", "đang ở mức", "hiện tại", "đang mấy").any { lower.contains(it) } &&
            !listOf("tăng", "giảm", "chỉnh", "đặt", "vặn", "lên", "xuống").any { lower.contains(it) }) {
            return CommandResult(true, getCurrentVolumeStatusReply(context), shouldAutoMinimize = false)
        }
        if (mentionsVolume && listOf("tối đa", "hết cỡ", "max").any { lower.contains(it) }) {
            val res = OxproSystemController.setMediaVolumePercent(context, 100)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = true)
        }
        val hasVolRaise = (mentionsVolume && listOf("tăng", "lên", "to hơn", "vặn to").any { lower.contains(it) } && !listOf("giảm", "xuống", "hạ", "nhỏ").any { lower.contains(it) }) ||
            lower.contains("vặn to") || lower.contains("bật to") || lower.contains("mở to nhạc") || lower.contains("to tiếng") || lower == "to lên" || lower == "mở to"
        val hasVolLower = (mentionsVolume && listOf("giảm", "hạ", "xuống", "nhỏ bớt", "nhỏ đi").any { lower.contains(it) }) ||
            lower.contains("vặn nhỏ") || lower.contains("nhỏ tiếng") || lower.contains("giảm nhỏ") || lower.contains("nhỏ nhạc") || lower == "nhỏ lại" || lower == "nhỏ xuống"
        when {
            hasVolRaise -> {
                val reply = applySmartVolumeChange(context, lower, isRaise = true)
                return CommandResult(true, reply, shouldAutoMinimize = true)
            }
            hasVolLower -> {
                val reply = applySmartVolumeChange(context, lower, isRaise = false)
                return CommandResult(true, reply, shouldAutoMinimize = true)
            }
            lower.contains("tắt tiếng") || lower.contains("tắt âm") || lower == "im lặng" || lower == "im đi" -> {
                OxproSystemController.setMediaMute(context, true)
                return CommandResult(true, "", shouldAutoMinimize = true)
            }
            mentionsVolume && !lower.contains("tự động") && !lower.contains("theo tốc độ") && !lower.contains("khi trả lời") -> {
                val targetNum = parseSpokenInt(lower)
                if (targetNum != null && targetNum in 0..100) {
                    val isPercent = lower.contains("%") || lower.contains("phần trăm")
                    val reply = if (isPercent) {
                        val res = OxproSystemController.setMediaVolumePercent(context, targetNum)
                        res.spokenReply
                    } else {
                        val mcuTarget = targetNum.coerceIn(0, 36)
                        if (!FytSyuCanbusBridge.isConnected) runCatching { FytSyuCanbusBridge.connect(context) }
                        val ipcOk = FytSyuCanbusBridge.setMcuVolumeIpc(mcuTarget)
                        val acc = OxproAccessibilityService.instance
                        val mcuBefore = FytSyuCanbusBridge.liveMcuVolume ?: acc?.readStatusBarVolume()
                        val (newCur, maxVol) = setExactMusicVolumeLevel(context, targetNum)
                        for (act in listOf("com.syu.ms.volume", "com.fyt.volume", "com.ts.MainUI.VOLUME")) {
                            runCatching { context.sendBroadcast(Intent(act).putExtra("volume", mcuTarget)) }
                        }
                        if (ipcOk) {
                            "Dạ em đã chỉnh thẳng âm lượng loa MCU đầu OXPRO về mức $mcuTarget trên 36 ạ."
                        } else {
                            val touched = acc?.setMcuVolumeViaStatusBar(targetLevel = mcuTarget, isRaise = mcuTarget >= (mcuBefore ?: 12), steps = 2) == true
                            if (touched) {
                                "Dạ em đang kéo thanh âm lượng đầu OXPRO về mức $mcuTarget ạ."
                            } else {
                                "Dạ em đã chỉnh âm lượng về mức $newCur trên $maxVol ạ."
                            }
                        }
                    }
                    return CommandResult(true, reply, shouldAutoMinimize = true)
                }
            }
        }

        // 1B. Hỏi độ sáng màn hình & trạng thái mạng Wi-Fi/4G tức thì (0ms, không bị đẩy sang Tra cứu tin tức)
        if (lower.contains("độ sáng") && listOf("bao nhiêu", "mức mấy", "hiện tại", "đang ở mức").any { lower.contains(it) } &&
            !listOf("tăng", "giảm", "chỉnh", "đặt", "lên", "xuống").any { lower.contains(it) }) {
            return CommandResult(true, getCurrentBrightnessStatusReply(context), shouldAutoMinimize = false)
        }
        if (lower.contains("bảo vệ mắt")) {
            val res = OxproSystemController.toggleEyeProtection(context)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = res.shouldAutoMinimize)
        }
        if (lower.contains("độ sáng")) {
            val isRelativeBrightnessCmd = (lower.contains("tăng") || lower.contains("giảm") || lower.contains("thêm") || lower.contains("bớt")) &&
                !listOf("lên mức", "xuống mức", "về mức", "thành", "đặt", "chỉnh").any { lower.contains(it) }
            if (!isRelativeBrightnessCmd) {
                val explicitPct = when {
                    lower.contains("một nửa") || lower.contains("nửa") || lower.contains("50%") -> 50
                    lower.contains("một phần tư") || lower.contains("25%") -> 25
                    lower.contains("ba phần tư") || lower.contains("75%") -> 75
                    lower.contains("tối đa") || lower.contains("hết cỡ") || lower.contains("cao nhất") -> 100
                    lower.contains("tối thiểu") || lower.contains("thấp nhất") -> 15
                    else -> parseSpokenInt(lower)?.coerceIn(5, 100)
                }
                if (explicitPct != null) {
                    val res = OxproSystemController.setScreenBrightnessPercent(context, explicitPct)
                    return CommandResult(true, res.spokenReply, shouldAutoMinimize = true)
                }
            }
        }
        if (listOf("có mạng không", "mạng có ổn không", "wifi có kết nối", "wi-fi có kết nối", "đang dùng mạng gì", "có internet không", "kiểm tra mạng").any { lower.contains(it) }) {
            return CommandResult(true, getCurrentNetworkStatusReply(context), shouldAutoMinimize = false)
        }
        if (listOf("góc đánh lái", "độ đánh lái", "góc vô lăng", "vô lăng đang", "bánh lái đang", "thẳng lái chưa", "trả thẳng lái").any { lower.contains(it) }) {
            val deg = telemetry?.steeringAngleDeg
            val src = telemetry?.steeringSource.orEmpty()
            val reply = when {
                deg == null ->
                    "Hiện xe đang đứng yên và hộp Canbus chưa gửi gói góc lái sang Android nên em chưa đọc được góc vô lăng lúc đỗ. Khi xe lăn bánh, em sẽ tự ước lượng độ đánh lái qua cảm biến đầu xe ạ!"
                kotlin.math.abs(deg) <= 8 ->
                    "Dạ vô lăng hiện đang giữ thẳng lái (khoảng 0 độ${if (src.isNotBlank()) ", nguồn $src" else ""}) ạ."
                deg < 0 ->
                    "Dạ vô lăng đang đánh sang trái khoảng ${kotlin.math.abs(deg)} độ${if (src.isNotBlank()) " (theo $src)" else ""} ạ."
                else ->
                    "Dạ vô lăng đang đánh sang phải khoảng $deg độ${if (src.isNotBlank()) " (theo $src)" else ""} ạ."
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        // 1C. Kiểm tra, tải & cài đặt bản cập nhật ứng dụng trực tiếp từ AppUpdater (tránh bị nhầm sang kiểm tra xe hoặc AI đoán mò)
        val isAppUpdateIntent = listOf(
            "phiên bản cập nhật", "bản cập nhật", "cập nhật ứng dụng", "cập nhật app", "cập nhật phần mềm",
            "cập nhật ngay", "nâng cấp ứng dụng", "nâng cấp app", "nâng cấp bản mới",
            "phiên bản mới", "bản mới nhất", "kiểm tra cập nhật", "tải bản mới",
            "cài bản mới", "cài đặt bản mới", "cài cập nhật", "cài đặt cập nhật", "tiến hành cài đặt",
            "đang dùng phiên bản", "phiên bản hiện tại", "bản hiện tại là"
        ).any { lower.contains(it) }
        if (isAppUpdateIntent) {
            val st = AppUpdater.state.value
            val curVer = BuildConfig.VERSION_NAME
            val wantsInstall = listOf(
                "cài đặt", "cài ngay", "cài bản", "cài luôn", "cài cập nhật", "cập nhật ngay", "nâng cấp"
            ).any { lower.contains(it) }

            // Kiểm tra ngay cả file APK đã tải sẵn trong máy (kể cả khi vừa khởi động lại app)
            val readyApk = AppUpdater.findNewestReadyApk(context)
            if (readyApk != null && wantsInstall) {
                val (apkFile, verRaw) = readyApk
                val ver = if (verRaw.startsWith("v", ignoreCase = true)) verRaw else "v$verRaw"
                val launched = AppUpdater.launchInstaller(context, apkFile)
                if (launched) {
                    OxproAccessibilityService.instance?.scheduleAutoConfirmAppUpdateInstall()
                    return CommandResult(
                        true,
                        "Dạ bản cập nhật $ver đã tải xong, em đang tiến hành cài đặt ngay cho anh ạ!",
                        shouldAutoMinimize = true
                    )
                }
                return CommandResult(
                    true,
                    "Dạ em vừa mở mục cấp quyền cài đặt nguồn ngoài cho bản $ver, anh bật cho phép một lần rồi nói cài đặt lại nhé!",
                    shouldAutoMinimize = true
                )
            }

            return when (st.phase) {
                UpdatePhase.DOWNLOADING -> {
                    val ver = st.release?.versionName?.let { "v$it" } ?: "mới"
                    CommandResult(
                        true,
                        "Dạ ứng dụng đang ở bản v$curVer và đang tải bản cập nhật $ver được ${st.progressPercent} phần trăm rồi ạ!",
                        shouldAutoMinimize = false
                    )
                }
                UpdatePhase.READY_TO_INSTALL -> {
                    val ver = st.release?.versionName?.let { "v$it" } ?: "mới"
                    val apkPath = st.apkFilePath
                    if (wantsInstall && !apkPath.isNullOrBlank()) {
                        val launched = AppUpdater.launchInstaller(context, File(apkPath))
                        if (launched) {
                            OxproAccessibilityService.instance?.scheduleAutoConfirmAppUpdateInstall()
                            CommandResult(true, "Dạ bản $ver đã tải xong, em đang tiến hành cài đặt ngay cho anh ạ!", shouldAutoMinimize = true)
                        } else {
                            CommandResult(true, "Dạ em vừa mở mục cấp quyền cài đặt cho bản $ver, anh bật cho phép một lần giúp em nhé!", shouldAutoMinimize = true)
                        }
                    } else {
                        CommandResult(
                            true,
                            "Dạ bản cập nhật $ver đã tải sẵn 100 phần trăm rồi ạ! Anh chỉ cần nói 'cài đặt bản cập nhật' để em tự cài ngay nhé.",
                            shouldAutoMinimize = false
                        )
                    }
                }
                UpdatePhase.AVAILABLE -> {
                    val ver = st.release?.versionName?.let { "v$it" } ?: "mới"
                    AppUpdater.startDownloadNow(context)
                    CommandResult(
                        true,
                        "Dạ hiện tại là bản v$curVer, đã có bản mới $ver! Em đang bắt đầu tải xuống ngay cho anh ạ.",
                        shouldAutoMinimize = false
                    )
                }
                else -> {
                    AppUpdater.checkForUpdates(context, manual = true)
                    val appCtxUpd = context.applicationContext
                    routerIoExecutor.execute {
                        repeat(10) {
                            runCatching { Thread.sleep(600L) }
                            val nowSt = AppUpdater.state.value
                            if (nowSt.phase != UpdatePhase.CHECKING && nowSt.phase != UpdatePhase.IDLE) {
                                val msg = when (nowSt.phase) {
                                    UpdatePhase.DOWNLOADING ->
                                        "Đã tìm thấy bản mới v${nowSt.release?.versionName ?: ""} và đang tải (${nowSt.progressPercent}%) ạ!"
                                    UpdatePhase.AVAILABLE -> {
                                        AppUpdater.startDownloadNow(appCtxUpd)
                                        "Đã có bản mới v${nowSt.release?.versionName ?: ""}, em đang tự tải xuống ngay ạ!"
                                    }
                                    UpdatePhase.READY_TO_INSTALL ->
                                        "Bản mới v${nowSt.release?.versionName ?: ""} đã tải sẵn 100%, anh chỉ cần nói 'cài đặt bản cập nhật' nhé!"
                                    UpdatePhase.UP_TO_DATE ->
                                        "Dạ bản v$curVer đang là phiên bản mới nhất trên GitHub rồi ạ."
                                    else ->
                                        nowSt.statusMessage.ifBlank { "Chưa kiểm tra được bản cập nhật lúc này ạ." }
                                }
                                onAsyncStatus?.invoke("🔄 Cập nhật ứng dụng", msg, true)
                                return@execute
                            }
                        }
                    }
                    CommandResult(
                        true,
                        "Dạ ứng dụng đang ở bản v$curVer, em đang kiểm tra bản cập nhật mới nhất trên GitHub cho anh nhé!",
                        shouldAutoMinimize = false
                    )
                }
            }
        }

        // 2. Điều khiển phát nhạc (Zing MP3 / YouTube / MediaSession — ưu tiên chạy nền trực tiếp)
        when {
            lower.contains("qua bài") || lower.contains("chuyển bài") || lower.contains("bài tiếp") ||
            lower.contains("bài khác") || lower.contains("đổi bài") || lower.contains("nhạc khác") ||
            lower.contains("đổi nhạc") || lower.contains("sang bài") || lower.contains("bài mới") ||
            lower.contains("next") -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
                return CommandResult(true, "Đã chuyển sang bài khác rồi ạ.", shouldAutoMinimize = true)
            }
            lower.contains("bài trước") || lower.contains("quay lại bài") || lower.contains("lùi bài") -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                return CommandResult(true, "Đã quay lại bài trước rồi ạ.", shouldAutoMinimize = true)
            }
            lower.contains("tạm dừng nhạc") || lower.contains("dừng nhạc") || lower.contains("tắt nhạc") -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
                return CommandResult(true, "Đã tạm dừng nhạc.", shouldAutoMinimize = true)
            }
            lower.contains("tiếp tục nhạc") || lower.contains("phát tiếp") || lower.contains("bật lại nhạc") -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
                return CommandResult(true, "Đã phát tiếp nhạc.", shouldAutoMinimize = true)
            }
        }

        // 2B. Tự phổ nhạc & ngân nga đúng cao độ – trường độ nốt nhạc (100% Offline AudioTrack)
        if (listOf("dừng ngân nga", "thôi đừng ngân", "thôi đừng hát", "tắt ngân nga", "đừng hát nữa").any { lower.contains(it) }) {
            FadilMelodyHumEngine.stop()
            return CommandResult(true, "Dạ em dừng ngân nga rồi ạ.", shouldAutoMinimize = true)
        }
        val wantsExternalMusicApp = lower.contains("zing") || lower.contains("youtube") || lower.contains("spotify") || lower.contains("mở bài") || lower.contains("bật bài")
        val isHumIntent = !wantsExternalMusicApp && listOf(
            "ngân nga", "tự phổ nhạc", "phổ nhạc", "hát ngân nga", "hát cho anh nghe", "hát cho chị nghe",
            "hát cho em nghe", "hát một đoạn", "hát một bài", "hát thử nghe", "hát nghe xem", "hát nghe đi",
            "hát đi", "hát xem", "em hát", "hát lên", "ngâm nga"
        ).any { lower.contains(it) }
        if (isHumIntent) {
            val customLyric = extractQuery(
                text,
                listOf(
                    "fadil ơi", "fadil", "em ơi", "tự phổ nhạc câu", "phổ nhạc câu", "tự phổ nhạc bài", "phổ nhạc bài",
                    "tự phổ nhạc", "phổ nhạc", "ngân nga câu", "ngân nga bài", "ngân nga bản", "ngân nga", "hát ngân nga",
                    "ngâm nga", "hát cho anh nghe", "hát cho chị nghe", "hát cho em nghe", "hát một đoạn", "hát một bài",
                    "hát thử nghe", "hát nghe xem", "hát nghe đi", "hát đi", "hát xem", "em hát", "hát lên", "nghe thử", "đi em", "nhé", "nha", "đi"
                )
            )
            val style = when {
                lower.contains("tây bắc") || lower.contains("ngũ cung") || lower.contains("sơn la") -> FadilMelodyHumEngine.HumStyle.TAY_BAC
                lower.contains("chill") || lower.contains("đêm") || lower.contains("buồn") || lower.contains("nhẹ nhàng") -> FadilMelodyHumEngine.HumStyle.CHILL_NIGHT
                lower.contains("vui") || lower.contains("sôi động") || lower.contains("đường thoáng") -> FadilMelodyHumEngine.HumStyle.HAPPY_CRUISE
                customLyric.length >= 6 && !listOf("bài gì", "gì đó", "một bài", "một đoạn").any { customLyric.lowercase().contains(it) } ->
                    FadilMelodyHumEngine.HumStyle.CUSTOM_TEXT
                else -> FadilMelodyHumEngine.HumStyle.TAY_BAC
            }
            FadilMelodyHumEngine.playComposedHum(
                context = context,
                style = style,
                customLyric = if (style == FadilMelodyHumEngine.HumStyle.CUSTOM_TEXT) customLyric else null,
                onStatus = { header, body -> onAsyncStatus?.invoke(header, body, false) }
            )
            return CommandResult(true, "", shouldAutoMinimize = false)
        }

        // 3 & 4. Mở bài hát / nhạc / video kiểu Kiki Auto (tự động phát ngay trên YouTube / ReVanced / Zing MP3 chạy ẩn / Spotify)
        // Không bắt nhầm lệnh ĐÓNG / TẮT ứng dụng nhạc (ví dụ "đóng youtube", "tắt zing mp3")!
        val isClosingMusicApp = listOf("đóng ", "tắt ", "thoát ", "tắt ứng dụng", "đóng ứng dụng", "thoát ứng dụng").any { lower.contains(it) } &&
            !listOf("mở ", "bật ", "phát ", "nghe ", "xem ").any { lower.contains(it) }
        val isVideoRequest = listOf(
            "mở video", "xem video", "bật video", "phát video", "cho xem video",
            "mở clip", "xem clip", "cho xem clip",
            "mở phim", "xem phim", "bật phim", "phát phim", "cho xem phim",
            "xem hài", "mở hài", "xem bóng đá", "xem hoạt hình", "mở hoạt hình",
            "xem tin tức", "xem thời sự", "xem mv", "mở mv", "video "
        ).any { lower.contains(it) }
        val isYouTubeIntent = !isClosingMusicApp && (
            isVideoRequest ||
            listOf("youtube", "du túp", "iu túp", "diu túp", "yu túp", "revanced", "smarttube").any { lower.contains(it) }
        )
        val isSpotifyIntent = !isClosingMusicApp && lower.contains("spotify")
        val isExplicitZingIntent = !isClosingMusicApp && listOf(
            "zing", "zinh", "mp3", "m p ba", "em m p ba", "em p ba", "mờ p ba", "mờ pê ba", "em pê ba", "pê ba", "bê ba", "mê ba", "dinh em", "rinh em",
            "nhạc dinh", "nhạc rinh", "nhạc zin", "nhạc ring", "nhạc jing",
            "dinh mp3", "rinh mp3", "zin mp3", "gin mp3",
            "trên dinh", "bằng dinh", "qua dinh", "mở dinh", "bật dinh",
            "trên rinh", "bằng rinh", "qua rinh", "mở rinh", "bật rinh",
            "trên zin", "bằng zin", "qua zin", "mở zin", "bật zin",
            "trên jing", "bằng jing", "mở jing", "trên ring", "bằng ring", "mở ring",
            "chạy ẩn", "chạy nền", "dưới nền", "chế độ nền", "nhạc nền", "phát nền", "mở nền", "bật nền", "nghe nền", "ở nền"
        ).any { lower.contains(it) }
        val hasMusicNoun = listOf("bài hát", "bài nhạc", "bản nhạc", "ca khúc", "nhạc", "một bài").any { lower.contains(it) }
        val hasAutoPickCue = listOf(
            "tự chọn", "do em chọn", "do em tự chọn", "em chọn", "chọn giúp", "chọn cho", "chọn đại",
            "phát đại", "mở đại", "bật đại", "bài gì hay", "nhạc gì hay", "bài nào hay", "nhạc nào hay",
            "bài gì cũng được", "nhạc gì cũng được", "tùy em", "tuỳ em", "ngẫu nhiên",
            "phù hợp bây giờ", "hợp bây giờ", "hợp lúc này", "theo hoàn cảnh", "cho đỡ buồn ngủ",
            "cho vui", "cho thư giãn", "cho dễ chịu", "chút nhạc nền", "rồi phát", "phát vào đi", "phát đi", "nghe thử"
        ).any { lower.contains(it) }
        val isAutoPickMusicIntent = !isClosingMusicApp && !isVideoRequest && hasMusicNoun && hasAutoPickCue &&
            !lower.contains("tắt ") && !lower.contains("khi nào") && !lower.contains("tại sao") && !lower.contains("sao chưa")

        if (isAutoPickMusicIntent) {
            val driver = PrefsManager(context).resolveActiveOwnerName(context)
            val cal = Calendar.getInstance()
            val hour = cal.get(Calendar.HOUR_OF_DAY)
            val isPoorWeather = OnlineQuickLookupEngine.getPoorVisibilityWeatherLabel() != null
            val (pickedLabel, pickedQuery) = when {
                listOf("buồn ngủ", "tỉnh táo", "sôi động", "remix", "mạnh", "bốc", "quẩy").any { lower.contains(it) } ->
                    "nhạc remix sôi động tỉnh táo" to "nhạc remix sôi động tỉnh táo lái xe"
                listOf("thiếu nhi", "cho bé", "trẻ con", "em bé").any { lower.contains(it) } ->
                    "nhạc thiếu nhi vui nhộn" to "nhạc thiếu nhi vui nhộn cho bé"
                listOf("ru ngủ", "dễ ngủ", "ngủ ngon").any { lower.contains(it) } ->
                    "nhạc ru ngủ êm dịu" to "nhạc ru ngủ êm dịu không lời"
                listOf("bolero", "trữ tình", "nhạc vàng", "nhạc xưa").any { lower.contains(it) } ->
                    "nhạc bolero trữ tình chọn lọc" to "nhạc bolero trữ tình chọn lọc"
                listOf("không lời", "piano", "guitar").any { lower.contains(it) } ->
                    "nhạc không lời nhẹ nhàng" to "nhạc không lời piano guitar nhẹ nhàng"
                listOf("buồn", "tâm trạng", "nhẹ nhàng", "êm dịu", "thư giãn", "chill", "acoustic").any { lower.contains(it) } ->
                    "nhạc acoustic chill nhẹ nhàng" to "nhạc acoustic ballad chill nhẹ nhàng"
                listOf("vui", "yêu đời", "năng lượng", "phấn chấn").any { lower.contains(it) } ->
                    "nhạc trẻ vui tươi năng lượng" to "nhạc trẻ vui tươi năng lượng"
                isPoorWeather ->
                    "nhạc acoustic mưa chill nhẹ nhàng" to "nhạc acoustic mưa chill nhẹ nhàng lái xe"
                hour >= 21 || hour < 5 ->
                    "nhạc piano chill lái xe ban đêm" to "nhạc không lời piano chill lái xe ban đêm"
                hour in 5..10 ->
                    "nhạc trẻ vui tươi buổi sáng" to "nhạc trẻ vui tươi năng lượng buổi sáng"
                hour in 17..18 ->
                    "nhạc ballad chiều hoàng hôn" to "nhạc ballad chiều hoàng hôn tan tầm"
                else -> {
                    val pool = listOf(
                        "nhạc Việt chill nhẹ nhàng" to "nhạc Việt chill nhẹ nhàng lái xe",
                        "nhạc acoustic thư giãn" to "nhạc acoustic Việt thư giãn trên xe",
                        "nhạc trẻ ballad dễ nghe" to "nhạc trẻ ballad dễ nghe đi phố"
                    )
                    pool[(cal.get(Calendar.MINUTE) + cal.get(Calendar.DAY_OF_YEAR)) % pool.size]
                }
            }
            val appUsed = playMusicLikeKiki(
                context = context,
                query = pickedQuery,
                preferYouTube = isYouTubeIntent,
                preferZing = !isYouTubeIntent && !isSpotifyIntent,
                preferSpotify = isSpotifyIntent,
                strictZingOnly = false
            )
            val reply = if (appUsed != null) {
                "Dạ em tự chọn cho $driver $pickedLabel, đang phát ẩn ngay đây ạ!"
            } else {
                "Chưa tìm thấy ứng dụng nghe nhạc trên màn hình xe ạ."
            }
            return CommandResult(true, reply, shouldAutoMinimize = appUsed != null)
        }

        val isGenericMusicPhrase = !isClosingMusicApp && listOf(
            "mở bài hát", "bật bài hát", "phát bài hát", "nghe bài hát", "hát bài",
            "mở bài ", "bật bài ", "phát bài ", "nghe bài ", "cho nghe bài",
            "mở nhạc", "bật nhạc", "phát nhạc", "nghe nhạc", "cho nghe nhạc", "mở ca khúc", "bật ca khúc"
        ).any { lower.contains(it) }
        // Phân biệt rõ: mở nhạc / bài hát (không nêu YouTube/Spotify/video/phim) -> ưu tiên Zing MP3 chạy nền; mở phim / video / clip -> YouTube!
        val isZingIntent = isExplicitZingIntent || (isGenericMusicPhrase && !isYouTubeIntent && !isSpotifyIntent && !isVideoRequest)
        val isSongOrMusicIntent = isZingIntent || isSpotifyIntent || isYouTubeIntent || isGenericMusicPhrase

        if (isSongOrMusicIntent) {
            val rawMusicQuery = extractQuery(
                text,
                listOf(
                    "vinfast fadil", "fadil ơi", "fadil", "em ơi", "giúp anh", "giúp mình", "giúp em", "hãy",
                    "cho nghe bài hát", "cho nghe bài", "cho nghe nhạc", "cho nghe", "cho xem video", "cho xem clip",
                    "mở bài hát", "bật bài hát", "phát bài hát", "nghe bài hát", "hát bài",
                    "mở ca khúc", "bật ca khúc", "mở bài", "bật bài", "phát bài", "nghe bài",
                    "mở nhạc", "bật nhạc", "phát nhạc", "nghe nhạc",
                    "mở video", "xem video", "bật video", "phát video", "mở clip", "xem clip", "mở phim", "xem phim", "bật phim", "phát phim", "cho xem phim", "xem mv", "mở mv",
                    "bằng youtube", "qua youtube", "trên youtube", "mở youtube", "bật youtube", "youtube", "du túp", "iu túp", "diu túp", "yu túp", "revanced", "smarttube",
                    "bằng zing mp3", "bằng zingmp3", "bằng zing", "qua zing mp3", "qua zingmp3", "qua zing",
                    "trên zing mp3", "trên zingmp3", "trên zing", "mở zing mp3", "mở zingmp3", "mở zing",
                    "trên dinh", "bằng dinh", "qua dinh", "mở dinh", "trên rinh", "bằng rinh", "qua rinh", "mở rinh",
                    "trên zinh", "bằng zinh", "trên zin", "bằng zin", "qua zin", "mở zin", "bật zin",
                    "trên jing", "bằng jing", "mở jing", "trên ring", "bằng ring", "mở ring",
                    "nhạc dinh", "nhạc rinh", "nhạc zin", "nhạc ring", "nhạc jing",
                    "dinh mp3", "rinh mp3", "zin mp3", "gin mp3", "mờ pê ba", "em pê ba", "pê ba", "bê ba", "mê ba",
                    "ở chế độ nền", "chế độ nền", "chạy ẩn dưới nền", "chạy dưới nền", "ở dưới nền", "dưới nền", "chạy ẩn", "chạy nền", "nhạc nền", "phát nền", "mở nền", "bật nền", "nghe nền", "ở nền",
                    "dinh em m p ba", "rinh em m p ba", "zing em m p ba", "em m p ba", "m p ba", "em p ba", "mờ p ba", "dinh em", "rinh em", "zing mp3", "zingmp3", "zing", "zinh", "zin", "mp3", "bây giờ", "một bài hát", "một bài", "một bản nhạc",
                    "bằng spotify", "qua spotify", "trên spotify", "mở spotify", "spotify",
                    "tìm bài", "tìm video", "tìm", "bằng", "nhé", "nha", "đi em", "đi"
                )
            )
            var query = normalizeMusicSearchQuery(rawMusicQuery)
            // Nếu chỉ nói chung "mở nhạc" / "nghe nhạc" mà máy không có Zing MP3 -> tự tìm nhạc nhẹ lái xe trên YouTube
            if (query.isBlank() && isGenericMusicPhrase && !isExplicitZingIntent && !isSpotifyIntent && !isVideoRequest && findInstalledZingPackage(context) == null) {
                query = "nhạc nhẹ lái xe"
            }
            val appUsed = playMusicLikeKiki(
                context = context,
                query = query,
                preferYouTube = isYouTubeIntent,
                preferZing = isZingIntent,
                preferSpotify = isSpotifyIntent,
                strictZingOnly = isExplicitZingIntent
            )
            val reply = when {
                appUsed == null && isExplicitZingIntent -> "Chưa tìm thấy ứng dụng Zing MP3 trên màn hình xe ạ."
                appUsed == null -> "Chưa tìm thấy ứng dụng nghe nhạc hoặc YouTube trên màn hình xe."
                appUsed == "Zing MP3" && query.isNotBlank() -> "Dạ em mở Zing MP3 chạy nền phát bài $query ngay ạ!"
                appUsed == "Zing MP3" -> "Dạ em bật Zing MP3 chạy nền ngay đây ạ!"
                isVideoRequest && query.isNotBlank() -> "Dạ em mở $appUsed phát video $query ngay ạ!"
                query.isNotBlank() -> "Dạ em mở $appUsed bật bài $query ngay ạ!"
                else -> "Dạ em mở $appUsed ngay đây ạ!"
            }
            return CommandResult(true, reply, shouldAutoMinimize = appUsed != null)
        }

        // 5A. Chọn quán/địa điểm số 1/2/3 từ danh sách vừa gợi ý (dẫn đường hoặc xem thông tin Google Maps)
        if (OnlineQuickLookupEngine.hasFreshSuggestedPlaces()) {
            val pickedIdx = when {
                listOf("quán số 1", "quán thứ nhất", "quán đầu tiên", "số một", "số 1", "cái đầu tiên", "địa điểm số 1").any { lower.contains(it) } -> 1
                listOf("quán số 2", "quán thứ hai", "số hai", "số 2", "cái thứ hai", "địa điểm số 2").any { lower.contains(it) } -> 2
                listOf("quán số 3", "quán thứ ba", "số ba", "số 3", "cái thứ ba", "địa điểm số 3").any { lower.contains(it) } -> 3
                listOf("quán số 4", "quán thứ tư", "số bốn", "số 4", "địa điểm số 4").any { lower.contains(it) } -> 4
                else -> 0
            }
            val hasPickAction = pickedIdx > 0 && listOf(
                "dẫn đường", "chỉ đường", "đi ", "đến ", "tới ", "chọn", "mở", "xem", "google map", "đánh giá", "thông tin", "quán số", "quán thứ", "quán đầu"
            ).any { lower.contains(it) }
            if (hasPickAction) {
                val chosen = OnlineQuickLookupEngine.getSuggestedPlaceByIndex(pickedIdx)
                if (chosen != null) {
                    val wantsInfo = listOf("thông tin", "đánh giá", "review", "xem ảnh", "chi tiết", "giờ mở", "số điện thoại").any { lower.contains(it) }
                    val wantsGmaps = lower.contains("google map") || lower.contains("gú gồ") || lower.contains("gu gồ")
                    return if (wantsInfo) {
                        val opened = CarAppLauncher.openGoogleMapsPlaceInfo(context, chosen.name, chosen.lat, chosen.lon)
                        val extraInfo = buildList {
                            if (chosen.shortAddress.isNotBlank()) add("tại ${chosen.shortAddress}")
                            if (chosen.openingHours.isNotBlank()) add("giờ mở cửa ${chosen.openingHours}")
                            if (chosen.phone.isNotBlank()) add("số điện thoại ${chosen.phone}")
                        }.joinToString(", ")
                        val detailTxt = if (extraInfo.isNotBlank()) " ($extraInfo)" else ""
                        CommandResult(
                            handled = true,
                            spokenReply = if (opened) "Em mở Google Maps xem chi tiết và đánh giá của ${chosen.name}$detailTxt ngay đây ạ!"
                            else "${chosen.name}$detailTxt ạ.",
                            shouldAutoMinimize = opened
                        )
                    } else {
                        val openedApp = openNavigationSmart(context, chosen.name, chosen.lat, chosen.lon, preferGoogleMaps = wantsGmaps)
                        CommandResult(
                            handled = true,
                            spokenReply = if (openedApp != null) "Dạ em mở $openedApp dẫn đường đến ${chosen.name} ngay ạ!"
                            else "Chưa tìm thấy Vietmap Live hay Google Maps trên màn hình xe ạ.",
                            shouldAutoMinimize = openedApp != null
                        )
                    }
                }
            }
        }

        // 5B. Gợi ý danh sách quán ăn / nhà hàng / cà phê gần đây (đọc top 3 kèm khoảng cách + mở Google Maps nếu cần)
        val hasSuggestCue = listOf(
            "gợi ý", "quanh đây có", "gần đây có", "gần nhất có", "có quán nào", "có nhà hàng nào",
            "tìm vài quán", "tìm mấy quán", "đói quá", "ăn gì quanh đây", "ăn gì gần đây", "ăn trưa ở đâu", "ăn tối ở đâu", "ăn sáng ở đâu"
        ).any { lower.contains(it) }
        val foodOrPlaceCue = when {
            listOf("quán phở", "ăn phở", "phở").any { lower.contains(it) } -> "quán phở"
            listOf("quán bún", "ăn bún", "bún chả", "bún bò", "bún cá").any { lower.contains(it) } -> "quán bún"
            listOf("quán cơm", "cơm bình dân", "cơm niêu", "ăn cơm").any { lower.contains(it) } -> "quán cơm"
            listOf("quán lẩu", "ăn lẩu", "lẩu").any { lower.contains(it) } -> "quán lẩu"
            listOf("quán nướng", "đồ nướng", "nướng").any { lower.contains(it) } -> "quán nướng"
            listOf("quán nhậu", "bia hơi").any { lower.contains(it) } -> "quán nhậu"
            listOf("bánh mì", "ăn sáng").any { lower.contains(it) } -> "quán ăn sáng"
            listOf("cà phê", "cafe", "coffee", "trà sữa").any { lower.contains(it) } -> "quán cà phê"
            listOf("nhà hàng").any { lower.contains(it) } -> "nhà hàng"
            listOf("quán ăn", "đói quá", "ăn gì", "ăn trưa", "ăn tối", "quán nào").any { lower.contains(it) } -> "quán ăn"
            else -> null
        }
        if (hasSuggestCue && foodOrPlaceCue != null) {
            val appCtx = context.applicationContext
            val wantsGmapsNow = lower.contains("google map") || lower.contains("đánh giá")
            if (OnlineQuickLookupEngine.isOnline(appCtx)) {
                routerIoExecutor.execute {
                    val places = runCatching {
                        OnlineQuickLookupEngine.findNearbyPlaces(appCtx, foodOrPlaceCue, limit = 3)
                    }.getOrDefault(emptyList())
                    mainHandler.post {
                        if (places.isNotEmpty()) {
                            val spokenList = places.mapIndexed { idx, p ->
                                val distTxt = p.distanceKm?.let {
                                    if (it < 1.0) {
                                        val meters = ((it * 1000.0).toInt() / 50 * 50).coerceAtLeast(50)
                                        " cách $meters mét"
                                    } else {
                                        val kmStr = String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")
                                        " cách $kmStr cây"
                                    }
                                } ?: ""
                                val hoursTxt = if (p.openingHours.isNotBlank()) ", mở cửa ${p.openingHours}" else ""
                                "Số ${idx + 1}: ${p.name}$distTxt$hoursTxt"
                            }.joinToString(". ")
                            if (wantsGmapsNow) {
                                val first = places.first()
                                CarAppLauncher.openGoogleMapsPlaceInfo(appCtx, foodOrPlaceCue, first.lat, first.lon)
                            }
                            onAsyncStatus?.invoke(
                                "🍽️ Gợi ý $foodOrPlaceCue gần đây",
                                "$spokenList. Anh muốn dẫn đường quán số mấy hay mở Google Maps xem đánh giá ạ?",
                                wantsGmapsNow
                            )
                        } else {
                            val coords = OnlineQuickLookupEngine.getBestAvailableCoords(appCtx)
                            val openedApp = openNavigationSmart(
                                context = appCtx,
                                destination = foodOrPlaceCue,
                                lat = null,
                                lon = null,
                                preferGoogleMaps = wantsGmapsNow,
                                anchorLat = coords?.first,
                                anchorLon = coords?.second,
                                isNearbySearch = true
                            )
                            onAsyncStatus?.invoke(
                                "🍽️ Tìm $foodOrPlaceCue → ${openedApp ?: "Bản đồ"}",
                                if (openedApp != null) "Trong bán kính 30 cây chưa có danh sách $foodOrPlaceCue sẵn, em mở $openedApp quanh vị trí xe để anh chọn ngay nhé!"
                                else "Em chưa tìm thấy ứng dụng bản đồ để tìm $foodOrPlaceCue quanh đây ạ.",
                                openedApp != null
                            )
                        }
                    }
                }
                return CommandResult(
                    handled = true,
                    spokenReply = "Để em quét các $foodOrPlaceCue gần vị trí xe mình ngay, đợi em 2 giây nhé!",
                    shouldAutoMinimize = false
                )
            }
        }

        // 5C. Tra thông tin / đánh giá / giờ mở cửa / SĐT địa điểm trên Google Maps
        val isGmapsInfoIntent = listOf(
            "thông tin google map", "xem trên google map", "xem google map", "đánh giá trên google map",
            "xem đánh giá quán", "xem đánh giá nhà hàng", "review quán", "review nhà hàng",
            "giờ mở cửa của", "giờ mở cửa quán", "giờ mở cửa nhà hàng", "số điện thoại quán", "số điện thoại nhà hàng"
        ).any { lower.contains(it) }
        if (isGmapsInfoIntent) {
            val target = extractQuery(
                text,
                listOf(
                    "vinfast fadil", "fadil ơi", "fadil", "em ơi", "giúp anh", "cho anh", "xem giúp anh",
                    "thông tin google maps", "thông tin google map", "xem trên google maps", "xem trên google map",
                    "xem google maps", "xem google map", "đánh giá trên google maps", "đánh giá trên google map",
                    "xem đánh giá", "review", "giờ mở cửa của", "giờ mở cửa", "số điện thoại của", "số điện thoại", "trên google maps", "trên google map"
                )
            )
            if (target.isNotBlank()) {
                val appCtx = context.applicationContext
                if (OnlineQuickLookupEngine.isOnline(appCtx)) {
                    routerIoExecutor.execute {
                        val found = runCatching {
                            OnlineQuickLookupEngine.findNearestPlace(appCtx, target, preferNearby = true)
                        }.getOrNull()
                        mainHandler.post {
                            val opened = CarAppLauncher.openGoogleMapsPlaceInfo(
                                appCtx,
                                found?.name ?: target,
                                found?.lat,
                                found?.lon
                            )
                            val infoMsg = if (found != null) {
                                val parts = buildList {
                                    if (found.shortAddress.isNotBlank()) add("ở ${found.shortAddress}")
                                    found.distanceKm?.let {
                                        add("cách khoảng ${String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")} cây")
                                    }
                                    if (found.openingHours.isNotBlank()) add("giờ mở cửa ${found.openingHours}")
                                    if (found.phone.isNotBlank()) add("SĐT ${found.phone}")
                                }.joinToString(", ")
                                "${found.name} $parts. Em mở Google Maps để anh xem thêm đánh giá sao và ảnh nhé!"
                            } else {
                                if (opened) "Em mở Google Maps tra chi tiết và đánh giá của $target ngay đây ạ!"
                                else "Chưa tìm thấy Google Maps trên màn hình xe ạ."
                            }
                            onAsyncStatus?.invoke("📍 Google Maps: ${found?.name ?: target}", infoMsg, opened)
                        }
                    }
                    return CommandResult(
                        handled = true,
                        spokenReply = "Để em tra thông tin $target và mở Google Maps cho anh xem ngay nhé!",
                        shouldAutoMinimize = false
                    )
                }
            }
        }

        // 5. Dẫn đường & tìm địa điểm thông minh (Tìm địa chỉ trên Google -> Mở ứng dụng dẫn đường đã chọn)
        val wantsGoogleMapsExplicit = lower.contains("bằng google map") || lower.contains("trên google map") || lower.contains("google maps") || lower.contains("google map") || lower.contains("gú gồ") || lower.contains("gu gồ")
        val wantsVietmapS2Explicit = lower.contains("vietmap s2") || lower.contains("việt map s2") || lower.contains("vietmap s1")
        val wantsVietmapLiveExplicit = lower.contains("vietmap live") || lower.contains("việt map live")
        val wantsVietmapExplicit = wantsVietmapLiveExplicit || wantsVietmapS2Explicit || lower.contains("vietmap") || lower.contains("việt map")
        val wantsGofaExplicit = lower.contains("bằng gofa") || lower.contains("trên gofa") || lower.contains("mở gofa")
        val wantsNavitelExplicit = lower.contains("bằng navitel") || lower.contains("trên navitel") || lower.contains("mở navitel")
        val explicitNavMode: String? = when {
            wantsVietmapLiveExplicit -> "VIETMAP_LIVE"
            wantsVietmapS2Explicit -> "VIETMAP_S2"
            wantsGofaExplicit -> "GOFA"
            wantsNavitelExplicit -> "NAVITEL"
            wantsGoogleMapsExplicit -> "GOOGLE_MAPS"
            wantsVietmapExplicit -> "VIETMAP_LIVE"
            else -> null
        }
        val hasNearbyCue = listOf("gần đây", "gần nhất", "quanh đây", "xung quanh").any { lower.contains(it) }
        val isFuelMetaQuestion = listOf("giá xăng", "xăng gì", "xăng nào", "mấy lít", "bao nhiêu lít", "lần đổ", "tiền xăng").any { lower.contains(it) }
        val isNearbySearch = hasNearbyCue && (
            listOf(
                "quán ăn", "nhà hàng", "quán phở", "quán bún", "quán cơm", "quán lẩu", "quán nướng", "quán nhậu", "bánh mì", "ăn sáng", "cà phê", "cafe", "trà sữa", "trà đá",
                "cây xăng", "cái xăng", "chỗ xăng", "trạm xăng", "đổ xăng", "bơm xăng", "bán xăng", "xăng dầu", "petrolimex", "pvoil",
                "trạm sạc", "sạc điện", "gara", "sửa xe", "rửa xe", "vá lốp", "vá vỏ", "lốp",
                "bệnh viện", "phòng khám", "hiệu thuốc", "nhà thuốc", "tiệm thuốc", "quán thuốc", "quầy thuốc", "thuốc tây",
                "nhà nghỉ", "khách sạn", "atm", "ngân hàng", "bãi đỗ", "trạm dừng", "nhà vệ sinh", "chợ", "siêu thị", "tạp hóa", "cửa hàng tiện lợi"
            ).any { lower.contains(it) } ||
            (lower.contains("xăng") && !isFuelMetaQuestion) ||
            (listOf("tìm ", "dẫn đường", "chỉ đường", "đi tới", "đi đến").any { lower.contains(it) } && !isFuelMetaQuestion && !lower.contains("thời tiết"))
        )
        val isSavedHomeOrWorkShortcut = listOf(
            "về nhà thôi", "dẫn đường về nhà", "chỉ đường về nhà",
            "đi làm thôi", "dẫn đường đến cơ quan", "chỉ đường đến cơ quan", "dẫn đường đến trường"
        ).any { lower.contains(it) } && run {
            val p = PrefsManager(context)
            (!p.savedHomeLat.isNaN() && !p.savedHomeLon.isNaN()) || (!p.savedWorkLat.isNaN() && !p.savedWorkLon.isNaN())
        }
        val isNavIntent = !isSavedHomeOrWorkShortcut && (isNearbySearch ||
            listOf(
                "dẫn đường", "chỉ đường", "đưa anh đến", "đưa em đến", "đưa mình đến",
                "đưa anh tới", "đưa em tới", "đưa mình tới", "đi đến ", "đi tới ", "tìm đường",
                "tìm địa điểm", "tìm địa chỉ", "tìm vị trí"
            ).any { lower.contains(it) })

        if (isNavIntent) {
            val canonicalNearbyDest = if (isNearbySearch) when {
                listOf("cây xăng", "cái xăng", "chỗ xăng", "trạm xăng", "đổ xăng", "bơm xăng", "bán xăng", "xăng dầu", "petrolimex", "pvoil").any { lower.contains(it) } ||
                    (lower.contains("xăng") && !isFuelMetaQuestion) -> "cây xăng"
                listOf("trạm sạc", "sạc điện").any { lower.contains(it) } -> "trạm sạc xe điện"
                listOf("vá lốp", "vá vỏ", "lốp").any { lower.contains(it) } -> "vá lốp ô tô"
                listOf("rửa xe").any { lower.contains(it) } -> "rửa xe ô tô"
                listOf("gara", "sửa xe").any { lower.contains(it) } -> "gara sửa xe"
                listOf("quán phở").any { lower.contains(it) } -> "quán phở"
                listOf("quán bún").any { lower.contains(it) } -> "quán bún"
                listOf("quán cơm").any { lower.contains(it) } -> "quán cơm"
                listOf("quán lẩu").any { lower.contains(it) } -> "quán lẩu"
                listOf("quán nướng").any { lower.contains(it) } -> "quán nướng"
                listOf("quán nhậu").any { lower.contains(it) } -> "quán nhậu"
                listOf("bánh mì", "ăn sáng").any { lower.contains(it) } -> "quán ăn sáng"
                listOf("cà phê", "cafe").any { lower.contains(it) } -> "quán cà phê"
                listOf("trà sữa").any { lower.contains(it) } -> "trà sữa"
                listOf("quán ăn", "nhà hàng").any { lower.contains(it) } -> "quán ăn"
                listOf("bệnh viện", "phòng khám").any { lower.contains(it) } -> "bệnh viện"
                listOf("nhà thuốc", "hiệu thuốc", "tiệm thuốc", "quán thuốc", "quầy thuốc", "thuốc tây").any { lower.contains(it) } -> "nhà thuốc"
                listOf("atm", "ngân hàng").any { lower.contains(it) } -> "cây ATM"
                listOf("bãi đỗ").any { lower.contains(it) } -> "bãi đỗ xe"
                listOf("trạm dừng").any { lower.contains(it) } -> "trạm dừng nghỉ"
                listOf("nhà nghỉ", "khách sạn").any { lower.contains(it) } -> "khách sạn"
                listOf("siêu thị").any { lower.contains(it) } -> "siêu thị"
                listOf("chợ").any { lower.contains(it) } -> "chợ"
                else -> null
            } else null
            val dest = canonicalNearbyDest ?: extractQuery(
                text,
                listOf(
                    "vinfast fadil", "fadil ơi", "fadil", "em ơi", "giúp anh", "giúp em", "giúp mình", "hãy",
                    "dẫn đường cho anh đến", "dẫn đường cho em đến", "dẫn đường cho mình đến",
                    "dẫn đường cho anh tới", "dẫn đường cho em tới", "dẫn đường cho mình tới",
                    "dẫn đường đến", "dẫn đường tới", "dẫn đường về", "dẫn đường ra", "dẫn đường đi", "dẫn đường",
                    "chỉ đường cho anh đến", "chỉ đường đến", "chỉ đường tới", "chỉ đường về", "chỉ đường ra", "chỉ đường",
                    "đưa anh đến", "đưa em đến", "đưa mình đến", "đưa anh tới", "đưa em tới", "đưa mình tới",
                    "tìm địa điểm", "tìm địa chỉ", "tìm vị trí",
                    "tìm đường đến", "tìm đường tới", "đi đến", "đi tới", "tìm cho anh", "tìm giúp anh", "tìm",
                    "bằng vietmap live", "bằng vietmap s2", "bằng vietmap", "trên vietmap", "vietmap live", "vietmap s2", "vietmap", "việt map",
                    "bằng google maps", "bằng google map", "google maps", "google map",
                    "bằng gofa", "trên gofa", "gofa", "bằng navitel", "trên navitel", "navitel"
                )
            )
            if (dest.isNotBlank()) {
                val appCtx = context.applicationContext
                if (OnlineQuickLookupEngine.isOnline(appCtx)) {
                    // Đọc câu chờ ngay lập tức -> Tìm địa chỉ & tọa độ chuẩn trên Google -> Mở ứng dụng dẫn đường đã chọn
                    routerIoExecutor.execute {
                        val found = runCatching {
                            OnlineQuickLookupEngine.findNearestPlace(appCtx, dest, preferNearby = isNearbySearch)
                        }.getOrNull()
                        mainHandler.post {
                            val navDestLabel = if (found != null) {
                                if (found.shortAddress.isNotBlank() && !found.name.contains(found.shortAddress, ignoreCase = true)) {
                                    "${found.name}, ${found.shortAddress}"
                                } else {
                                    found.name
                                }
                            } else {
                                dest
                            }
                            val carCoords = if (found == null) {
                                OnlineQuickLookupEngine.getBestAvailableCoords(appCtx)
                            } else null
                            val openedApp = openNavigationSmart(
                                context = appCtx,
                                destination = navDestLabel,
                                lat = found?.lat,
                                lon = found?.lon,
                                preferGoogleMaps = wantsGoogleMapsExplicit,
                                explicitNavMode = explicitNavMode,
                                anchorLat = carCoords?.first,
                                anchorLon = carCoords?.second,
                                isNearbySearch = isNearbySearch
                            )
                            val msg = when {
                                openedApp == null -> "Chưa tìm thấy ứng dụng dẫn đường nào trên màn hình xe ạ."
                                found != null -> {
                                    val addrTxt = if (found.shortAddress.isNotBlank()) " tại ${found.shortAddress}" else ""
                                    val distTxt = found.distanceKm?.let {
                                        if (it < 1.0) {
                                            val meters = ((it * 1000.0).toInt() / 50 * 50).coerceAtLeast(50)
                                            ", cách đây khoảng $meters mét"
                                        } else {
                                            val kmStr = String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")
                                            ", cách đây khoảng $kmStr ki-lô-mét"
                                        }
                                    } ?: ""
                                    "Google tìm thấy ${found.name}$addrTxt$distTxt! Em mở $openedApp dẫn đường ngay đây ạ!"
                                }
                                isNearbySearch -> "Trong bán kính 30 cây chưa thấy $dest khớp sẵn, em mở $openedApp quanh vị trí xe để anh chọn nhé!"
                                else -> "Dạ em mở $openedApp dẫn đường đến $dest ngay ạ!"
                            }
                            onAsyncStatus?.invoke("🗺️ Google → ${openedApp ?: "Dẫn đường"}", msg, true)
                        }
                    }
                    return CommandResult(
                        handled = true,
                        spokenReply = "Để em tìm địa chỉ $dest trên Google rồi mở dẫn đường ngay, đợi em vài giây nhé!",
                        shouldAutoMinimize = false
                    )
                } else {
                    val openedApp = openNavigationSmart(context, dest, null, null, preferGoogleMaps = wantsGoogleMapsExplicit, explicitNavMode = explicitNavMode)
                    val reply = if (openedApp != null) {
                        "Đang mở $openedApp dẫn đường đến $dest."
                    } else {
                        "Không mở được ứng dụng dẫn đường trên màn hình."
                    }
                    return CommandResult(true, reply, shouldAutoMinimize = openedApp != null)
                }
            }
        }

        if (wantsVietmapExplicit || lower.contains("mở bản đồ")) {
            val resolved = CarAppLauncher.resolvePreferredNavPackage(
                context,
                overrideMode = if (wantsVietmapExplicit) explicitNavMode else null
            )
            val ok = if (resolved != null) {
                val launch = context.packageManager.getLaunchIntentForPackage(resolved.first)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                launch != null && tryStartActivity(context, launch)
            } else {
                openVietmap(context)
            }
            val label = resolved?.second ?: "Vietmap Live"
            return CommandResult(
                true,
                if (ok) "Đang mở $label." else "Không tìm thấy ứng dụng bản đồ trên màn hình.",
                shouldAutoMinimize = ok
            )
        }

        // 5B. Chuyển 3 Chế độ Khoang lái xe sang (Drive Moods)
        if (lower.contains("chế độ thư giãn") || lower.contains("chế độ đi phố") || lower.contains("chuyển sang đi phố")) {
            return applyMoodCommand(context, DriveMood.CHILL)
        }
        if (lower.contains("chế độ đổ đèo") || lower.contains("chế độ leo đèo") || lower.contains("chế độ thể thao")) {
            return applyMoodCommand(context, DriveMood.MOUNTAIN)
        }
        if (lower.contains("chế độ lái đêm") || lower.contains("chế độ ban đêm")) {
            return applyMoodCommand(context, DriveMood.NIGHT_CALM)
        }

        // 6A0. Bật/tắt tự động đổi hiệu ứng sóng nhạc & kết hợp nhiều kiểu cùng lúc bằng giọng nói
        if (listOf("tự đổi đèn", "tự động đổi đèn", "tự đổi sóng nhạc", "tự động đổi sóng nhạc", "xoay vòng sóng nhạc").any { lower.contains(it) }) {
            val prefs = PrefsManager(context)
            val turnOff = lower.contains("tắt") || lower.contains("dừng")
            prefs.edgeLedEnabled = true
            prefs.edgeLedAutoCycle = !turnOff
            context.startService(Intent(context, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_REFRESH_PREFS))
            val msg = if (!turnOff) "Đã bật tự động đổi luân phiên các kiểu sóng nhạc mỗi ${prefs.edgeLedAutoCycleSec} giây." else "Đã tắt tự động đổi hiệu ứng sóng nhạc."
            return CommandResult(true, msg, shouldAutoMinimize = true)
        }
        if (listOf("kết hợp sóng nhạc", "kết hợp đèn", "mix sóng nhạc", "chồng sóng nhạc", "nhiều kiểu sóng nhạc").any { lower.contains(it) }) {
            val prefs = PrefsManager(context)
            val turnOff = lower.contains("tắt") || lower.contains("dừng")
            prefs.edgeLedEnabled = true
            prefs.edgeLedComboEnabled = !turnOff
            context.startService(Intent(context, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_REFRESH_PREFS))
            val msg = if (!turnOff) "Đã bật chế độ kết hợp nhiều hiệu ứng sóng nhạc cùng lúc." else "Đã tắt chế độ kết hợp nhiều lớp sóng nhạc."
            return CommandResult(true, msg, shouldAutoMinimize = true)
        }

        // 6A. Đổi nhanh các chế độ nháy màn & đánh nhạc mờ VIP bằng giọng nói (yêu cầu ngữ cảnh đèn/hiệu ứng/chế độ)
        val isTurningOffEffect = listOf("tắt", "ẩn", "dừng", "ngừng").any { lower.contains(it) }
        val hasLedContext = !isTurningOffEffect && listOf("đèn", "led", "sóng", "hiệu ứng", "kiểu", "chế độ", "nháy", "bật", "đổi", "chuyển").any { lower.contains(it) }
        val requestedLedMode = when {
            hasLedContext && (lower.contains("cột sóng") || lower.contains("equalizer")) -> EdgeLedMode.MUSIC_EQ_OVERLAY
            hasLedContext && (lower.contains("sóng mờ") || lower.contains("sóng lụa") || lower.contains("đánh nhạc mờ")) -> EdgeLedMode.MUSIC_WAVE_OVERLAY
            hasLedContext && (lower.contains("cực quang") || lower.contains("maybach")) -> EdgeLedMode.VIP_AURORA_PULSE
            hasLedContext && (lower.contains("sao chổi") || lower.contains("tia sáng")) -> EdgeLedMode.VIP_STROBE_BEAM
            !isTurningOffEffect && listOf(
                "đổi kiểu đèn", "đổi kiểu nháy", "đổi đèn viền",
                "đổi hiệu ứng", "đổi kiểu hiệu ứng", "chuyển hiệu ứng", "đổi sóng nhạc"
            ).any { lower.contains(it) } -> {
                val vipModes = listOf(
                    EdgeLedMode.MUSIC_REACTIVE,
                    EdgeLedMode.MUSIC_EQ_OVERLAY,
                    EdgeLedMode.MUSIC_WAVE_OVERLAY,
                    EdgeLedMode.VIP_AURORA_PULSE,
                    EdgeLedMode.VIP_STROBE_BEAM
                )
                val cur = PrefsManager(context).edgeLedMode
                val nextIdx = (vipModes.indexOf(cur) + 1) % vipModes.size
                vipModes[nextIdx]
            }
            else -> null
        }
        if (requestedLedMode != null) {
            val prefs = PrefsManager(context)
            prefs.edgeLedEnabled = true
            prefs.edgeLedMode = requestedLedMode
            context.startService(
                Intent(context, ObdForegroundService::class.java)
                    .setAction(ObdForegroundService.ACTION_APPLY_MOOD)
            )
            return CommandResult(true, "Đã chuyển sang chế độ ${requestedLedMode.labelVi}.", shouldAutoMinimize = true)
        }

        // 6. Bật / tắt hiệu ứng đèn viền LED 4 cạnh & sóng nhạc bằng giọng nói
        val effectKeywords = listOf(
            "hiệu ứng", "sóng nhạc", "đèn viền", "viền led",
            "đèn led", "đèn nháy", "nháy màn", "nháy theo nhạc", "ánh sáng viền"
        )
        val nonVisualEffectExclusions = listOf(
            "hiệu ứng âm thanh", "hiệu ứng giọng", "đèn pha", "đèn cos", "đèn cốt",
            "đèn gầm", "đèn xi nhan", "đèn hậu", "đèn phanh", "đèn trần",
            "đèn nội thất", "đèn xe", "đèn cảnh báo", "đèn check"
        )
        if (effectKeywords.any { lower.contains(it) } && nonVisualEffectExclusions.none { lower.contains(it) }) {
            val prefs = PrefsManager(context)
            val turnOn = listOf("bật", "mở", "hiện", "khởi động", "chạy").any { lower.contains(it) }
            val turnOff = listOf("tắt", "ẩn", "dừng", "ngừng", "bỏ").any { lower.contains(it) }
            if (turnOn || turnOff) {
                val newState = when {
                    turnOn && turnOff -> !prefs.edgeLedEnabled
                    turnOff -> false
                    else -> true
                }
                prefs.edgeLedEnabled = newState
                context.startService(
                    Intent(context, ObdForegroundService::class.java)
                        .setAction(ObdForegroundService.ACTION_REFRESH_PREFS)
                )
                return CommandResult(
                    true,
                    if (newState) "Đã bật hiệu ứng đèn viền và sóng nhạc." else "Đã tắt hiệu ứng đèn viền và sóng nhạc.",
                    shouldAutoMinimize = true
                )
            }
        }

        // 6B. Bật/tắt tự động tăng/giảm âm lượng nhạc theo hoàn cảnh xe
        if (lower.contains("tự động âm lượng") || lower.contains("âm lượng theo tốc độ") ||
            lower.contains("âm lượng theo hoàn cảnh") || lower.contains("tăng giảm âm lượng")
        ) {
            val prefs = PrefsManager(context)
            val turnOn = lower.contains("bật") || lower.contains("mở")
            val turnOff = lower.contains("tắt")
            if (turnOn || turnOff) {
                prefs.speedAutoVolumeEnabled = turnOn
                return CommandResult(
                    true,
                    if (turnOn) "Đã bật tự động tăng giảm âm lượng nhạc theo hoàn cảnh xe." else "Đã tắt tự động tăng giảm âm lượng nhạc theo hoàn cảnh xe.",
                    shouldAutoMinimize = true
                )
            }
        }

        // 6B2. Bật/tắt tự động mở nhạc nền phù hợp theo hoàn cảnh xe
        if (lower.contains("tự mở nhạc") || lower.contains("tự động mở nhạc") ||
            lower.contains("nhạc nền theo hoàn cảnh") || lower.contains("nhạc theo hoàn cảnh")
        ) {
            val prefs = PrefsManager(context)
            val turnOn = lower.contains("bật") || (lower.contains("mở") && !lower.contains("tắt"))
            val turnOff = lower.contains("tắt")
            if (turnOn || turnOff) {
                prefs.contextAutoMusicEnabled = !turnOff
                return CommandResult(
                    true,
                    if (!turnOff) "Đã bật tự động mở nhạc nền phù hợp theo hoàn cảnh xe." else "Đã tắt tự động mở nhạc nền theo hoàn cảnh xe.",
                    shouldAutoMinimize = true
                )
            }
        }

        // 6B3. Bật/tắt phát hiện tiếng ho, hắt xì, khóc, ngáp để chủ động hỏi thăm
        if (lower.contains("phát hiện tiếng ho") || lower.contains("nghe tiếng ho") ||
            lower.contains("phát hiện hắt xì") || lower.contains("phát hiện tiếng khóc") ||
            lower.contains("hỏi thăm tự động") || lower.contains("quan tâm cabin")
        ) {
            val prefs = PrefsManager(context)
            val turnOn = lower.contains("bật") || (lower.contains("mở") && !lower.contains("tắt"))
            val turnOff = lower.contains("tắt")
            if (turnOn || turnOff) {
                prefs.cabinCareSoundEnabled = !turnOff
                return CommandResult(
                    true,
                    if (!turnOff) "Đã bật phát hiện tiếng ho, hắt xì, tiếng khóc và ngáp để em chủ động hỏi thăm nhé!" else "Đã tắt chế độ tự động phát hiện tiếng ho, hắt xì và tiếng khóc.",
                    shouldAutoMinimize = true
                )
            }
        }

        // 6B3-B. Nhắc lại câu trợ lý vừa hỏi / vừa nói & xử lý câu đáp ngắn nối tiếp cho câu trợ lý vừa chủ động hỏi
        if (listOf(
                "em vừa hỏi gì", "vừa nãy em hỏi gì", "nãy em hỏi gì", "em mới hỏi gì",
                "em vừa nói gì", "vừa nãy em nói gì", "nãy em nói gì", "nhắc lại câu em vừa hỏi", "nhắc lại câu vừa rồi"
            ).any { lower.contains(it) }
        ) {
            val lastMsg = OfflineVietnameseBrain.getLastAssistantMessage(context)
            val reply = if (!lastMsg.isNullOrBlank()) {
                "Dạ vừa nãy em nói là: $lastMsg"
            } else {
                "Dạ từ lúc khởi động đến giờ em chưa hỏi câu nào trước đó ạ."
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        val pendingProactive = OfflineVietnameseBrain.peekPendingProactiveActions(90_000L)
        if (pendingProactive != null && lower.length <= 55) {
            val (actions, _) = pendingProactive
            val isNoShort = listOf(
                "không cần", "thôi không", "thôi khỏi", "anh ổn", "tôi ổn", "mình ổn",
                "không sao đâu", "không sao", "bình thường", "đừng mở", "đừng bật", "thôi nhé", "không đâu"
            ).any { lower.contains(it) } || lower == "không" || lower == "thôi"

            if (isNoShort) {
                OfflineVietnameseBrain.clearPendingProactiveAction()
                val driver = PrefsManager(context).resolveActiveOwnerName(context)
                return CommandResult(
                    true,
                    "Dạ vâng, nghe $driver ổn là em yên tâm rồi! Khi nào cần gì cứ gọi em nhé!",
                    shouldAutoMinimize = true
                )
            }

            // 1) Chọn trực tiếp theo thứ tự ("cái đầu", "cái thứ hai", "số 2", "cái sau"...)
            val pickedByOrder: String? = when {
                listOf("cái thứ ba", "cái ba", "số 3", "số ba", "cách ba").any { lower.contains(it) } -> actions.getOrNull(2)
                listOf("cái thứ hai", "cái hai", "số 2", "số hai", "cái sau", "cái kia", "cách hai", "phương án hai", "lựa chọn hai").any { lower.contains(it) } -> actions.getOrNull(1)
                listOf("cái đầu", "cái đầu tiên", "thứ nhất", "số 1", "số một", "cái trước", "cách đầu", "phương án một").any { lower.contains(it) } -> actions.getOrNull(0)
                else -> null
            }

            // 2) Chọn trực tiếp theo từ khóa ngắn trong danh sách vừa gợi ý ("cà phê đi", "nhạc đi", "giảm nhỏ đi", "yên tĩnh đi"...)
            val pickedByKeyword: String? = pickedByOrder ?: actions.firstOrNull { tag ->
                when (tag) {
                    "FIND_PHARMACY" -> lower.contains("thuốc")
                    "FIND_CAFE" -> lower.contains("cà phê") || lower.contains("cafe")
                    "FIND_RESTAURANT" -> lower.contains("quán ăn") || lower.contains("đi ăn")
                    "FIND_GAS" -> lower.contains("xăng")
                    "FIND_REST_STOP" -> lower.contains("dừng nghỉ") || lower.contains("nghỉ")
                    "PLAY_ENERGETIC_MUSIC" -> lower.contains("sôi động") || lower.contains("remix") || lower.contains("tỉnh táo") || lower.contains("nhạc")
                    "PLAY_KIDS_MUSIC" -> lower.contains("thiếu nhi") || lower.contains("cho bé") || lower.contains("nhạc")
                    "PLAY_LULLABY_MUSIC" -> lower.contains("ru") || lower.contains("nhạc")
                    "PLAY_CHILL_MUSIC", "PLAY_AUTO_MUSIC" -> lower.contains("nhạc") || lower.contains("chill")
                    "QUIET_MODE" -> lower.contains("yên tĩnh")
                    "VOLUME_DOWN" -> lower.contains("giảm") || lower.contains("nhỏ")
                    "VOLUME_UP" -> lower.contains("tăng") || lower.contains("to")
                    "TELL_JOKE" -> lower.contains("chuyện") || lower.contains("kể")
                    else -> false
                }
            }

            // 3) Đáp đồng ý ngắn chung chung -> chọn hành động đầu tiên
            val isYesShort = listOf(
                "ừ", "có", "được", "ok", "ô kê", "mở đi", "bật đi", "tìm đi", "dẫn đi", "làm đi",
                "giúp anh đi", "giúp tôi đi", "đồng ý", "chơi luôn", "tìm giúp", "mở giúp", "bật giúp"
            ).any { lower == it || lower.startsWith("$it ") || lower.endsWith(" $it") || lower.contains(" $it ") }

            val chosenAction = pickedByKeyword ?: if (isYesShort) actions.firstOrNull() else null
            if (chosenAction != null) {
                OfflineVietnameseBrain.clearPendingProactiveAction()
                when (chosenAction) {
                    "FIND_PHARMACY" -> return tryHandleLocalCommand(context, "dẫn đường tới hiệu thuốc gần nhất")
                    "FIND_CAFE" -> return tryHandleLocalCommand(context, "dẫn đường tới quán cà phê gần nhất")
                    "FIND_RESTAURANT" -> return tryHandleLocalCommand(context, "dẫn đường tới quán ăn gần nhất")
                    "FIND_GAS" -> return tryHandleLocalCommand(context, "dẫn đường tới cây xăng gần nhất")
                    "FIND_REST_STOP" -> return tryHandleLocalCommand(context, "dẫn đường tới trạm dừng nghỉ gần nhất")
                    "PLAY_ENERGETIC_MUSIC" -> {
                        val appUsed = playMusicLikeKiki(context, "nhạc remix sôi động tỉnh táo lái xe", preferZing = true)
                        return CommandResult(
                            true,
                            if (appUsed != null) "Dạ em mở ngay nhạc sôi động giúp mình tỉnh táo đây ạ!" else "Chưa tìm thấy ứng dụng nghe nhạc trên màn hình xe ạ.",
                            shouldAutoMinimize = appUsed != null
                        )
                    }
                    "PLAY_KIDS_MUSIC" -> {
                        val appUsed = playMusicLikeKiki(context, "nhạc thiếu nhi vui nhộn cho bé", preferZing = true)
                        return CommandResult(
                            true,
                            if (appUsed != null) "Dạ em mở ngay nhạc thiếu nhi vui nhộn dỗ bé đây ạ!" else "Chưa tìm thấy ứng dụng nghe nhạc trên màn hình xe ạ.",
                            shouldAutoMinimize = appUsed != null
                        )
                    }
                    "PLAY_LULLABY_MUSIC" -> {
                        val appUsed = playMusicLikeKiki(context, "nhạc ru ngủ êm dịu không lời", preferZing = true)
                        return CommandResult(
                            true,
                            if (appUsed != null) "Dạ em mở bài ru dịu nhẹ êm ái ngay đây ạ!" else "Chưa tìm thấy ứng dụng nghe nhạc trên màn hình xe ạ.",
                            shouldAutoMinimize = appUsed != null
                        )
                    }
                    "PLAY_CHILL_MUSIC", "PLAY_AUTO_MUSIC" -> {
                        val appUsed = playMusicLikeKiki(context, "nhạc acoustic chill nhẹ nhàng lái xe", preferZing = true)
                        return CommandResult(
                            true,
                            if (appUsed != null) "Dạ em mở nhạc dịu nhẹ thư giãn ngay đây ạ!" else "Chưa tìm thấy ứng dụng nghe nhạc trên màn hình xe ạ.",
                            shouldAutoMinimize = appUsed != null
                        )
                    }
                    "QUIET_MODE" -> {
                        PrefsManager(context).quietUntilMs = System.currentTimeMillis() + 60 * 60_000L
                        return CommandResult(
                            true,
                            "Dạ em đã bật chế độ Yên tĩnh trong 60 phút để mọi người trên xe nghỉ ngơi rồi ạ!",
                            shouldAutoMinimize = true
                        )
                    }
                    "VOLUME_DOWN" -> return tryHandleLocalCommand(context, "giảm âm lượng")
                    "VOLUME_UP" -> return tryHandleLocalCommand(context, "tăng âm lượng")
                    "TELL_JOKE" -> {
                        val joke = OfflineVietnameseBrain.tryReply(
                            context = context,
                            rawText = "kể chuyện cười đi",
                            telemetry = telemetry,
                            requireHighConfidence = false
                        ) ?: "Hôm nay đường đẹp quá, chúc mình lái xe thật vui vẻ nhé!"
                        return CommandResult(true, joke, shouldAutoMinimize = false)
                    }
                }
            }
        }

        // 6B4. Hỏi đáp nhanh tình huống thực tế trên xe & trạng thái các tính năng tự động
        if (listOf("khi nào tự bật nhạc", "sao chưa phát nhạc", "sao chưa thấy phát nhạc", "tại sao chưa phát nhạc", "nhạc nền tự động").any { lower.contains(it) } &&
            !lower.contains("bật ") && !lower.contains("tắt ")
        ) {
            val p = PrefsManager(context)
            val statusTxt = if (p.contextAutoMusicEnabled) "đang BẬT" else "đang TẮT"
            val extra = if (p.contextAutoMusicEnabled) {
                "Chỉ cần có mạng và không có nhạc khác đang chạy, sau 10 giây mở khóa là em tự phát ẩn theo hoàn cảnh nhé!"
            } else {
                "Mình chỉ cần nói 'bật tự mở nhạc nền' hoặc gạt bật trong Cài đặt là em sẽ tự phát ẩn sau 10 giây mở khóa ngay ạ!"
            }
            return CommandResult(true, "Chế độ tự mở nhạc nền theo hoàn cảnh hiện $statusTxt. $extra", shouldAutoMinimize = false)
        }
        if (listOf("buồn ngủ quá", "hơi buồn ngủ", "mỏi mắt quá", "mệt quá", "lái mệt quá", "căng thẳng quá").any { lower.contains(it) } &&
            !lower.contains("mở nhạc") && !lower.contains("bật nhạc")
        ) {
            val driver = PrefsManager(context).resolveActiveOwnerName(context)
            val msg = "$driver đừng cố lái khi mệt nhé! Mình bảo em 'mở nhạc sôi động cho tỉnh táo' hoặc 'dẫn đường tới quán cà phê gần nhất' để tấp vào nghỉ 5 phút cho khỏe ạ!"
            OfflineVietnameseBrain.recordProactiveAssistantTurn(msg, "PLAY_ENERGETIC_MUSIC", context)
            return CommandResult(true, msg, shouldAutoMinimize = false)
        }
        if (listOf("nóng quá", "trong xe nóng", "lạnh quá", "trong xe lạnh", "bí quá", "mờ kính", "kính bị mờ").any { lower.contains(it) } &&
            !lower.contains("nước làm mát") && !lower.contains("động cơ") && !lower.contains("máy nóng")
        ) {
            val reply = when {
                lower.contains("mờ kính") || lower.contains("kính bị mờ") ->
                    "Kính bị mờ thì mình chỉnh hướng gió điều hòa thổi lên kính lái, bật A/C và sấy kính sau khoảng 1 phút là trong veo ngay ạ!"
                lower.contains("lạnh") ->
                    "Trong xe hơi lạnh rồi, mình tăng nhiệt độ điều hòa lên 1 đến 2 độ hoặc chỉnh hướng gió hướng lên kính để đỡ thổi trực tiếp vào người nhé!"
                lower.contains("bí") ->
                    "Cabin hơi bí thì mình chuyển sang lấy gió ngoài khoảng 2 phút hoặc hé nhẹ kính cho thoáng khí, đỡ đau đầu buồn ngủ ạ!"
                else ->
                    "Trong xe hơi nóng, mình giảm nhiệt độ điều hòa, tăng quạt gió và bật lấy gió trong để làm mát nhanh hơn nhé!"
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }
        if (listOf("đói quá", "đói bụng quá", "thèm cà phê", "muốn uống cà phê", "khát nước quá", "sắp hết xăng", "buồn đi vệ sinh", "muốn đi vệ sinh").any { lower.contains(it) } &&
            !lower.contains("dẫn đường") && !lower.contains("tìm ")
        ) {
            val reply = when {
                lower.contains("xăng") -> "Mình bảo em 'dẫn đường tới cây xăng gần nhất' là em tìm cây xăng gần nhất và mở Vietmap Live dẫn đường ngay nhé!"
                lower.contains("cà phê") || lower.contains("khát") -> "Mình bảo em 'dẫn đường tới quán cà phê gần nhất' để tấp vào giải khát nghỉ tay một chút nhé!"
                lower.contains("vệ sinh") -> "Mình bảo em 'dẫn đường tới cây xăng gần nhất' hoặc 'trạm dừng nghỉ gần nhất' để tiện ghé vào ngay nhé!"
                else -> "Đói bụng rồi thì bảo em 'dẫn đường tới quán ăn gần nhất', em tìm quán ngay quanh đây rồi dẫn đường luôn cho ạ!"
            }
            val tag = when {
                lower.contains("xăng") || lower.contains("vệ sinh") -> "FIND_GAS"
                lower.contains("cà phê") || lower.contains("khát") -> "FIND_CAFE"
                else -> "FIND_RESTAURANT"
            }
            OfflineVietnameseBrain.recordProactiveAssistantTurn(reply, tag, context)
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        // 6C. Hỏi giờ / ngày hoàn toàn OFFLINE
        if (lower.contains("mấy giờ") || lower.contains("bây giờ là mấy giờ") || lower.contains("hôm nay ngày mấy") || lower.contains("hôm nay thứ mấy")) {
            val now = Date()
            val timeStr = SimpleDateFormat("HH 'giờ' mm 'phút'", Locale("vi", "VN")).format(now)
            val dateStr = SimpleDateFormat("EEEE, 'ngày' dd 'tháng' MM 'năm' yyyy", Locale("vi", "VN")).format(now)
            return CommandResult(true, "Bây giờ là $timeStr, $dateStr.", shouldAutoMinimize = false)
        }

        // 6C-00A. Thư viện chức năng chính thức của app (hướng dẫn & báo đúng trạng thái bật/tắt thật, 0 token)
        AppFeatureGuideLibrary.tryAnswerLocally(context, lower)?.let { guideReply ->
            return CommandResult(true, guideReply, shouldAutoMinimize = false)
        }

        // 6C-00B. Chế độ Yên tĩnh 60 phút (chở bé ngủ, vẫn giữ cảnh báo nguy hiểm đỏ)
        if (listOf("bé đang ngủ", "trẻ đang ngủ", "con đang ngủ", "im lặng một tiếng", "im lặng 1 tiếng", "im lặng 60 phút", "yên tĩnh 1 tiếng", "yên tĩnh một tiếng", "chế độ yên tĩnh").any { lower.contains(it) }) {
            PrefsManager(context).quietUntilMs = System.currentTimeMillis() + 60 * 60_000L
            return CommandResult(
                true,
                "Đã bật chế độ yên tĩnh trong 60 phút. Em sẽ tạm im các lời nhắc vặt nhưng vẫn giữ cảnh báo đỏ nguy hiểm, và tự bật lại sau 1 tiếng nhé!",
                shouldAutoMinimize = true
            )
        }
        if (listOf("tắt yên tĩnh", "bật lại nhắc", "bỏ im lặng", "hết ngủ rồi", "dậy rồi").any { lower.contains(it) }) {
            PrefsManager(context).quietUntilMs = 0L
            return CommandResult(
                true,
                "Đã tắt chế độ yên tĩnh, em sẵn sàng nhắc bình thường trở lại!",
                shouldAutoMinimize = true
            )
        }

        // 6C-00C. Gửi tin nhắn SMS kèm link vị trí Google Maps cho người thân khi gặp sự cố
        if (listOf("gửi vị trí cho người thân", "nhắn vị trí cho người thân", "gửi tọa độ cho người thân", "gửi vị trí cứu hộ", "báo vị trí sự cố").any { lower.contains(it) }) {
            val prefs = PrefsManager(context)
            val phone = prefs.emergencyContactPhone
            val coords = OnlineQuickLookupEngine.getBestAvailableCoords(context)
            val body = if (coords != null) {
                val latStr = String.format(Locale.US, "%.5f", coords.first)
                val lonStr = String.format(Locale.US, "%.5f", coords.second)
                "Xe Fadil đang cần hỗ trợ tại: https://maps.google.com/?q=$latStr,$lonStr — nhờ kiểm tra giúp nhé!"
            } else {
                "Xe Fadil đang gặp sự cố nhưng GPS chưa bắt được tọa độ, nhờ gọi lại hỗ trợ giúp nhé!"
            }
            val smsUri = if (phone.isNotBlank()) Uri.parse("smsto:$phone") else Uri.parse("smsto:")
            val smsIntent = Intent(Intent.ACTION_SENDTO, smsUri).apply {
                putExtra("sms_body", body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = tryStartActivity(context, smsIntent)
            return CommandResult(
                true,
                if (ok) "Đã mở sẵn tin nhắn kèm tọa độ Google Maps, anh bấm nút gửi là xong nhé!" else "Không mở được ứng dụng tin nhắn trên thiết bị.",
                shouldAutoMinimize = ok
            )
        }

        // 6C-00D. Hỏi nhanh tiền xăng tháng này & lần đổ xăng gần nhất (offline)
        if (listOf("tháng này đổ bao nhiêu", "đổ bao nhiêu tiền xăng", "lần trước đổ xăng", "lần cuối đổ xăng", "đổ xăng khi nào", "hết bao nhiêu tiền xăng").any { lower.contains(it) }) {
            val repo = FuelLedgerRepository(context)
            val monthVnd = repo.getCurrentMonthTotalVnd()
            val last = repo.loadAll().firstOrNull()
            val monthStr = if (monthVnd > 0L) "${repo.formatVnd(monthVnd)}" else "chưa có bản ghi nào"
            val lastStr = if (last != null) {
                val days = ((System.currentTimeMillis() - last.timestampMs) / 86_400_000L).toInt().coerceAtLeast(0)
                val whenStr = if (days == 0) "hôm nay" else "$days ngày trước"
                "Lần đổ gần nhất cách đây $whenStr (${String.format(Locale.US, "%.1f", last.liters)} lít, ${repo.formatVnd(last.totalVnd)})."
            } else {
                "Anh chưa ghi lần đổ xăng nào vào sổ."
            }
            return CommandResult(
                true,
                "Tổng tiền xăng tháng này là $monthStr. $lastStr",
                shouldAutoMinimize = false
            )
        }

        // 6C-00E. Nhận diện xe qua mã VIN OBD2 (09 02) & Thư viện xe đa hãng + Hướng dẫn chi tiết 0ms OFFLINE
        if (listOf("xe gì đây", "đây là xe gì", "nhận diện xe", "số khung vin", "mã vin", "đọc vin").any { lower.contains(it) }) {
            val prefs = PrefsManager(context)
            val vin = prefs.detectedVin
            val reply = if (vin.isNotBlank()) {
                "Qua cổng OBD2 em đọc được: ${CarKnowledgeRepository.decodeVinSummary(context, vin)}."
            } else {
                val activeCar = CarKnowledgeRepository.getActiveCar(context)
                "Hiện cổng OBD2 chưa trả về mã VIN (có thể chưa cắm hoặc cục ELM327 không hỗ trợ Mode 09). App đang dùng hồ sơ: ${activeCar.name}."
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }
        CarKnowledgeRepository.answerOfflineQuestion(context, lower)?.let { kbReply ->
            return CommandResult(true, kbReply, shouldAutoMinimize = false)
        }

        // 6C-0A. Sổ tay Fadil 0ms OFFLINE (bên bình xăng, áp suất lốp, đỗ xe trên dốc)
        if (listOf("bình xăng bên nào", "nắp xăng bên nào", "nắp bình xăng bên nào", "đổ xăng bên nào", "mở nắp xăng").any { lower.contains(it) }) {
            return CommandResult(
                true,
                "Nắp bình xăng Fadil nằm ở bên phải, phía ghế phụ, cần giật mở nằm dưới sàn cạnh ghế lái. Anh đổ xăng A95, bình đầy khoảng 32 lít, nhớ tắt máy và kiểm tra nhân viên vặn chặt nắp trước khi chạy nhé!",
                shouldAutoMinimize = false
            )
        }
        if (listOf("bơm lốp bao nhiêu", "áp suất lốp bao nhiêu", "bơm mấy cân", "lốp mấy cân", "lốp bao nhiêu cân").any { lower.contains(it) }) {
            return CommandResult(
                true,
                "Lốp VinFast Fadil bơm chuẩn 2 phẩy 2 cân, khoảng 32 PSI cho cả 4 bánh. Nếu chở đủ 5 người và nhiều đồ đi xa thì bơm 2 bánh sau 2 phẩy 4 cân là êm và tiết kiệm xăng nhất nhé!",
                shouldAutoMinimize = false
            )
        }
        if (listOf("đỗ dốc", "đỗ xe trên dốc", "đậu xe trên dốc", "về p trên dốc", "đỗ xe số tự động trên dốc").any { lower.contains(it) }) {
            return CommandResult(
                true,
                "Đỗ xe số tự động trên dốc đúng cách: đạp giữ phanh chân, đẩy về N, kéo thật chặt phanh tay, nhả nhẹ phanh chân cho phanh tay gánh xe, rồi mới đạp lại phanh chân đẩy về P để hộp số không bị kẹt khựng sáng hôm sau nhé!",
                shouldAutoMinimize = false
            )
        }

        // 6C-0B. Từ điển đèn Taplo 0ms OFFLINE theo hình thù người mới mô tả
        val isDashLightQuery = listOf("đèn báo", "đèn hình", "taplo", "bảng đồng hồ", "cá vàng", "ấm trà", "nhiệt kế đỏ", "đèn abs", "đèn túi khí").any { lower.contains(it) }
        if (isDashLightQuery) {
            val lightReply = when {
                listOf("ấm trà", "bình dầu", "giọt dầu", "đèn nhớt").any { lower.contains(it) } ->
                    "Đèn đỏ hình ấm trà hoặc giọt dầu là cảnh báo áp suất dầu nhớt nguy hiểm! Anh phải tấp lề tắt máy ngay lập tức, tuyệt đối không cố chạy kẻo bó máy và gọi thợ kiểm tra nhé!"
                listOf("nhiệt kế", "sóng nước", "nước sôi", "quá nhiệt").any { lower.contains(it) } ->
                    "Đèn đỏ hình nhiệt kế là máy đang quá nóng! Anh tấp lề an toàn tắt máy nghỉ ngay, tuyệt đối không mở nắp két nước khi máy còn nóng kẻo bỏng nhé!"
                listOf("chấm than", "chữ p", "đèn phanh").any { lower.contains(it) } && !lower.contains("vô lăng") && !lower.contains("lốp") ->
                    "Đèn đỏ chấm than hoặc chữ P là cảnh báo phanh! Trước hết anh kiểm tra xem đã hạ hết phanh tay chưa; nếu hạ hết rồi mà đèn vẫn đỏ thì tấp lề kiểm tra dầu phanh ngay nhé!"
                listOf("cục pin", "bình ắc quy", "hình bình", "đèn ắc quy").any { lower.contains(it) } ->
                    "Đèn đỏ hình cục pin ắc quy là lỗi máy phát không sạc điện! Anh tắt bớt điều hòa và nhạc, chạy thẳng ra gara gần nhất kẻo hết bình tắt máy giữa đường nhé!"
                listOf("cá vàng", "con cá", "động cơ", "check engine").any { lower.contains(it) } ->
                    "Đèn vàng hình con cá là báo lỗi động cơ. Nếu đèn sáng đứng yên và xe chạy vẫn êm thì anh vẫn đi tiếp được, rảnh ghé gara kiểm tra hoặc bảo em đọc mã lỗi. Còn nếu đèn nhấp nháy liên tục thì tấp lề ngay nhé!"
                listOf("vô lăng", "tay lái").any { lower.contains(it) } ->
                    "Đèn hình vô lăng là lỗi trợ lực lái điện, tay lái sẽ nặng hơn bình thường. Anh giảm tốc độ, tấp lề tắt máy khởi động lại; nếu vẫn sáng thì chạy chậm ra gara kiểm tra nhé!"
                listOf("túi khí", "ôm bóng", "người ngồi").any { lower.contains(it) } ->
                    "Đèn hình người ôm bóng là báo lỗi túi khí. Xe vẫn chạy bình thường nhưng túi khí có thể không bung khi va chạm, anh nhớ mang ra hãng kiểm tra sớm nhé!"
                lower.contains("abs") ->
                    "Đèn vàng chữ ABS là lỗi chống bó cứng phanh. Phanh thường vẫn ăn nhưng phanh gấp dễ trượt bánh, anh giữ khoảng cách xa hơn và ghé gara vệ sinh cảm biến bánh xe nhé!"
                else -> null
            }
            if (lightReply != null) {
                return CommandResult(true, lightReply, shouldAutoMinimize = false)
            }
        }

        // 6C-0C. Bấm giờ gửi xe & Hỏi đã gửi xe bao lâu (chống quên giờ bãi đỗ)
        if (listOf("bấm giờ gửi xe", "gửi xe lúc này", "đã gửi xe", "bắt đầu gửi xe").any { lower.contains(it) }) {
            val nowMs = System.currentTimeMillis()
            PrefsManager(context).parkedTimerStartMs = nowMs
            val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowMs))
            return CommandResult(true, "Đã bấm giờ gửi xe từ lúc $timeStr! Lúc nào cần kiểm tra cứ hỏi em: xe gửi mấy tiếng rồi nhé!", shouldAutoMinimize = false)
        }
        if (listOf("gửi mấy tiếng", "gửi xe mấy tiếng", "gửi bao lâu", "gửi xe bao lâu", "đỗ mấy tiếng", "đỗ bao lâu").any { lower.contains(it) }) {
            val prefs = PrefsManager(context)
            val startMs = if (prefs.parkedTimerStartMs > 0L) prefs.parkedTimerStartMs else prefs.lastParkedTimeMs
            if (startMs <= 0L) {
                return CommandResult(true, "Em chưa có mốc giờ gửi xe nào. Lúc đỗ xe anh cứ nói bấm giờ gửi xe là em ghi lại ngay!", shouldAutoMinimize = false)
            }
            val diffMin = ((System.currentTimeMillis() - startMs) / 60_000L).coerceAtLeast(0L)
            val hrs = diffMin / 60L
            val mins = diffMin % 60L
            val durStr = when {
                hrs > 0L && mins > 0L -> "$hrs tiếng $mins phút"
                hrs > 0L -> "$hrs tiếng"
                else -> "$mins phút"
            }
            val fromStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(startMs))
            return CommandResult(true, "Xe đã gửi được khoảng $durStr (tính từ lúc $fromStr) rồi nhé!", shouldAutoMinimize = false)
        }

        // 6C-0E. Quản lý việc chờ nhắc lúc dừng xe (Xem / Xóa)
        if (listOf("xóa nhắc việc", "huỷ nhắc việc", "hủy nhắc việc", "bỏ nhắc việc dừng xe", "xóa hết nhắc việc").any { lower.contains(it) }) {
            val count = PrefsManager(context).consumeAllStopReminders().size
            val reply = if (count > 0) "Đã xóa $count việc chờ nhắc lúc dừng xe rồi nhé!" else "Hiện không có việc nào đang chờ nhắc lúc dừng xe cả."
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }
        if (listOf("xem nhắc việc", "còn việc gì nhắc", "nhắc việc gì lúc dừng xe", "lát dừng xe nhắc gì", "đang nhớ nhắc gì").any { lower.contains(it) }) {
            val list = PrefsManager(context).getPendingStopReminders()
            val reply = if (list.isEmpty()) {
                "Hiện em chưa lưu việc nào chờ nhắc lúc dừng xe. Anh có thể dặn ví dụ: lát dừng xe nhắc anh lấy đồ trong cốp nhé!"
            } else {
                "Lúc dừng xe em đang nhớ nhắc ${list.size} việc: ${list.joinToString("; ")}."
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        // 6C-0F. Cẩm nang 0ms cứu xe khỏi hỏng nặng (đường ngập, nước rửa kính, lốp dự phòng)
        if (listOf("ngập nước", "lội nước", "thủy kích", "chết máy giữa nước").any { lower.contains(it) }) {
            return CommandResult(
                true,
                "Nếu xe chết máy giữa đường ngập nước, tuyệt đối KHÔNG đề lại máy kẻo thủy kích cong tay biên, hãy bật đèn cảnh báo và gọi cứu hộ ngay! Còn nếu nước nông dưới nửa bánh xe buộc phải đi qua thì tắt điều hòa, về số L, đi đều ga và tránh rà phanh nhé!",
                shouldAutoMinimize = false
            )
        }
        if (listOf("nước rửa kính", "châm nước kính", "đổ nước rửa kính").any { lower.contains(it) }) {
            return CommandResult(
                true,
                "Mở nắp capo lên, bình nước rửa kính là nắp nhựa màu xanh dương có hình vòi phun nước. Anh châm nước rửa kính chuyên dụng hoặc nước sạch, tuyệt đối KHÔNG đổ nhầm vào bình nước làm mát nhé!",
                shouldAutoMinimize = false
            )
        }
        if (listOf("lốp dự phòng", "bánh dự phòng", "bộ kích", "kích lốp").any { lower.contains(it) }) {
            return CommandResult(
                true,
                "Lốp dự phòng, con đội kích lốp và cờ-lê mở ốc trên Fadil nằm ngay dưới tấm lót sàn trong cốp sau. Nếu gặp sự cố giữa đường tối không quen tay, anh cứ mở Sổ cứu hộ nhanh gọi thợ cho an toàn nhé!",
                shouldAutoMinimize = false
            )
        }

        // 6C-1. Nhắc việc lúc dừng xe / tắt máy (chống quên đồ trong cốp, đón con, mua đồ...)
        val stopRemindTriggers = listOf("lát dừng xe nhắc", "khi nào dừng xe nhắc", "dừng xe nhớ nhắc", "dừng xe nhắc", "về tới nhà nhắc", "tắt máy nhắc", "xuống xe nhắc")
        if (stopRemindTriggers.any { lower.contains(it) }) {
            val idxNhac = lower.indexOf("nhắc")
            val rawTask = if (idxNhac >= 0) rawText.substring(idxNhac + 4).trim() else ""
            val cleanTask = rawTask
                .replace(REGEX_STOP_REMINDER_PREFIX_1, "")
                .replace(REGEX_STOP_REMINDER_PREFIX_2, "")
                .trim(' ', '.', ',', '!', '?')
            return if (cleanTask.isBlank()) {
                CommandResult(true, "Anh muốn lát dừng xe em nhắc việc gì ạ? Cứ nói ví dụ: lát dừng xe nhắc anh lấy đồ trong cốp nhé!", shouldAutoMinimize = false)
            } else {
                PrefsManager(context).addStopReminder(cleanTask)
                CommandResult(true, "Đã ghi nhớ! Lát dừng xe tắt máy em sẽ tự nhắc: $cleanTask.", shouldAutoMinimize = false)
            }
        }

        // 6C-2. Kiểm tra tổng thể xe trước khi đi xa (3 câu tiếng Việt đời thường)
        if (lower.contains("kiểm tra xe trước khi đi xa") || lower.contains("kiểm tra xe đi xa") ||
            lower.contains("khám xe đi xa") || lower.contains("xe đi xa được không") ||
            lower.contains("kiểm tra tổng thể xe")) {
            val summary = buildPreTripCheckSummary(context, telemetry)
            return CommandResult(true, summary, shouldAutoMinimize = false)
        }

        // 6C-3. Gọi nhanh người thân / gara quen (1 chạm ACTION_DIAL)
        if (lower.contains("gọi người thân") || lower.contains("gọi số khẩn cấp")) {
            val phone = PrefsManager(context).emergencyContactPhone
            if (phone.isBlank()) {
                return CommandResult(true, "Chưa lưu số người thân. Anh mở mục Cứu hộ nhanh trên màn hình chính để lưu số nhé!", shouldAutoMinimize = false)
            }
            val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = tryStartActivity(context, dialIntent)
            return CommandResult(true, if (ok) "Đang mở quay số gọi người thân." else "Không mở được trình gọi điện trên màn hình.", shouldAutoMinimize = ok)
        }
        if (lower.contains("gọi gara quen") || lower.contains("gọi thợ quen") || lower.contains("gọi tiệm sửa xe")) {
            val phone = PrefsManager(context).favoriteGaragePhone
            if (phone.isBlank()) {
                return CommandResult(true, "Chưa lưu số gara quen. Anh mở mục Cứu hộ nhanh trên màn hình chính để lưu số nhé!", shouldAutoMinimize = false)
            }
            val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = tryStartActivity(context, dialIntent)
            return CommandResult(true, if (ok) "Đang mở quay số gọi gara quen." else "Không mở được trình gọi điện trên màn hình.", shouldAutoMinimize = ok)
        }

        // 6D. Tìm vị trí đỗ xe gần nhất đã lưu bằng GPS
        if (lower.contains("xe đỗ ở đâu") || lower.contains("vị trí đỗ xe") || lower.contains("tìm xe")) {
            val prefs = PrefsManager(context)
            val lat = prefs.lastParkedLat
            val lon = prefs.lastParkedLon
            if (lat == 0.0 && lon == 0.0) {
                return CommandResult(true, "Em chưa có tọa độ đỗ xe nào được lưu cả. Chuyến nào có GPS lúc tắt máy em sẽ tự ghim lại vị trí đỗ xe cho nhé!", shouldAutoMinimize = false)
            }
            val uri = Uri.parse("geo:$lat,$lon?z=16&q=$lat,$lon(Vị trí đỗ xe Fadil)")
            val mapIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = tryStartActivity(context, mapIntent)
            val whenStr = if (prefs.lastParkedTimeMs > 0L) {
                " lúc " + SimpleDateFormat("HH:mm dd/MM", Locale.getDefault()).format(Date(prefs.lastParkedTimeMs))
            } else ""
            return CommandResult(
                true,
                if (ok) "Đang mở bản đồ đến vị trí đỗ xe gần nhất đã lưu$whenStr." else "Đã lưu tọa độ đỗ xe$whenStr nhưng không mở được ứng dụng bản đồ.",
                shouldAutoMinimize = ok
            )
        }

        // 6E. Hỏi tốc độ, độ cao, độ dốc, hướng đi thực tế (không cướp câu hỏi tư vấn tiết kiệm xăng / luật tốc độ tối đa)
        val isSpeedRuleOrAdvice = listOf("nên đi", "tiết kiệm", "tối đa", "khu dân cư", "quy định", "cho phép", "luật").any { lower.contains(it) }
        if (!isSpeedRuleOrAdvice && (lower.contains("tốc độ bao nhiêu") || lower.contains("đang đi bao nhiêu") || lower.contains("độ cao bao nhiêu") || lower.contains("hướng nào") || lower.contains("độ dốc"))) {
            val parts = mutableListOf<String>()
            telemetry?.speedKmh?.let { parts.add("Tốc độ hiện tại $it ki-lô-mét trên giờ") }
            if (!telemetry?.headingVi.isNullOrBlank()) parts.add("đang đi hướng ${telemetry?.headingVi}")
            telemetry?.altitudeM?.let { parts.add("độ cao $it mét") }
            telemetry?.slopePct?.let {
                if (kotlin.math.abs(it) < 2.0) {
                    parts.add("đang đi đường bằng")
                } else {
                    val slp = String.format(Locale.US, "%.1f", kotlin.math.abs(it)).replace(".", " phẩy ")
                    val dir = if (it > 0) "lên dốc" else "xuống dốc"
                    parts.add("$dir $slp phần trăm")
                }
            }
            val reply = if (parts.isEmpty()) "Chưa bắt được tín hiệu GPS từ màn hình." else parts.joinToString(", ") + "."
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        // 6F. Hỏi ứng dụng đang mở, nội dung màn hình & toàn bộ tình trạng đầu OXPRO (100% OFFLINE)
        if (lower.contains("đang mở app") || lower.contains("đang mở ứng dụng") || lower.contains("app nào đang mở") ||
            lower.contains("app gì đang mở") || lower.contains("màn hình đang mở") || lower.contains("đang chạy app") ||
            lower.contains("đang chạy ứng dụng") || lower.contains("ứng dụng nào đang chạy") || lower.contains("màn hình đang hiện gì")
        ) {
            val fg = OxproSystemController.getCurrentForegroundApp(context)
            val recent = OxproSystemController.getRecentAppsLabels(context, 4)
            if (fg != null) {
                val screenPeek = if (lower.contains("hiện gì") || lower.contains("xem gì")) {
                    val summary = OxproAccessibilityService.instance?.readVisibleScreenSummary(5).orEmpty()
                    if (summary.isNotBlank()) " Trên màn hình đang có: $summary." else ""
                } else ""
                val recExtra = if (recent.size > 1) " Trước đó vừa mở: ${recent.drop(1).take(2).joinToString(", ")}." else ""
                return CommandResult(true, "Màn hình OXPRO hiện đang mở ${fg.second} ạ.$screenPeek$recExtra", shouldAutoMinimize = false)
            }
            return CommandResult(
                true,
                "Em chưa đọc được tên app đang mở vì chưa bật Trợ năng Fadil-HUD. Anh vào Cài đặt bấm Bật Trợ năng OXPRO giúp em là em biết tuốt luôn nhé!",
                shouldAutoMinimize = false
            )
        }

        if (lower.contains("màn hình thế nào") || lower.contains("thông số màn hình") || lower.contains("nhiệt độ màn hình") ||
            lower.contains("wi-fi thế nào") || lower.contains("wifi thế nào") || lower.contains("đầu oxpro") ||
            lower.contains("đầu xe thế nào") || lower.contains("ram còn bao nhiêu") || lower.contains("kiểm tra đầu")
        ) {
            return CommandResult(true, OxproSystemController.buildFullOxproStatusReply(context, telemetry), shouldAutoMinimize = false)
        }

        // 6F2. Can thiệp hệ thống OXPRO bằng giọng nói (chia đôi 2 app, đổi app trước, tắt hết app, vuốt/cuộn, quay lại, đa nhiệm, thông báo, chụp màn hình, dọn RAM, tắt màn hình, chỉnh độ nhạy mic, bấm nút)
        val splitTwoMatch = REGEX_SPLIT_TWO.find(text)
        if (splitTwoMatch != null) {
            val a1 = splitTwoMatch.groupValues[1].replace(REGEX_SPLIT_APP1_CLEAN, "").trim()
            val a2 = splitTwoMatch.groupValues[2].replace(REGEX_SPLIT_APP2_CLEAN, "").trim()
            if (a1.length >= 2 && a2.length >= 2) {
                val res = OxproSystemController.openSplitScreenTwoApps(context, a1, a2)
                return CommandResult(true, res.spokenReply, shouldAutoMinimize = res.shouldAutoMinimize)
            }
        }
        if (lower.contains("chia đôi màn hình") || lower.contains("chia màn hình")) {
            val ok = OxproAccessibilityService.instance?.performSplitScreenAction() == true
            val reply = if (ok) "Dạ em đã chia đôi màn hình OXPRO rồi ạ!" else "Để chia đôi màn hình bằng giọng nói, anh bật Trợ năng Fadil-HUD trong Cài đặt giúp em nhé!"
            return CommandResult(true, reply, shouldAutoMinimize = ok)
        }
        if (lower.contains("quay lại app trước") || lower.contains("chuyển lại app") || lower.contains("app vừa mở") || lower == "đổi app" || lower.contains("đổi sang app trước")) {
            val res = OxproSystemController.switchToPreviousApp(context)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = res.shouldAutoMinimize)
        }
        val isCloseAllAppsCmd = lower.contains("tắt hết app") ||
            lower.contains("đóng hết app") ||
            lower.contains("tắt hết ứng dụng") ||
            lower.contains("đóng hết ứng dụng") ||
            lower.contains("tắt hết các ứng dụng") ||
            lower.contains("đóng hết các ứng dụng") ||
            lower.contains("tắt hết các app") ||
            lower.contains("đóng hết các app") ||
            lower.contains("tắt tất cả ứng dụng") ||
            lower.contains("đóng tất cả ứng dụng") ||
            lower.contains("tắt tất cả các ứng dụng") ||
            lower.contains("đóng tất cả các ứng dụng") ||
            lower.contains("tắt tất cả app") ||
            lower.contains("đóng tất cả app") ||
            lower.contains("đóng toàn bộ ứng dụng") ||
            lower.contains("tắt toàn bộ ứng dụng") ||
            lower.contains("đóng toàn bộ các ứng dụng") ||
            lower.contains("tắt toàn bộ các ứng dụng") ||
            lower.contains("đóng toàn bộ app") ||
            lower.contains("tắt toàn bộ app") ||
            lower.contains("xóa toàn bộ ứng dụng") ||
            lower.contains("xoá toàn bộ ứng dụng") ||
            lower.contains("thoát toàn bộ ứng dụng") ||
            lower.contains("thoát hết ứng dụng") ||
            lower.contains("thoát tất cả ứng dụng") ||
            lower.contains("xóa hết ứng dụng") ||
            lower.contains("xoá hết ứng dụng") ||
            lower.contains("dọn toàn bộ ứng dụng") ||
            lower.contains("xóa toàn bộ đa nhiệm") ||
            lower.contains("ứng dụng không cần thiết") ||
            lower.contains("app không cần thiết") ||
            lower.contains("xóa hết đa nhiệm") ||
            lower.contains("dọn hết ứng dụng")
        if (isCloseAllAppsCmd) {
            val res = OxproSystemController.closeAllRunningApps(context)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = res.shouldAutoMinimize)
        }
        if ((lower.contains("tắt") || lower.contains("đóng") || lower.contains("thoát")) &&
            (lower.contains("cam 360") || lower.contains("camera 360") || lower.contains("cam ba sau muoi") || lower.contains("toàn cảnh"))
        ) {
            val res = OxproSystemController.closeCamera360(context)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = res.shouldAutoMinimize)
        }
        if (lower.contains("lên đầu trang") || lower.contains("cuộn lên đầu") || lower.contains("về đầu trang")) {
            val ok = OxproAccessibilityService.instance?.performSmartScroll("UP", repeatCount = 4) == true
            return CommandResult(true, if (ok) "Dạ em đã cuộn lên đầu trang ạ." else "Cần bật Trợ năng Fadil-HUD trong Cài đặt để cuộn màn hình ạ.", shouldAutoMinimize = ok)
        }
        if (lower == "kéo xuống" || lower == "cuộn xuống" || lower == "lướt xuống" || lower.endsWith(" kéo xuống") || lower.endsWith(" cuộn xuống")) {
            val ok = OxproAccessibilityService.instance?.performSmartScroll("DOWN") == true
            return CommandResult(true, if (ok) "Đã cuộn xuống." else "Cần bật Trợ năng Fadil-HUD trong Cài đặt để cuộn màn hình bằng giọng nói ạ.", shouldAutoMinimize = ok)
        }
        if (lower == "kéo lên" || lower == "cuộn lên" || lower == "lướt lên" || lower.endsWith(" kéo lên") || lower.endsWith(" cuộn lên")) {
            val ok = OxproAccessibilityService.instance?.performSmartScroll("UP") == true
            return CommandResult(true, if (ok) "Đã cuộn lên." else "Cần bật Trợ năng Fadil-HUD trong Cài đặt để cuộn màn hình bằng giọng nói ạ.", shouldAutoMinimize = ok)
        }
        if (lower == "vuốt trái" || lower == "lướt trái" || lower.endsWith(" vuốt trái")) {
            val ok = OxproAccessibilityService.instance?.performSwipeGesture("LEFT") == true
            return CommandResult(true, if (ok) "Đã vuốt trái." else "Cần bật Trợ năng Fadil-HUD trong Cài đặt để vuốt màn hình bằng giọng nói ạ.", shouldAutoMinimize = ok)
        }
        if (lower == "vuốt phải" || lower == "lướt phải" || lower.endsWith(" vuốt phải")) {
            val ok = OxproAccessibilityService.instance?.performSwipeGesture("RIGHT") == true
            return CommandResult(true, if (ok) "Đã vuốt phải." else "Cần bật Trợ năng Fadil-HUD trong Cài đặt để vuốt màn hình bằng giọng nói ạ.", shouldAutoMinimize = ok)
        }
        if (lower.contains("độ nhạy mic") || lower.contains("độ nhạy míc")) {
            val prefs = PrefsManager(context)
            val pctNum = REGEX_NUM_2_3.find(lower)?.value?.toIntOrNull()
            val nextPct = when {
                pctNum != null -> pctNum.coerceIn(50, 300)
                lower.contains("tăng") || lower.contains("cao") || lower.contains("nhạy hơn") -> (prefs.micSensitivityPercent + 20).coerceIn(50, 350)
                lower.contains("giảm") || lower.contains("thấp") || lower.contains("bớt") -> (prefs.micSensitivityPercent - 20).coerceIn(50, 350)
                else -> prefs.micSensitivityPercent
            }
            prefs.micSensitivityPercent = nextPct
            return CommandResult(true, "Đã chỉnh độ nhạy mic về $nextPct phần trăm rồi ạ!", shouldAutoMinimize = false)
        }
        if (lower.contains("tự động bỏ qua quảng cáo") || lower.contains("tự bỏ qua quảng cáo")) {
            val prefs = PrefsManager(context)
            val turnOff = lower.contains("tắt") || lower.contains("ngừng") || lower.contains("dừng")
            prefs.autoSkipYouTubeAdsEnabled = !turnOff
            val msg = if (!turnOff) "Đã bật tự động bỏ qua quảng cáo YouTube rảnh tay rồi ạ!" else "Đã tắt tự động bỏ qua quảng cáo YouTube ạ."
            return CommandResult(true, msg, shouldAutoMinimize = false)
        }
        if (lower.contains("cảnh báo tốc độ") || lower.contains("báo quá tốc độ") || lower.contains("giới hạn tốc độ")) {
            val prefs = PrefsManager(context)
            val limitNum = REGEX_NUM_2_3.find(lower)?.value?.toIntOrNull()
            return when {
                lower.contains("tắt") -> {
                    prefs.overspeedAlertEnabled = false
                    CommandResult(true, "Đã tắt cảnh báo vượt tốc độ rồi ạ.", shouldAutoMinimize = false)
                }
                limitNum != null && limitNum in 30..140 -> {
                    prefs.overspeedAlertEnabled = true
                    prefs.overspeedLimitKmh = limitNum
                    CommandResult(true, "Đã đặt cảnh báo vượt tốc độ ở mức $limitNum ki-lô-mét trên giờ rồi ạ!", shouldAutoMinimize = false)
                }
                else -> {
                    prefs.overspeedAlertEnabled = true
                    CommandResult(true, "Đã bật cảnh báo vượt tốc độ ở mức ${prefs.overspeedLimitKmh} cây một giờ ạ!", shouldAutoMinimize = false)
                }
            }
        }
        // Địa điểm quen thuộc (Nhà riêng & Cơ quan/Trường học): lưu GPS hiện tại, dẫn đường 1 câu, hỏi khoảng cách offline
        if ((lower.contains("lưu") || lower.contains("đặt") || lower.contains("đây là")) &&
            (lower.contains("nhà riêng") || lower.contains("nhà tôi") || lower.contains("nhà mình") || lower.contains("vị trí nhà"))
        ) {
            val coords = OnlineQuickLookupEngine.getBestAvailableCoords(context)
            return if (coords != null) {
                val prefs = PrefsManager(context)
                prefs.savedHomeLat = coords.first
                prefs.savedHomeLon = coords.second
                val driver = prefs.resolveActiveOwnerName(context)
                CommandResult(true, "Dạ em đã lưu tọa độ GPS hiện tại làm Nhà riêng rồi ạ! Từ sau $driver chỉ cần nói «Về nhà thôi» là em dẫn đường ngay.", shouldAutoMinimize = false)
            } else {
                CommandResult(true, "Chưa bắt được tín hiệu GPS hiện tại nên chưa lưu được tọa độ Nhà riêng ạ.", shouldAutoMinimize = false)
            }
        }
        if ((lower.contains("lưu") || lower.contains("đặt") || lower.contains("đây là")) &&
            (lower.contains("cơ quan") || lower.contains("trường tôi") || lower.contains("trường mình") || lower.contains("nơi làm việc") || lower.contains("chỗ làm"))
        ) {
            val coords = OnlineQuickLookupEngine.getBestAvailableCoords(context)
            return if (coords != null) {
                val prefs = PrefsManager(context)
                prefs.savedWorkLat = coords.first
                prefs.savedWorkLon = coords.second
                val driver = prefs.resolveActiveOwnerName(context)
                CommandResult(true, "Dạ em đã lưu tọa độ GPS hiện tại làm Cơ quan rồi ạ! Từ sau $driver chỉ cần nói «Đi làm thôi» là em dẫn đường ngay.", shouldAutoMinimize = false)
            } else {
                CommandResult(true, "Chưa bắt được tín hiệu GPS hiện tại nên chưa lưu được tọa độ Cơ quan ạ.", shouldAutoMinimize = false)
            }
        }
        if (lower.contains("về nhà thôi") || lower.contains("dẫn đường về nhà") || lower.contains("chỉ đường về nhà")) {
            val prefs = PrefsManager(context)
            if (!prefs.savedHomeLat.isNaN() && !prefs.savedHomeLon.isNaN()) {
                val openedNav = openNavigationSmart(context, "Nhà riêng", prefs.savedHomeLat, prefs.savedHomeLon)
                val ok = !openedNav.isNullOrBlank()
                val driver = prefs.resolveActiveOwnerName(context)
                return CommandResult(true, if (ok) "Dạ em mở $openedNav dẫn đường về Nhà riêng ngay ạ, chúc $driver về nhà thật bình an!" else "Chưa mở được bản đồ dẫn đường về nhà ạ.", shouldAutoMinimize = ok)
            }
        }
        if (lower.contains("đi làm thôi") || lower.contains("dẫn đường đến cơ quan") || lower.contains("chỉ đường đến cơ quan") || lower.contains("dẫn đường đến trường")) {
            val prefs = PrefsManager(context)
            if (!prefs.savedWorkLat.isNaN() && !prefs.savedWorkLon.isNaN()) {
                val openedNav = openNavigationSmart(context, "Cơ quan", prefs.savedWorkLat, prefs.savedWorkLon)
                val ok = !openedNav.isNullOrBlank()
                val driver = prefs.resolveActiveOwnerName(context)
                return CommandResult(true, if (ok) "Dạ em mở $openedNav dẫn đường đến Cơ quan ngay ạ, chúc $driver một ngày làm việc thật hiệu quả!" else "Chưa mở được bản đồ dẫn đường ạ.", shouldAutoMinimize = ok)
            }
        }
        if ((lower.contains("bao xa") || lower.contains("mấy cây")) && (lower.contains("về nhà") || lower.contains("tới nhà") || lower.contains("cơ quan") || lower.contains("đến trường"))) {
            val prefs = PrefsManager(context)
            val isHome = lower.contains("nhà")
            val tLat = if (isHome) prefs.savedHomeLat else prefs.savedWorkLat
            val tLon = if (isHome) prefs.savedHomeLon else prefs.savedWorkLon
            val cur = OnlineQuickLookupEngine.getBestAvailableCoords(context)
            if (!tLat.isNaN() && !tLon.isNaN() && cur != null) {
                val distKm = OnlineQuickLookupEngine.haversineKm(cur.first, cur.second, tLat, tLon)
                val estMin = ((distKm / 38.0) * 60.0).toInt().coerceAtLeast(1)
                val distStr = String.format(Locale.US, "%.1f", distKm).replace(".", " phẩy ")
                val lbl = if (isHome) "Nhà riêng" else "Cơ quan"
                return CommandResult(true, "Hiện còn cách $lbl khoảng $distStr ki-lô-mét theo đường chim bay, ước tính chạy khoảng $estMin phút nữa là tới ạ!", shouldAutoMinimize = false)
            }
        }
        if (lower.contains("chế độ tập trung") || lower.contains("chế độ cao tốc")) {
            applyMoodCommand(context, DriveMood.MOUNTAIN)
            openVietmap(context)
            return CommandResult(true, "Đã bật chế độ Tập trung lái xe và mở sẵn bản đồ dẫn đường rồi ạ!", shouldAutoMinimize = true)
        }
        // 6D-2. Hỏi vị trí hiện tại ("mình đang ở đâu", "đây là đường nào", "đang ở xã/huyện/tỉnh nào")
        val asksWhereAmI = (
            lower.contains("mình đang ở đâu") || lower.contains("xe đang ở đâu") ||
            lower.contains("tôi đang ở đâu") || lower.contains("anh đang ở đâu") ||
            lower.contains("đây là đâu") || lower.contains("đây là đường nào") ||
            lower.contains("đang ở đường nào") || lower.contains("đang ở chỗ nào") ||
            lower.contains("đang ở xã nào") || lower.contains("đang ở phường nào") ||
            lower.contains("đang ở huyện nào") || lower.contains("đang ở tỉnh nào") ||
            lower.contains("vị trí hiện tại") || lower == "đang ở đâu" || lower == "mình ở đâu"
        ) && !lower.contains("tìm ") && !lower.contains("cách ") && !lower.contains("bao xa")
        if (asksWhereAmI) {
            val coords = OnlineQuickLookupEngine.getBestAvailableCoords(context)
            if (coords == null) {
                return CommandResult(
                    true,
                    "Hiện đầu xe chưa thu được tọa độ từ GPS hay mạng. Mình kiểm tra lại quyền Vị trí cho Fadil-HUD hoặc cho xe ra chỗ thoáng một chút nhé!",
                    shouldAutoMinimize = false
                )
            }
            val (lat, lon) = coords
            val appCtx = context.applicationContext
            routerIoExecutor.execute {
                val address = OnlineQuickLookupEngine.reverseGeocodeVietnamese(appCtx, lat, lon)
                val reply = if (!address.isNullOrBlank()) {
                    "Xe mình đang ở khu vực $address ạ."
                } else {
                    val latStr = String.format(Locale.US, "%.4f", lat).replace(".", " phẩy ")
                    val lonStr = String.format(Locale.US, "%.4f", lon).replace(".", " phẩy ")
                    "Đã có tọa độ vĩ độ $latStr, kinh độ $lonStr nhưng hiện chưa tra được tên đường do mạng yếu ạ."
                }
                runCatching {
                    val speakIntent = Intent(appCtx, ObdForegroundService::class.java).apply {
                        action = ObdForegroundService.ACTION_SPEAK_TEXT
                        putExtra(ObdForegroundService.EXTRA_SPEAK_TEXT, reply)
                        putExtra(ObdForegroundService.EXTRA_SPEAK_QUEUE, true)
                    }
                    appCtx.startService(speakIntent)
                }
            }
            return CommandResult(true, "Đợi em một giây, em đang xác định tên đường và khu vực xe mình đang đi ạ.", shouldAutoMinimize = false)
        }

        // 6D-3. Hỏi bài hát đang phát ("đang phát bài gì", "bài này tên gì", "ai hát bài này")
        if (lower.contains("đang phát bài gì") || lower.contains("đang mở bài gì") ||
            lower.contains("bài này tên gì") || lower.contains("bài hát này là gì") ||
            lower.contains("bài hát đang phát") || lower.contains("ai hát bài này") ||
            lower.contains("nhạc gì đang phát")
        ) {
            val summary = OxproNotificationListenerService.getActiveMediaSummary(context)
            return if (!summary.isNullOrBlank()) {
                CommandResult(true, "Đầu xe đang phát: $summary ạ.", shouldAutoMinimize = false)
            } else {
                val hint = if (OxproNotificationListenerService.isConnected) {
                    "Hiện không thấy bài nhạc nào đang phát trên đầu xe ạ."
                } else {
                    "Em chưa đọc được tên bài đang phát. Mình cấp quyền Đọc thông báo cho Fadil-HUD trong Cài đặt nhé!"
                }
                CommandResult(true, hint, shouldAutoMinimize = false)
            }
        }

        // 6D-4. Kiểm tra cửa xe, cốp xe và góc vô lăng Canbus
        val isDoorCheckQuery =
            (lower.contains("cửa xe") && listOf("mở", "đóng", "hở", "chưa", "kiểm tra", "nào").any { lower.contains(it) }) ||
            (lower.contains("cửa nào") && listOf("mở", "hở", "chưa đóng", "đóng chưa").any { lower.contains(it) }) ||
            lower.contains("có cửa nào mở") || lower.contains("cửa có mở") ||
            lower.contains("kiểm tra cửa") || lower.contains("cốp xe có mở") ||
            lower.contains("cốp có mở") || lower.contains("đã đóng kín cửa") ||
            lower.contains("cửa đóng kín chưa") || lower.contains("cửa đóng hết chưa")
        if (isDoorCheckQuery) {
            val anyOpen = FytSyuCanbusBridge.anyDoorOpen
            val reply = when (anyOpen) {
                true -> "Cảnh báo! Hiện đang mở: ${FytSyuCanbusBridge.buildOpenDoorsSummary()} ạ."
                false -> "Tất cả các cửa xe và cốp đều đã đóng kín rồi ạ."
                null -> "Hiện chưa nhận được tín hiệu cửa từ hộp Canbus trên đầu xe ạ."
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }
        if (lower.contains("góc vô lăng") || lower.contains("góc đánh lái") ||
            lower.contains("bánh xe thẳng chưa") || lower.contains("vô lăng thẳng chưa")
        ) {
            val angle = FytSyuCanbusBridge.getFreshSteeringAngleDeg()
            val reply = when {
                angle == null -> "Hiện chưa nhận được góc vô lăng từ Canbus, mình xoay nhẹ tay lái một chút để cảm biến cập nhật nhé."
                kotlin.math.abs(angle) <= 5 -> "Vô lăng đang thẳng rồi ạ, lệch khoảng $angle độ."
                angle > 0 -> "Vô lăng đang đánh sang phải khoảng $angle độ ạ."
                else -> "Vô lăng đang đánh sang trái khoảng ${kotlin.math.abs(angle)} độ ạ."
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        if (lower.contains("đọc thông báo") || lower.contains("có tin nhắn gì") || lower.contains("đọc tin nhắn") || lower.contains("thông báo mới")) {
            val notifList = OxproNotificationListenerService.getRecentNotifications(3)
            if (notifList.isNotEmpty()) {
                val spoken = notifList.joinToString(". ") { n -> "Từ ${n.appLabel} lúc ${n.timeStr}: ${n.content}" }
                return CommandResult(true, "Thông báo gần nhất trên đầu xe gồm: $spoken.", shouldAutoMinimize = false)
            }
            val list = OxproAccessibilityService.getRecentNotifications(3)
            return if (list.isEmpty()) {
                val driver = PrefsManager(context).resolveActiveOwnerName(context)
                val hint = if (OxproNotificationListenerService.isConnected || OxproAccessibilityService.isConnected) "" else " $driver nhớ bật quyền Đọc thông báo hoặc Trợ năng cho Fadil-HUD trong Cài đặt để em đọc được tin nhắn đến nhé!"
                CommandResult(true, "Hiện chưa có thông báo hay tin nhắn mới nào trên đầu OXPRO ạ.$hint", shouldAutoMinimize = false)
            } else {
                val spoken = list.joinToString(". ") { n -> "Từ ${n.appLabel} lúc ${n.timeStr}: ${n.content}" }
                CommandResult(true, "Thông báo gần nhất trên đầu xe gồm: $spoken.", shouldAutoMinimize = false)
            }
        }
        if (lower.contains("xóa thông báo") || lower.contains("xóa danh sách thông báo")) {
            val n = OxproAccessibilityService.clearRecentNotifications()
            return CommandResult(true, if (n > 0) "Đã xóa $n thông báo đã lưu rồi ạ." else "Danh sách thông báo đang trống rồi ạ.", shouldAutoMinimize = false)
        }
        if (lower.contains("lịch bảo dưỡng") || lower.contains("sắp phải bảo dưỡng") || lower.contains("kiểm tra giấy tờ") || lower.contains("hạn đăng kiểm") || lower.contains("hạn bảo hiểm")) {
            val prefs = PrefsManager(context)
            val items = mutableListOf<String>()
            val oilRem = (prefs.oilIntervalKm - (prefs.totalOdoKm - prefs.lastOilChangeKm)).toInt()
            val cvtRem = (prefs.cvtIntervalKm - (prefs.totalOdoKm - prefs.lastCvtChangeKm)).toInt()
            items.add(if (oilRem <= 0) "dầu máy đã quá hạn ${-oilRem} cây" else "dầu máy còn $oilRem cây nữa mới phải thay")
            items.add(if (cvtRem <= 0) "dầu hộp số CVT đã quá hạn ${-cvtRem} cây" else "dầu hộp số CVT còn $cvtRem cây")
            val inspDue = DateReminderHelper.buildDueVoiceReminder("đăng kiểm", prefs.inspectionDueDate)
            if (inspDue != null) {
                items.add(inspDue)
            } else if (prefs.inspectionDueDate.isNotBlank()) {
                items.add("hạn đăng kiểm là ngày ${prefs.inspectionDueDate}")
            }
            val insDue = DateReminderHelper.buildDueVoiceReminder("bảo hiểm trách nhiệm dân sự", prefs.insuranceDueDate)
            if (insDue != null) {
                items.add(insDue)
            } else if (prefs.insuranceDueDate.isNotBlank()) {
                items.add("bảo hiểm đến ngày ${prefs.insuranceDueDate}")
            }
            if (prefs.lastCrankingVoltV > 5f) {
                val cvStr = String.format(Locale.US, "%.1f", prefs.lastCrankingVoltV).replace(".", " phẩy ")
                items.add("ắc quy lúc đề nổ gần nhất đạt $cvStr vôn")
            }
            return CommandResult(true, "Tổng hợp bảo dưỡng và giấy tờ xe Fadil: ${items.joinToString("; ")}.", shouldAutoMinimize = false)
        }
        if (lower.contains("tóm tắt chuyến đi") || lower.contains("chuyến đi hôm nay")) {
            val mins = ((telemetry?.tripDurationSec ?: 0L) / 60L).coerceAtLeast(0L)
            val fuelL = telemetry?.tripFuelLiters ?: 0.0
            val eco = telemetry?.ecoScore ?: 100
            val health = telemetry?.vehicleHealthScore ?: 100
            val costK = (telemetry?.tripFuelCostVnd ?: 0L) / 1000L
            val fuelStr = String.format(Locale.US, "%.1f", fuelL).replace(".", " phẩy ")
            val fuelPart = if (fuelL >= 0.1) ", tiêu hao khoảng $fuelStr lít xăng" else ""
            val costPart = if (costK > 0L) " (tầm $costK nghìn đồng)" else ""
            return CommandResult(true, "Chuyến này mình đã lăn bánh được $mins phút$fuelPart$costPart, điểm lái êm đạt $eco trên 100 và sức khỏe xe đạt $health trên 100 ạ!", shouldAutoMinimize = false)
        }
        if (lower == "quay lại" || lower == "trở lại" || lower == "lùi lại" || lower == "back" ||
            lower.endsWith(" quay lại") || lower.endsWith(" trở lại") ||
            listOf("bấm quay lại", "ấn quay lại", "nút quay lại", "nút back", "bấm back", "ấn back", "quay lại đi", "trở lại đi", "quay về trang trước", "trở về trang trước", "quay lại trang trước").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.performBackAction() == true
            val reply = if (ok) "Dạ đã quay lại." else "Cần bật Trợ năng Fadil-HUD trong Cài đặt để bấm Quay lại bằng giọng nói ạ."
            return CommandResult(true, reply, shouldAutoMinimize = ok)
        }
        if (listOf("đa nhiệm", "xem app gần đây", "ứng dụng gần đây", "các ứng dụng đang mở", "app đang chạy").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.performRecentsAction() == true
            val reply = if (ok) "Dạ em mở danh sách ứng dụng gần đây ạ!" else "Cần bật Trợ năng Fadil-HUD trong Cài đặt để mở đa nhiệm bằng giọng nói ạ."
            return CommandResult(true, reply, shouldAutoMinimize = ok)
        }
        if (lower.contains("kéo thanh thông báo") || lower.contains("mở thanh thông báo") || lower.contains("xem thông báo")) {
            val ok = OxproAccessibilityService.instance?.performNotificationsAction() == true
            val reply = if (ok) "Dạ em kéo thanh thông báo xuống rồi ạ!" else "Cần bật Trợ năng Fadil-HUD trong Cài đặt để mở thanh thông báo ạ."
            return CommandResult(true, reply, shouldAutoMinimize = ok)
        }
        if (lower.contains("chụp màn hình") || lower.contains("chụp ảnh màn hình")) {
            val ok = OxproAccessibilityService.instance?.performScreenshotAction() == true
            val reply = if (ok) "Dạ em đã chụp màn hình OXPRO xong ạ!" else "Cần bật Trợ năng Fadil-HUD trong Cài đặt để chụp màn hình bằng giọng nói ạ."
            return CommandResult(true, reply, shouldAutoMinimize = ok)
        }
        if (lower.contains("dọn ram") || lower.contains("giải phóng ram") || lower.contains("giải phóng bộ nhớ") || lower.contains("tăng tốc màn hình")) {
            val res = OxproSystemController.cleanHeadUnitRam(context)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = false)
        }
        if (lower.contains("tắt màn hình") || lower.contains("tối đen màn hình") || lower.contains("ngủ màn hình")) {
            val res = OxproSystemController.turnOffScreen(context)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = true)
        }
        if (lower.contains("sáng tối đa") || lower.contains("độ sáng tối đa") || lower.contains("sáng hết cỡ")) {
            val res = OxproSystemController.setScreenBrightnessPercent(context, 100)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = false)
        }
        if (lower.contains("độ sáng tối thiểu") || lower.contains("sáng tối thiểu") || lower.contains("tối nhất có thể")) {
            val res = OxproSystemController.setScreenBrightnessPercent(context, 10)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = false)
        }
        if (lower.contains("độ sáng")) {
            val pct = parseSpokenInt(lower)
            if (pct != null && pct in 1..100) {
                val isRaiseBr = listOf("tăng", "lên", "sáng hơn", "thêm").any { lower.contains(it) } &&
                    !listOf("giảm", "xuống", "hạ", "bớt").any { lower.contains(it) }
                val isLowerBr = listOf("giảm", "hạ", "bớt").any { lower.contains(it) }
                val isRelBr = listOf("thêm", "bớt", "nữa").any { lower.contains(it) }
                val targetPct = if (isRelBr && (isRaiseBr || isLowerBr)) {
                    val rawSys = runCatching {
                        android.provider.Settings.System.getInt(context.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, -1)
                    }.getOrDefault(-1)
                    val curPct = OxproAccessibilityService.lastAppliedBrightnessPct
                        ?: FytSyuCanbusBridge.liveMcuBrightness?.coerceIn(5, 100)
                        ?: if (rawSys >= 0) kotlin.math.round((rawSys * 100f) / 255f).toInt().coerceIn(5, 100) else 55
                    if (isRaiseBr) (curPct + pct).coerceIn(5, 100) else (curPct - pct).coerceIn(5, 100)
                } else {
                    pct.coerceIn(5, 100)
                }
                val res = OxproSystemController.setScreenBrightnessPercent(context, targetPct)
                return CommandResult(true, res.spokenReply, shouldAutoMinimize = false)
            }
        }
        if (lower.contains("âm lượng") || lower.contains("volume")) {
            val num = parseSpokenInt(lower)
            if (num != null && num in 0..100) {
                val isPct = lower.contains("%") || lower.contains("phần trăm")
                val msg = if (isPct) {
                    OxproSystemController.setMediaVolumePercent(context, num).spokenReply
                } else {
                    val (newCur, maxVol) = setExactMusicVolumeLevel(context, num)
                    "Dạ em đã chỉnh âm lượng ở mức $newCur trên $maxVol ạ."
                }
                return CommandResult(true, msg, shouldAutoMinimize = false)
            }
        }
        if (lower.contains("bật lại tiếng") || lower.contains("mở lại tiếng") || lower.contains("bỏ tắt tiếng")) {
            val res = OxproSystemController.setMediaMute(context, false)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = false)
        }
        // 6F2-A. Đọc nhanh nội dung màn hình đang mở bằng dữ liệu Trợ năng (như TalkBack rảnh tay khi lái xe)
        if (listOf(
                "trên màn hình đang có gì", "màn hình đang có gì", "màn hình đang hiện gì",
                "màn hình có gì", "đọc màn hình", "đọc nội dung màn hình", "đọc giúp màn hình",
                "mô tả màn hình", "đang hiển thị gì"
            ).any { lower.contains(it) }
        ) {
            val acc = OxproAccessibilityService.instance
                ?: return CommandResult(true, "Anh bật Trợ năng Fadil-HUD trong Cài đặt để em đọc được nội dung trên màn hình nhé!", shouldAutoMinimize = false)
            val summary = acc.readVisibleScreenSummary(8)
            val reply = if (summary.isNotBlank()) {
                "Trên màn hình hiện có: $summary."
            } else {
                "Màn hình hiện tại không xuất nhãn chữ Trợ năng nên em chưa đọc được nội dung ạ."
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        // 6F2-B. Đóng hộp thoại / popup / quảng cáo cản màn hình & Xác nhận hộp thoại hệ thống
        if (listOf("đóng hộp thoại", "bỏ qua hộp thoại", "tắt thông báo nổi", "đóng quảng cáo", "tắt quảng cáo").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.dismissBlockingPopup() == true
            return CommandResult(
                true,
                if (ok) "Dạ em đã đóng hộp thoại trên màn hình rồi ạ!" else "Em chưa thấy nút đóng hoặc bỏ qua nào đang hiện trên màn hình ạ.",
                shouldAutoMinimize = ok
            )
        }
        if (listOf("bấm đồng ý", "bấm xác nhận", "bấm cho phép", "bấm ok", "chấp nhận quyền", "cho phép quyền").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.confirmActiveDialog() == true
            return CommandResult(
                true,
                if (ok) "Dạ em đã bấm xác nhận rồi ạ!" else "Hiện không thấy hộp thoại xác nhận nào trên màn hình ạ.",
                shouldAutoMinimize = ok
            )
        }

        // 6F2-B2. Liệt kê các nút bấm được trên màn hình
        if (listOf("trên màn hình bấm được gì", "có nút nào trên màn hình", "các nút trên màn hình", "đọc các nút").any { lower.contains(it) }) {
            val acc = OxproAccessibilityService.instance
                ?: return CommandResult(true, "Anh bật Trợ năng Fadil-HUD trong Cài đặt để em quét các nút trên màn hình nhé!", shouldAutoMinimize = false)
            val buttons = acc.listClickableActionsOnScreen(8)
            val reply = if (buttons.isNotEmpty()) {
                "Các nút đang bấm được trên màn hình gồm: ${buttons.joinToString(", ")}."
            } else {
                "Em chưa thấy nút bấm có nhãn chữ nào trên màn hình này ạ."
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        // 6F2-B3. Điều khiển sâu YouTube / trình phát video (phóng to, thu nhỏ, tua tới/lại, phụ đề, thích)
        when {
            listOf("phóng to toàn màn hình", "mở toàn màn hình", "full màn hình", "xem toàn màn hình").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.performVideoPlayerAction("FULLSCREEN") == true
                return CommandResult(true, if (ok) "Dạ em phóng to toàn màn hình ngay ạ!" else "Cần bật Trợ năng Fadil-HUD để phóng to video ạ.", shouldAutoMinimize = ok)
            }
            listOf("thu nhỏ màn hình", "thoát toàn màn hình", "tắt toàn màn hình").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.performVideoPlayerAction("EXIT_FULLSCREEN") == true
                return CommandResult(true, if (ok) "Dạ em thu nhỏ màn hình lại rồi ạ!" else "Cần bật Trợ năng Fadil-HUD để thu nhỏ video ạ.", shouldAutoMinimize = ok)
            }
            listOf("tua tới", "tua nhanh", "tua qua", "tua tiếp").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.performVideoPlayerAction("SEEK_FORWARD") == true
                return CommandResult(true, if (ok) "Đã tua tới một đoạn ạ." else "Cần bật Trợ năng Fadil-HUD để tua video ạ.", shouldAutoMinimize = ok)
            }
            listOf("tua lại", "lùi lại một đoạn", "tua ngược").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.performVideoPlayerAction("SEEK_BACKWARD") == true
                return CommandResult(true, if (ok) "Đã tua lùi lại một đoạn ạ." else "Cần bật Trợ năng Fadil-HUD để tua video ạ.", shouldAutoMinimize = ok)
            }
            listOf("bật phụ đề", "tắt phụ đề", "phụ đề video").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.performVideoPlayerAction("CAPTIONS") == true
                return CommandResult(true, if (ok) "Dạ em đã bật tắt phụ đề rồi ạ." else "Cần bật Trợ năng Fadil-HUD để chỉnh phụ đề ạ.", shouldAutoMinimize = ok)
            }
            listOf("thích video này", "bấm thích", "like video").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.performVideoPlayerAction("LIKE") == true
                return CommandResult(true, if (ok) "Dạ em đã bấm thích video này rồi ạ!" else "Cần bật Trợ năng Fadil-HUD để bấm thích ạ.", shouldAutoMinimize = ok)
            }
        }

        // 6F2-B4. Điều khiển sâu bản đồ dẫn đường (Vietmap Live / Google Maps / GoFa / Navitel)
        when {
            listOf("bắt đầu dẫn đường", "bấm bắt đầu", "khởi hành ngay").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.performNavUiAction("START_NAV") == true
                return CommandResult(true, if (ok) "Dạ em đã bấm Bắt đầu dẫn đường rồi ạ!" else "Em chưa thấy nút Bắt đầu trên bản đồ lúc này ạ.", shouldAutoMinimize = ok)
            }
            listOf("hủy dẫn đường", "dừng dẫn đường", "tắt dẫn đường", "ngừng chỉ đường", "thoát dẫn đường").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.performNavUiAction("STOP_NAV") == true
                return CommandResult(true, if (ok) "Dạ em đã dừng dẫn đường trên bản đồ rồi ạ!" else "Em chưa thấy nút dừng dẫn đường đang hiện trên màn hình ạ.", shouldAutoMinimize = ok)
            }
            listOf("căn giữa bản đồ", "về vị trí của tôi", "tâm bản đồ").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.performNavUiAction("RECENTER") == true
                return CommandResult(true, if (ok) "Đã đưa bản đồ về đúng vị trí xe ạ." else "Em chưa thấy nút căn giữa trên bản đồ lúc này ạ.", shouldAutoMinimize = ok)
            }
            listOf("tắt tiếng bản đồ", "bật tiếng bản đồ", "im lặng bản đồ").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.performNavUiAction("TOGGLE_MUTE") == true
                return CommandResult(true, if (ok) "Đã chuyển trạng thái giọng chỉ đường trên bản đồ ạ." else "Em chưa thấy nút âm thanh trên bản đồ lúc này ạ.", shouldAutoMinimize = ok)
            }
        }

        // 6F2-B5. Trả lời nhanh tin nhắn trong khung chat đang mở (Zalo / Messenger / Telegram / SMS)
        if (lower.startsWith("trả lời tin nhắn ") || lower.startsWith("nhắn lại ") || lower.startsWith("trả lời nhanh ")) {
            val replyBody = extractQuery(text, listOf("trả lời tin nhắn", "trả lời nhanh", "nhắn lại"))
            if (replyBody.isNotBlank()) {
                val acc = OxproAccessibilityService.instance
                    ?: return CommandResult(true, "Anh bật Trợ năng Fadil-HUD trong Cài đặt để em trả lời tin nhắn rảnh tay nhé!", shouldAutoMinimize = false)
                val ok = acc.replyInActiveChat(replyBody)
                return CommandResult(
                    true,
                    if (ok) "Dạ em đã gửi tin nhắn \"$replyBody\" rồi ạ!" else "Em chưa thấy khung chat đang mở để gửi tin nhắn ạ.",
                    shouldAutoMinimize = ok
                )
            }
        }

        // 6F2-B6. Bật / tắt nhanh các ô Cài đặt nhanh trên đầu OXPRO (Hotspot, GPS, Chế độ tối)
        when {
            listOf("bật phát wifi", "tắt phát wifi", "điểm phát sóng", "bật hotspot", "tắt hotspot").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.clickQuickSettingsTile(listOf("điểm phát sóng", "phát wifi", "hotspot", "chia sẻ mạng")) == true
                return CommandResult(true, if (ok) "Dạ em đã chuyển trạng thái điểm phát Wi-Fi rồi ạ!" else "Em chưa thấy nút Điểm phát sóng trên thanh cài đặt nhanh ạ.", shouldAutoMinimize = ok)
            }
            listOf("bật gps", "tắt gps", "bật định vị", "tắt định vị").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.clickQuickSettingsTile(listOf("vị trí", "định vị", "location", "gps")) == true
                return CommandResult(true, if (ok) "Dạ em đã chuyển trạng thái định vị GPS rồi ạ!" else "Em chưa thấy nút Định vị trên thanh cài đặt nhanh ạ.", shouldAutoMinimize = ok)
            }
            listOf("bật chế độ tối", "tắt chế độ tối", "giao diện tối", "chế độ ban đêm").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.clickQuickSettingsTile(listOf("giao diện tối", "chế độ tối", "dark theme", "dark mode", "ban đêm")) == true
                return CommandResult(true, if (ok) "Dạ em đã chuyển chế độ giao diện tối rồi ạ!" else "Em chưa thấy nút Giao diện tối trên thanh cài đặt nhanh ạ.", shouldAutoMinimize = ok)
            }
        }

        // 6F2-B7. Phóng to / thu nhỏ 2 ngón (bản đồ, ảnh, web)
        if (listOf("phóng to bản đồ", "zoom to lên", "zoom bản đồ to", "phóng to màn hình").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.performPinchZoom(zoomIn = true) == true
            return CommandResult(true, if (ok) "Đã phóng to màn hình ạ." else "Cần bật Trợ năng Fadil-HUD để phóng to màn hình ạ.", shouldAutoMinimize = ok)
        }
        if (listOf("thu nhỏ bản đồ", "zoom nhỏ lại", "zoom bản đồ nhỏ").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.performPinchZoom(zoomIn = false) == true
            return CommandResult(true, if (ok) "Đã thu nhỏ màn hình ạ." else "Cần bật Trợ năng Fadil-HUD để thu nhỏ màn hình ạ.", shouldAutoMinimize = ok)
        }

        // 6F2-B8. Nghe máy / cúp máy / bật loa ngoài cuộc gọi rảnh tay
        when {
            listOf("nghe máy", "bắt máy", "trả lời cuộc gọi", "nhận cuộc gọi").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.handleCallAction("ANSWER") == true
                return CommandResult(true, if (ok) "Dạ em đã bấm nghe máy rồi ạ!" else "Em chưa thấy nút nghe máy đang hiện trên màn hình ạ.", shouldAutoMinimize = ok)
            }
            listOf("cúp máy", "từ chối cuộc gọi", "kết thúc cuộc gọi", "gác máy").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.handleCallAction("END") == true
                return CommandResult(true, if (ok) "Dạ em đã kết thúc cuộc gọi rồi ạ." else "Em chưa thấy nút kết thúc cuộc gọi trên màn hình ạ.", shouldAutoMinimize = ok)
            }
            listOf("bật loa ngoài", "tắt loa ngoài", "chuyển loa ngoài").any { lower.contains(it) } -> {
                val ok = OxproAccessibilityService.instance?.handleCallAction("SPEAKER") == true
                return CommandResult(true, if (ok) "Đã chuyển loa ngoài cuộc gọi ạ." else "Em chưa thấy nút loa ngoài trên màn hình ạ.", shouldAutoMinimize = ok)
            }
        }

        // 6F2-B9. Chạm nhanh theo góc màn hình, nhấn giữ nút, xóa ô nhập, quay lại nhiều bước
        when {
            lower.contains("bấm góc trên trái") || lower.contains("chạm góc trên trái") -> {
                val ok = OxproAccessibilityService.instance?.clickByScreenRegion("TOP_LEFT") == true
                return CommandResult(true, if (ok) "Đã bấm góc trên trái ạ." else "Cần bật Trợ năng Fadil-HUD ạ.", shouldAutoMinimize = ok)
            }
            lower.contains("bấm góc trên phải") || lower.contains("chạm góc trên phải") -> {
                val ok = OxproAccessibilityService.instance?.clickByScreenRegion("TOP_RIGHT") == true
                return CommandResult(true, if (ok) "Đã bấm góc trên phải ạ." else "Cần bật Trợ năng Fadil-HUD ạ.", shouldAutoMinimize = ok)
            }
            lower.contains("bấm góc dưới trái") || lower.contains("chạm góc dưới trái") -> {
                val ok = OxproAccessibilityService.instance?.clickByScreenRegion("BOTTOM_LEFT") == true
                return CommandResult(true, if (ok) "Đã bấm góc dưới trái ạ." else "Cần bật Trợ năng Fadil-HUD ạ.", shouldAutoMinimize = ok)
            }
            lower.contains("bấm góc dưới phải") || lower.contains("chạm góc dưới phải") -> {
                val ok = OxproAccessibilityService.instance?.clickByScreenRegion("BOTTOM_RIGHT") == true
                return CommandResult(true, if (ok) "Đã bấm góc dưới phải ạ." else "Cần bật Trợ năng Fadil-HUD ạ.", shouldAutoMinimize = ok)
            }
            lower.contains("bấm giữa màn hình") || lower.contains("chạm giữa màn hình") -> {
                val ok = OxproAccessibilityService.instance?.clickByScreenRegion("CENTER") == true
                return CommandResult(true, if (ok) "Đã chạm giữa màn hình ạ." else "Cần bật Trợ năng Fadil-HUD ạ.", shouldAutoMinimize = ok)
            }
        }
        if (lower.startsWith("nhấn giữ ") || lower.startsWith("bấm giữ ") || lower.startsWith("giữ nút ")) {
            val holdTarget = extractQuery(text, listOf("nhấn giữ", "bấm giữ", "giữ nút"))
            if (holdTarget.length >= 2) {
                val ok = OxproAccessibilityService.instance?.longClickNodeBySpokenText(holdTarget) == true
                return CommandResult(true, if (ok) "Dạ em đã nhấn giữ $holdTarget rồi ạ!" else "Em chưa thấy mục $holdTarget để nhấn giữ ạ.", shouldAutoMinimize = ok)
            }
        }
        if (listOf("xóa ô nhập", "xóa chữ đang gõ", "xóa ô tìm kiếm", "xóa trắng ô").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.clearFocusedTextField() == true
            return CommandResult(true, if (ok) "Đã xóa sạch ô nhập liệu ạ." else "Em chưa thấy ô nhập liệu nào đang mở ạ.", shouldAutoMinimize = ok)
        }
        if (lower.contains("quay lại 2 bước") || lower.contains("lùi 2 bước") || lower.contains("quay lại hai bước")) {
            val ok = OxproAccessibilityService.instance?.performMultiBack(2) == true
            return CommandResult(true, if (ok) "Đã quay lại 2 bước ạ." else "Cần bật Trợ năng Fadil-HUD ạ.", shouldAutoMinimize = ok)
        }
        if (lower.contains("quay lại 3 bước") || lower.contains("lùi 3 bước") || lower.contains("quay lại ba bước")) {
            val ok = OxproAccessibilityService.instance?.performMultiBack(3) == true
            return CommandResult(true, if (ok) "Đã quay lại 3 bước ạ." else "Cần bật Trợ năng Fadil-HUD ạ.", shouldAutoMinimize = ok)
        }

        // 6F2-B10. Đọc chỉ đường / ETA từ bản đồ đang mở & Gạt công tắc theo tên trong Cài đặt
        if (listOf("đọc chỉ đường", "bản đồ báo gì", "còn mấy phút nữa tới", "còn bao lâu nữa tới").any { lower.contains(it) }) {
            val info = OxproAccessibilityService.instance?.readActiveNavigationStatus().orEmpty()
            val reply = if (info.isNotBlank()) "Trên bản đồ hiện báo: $info." else "Em chưa thấy thông tin dẫn đường đang hiện trên màn hình bản đồ ạ."
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }
        if (lower.startsWith("gạt công tắc ") || lower.startsWith("bật công tắc ") || lower.startsWith("tắt công tắc ")) {
            val swTarget = extractQuery(text, listOf("gạt công tắc", "bật công tắc", "tắt công tắc"))
            if (swTarget.length >= 2) {
                val stateStr = OxproAccessibilityService.instance?.toggleSwitchBySpokenText(swTarget)
                return CommandResult(
                    true,
                    if (stateStr != null) "Dạ em $stateStr mục $swTarget rồi ạ!" else "Em chưa thấy công tắc $swTarget trên màn hình hiện tại ạ.",
                    shouldAutoMinimize = stateStr != null
                )
            }
        }

        // 6F2-B11. Tìm chữ trên màn hình, Đọc hộp thoại, Sao chép/Dán Clipboard, Kéo thanh trượt, Trộn/Lặp/Tải lại
        if (lower.startsWith("tìm chữ ") || lower.startsWith("trên màn hình có chữ ") || lower.startsWith("kiểm tra chữ ")) {
            val qText = extractQuery(text, listOf("trên màn hình có chữ", "kiểm tra chữ", "tìm chữ"))
            if (qText.length >= 2) {
                val matches = OxproAccessibilityService.instance?.findAndReadMatchingLines(qText, 4).orEmpty()
                val reply = if (matches.isNotEmpty()) {
                    "Em thấy ${matches.size} chỗ có chữ $qText: ${matches.joinToString("; ")}."
                } else {
                    "Em không thấy chữ $qText trên màn hình hiện tại ạ."
                }
                return CommandResult(true, reply, shouldAutoMinimize = false)
            }
        }
        if (listOf("hộp thoại đang báo gì", "đọc hộp thoại", "thông báo trên màn hình báo gì", "đọc cảnh báo trên màn hình").any { lower.contains(it) }) {
            val dlg = OxproAccessibilityService.instance?.readActiveDialogDetails().orEmpty()
            val reply = if (dlg.isNotBlank()) "Trên màn hình đang báo: $dlg." else "Hiện không có hộp thoại hay chữ nào đọc được ạ."
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }
        if (listOf("sao chép màn hình", "copy màn hình", "chép chữ trên màn hình").any { lower.contains(it) }) {
            val copied = OxproAccessibilityService.instance?.copyVisibleSummaryToClipboard()
            return CommandResult(
                true,
                if (copied != null) "Đã sao chép nội dung màn hình vào bộ nhớ tạm rồi ạ!" else "Chưa có nội dung chữ nào trên màn hình để sao chép ạ.",
                shouldAutoMinimize = copied != null
            )
        }
        if (listOf("dán vào ô nhập", "dán chữ", "paste vào ô nhập", "dán bộ nhớ tạm").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.pasteClipboardIntoVisibleField() == true
            return CommandResult(
                true,
                if (ok) "Đã dán nội dung vào ô nhập rồi ạ!" else "Em chưa thấy ô nhập liệu hoặc bộ nhớ tạm đang trống ạ.",
                shouldAutoMinimize = ok
            )
        }
        if (listOf("tăng thanh trượt", "kéo thanh trượt lên", "giảm thanh trượt", "kéo thanh trượt xuống").any { lower.contains(it) }) {
            val step = if (lower.contains("tăng") || lower.contains("lên")) 20 else -20
            val res = OxproAccessibilityService.instance?.adjustVisibleSlider(step)
            return CommandResult(
                true,
                if (res != null) "Đã chỉnh thanh trượt ($res) rồi ạ!" else "Em chưa thấy thanh trượt nào trên màn hình hiện tại ạ.",
                shouldAutoMinimize = res != null
            )
        }
        if (listOf("phát ngẫu nhiên", "trộn bài", "bật trộn bài").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.performMediaOrPageExtraAction("SHUFFLE") == true
            return CommandResult(true, if (ok) "Đã bấm phát ngẫu nhiên rồi ạ!" else "Em chưa thấy nút phát ngẫu nhiên trên màn hình ạ.", shouldAutoMinimize = ok)
        }
        if (listOf("lặp lại bài này", "bật lặp lại", "phát lặp lại").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.performMediaOrPageExtraAction("REPEAT") == true
            return CommandResult(true, if (ok) "Đã bấm lặp lại bài rồi ạ!" else "Em chưa thấy nút lặp lại trên màn hình ạ.", shouldAutoMinimize = ok)
        }
        if (listOf("tải lại trang", "làm mới màn hình", "làm mới trang").any { lower.contains(it) }) {
            val ok = OxproAccessibilityService.instance?.performMediaOrPageExtraAction("REFRESH") == true
            return CommandResult(true, if (ok) "Đã tải lại màn hình rồi ạ!" else "Em chưa thực hiện tải lại được ạ.", shouldAutoMinimize = ok)
        }

        // 6F2-C. Chọn kết quả / mục theo số thứ tự ("chọn kết quả đầu tiên", "chọn mục thứ 2", "chọn bài số 3")
        val isOrdinalSelect = listOf(
            "chọn kết quả", "bấm kết quả", "mở kết quả",
            "chọn mục", "chọn cái", "chọn dòng", "chọn bài thứ", "chọn số "
        ).any { lower.contains(it) }
        if (isOrdinalSelect) {
            val ord = when {
                lower.contains("đầu tiên") || lower.contains("thứ nhất") || lower.contains("số 1") || lower.contains("số một") -> 1
                lower.contains("thứ hai") || lower.contains("thứ 2") || lower.contains("số 2") -> 2
                lower.contains("thứ ba") || lower.contains("thứ 3") || lower.contains("số 3") -> 3
                lower.contains("thứ tư") || lower.contains("thứ 4") || lower.contains("số 4") -> 4
                lower.contains("thứ năm") || lower.contains("thứ 5") || lower.contains("số 5") -> 5
                lower.contains("thứ sáu") || lower.contains("thứ 6") || lower.contains("số 6") -> 6
                else -> parseSpokenInt(lower)?.takeIf { it in 1..6 }
            }
            if (ord != null) {
                val acc = OxproAccessibilityService.instance
                    ?: return CommandResult(true, "Anh bật Trợ năng Fadil-HUD trong Cài đặt để em chọn mục trên màn hình nhé!", shouldAutoMinimize = false)
                val picked = acc.clickVisibleItemByOrdinal(ord)
                return if (picked != null) {
                    CommandResult(true, "Dạ em đã chọn mục thứ $ord: $picked ạ!", shouldAutoMinimize = true)
                } else {
                    CommandResult(true, "Em chưa thấy mục thứ $ord có thể bấm trên màn hình lúc này ạ.", shouldAutoMinimize = false)
                }
            }
        }

        // 6F2-D. Điền chữ / tìm kiếm rảnh tay vào ô nhập liệu trên bất kỳ ứng dụng nào ("gõ ...", "nhập chữ ...", "điền vào ô tìm kiếm ...")
        if (lower.startsWith("gõ ") || lower.startsWith("nhập chữ ") || lower.startsWith("nhập văn bản ") ||
            lower.startsWith("điền chữ ") || lower.contains("gõ vào ô tìm kiếm") || lower.contains("điền vào ô tìm kiếm") ||
            lower.startsWith("tìm trên màn hình ")
        ) {
            val toType = extractQuery(
                text,
                listOf(
                    "gõ vào ô tìm kiếm", "điền vào ô tìm kiếm", "nhập văn bản", "nhập chữ",
                    "điền chữ", "tìm trên màn hình", "gõ chữ", "gõ"
                )
            )
            if (toType.isNotBlank()) {
                val acc = OxproAccessibilityService.instance
                    ?: return CommandResult(true, "Anh bật Trợ năng Fadil-HUD trong Cài đặt để em nhập chữ rảnh tay nhé!", shouldAutoMinimize = false)
                val ok = acc.typeTextIntoVisibleField(toType, autoSubmit = true)
                return CommandResult(
                    true,
                    if (ok) "Dạ em đã nhập \"$toType\" vào màn hình rồi ạ!" else "Em chưa thấy ô nhập liệu hoặc nút tìm kiếm nào đang hiện trên màn hình ạ.",
                    shouldAutoMinimize = ok
                )
            }
        }

        if (lower.contains("bỏ qua quảng cáo") || lower.startsWith("bấm ") || lower.startsWith("chạm vào ") || lower.startsWith("nhấn ")) {
            val targetBtn = if (lower.contains("bỏ qua quảng cáo")) {
                "bỏ qua quảng cáo"
            } else {
                extractQuery(text, listOf("bấm vào", "bấm", "chạm vào", "chạm", "nhấn vào", "nhấn", "nút"))
            }
            if (targetBtn.length >= 2) {
                val ok = OxproAccessibilityService.instance?.clickNodeBySpokenText(targetBtn) == true
                if (ok) {
                    return CommandResult(true, "Dạ em đã bấm $targetBtn rồi ạ!", shouldAutoMinimize = true)
                }
            }
        }

        // 6F3. Tắt / Đóng ứng dụng theo yêu cầu ("Tắt YouTube", "Đóng Zing MP3", "Tắt app này", "Đóng ứng dụng đang mở"...)
        if (lower.contains("tắt app này") || lower.contains("đóng app này") || lower.contains("thoát app này") ||
            lower.contains("tắt ứng dụng này") || lower.contains("đóng ứng dụng này") ||
            lower.contains("tắt ứng dụng đang mở") || lower.contains("đóng ứng dụng đang mở") ||
            lower.contains("tắt app đang mở") || lower.contains("đóng app đang mở")
        ) {
            val res = OxproSystemController.closeCurrentForegroundApp(context)
            return CommandResult(true, res.spokenReply, shouldAutoMinimize = res.shouldAutoMinimize)
        }

        if (lower.startsWith("tắt ") || lower.startsWith("đóng ") || lower.startsWith("thoát ") ||
            lower.contains(" tắt ") || lower.contains(" đóng ") || lower.contains(" thoát ")
        ) {
            val closeQuery = extractQuery(
                text,
                listOf("vinfast fadil", "fadil ơi", "fadil", "em ơi", "giúp anh", "giúp em", "giúp mình", "hãy", "hẳn", "ứng dụng", "app", "tắt", "đóng", "thoát", "đi", "luôn")
            )
            val blockedClose = listOf("đèn", "nhạc", "tiếng", "loa", "máy", "màn hình", "mic", "lắng nghe", "hiệu ứng", "tự động", "cảnh báo", "âm thanh", "wi-fi", "wifi", "bluetooth")
            if (closeQuery.length >= 2 && blockedClose.none { closeQuery.lowercase(Locale("vi", "VN")).startsWith(it) }) {
                val resolved = CarAppLauncher.resolveAppBySpokenName(context, closeQuery)
                if (resolved != null) {
                    val res = OxproSystemController.closeAppBySpokenName(context, closeQuery)
                    return CommandResult(true, res.spokenReply, shouldAutoMinimize = res.shouldAutoMinimize)
                }
            }
        }

        // 6G. Hỏi sổ xăng & tiền xăng tháng này (không cướp câu hỏi "nên đổ xăng gì", "đổ xăng 92 hay 95")
        val isFuelAdviceQuestion = listOf("xăng gì", "xăng nào", "92", "95", "mấy lít", "bao nhiêu lít", "tìm cây xăng").any { lower.contains(it) }
        if (!isFuelAdviceQuestion && (lower.contains("sổ xăng") || lower.contains("tiền xăng") || lower.contains("tháng này đổ") || lower.contains("ghi đổ xăng"))) {
            val prefs = PrefsManager(context)
            val ledger = FuelLedgerRepository(context)
            val monthVnd = ledger.getCurrentMonthTotalVnd()
            val veStr = String.format(Locale.US, "%.2f", prefs.fuelVeMultiplier).replace(".", " phẩy ")
            val reply = if (monthVnd > 0L) {
                val kVnd = monthVnd / 1000L
                "Tháng này mình đã đổ hết $kVnd nghìn tiền xăng rồi đó ạ. Hệ số hiệu chỉnh tiêu hao VE hiện đang là $veStr."
            } else {
                "Tháng này chưa thấy ghi lần đổ xăng nào cả. Khi nào đổ xong bấm Sổ tháng trên màn hình chính để em theo dõi giúp nhé!"
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        // 6H. Trí nhớ lịch sử mở máy, Bật/tắt lắng nghe (đố vui & tâm sự chuyển xuống OfflineVietnameseBrain đa lượt thông minh hơn)
        if (lower.contains("fadil nhớ gì") || lower.contains("hôm nay đi mấy chuyến") || lower.contains("mở máy mấy lần")) {
            val driver = PrefsManager(context).resolveActiveOwnerName(context)
            val reply = CompanionMemoryStore(context).buildMemorySummaryReply(driver)
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }
        if (lower.contains("bạn đồng hành") || lower.contains("lắng nghe không gian")) {
            val prefs = PrefsManager(context)
            val turnOn = lower.contains("bật") || lower.contains("mở")
            val turnOff = lower.contains("tắt")
            if (turnOn || turnOff) {
                if (lower.contains("lắng nghe")) prefs.ambientMicWatchEnabled = turnOn else prefs.companionModeEnabled = turnOn
                context.startService(Intent(context, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_REFRESH_PREFS))
                val reply = if (turnOn) "Dạ em đã bật chế độ lắng nghe thông minh để đồng hành cùng ${prefs.driverName} rồi ạ!" else "Dạ em tạm tắt chế độ tự gợi chuyện, cần gì cứ gọi em nhé!"
                return CommandResult(true, reply, shouldAutoMinimize = true)
            }
        }

        // 7. Hỏi thông số cảm biến trực tiếp (nhiệt độ nước / ắc quy hiện tại);
        //    câu hỏi sức khỏe tổng quát ("xe khỏe không", "tình trạng xe", "kiểm tra xe") chuyển xuống OfflineVietnameseBrain
        //    để kết hợp cả bệnh vừa cảnh báo + mức xăng + lịch bảo dưỡng + gợi ý kỹ thuật!
        val isSpecQuestion = listOf("chuẩn", "loại nào", "bao nhiêu là", "mấy vôn là", "thay loại", "thay bình").any { lower.contains(it) }
        val isEngineOrStatusQuery = listOf(
            "tình trạng máy", "tình trạng động cơ", "tình trạng xe",
            "kiểm tra máy", "kiểm tra động cơ", "kiểm tra xe",
            "máy móc", "máy khỏe không", "máy ổn không", "máy có sao không", "máy thế nào", "động cơ thế nào",
            "thông số máy", "thông số xe", "nhiệt độ nước", "ắc quy bao nhiêu", "điện áp bao nhiêu"
        ).any { lower.contains(it) }
        if (!isSpecQuestion && isEngineOrStatusQuery) {
            return CommandResult(true, buildVehicleStatusReply(telemetry), shouldAutoMinimize = false)
        }

        // 8. Mở Camera 360 (OXPRO X360 / FYT / UIS7862 AVM) & Camera hành trình (DVR)
        if (!lower.contains("tắt") && !lower.contains("đóng") && !lower.contains("thoát") && listOf(
                "cam 360", "camera 360", "cam ba sau", "cam ba trăm sáu", "cam ba sáu mươi", "xem toàn cảnh", "mở toàn cảnh", "bật toàn cảnh", "toàn cảnh 360", "ứng dụng 360", "app 360", "xem 360",
                "mở cam trước", "mở cam sau", "mở cam trái", "mở cam phải", "bật cam trước", "bật cam sau"
            ).any { lower.contains(it) }
        ) {
            val res = CarAppLauncher.openCamera360(context)
            val msg = if (res.opened) {
                "Dạ em mở ${res.appLabel} ngay ạ!"
            } else {
                "Em đã gửi lệnh mở Camera 360 rồi, nếu chưa hiện thì kiểm tra lại tên app 360 trên màn OXPRO giúp em nhé!"
            }
            return CommandResult(true, msg, shouldAutoMinimize = res.opened)
        }

        if (listOf("cam hành trình", "camera hành trình", "mở dvr", "bật dvr", "mở dashcam").any { lower.contains(it) }) {
            val res = CarAppLauncher.openDashcam(context)
            val msg = if (res.opened) "Đang mở ${res.appLabel}." else "Chưa tìm thấy ứng dụng Camera hành trình trên màn hình xe."
            return CommandResult(true, msg, shouldAutoMinimize = res.opened)
        }

        // 9. Radio FM, CarPlay / Android Auto, Độ sáng màn hình & Về màn hình chính
        if (listOf("mở radio", "bật radio", "nghe radio", "mở đài fm", "bật đài fm").any { lower.contains(it) }) {
            val res = CarAppLauncher.openRadio(context)
            val msg = if (res.opened) "Đang mở ${res.appLabel}." else "Chưa tìm thấy ứng dụng Radio FM trên màn hình."
            return CommandResult(true, msg, shouldAutoMinimize = res.opened)
        }
        if (listOf("mở carplay", "mở zlink", "mở carlink", "mở android auto").any { lower.contains(it) }) {
            val res = CarAppLauncher.openCarPlay(context)
            val msg = if (res.opened) "Đang mở ${res.appLabel}." else "Chưa tìm thấy ứng dụng CarPlay hoặc ZLink trên màn hình."
            return CommandResult(true, msg, shouldAutoMinimize = res.opened)
        }
        if (listOf("tăng độ sáng", "màn hình sáng lên", "sáng màn hình hơn", "chỉnh sáng lên").any { lower.contains(it) }) {
            return CommandResult(true, CarAppLauncher.adjustScreenBrightness(context, increase = true), shouldAutoMinimize = true)
        }
        if (listOf("giảm độ sáng", "màn hình tối lại", "tối màn hình bớt", "chỉnh tối lại").any { lower.contains(it) }) {
            return CommandResult(true, CarAppLauncher.adjustScreenBrightness(context, increase = false), shouldAutoMinimize = true)
        }
        if (listOf(
                "về màn hình chính", "ra màn hình chính", "về màn chính", "ra màn chính",
                "trở về màn hình chính", "quay lại màn hình chính", "quay về màn hình chính",
                "quay ra màn hình chính", "thoát ra màn hình chính", "về giao diện chính",
                "về trang chủ", "ra trang chủ", "trở về trang chủ", "trở lại trang chủ",
                "quay về trang chủ", "quay lại trang chủ", "thoát ra trang chủ",
                "về home", "ra home", "nút home", "bấm home", "ấn home", "màn hình chính"
            ).any { lower.contains(it) }) {
            val ok = CarAppLauncher.goHome(context)
            return CommandResult(true, if (ok) "Dạ em bấm nút Home về màn hình chính rồi ạ!" else "Không thể về màn hình chính lúc này ạ.", shouldAutoMinimize = ok)
        }

        // 10. Gọi nhanh theo số điện thoại trên đầu Bluetooth (mở trình quay số an toàn)
        if (lower.startsWith("gọi ") || lower.contains("gọi cho số") || lower.contains("gọi số")) {
            val digits = text.filter { it.isDigit() }
            if (digits.length >= 8) {
                val ok = CarAppLauncher.openDialer(context, digits)
                return CommandResult(
                    true,
                    if (ok) "Đang mở quay số $digits trên màn hình xe." else "Không mở được trình gọi điện.",
                    shouldAutoMinimize = ok
                )
            }
        }

        // 11. Hẹn giờ đếm ngược & nhắc việc nhanh trên xe (100% offline)
        if (lower.contains("hủy hẹn giờ") || lower.contains("tắt hẹn giờ") || lower.contains("xóa hẹn giờ")) {
            val n = CarAppLauncher.cancelAllVoiceTimers()
            val msg = if (n > 0) "Đã hủy $n lịch hẹn giờ đang chạy ạ." else "Hiện không có lịch hẹn giờ nào đang chạy ạ."
            return CommandResult(true, msg, shouldAutoMinimize = true)
        }
        if (listOf("hẹn giờ", "đếm ngược", "nhắc anh", "nhắc em", "nhắc tôi", "nhắc mình").any { lower.contains(it) }) {
            val timeMatch = REGEX_TIME_DURATION.find(lower)
            if (timeMatch != null) {
                val amount = timeMatch.groupValues[1].toLongOrNull() ?: 0L
                val unit = timeMatch.groupValues[2]
                val delayMs = when (unit) {
                    "giờ", "tiếng" -> amount * 3_600_000L
                    "phút" -> amount * 60_000L
                    else -> amount * 1_000L
                }
                if (delayMs in 5_000L..12 * 3_600_000L) {
                    val afterTime = text.substring(timeMatch.range.last + 1)
                        .trim()
                        .removePrefix("nữa").removePrefix("sau").removePrefix("thì").removePrefix("nhớ")
                        .trim(' ', ',', '.', '!')
                    val driver = PrefsManager(context).resolveActiveOwnerName(context)
                    CarAppLauncher.scheduleVoiceTimer(delayMs, afterTime, driver) { ringMsg ->
                        onAsyncStatus?.invoke("⏰ Hẹn giờ Fadil", ringMsg, true)
                    }
                    val notePart = if (afterTime.isNotBlank()) " để nhắc $afterTime" else ""
                    return CommandResult(true, "Dạ em đã đặt hẹn giờ $amount $unit nữa$notePart cho $driver rồi nhé!", shouldAutoMinimize = true)
                }
            }
        }

        // 12. Sổ ghi chú giọng nói nhanh trên xe (lưu / đọc lại / xóa)
        if (listOf("xóa ghi chú", "xóa hết ghi chú").any { lower.contains(it) }) {
            val n = CarAppLauncher.clearVoiceNotes(context)
            return CommandResult(true, if (n > 0) "Đã xóa toàn bộ $n ghi chú đã lưu ạ." else "Sổ ghi chú đang trống ạ.", shouldAutoMinimize = true)
        }
        if (listOf("đọc ghi chú", "xem ghi chú", "có ghi chú gì", "mở ghi chú").any { lower.contains(it) }) {
            val driver = PrefsManager(context).resolveActiveOwnerName(context)
            return CommandResult(true, CarAppLauncher.readVoiceNotesSummary(context, driver), shouldAutoMinimize = false)
        }
        if (listOf("ghi chú ", "lưu ghi chú ", "nhớ giúp anh ", "nhớ giúp em ", "nhớ giúp tôi ", "note lại ").any { lower.contains(it) }) {
            val noteBody = extractQuery(
                text,
                listOf("vinfast fadil", "fadil ơi", "fadil", "em ơi", "lưu ghi chú", "ghi chú", "nhớ giúp anh", "nhớ giúp em", "nhớ giúp tôi", "note lại")
            )
            if (noteBody.length >= 3) {
                CarAppLauncher.addVoiceNote(context, noteBody)
                return CommandResult(true, "Dạ em đã lưu ghi chú: $noteBody. Khi nào cần xem lại cứ bảo đọc ghi chú nhé!", shouldAutoMinimize = true)
            }
        }

        // 12B. Ghi sổ bảo dưỡng, đổ xăng, bơm lốp, giấy tờ & hỏi chỗ đỗ xe 100% bằng giọng nói (cho người hay quên)
        if (listOf("xe đỗ ở đâu", "đỗ xe ở đâu", "vị trí đỗ xe", "tìm xe đỗ", "chỗ đỗ xe").any { lower.contains(it) }) {
            val prefs = PrefsManager(context)
            val pLat = prefs.lastParkedLat
            val pLon = prefs.lastParkedLon
            val pTime = prefs.lastParkedTimeMs
            if (pLat != 0.0 && pLon != 0.0 && pTime > 0L) {
                val timeFmt = SimpleDateFormat("HH:mm 'ngày' dd/MM", Locale("vi", "VN")).format(Date(pTime))
                openNavigationSmart(context, "Vị trí đỗ xe Fadil", pLat, pLon, preferGoogleMaps = true)
                return CommandResult(true, "Dạ em đã ghim chỗ đỗ xe lúc $timeFmt rồi, đang mở bản đồ dẫn đường tới xe cho mình đây ạ!", shouldAutoMinimize = true)
            }
            return CommandResult(true, "Chưa có vị trí đỗ xe nào được ghim gần đây ạ. Khi nào tắt máy cuối chuyến em sẽ tự động ghim giúp mình nhé!", shouldAutoMinimize = false)
        }

        if (listOf("vừa thay dầu máy", "mới thay dầu máy", "đã thay dầu máy", "vừa thay nhớt", "mới thay nhớt", "đã thay nhớt").any { lower.contains(it) }) {
            val prefs = PrefsManager(context)
            prefs.lastOilChangeKm = prefs.totalOdoKm
            val nextKm = (prefs.totalOdoKm + prefs.oilIntervalKm).toInt()
            return CommandResult(true, "Dạ em đã ghi nhận vừa thay dầu máy ở mốc ${prefs.totalOdoKm.toInt()} cây số. Tới khoảng $nextKm cây em sẽ tự nhắc thay dầu tiếp nhé!", shouldAutoMinimize = true)
        }

        if (listOf("vừa thay dầu hộp số", "mới thay dầu hộp số", "đã thay dầu hộp số", "vừa thay dầu cvt", "mới thay dầu cvt").any { lower.contains(it) }) {
            val prefs = PrefsManager(context)
            prefs.lastCvtChangeKm = prefs.totalOdoKm
            val nextKm = (prefs.totalOdoKm + prefs.cvtIntervalKm).toInt()
            return CommandResult(true, "Dạ em đã lưu mốc thay dầu hộp số mới rồi ạ. Tới khoảng $nextKm cây số em sẽ tự nhắc nhé!", shouldAutoMinimize = true)
        }

        if (listOf("vừa bơm lốp", "mới bơm lốp", "đã bơm lốp", "vừa kiểm tra lốp", "mới kiểm tra lốp", "đã bơm bánh").any { lower.contains(it) }) {
            val prefs = PrefsManager(context)
            prefs.lastTireCheckMs = System.currentTimeMillis()
            return CommandResult(true, "Dạ em đã ghi nhận vừa kiểm tra áp suất lốp hôm nay. Sau 2 tuần nữa em sẽ tự nhắc mình kiểm tra lại nhé!", shouldAutoMinimize = true)
        }

        if ((lower.contains("vừa đổ") || lower.contains("mới đổ") || lower.contains("đã đổ")) && lower.contains("xăng")) {
            val prefs = PrefsManager(context)
            val vndMatch = REGEX_VOICE_FUEL_VND.find(lower)
            val litMatch = REGEX_VOICE_FUEL_LITER.find(lower)
            var totalVnd = 0L
            var liters = 0.0
            if (vndMatch != null) {
                val num = vndMatch.groupValues[1].replace(',', '.').toDoubleOrNull() ?: 0.0
                val unit = vndMatch.groupValues[2]
                totalVnd = when (unit) {
                    "triệu" -> (num * 1_000_000.0).toLong()
                    "trăm" -> (num * 100_000.0).toLong()
                    else -> (num * 1_000.0).toLong()
                }
            }
            if (litMatch != null) {
                liters = litMatch.groupValues[1].replace(',', '.').toDoubleOrNull() ?: 0.0
            }
            val pricePerL = prefs.fuelPriceVndPerLiter.toDouble().coerceAtLeast(15_000.0)
            if (totalVnd > 0L && liters <= 0.0) liters = totalVnd / pricePerL
            if (liters > 0.0 && totalVnd <= 0L) totalVnd = (liters * pricePerL).toLong()
            if (totalVnd >= 20_000L && liters >= 1.0) {
                FuelLedgerRepository(context).addFillUp(prefs, liters, totalVnd, prefs.totalOdoKm.toDouble(), "Ghi bằng giọng nói")
                val litStr = String.format(Locale.US, "%.1f", liters)
                return CommandResult(true, "Dạ em đã ghi sổ đổ ${totalVnd / 1000} nghìn (khoảng $litStr lít xăng) rồi ạ!", shouldAutoMinimize = true)
            }
        }

        if ((lower.contains("đăng kiểm") || lower.contains("bảo hiểm")) && (lower.contains("đến") || lower.contains("hạn") || lower.contains("ngày"))) {
            val dMatch = REGEX_VOICE_DATE.find(text)
            if (dMatch != null) {
                val dd = dMatch.groupValues[1].padStart(2, '0')
                val mm = dMatch.groupValues[2].padStart(2, '0')
                val rawYy = dMatch.groupValues[3]
                val yyyy = if (rawYy.length == 2) "20$rawYy" else rawYy
                val formatted = "$dd/$mm/$yyyy"
                val prefs = PrefsManager(context)
                return if (lower.contains("đăng kiểm")) {
                    prefs.inspectionDueDate = formatted
                    CommandResult(true, "Dạ em đã lưu hạn đăng kiểm mới là ngày $formatted, gần tới hạn em sẽ tự nhắc trước 15 ngày nhé!", shouldAutoMinimize = true)
                } else {
                    prefs.insuranceDueDate = formatted
                    CommandResult(true, "Dạ em đã lưu hạn bảo hiểm xe là ngày $formatted, gần tới hạn em sẽ tự nhắc trước nhé!", shouldAutoMinimize = true)
                }
            }
        }

        // 12C. Kịch bản Cứu hộ cầm tay 3 bước siêu dễ hiểu (0ms Offline cho người không rành ô tô)
        if (listOf("xịt lốp", "thủng lốp", "nổ lốp", "bể bánh", "lủng lốp").any { lower.contains(it) }) {
            return CommandResult(
                true,
                "Bình tĩnh nhé! Bước 1: giữ chặt vô lăng, tuyệt đối không phanh gấp, bật đèn tam giác đỏ rồi tấp từ từ vào lề bằng phẳng. Bước 2: về số P, kéo phanh tay. Bước 3: nếu cần em tìm tiệm vá lốp gần nhất thì cứ nói tìm tiệm vá lốp nhé!",
                shouldAutoMinimize = false
            )
        }
        if (listOf("không đề được", "không nổ máy được", "đề không nổ", "hết bình", "chết bình").any { lower.contains(it) }) {
            return CommandResult(
                true,
                "Mình kiểm tra 3 bước nhanh nhé! Bước 1: xem cần số đã ở đúng chữ P chưa và đạp chặt chân phanh khi đề. Bước 2: tắt hết đèn pha và điều hòa rồi đề lại. Bước 3: nếu chỉ nghe tiếng tạch tạch là bình điện yếu rồi, mình cần gọi thợ câu bình hoặc cứu hộ ạ!",
                shouldAutoMinimize = false
            )
        }
        if (listOf("đèn vàng hình cái máy", "đèn hình cái máy", "nổi đèn vàng", "nổi đèn đỏ", "đèn cảnh báo đang sáng").any { lower.contains(it) }) {
            return CommandResult(
                true,
                "Quy tắc cực dễ nhớ: Đèn màu vàng (như hình cái máy) thì xe vẫn chạy chậm về nhà hoặc ra gara kiểm tra được. Còn nếu nổi đèn màu đỏ (hình nhiệt kế, bình dầu hoặc chấm than phanh) thì phải bật đèn tam giác, tấp lề tắt máy ngay kẻo hỏng động cơ nhé!",
                shouldAutoMinimize = false
            )
        }

        // 13. Mở bất kỳ ứng dụng nào đã cài trên màn hình Android ("mở Zalo", "mở Cài đặt", "mở VTVgo", "mở Facebook"...)
        val isStateQuestionNotAppOpen = listOf(
            "đang mở", "có mở", "nào mở", "mở chưa", "chưa mở", "đang bật", "có bật", "bật chưa",
            "cửa xe", "cốp xe", "cửa kính", "cửa sổ", "nắp capo"
        ).any { lower.contains(it) }
        if (!isStateQuestionNotAppOpen && (lower.startsWith("mở ") || lower.startsWith("bật ") || lower.contains(" mở ") || lower.contains(" bật "))) {
            val appQuery = extractQuery(
                text,
                listOf("vinfast fadil", "fadil ơi", "fadil", "em ơi", "ê", "này", "giúp anh", "giúp em", "giúp mình", "hãy", "ứng dụng", "app", "mở", "bật", "chạy")
            )
            val blockedPhrases = listOf("đèn", "nhạc", "bài", "video", "điều hòa", "cửa", "cốp", "kính", "máy")
            val qLowerCheck = appQuery.lowercase(Locale("vi", "VN"))
            if (appQuery.length >= 2 && blockedPhrases.none { qLowerCheck.startsWith(it) } &&
                !qLowerCheck.contains("cửa xe") && !qLowerCheck.contains("cốp xe")) {
                val qLow = appQuery.lowercase(Locale("vi", "VN"))
                if (qLow.contains("zing") || qLow.contains("mp3")) {
                    val ok = openZingMp3(context, "")
                    return CommandResult(
                        true,
                        if (ok) "Dạ em bật Zing MP3 chạy nền ngay đây ạ!" else "Chưa tìm thấy ứng dụng Zing MP3 trên màn hình xe ạ.",
                        shouldAutoMinimize = ok
                    )
                }
                val res = CarAppLauncher.openAppBySpokenName(context, appQuery)
                if (res.opened) {
                    return CommandResult(true, "Dạ em mở ${res.appLabel} ngay ạ!", shouldAutoMinimize = true)
                } else if (res.suggestedApps.isNotEmpty() && listOf("mở ứng dụng", "mở app", "bật ứng dụng", "bật app").any { lower.contains(it) }) {
                    val sugText = res.suggestedApps.joinToString(", ")
                    return CommandResult(
                        true,
                        "Em chưa thấy ứng dụng '$appQuery', gần giống nhất trên máy có: $sugText. Anh muốn mở ứng dụng nào ạ?",
                        shouldAutoMinimize = false
                    )
                }
            }
        }

        return CommandResult(false)
    }

    /**
     * Tách và thực thi các thẻ lệnh [CMD:TYPE:ARG] từ câu trả lời của Gemini Pro.
     * Trả về Pair(văn bản sạch để đọc TTS, có mở app khác hay không).
     */
    data class LiveToolExecutionResult(
        val ok: Boolean,
        val summary: String
    )

    /**
     * Thực thi Function Calling (toolCall) trực tiếp từ phiên Gemini Live WebSocket.
     * Tái sử dụng toàn bộ tầng điều khiển OXPRO X360 / Vietmap / Zing MP3 / YouTube / HUD sẵn có.
     */
    private val actionDedupeLock = Any()
    private val recentActionTimestamps = LinkedHashMap<String, Long>(24, 0.75f, true)
    @Volatile private var lastAnyActionExecutedMs: Long = 0L

    /**
     * Chống thực thi trùng lặp 2 lần cùng 1 ý định hành động tương đương trong cửa sổ thời gian ngắn
     * (ví dụ: Gemini Live toolCall vừa chạy xong -> phụ đề xác nhận lại chạy thêm lần 2, hoặc AI xuất 2 thẻ [CMD:...] tương đương).
     */
    private fun claimActionSlot(canonicalKey: String, windowMs: Long = 4_200L): Boolean {
        val now = System.currentTimeMillis()
        synchronized(actionDedupeLock) {
            val prev = recentActionTimestamps[canonicalKey]
            if (prev != null && (now - prev) < windowMs) {
                return false
            }
            recentActionTimestamps[canonicalKey] = now
            lastAnyActionExecutedMs = now
            while (recentActionTimestamps.size > 24) {
                recentActionTimestamps.entries.iterator().let { it.next(); it.remove() }
            }
            return true
        }
    }

    private fun canonicalKeyForCmd(cmdType: String, arg: String): Pair<String, Long> {
        val upArg = arg.trim().uppercase(Locale.ROOT)
        return when (cmdType) {
            "ZING", "ZING_MP3", "MUSIC", "YT", "YOUTUBE", "YOUTUBE_SEARCH" -> "MUSIC_PLAY" to 4_500L
            "VIETMAP", "MAP", "MAPS", "GOOGLE_MAPS", "NAV", "NAVIGATION" -> "NAV_TO" to 4_500L
            "LED" -> "LED_SET" to 4_000L
            "MOOD" -> "MOOD_SET" to 4_000L
            "CAM360", "CAMERA360" -> "CAM360" to 4_000L
            "HOME", "GO_HOME" -> "SYS_HOME" to 3_500L
            "BACK" -> "SYS_BACK" to 1_500L
            "SCREEN_OFF" -> "SYS_SCREEN_OFF" to 4_000L
            "CLEAN_RAM" -> "SYS_CLEAN_RAM" to 4_000L
            "CLOSE_CURRENT" -> "APP_CLOSE_CUR" to 3_000L
            "CLOSE_APP", "CLOSE" -> "APP_CLOSE:${upArg.take(24)}" to 3_500L
            "OPEN_APP", "OPEN", "APP" -> {
                when {
                    upArg.contains("360") || upArg.contains("AVM") -> "CAM360" to 4_000L
                    upArg.contains("ZING") || upArg.contains("MP3") -> "MUSIC_PLAY" to 4_500L
                    upArg.contains("VIETMAP") || upArg.contains("MAP") -> "NAV_TO" to 4_500L
                    else -> "APP_OPEN:${upArg.take(24)}" to 4_000L
                }
            }
            "NEXT" -> "MEDIA_NEXT" to 1_500L
            "PREV", "PREVIOUS" -> "MEDIA_PREV" to 1_500L
            "PAUSE" -> "MEDIA_PAUSE" to 2_500L
            "PLAY" -> "MEDIA_PLAY" to 2_500L
            "VOL_UP" -> "VOL_UP" to 1_200L
            "VOL_DOWN" -> "VOL_DOWN" to 1_200L
            "VOL_SET" -> "VOL_SET:$upArg" to 3_000L
            "MEDIA", "VOLUME" -> {
                when {
                    upArg == "NEXT" -> "MEDIA_NEXT" to 1_500L
                    upArg == "PREV" || upArg == "PREVIOUS" -> "MEDIA_PREV" to 1_500L
                    upArg == "PAUSE" || upArg == "STOP" -> "MEDIA_PAUSE" to 2_500L
                    upArg == "PLAY" || upArg == "RESUME" -> "MEDIA_PLAY" to 2_500L
                    upArg == "VOL_UP" || upArg == "UP" -> "VOL_UP" to 1_200L
                    upArg == "VOL_DOWN" || upArg == "DOWN" -> "VOL_DOWN" to 1_200L
                    else -> "VOL_SET:$upArg" to 3_000L
                }
            }
            "OXPRO" -> "OXPRO:$upArg" to 3_000L
            "HUM" -> "HUM_PLAY" to 4_500L
            else -> "CMD:$cmdType" to 3_000L
        }
    }

    private fun canonicalKeyForLiveTool(name: String, args: JSONObject): Pair<String, Long> {
        return when (name) {
            "play_music", "play_zing", "play_youtube" -> "MUSIC_PLAY" to 4_500L
            "navigate_to", "open_navigation" -> "NAV_TO" to 4_500L
            "control_led", "toggle_led", "set_led" -> "LED_SET" to 4_000L
            "set_mood", "apply_mood" -> "MOOD_SET" to 4_000L
            "open_camera_360" -> "CAM360" to 4_000L
            "open_app" -> {
                val app = args.optString("app_name", args.optString("name", "")).trim().uppercase(Locale.ROOT)
                when {
                    app.contains("360") || app.contains("AVM") -> "CAM360" to 4_000L
                    app.contains("ZING") || app.contains("MP3") -> "MUSIC_PLAY" to 4_500L
                    app.contains("VIETMAP") || app.contains("MAP") -> "NAV_TO" to 4_500L
                    else -> "APP_OPEN:${app.take(24)}" to 4_000L
                }
            }
            "close_app" -> "APP_CLOSE:${args.optString("app_name", "").trim().uppercase(Locale.ROOT).take(24)}" to 3_500L
            "control_media" -> {
                val act = args.optString("action", "").trim().uppercase(Locale.ROOT)
                "MEDIA_$act" to if (act in setOf("PAUSE", "STOP", "PLAY", "RESUME")) 2_500L else 1_500L
            }
            "adjust_volume", "set_volume" -> {
                val act = args.optString("action", args.optString("level", "")).trim().uppercase(Locale.ROOT)
                "VOL_$act" to 1_500L
            }
            else -> "LIVE:$name" to 3_500L
        }
    }

    fun executeLiveToolCall(
        context: Context,
        toolName: String,
        args: JSONObject?,
        speakerName: String? = null
    ): LiveToolExecutionResult {
        val safeArgs = args ?: JSONObject()
        val name = toolName.trim().lowercase(Locale.ROOT)
        val (dedupeKey, dedupeWin) = canonicalKeyForLiveTool(name, safeArgs)
        if (!claimActionSlot(dedupeKey, dedupeWin)) {
            return LiveToolExecutionResult(true, "Đã thực hiện thao tác này rồi.")
        }
        return runCatching {
            when (name) {
                "navigate_to" -> {
                    val dest = safeArgs.optString("destination", "").trim()
                    val appPref = safeArgs.optString("app", "").trim().lowercase(Locale.ROOT)
                    val overrideMode: String? = when {
                        appPref.contains("google") || appPref == "gmaps" -> "GOOGLE_MAPS"
                        appPref.contains("s2") || appPref.contains("s1") -> "VIETMAP_S2"
                        appPref.contains("vietmap") -> "VIETMAP_LIVE"
                        appPref.contains("gofa") -> "GOFA"
                        appPref.contains("navitel") -> "NAVITEL"
                        else -> null
                    }
                    val preferGmaps = overrideMode == "GOOGLE_MAPS"
                    if (dest.isBlank()) {
                        val resolved = CarAppLauncher.resolvePreferredNavPackage(context, overrideMode)
                        val opened = if (resolved != null) {
                            val launch = context.packageManager.getLaunchIntentForPackage(resolved.first)?.apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            launch != null && tryStartActivity(context, launch)
                        } else {
                            openVietmap(context)
                        }
                        if (opened) {
                            LiveToolExecutionResult(true, "Đã mở ${resolved?.second ?: "Vietmap Live"}.")
                        } else {
                            LiveToolExecutionResult(false, "Không tìm thấy ứng dụng bản đồ yêu cầu trên màn hình.")
                        }
                    } else {
                        val appCtx = context.applicationContext
                        val found = if (OnlineQuickLookupEngine.isOnline(appCtx)) {
                            runCatching { OnlineQuickLookupEngine.findNearestPlace(appCtx, dest, preferNearby = false) }.getOrNull()
                        } else null
                        val navLabel = if (found != null && found.shortAddress.isNotBlank() && !found.name.contains(found.shortAddress, ignoreCase = true)) {
                            "${found.name}, ${found.shortAddress}"
                        } else {
                            found?.name ?: dest
                        }
                        val used = openNavigationSmart(appCtx, navLabel, found?.lat, found?.lon, preferGoogleMaps = preferGmaps, explicitNavMode = overrideMode)
                        if (used != null) {
                            val addrNote = if (found != null && found.shortAddress.isNotBlank()) " (${found.shortAddress})" else ""
                            LiveToolExecutionResult(true, "Đã tìm trên Google và mở $used dẫn đường tới ${found?.name ?: dest}$addrNote.")
                        } else {
                            LiveToolExecutionResult(false, "Không mở được ứng dụng dẫn đường tới $dest.")
                        }
                    }
                }

                "play_media" -> {
                    val query = safeArgs.optString("query", "").trim()
                    val appPref = safeArgs.optString("app", "").trim().lowercase(Locale.ROOT)
                    val preferYt = appPref.contains("youtube") || appPref == "yt"
                    val preferZing = appPref.contains("zing")
                    val preferSpotify = appPref.contains("spotify")
                    val used = playMusicLikeKiki(
                        context = context,
                        query = query,
                        preferYouTube = preferYt,
                        preferZing = preferZing,
                        preferSpotify = preferSpotify
                    )
                    if (used != null) {
                        val label = if (query.isNotBlank()) "Đã mở $used phát $query." else "Đã mở $used."
                        LiveToolExecutionResult(true, label)
                    } else {
                        LiveToolExecutionResult(false, "Không tìm thấy ứng dụng nghe nhạc/video phù hợp trên màn hình.")
                    }
                }

                "control_media" -> {
                    val action = safeArgs.optString("action", "").trim().uppercase(Locale.ROOT)
                    when (action) {
                        "NEXT" -> {
                            sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
                            LiveToolExecutionResult(true, "Đã chuyển sang bài tiếp theo.")
                        }
                        "PREV" -> {
                            sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                            LiveToolExecutionResult(true, "Đã quay lại bài trước.")
                        }
                        "PAUSE" -> {
                            sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
                            LiveToolExecutionResult(true, "Đã tạm dừng phát nhạc.")
                        }
                        "PLAY" -> {
                            sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
                            LiveToolExecutionResult(true, "Đã tiếp tục phát nhạc.")
                        }
                        "VOL_UP" -> {
                            adjustMusicVolume(context, AudioManager.ADJUST_RAISE, 2)
                            LiveToolExecutionResult(true, "Đã tăng âm lượng.")
                        }
                        "VOL_DOWN" -> {
                            adjustMusicVolume(context, AudioManager.ADJUST_LOWER, 2)
                            LiveToolExecutionResult(true, "Đã giảm âm lượng.")
                        }
                        else -> LiveToolExecutionResult(false, "Lệnh media không hợp lệ: $action")
                    }
                }

                "control_hud_and_led" -> {
                    val ledArg = safeArgs.optString("led", "").trim().uppercase(Locale.ROOT)
                    val moodArg = safeArgs.optString("mood", "").trim().uppercase(Locale.ROOT)
                    val notes = mutableListOf<String>()
                    if (ledArg == "ON" || ledArg == "OFF") {
                        val prefs = PrefsManager(context)
                        prefs.edgeLedEnabled = (ledArg == "ON")
                        runCatching {
                            context.startService(
                                Intent(context, ObdForegroundService::class.java)
                                    .setAction(ObdForegroundService.ACTION_REFRESH_PREFS)
                            )
                        }
                        notes.add(if (ledArg == "ON") "đã bật đèn viền LED" else "đã tắt đèn viền LED")
                    }
                    if (moodArg.isNotBlank()) {
                        val mood = when (moodArg) {
                            "MOUNTAIN", "SPORT" -> DriveMood.MOUNTAIN
                            "NIGHT", "NIGHT_CALM" -> DriveMood.NIGHT_CALM
                            else -> DriveMood.CHILL
                        }
                        applyMoodCommand(context, mood)
                        notes.add("đã chuyển chế độ khoang lái sang ${mood.name}")
                    }
                    if (notes.isNotEmpty()) {
                        LiveToolExecutionResult(true, notes.joinToString(" và ") + ".")
                    } else {
                        LiveToolExecutionResult(false, "Chưa có tham số LED hoặc chế độ khoang lái hợp lệ.")
                    }
                }

                "control_head_unit" -> {
                    val action = safeArgs.optString("action", "").trim().uppercase(Locale.ROOT)
                    val appName = safeArgs.optString("app_name", "").trim()
                    when (action) {
                        "HOME" -> {
                            CarAppLauncher.goHome(context)
                            LiveToolExecutionResult(true, "Đã về màn hình chính.")
                        }
                        "BACK" -> {
                            val ok = OxproAccessibilityService.instance?.performBackAction() == true
                            LiveToolExecutionResult(ok, if (ok) "Đã quay lại trang trước." else "Cần bật Trợ năng OXPRO để thao tác quay lại.")
                        }
                        "RECENTS" -> {
                            val ok = OxproAccessibilityService.instance?.performRecentsAction() == true
                            LiveToolExecutionResult(ok, if (ok) "Đã mở màn hình đa nhiệm." else "Cần bật Trợ năng OXPRO để mở đa nhiệm.")
                        }
                        "SPLIT" -> {
                            val ok = OxproAccessibilityService.instance?.performSplitScreenAction() == true
                            LiveToolExecutionResult(ok, if (ok) "Đã kích hoạt chia đôi màn hình." else "Cần bật Trợ năng OXPRO để chia đôi màn hình.")
                        }
                        "NOTIF" -> {
                            val ok = OxproAccessibilityService.instance?.performNotificationsAction() == true
                            LiveToolExecutionResult(ok, if (ok) "Đã kéo thanh thông báo." else "Cần bật Trợ năng OXPRO để mở thông báo.")
                        }
                        "SCREENSHOT" -> {
                            val ok = OxproAccessibilityService.instance?.performScreenshotAction() == true
                            LiveToolExecutionResult(ok, if (ok) "Đã chụp ảnh màn hình." else "Cần bật Trợ năng OXPRO để chụp màn hình.")
                        }
                        "CLEAN_RAM" -> {
                            OxproSystemController.cleanHeadUnitRam(context)
                            LiveToolExecutionResult(true, "Đã dọn dẹp RAM cho đầu OXPRO.")
                        }
                        "SCREEN_OFF" -> {
                            OxproSystemController.turnOffScreen(context)
                            LiveToolExecutionResult(true, "Đã tắt màn hình đầu OXPRO.")
                        }
                        "BRIGHTNESS_UP" -> {
                            CarAppLauncher.adjustScreenBrightness(context, increase = true)
                            LiveToolExecutionResult(true, "Đã tăng độ sáng màn hình.")
                        }
                        "BRIGHTNESS_DOWN" -> {
                            CarAppLauncher.adjustScreenBrightness(context, increase = false)
                            LiveToolExecutionResult(true, "Đã giảm độ sáng màn hình.")
                        }
                        "CLOSE_CURRENT" -> {
                            OxproSystemController.closeCurrentForegroundApp(context)
                            LiveToolExecutionResult(true, "Đã đóng ứng dụng hiện tại.")
                        }
                        "CLOSE_APP" -> {
                            if (appName.length >= 2) {
                                OxproSystemController.closeAppBySpokenName(context, appName)
                                LiveToolExecutionResult(true, "Đã đóng ứng dụng $appName.")
                            } else {
                                LiveToolExecutionResult(false, "Thiếu tên ứng dụng cần đóng.")
                            }
                        }
                        else -> LiveToolExecutionResult(false, "Thao tác màn hình không hỗ trợ: $action")
                    }
                }

                "open_app" -> {
                    val appName = safeArgs.optString("app_name", "").trim()
                    val appLow = appName.lowercase(Locale("vi", "VN"))
                    if (appName.length < 2) {
                        LiveToolExecutionResult(false, "Thiếu tên ứng dụng cần mở.")
                    } else if (appLow.contains("zing") || appLow.contains("mp3")) {
                        val ok = openZingMp3(context, "")
                        if (ok) LiveToolExecutionResult(true, "Đã bật Zing MP3 phát chạy nền.")
                        else LiveToolExecutionResult(false, "Chưa tìm thấy Zing MP3 trên màn hình đầu OXPRO.")
                    } else {
                        val res = CarAppLauncher.openAppBySpokenName(context, appName)
                        if (res.opened) {
                            LiveToolExecutionResult(true, "Đã mở ứng dụng ${res.appLabel}.")
                        } else {
                            LiveToolExecutionResult(false, "Không tìm thấy ứng dụng '$appName' trên màn hình đầu OXPRO.")
                        }
                    }
                }

                "save_memory_or_note" -> {
                    val kind = safeArgs.optString("kind", "NOTE").trim().uppercase(Locale.ROOT)
                    val content = safeArgs.optString("content", "").trim()
                    if (content.length < 2) {
                        LiveToolExecutionResult(false, "Nội dung cần lưu quá ngắn.")
                    } else {
                        val targetSpk = speakerName?.trim()?.takeIf { it.isNotBlank() }
                            ?: PrefsManager(context).resolveActiveOwnerName(context)
                        val store = CompanionMemoryStore(context)
                        when (kind) {
                            "LIKE" -> {
                                store.addUserLike(content)
                                store.addSpeakerMemory(targetSpk, "Thích $content", importance = 4)
                                LiveToolExecutionResult(true, "Đã ghi nhớ sở thích: $content.")
                            }
                            "MEMORY" -> {
                                store.addSpeakerMemory(targetSpk, content, importance = 4)
                                LiveToolExecutionResult(true, "Đã lưu vào trí nhớ của $targetSpk: $content.")
                            }
                            else -> {
                                store.addQuickNote(content)
                                LiveToolExecutionResult(true, "Đã lưu ghi chú: $content.")
                            }
                        }
                    }
                }

                else -> LiveToolExecutionResult(false, "Chưa hỗ trợ công cụ '$name'.")
            }
        }.getOrElse { err ->
            LiveToolExecutionResult(false, "Lỗi khi thực thi lệnh $name: ${err.message ?: "không rõ"}")
        }.also { toolRes ->
            RuntimeHealthMonitor.recordCommandVerification(
                context = context,
                rawCommand = "LIVE_TOOL:$name($safeArgs)",
                normalizedCommand = name,
                success = toolRes.ok,
                detail = toolRes.summary
            )
        }
    }

    fun processGeminiResponseAndExecute(
        context: Context,
        rawReply: String,
        speakerName: String? = null,
        skipActionExecution: Boolean = false
    ): Pair<String, Boolean> {
        val cleanOnly = rawReply
            .replace(CMD_REGEX, "")
            .replace(REGEX_MD_CHARS, "")
            .replace(REGEX_WHITESPACE, " ")
            .trim()
        if (skipActionExecution) {
            return cleanOnly to false
        }
        var executedExternalApp = false
        var executedAnyAction = false
        val executedKeysThisReply = mutableSetOf<String>()
        val matches = CMD_REGEX.findAll(rawReply).toList()
        for (m in matches) {
            val cmdType = m.groupValues[1].trim().uppercase(Locale.ROOT)
            val arg = m.groupValues[2].trim()
            val isMetaTag = cmdType in setOf("NOTE", "LIKE", "MEM", "MEMORY")
            if (!isMetaTag) {
                val (dedupeKey, dedupeWin) = canonicalKeyForCmd(cmdType, arg)
                if (!executedKeysThisReply.add(dedupeKey) || !claimActionSlot(dedupeKey, dedupeWin)) {
                    executedAnyAction = true
                    continue
                }
            }
            when (cmdType) {
                "ZING", "ZING_MP3", "MUSIC" -> {
                    if (openZingMp3(context, arg)) { executedExternalApp = true; executedAnyAction = true }
                }
                "YT", "YOUTUBE", "YOUTUBE_SEARCH" -> {
                    if (openYouTube(context, arg)) { executedExternalApp = true; executedAnyAction = true }
                }
                "VIETMAP" -> {
                    val ok = if (arg.isNotBlank()) {
                        openNavigation(context, arg, preferGoogleMaps = false) || openVietmap(context)
                    } else {
                        openVietmap(context)
                    }
                    if (ok) { executedExternalApp = true; executedAnyAction = true }
                }
                "MAP", "MAPS", "GOOGLE_MAPS" -> {
                    val ok = if (arg.isNotBlank()) {
                        // Chỉ ép Google Maps nếu người dùng thực sự muốn mở Google Maps; còn AI tag MAP chung -> tôn trọng app dẫn đường ưa thích (Vietmap Live) + tìm tọa độ thật!
                        val forceGmaps = cmdType == "GOOGLE_MAPS"
                        openNavigation(context, arg, preferGoogleMaps = forceGmaps)
                    } else {
                        CarAppLauncher.openAppBySpokenName(context, "google maps").opened
                    }
                    if (ok) { executedExternalApp = true; executedAnyAction = true }
                }
                "NAV", "NAVIGATION" -> {
                    if (arg.isNotBlank() && openNavigation(context, arg, preferGoogleMaps = false)) { executedExternalApp = true; executedAnyAction = true }
                }
                "MEDIA", "VOLUME" -> {
                    val upArg = arg.uppercase(Locale.ROOT)
                    when {
                        upArg == "NEXT" -> { sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT); executedAnyAction = true }
                        upArg == "PREV" || upArg == "PREVIOUS" -> { sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS); executedAnyAction = true }
                        upArg == "PAUSE" || upArg == "STOP" -> { sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE); executedAnyAction = true }
                        upArg == "PLAY" || upArg == "RESUME" -> { sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY); executedAnyAction = true }
                        upArg == "VOL_UP" || upArg == "UP" -> { adjustMusicVolume(context, AudioManager.ADJUST_RAISE, 2); executedAnyAction = true }
                        upArg == "VOL_DOWN" || upArg == "DOWN" -> { adjustMusicVolume(context, AudioManager.ADJUST_LOWER, 2); executedAnyAction = true }
                        upArg.startsWith("VOL_SET:") -> {
                            val target = upArg.substringAfter(":").trim().toIntOrNull()
                            if (target != null) { setExactMusicVolumeLevel(context, target); executedAnyAction = true }
                        }
                        upArg.toIntOrNull() != null -> {
                            setExactMusicVolumeLevel(context, upArg.toInt()); executedAnyAction = true
                        }
                    }
                }
                "NEXT" -> { sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT); executedAnyAction = true }
                "PREV", "PREVIOUS" -> { sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS); executedAnyAction = true }
                "PAUSE" -> { sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE); executedAnyAction = true }
                "PLAY" -> { sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY); executedAnyAction = true }
                "VOL_UP" -> { adjustMusicVolume(context, AudioManager.ADJUST_RAISE, 2); executedAnyAction = true }
                "VOL_DOWN" -> { adjustMusicVolume(context, AudioManager.ADJUST_LOWER, 2); executedAnyAction = true }
                "VOL_SET" -> {
                    val target = arg.trim().toIntOrNull()
                    if (target != null) { setExactMusicVolumeLevel(context, target); executedAnyAction = true }
                }
                "MOOD" -> {
                    val mood = when (arg.uppercase(Locale.ROOT)) {
                        "MOUNTAIN", "SPORT" -> DriveMood.MOUNTAIN
                        "NIGHT", "NIGHT_CALM" -> DriveMood.NIGHT_CALM
                        else -> DriveMood.CHILL
                    }
                    applyMoodCommand(context, mood)
                    executedAnyAction = true
                }
                "LED" -> {
                    val prefs = PrefsManager(context)
                    prefs.edgeLedEnabled = arg.equals("ON", ignoreCase = true)
                    runCatching {
                        context.startService(
                            Intent(context, ObdForegroundService::class.java)
                                .setAction(ObdForegroundService.ACTION_REFRESH_PREFS)
                        )
                    }
                    executedAnyAction = true
                }
                "NOTE" -> {
                    if (arg.length >= 2) {
                        CompanionMemoryStore(context).addQuickNote(arg)
                    }
                }
                "LIKE" -> {
                    if (arg.length >= 2) {
                        CompanionMemoryStore(context).addUserLike(arg)
                        val targetSpk = speakerName?.trim()?.takeIf { it.isNotBlank() } ?: PrefsManager(context).resolveActiveOwnerName(context)
                        CompanionMemoryStore(context).addSpeakerMemory(targetSpk, "Thích $arg", importance = 4)
                    }
                }
                "MEM", "MEMORY" -> {
                    if (arg.length >= 4) {
                        val targetSpk = speakerName?.trim()?.takeIf { it.isNotBlank() } ?: PrefsManager(context).resolveActiveOwnerName(context)
                        CompanionMemoryStore(context).addSpeakerMemory(targetSpk, arg, importance = 4)
                    }
                }
                "CLOSE_APP", "CLOSE" -> {
                    if (arg.length >= 2) {
                        OxproSystemController.closeAppBySpokenName(context, arg)
                        executedExternalApp = true
                        executedAnyAction = true
                    }
                }
                "CLOSE_ALL", "CLOSE_ALL_APPS" -> {
                    OxproSystemController.closeAllRunningApps(context)
                    executedExternalApp = true
                    executedAnyAction = true
                }
                "CLOSE_CURRENT" -> {
                    OxproSystemController.closeCurrentForegroundApp(context)
                    executedExternalApp = true
                    executedAnyAction = true
                }
                "HOME", "GO_HOME" -> {
                    CarAppLauncher.goHome(context)
                    executedExternalApp = true
                    executedAnyAction = true
                }
                "BACK" -> {
                    OxproAccessibilityService.instance?.performBackAction()
                    executedExternalApp = true
                    executedAnyAction = true
                }
                "SCREEN_OFF" -> {
                    OxproSystemController.turnOffScreen(context)
                    executedExternalApp = true
                    executedAnyAction = true
                }
                "CLEAN_RAM" -> {
                    OxproSystemController.cleanHeadUnitRam(context)
                    executedAnyAction = true
                }
                "CAM360", "CAMERA360" -> {
                    if (CarAppLauncher.openCamera360(context).opened) { executedExternalApp = true; executedAnyAction = true }
                }
                "OPEN_APP", "OPEN", "APP" -> {
                    val argLow = arg.lowercase(Locale("vi", "VN"))
                    val opened = if (argLow.contains("360") || argLow.contains("avm") || argLow.contains("toàn cảnh")) {
                        CarAppLauncher.openCamera360(context).opened
                    } else if (argLow.contains("zing") || argLow.contains("mp3")) {
                        openZingMp3(context, "")
                    } else if (arg.length >= 2) {
                        CarAppLauncher.openAppBySpokenName(context, arg).opened
                    } else false
                    if (opened) { executedExternalApp = true; executedAnyAction = true }
                }
                "OXPRO" -> {
                    val up = arg.uppercase(Locale.ROOT)
                    when {
                        up == "HOME" -> { CarAppLauncher.goHome(context); executedExternalApp = true; executedAnyAction = true }
                        up == "BACK" -> { OxproAccessibilityService.instance?.performBackAction(); executedExternalApp = true; executedAnyAction = true }
                        up == "RECENTS" -> { OxproAccessibilityService.instance?.performRecentsAction(); executedExternalApp = true; executedAnyAction = true }
                        up == "SPLIT" -> { OxproAccessibilityService.instance?.performSplitScreenAction(); executedExternalApp = true; executedAnyAction = true }
                        up == "NOTIF" -> { OxproAccessibilityService.instance?.performNotificationsAction(); executedExternalApp = true; executedAnyAction = true }
                        up == "SCREENSHOT" -> { OxproAccessibilityService.instance?.performScreenshotAction(); executedAnyAction = true }
                        up == "CLEAN_RAM" -> { OxproSystemController.cleanHeadUnitRam(context); executedAnyAction = true }
                        up == "SCREEN_OFF" -> { OxproSystemController.turnOffScreen(context); executedExternalApp = true; executedAnyAction = true }
                        up == "BRIGHTNESS_UP" -> { CarAppLauncher.adjustScreenBrightness(context, increase = true); executedAnyAction = true }
                        up == "BRIGHTNESS_DOWN" -> { CarAppLauncher.adjustScreenBrightness(context, increase = false); executedAnyAction = true }
                        up.startsWith("CLICK:") -> {
                            val btn = arg.substringAfter(":").trim()
                            if (btn.isNotBlank()) { OxproAccessibilityService.instance?.clickNodeBySpokenText(btn); executedAnyAction = true }
                        }
                    }
                }
                "HUM" -> {
                    val upperArg = arg.uppercase(Locale.ROOT)
                    val style = when {
                        upperArg == "CHILL" || upperArg == "NIGHT" -> FadilMelodyHumEngine.HumStyle.CHILL_NIGHT
                        upperArg == "HAPPY" || upperArg == "POP" -> FadilMelodyHumEngine.HumStyle.HAPPY_CRUISE
                        upperArg == "TAY_BAC" || upperArg.isBlank() -> FadilMelodyHumEngine.HumStyle.TAY_BAC
                        else -> FadilMelodyHumEngine.HumStyle.CUSTOM_TEXT
                    }
                    // Đợi câu dẫn TTS đọc xong rồi mới bắt đầu ngân nga để không bị trùng AudioFocus
                    val spokenIntroLen = rawReply.replace(CMD_REGEX, "").trim().length
                    val delayMs = if (spokenIntroLen > 0) (spokenIntroLen * 65L + 450L).coerceIn(700L, 4_200L) else 0L
                    FadilMelodyHumEngine.playComposedHum(
                        context = context,
                        style = style,
                        customLyric = if (style == FadilMelodyHumEngine.HumStyle.CUSTOM_TEXT) arg else null,
                        startDelayMs = delayMs
                    )
                    executedAnyAction = true
                }
            }
        }
        val cleanText = rawReply
            .replace(CMD_REGEX, "")
            .replace(REGEX_MD_CHARS, "")
            .replace(REGEX_WHITESPACE, " ")
            .trim()
        // v3.55.24: Lưới an toàn toàn diện — nếu CHƯA có thao tác xe/app/nhạc nào thực sự chạy
        // (kể cả khi AI quên thẻ [CMD:...], chỉ gắn [CMD:MEM:...], hoặc dùng Gemini Live Native Audio),
        // tự đọc lại chính câu trả lời sạch của AI và thực thi thật (kèm fallback qua bộ 2.400 dòng tryHandleLocalCommand)!
        val ranActionVeryRecently = (System.currentTimeMillis() - lastAnyActionExecutedMs) < 5_000L
        if (!executedAnyAction && !ranActionVeryRecently && cleanText.isNotBlank()) {
            if (inferAndExecuteFromAiReply(context, cleanText)) {
                executedExternalApp = true
                executedAnyAction = true
            } else if (isFakeActionClaimWithoutExecution(cleanText)) {
                // Chặn dứt điểm AI "nói làm ảo" (báo đã mở/bật/tắt/gọi/giảm/tăng/dừng nhưng thực tế không có thao tác nào chạy!)
                return "Em chưa thực hiện được thao tác đó trên đầu xe — bạn nói rõ lại lệnh hoặc bấm trực tiếp giúp em nhé." to false
            }
        }
        return cleanText to executedExternalApp
    }

    /**
     * Suy luận & thực thi dự phòng trực tiếp từ câu trả lời xác nhận của AI khi AI hiểu đúng ý chủ xe
     * nhưng quên gắn thẻ [CMD:...] ở cuối câu (khắc phục dứt điểm tình trạng "nói mà không làm").
     */
    /**
     * Phát hiện câu trả lời của AI khẳng định đã thực hiện hành động điều khiển xe/app/nhạc
     * trong khi thực tế không có bất kỳ lệnh nào được thực thi.
     */
    private fun isFakeActionClaimWithoutExecution(aiReply: String): Boolean {
        val low = aiReply.lowercase(Locale("vi", "VN")).trim()
        if (low.length < 8 || low.endsWith("?")) return false
        val honestRefusals = listOf(
            "không thể", "chưa thể", "không hỗ trợ", "chưa hỗ trợ", "không tìm thấy",
            "chưa tìm thấy", "không mở được", "chưa mở được", "chưa kết nối", "không có quyền",
            "chưa có quyền", "chưa cài", "xin lỗi", "bạn thử tự", "anh thử tự", "cần kiểm tra"
        )
        if (honestRefusals.any { low.contains(it) }) return false
        val fakeClaims = listOf(
            "em đã mở ", "mình đã mở ", "đã mở ",
            "em đã bật ", "mình đã bật ", "đã bật ",
            "em đã tắt ", "mình đã tắt ", "đã tắt ",
            "em đã dừng ", "mình đã dừng ", "đã dừng ",
            "em đã chuyển ", "mình đã chuyển ", "đã chuyển bài",
            "em đã tăng ", "em đã giảm ", "đã chỉnh âm lượng",
            "em đã gọi ", "mình đã gọi ", "đã gọi cho ",
            "em đã gửi ", "mình đã gửi ", "đã nhắn cho ",
            "em mở ngay", "mở ngay cho", "em bật ngay", "em tắt ngay",
            "dạ em mở ", "dạ em bật ", "dạ em tắt ", "dạ em gọi ", "dạ em gửi ",
            "ok em mở ", "ok em bật ", "ok em tắt ", "vâng em mở ", "vâng em bật ", "vâng em tắt "
        )
        return fakeClaims.any { low.contains(it) }
    }

    private fun inferAndExecuteFromAiReply(context: Context, aiReply: String): Boolean {
        val trimmed = aiReply.trim()
        if (trimmed.length < 4 || trimmed.endsWith("?")) return false
        val low = trimmed.lowercase(Locale("vi", "VN"))
        // Bỏ qua nếu AI đang từ chối / báo lỗi / hỏi lại chủ xe
        val refusalOrQuestionTokens = listOf(
            "không thể", "chưa thể", "không hỗ trợ", "không tìm thấy", "không mở được",
            "xin lỗi", "rất tiếc", "anh thử tự", "bạn thử tự", "chưa có quyền", "không có quyền",
            "chưa cài", "anh có muốn", "chị có muốn", "bạn có muốn", "muốn em ", "không ạ", "nào ạ", "gì ạ"
        )
        if (refusalOrQuestionTokens.any { low.contains(it) }) return false

        // Chấp nhận mọi sắc thái xác nhận thực hiện tự nhiên của AI (Dạ, Vâng, Ok, Được ạ, Rồi, Em mở/bật/tắt/chuyển..., cho anh...)
        val actionConfirmCues = listOf(
            "dạ", "vâng", "ok", "được ạ", "rồi ạ", "rồi anh", "rồi chị", "ngay", "đây ạ",
            "nhé", "nha", "luôn", "đang ", "đã ", "vừa ", "sẽ ", "thực hiện",
            "em mở", "em bật", "em tắt", "em đưa", "em về", "em quay", "em lùi",
            "em chuyển", "em đổi", "em tăng", "em giảm", "em chỉnh", "em đặt", "em hạ",
            "em đóng", "em thoát", "em dọn", "em phát", "em chơi", "em dừng", "em tạm dừng",
            "em dẫn", "em chỉ đường", "em tìm", "em bấm", "em chụp", "em chia đôi",
            "cho anh", "cho chị", "cho bạn", "cho bác"
        )
        if (actionConfirmCues.none { low.contains(it) }) return false

        // Tầng A: Bắt trực tiếp các thao tác hay gặp nhất từ câu xác nhận của AI
        val directHandled = when {
            low.contains("màn hình chính") || low.contains("màn chính") || low.contains("về trang chủ") || low.contains("về home") -> {
                CarAppLauncher.goHome(context)
                true
            }
            low.contains("cam 360") || low.contains("camera 360") || low.contains("cam toàn cảnh") -> {
                CarAppLauncher.openCamera360(context).opened
            }
            low.contains("dẫn đường") || low.contains("chỉ đường") || low.contains("dẫn anh ") || low.contains("dẫn chị ") || low.contains("dẫn bạn ") || low.contains("dẫn bác ") || low.contains("dẫn ông ") || low.contains("dẫn bà ") -> {
                val dest = extractActionQuery(
                    trimmed,
                    listOf("dẫn đường đến ", "dẫn đường tới ", "dẫn đường đi ", "dẫn đường ra ", "dẫn anh đến ", "dẫn anh tới ", "dẫn anh ra ", "dẫn chị đến ", "dẫn chị tới ", "dẫn chị ra ", "dẫn bạn đến ", "dẫn bạn tới ", "dẫn bác đến ", "dẫn bác tới ", "dẫn bác ra ", "dẫn ông đến ", "dẫn ông tới ", "dẫn ông ra ", "dẫn bà đến ", "dẫn bà tới ", "dẫn bà ra ", "chỉ đường đến ", "chỉ đường tới ", "chỉ đường đi ")
                )
                val preferGmaps = low.contains("google map")
                if (dest.length >= 2) {
                    openNavigation(context, dest, preferGoogleMaps = preferGmaps)
                } else if (preferGmaps) {
                    CarAppLauncher.openAppBySpokenName(context, "google maps").opened
                } else {
                    openVietmap(context)
                }
            }
            low.contains("mở youtube") || low.contains("bật youtube") || low.contains("trên youtube") -> {
                val q = extractActionQuery(trimmed, listOf("youtube phát ", "youtube tìm ", "youtube bài ", "youtube xem ", "youtube nghe ", "youtube "))
                openYouTube(context, q)
            }
            low.contains("mở vietmap") || low.contains("bật vietmap") -> {
                val dest = extractActionQuery(trimmed, listOf("vietmap dẫn đường đến ", "vietmap dẫn đường tới ", "vietmap đến ", "vietmap tới "))
                if (dest.length >= 2) {
                    openNavigation(context, dest, preferGoogleMaps = false) || openVietmap(context)
                } else {
                    openVietmap(context)
                }
            }
            low.contains("mở google map") || low.contains("mở bản đồ") -> {
                val dest = extractActionQuery(trimmed, listOf("bản đồ đến ", "bản đồ tới ", "google maps đến ", "google maps tới "))
                if (dest.length >= 2) {
                    openNavigation(context, dest, preferGoogleMaps = low.contains("google map"))
                } else {
                    CarAppLauncher.openAppBySpokenName(context, "google maps").opened
                }
            }
            low.contains("quay lại") || low.contains("lùi lại") -> {
                OxproAccessibilityService.instance?.performBackAction() == true
            }
            low.contains("chuyển bài") || low.contains("đổi bài") || low.contains("qua bài") || low.contains("bài tiếp theo") || low.contains("bài kế tiếp") || low.contains("sang bài khác") || low.contains("sang bài mới") || low.contains("bài khác") -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
                true
            }
            low.contains("bài trước") || low.contains("quay lại bài") -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                true
            }
            low.contains("tạm dừng nhạc") || low.contains("tắt nhạc") || low.contains("dừng nhạc") || low.contains("ngưng nhạc") -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
                true
            }
            low.contains("tiếp tục phát") || low.contains("phát tiếp") || low.contains("phát lại nhạc") || low.contains("mở lại nhạc") -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
                true
            }
            low.contains("mở zing") || low.contains("trên zing") || low.contains("bật nhạc") || low.contains("mở nhạc") || low.contains("phát nhạc") || low.contains("mở bài ") || low.contains("phát bài ") -> {
                val q = extractActionQuery(trimmed, listOf("phát bài ", "mở bài ", "bật bài ", "phát nhạc ", "mở nhạc ", "bật nhạc ", "zing mp3 ", "zing "))
                openZingMp3(context, q)
            }
            (!Regex("\\d+").containsMatchIn(low)) && (low.contains("tăng âm lượng") || low.contains("vặn to") || low.contains("mở to nhạc") || low.contains("cho to nhạc") || low.contains("cho to tiếng") || low.contains("lớn tiếng")) -> {
                adjustMusicVolume(context, AudioManager.ADJUST_RAISE, 2)
                true
            }
            (!Regex("\\d+").containsMatchIn(low)) && (low.contains("giảm âm lượng") || low.contains("hạ âm lượng") || low.contains("vặn nhỏ") || low.contains("hạ nhỏ nhạc") || low.contains("cho nhỏ nhạc") || low.contains("cho nhỏ tiếng") || low.contains("nhỏ tiếng")) -> {
                adjustMusicVolume(context, AudioManager.ADJUST_LOWER, 2)
                true
            }
            low.contains("tăng độ sáng") || low.contains("sáng màn hình lên") -> {
                CarAppLauncher.adjustScreenBrightness(context, increase = true)
                true
            }
            low.contains("giảm độ sáng") || low.contains("hạ độ sáng") || low.contains("tối màn hình xuống") -> {
                CarAppLauncher.adjustScreenBrightness(context, increase = false)
                true
            }
            low.contains("dọn ram") || low.contains("giải phóng bộ nhớ") || low.contains("dọn bộ nhớ") -> {
                OxproSystemController.cleanHeadUnitRam(context)
                true
            }
            low.contains("chia đôi màn hình") -> {
                OxproAccessibilityService.instance?.performSplitScreenAction() == true
            }
            low.contains("tắt màn hình") -> {
                OxproSystemController.turnOffScreen(context)
                true
            }
            low.contains("đóng ứng dụng hiện tại") || low.contains("tắt ứng dụng hiện tại") -> {
                OxproSystemController.closeCurrentForegroundApp(context)
                true
            }
            listOf("đóng toàn bộ ứng dụng", "đóng tất cả ứng dụng", "tắt toàn bộ ứng dụng", "tắt tất cả ứng dụng", "đóng hết ứng dụng", "tắt hết ứng dụng", "xóa hết đa nhiệm").any { low.contains(it) } -> {
                OxproSystemController.closeAllRunningApps(context)
                true
            }
            low.contains("đóng ứng dụng ") || low.contains("tắt ứng dụng ") || low.contains("đóng app ") || low.contains("tắt app ") -> {
                val appName = extractActionQuery(trimmed, listOf("đóng ứng dụng ", "tắt ứng dụng ", "đóng app ", "tắt app "))
                if (appName.length >= 2) {
                    OxproSystemController.closeAppBySpokenName(context, appName)
                    true
                } else false
            }
            listOf("bật đèn viền", "mở đèn viền", "bật hiệu ứng", "mở hiệu ứng", "bật sóng nhạc", "mở sóng nhạc", "bật đèn led", "mở đèn led").any { low.contains(it) } -> {
                PrefsManager(context).edgeLedEnabled = true
                runCatching {
                    context.startService(
                        Intent(context, ObdForegroundService::class.java)
                            .setAction(ObdForegroundService.ACTION_REFRESH_PREFS)
                    )
                }
                true
            }
            listOf("tắt đèn viền", "ẩn đèn viền", "tắt hiệu ứng", "ẩn hiệu ứng", "tắt sóng nhạc", "tắt đèn led").any { low.contains(it) } -> {
                PrefsManager(context).edgeLedEnabled = false
                runCatching {
                    context.startService(
                        Intent(context, ObdForegroundService::class.java)
                            .setAction(ObdForegroundService.ACTION_REFRESH_PREFS)
                    )
                }
                true
            }
            else -> false
        }
        if (directHandled) return true

        // Tầng B (v3.55.24): Tự đọc lại chính câu trả lời của AI rồi đưa thẳng qua bộ 2.400 dòng tryHandleLocalCommandInternal!
        // Chỉ chạy cho câu ngắn/vừa (<= 160 ký tự) sau khi tách bỏ phần xã giao đầu câu ("Dạ, em đang..."),
        // đảm bảo mệnh lệnh sau tách bắt đầu bằng động từ hành động thật để không kích hoạt nhầm trên câu trò chuyện thông thường.
        if (trimmed.length <= 160) {
            val candidateCmd = extractImperativeCommandFromAiReply(trimmed)
            if (candidateCmd.length >= 4) {
                val fallbackRes = tryHandleLocalCommandInternal(
                    context = context,
                    rawText = candidateCmd,
                    telemetry = null,
                    onAsyncStatus = null,
                    allowCompoundSplit = true
                )
                if (fallbackRes.handled) return true
            }
        }
        return false
    }

    private val REGEX_AI_REPLY_ACTION_ANCHOR = Regex(
        "(?i)\\b(mở|bật|tắt|đóng|thoát|chuyển|đổi|qua bài|tăng|giảm|chỉnh|đặt|vặn|hạ|cho to|cho nhỏ|về|ra|quay lại|lùi lại|dẫn đường|chỉ đường|phát|tạm dừng|dừng|tiếp tục|dọn|chia đôi|chụp|bấm|nhấn|chạm|phóng to|thu nhỏ|zoom|tua|trộn|lặp lại)\\b"
    )

    private fun extractImperativeCommandFromAiReply(reply: String): String {
        val m = REGEX_AI_REPLY_ACTION_ANCHOR.find(reply) ?: return ""
        // Bỏ qua nếu động từ là lời khuyên dành cho tài xế ("anh nhớ về số thấp", "anh chuyển làn", "anh nhớ mở cửa kính")
        val beforeLow = reply.substring(0, m.range.first).lowercase(Locale("vi", "VN")).trimEnd()
        val driverAdviceSuffixes = listOf("anh", "chị", "bạn", "bác", "ông", "bà", "anh nhớ", "chị nhớ", "bạn nhớ", "bác nhớ", "anh nên", "chị nên", "bạn nên", "đừng", "nhớ", "nên", "hãy")
        if (driverAdviceSuffixes.any { beforeLow.endsWith(" $it") || beforeLow == it }) return ""
        val replyLow = reply.lowercase(Locale("vi", "VN"))
        val physicalCarAdviceTokens = listOf("cửa kính", "cửa sổ", "dây an toàn", "cốp xe", "mở cốp", "nắp capo", "số thấp", "chuyển làn", "xi nhan", "trạm dừng", "dừng nghỉ", "điều hòa", "táp lô", "đạp phanh", "rà phanh")
        if (physicalCarAdviceTokens.any { replyLow.contains(it) }) return ""
        var cmd = reply.substring(m.range.first).trim()
        // Cắt đuôi xã giao ("cho anh ngay ạ!", "nhé!", "đây ạ.")
        for (stop in listOf(" cho anh", " cho chị", " cho bạn", " cho bác", " ngay ạ", " ngay nhé", " ngay đây", " đây ạ", " ạ.", " ạ!", " nhé.", " nhé!", " nha.", " nha!")) {
            val idx = cmd.lowercase(Locale("vi", "VN")).indexOf(stop)
            if (idx >= 4) cmd = cmd.substring(0, idx).trim()
        }
        cmd = cmd.trimEnd('.', '!', ',', ';', ' ')
        return if (cmd.length in 4..100) cmd else ""
    }

    private fun extractActionQuery(reply: String, prefixes: List<String>): String {
        val low = reply.lowercase(Locale("vi", "VN"))
        for (prefix in prefixes) {
            val idx = low.indexOf(prefix)
            if (idx >= 0) {
                var q = reply.substring(idx + prefix.length).trim()
                for (stop in listOf(" ngay", " nhé", " nha", " ạ", " cho anh", " cho chị", " cho bạn", " đây", ".", "!", ",")) {
                    val sIdx = q.lowercase(Locale("vi", "VN")).indexOf(stop)
                    if (sIdx >= 2) q = q.substring(0, sIdx).trim()
                }
                q = q.trim('"', '\'', '“', '”', ' ')
                if (q.length in 2..60) return q
            }
        }
        return ""
    }

    fun buildVehicleContextLine(data: TelemetryData?): String {
        if (data == null) return ""
        val parts = mutableListOf<String>()
        data.coolantTempC?.let { parts.add("Nước làm mát ${it}°C") }
        data.voltageV?.let { if (it > 5.0) parts.add(String.format(Locale.US, "Ắc quy %.1fV", it)) }
        data.speedKmh?.let { parts.add("Tốc độ ${it}km/h") }
        data.rpm?.let { parts.add("RPM $it") }
        data.altitudeM?.let { parts.add("Độ cao ${it}m") }
        if (data.headingVi.isNotBlank()) parts.add("Hướng ${data.headingVi}")
        data.headUnitTempC?.let { parts.add("CPU OXPRO ${it}°C") }
        if (data.tripDurationSec >= 60L) parts.add("Đã chạy ${data.tripDurationSec / 60} phút")
        if (parts.isEmpty()) return ""
        return "[Ngữ cảnh xe Fadil: ${parts.joinToString(", ")}]"
    }

    fun buildCopilotTrainingPrompt(driverName: String): String {
        val who = driverName.trim().ifBlank { "ông chủ" }
        val self = PrefsManager.selfPronounFor(who)
        return "Từ giờ bạn chính là chiếc xe VinFast Fadil 2019 màu đỏ biết nói chuyện thông minh, tự xưng là '$self' và LUÔN gọi người lái đúng tên là '$who' (tuyệt đối không gọi nhầm thành 'bạn', 'quý khách' hay đại từ khác). " +
            "Trò chuyện tự nhiên, ấm áp, hóm hỉnh vừa phải và sắc bén; trả lời ngắn gọn 2-3 câu dễ nghe khi đang lái xe, tuyệt đối không dùng ký tự markdown hay emoji. Nếu $who hỏi về lỗi xe hoặc kỹ thuật thì giải thích rõ ràng, chuẩn xác và gợi ý cách kiểm tra cụ thể. " +
            "Khi $who muốn mở ứng dụng hoặc điều khiển nhạc, hãy đáp tự nhiên rồi thêm ĐÚNG 1 thẻ lệnh ở cuối câu: " +
            "[CMD:ZING:tên bài hát hoặc thể loại] để mở Zing MP3, " +
            "[CMD:YT:từ khóa] để mở YouTube, " +
            "[CMD:VIETMAP:] để mở Vietmap Live, " +
            "[CMD:MAP:địa điểm] để dẫn đường, " +
            "[CMD:MEDIA:NEXT|PREV|PAUSE|PLAY|VOL_UP|VOL_DOWN] để điều khiển nhạc, " +
            "[CMD:LED:ON|OFF] để bật tắt đèn viền màn hình, [CMD:MOOD:CHILL|MOUNTAIN|NIGHT] để đổi chế độ khoang lái."
    }

    private fun applyMoodCommand(context: Context, mood: DriveMood): CommandResult {
        val prefs = PrefsManager(context)
        prefs.applyDriveMood(mood)
        context.startService(
            Intent(context, ObdForegroundService::class.java)
                .setAction(ObdForegroundService.ACTION_APPLY_MOOD)
        )
        return CommandResult(true, "Dạ em đổi sang không gian ${mood.labelVi} rồi đấy ạ!", shouldAutoMinimize = true)
    }

    private fun buildVehicleStatusReply(data: TelemetryData?): String {
        if (data == null) {
            return "Em chưa nhận được dữ liệu cảm biến nào, chờ em một xíu nhé!"
        }
        if (data.coolantTempC == null && data.voltageV == null) {
            val parts = mutableListOf<String>()
            data.speedKmh?.let { parts.add("tốc độ GPS $it cây một giờ") }
            data.altitudeM?.let { parts.add("độ cao $it mét") }
            parts.add("điểm lái êm ${data.ecoScore} trên 100")
            data.headUnitTempC?.let { parts.add("nhiệt độ màn hình $it độ C") }
            return "Em vẫn đang chạy ổn áp nha: ${parts.joinToString(", ")}. Khi nào cắm cục OBD2 Vgate vào em sẽ đọc thêm cả nhiệt độ nước, ắc quy với mức xăng cho nhé!"
        }
        val parts = mutableListOf<String>()
        data.coolantTempC?.let { parts.add("nước làm mát $it độ C") }
        data.voltageV?.let {
            if (it > 5.0) {
                val vStr = String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")
                parts.add("điện áp $vStr vôn")
            }
        }
        data.fuelLevelPct?.let { parts.add("bình xăng còn $it phần trăm") }
        val score = data.vehicleHealthScore
        val feel = when {
            score >= 90 -> "khỏe re luôn"
            score >= 75 -> "tạm ổn nhưng nhớ để ý các chỉ số nhé"
            else -> "hơi mệt trong người một chút, hỏi em chi tiết kỹ thuật để em báo rõ bệnh nha"
        }
        return "Người em đang $feel: ${parts.joinToString(", ")}, điểm sức khỏe đạt $score trên 100 ạ!"
    }

    private fun isPackageInstalled(context: Context, pkg: String): Boolean {
        return runCatching {
            if (context.packageManager.getLaunchIntentForPackage(pkg) != null) return true
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
            context.packageManager.queryIntentActivities(mainIntent, 0).isNotEmpty()
        }.getOrDefault(false)
    }

    private fun findInstalledZingPackage(context: Context): String? {
        val known = listOf("com.zing.mp3", "com.vng.zingmp3", "com.zing.mp3.lite", "vn.zing.mp3")
        known.firstOrNull { isPackageInstalled(context, it) }?.let { return it }
        return runCatching {
            val pm = context.packageManager
            val apps = pm.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                0
            )
            apps.firstOrNull { ri ->
                val pkg = ri.activityInfo?.packageName?.lowercase().orEmpty()
                val label = ri.loadLabel(pm)?.toString()?.lowercase().orEmpty()
                pkg.contains("zing.mp3") || (label.contains("zing") && label.contains("mp3")) || label == "zing mp3"
            }?.activityInfo?.packageName
        }.getOrNull()
    }

    private fun launchAppUiWithMediaPlay(context: Context, pkg: String, sendPlayKey: Boolean = true): Boolean {
        val pm = context.packageManager
        val launch = pm.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } ?: runCatching {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
            val ri = pm.queryIntentActivities(mainIntent, 0).firstOrNull()
            ri?.activityInfo?.let { ai ->
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    component = ComponentName(ai.packageName, ai.name)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
            }
        }.getOrNull()
        if (launch != null && tryStartActivity(context, launch)) {
            if (sendPlayKey) {
                mainHandler.postDelayed({ sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY) }, 1_500L)
            }
            return true
        }
        return false
    }

    /**
     * Mở & TỰ ĐỘNG PHÁT bài hát kiểu Kiki Auto trên đầu Android ô tô:
     * - Nếu chỉ định Zing MP3 / Spotify -> ưu tiên mở app đó bằng MEDIA_PLAY_FROM_SEARCH.
     * - Nếu chỉ định YouTube/Video hoặc gọi mở bài hát chung -> tìm trực tiếp videoId YouTube đầu tiên
     *   và mở thẳng link `watch?v=...` trong YouTube / ReVanced / SmartTube để TỰ PHÁT NGAY (không chỉ dừng ở trang tìm kiếm),
     *   hoặc ưu tiên Zing MP3 / YouTube Music / Spotify / trình nghe nhạc offline nếu có sẵn.
     */
    fun playMusicLikeKiki(
        context: Context,
        query: String,
        preferYouTube: Boolean = false,
        preferZing: Boolean = false,
        preferSpotify: Boolean = false,
        strictZingOnly: Boolean = false,
        isAutoContext: Boolean = false
    ): String? {
        FrozenZingHiddenPlayer.setAutoContextSessionFlag(isAutoContext)
        val zingPkg = findInstalledZingPackage(context)
        // Riêng Zing MP3: LUÔN phát CHẠY ẨN qua MediaBrowserService/MediaSession — KHÔNG BAO GIỜ mở giao diện đè màn hình!
        if (preferZing) {
            val p = PrefsManager(context)
            val cleanQ = expandZingSearchQuery(normalizeMusicSearchQuery(query))
            if (p.useFrozenZingHiddenPlayer) {
                HiddenMusicPlayer.stop()
                FrozenZingHiddenPlayer.playQueryHidden(context.applicationContext, cleanQ)
                return "Zing MP3"
            }
            val savedZingMode = p.zingPlayMode.coerceIn(0, 9)
            if (savedZingMode in 0..6) {
                FrozenZingHiddenPlayer.stop()
                testZingModeFromLab(context, savedZingMode, normalizeMusicSearchQuery(query)) { }
                return "Zing MP3"
            }
            if (zingPkg != null && openMediaAppPlayFromSearch(context, zingPkg, query, allowFallbackToYouTube = !strictZingOnly)) return "Zing MP3"
            // Nếu máy chưa cài Zing MP3 -> thử các app nhạc nền khác trước!
            for ((bgPkg, bgName) in listOf(
                "com.google.android.apps.youtube.music" to "YouTube Music",
                "com.spotify.music" to "Spotify",
                "ht.nct" to "NhacCuaTui"
            )) {
                if (isPackageInstalled(context, bgPkg) && openMediaAppPlayFromSearch(context, bgPkg, query, allowFallbackToYouTube = false)) {
                    return bgName
                }
            }
            if (zingPkg != null) {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
                return "Zing MP3"
            }
            // Nếu người dùng chỉ nói chung "mở nhạc / bài hát" mà máy chưa cài Zing MP3 -> fallback sang YouTube
            if (!strictZingOnly && openYouTube(context, query.ifBlank { "nhạc nhẹ lái xe" })) {
                return "YouTube"
            }
            return null
        }
        if (preferSpotify && openMediaAppPlayFromSearch(context, "com.spotify.music", query, allowFallbackToYouTube = false)) return "Spotify"
        if (preferYouTube && openYouTube(context, query)) return "YouTube"

        // Yêu cầu mở nhạc / mở video chung -> LUÔN ưu tiên mở đúng YouTube trước!
        if (query.isNotBlank()) {
            // 1. YouTube / ReVanced / SmartTube là ưu tiên số 1
            if (openYouTube(context, query)) return "YouTube"
            // 2. Dự phòng nếu máy chưa cài YouTube: YouTube Music / Spotify / NhacCuaTui / Zing chạy ẩn
            if (openMediaAppPlayFromSearch(context, "com.google.android.apps.youtube.music", query)) return "YouTube Music"
            if (openMediaAppPlayFromSearch(context, "com.spotify.music", query)) return "Spotify"
            if (openMediaAppPlayFromSearch(context, "ht.nct", query)) return "NhacCuaTui"
            if (zingPkg != null && openMediaAppPlayFromSearch(context, zingPkg, query, allowFallbackToYouTube = false)) {
                return "Zing MP3"
            }
            // 3. Fallback hệ thống (mở trình nghe nhạc offline/USB trên đầu OXPRO)
            val genericPlay = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
                putExtra(SearchManager.QUERY, query)
                putExtra(MediaStore.EXTRA_MEDIA_TITLE, query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, genericPlay)) return "trình phát nhạc"
        } else {
            if (openYouTube(context, "")) return "YouTube"
            if (openMediaAppPlayFromSearch(context, "com.google.android.apps.youtube.music", "")) return "YouTube Music"
            if (openMediaAppPlayFromSearch(context, "com.spotify.music", "")) return "Spotify"
            if (zingPkg != null && openMediaAppPlayFromSearch(context, zingPkg, "", allowFallbackToYouTube = false)) return "Zing MP3"
        }
        return null
    }

    private fun normalizeMusicSearchQuery(raw: String): String {
        var q = raw.trim()
            .replace(REGEX_MUSIC_VERB_STRIP, " ")
            .replace(REGEX_MUSIC_APP_STRIP, " ")
            .replace(REGEX_WHITESPACE, " ")
            .trim(' ', ',', '.', '!', '?', '“', '”', '"')
        if (q.isBlank()) return ""
        val low = q.lowercase(Locale("vi", "VN"))
        val genreWords = listOf(
            "remix", "vinahouse", "bolero", "lofi", "chill", "edm", "acoustic",
            "trẻ", "vàng", "đỏ", "không lời", "trữ tình", "thiếu nhi", "quê hương",
            "sôi động", "nhẹ nhàng", "tết", "xuân", "nonstop"
        )
        if (!low.startsWith("nhạc ") && genreWords.any { low == it || low.startsWith("$it ") }) {
            q = "nhạc $q"
        }
        return q
    }

    private fun isGenreOrPlaylistQuery(query: String): Boolean {
        val low = query.lowercase(Locale("vi", "VN"))
        return listOf(
            "nhạc ", "remix", "vinahouse", "bolero", "lofi", "chill", "edm", "acoustic",
            "nonstop", "tuyển tập", "liên khúc", "playlist", "không lời", "trữ tình", "sôi động"
        ).any { low.contains(it) }
    }

    private fun findMediaBrowserService(context: Context, pkg: String): ComponentName? {
        val intent = Intent("android.media.browse.MediaBrowserService").setPackage(pkg)
        val services = runCatching {
            context.packageManager.queryIntentServices(intent, 0)
        }.getOrNull().orEmpty()
        val info = services.firstOrNull()?.serviceInfo ?: return null
        return ComponentName(info.packageName, info.name)
    }

    /**
     * Phát nhạc CHẠY NỀN 100% giống Kiki Auto / Android Auto thông qua MediaBrowserService + MediaController:
     * - KHÔNG bật giao diện Zing MP3 đè màn hình bản đồ/HUD.
     * - KHÔNG bị lỗi Activity "không tìm được bài hát rồi tự tắt" trên đầu OXPRO.
     * - Tự kiểm tra sau 3.5 giây: nếu Zing MP3 không phát được nhạc -> tự động chuyển mượt sang YouTube/ReVanced (hoặc deep-link).
     */
    private fun tryPlayViaBackgroundMediaBrowser(
        context: Context,
        pkg: String,
        cleanQuery: String,
        allowFallbackToYouTube: Boolean,
        onDiagnostic: ((String) -> Unit)? = null,
        onCustomFallback: (() -> Unit)? = null
    ): Boolean {
        val component = findMediaBrowserService(context, pkg) ?: return false
        val appCtx = context.applicationContext
        val launchCtx = context
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        val reqGen = musicRequestGen.incrementAndGet()
        mainHandler.post {
            if (reqGen != musicRequestGen.get()) return@post
            runCatching { activeMediaBrowser?.disconnect() }
            activeMediaBrowser = null
            activeMediaController = null

            var handled = false
            var browserRef: MediaBrowser? = null

            val timeoutRunnable = Runnable {
                if (reqGen != musicRequestGen.get()) return@Runnable
                if (!handled) {
                    handled = true
                    onDiagnostic?.invoke("⏱️ Hết thời gian kết nối MediaBrowserService (timeout).")
                    runCatching { browserRef?.disconnect() }
                    if (activeMediaBrowser === browserRef) activeMediaBrowser = null
                    if (onCustomFallback != null) onCustomFallback() else fallbackAfterMediaBrowserFailure(appCtx, pkg, cleanQuery, allowFallbackToYouTube)
                }
            }
            // Khôi phục đúng mốc v3.53.52: chờ đủ 6.0s cho Zing MP3 khởi động nguội trên OXPRO
            mainHandler.postDelayed(timeoutRunnable, if (pkg.contains("zing", ignoreCase = true)) 6_000L else 2_500L)

            val callback = object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() {
                    if (handled) return
                    handled = true
                    mainHandler.removeCallbacks(timeoutRunnable)
                    val browser = browserRef ?: return
                    onDiagnostic?.invoke("✅ Đã kết nối MediaBrowserService (root='${runCatching { browser.root }.getOrNull().orEmpty()}').")
                    runCatching {
                        val controller = MediaController(appCtx, browser.sessionToken)
                        activeMediaController = controller
                        if (cleanQuery.isBlank()) {
                            controller.transportControls.play()
                            // Nếu hàng đợi Zing MP3 đang trống sau khi khởi động nguội -> kích phát playlist nền sau 1.5s
                            mainHandler.postDelayed({
                                if (reqGen != musicRequestGen.get()) return@postDelayed
                                val stNow = runCatching { controller.playbackState?.state }.getOrNull()
                                val activeNow = stNow == PlaybackState.STATE_PLAYING ||
                                    stNow == PlaybackState.STATE_BUFFERING ||
                                    OxproNotificationListenerService.isPackagePlaying(appCtx, pkg) ||
                                    (!TtsAlertEngine.isAnyTtsSpeaking && runCatching { am?.isMusicActive == true }.getOrDefault(false))
                                if (!activeNow) {
                                    runCatching {
                                        val seedQuery = "nhạc trẻ hay nhất"
                                        val extras = Bundle().apply {
                                            putString(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                                            putString(SearchManager.QUERY, seedQuery)
                                        }
                                        controller.transportControls.playFromSearch(seedQuery, extras)
                                    }
                                }
                            }, 1_500L)
                        } else {
                            // Gửi playFromSearch ĐÚNG 1 LẦN chuẩn v3.53.52 (không spam pause/retry làm hủy tìm kiếm 4G của Zing MP3)
                            val extras = Bundle().apply {
                                putString(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                                putString(SearchManager.QUERY, cleanQuery)
                            }
                            controller.transportControls.playFromSearch(cleanQuery, extras)
                        }
                        // Chờ đủ 6.5s cho Zing MP3 tải & đệm nhạc qua 4G; nếu đang phát thì GIỮ kết nối để không bị Android tắt dịch vụ nền
                        mainHandler.postDelayed({
                            if (reqGen != musicRequestGen.get()) return@postDelayed
                            val pbState = runCatching { controller.playbackState }.getOrNull()
                            val state = pbState?.state
                            val errMsg = pbState?.errorMessage?.toString()?.takeIf { it.isNotBlank() }
                            onDiagnostic?.invoke("🎛️ PlaybackState=${state ?: "null"}${if (errMsg != null) " | err='$errMsg'" else ""}")
                            val playing = state == PlaybackState.STATE_PLAYING ||
                                state == PlaybackState.STATE_BUFFERING ||
                                OxproNotificationListenerService.isPackagePlaying(appCtx, pkg) ||
                                (!TtsAlertEngine.isAnyTtsSpeaking && runCatching { am?.isMusicActive == true }.getOrDefault(false))
                            if (!playing) {
                                runCatching { browser.disconnect() }
                                if (activeMediaBrowser === browser) activeMediaBrowser = null
                                if (onCustomFallback != null) onCustomFallback() else fallbackAfterMediaBrowserFailure(appCtx, pkg, cleanQuery, allowFallbackToYouTube)
                            }
                        }, if (pkg.contains("zing", ignoreCase = true)) 6_500L else 3_200L)
                    }.onFailure {
                        runCatching { browser.disconnect() }
                        if (activeMediaBrowser === browser) activeMediaBrowser = null
                        if (onCustomFallback != null) onCustomFallback() else fallbackAfterMediaBrowserFailure(appCtx, pkg, cleanQuery, allowFallbackToYouTube)
                    }
                }

                override fun onConnectionFailed() {
                    if (handled) return
                    handled = true
                    onDiagnostic?.invoke("❌ MediaBrowserService từ chối kết nối (onConnectionFailed).")
                    mainHandler.removeCallbacks(timeoutRunnable)
                    runCatching { browserRef?.disconnect() }
                    if (activeMediaBrowser === browserRef) activeMediaBrowser = null
                    if (onCustomFallback != null) onCustomFallback() else fallbackAfterMediaBrowserFailure(appCtx, pkg, cleanQuery, allowFallbackToYouTube)
                }

                override fun onConnectionSuspended() {
                    runCatching { browserRef?.disconnect() }
                    if (activeMediaBrowser === browserRef) activeMediaBrowser = null
                }
            }

            runCatching {
                val browser = MediaBrowser(appCtx, component, callback, null)
                browserRef = browser
                activeMediaBrowser = browser
                browser.connect()
            }.onFailure {
                mainHandler.removeCallbacks(timeoutRunnable)
                if (onCustomFallback != null) onCustomFallback() else fallbackAfterMediaBrowserFailure(appCtx, pkg, cleanQuery, allowFallbackToYouTube)
            }
        }
        return true
    }

    private fun fallbackAfterMediaBrowserFailure(
        appCtx: Context,
        pkg: String,
        cleanQuery: String,
        allowFallbackToYouTube: Boolean
    ) {
        val isZing = pkg.contains("zing", ignoreCase = true)
        if (isZing) {
            // Riêng Zing MP3: LUÔN giữ chạy ẩn, tuyệt đối KHÔNG bật giao diện đè bản đồ/HUD
            if (!OxproNotificationListenerService.playMediaForPackage(appCtx, pkg)) {
                sendMediaKey(appCtx, KeyEvent.KEYCODE_MEDIA_PLAY)
            }
            if (allowFallbackToYouTube && cleanQuery.isNotBlank()) {
                openYouTube(appCtx, cleanQuery)
            }
            return
        }
        if (cleanQuery.isNotBlank()) {
            if (allowFallbackToYouTube && openYouTube(appCtx, cleanQuery)) return
        }
        if (launchAppUiWithMediaPlay(appCtx, pkg, sendPlayKey = true)) return
        if (allowFallbackToYouTube && cleanQuery.isNotBlank()) {
            openYouTube(appCtx, cleanQuery)
        }
    }

    private fun openMediaAppPlayFromSearch(
        context: Context,
        pkg: String,
        query: String,
        allowFallbackToYouTube: Boolean = true
    ): Boolean {
        stopAllHiddenMusicPlayers()
        if (!isPackageInstalled(context, pkg)) return false
        val cleanQuery = normalizeMusicSearchQuery(query)
        val isZing = pkg.contains("zing", ignoreCase = true)

        // Riêng Zing MP3: Dùng đúng chế độ đang chọn trong Lab Test (mặc định Cách 3 = Mở thẳng app Zing MP3 MEDIA_PLAY_FROM_SEARCH)
        if (isZing) {
            val zingMode = PrefsManager(context).zingPlayMode.coerceIn(0, 9)
            testZingModeFromLab(context, zingMode, cleanQuery) { }
            return true
        }

        // Ưu tiên 1 (Chuẩn v3.53.52): phát nhạc CHẠY NỀN trực tiếp qua MediaBrowserService
        if (tryPlayViaBackgroundMediaBrowser(context, pkg, cleanQuery, allowFallbackToYouTube = allowFallbackToYouTube)) {
            return true
        }

        // Riêng Zing MP3: nếu không có MediaBrowserService -> chỉ điều khiển nền / gửi phím PLAY, không bật giao diện
        if (isZing) {
            val appCtx = context.applicationContext
            if (!OxproNotificationListenerService.playMediaForPackage(appCtx, pkg)) {
                sendMediaKey(appCtx, KeyEvent.KEYCODE_MEDIA_PLAY)
            }
            if (allowFallbackToYouTube && cleanQuery.isNotBlank() && openYouTube(appCtx, cleanQuery)) return true
            return true
        }

        // Nếu app khác không có MediaBrowserService và không kèm tên bài -> mở app + tự bấm Play
        if (cleanQuery.isBlank()) {
            return launchAppUiWithMediaPlay(context, pkg, sendPlayKey = true)
        }

        val isGenre = isGenreOrPlaylistQuery(cleanQuery)
        val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            setPackage(pkg)
            if (isGenre) {
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                putExtra(SearchManager.QUERY, cleanQuery)
            } else {
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
                putExtra(SearchManager.QUERY, cleanQuery)
                putExtra(MediaStore.EXTRA_MEDIA_TITLE, cleanQuery)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(context, playIntent)) return true
        return launchAppUiWithMediaPlay(context, pkg, sendPlayKey = true)
    }


    /**
     * Thực thi trực tiếp từng cơ chế mở Zing MP3 (0..4) từ Tab Lab Test và báo cáo log thực tế từng bước.
     */
    fun testZingModeFromLab(
        context: Context,
        mode: Int,
        query: String,
        onLog: (String) -> Unit
    ) {
        val launchCtx = context
        val appCtx = context.applicationContext
        val pkg = findInstalledZingPackage(appCtx)
        if (mode in 0..6) {
            FrozenZingHiddenPlayer.stop()
            val cleanQ0 = expandZingSearchQuery(normalizeMusicSearchQuery(query)).ifBlank { "nhạc trẻ Việt Nam hay nhất" }
            val hiddenMode = when (mode) {
                0 -> HiddenMusicPlayer.HiddenMode.V35583_ORIGINAL
                1 -> HiddenMusicPlayer.HiddenMode.V35583_RESILIENT_RANGE
                2 -> HiddenMusicPlayer.HiddenMode.V35583_CONTINUOUS
                3 -> HiddenMusicPlayer.HiddenMode.V35583_CACHE_LOCAL
                4 -> HiddenMusicPlayer.HiddenMode.V2026_HLS_512KB
                5 -> HiddenMusicPlayer.HiddenMode.DIRECT_MP_HEADERS
                else -> HiddenMusicPlayer.HiddenMode.PROGRESSIVE_STREAM_CACHE
            }
            HiddenMusicPlayer.playQueryHidden(appCtx, cleanQ0, onLog, hiddenMode)
            val am0 = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            mainHandler.postDelayed({
                val byHidden = HiddenMusicPlayer.isActiveOrPlaying()
                val byAm = runCatching { am0?.isMusicActive == true }.getOrDefault(false)
                onLog("🔎 Kiểm tra sau 4.5s [${hiddenMode.label}]: HiddenPlayer=$byHidden | AudioManager=$byAm | Bài='${HiddenMusicPlayer.getCurrentTrackSummary() ?: "(chưa)"}'")
            }, 4_500L)
            return
        }

        if (pkg == null) {
            onLog("❌ Không tìm thấy gói Zing MP3 trên đầu xe.")
            return
        }
        val cleanQuery = normalizeMusicSearchQuery(query)
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val zingVer = runCatching { appCtx.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull() ?: "?"
        val mbSvcs = runCatching {
            appCtx.packageManager.queryIntentServices(Intent("android.media.browse.MediaBrowserService").setPackage(pkg), 0)
                .mapNotNull { it.serviceInfo?.name }
        }.getOrDefault(emptyList())
        val searchActs = runCatching {
            appCtx.packageManager.queryIntentActivities(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg), 0)
                .mapNotNull { it.activityInfo?.name }
        }.getOrDefault(emptyList())
        val mbRecvs = runCatching {
            appCtx.packageManager.queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg), 0)
                .mapNotNull { it.activityInfo?.name }
        }.getOrDefault(emptyList())
        onLog("📦 Zing: $pkg (v$zingVer) | Query='${cleanQuery.ifBlank { "(rỗng)" }}'")
        onLog("🔎 Services=${mbSvcs.ifEmpty { listOf("NONE") }} | SearchActs=${searchActs.ifEmpty { listOf("NONE") }} | MediaBtnRecvs=${mbRecvs.ifEmpty { listOf("NONE") }}")

        fun logPlayCheckAfter(delayMs: Long, tag: String) {
            mainHandler.postDelayed({
                val byNotif = runCatching { OxproNotificationListenerService.isPackagePlaying(appCtx, pkg) }.getOrDefault(false)
                val byAm = runCatching { am?.isMusicActive == true }.getOrDefault(false)
                onLog("🔎 Kiểm tra sau ${delayMs / 1000}s [$tag]: MediaSession=$byNotif | AudioManager=$byAm")
            }, delayMs)
        }

        val expandedQ = expandZingSearchQuery(cleanQuery)
        when (mode) {
            0 -> {
                // CÁCH 1 (CHUẨN v3.55.83 - ẨN 100%): HiddenMusicPlayer phát ngầm (Zing + HLS/512KB) — KHÔNG mở UI Zing/YouTube!
                val q = expandedQ.ifBlank { "nhạc trẻ Việt Nam hay nhất" }
                HiddenMusicPlayer.playQueryHidden(appCtx, q, onLog)
                logPlayCheckAfter(4_500L, "Cách 1-v3.55.83")
            }
            1 -> {
                // CÁCH 2 (v3.53.52 GỐC - ẨN 100%): MediaBrowserService.playFromSearch, KHÔNG bao giờ mở giao diện
                onLog("Cách 2 (v3.53.52 GỐC - Ẩn 100%): MediaBrowserService.playFromSearch('$expandedQ')...")
                val startedMb = tryPlayViaBackgroundMediaBrowser(
                    context = launchCtx,
                    pkg = pkg,
                    cleanQuery = expandedQ,
                    allowFallbackToYouTube = false,
                    onDiagnostic = { msg -> onLog(msg) },
                    onCustomFallback = {
                        onLog("⚠️ MediaBrowserService không phản hồi -> tự mở thẳng app Zing MP3 (Cách 3) cho '$expandedQ'...")
                        val qFb = expandedQ.ifBlank { "Lạc Trôi Sơn Tùng MTP" }
                        val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                            setPackage(pkg)
                            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
                            putExtra(SearchManager.QUERY, qFb)
                            putExtra(MediaStore.EXTRA_MEDIA_TITLE, qFb)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        tryStartActivity(launchCtx, searchIntent)
                    }
                )
                if (!startedMb) onLog("❌ Không tìm thấy MediaBrowserService trong $pkg.")
                logPlayCheckAfter(5_200L, "Cách 2-v3.53.52")
            }
            2 -> {
                // CÁCH 3 (Chuẩn Google Assistant / Kiki cổ điển): Gửi thẳng Intent MEDIA_PLAY_FROM_SEARCH vào Zing
                val q = expandedQ.ifBlank { "Lạc Trôi Sơn Tùng MTP" }
                onLog("Cách 3 (Chuẩn Assistant/Kiki): Gửi thẳng Intent MEDIA_PLAY_FROM_SEARCH('$q') vào $pkg...")
                val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    setPackage(pkg)
                    putExtra(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
                    putExtra(SearchManager.QUERY, q)
                    putExtra(MediaStore.EXTRA_MEDIA_TITLE, q)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val resolved = runCatching { searchIntent.resolveActivity(appCtx.packageManager)?.shortClassName }.getOrNull()
                val ok = tryStartActivity(launchCtx, searchIntent)
                onLog("🚀 MEDIA_PLAY_FROM_SEARCH=$ok (Activity=${resolved ?: "NULL"})")
                mainHandler.postDelayed({
                    val s = runCatching { OxproNotificationListenerService.playMediaForPackage(appCtx, pkg) }.getOrDefault(false)
                    val b = if (!s) sendTargetedMediaButtonToPackage(appCtx, pkg, KeyEvent.KEYCODE_MEDIA_PLAY, onLog) else false
                    onLog("🎯 Kích bổ sung (2.0s): Session=$s | Btn=$b")
                }, 2_000L)
                logPlayCheckAfter(5_000L, "Cách 3-Assistant")
            }
            3 -> {
                // CÁCH 4 (Scheme nội bộ zingmp3:// — không bị văng ra trình duyệt web!)
                val q = expandedQ.ifBlank { "Lạc Trôi Sơn Tùng MTP" }
                onLog("Cách 4 (Scheme nội bộ zingmp3://): Tra ID bài '$q' -> mở thẳng zingmp3://song/...")
                routerIoExecutor.execute {
                    val match = runCatching { fetchFirstZingSong(q, allowPlaylistPreferred = false) }.getOrNull()
                    mainHandler.post {
                        if (match == null) {
                            onLog("❌ Không tra được ID bài cho '$q'.")
                            return@post
                        }
                        onLog("🎯 Khớp bài: '${match.title}' (${match.id})")
                        val schemeUrls = listOf(
                            "zingmp3://song/${match.id}",
                            "zingmp3://play?id=${match.id}",
                            "zingmp3://open?url=${runCatching { java.net.URLEncoder.encode(match.url, "UTF-8") }.getOrDefault(match.url)}"
                        )
                        var openedUri: String? = null
                        for (u in schemeUrls) {
                            val dl = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u)).apply {
                                setPackage(pkg)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            if (tryStartActivity(launchCtx, dl)) {
                                openedUri = u
                                break
                            }
                        }
                        onLog("🔗 Scheme mở được=${openedUri ?: "KHÔNG CÓ"}")
                        logPlayCheckAfter(5_000L, "Cách 4-Scheme")
                    }
                }
            }
            4 -> {
                // CÁCH 5 (Dự phòng mở thẳng app Zing MP3): Intent MEDIA_PLAY_FROM_SEARCH vào Zing
                val q = expandedQ.ifBlank { "Lạc Trôi Sơn Tùng MTP" }
                onLog("Cách 5 (Mở app Zing MP3): Gửi thẳng Intent MEDIA_PLAY_FROM_SEARCH('$q') vào $pkg...")
                val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    setPackage(pkg)
                    putExtra(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
                    putExtra(SearchManager.QUERY, q)
                    putExtra(MediaStore.EXTRA_MEDIA_TITLE, q)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val resolved = runCatching { searchIntent.resolveActivity(appCtx.packageManager)?.shortClassName }.getOrNull()
                val ok = tryStartActivity(launchCtx, searchIntent)
                onLog("🚀 MEDIA_PLAY_FROM_SEARCH=$ok (Activity=${resolved ?: "NULL"})")
                mainHandler.postDelayed({
                    val s = runCatching { OxproNotificationListenerService.playMediaForPackage(appCtx, pkg) }.getOrDefault(false)
                    val b = if (!s) sendTargetedMediaButtonToPackage(appCtx, pkg, KeyEvent.KEYCODE_MEDIA_PLAY, onLog) else false
                    onLog("🎯 Kích bổ sung (2.0s): Session=$s | Btn=$b")
                }, 2_000L)
                logPlayCheckAfter(5_000L, "Cách 5-AppZing")
            }
            else -> {
                // CÁCH 6 (Web Zing trên Chrome): Mở thẳng link bài hát zingmp3.vn trên trình duyệt (né hẳn app Zing đang tự tắt!)
                val q = expandedQ.ifBlank { "Lạc Trôi Sơn Tùng MTP" }
                onLog("Cách 6 (Web Zing trên Chrome - né app Zing lỗi): Tra link bài '$q'...")
                routerIoExecutor.execute {
                    val match = runCatching { fetchFirstZingSong(q, allowPlaylistPreferred = false) }.getOrNull()
                    mainHandler.post {
                        if (match == null) {
                            onLog("❌ Không tra được link bài cho '$q'.")
                            return@post
                        }
                        onLog("🎯 Khớp bài: '${match.title}' | URL=${match.url}")
                        val browserCandidates = listOf("com.android.chrome", "com.chrome.beta", "com.brave.browser", "com.microsoft.emmx", "org.mozilla.firefox", "com.sec.android.app.sbrowser")
                        val browserPkg = browserCandidates.firstOrNull { isPackageInstalled(appCtx, it) }
                        val webIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(match.url)).apply {
                            if (browserPkg != null) setPackage(browserPkg)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        val resolved = runCatching { webIntent.resolveActivity(appCtx.packageManager)?.flattenToShortString() }.getOrNull()
                        val ok = tryStartActivity(launchCtx, webIntent)
                        onLog("🌐 Mở bài hát trên Trình duyệt=$ok (Target=${resolved ?: "NULL"})")
                        logPlayCheckAfter(5_000L, "Cách 6-WebChrome")
                    }
                }
            }
        }
    }

    fun inspectZingCapabilitiesFromLab(context: Context, onLog: (String) -> Unit) {
        val appCtx = context.applicationContext
        val pkg = findInstalledZingPackage(appCtx)
        val accOn = OxproAccessibilityService.instance != null
        val notifOn = runCatching {
            val flat = android.provider.Settings.Secure.getString(appCtx.contentResolver, "enabled_notification_listeners").orEmpty()
            flat.contains(appCtx.packageName)
        }.getOrDefault(false)
        if (pkg == null) {
            onLog("❌ Không tìm thấy gói Zing MP3 trên máy.")
            return
        }
        val ver = runCatching { appCtx.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull() ?: "?"
        val dlWebOk = runCatching {
            appCtx.packageManager.queryIntentActivities(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://zingmp3.vn/bai-hat/-/ZW78F08D.html")).setPackage(pkg), 0).isNotEmpty()
        }.getOrDefault(false)
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        onLog("🔍 Quyền: Trợ năng=$accOn | Đọc thông báo=$notifOn | Zing=$pkg(v$ver)")
        val zingCtrl = runCatching { OxproNotificationListenerService.getActiveControllers(appCtx) }
            .getOrDefault(emptyList())
            .firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }
        val acts = runCatching { zingCtrl?.playbackState?.actions ?: 0L }.getOrDefault(0L)
        val ctrlInfo = if (zingCtrl != null) {
            "ZingCtrl=CÓ(St=${zingCtrl.playbackState?.state},Search=${(acts and PlaybackState.ACTION_PLAY_FROM_SEARCH) != 0L},Id=${(acts and PlaybackState.ACTION_PLAY_FROM_MEDIA_ID) != 0L},Play=${(acts and PlaybackState.ACTION_PLAY) != 0L})"
        } else "ZingCtrl=KHÔNG"
        onLog("📦 Đang phát: MusicActive=${am?.isMusicActive == true} | Session=${OxproNotificationListenerService.isPackagePlaying(appCtx, pkg)} | LinkBaiHat=$dlWebOk | $ctrlInfo")
    }

    private data class ZingSongMatch(
        val id: String,
        val title: String,
        val artist: String,
        val url: String,
        val isPlaylist: Boolean = false
    )

    private fun expandZingSearchQuery(raw: String): String {
        var q = raw.trim().replace(Regex("\\s+"), " ")
        if (q.isBlank()) return ""
        // Chuẩn hóa chữ viết tắt tiếng Việt phổ biến để Zing tìm đúng tất cả kết quả (vd: "guitar k lời" -> "guitar không lời")
        q = q.replace(Regex("(?i)(^|\\s)(k|ko|kh|khong)(?=\\s|$)"), "$1không")
        q = q.replace(Regex("(?i)(^|\\s)(dc|đc)(?=\\s|$)"), "$1được")
        q = q.replace(Regex("(?i)(^|\\s)vs(?=\\s|$)"), "$1với")
        q = q.replace(Regex("(?i)(^|\\s)ng(?=\\s|$)"), "$1người")
        // Sửa lỗi nhận diện giọng nói hay gặp trên mic OXPRO cho từ khóa nhạc
        q = q.replace(Regex("(?i)(ky ta|kita|gyta|ghi ta|gi ta)"), "guitar")
        q = q.replace(Regex("(?i)ông hoàng phúc"), "ưng hoàng phúc")
        return q.replace(Regex("\\s+"), " ").trim()
    }

    private fun fetchFirstZingSong(query: String, allowPlaylistPreferred: Boolean = false): ZingSongMatch? {
        val expanded = expandZingSearchQuery(query)
        if (expanded.isBlank()) return null
        val encoded = runCatching { java.net.URLEncoder.encode(expanded, "UTF-8") }.getOrNull() ?: return null
        val client = SharedHttpClient.withTimeouts(3_800L, 3_800L)
        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        fun normFold(s: String): String {
            val nfd = java.text.Normalizer.normalize(s.lowercase(Locale.ROOT).replace('đ', 'd'), java.text.Normalizer.Form.NFD)
            return nfd.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }
        val qNorm = normFold(expanded)
        val qTokens = qNorm.split(" ").filter { it.length >= 2 }
        val explicitPlaylistAsk = listOf("playlist", "album", "tuyen tap", "lien khuc", "top 100")
            .any { qNorm.contains(it) }
        val preferPlaylist = allowPlaylistPreferred && explicitPlaylistAsk

        fun scoreCandidate(title: String, artist: String, isPlaylist: Boolean, rankIdx: Int): Int {
            val tNorm = normFold(title)
            val aNorm = normFold(artist)
            val combined = "$tNorm $aNorm".trim()
            var score = (15 - rankIdx).coerceAtLeast(0)
            if (qNorm.isNotBlank()) {
                if (tNorm == qNorm) score += 160
                else if (tNorm.contains(qNorm)) score += 120
                if (aNorm == qNorm) score += 150
                else if (aNorm.contains(qNorm)) score += 110
                for (tok in qTokens) {
                    if (tNorm.contains(tok)) score += 18
                    if (aNorm.contains(tok)) score += 16
                }
                if (qTokens.isNotEmpty() && qTokens.all { combined.contains(it) }) {
                    score += 60
                }
            }
            // Ưu tiên Bài hát (/bai-hat/...) vì Zing tự phát 100% không cần Trợ năng (và tự nối tiếp bài cùng thể loại);
            // chỉ ưu tiên Playlist khi chủ xe gọi rõ playlist/album VÀ Trợ năng đang bật để bấm "Phát tất cả / Phát ngẫu nhiên".
            if (isPlaylist) {
                score += if (preferPlaylist) 45 else -90
            } else {
                score += 40
            }
            return score
        }

        // Lớp 1: ac.mp3.zing.vn/complete lấy CẢ bài hát + album + playlist (tìm theo tất cả kết quả)
        runCatching {
            val req = Request.Builder()
                .url("https://ac.mp3.zing.vn/complete?type=song,album,playlist&num=12&query=$encoded")
                .header("User-Agent", ua)
                .header("Referer", "https://zingmp3.vn/")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val raw = resp.body?.string().orEmpty()
                    if (raw.isNotBlank()) {
                        val rootObj = org.json.JSONObject(raw)
                        val dataArr = rootObj.optJSONArray("data")
                        var bestMatch: ZingSongMatch? = null
                        var bestScore = Int.MIN_VALUE
                        if (dataArr != null) {
                            for (i in 0 until dataArr.length()) {
                                val item = dataArr.optJSONObject(i) ?: continue
                                // 1a. Bài hát
                                val songs = item.optJSONArray("song")
                                if (songs != null) {
                                    for (k in 0 until songs.length()) {
                                        val s = songs.optJSONObject(k) ?: continue
                                        val id = s.optString("id").trim()
                                        if (id.isBlank()) continue
                                        val title = s.optString("name").trim().ifBlank { expanded }
                                        val artist = s.optString("artist").trim()
                                        val sc = scoreCandidate(title, artist, isPlaylist = false, rankIdx = k)
                                        if (sc > bestScore) {
                                            bestScore = sc
                                            bestMatch = ZingSongMatch(id, title, artist, "https://zingmp3.vn/bai-hat/-/$id.html")
                                        }
                                    }
                                }
                                // 1b. Album / Playlist (cực hữu ích cho nhạc không lời, guitar, liên khúc, bolero...)
                                for (key in listOf("album", "playlist")) {
                                    val pls = item.optJSONArray(key) ?: continue
                                    for (k in 0 until pls.length()) {
                                        val p = pls.optJSONObject(k) ?: continue
                                        val id = p.optString("id").trim()
                                        if (id.isBlank()) continue
                                        val title = p.optString("name").trim().ifBlank { expanded }
                                        val artist = p.optString("artist").trim()
                                        val sc = scoreCandidate(title, artist, isPlaylist = true, rankIdx = k)
                                        if (sc > bestScore) {
                                            bestScore = sc
                                            bestMatch = ZingSongMatch(id, title, artist, "https://zingmp3.vn/album/-/$id.html", isPlaylist = true)
                                        }
                                    }
                                }
                            }
                        }
                        if (bestMatch != null) return bestMatch
                    }
                }
            }
        }

        // Lớp 2: ac.zingmp3.vn/v1/web/ac-suggestions (lấy cả bài hát type=1 lẫn playlist/album type=3,4)
        runCatching {
            val req = Request.Builder()
                .url("https://ac.zingmp3.vn/v1/web/ac-suggestions?num=12&query=$encoded")
                .header("User-Agent", ua)
                .header("Referer", "https://zingmp3.vn/")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val raw = resp.body?.string().orEmpty()
                    if (raw.isNotBlank()) {
                        val dataObj = org.json.JSONObject(raw).optJSONObject("data")
                        val items = dataObj?.optJSONArray("items")
                        var bestMatch: ZingSongMatch? = null
                        var bestScore = Int.MIN_VALUE
                        if (items != null) {
                            for (i in 0 until items.length()) {
                                val block = items.optJSONObject(i) ?: continue
                                val suggestions = block.optJSONArray("suggestions") ?: continue
                                for (j in 0 until suggestions.length()) {
                                    val s = suggestions.optJSONObject(j) ?: continue
                                    val type = s.optInt("type", -1)
                                    if (type == 1 || type == 3 || type == 4) {
                                        val id = s.optString("id").trim()
                                        val link = s.optString("link").trim()
                                        val isPl = type == 3 || type == 4 || link.contains("/album/") || link.contains("/playlist/")
                                        val finalUrl = when {
                                            link.startsWith("http") -> link
                                            link.startsWith("/") -> "https://zingmp3.vn$link"
                                            id.isNotBlank() && isPl -> "https://zingmp3.vn/album/-/$id.html"
                                            id.isNotBlank() -> "https://zingmp3.vn/bai-hat/-/$id.html"
                                            else -> ""
                                        }
                                        if (finalUrl.isNotBlank()) {
                                            val title = s.optString("title").trim().ifBlank { expanded }
                                            val sc = scoreCandidate(title, "", isPlaylist = isPl, rankIdx = j)
                                            if (sc > bestScore) {
                                                bestScore = sc
                                                bestMatch = ZingSongMatch(id.ifBlank { "LINK" }, title, "", finalUrl, isPlaylist = isPl)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (bestMatch != null) return bestMatch
                    }
                }
            }
        }

        // Lớp 3: Quét thẳng trang "Tất cả kết quả" của Zing MP3 (tim-kiem/tat-ca) để rút link bài hát/album đầu tiên
        runCatching {
            val req = Request.Builder()
                .url("https://zingmp3.vn/tim-kiem/tat-ca?q=$encoded")
                .header("User-Agent", ua)
                .header("Accept-Language", "vi-VN,vi;q=0.9")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val html = resp.body?.string().orEmpty()
                    val m = Regex("""/(bai-hat|album)/[^"'\s<>]+/([A-Z0-9]{6,12})\.html""").find(html)
                    if (m != null) {
                        val path = m.value
                        val id = m.groupValues[2]
                        return ZingSongMatch(id, expanded, "", "https://zingmp3.vn$path", isPlaylist = path.startsWith("/album/"))
                    }
                }
            }
        }
        return null
    }

    private fun openZingMp3(context: Context, query: String): Boolean {
        val cleanQ = expandZingSearchQuery(normalizeMusicSearchQuery(query))
        val p = PrefsManager(context)
        if (p.useFrozenZingHiddenPlayer) {
            HiddenMusicPlayer.stop()
            FrozenZingHiddenPlayer.playQueryHidden(context.applicationContext, cleanQ)
            return true
        }
        FrozenZingHiddenPlayer.stop()
        val savedMode = when (p.zingPlayMode) {
            1 -> HiddenMusicPlayer.HiddenMode.V35583_RESILIENT_RANGE
            2 -> HiddenMusicPlayer.HiddenMode.V35583_CONTINUOUS
            3 -> HiddenMusicPlayer.HiddenMode.V35583_CACHE_LOCAL
            4 -> HiddenMusicPlayer.HiddenMode.V2026_HLS_512KB
            5 -> HiddenMusicPlayer.HiddenMode.DIRECT_MP_HEADERS
            6 -> HiddenMusicPlayer.HiddenMode.PROGRESSIVE_STREAM_CACHE
            else -> HiddenMusicPlayer.HiddenMode.V35583_ORIGINAL
        }
        HiddenMusicPlayer.playQueryHidden(context.applicationContext, cleanQ, mode = savedMode)
        return true
    }

    internal fun stopAllHiddenMusicPlayers() {
        FrozenZingHiddenPlayer.stop()
        HiddenMusicPlayer.stop()
    }

    internal fun openYouTube(context: Context, query: String): Boolean {
        // Dừng ngay nhạc ẩn Zing MP3 / HiddenMusicPlayer để YouTube không bị phát đè 2 luồng nhạc cùng lúc
        stopAllHiddenMusicPlayers()
        val installedPkg = CarAppLauncher.resolvePreferredYouTubePackage(context)

        if (query.isNotBlank()) {
            // Tìm nhanh videoId đầu tiên ở luồng nền rồi mở thẳng link watch?v=... để TỰ PHÁT NGAY như Kiki
            val appCtx = context.applicationContext
            routerIoExecutor.execute {
                val videoId = runCatching { fetchFirstYouTubeVideoId(query) }.getOrNull()
                mainHandler.post {
                    if (!videoId.isNullOrBlank()) {
                        val watchUri = Uri.parse("https://www.youtube.com/watch?v=$videoId")
                        val watchIntent = Intent(Intent.ACTION_VIEW, watchUri).apply {
                            if (installedPkg != null) setPackage(installedPkg)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        if (tryStartActivity(appCtx, watchIntent)) return@post
                        val fallbackWatch = Intent(Intent.ACTION_VIEW, watchUri).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        if (tryStartActivity(appCtx, fallbackWatch)) return@post
                    }
                    // Fallback nếu mất mạng hoặc không lấy được videoId -> mở tìm kiếm + tự động bấm video đầu tiên qua Trợ năng!
                    if (installedPkg != null) {
                        val playSearch = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                            setPackage(installedPkg)
                            putExtra(SearchManager.QUERY, query)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        if (tryStartActivity(appCtx, playSearch)) {
                            OxproAccessibilityService.instance?.scheduleAutoClickFirstYouTubeResult()
                            return@post
                        }
                        val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
                            setPackage(installedPkg)
                            putExtra(SearchManager.QUERY, query)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        if (tryStartActivity(appCtx, searchIntent)) {
                            OxproAccessibilityService.instance?.scheduleAutoClickFirstYouTubeResult()
                            return@post
                        }
                    }
                    val webIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    tryStartActivity(appCtx, webIntent)
                }
            }
            return true
        }

        if (installedPkg != null) {
            val launch = context.packageManager.getLaunchIntentForPackage(installedPkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launch != null && tryStartActivity(context, launch)) return true
        }
        return false
    }

    private fun fetchFirstYouTubeVideoId(query: String): String? {
        // Lớp 1 (nhanh & chuẩn nhất): YouTube InnerTube JSON API (/youtubei/v1/search) - không bị trang Consent hay JS rỗng
        val safeQuery = query.replace("\\", "\\\\").replace("\"", "\\\"").trim()
        val videoRendererRegex = REGEX_YT_VIDEO_RENDERER
        val hexEscapedRegex = REGEX_YT_HEX_VIDEO_ID

        val ytClient = SharedHttpClient.withTimeouts(3_500L, 3_500L)
        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        try {
            val body = """{"context":{"client":{"clientName":"WEB","clientVersion":"2.20250101.00.00","hl":"vi","gl":"VN"}},"query":"$safeQuery"}"""
            val apiReq = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
                .header("User-Agent", ua)
                .header("Accept-Language", "vi-VN,vi;q=0.9")
                .post(body.toRequestBody(SharedHttpClient.JSON_MEDIA_TYPE))
                .build()
            ytClient.newCall(apiReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    resp.body?.charStream()?.buffered()?.use { reader ->
                        val sb = StringBuilder(65_536)
                        val chunk = CharArray(8_192)
                        while (sb.length < 360_000) {
                            val n = reader.read(chunk)
                            if (n <= 0) break
                            sb.append(chunk, 0, n)
                            val vr = videoRendererRegex.find(sb)?.groupValues?.getOrNull(1)
                            if (!vr.isNullOrBlank()) return vr
                        }
                        val vr = videoRendererRegex.find(sb)?.groupValues?.getOrNull(1)
                        if (!vr.isNullOrBlank()) return vr
                        val fallback = REGEX_YT_VIDEO_ID.find(sb)?.groupValues?.getOrNull(1)
                        if (!fallback.isNullOrBlank()) return fallback
                    }
                }
            }
        } catch (_: Throwable) {
            // Chuyển sang lớp 2
        }

        // Lớp 2 (dự phòng): tải HTML Desktop kèm cookie CONSENT=YES+cb
        return try {
            val htmlReq = Request.Builder()
                .url("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
                .header("User-Agent", ua)
                .header("Cookie", "CONSENT=YES+cb; PREF=hl=vi&gl=VN")
                .header("Accept-Language", "vi-VN,vi;q=0.9")
                .get()
                .build()
            ytClient.newCall(htmlReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.charStream()?.buffered()?.use { reader ->
                    val sb = StringBuilder(65_536)
                    val chunk = CharArray(8_192)
                    while (sb.length < 380_000) {
                        val n = reader.read(chunk)
                        if (n <= 0) break
                        sb.append(chunk, 0, n)
                        val vr = videoRendererRegex.find(sb)?.groupValues?.getOrNull(1)
                            ?: hexEscapedRegex.find(sb)?.groupValues?.getOrNull(1)
                        if (!vr.isNullOrBlank()) return vr
                    }
                    videoRendererRegex.find(sb)?.groupValues?.getOrNull(1)
                        ?: hexEscapedRegex.find(sb)?.groupValues?.getOrNull(1)
                        ?: REGEX_YT_VIDEO_ID.find(sb)?.groupValues?.getOrNull(1)
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun openVietmap(context: Context): Boolean {
        val candidates = listOf("vn.vietmap.live", "vn.vietmap.s2", "vn.vietmap.s1")
        for (pkg in candidates) {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launch != null && tryStartActivity(context, launch)) return true
        }
        return false
    }

    /**
     * Dẫn đường thông minh: mở đúng ứng dụng dẫn đường được chọn trong Cài đặt
     * (Vietmap Live / Google Maps / Vietmap S2 / Gofa / Navitel / Tự động) với tọa độ & địa chỉ đã tìm từ Google.
     */
    private fun openNavigationSmart(
        context: Context,
        destination: String,
        lat: Double?,
        lon: Double?,
        preferGoogleMaps: Boolean = false,
        explicitNavMode: String? = null,
        anchorLat: Double? = null,
        anchorLon: Double? = null,
        isNearbySearch: Boolean = false
    ): String? {
        val targetMode = when {
            !explicitNavMode.isNullOrBlank() -> explicitNavMode
            preferGoogleMaps -> "GOOGLE_MAPS"
            else -> runCatching { PrefsManager(context).preferredNavApp }.getOrDefault("VIETMAP_LIVE")
        }
        val effectiveAnchor = if (anchorLat != null && anchorLon != null) {
            anchorLat to anchorLon
        } else if (lat == null || lon == null) {
            OnlineQuickLookupEngine.getBestAvailableCoords(context)
        } else null

        val hasExactDestCoords = lat != null && lon != null
        val latStr = lat?.let { String.format(Locale.US, "%.6f", it) }
        val lonStr = lon?.let { String.format(Locale.US, "%.6f", it) }
        val anchorLatStr = effectiveAnchor?.first?.let { String.format(Locale.US, "%.6f", it) }
        val anchorLonStr = effectiveAnchor?.second?.let { String.format(Locale.US, "%.6f", it) }
        val encodedDest = Uri.encode(destination)

        // LUÔN gắn tham số zoom (z=16 cho điểm đến có tọa độ, z=15 quanh GPS xe khi tìm gần đây) -> KHÔNG BAO GIỜ mở bản đồ phóng ra cả châu Á!
        val geoUri = when {
            hasExactDestCoords -> Uri.parse("geo:$latStr,$lonStr?z=16&q=$latStr,$lonStr($encodedDest)")
            anchorLatStr != null && anchorLonStr != null -> Uri.parse("geo:$anchorLatStr,$anchorLonStr?z=15&q=$encodedDest")
            else -> Uri.parse("geo:0,0?z=15&q=$encodedDest")
        }
        val queryGeoUri = if (anchorLatStr != null && anchorLonStr != null) {
            Uri.parse("geo:$anchorLatStr,$anchorLonStr?z=15&q=$encodedDest")
        } else if (hasExactDestCoords) {
            Uri.parse("geo:$latStr,$lonStr?z=16&q=$encodedDest")
        } else {
            Uri.parse("geo:0,0?z=15&q=$encodedDest")
        }

        fun canResolveIntent(intent: Intent): Boolean {
            return runCatching {
                context.packageManager.queryIntentActivities(intent, 0).isNotEmpty()
            }.getOrDefault(false)
        }

        fun launchPackageWithDest(pkg: String, allowDirectLaunchFallback: Boolean = false): Boolean {
            if (!isPackageInstalled(context, pkg)) return false

            if (pkg == "com.google.android.apps.maps") {
                if (hasExactDestCoords) {
                    val gmapNav = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$latStr,$lonStr&mode=d")).apply {
                        setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (canResolveIntent(gmapNav) && tryStartActivity(context, gmapNav)) return true
                } else if (isNearbySearch) {
                    // Tìm danh mục gần đây khi chưa có tọa độ điểm cụ thể -> mở geo:carLat,carLon?z=15&q=... để Google Maps zoom sát ngay quanh xe
                    val gmapNearby = Intent(Intent.ACTION_VIEW, geoUri).apply {
                        setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (canResolveIntent(gmapNearby) && tryStartActivity(context, gmapNearby)) return true
                } else {
                    val gmapNav = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$encodedDest&mode=d")).apply {
                        setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (canResolveIntent(gmapNav) && tryStartActivity(context, gmapNav)) return true
                }
            }

            val vietmapSearchText = if (hasExactDestCoords) {
                String.format(Locale.US, "%.5f, %.5f", lat, lon)
            } else {
                destination
            }

            fun armVietmapAutoStart(alreadyHasPreview: Boolean) {
                if (!pkg.contains("vietmap", ignoreCase = true) || vietmapSearchText.isBlank()) return
                runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("FadilNav", vietmapSearchText))
                }
                OxproAccessibilityService.instance?.autoSearchInVietmapLive(vietmapSearchText, alreadyHasRoutePreview = alreadyHasPreview)
            }

            // Lớp A (đặc trị Vietmap Live v3): Chia sẻ link tọa độ Google Maps qua ACTION_SEND khi có tọa độ điểm đến thật
            if (pkg.contains("vietmap", ignoreCase = true) && hasExactDestCoords) {
                val shareText = "$destination
https://maps.google.com/?q=$latStr,$lonStr"
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    setPackage(pkg)
                    putExtra(Intent.EXTRA_SUBJECT, destination)
                    putExtra(Intent.EXTRA_TEXT, shareText)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (canResolveIntent(shareIntent) && tryStartActivity(context, shareIntent)) {
                    armVietmapAutoStart(alreadyHasPreview = true)
                    return true
                }
            }

            // Lớp B: google.navigation URI (chỉ khi có tọa độ điểm đến thật)
            if (hasExactDestCoords) {
                val navIntent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$latStr,$lonStr&mode=d")).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (canResolveIntent(navIntent) && tryStartActivity(context, navIntent)) {
                    armVietmapAutoStart(alreadyHasPreview = true)
                    return true
                }
            }

            // Lớp C: geo: URI có zoom (z=16 hoặc z=15 quanh GPS xe)
            val geoIntent = Intent(Intent.ACTION_VIEW, geoUri).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (canResolveIntent(geoIntent) && tryStartActivity(context, geoIntent)) {
                armVietmapAutoStart(alreadyHasPreview = hasExactDestCoords)
                return true
            }

            if (hasExactDestCoords) {
                val plainGeo = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$latStr,$lonStr?z=16")).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (canResolveIntent(plainGeo) && tryStartActivity(context, plainGeo)) {
                    armVietmapAutoStart(alreadyHasPreview = true)
                    return true
                }

                val gmapHttp = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://maps.google.com/?q=$latStr,$lonStr")
                ).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (canResolveIntent(gmapHttp) && tryStartActivity(context, gmapHttp)) {
                    armVietmapAutoStart(alreadyHasPreview = true)
                    return true
                }
            }

            val fallbackQueryIntent = Intent(Intent.ACTION_VIEW, queryGeoUri).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (canResolveIntent(fallbackQueryIntent) && tryStartActivity(context, fallbackQueryIntent)) {
                armVietmapAutoStart(alreadyHasPreview = hasExactDestCoords)
                return true
            }

            // Lớp D (CHỐT CHẶN): Nếu là app người dùng đã CHỦ ĐỘNG CHỌN (VD: Vietmap Live) và đã cài trên máy,
            // tuyệt đối KHÔNG âm thầm nhảy sang Google Maps -> mở thẳng app đã chọn + tự gõ tọa độ/từ khóa + bấm Bắt đầu dẫn đường!
            if (allowDirectLaunchFallback) {
                val launch = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (launch != null && tryStartActivity(context, launch)) {
                    armVietmapAutoStart(alreadyHasPreview = false)
                    return true
                }
            }
            return false
        }

        // 1. Ưu tiên mở đúng ứng dụng được người dùng chọn (hoặc override bằng giọng nói)
        val preferred = CarAppLauncher.resolvePreferredNavPackage(context, targetMode)
        if (preferred != null && launchPackageWithDest(preferred.first, allowDirectLaunchFallback = true)) {
            return preferred.second
        }

        // 2. Dự phòng lần lượt các ứng dụng bản đồ khác đã cài
        val fallbacks = listOf("vn.vietmap.live", "com.google.android.apps.maps", "vn.vietmap.s2", "vn.vietmap.s1", "vn.gofa.app", "com.navitel")
        for (pkg in fallbacks) {
            if (pkg == preferred?.first) continue
            if (launchPackageWithDest(pkg)) {
                return CarAppLauncher.navDisplayNameForPackage(pkg)
            }
        }

        val genericGeo = Intent(Intent.ACTION_VIEW, geoUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(context, genericGeo)) return "bản đồ"
        if (openVietmap(context)) return "Vietmap Live"
        return null
    }

    private fun openNavigation(context: Context, destination: String, preferGoogleMaps: Boolean = false): Boolean {
        val appCtx = context.applicationContext
        val low = destination.lowercase(Locale("vi", "VN"))
        val isNearby = listOf("gần đây", "gần nhất", "quanh đây", "xung quanh").any { low.contains(it) } ||
            listOf("nhà thuốc", "hiệu thuốc", "tiệm thuốc", "quán thuốc", "quầy thuốc", "thuốc tây", "cây xăng", "trạm xăng", "quán ăn", "cà phê", "gara", "rửa xe", "atm", "siêu thị").any { low == it }
        val cleanDest = when {
            listOf("nhà thuốc", "hiệu thuốc", "tiệm thuốc", "quán thuốc", "quầy thuốc", "thuốc tây").any { low.contains(it) } -> "nhà thuốc"
            else -> destination.replace(Regex("(?i)\b(ở\s+)?(gần đây|gần nhất|quanh đây|xung quanh)\b"), "").trim().ifBlank { destination }
        }
        if (OnlineQuickLookupEngine.isOnline(appCtx)) {
            routerIoExecutor.execute {
                val found = runCatching {
                    OnlineQuickLookupEngine.findNearestPlace(appCtx, cleanDest, preferNearby = isNearby)
                }.getOrNull()
                mainHandler.post {
                    val navLabel = if (found != null) {
                        if (found.shortAddress.isNotBlank() && !found.name.contains(found.shortAddress, ignoreCase = true)) {
                            "${found.name}, ${found.shortAddress}"
                        } else {
                            found.name
                        }
                    } else cleanDest
                    val carCoords = if (found == null) {
                        OnlineQuickLookupEngine.getBestAvailableCoords(appCtx)
                    } else null
                    openNavigationSmart(
                        context = appCtx,
                        destination = navLabel,
                        lat = found?.lat,
                        lon = found?.lon,
                        preferGoogleMaps = preferGoogleMaps,
                        anchorLat = carCoords?.first,
                        anchorLon = carCoords?.second,
                        isNearbySearch = isNearby
                    )
                }
            }
            return true
        }
        val carCoords = OnlineQuickLookupEngine.getBestAvailableCoords(appCtx)
        return openNavigationSmart(
            context = appCtx,
            destination = cleanDest,
            lat = null,
            lon = null,
            preferGoogleMaps = preferGoogleMaps,
            anchorLat = carCoords?.first,
            anchorLon = carCoords?.second,
            isNearbySearch = isNearby
        ) != null
    }

    private fun openVietmap(context: Context): Boolean {
        val candidates = listOf("vn.vietmap.live", "vn.vietmap.s2", "vn.vietmap.s1")
        for (pkg in candidates) {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launch != null && tryStartActivity(context, launch)) return true
        }
        return false
    }

    /**
     * Dẫn đường thông minh: mở đúng ứng dụng dẫn đường được chọn trong Cài đặt
     * (Vietmap Live / Google Maps / Vietmap S2 / Gofa / Navitel / Tự động) với tọa độ & địa chỉ đã tìm từ Google.
     */
    private fun openNavigationSmart(
        context: Context,
        destination: String,
        lat: Double?,
        lon: Double?,
        preferGoogleMaps: Boolean = false,
        explicitNavMode: String? = null
    ): String? {
        val targetMode = when {
            !explicitNavMode.isNullOrBlank() -> explicitNavMode
            preferGoogleMaps -> "GOOGLE_MAPS"
            else -> runCatching { PrefsManager(context).preferredNavApp }.getOrDefault("VIETMAP_LIVE")
        }
        val geoUri = if (lat != null && lon != null) {
            Uri.parse("geo:$lat,$lon?q=$lat,$lon(${Uri.encode(destination)})")
        } else {
            Uri.parse("geo:0,0?q=${Uri.encode(destination)}")
        }
        val queryGeoUri = Uri.parse("geo:0,0?q=${Uri.encode(destination)}")

        fun canResolveIntent(intent: Intent): Boolean {
            return runCatching {
                context.packageManager.queryIntentActivities(intent, 0).isNotEmpty()
            }.getOrDefault(false)
        }

        fun launchPackageWithDest(pkg: String, allowDirectLaunchFallback: Boolean = false): Boolean {
            if (!isPackageInstalled(context, pkg)) return false
            if (pkg == "com.google.android.apps.maps") {
                val navUri = if (lat != null && lon != null) {
                    Uri.parse("google.navigation:q=$lat,$lon&mode=d")
                } else {
                    Uri.parse("google.navigation:q=${Uri.encode(destination)}&mode=d")
                }
                val gmapNav = Intent(Intent.ACTION_VIEW, navUri).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (canResolveIntent(gmapNav) && tryStartActivity(context, gmapNav)) return true
            }

            val vietmapSearchText = if (lat != null && lon != null) {
                String.format(Locale.US, "%.5f, %.5f", lat, lon)
            } else {
                destination
            }

            fun armVietmapAutoStart(alreadyHasPreview: Boolean) {
                if (!pkg.contains("vietmap", ignoreCase = true) || vietmapSearchText.isBlank()) return
                runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("FadilNav", vietmapSearchText))
                }
                OxproAccessibilityService.instance?.autoSearchInVietmapLive(vietmapSearchText, alreadyHasRoutePreview = alreadyHasPreview)
            }

            // Lớp A (đặc trị Vietmap Live v3): Chia sẻ link tọa độ Google Maps qua ACTION_SEND (giống nút Chia sẻ từ Google Maps -> Vietmap Live)
            if (pkg.contains("vietmap", ignoreCase = true) && lat != null && lon != null) {
                val latStr = String.format(Locale.US, "%.6f", lat)
                val lonStr = String.format(Locale.US, "%.6f", lon)
                val shareText = "$destination\nhttps://maps.google.com/?q=$latStr,$lonStr"
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    setPackage(pkg)
                    putExtra(Intent.EXTRA_SUBJECT, destination)
                    putExtra(Intent.EXTRA_TEXT, shareText)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (canResolveIntent(shareIntent) && tryStartActivity(context, shareIntent)) {
                    armVietmapAutoStart(alreadyHasPreview = true)
                    return true
                }
            }

            // Lớp B: google.navigation URI (nhiều bản Vietmap / bản đồ xe hỗ trợ)
            if (lat != null && lon != null) {
                val navUri = Uri.parse("google.navigation:q=$lat,$lon&mode=d")
                val navIntent = Intent(Intent.ACTION_VIEW, navUri).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (canResolveIntent(navIntent) && tryStartActivity(context, navIntent)) {
                    armVietmapAutoStart(alreadyHasPreview = true)
                    return true
                }
            }

            // Lớp C: geo: URI tiêu chuẩn (có tọa độ + nhãn, hoặc chỉ tọa độ)
            val geoIntent = Intent(Intent.ACTION_VIEW, geoUri).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (canResolveIntent(geoIntent) && tryStartActivity(context, geoIntent)) {
                armVietmapAutoStart(alreadyHasPreview = true)
                return true
            }

            if (lat != null && lon != null) {
                val plainGeo = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lon")).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (canResolveIntent(plainGeo) && tryStartActivity(context, plainGeo)) {
                    armVietmapAutoStart(alreadyHasPreview = true)
                    return true
                }

                val gmapHttp = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://maps.google.com/?q=${String.format(Locale.US, "%.6f", lat)},${String.format(Locale.US, "%.6f", lon)}")
                ).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (canResolveIntent(gmapHttp) && tryStartActivity(context, gmapHttp)) {
                    armVietmapAutoStart(alreadyHasPreview = true)
                    return true
                }
            }

            val fallbackQueryIntent = Intent(Intent.ACTION_VIEW, queryGeoUri).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (canResolveIntent(fallbackQueryIntent) && tryStartActivity(context, fallbackQueryIntent)) {
                armVietmapAutoStart(alreadyHasPreview = true)
                return true
            }

            // Lớp D (CHỐT CHẶN): Nếu là app người dùng đã CHỦ ĐỘNG CHỌN (VD: Vietmap Live) và đã cài trên máy,
            // tuyệt đối KHÔNG âm thầm nhảy sang Google Maps -> mở thẳng app đã chọn + tự gõ tọa độ + tự chọn + bấm Bắt đầu dẫn đường!
            if (allowDirectLaunchFallback) {
                val launch = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (launch != null && tryStartActivity(context, launch)) {
                    armVietmapAutoStart(alreadyHasPreview = false)
                    return true
                }
            }
            return false
        }

        // 1. Ưu tiên mở đúng ứng dụng được người dùng chọn (hoặc override bằng giọng nói)
        val preferred = CarAppLauncher.resolvePreferredNavPackage(context, targetMode)
        if (preferred != null && launchPackageWithDest(preferred.first, allowDirectLaunchFallback = true)) {
            return preferred.second
        }

        // 2. Dự phòng lần lượt các ứng dụng bản đồ khác đã cài
        val fallbacks = listOf("vn.vietmap.live", "com.google.android.apps.maps", "vn.vietmap.s2", "vn.vietmap.s1", "vn.gofa.app", "com.navitel")
        for (pkg in fallbacks) {
            if (pkg == preferred?.first) continue
            if (launchPackageWithDest(pkg)) {
                return CarAppLauncher.navDisplayNameForPackage(pkg)
            }
        }

        val genericGeo = Intent(Intent.ACTION_VIEW, geoUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(context, genericGeo)) return "bản đồ"
        if (openVietmap(context)) return "Vietmap Live"
        return null
    }

    private fun openNavigation(context: Context, destination: String): Boolean {
        val appCtx = context.applicationContext
        val low = destination.lowercase(Locale("vi", "VN"))
        val isNearby = listOf("gần đây", "gần nhất", "quanh đây", "xung quanh").any { low.contains(it) }
        val cleanDest = when {
            listOf("nhà thuốc", "hiệu thuốc", "tiệm thuốc", "quán thuốc", "quầy thuốc", "thuốc tây").any { low.contains(it) } -> "nhà thuốc"
            else -> destination.replace(Regex("(?i)\b(ở\s+)?(gần đây|gần nhất|quanh đây|xung quanh)\b"), "").trim().ifBlank { destination }
        }
        if (OnlineQuickLookupEngine.isOnline(appCtx)) {
            routerIoExecutor.execute {
                val found = runCatching {
                    OnlineQuickLookupEngine.findNearestPlace(appCtx, cleanDest, preferNearby = isNearby)
                }.getOrNull()
                mainHandler.post {
                    val navLabel = if (found != null) {
                        if (found.shortAddress.isNotBlank() && !found.name.contains(found.shortAddress, ignoreCase = true)) {
                            "${found.name}, ${found.shortAddress}"
                        } else {
                            found.name
                        }
                    } else cleanDest
                    val fallbackCoords = if (found == null && isNearby) {
                        OnlineQuickLookupEngine.getBestAvailableCoords(appCtx)
                    } else null
                    openNavigationSmart(
                        context = appCtx,
                        destination = navLabel,
                        lat = found?.lat ?: fallbackCoords?.first,
                        lon = found?.lon ?: fallbackCoords?.second,
                        preferGoogleMaps = false
                    )
                }
            }
            return true
        }
        return openNavigationSmart(appCtx, cleanDest, null, null, preferGoogleMaps = false) != null
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean {
        return CarAppLauncher.startSafe(context, intent)
    }

    /**
     * Gửi trực tiếp broadcast ACTION_MEDIA_BUTTON tới đúng MediaButtonReceiver của gói nhạc (Zing MP3...)
     * để đánh thức PlayerService chạy nền kể cả khi MediaBrowserService bị từ chối hoặc chưa có MediaSession.
     */
    private fun sendTargetedMediaButtonToPackage(
        context: Context,
        pkg: String,
        keyCode: Int,
        onDiagnostic: ((String) -> Unit)? = null
    ): Boolean {
        val receivers = runCatching {
            context.packageManager.queryBroadcastReceivers(
                Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg), 0
            )
        }.getOrDefault(emptyList())
        if (receivers.isEmpty()) {
            onDiagnostic?.invoke("⚠️ Gói $pkg không khai báo MediaButtonReceiver.")
            return false
        }
        val target = receivers.first().activityInfo ?: return false
        val comp = ComponentName(target.packageName, target.name)
        val now = android.os.SystemClock.uptimeMillis()
        val ok = runCatching {
            val downIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                component = comp
                setPackage(pkg)
                putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            }
            val upIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                component = comp
                setPackage(pkg)
                putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(now, now + 40L, KeyEvent.ACTION_UP, keyCode, 0))
            }
            context.sendBroadcast(downIntent)
            context.sendBroadcast(upIntent)
            true
        }.getOrDefault(false)
        onDiagnostic?.invoke("📡 Gửi MediaButton(${keyCode}) -> ${target.name}: $ok")
        return ok
    }

    private fun sendMediaKey(context: Context, keyCode: Int) {
        // Lớp 0: Nếu trình phát nhạc ngầm Kiki-Style của Fadil-HUD đang chạy -> điều khiển trực tiếp tức thì!
        if (FrozenZingHiddenPlayer.handleMediaKey(keyCode) || HiddenMusicPlayer.handleMediaKey(keyCode)) return
        // Lớp 1: Điều khiển trực tiếp MediaController đang gắn với Zing MP3 / trình phát nền (không bị app màn hình chính nuốt phím)
        val directCtrl = activeMediaController
        if (directCtrl != null) {
            val ok = runCatching {
                when (keyCode) {
                    KeyEvent.KEYCODE_MEDIA_NEXT -> directCtrl.transportControls.skipToNext()
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> directCtrl.transportControls.skipToPrevious()
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> directCtrl.transportControls.pause()
                    KeyEvent.KEYCODE_MEDIA_PLAY -> directCtrl.transportControls.play()
                    else -> return@runCatching false
                }
                true
            }.getOrDefault(false)
            if (ok) return
        }
        // Lớp 2: Điều khiển trực tiếp qua MediaSession hệ thống (NotificationListener)
        if (OxproNotificationListenerService.controlActiveMedia(context.applicationContext, keyCode)) {
            return
        }
        // Lớp 3: Fallback gửi phím cứng MediaKey qua AudioManager
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    private fun adjustMusicVolume(context: Context, direction: Int, steps: Int) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            repeat(steps) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            }
        }
    }

    private fun getCurrentVolumeStatusReply(context: Context): String {
        val mcuMax = OxproAccessibilityService.lastKnownMcuMax.coerceIn(10, 100)
        val ipcVol = FytSyuCanbusBridge.liveMcuVolume
        if (ipcVol != null) {
            val pctMcu = kotlin.math.round((ipcVol * 100f) / mcuMax.toFloat()).toInt().coerceIn(0, 100)
            return "Dạ âm lượng loa MCU đầu OXPRO hiện đang ở mức $ipcVol trên $mcuMax ($pctMcu phần trăm) ạ."
        }
        val mcuVol = OxproAccessibilityService.instance?.readStatusBarVolume() ?: OxproAccessibilityService.lastKnownMcuVolume
        if (mcuVol != null) {
            val pctMcu = kotlin.math.round((mcuVol * 100f) / mcuMax.toFloat()).toInt().coerceIn(0, 100)
            return "Dạ âm lượng loa đầu OXPRO hiện đang ở mức $mcuVol trên $mcuMax ($pctMcu phần trăm) ạ."
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "Em chưa đọc được mức âm lượng của màn hình lúc này ạ."
        val cur = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val max = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(15).coerceAtLeast(1)
        val pct = kotlin.math.round((cur * 100f) / max.toFloat()).toInt().coerceIn(0, 100)
        return "Dạ âm lượng Android hiện báo $cur trên $max ($pct phần trăm) ạ."
    }

    private fun setExactMusicVolumeLevel(context: Context, targetLevel: Int): Pair<Int, Int> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 0 to 15
        val max = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(15).coerceAtLeast(1)
        val clamped = targetLevel.coerceIn(0, max)
        runCatching {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, AudioManager.FLAG_SHOW_UI)
        }
        val actual = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(clamped)
        return actual to max
    }

    private fun dispatchMcuVolumeSteps(context: Context, isRaise: Boolean, steps: Int) {
        val count = steps.coerceIn(1, 10)
        val dir = if (isRaise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        val key = if (isRaise) KeyEvent.KEYCODE_VOLUME_UP else KeyEvent.KEYCODE_VOLUME_DOWN
        val bcasts = if (isRaise) {
            listOf("com.ts.MainUI.VOL_UP", "com.syu.ms.vol_up", "com.fyt.vol.up")
        } else {
            listOf("com.ts.MainUI.VOL_DOWN", "com.syu.ms.vol_down", "com.fyt.vol.down")
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        for (i in 0 until count) {
            mainHandler.postDelayed({
                runCatching {
                    am?.adjustVolume(dir, AudioManager.FLAG_SHOW_UI)
                    am?.adjustSuggestedStreamVolume(dir, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI)
                    am?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                    am?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                }
                for (act in bcasts) {
                    runCatching { context.sendBroadcast(Intent(act)) }
                }
            }, i * 85L)
        }
    }

    private fun applySmartVolumeChange(context: Context, lower: String, isRaise: Boolean): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return if (isRaise) "Dạ em tăng âm lượng lên rồi ạ." else "Dạ em giảm âm lượng xuống rồi ạ."
        val cur = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val max = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(15).coerceAtLeast(1)
        val parsed = parseSpokenInt(lower)
        val isPct = lower.contains("%") || lower.contains("phần trăm")

        if (!FytSyuCanbusBridge.isConnected) runCatching { FytSyuCanbusBridge.connect(context) }
        val acc = OxproAccessibilityService.instance
        val mcuBefore = FytSyuCanbusBridge.liveMcuVolume ?: acc?.readStatusBarVolume()

        if (parsed == null) {
            val steps = 3
            val ipcOk = FytSyuCanbusBridge.stepMcuVolumeIpc(isRaise = isRaise, steps = steps)
            if (ipcOk) {
                return if (isRaise) "Dạ em đã tăng thẳng âm lượng loa MCU đầu OXPRO thêm $steps nấc ạ."
                else "Dạ em đã giảm thẳng âm lượng loa MCU đầu OXPRO bớt $steps nấc ạ."
            }
            val touched = acc?.setMcuVolumeViaStatusBar(targetLevel = null, isRaise = isRaise, steps = steps) == true
            if (touched) {
                return if (isRaise) "Dạ em đang kéo tăng âm lượng đầu OXPRO thêm $steps nấc ạ."
                else "Dạ em đang kéo giảm âm lượng đầu OXPRO bớt $steps nấc ạ."
            }
            val delta = if (isRaise) 2 else -2
            val (newCur, maxVol) = setExactMusicVolumeLevel(context, cur + delta)
            dispatchMcuVolumeSteps(context, isRaise, steps = steps)
            return if (isRaise) {
                "Dạ em đã tăng âm lượng lên mức $newCur trên $maxVol ạ."
            } else {
                "Dạ em đã giảm âm lượng xuống mức $newCur trên $maxVol ạ."
            }
        }

        if (isPct) {
            val mcuMax = OxproAccessibilityService.lastKnownMcuMax.coerceIn(10, 100)
            val curPct = if (mcuBefore != null) {
                kotlin.math.round((mcuBefore * 100f) / mcuMax.toFloat()).toInt().coerceIn(0, 100)
            } else {
                kotlin.math.round((cur * 100f) / max.toFloat()).toInt().coerceIn(0, 100)
            }
            val explicitAbsolute = listOf("về ", "thành ", "mức ", "đến ", "tới ", "xuống ", "lên ").any { lower.contains(it) } &&
                !listOf("thêm", "bớt", "nữa", "đi ").any { lower.contains(it) }
            val explicitRelPct = listOf("thêm", "bớt", "nữa", "đi ").any { lower.contains(it) } ||
                (!explicitAbsolute && ((isRaise && parsed <= curPct) || (!isRaise && parsed >= curPct)))
            val targetPct = when {
                explicitRelPct && isRaise -> (curPct + parsed).coerceIn(0, 100)
                explicitRelPct && !isRaise -> (curPct - parsed).coerceIn(0, 100)
                else -> parsed.coerceIn(0, 100)
            }
            return OxproSystemController.setMediaVolumePercent(context, targetPct).spokenReply
        }

        val explicitRelative = listOf("thêm", "bớt", "nấc", "bậc", "đơn vị").any { lower.contains(it) }
        val target = when {
            isRaise && (explicitRelative || parsed <= cur) -> (cur + parsed).coerceIn(0, max)
            isRaise -> parsed.coerceIn(0, max)
            !isRaise && explicitRelative -> (cur - parsed).coerceIn(0, max)
            !isRaise && (lower.contains("xuống") || lower.contains("về") || lower.contains("mức")) -> parsed.coerceIn(0, max)
            else -> (cur - parsed).coerceIn(0, max)
        }
        val mcuTarget = if (explicitRelative) null else parsed.coerceIn(0, 36)
        val steps = if (explicitRelative) parsed.coerceIn(1, 10) else 3
        val ipcOk = if (mcuTarget != null) {
            FytSyuCanbusBridge.setMcuVolumeIpc(mcuTarget)
        } else {
            FytSyuCanbusBridge.stepMcuVolumeIpc(isRaise = isRaise, steps = steps)
        }
        if (ipcOk) {
            return if (mcuTarget != null) {
                "Dạ em đã chỉnh thẳng âm lượng loa MCU đầu OXPRO về mức $mcuTarget trên 36 ạ."
            } else if (isRaise) {
                "Dạ em đã tăng thẳng âm lượng loa MCU đầu OXPRO thêm $steps nấc ạ."
            } else {
                "Dạ em đã giảm thẳng âm lượng loa MCU đầu OXPRO bớt $steps nấc ạ."
            }
        }

        val touched = acc?.setMcuVolumeViaStatusBar(targetLevel = mcuTarget, isRaise = isRaise, steps = steps) == true
        if (touched) {
            return if (mcuTarget != null) {
                "Dạ em đang kéo thanh âm lượng đầu OXPRO về mức $mcuTarget ạ."
            } else if (isRaise) {
                "Dạ em đang kéo tăng âm lượng đầu OXPRO thêm $steps nấc ạ."
            } else {
                "Dạ em đang kéo giảm âm lượng đầu OXPRO bớt $steps nấc ạ."
            }
        }
        val (newCur, maxVol) = setExactMusicVolumeLevel(context, target)
        dispatchMcuVolumeSteps(context, isRaise, steps)

        return when {
            isRaise && (explicitRelative || parsed <= cur) ->
                "Dạ em đã tăng âm lượng thêm $parsed nấc, hiện đang ở mức $newCur trên $maxVol ạ."
            isRaise ->
                "Dạ em đã tăng âm lượng lên mức $newCur trên $maxVol ạ."
            explicitRelative ->
                "Dạ em đã giảm âm lượng bớt $parsed nấc, hiện đang ở mức $newCur trên $maxVol ạ."
            else ->
                "Dạ em đã giảm âm lượng xuống mức $newCur trên $maxVol ạ."
        }
    }

    private fun getCurrentBrightnessStatusReply(context: Context): String {
        val synced = OxproAccessibilityService.lastAppliedBrightnessPct
        if (synced != null) {
            return "Dạ độ sáng màn hình OXPRO hiện đang ở mức khoảng $synced phần trăm ạ."
        }
        val raw = runCatching {
            android.provider.Settings.System.getInt(context.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, -1)
        }.getOrDefault(-1)
        if (raw < 0) return "Em chưa đọc được độ sáng màn hình hiện tại ạ."
        val pct = kotlin.math.round((raw * 100f) / 255f).toInt().coerceIn(0, 100)
        return "Dạ độ sáng màn hình Android đang báo khoảng $pct phần trăm ạ."
    }

    private fun getCurrentNetworkStatusReply(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return "Em chưa kiểm tra được trạng thái mạng lúc này ạ."
        val net = cm.activeNetwork ?: return "Dạ màn hình hiện đang mất kết nối mạng ạ."
        val caps = cm.getNetworkCapabilities(net) ?: return "Dạ màn hình hiện đang mất kết nối mạng ạ."
        return when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ->
                "Dạ màn hình đang kết nối mạng Wi-Fi ổn định ạ."
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) ->
                "Dạ màn hình đang kết nối mạng di động 4G ổn định ạ."
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) ->
                "Dạ màn hình đang có kết nối mạng dây ổn định ạ."
            else ->
                "Dạ màn hình đang có kết nối internet ạ."
        }
    }

    /**
     * Phân tích số nguyên 0..100 từ cả chữ số Ả Rập ("3", "15", "50%")
     * lẫn số đọc tiếng Việt ("ba", "năm", "mười", "mười lăm", "hai mươi", "năm mươi").
     */
    private fun parseSpokenInt(lower: String): Int? {
        REGEX_NUM_1_3.find(lower)?.value?.toIntOrNull()?.let { return it }
        if (lower.contains("một trăm")) return 100
        val units = mapOf(
            "không" to 0, "một" to 1, "mốt" to 1, "hai" to 2, "ba" to 3,
            "bốn" to 4, "tư" to 4, "năm" to 5, "lăm" to 5, "nhăm" to 5,
            "sáu" to 6, "bảy" to 7, "bẩy" to 7, "tám" to 8, "chín" to 9
        )
        val tokens = lower.replace(REGEX_NON_LETTER_SPACE, " ").split(REGEX_WHITESPACE).filter { it.isNotBlank() }
        for (i in tokens.indices) {
            val t = tokens[i]
            if (t == "mười") {
                val nextUnit = tokens.getOrNull(i + 1)?.let { units[it] } ?: 0
                return 10 + nextUnit
            }
            val tensDigit = units[t]
            if (tensDigit != null && tensDigit in 2..9 && tokens.getOrNull(i + 1) == "mươi") {
                val nextUnit = tokens.getOrNull(i + 2)?.let { units[it] } ?: 0
                return tensDigit * 10 + nextUnit
            }
        }
        // Số đơn 0..9 (ưu tiên đứng sau động từ/từ khóa số lượng hoặc ở cuối câu)
        for (i in tokens.indices.reversed()) {
            val v = units[tokens[i]]
            if (v != null) return v
        }
        return null
    }

    private fun extractQuery(raw: String, prefixes: List<String>): String {
        var result = raw.trim()
            .replace(REGEX_QUERY_LEAD_STRIP, "")
            .replace(REGEX_QUERY_TAIL_STRIP, "")
            .trim()
        val sorted = prefixes.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }
        for (p in sorted) {
            val rx = prefixRegexCache.getOrPut(p) {
                Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(p) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
            }
            result = result.replace(rx, " ")
        }
        return result.replace(REGEX_WHITESPACE, " ").trim()
    }

    /**
     * Tổng hợp kiểm tra xe trước khi đi xa trong 3 câu tiếng Việt đời thường, dễ hiểu cho người mới lái.
     */
    fun buildPreTripCheckSummary(context: Context, telemetry: TelemetryData?): String {
        val prefs = PrefsManager(context)
        val issues = mutableListOf<String>()
        val okParts = mutableListOf<String>()

        // 1. Sức khỏe máy & điện (OBD2 hoặc chế độ OXPRO)
        val sentence1 = when {
            telemetry == null || telemetry.isOxproStandalone -> {
                "Hiện xe đang chạy chế độ OXPRO độc lập chưa cắm cổng OBD2 nên em chưa đọc được nước máy và bình điện."
            }
            else -> {
                val ect = telemetry.coolantTempC
                val volt = telemetry.voltageV
                if (ect != null && ect >= prefs.ectWarnTempC) {
                    issues.add("nước làm mát hơi nóng (${ect}°C)")
                } else if (ect != null) {
                    okParts.add("máy mát ổn định (${ect}°C)")
                }
                if (volt != null && volt < prefs.voltAccMin) {
                    issues.add("bình điện hơi yếu (${String.format(Locale.US, "%.1f", volt)}V)")
                } else if (volt != null) {
                    okParts.add("bình điện khỏe (${String.format(Locale.US, "%.1f", volt)}V)")
                }
                val fuelPct = telemetry.fuelLevelPct
                if (fuelPct != null) {
                    val estKm = ((fuelPct / 100.0) * 32.0 / 6.8 * 100.0).toInt().coerceAtLeast(0)
                    if (estKm < 80) {
                        issues.add("xăng còn ít (đi được khoảng $estKm cây)")
                    } else {
                        okParts.add("xăng đi được khoảng $estKm cây")
                    }
                }
                if (issues.isEmpty()) {
                    "Kiểm tra nhanh xe ổn: ${okParts.ifEmpty { listOf("động cơ vận hành bình thường") }.joinToString(", ")}."
                } else {
                    "Lưu ý trước khi đi xa: ${issues.joinToString(", ")}."
                }
            }
        }

        // 2. Bảo dưỡng, lốp & giấy tờ
        val remindItems = mutableListOf<String>()
        val inspDays = DateReminderHelper.daysRemaining(prefs.inspectionDueDate)
        if (inspDays != null && inspDays <= 14) {
            remindItems.add(if (inspDays < 0) "đăng kiểm đã quá hạn" else "đăng kiểm còn $inspDays ngày")
        }
        val insDays = DateReminderHelper.daysRemaining(prefs.insuranceDueDate)
        if (insDays != null && insDays <= 14) {
            remindItems.add(if (insDays < 0) "bảo hiểm đã quá hạn" else "bảo hiểm còn $insDays ngày")
        }
        if (prefs.totalOdoKm > 0f && prefs.lastOilChangeKm > 0f) {
            val oilLeft = prefs.oilIntervalKm - (prefs.totalOdoKm - prefs.lastOilChangeKm).toInt()
            if (oilLeft <= 500) {
                remindItems.add(if (oilLeft <= 0) "đã đến hạn thay dầu máy" else "còn khoảng $oilLeft cây nữa thay dầu máy")
            }
        }
        val tireAgeDays = if (prefs.lastTireCheckMs > 0L) ((System.currentTimeMillis() - prefs.lastTireCheckMs) / 86_400_000L).toInt() else 999
        if (tireAgeDays >= 14) {
            remindItems.add("đã lâu chưa kiểm tra áp suất 4 lốp")
        }
        val sentence2 = if (remindItems.isEmpty()) {
            "Giấy tờ đăng kiểm, bảo hiểm, dầu máy và lịch bơm lốp đều đang trong hạn an toàn."
        } else {
            "Về bảo dưỡng và giấy tờ: ${remindItems.joinToString(", ")}."
        }

        // 3. Lời khuyên hành động rõ ràng
        val sentence3 = if (issues.isEmpty() && remindItems.isEmpty()) {
            "Xe sẵn sàng lên đường, nhớ thắt dây an toàn, hạ hết phanh tay và chúc anh thượng lộ bình an!"
        } else {
            "Anh nên xử lý sớm các mục trên trước khi chạy đường dài cho yên tâm tuyệt đối nhé!"
        }
        return "$sentence1 $sentence2 $sentence3"
    }
}
