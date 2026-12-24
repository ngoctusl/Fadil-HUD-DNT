package com.fadil.obdhud.assistant

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.KeyEvent
import com.fadil.obdhud.data.DriveMood
import com.fadil.obdhud.data.EdgeLedMode
import com.fadil.obdhud.data.FuelLedgerRepository
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.service.ObdForegroundService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

    private val mainHandler = Handler(Looper.getMainLooper())
    private val CMD_REGEX = Regex("\\[CMD:([A-Z_]+):([^\\]]*)\\]")

    fun tryHandleLocalCommand(
        context: Context,
        rawText: String,
        telemetry: TelemetryData? = null
    ): CommandResult {
        val text = rawText.trim()
        val lower = text.lowercase(Locale.ROOT)
        if (lower.isBlank()) return CommandResult(false)

        // 1. Điều khiển âm lượng
        when {
            lower.contains("tăng âm lượng") || lower.contains("to lên") || lower.contains("mở to") -> {
                adjustMusicVolume(context, AudioManager.ADJUST_RAISE, steps = 2)
                return CommandResult(true, "Đã tăng âm lượng.", shouldAutoMinimize = true)
            }
            lower.contains("giảm âm lượng") || lower.contains("nhỏ lại") || lower.contains("nhỏ xuống") -> {
                adjustMusicVolume(context, AudioManager.ADJUST_LOWER, steps = 2)
                return CommandResult(true, "Đã giảm âm lượng.", shouldAutoMinimize = true)
            }
            lower.contains("tắt tiếng") || lower.contains("im lặng") -> {
                adjustMusicVolume(context, AudioManager.ADJUST_MUTE, steps = 1)
                return CommandResult(true, "", shouldAutoMinimize = true)
            }
        }

        // 2. Điều khiển phát nhạc (Zing MP3 / YouTube / MediaSession)
        when {
            lower.contains("qua bài") || lower.contains("chuyển bài") || lower.contains("bài tiếp") || lower.contains("next") -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
                return CommandResult(true, "Đã chuyển bài tiếp theo.", shouldAutoMinimize = true)
            }
            lower.contains("bài trước") || lower.contains("quay lại bài") || lower.contains("lùi bài") -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                return CommandResult(true, "Đã quay lại bài trước.", shouldAutoMinimize = true)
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

        // 3. Mở Zing MP3 (kèm tìm & phát bài hát nếu có)
        if (lower.contains("zing") || lower.startsWith("mở nhạc") || lower.startsWith("bật nhạc") || lower.startsWith("phát nhạc") || lower.startsWith("nghe nhạc")) {
            if (!lower.contains("youtube") && !lower.contains("du túp")) {
                val query = extractQuery(
                    text,
                    listOf(
                        "mở bài hát", "bật bài hát", "phát bài hát", "nghe bài hát",
                        "mở bài", "bật bài", "phát bài", "nghe bài",
                        "mở nhạc", "bật nhạc", "phát nhạc", "nghe nhạc",
                        "mở zing mp3", "mở zing", "trên zing mp3", "trên zing", "zing mp3", "zing"
                    )
                )
                val ok = openZingMp3(context, query)
                val reply = if (!ok) {
                    "Chưa thấy ứng dụng Zing MP3 trên màn hình xe."
                } else if (query.isNotBlank()) {
                    "Đang mở Zing MP3 tìm bài $query."
                } else {
                    "Đang mở Zing MP3."
                }
                return CommandResult(true, reply, shouldAutoMinimize = ok)
            }
        }

        // 4. Mở YouTube
        if (lower.contains("youtube") || lower.contains("du túp") || lower.contains("mở video")) {
            val query = extractQuery(
                text,
                listOf("mở youtube", "mở video", "trên youtube", "youtube", "du túp", "tìm")
            )
            val ok = openYouTube(context, query)
            val reply = if (!ok) {
                "Không tìm thấy ứng dụng YouTube trên màn hình."
            } else if (query.isNotBlank()) {
                "Đang mở YouTube tìm $query."
            } else {
                "Đang mở YouTube."
            }
            return CommandResult(true, reply, shouldAutoMinimize = ok)
        }

        // 5. Mở Vietmap Live / Dẫn đường Google Maps
        if (lower.contains("vietmap") || lower.contains("việt map") || lower.contains("bản đồ")) {
            val ok = openVietmap(context)
            return CommandResult(
                true,
                if (ok) "Đang mở Vietmap Live." else "Không tìm thấy Vietmap trên màn hình.",
                shouldAutoMinimize = ok
            )
        }
        if (lower.startsWith("dẫn đường") || lower.startsWith("chỉ đường") || lower.contains("đi đến ") || lower.contains("về ")) {
            if (lower.contains("dẫn đường") || lower.contains("chỉ đường") || lower.contains("google map")) {
                val dest = extractQuery(
                    text,
                    listOf("dẫn đường đến", "dẫn đường tới", "dẫn đường về", "dẫn đường", "chỉ đường đến", "chỉ đường tới", "chỉ đường về", "chỉ đường", "bằng google maps", "google maps")
                )
                val ok = openNavigation(context, dest)
                val reply = if (dest.isNotBlank() && ok) "Đang mở dẫn đường đến $dest." else if (ok) "Đang mở bản đồ dẫn đường." else "Không mở được ứng dụng bản đồ."
                return CommandResult(true, reply, shouldAutoMinimize = ok)
            }
        }

        // 5B. Chuyển 3 Chế độ Khoang lái xe sang (Drive Moods)
        if (lower.contains("chế độ thư giãn") || lower.contains("đi phố")) {
            return applyMoodCommand(context, DriveMood.CHILL)
        }
        if (lower.contains("chế độ đổ đèo") || lower.contains("chế độ leo đèo") || lower.contains("chế độ thể thao")) {
            return applyMoodCommand(context, DriveMood.MOUNTAIN)
        }
        if (lower.contains("chế độ lái đêm") || lower.contains("chế độ ban đêm")) {
            return applyMoodCommand(context, DriveMood.NIGHT_CALM)
        }

        // 6A. Đổi nhanh các chế độ nháy màn & đánh nhạc mờ VIP bằng giọng nói
        val requestedLedMode = when {
            lower.contains("cột sóng") || lower.contains("equalizer") -> EdgeLedMode.MUSIC_EQ_OVERLAY
            lower.contains("sóng mờ") || lower.contains("sóng lụa") || lower.contains("đánh nhạc mờ") -> EdgeLedMode.MUSIC_WAVE_OVERLAY
            lower.contains("cực quang") || lower.contains("maybach") -> EdgeLedMode.VIP_AURORA_PULSE
            lower.contains("sao chổi") || lower.contains("tia sáng") -> EdgeLedMode.VIP_STROBE_BEAM
            lower.contains("đổi kiểu đèn") || lower.contains("đổi kiểu nháy") || lower.contains("đổi đèn viền") -> {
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

        // 6. Điều khiển đèn viền LED 4 cạnh
        if (lower.contains("đèn viền") || lower.contains("viền led")) {
            val prefs = PrefsManager(context)
            val turnOn = lower.contains("bật") || lower.contains("mở")
            val turnOff = lower.contains("tắt") || lower.contains("ẩn")
            if (turnOn || turnOff) {
                prefs.edgeLedEnabled = turnOn
                context.startService(
                    Intent(context, ObdForegroundService::class.java)
                        .setAction(ObdForegroundService.ACTION_REFRESH_PREFS)
                )
                return CommandResult(
                    true,
                    if (turnOn) "Đã bật đèn viền 4 cạnh." else "Đã tắt đèn viền 4 cạnh.",
                    shouldAutoMinimize = true
                )
            }
        }

        // 6B. Bật/tắt tự động tăng âm lượng theo tốc độ (SDVC)
        if (lower.contains("tự động âm lượng") || lower.contains("âm lượng theo tốc độ")) {
            val prefs = PrefsManager(context)
            val turnOn = lower.contains("bật") || lower.contains("mở")
            val turnOff = lower.contains("tắt")
            if (turnOn || turnOff) {
                prefs.speedAutoVolumeEnabled = turnOn
                return CommandResult(
                    true,
                    if (turnOn) "Đã bật tự động tăng âm lượng theo tốc độ xe." else "Đã tắt tự động tăng âm lượng theo tốc độ.",
                    shouldAutoMinimize = true
                )
            }
        }

        // 6C. Hỏi giờ / ngày hoàn toàn OFFLINE
        if (lower.contains("mấy giờ") || lower.contains("bây giờ là mấy giờ") || lower.contains("hôm nay ngày mấy") || lower.contains("hôm nay thứ mấy")) {
            val now = Date()
            val timeStr = SimpleDateFormat("HH 'giờ' mm 'phút'", Locale("vi", "VN")).format(now)
            val dateStr = SimpleDateFormat("EEEE, 'ngày' dd 'tháng' MM 'năm' yyyy", Locale("vi", "VN")).format(now)
            return CommandResult(true, "Bây giờ là $timeStr, $dateStr.", shouldAutoMinimize = false)
        }

        // 6D. Tìm vị trí đỗ xe gần nhất đã lưu bằng GPS
        if (lower.contains("xe đỗ ở đâu") || lower.contains("vị trí đỗ xe") || lower.contains("tìm xe")) {
            val prefs = PrefsManager(context)
            val lat = prefs.lastParkedLat
            val lon = prefs.lastParkedLon
            if (lat == 0.0 && lon == 0.0) {
                return CommandResult(true, "Fadil chưa có tọa độ đỗ xe nào được lưu. Khi kết thúc chuyến đi có GPS, Fadil sẽ tự ghim vị trí đỗ xe cho quý khách.", shouldAutoMinimize = false)
            }
            val uri = Uri.parse("geo:$lat,$lon?q=$lat,$lon(Vị trí đỗ xe Fadil)")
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

        // 6E. Hỏi tốc độ, độ cao, độ dốc, hướng đi hoàn toàn OFFLINE (chạy cả khi chưa cắm Vgate)
        if (lower.contains("tốc độ bao nhiêu") || lower.contains("đang đi bao nhiêu") || lower.contains("độ cao bao nhiêu") || lower.contains("hướng nào") || lower.contains("độ dốc")) {
            val parts = mutableListOf<String>()
            telemetry?.speedKmh?.let { parts.add("Tốc độ hiện tại $it ki-lô-mét trên giờ") }
            if (!telemetry?.headingVi.isNullOrBlank()) parts.add("đang đi hướng ${telemetry?.headingVi}")
            telemetry?.altitudeM?.let { parts.add("độ cao $it mét") }
            telemetry?.slopePct?.let {
                val slp = String.format(Locale.US, "%.1f", kotlin.math.abs(it)).replace(".", " phẩy ")
                val dir = if (it >= 0) "lên dốc" else "xuống dốc"
                parts.add("$dir $slp phần trăm")
            }
            val reply = if (parts.isEmpty()) "Chưa bắt được tín hiệu GPS từ màn hình." else parts.joinToString(", ") + "."
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        // 6F. Hỏi tình trạng màn hình OXPRO & kết nối Wi-Fi hoàn toàn OFFLINE
        if (lower.contains("màn hình thế nào") || lower.contains("thông số màn hình") || lower.contains("nhiệt độ màn hình") || lower.contains("wi-fi thế nào") || lower.contains("wifi thế nào")) {
            val parts = mutableListOf<String>()
            telemetry?.headUnitTempC?.let { parts.add("Nhiệt độ chip màn hình OXPRO đang là $it độ C") }
            telemetry?.freeRamPct?.let { parts.add("RAM còn trống $it phần trăm") }
            val net = if (telemetry?.isOnline == true) {
                val bars = telemetry.wifiLevel.coerceIn(0, 4)
                "Wi-Fi đang kết nối mức $bars trên 4 vạch"
            } else {
                "hiện chưa có kết nối mạng"
            }
            parts.add(net)
            telemetry?.gpsAccuracyM?.let { parts.add("sai số GPS $it mét") }
            return CommandResult(true, parts.joinToString(", ") + ".", shouldAutoMinimize = false)
        }

        // 6G. Hỏi sổ xăng & tiền xăng tháng này hoàn toàn OFFLINE
        if (lower.contains("sổ xăng") || lower.contains("tiền xăng") || lower.contains("đổ xăng")) {
            val prefs = PrefsManager(context)
            val ledger = FuelLedgerRepository(context)
            val monthVnd = ledger.getCurrentMonthTotalVnd()
            val veStr = String.format(Locale.US, "%.2f", prefs.fuelVeMultiplier).replace(".", " phẩy ")
            val reply = if (monthVnd > 0L) {
                val kVnd = monthVnd / 1000L
                "Fadil báo cáo, tổng tiền xăng quý khách đã ghi trong tháng này là $kVnd nghìn đồng. Hệ số hiệu chỉnh tiêu hao VE hiện tại là $veStr."
            } else {
                "Fadil chưa thấy lần đổ xăng nào được ghi trong tháng này. Quý khách có thể bấm Sổ tháng trên màn hình chính để ghi đổ xăng nhé."
            }
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }

        // 6H. Bạn đồng hành Offline: Đố vui, Đáp án, Trí nhớ lịch sử mở máy, Bật/tắt lắng nghe
        if (lower.contains("đố vui") || lower.contains("câu đố") || lower.contains("chán quá") || lower.contains("buồn quá")) {
            val reply = CompanionMemoryStore(context).pickNextRiddle()
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }
        if (lower.contains("đáp án") || lower.contains("bật mí") || lower.contains("trả lời đi")) {
            val reply = CompanionMemoryStore(context).consumePendingRiddleAnswer()
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }
        if (lower.contains("fadil nhớ gì") || lower.contains("hôm nay đi mấy chuyến") || lower.contains("mở máy mấy lần")) {
            val reply = CompanionMemoryStore(context).buildMemorySummaryReply()
            return CommandResult(true, reply, shouldAutoMinimize = false)
        }
        if (lower.contains("bạn đồng hành") || lower.contains("lắng nghe không gian")) {
            val prefs = PrefsManager(context)
            val turnOn = lower.contains("bật") || lower.contains("mở")
            val turnOff = lower.contains("tắt")
            if (turnOn || turnOff) {
                if (lower.contains("lắng nghe")) prefs.ambientMicWatchEnabled = turnOn else prefs.companionModeEnabled = turnOn
                context.startService(Intent(context, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_REFRESH_PREFS))
                val reply = if (turnOn) "Fadil đã bật chế độ bạn đồng hành lắng nghe thông minh cho quý khách." else "Fadil đã tạm tắt chế độ bạn đồng hành tự gợi chuyện."
                return CommandResult(true, reply, shouldAutoMinimize = true)
            }
        }

        // 7. Hỏi tình trạng sức khỏe xe hoàn toàn OFFLINE
        if (lower.contains("tình trạng xe") || lower.contains("xe khỏe không") || lower.contains("xe thế nào") ||
            lower.contains("nhiệt độ nước") || lower.contains("ắc quy bao nhiêu") || lower.contains("kiểm tra xe")
        ) {
            return CommandResult(true, buildVehicleStatusReply(telemetry), shouldAutoMinimize = false)
        }

        return CommandResult(false)
    }

    /**
     * Tách và thực thi các thẻ lệnh [CMD:TYPE:ARG] từ câu trả lời của Gemini Pro.
     * Trả về Pair(văn bản sạch để đọc TTS, có mở app khác hay không).
     */
    fun processGeminiResponseAndExecute(context: Context, rawReply: String): Pair<String, Boolean> {
        var executedExternalApp = false
        val matches = CMD_REGEX.findAll(rawReply).toList()
        for (m in matches) {
            val cmdType = m.groupValues[1].trim().uppercase(Locale.ROOT)
            val arg = m.groupValues[2].trim()
            when (cmdType) {
                "ZING", "MUSIC" -> {
                    if (openZingMp3(context, arg)) executedExternalApp = true
                }
                "YT", "YOUTUBE" -> {
                    if (openYouTube(context, arg)) executedExternalApp = true
                }
                "VIETMAP" -> {
                    if (openVietmap(context)) executedExternalApp = true
                }
                "MAP", "NAV" -> {
                    if (openNavigation(context, arg)) executedExternalApp = true
                }
                "MEDIA" -> {
                    when (arg.uppercase(Locale.ROOT)) {
                        "NEXT" -> sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
                        "PREV" -> sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                        "PAUSE" -> sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
                        "PLAY" -> sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
                        "VOL_UP" -> adjustMusicVolume(context, AudioManager.ADJUST_RAISE, 2)
                        "VOL_DOWN" -> adjustMusicVolume(context, AudioManager.ADJUST_LOWER, 2)
                    }
                }
                "MOOD" -> {
                    val mood = when (arg.uppercase(Locale.ROOT)) {
                        "MOUNTAIN", "SPORT" -> DriveMood.MOUNTAIN
                        "NIGHT", "NIGHT_CALM" -> DriveMood.NIGHT_CALM
                        else -> DriveMood.CHILL
                    }
                    applyMoodCommand(context, mood)
                }
                "LED" -> {
                    val prefs = PrefsManager(context)
                    prefs.edgeLedEnabled = arg.equals("ON", ignoreCase = true)
                    context.startService(
                        Intent(context, ObdForegroundService::class.java)
                            .setAction(ObdForegroundService.ACTION_REFRESH_PREFS)
                    )
                }
            }
        }
        val cleanText = rawReply
            .replace(CMD_REGEX, "")
            .replace(Regex("[*#`_]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleanText to executedExternalApp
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
        return "Từ giờ bạn là trợ lý thông minh tên là Fadil trên xe ô tô VinFast Fadil, luôn tự xưng là Fadil và gọi người ngồi trên xe là quý khách. " +
            "Hãy trò chuyện thân thiện, ngắn gọn (2-3 câu, dễ nghe bằng giọng nói khi đang lái xe), không dùng ký tự markdown hay emoji. " +
            "Khi quý khách muốn mở ứng dụng hoặc điều khiển nhạc, Fadil hãy trả lời lịch sự, ngắn gọn rồi thêm ĐÚNG 1 thẻ lệnh ở cuối câu: " +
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
        return CommandResult(true, "Fadil đã chuyển sang chế độ khoang lái ${mood.labelVi} cho quý khách.", shouldAutoMinimize = true)
    }

    private fun buildVehicleStatusReply(data: TelemetryData?): String {
        if (data == null) {
            return "Hiện chưa có dữ liệu cảm biến từ màn hình."
        }
        if (data.coolantTempC == null && data.voltageV == null) {
            val sb = StringBuilder("Fadil đang chạy chế độ thông minh OXPRO chưa cắm OBD2: ")
            data.speedKmh?.let { sb.append("Tốc độ GPS $it ki-lô-mét trên giờ. ") }
            data.altitudeM?.let { sb.append("Độ cao $it mét. ") }
            sb.append("Điểm lái êm đạt ${data.ecoScore} trên 100. ")
            data.headUnitTempC?.let { sb.append("Nhiệt độ màn hình $it độ C. ") }
            sb.append("Khi cắm cục Vgate iCar Pro vào, Fadil sẽ đọc thêm nhiệt độ nước, ắc quy và mã lỗi động cơ cho quý khách.")
            return sb.toString()
        }
        val sb = StringBuilder("Tình trạng xe hiện tại: ")
        data.coolantTempC?.let { sb.append("Nhiệt độ nước làm mát $it độ C. ") }
        data.voltageV?.let {
            if (it > 5.0) {
                val vStr = String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")
                sb.append("Điện áp $vStr vôn. ")
            }
        }
        sb.append("Điểm sức khỏe xe đạt ${data.vehicleHealthScore} trên 100.")
        return sb.toString()
    }

    private fun openZingMp3(context: Context, query: String): Boolean {
        val pkg = "com.zing.mp3"
        if (query.isNotBlank()) {
            // Ưu tiên chuẩn MEDIA_PLAY_FROM_SEARCH cho Zing MP3 tự tìm & phát
            val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                setPackage(pkg)
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                putExtra(SearchManager.QUERY, query)
                putExtra(MediaStore.EXTRA_MEDIA_TITLE, query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, playIntent)) return true

            val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
                setPackage(pkg)
                putExtra(SearchManager.QUERY, query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, searchIntent)) return true
        }
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (launch != null && tryStartActivity(context, launch)) {
            mainHandler.postDelayed({ sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY) }, 1200L)
            return true
        }
        return false
    }

    private fun openYouTube(context: Context, query: String): Boolean {
        val candidates = listOf("com.google.android.youtube", "app.revanced.android.youtube", "com.liskovsoft.smarttubetv.beta")
        if (query.isNotBlank()) {
            for (pkg in candidates) {
                val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
                    setPackage(pkg)
                    putExtra(SearchManager.QUERY, query)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (tryStartActivity(context, searchIntent)) return true
            }
            val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return tryStartActivity(context, webIntent)
        }
        for (pkg in candidates) {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launch != null && tryStartActivity(context, launch)) return true
        }
        return false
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

    private fun openNavigation(context: Context, destination: String): Boolean {
        if (destination.isNotBlank()) {
            val navIntent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=${Uri.encode(destination)}")).apply {
                setPackage("com.google.android.apps.maps")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, navIntent)) return true

            val genericGeo = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(destination)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, genericGeo)) return true
        }
        return openVietmap(context) || (context.packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            tryStartActivity(context, it)
        } ?: false)
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean {
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun sendMediaKey(context: Context, keyCode: Int) {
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

    private fun extractQuery(raw: String, prefixes: List<String>): String {
        var result = raw.trim()
        val sorted = prefixes.sortedByDescending { it.length }
        for (p in sorted) {
            result = result.replace(Regex(Regex.escape(p), RegexOption.IGNORE_CASE), " ")
        }
        return result.replace(Regex("\\s+"), " ").trim()
    }
}
