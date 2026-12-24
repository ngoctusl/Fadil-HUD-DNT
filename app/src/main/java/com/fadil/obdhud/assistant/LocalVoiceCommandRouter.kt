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
import java.net.HttpURLConnection
import java.net.URL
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
        telemetry: TelemetryData? = null,
        onAsyncStatus: ((header: String, body: String, speakNow: Boolean) -> Unit)? = null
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

        // 3 & 4. Mở bài hát / nhạc / video kiểu Kiki Auto (tự động phát ngay trên Zing MP3 / YouTube / ReVanced / Spotify)
        val isYouTubeIntent = lower.contains("youtube") || lower.contains("du túp") || lower.contains("mở video") || lower.contains("xem video")
        val isSpotifyIntent = lower.contains("spotify")
        val isZingIntent = lower.contains("zing")
        val isSongOrMusicIntent = isZingIntent || isSpotifyIntent || isYouTubeIntent ||
            listOf(
                "mở bài hát", "bật bài hát", "phát bài hát", "nghe bài hát", "hát bài",
                "mở bài ", "bật bài ", "phát bài ", "nghe bài ", "cho nghe bài",
                "mở nhạc", "bật nhạc", "phát nhạc", "nghe nhạc", "cho nghe nhạc", "mở ca khúc", "bật ca khúc"
            ).any { lower.contains(it) }

        if (isSongOrMusicIntent) {
            val query = extractQuery(
                text,
                listOf(
                    "vinfast fadil", "fadil ơi", "fadil", "em ơi", "giúp anh", "giúp mình", "giúp em", "hãy",
                    "cho nghe bài hát", "cho nghe bài", "cho nghe nhạc", "cho nghe",
                    "mở bài hát", "bật bài hát", "phát bài hát", "nghe bài hát", "hát bài",
                    "mở ca khúc", "bật ca khúc", "mở bài", "bật bài", "phát bài", "nghe bài",
                    "mở nhạc", "bật nhạc", "phát nhạc", "nghe nhạc",
                    "mở video", "xem video", "mở youtube", "trên youtube", "youtube", "du túp",
                    "mở zing mp3", "mở zing", "trên zing mp3", "trên zing", "zing mp3", "zing",
                    "mở spotify", "trên spotify", "spotify", "tìm bài", "tìm"
                )
            )
            val appUsed = playMusicLikeKiki(
                context = context,
                query = query,
                preferYouTube = isYouTubeIntent,
                preferZing = isZingIntent,
                preferSpotify = isSpotifyIntent
            )
            val reply = when {
                appUsed == null -> "Chưa tìm thấy ứng dụng nghe nhạc hoặc YouTube trên màn hình xe."
                query.isNotBlank() -> "Đang mở $appUsed phát bài $query cho quý khách."
                else -> "Đang mở $appUsed cho quý khách."
            }
            return CommandResult(true, reply, shouldAutoMinimize = appUsed != null)
        }

        // 5. Dẫn đường & tìm địa điểm gần đây thông minh (ƯU TIÊN Vietmap Live -> Google Maps)
        val wantsGoogleMapsExplicit = lower.contains("google map") || lower.contains("gú gồ") || lower.contains("gu gồ")
        val wantsVietmapExplicit = lower.contains("vietmap") || lower.contains("việt map")
        val isNearbySearch = listOf("gần đây", "gần nhất", "quanh đây", "xung quanh").any { lower.contains(it) } &&
            listOf(
                "quán ăn", "nhà hàng", "quán phở", "quán cơm", "cà phê", "cafe", "trà sữa",
                "cây xăng", "trạm xăng", "đổ xăng", "gara", "sửa xe", "rửa xe", "lốp",
                "bệnh viện", "hiệu thuốc", "nhà thuốc", "nhà nghỉ", "khách sạn", "atm", "ngân hàng", "bãi đỗ", "chợ", "siêu thị"
            ).any { lower.contains(it) }
        val isNavIntent = isNearbySearch ||
            listOf(
                "dẫn đường", "chỉ đường", "đưa anh đến", "đưa em đến", "đưa mình đến",
                "đưa anh tới", "đưa em tới", "đưa mình tới", "đi đến ", "đi tới ", "tìm đường"
            ).any { lower.contains(it) }

        if (isNavIntent) {
            val dest = extractQuery(
                text,
                listOf(
                    "vinfast fadil", "fadil ơi", "fadil", "em ơi", "giúp anh", "giúp em", "giúp mình", "hãy",
                    "dẫn đường cho anh đến", "dẫn đường cho em đến", "dẫn đường cho mình đến",
                    "dẫn đường cho anh tới", "dẫn đường cho em tới", "dẫn đường cho mình tới",
                    "dẫn đường đến", "dẫn đường tới", "dẫn đường về", "dẫn đường ra", "dẫn đường đi", "dẫn đường",
                    "chỉ đường cho anh đến", "chỉ đường đến", "chỉ đường tới", "chỉ đường về", "chỉ đường ra", "chỉ đường",
                    "đưa anh đến", "đưa em đến", "đưa mình đến", "đưa anh tới", "đưa em tới", "đưa mình tới",
                    "tìm đường đến", "tìm đường tới", "đi đến", "đi tới", "tìm cho anh", "tìm giúp anh", "tìm",
                    "bằng vietmap live", "bằng vietmap", "trên vietmap", "vietmap live", "vietmap", "việt map",
                    "bằng google maps", "bằng google map", "google maps", "google map"
                )
            )
            if (dest.isNotBlank()) {
                val appCtx = context.applicationContext
                if (OnlineQuickLookupEngine.isOnline(appCtx)) {
                    // Đọc câu yêu cầu đợi ngay lập tức, sau đó tìm tọa độ chính xác trên mạng rồi ưu tiên mở Vietmap Live
                    Thread {
                        val found = OnlineQuickLookupEngine.findNearestPlace(appCtx, dest, preferNearby = isNearbySearch)
                        mainHandler.post {
                            val openedApp = if (found != null) {
                                openNavigationSmart(
                                    context = appCtx,
                                    destination = found.name,
                                    lat = found.lat,
                                    lon = found.lon,
                                    preferGoogleMaps = wantsGoogleMapsExplicit
                                )
                            } else {
                                openNavigationSmart(
                                    context = appCtx,
                                    destination = dest,
                                    lat = null,
                                    lon = null,
                                    preferGoogleMaps = wantsGoogleMapsExplicit
                                )
                            }
                            val msg = when {
                                openedApp == null -> "Chưa tìm thấy Vietmap Live hay Google Maps trên màn hình xe ạ."
                                found != null -> {
                                    val distTxt = found.distanceKm?.let {
                                        val kmStr = String.format(Locale.US, "%.1f", it).replace(".", " phẩy ")
                                        ", cách đây khoảng $kmStr ki-lô-mét"
                                    } ?: ""
                                    "Em tìm thấy ${found.name}$distTxt. Đang mở $openedApp dẫn đường ngay cho quý khách!"
                                }
                                else -> "Đang mở $openedApp dẫn đường đến $dest cho quý khách!"
                            }
                            onAsyncStatus?.invoke("🗺️ Dẫn đường $openedApp", msg, true)
                        }
                    }.start()
                    return CommandResult(
                        handled = true,
                        spokenReply = "Dạ để em tìm địa chỉ $dest trên mạng cho chính xác, quý khách đợi em mấy giây nhé!",
                        shouldAutoMinimize = false
                    )
                } else {
                    val openedApp = openNavigationSmart(context, dest, null, null, preferGoogleMaps = wantsGoogleMapsExplicit)
                    val reply = if (openedApp != null) {
                        "Đang mở $openedApp dẫn đường đến $dest."
                    } else {
                        "Không mở được Vietmap Live hoặc Google Maps trên màn hình."
                    }
                    return CommandResult(true, reply, shouldAutoMinimize = openedApp != null)
                }
            }
        }

        if (wantsVietmapExplicit || lower.contains("mở bản đồ")) {
            val ok = openVietmap(context)
            return CommandResult(
                true,
                if (ok) "Đang mở Vietmap Live." else "Không tìm thấy Vietmap trên màn hình.",
                shouldAutoMinimize = ok
            )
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

        // 8. Mở Camera 360 (OXPRO X360 / FYT / UIS7862 AVM) & Camera hành trình (DVR)
        if (listOf(
                "cam 360", "camera 360", "cam ba sau muoi", "xem toàn cảnh", "mở toàn cảnh", "bật toàn cảnh",
                "mở cam trước", "mở cam sau", "mở cam trái", "mở cam phải", "bật cam trước", "bật cam sau"
            ).any { lower.contains(it) }
        ) {
            val res = CarAppLauncher.openCamera360(context)
            val msg = if (res.opened) {
                "Đang mở ${res.appLabel} cho quý khách."
            } else {
                "Đã gửi lệnh mở Camera 360 tới màn hình xe, nếu chưa hiện quý khách kiểm tra lại tên ứng dụng 360 trên đầu OXPRO nhé."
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
        if (listOf("về màn hình chính", "ra màn hình chính", "về trang chủ", "về home").any { lower.contains(it) }) {
            val ok = CarAppLauncher.goHome(context)
            return CommandResult(true, if (ok) "Đang về màn hình chính." else "Không thể về màn hình chính.", shouldAutoMinimize = ok)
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
            val timeMatch = Regex("""(\d+)\s*(giờ|tiếng|phút|giây)""").find(lower)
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
                    val driver = PrefsManager(context).driverName.ifBlank { "quý khách" }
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
            val driver = PrefsManager(context).driverName.ifBlank { "quý khách" }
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

        // 13. Mở bất kỳ ứng dụng nào đã cài trên màn hình Android ("mở Zalo", "mở Cài đặt", "mở VTVgo", "mở Facebook"...)
        if (lower.startsWith("mở ") || lower.startsWith("bật ") || lower.contains(" mở ") || lower.contains(" bật ")) {
            val appQuery = extractQuery(
                text,
                listOf("vinfast fadil", "fadil ơi", "fadil", "em ơi", "giúp anh", "giúp em", "giúp mình", "hãy", "ứng dụng", "app", "mở", "bật", "chạy")
            )
            val blockedPhrases = listOf("đèn", "nhạc", "bài", "video", "điều hòa", "cửa", "cốp", "kính", "máy")
            if (appQuery.length >= 2 && blockedPhrases.none { appQuery.lowercase(Locale.ROOT).startsWith(it) }) {
                val res = CarAppLauncher.openAppBySpokenName(context, appQuery)
                if (res.opened) {
                    return CommandResult(true, "Đang mở ${res.appLabel} cho quý khách.", shouldAutoMinimize = true)
                }
            }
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

    private fun isPackageInstalled(context: Context, pkg: String): Boolean {
        return runCatching {
            context.packageManager.getLaunchIntentForPackage(pkg) != null
        }.getOrDefault(false)
    }

    /**
     * Mở & TỰ ĐỘNG PHÁT bài hát kiểu Kiki Auto trên đầu Android ô tô:
     * - Nếu chỉ định Zing MP3 / Spotify -> ưu tiên mở app đó bằng MEDIA_PLAY_FROM_SEARCH.
     * - Nếu chỉ định YouTube/Video hoặc gọi mở bài hát chung -> tìm trực tiếp videoId YouTube đầu tiên
     *   và mở thẳng link `watch?v=...` trong YouTube / ReVanced / SmartTube để TỰ PHÁT NGAY (không chỉ dừng ở trang tìm kiếm),
     *   hoặc ưu tiên Zing MP3 / YouTube Music / Spotify / trình nghe nhạc offline nếu có sẵn.
     */
    private fun playMusicLikeKiki(
        context: Context,
        query: String,
        preferYouTube: Boolean = false,
        preferZing: Boolean = false,
        preferSpotify: Boolean = false
    ): String? {
        if (preferZing && openMediaAppPlayFromSearch(context, "com.zing.mp3", query)) return "Zing MP3"
        if (preferSpotify && openMediaAppPlayFromSearch(context, "com.spotify.music", query)) return "Spotify"
        if (preferYouTube && openYouTube(context, query)) return "YouTube"

        // Không chỉ định app cụ thể -> ưu tiên mở bài hát tự phát giống Kiki nhất
        if (query.isNotBlank()) {
            // 1. Nếu có Zing MP3 và gọi "nhạc" -> thử Zing MP3 MEDIA_PLAY_FROM_SEARCH
            if (isPackageInstalled(context, "com.zing.mp3") && openMediaAppPlayFromSearch(context, "com.zing.mp3", query)) {
                return "Zing MP3"
            }
            // 2. Nếu có YouTube / ReVanced / SmartTube -> tìm thẳng videoId và mở tự phát ngay!
            if (openYouTube(context, query)) return "YouTube"
            // 3. Thử YouTube Music / Spotify / NhacCuaTui
            if (openMediaAppPlayFromSearch(context, "com.google.android.apps.youtube.music", query)) return "YouTube Music"
            if (openMediaAppPlayFromSearch(context, "com.spotify.music", query)) return "Spotify"
            if (openMediaAppPlayFromSearch(context, "ht.nct", query)) return "NhacCuaTui"
            // 4. Fallback hệ thống (mở trình nghe nhạc offline/USB trên đầu OXPRO)
            val genericPlay = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
                putExtra(SearchManager.QUERY, query)
                putExtra(MediaStore.EXTRA_MEDIA_TITLE, query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, genericPlay)) return "trình phát nhạc"
        } else {
            if (openMediaAppPlayFromSearch(context, "com.zing.mp3", "")) return "Zing MP3"
            if (openYouTube(context, "")) return "YouTube"
            if (openMediaAppPlayFromSearch(context, "com.google.android.apps.youtube.music", "")) return "YouTube Music"
            if (openMediaAppPlayFromSearch(context, "com.spotify.music", "")) return "Spotify"
        }
        return null
    }

    private fun openMediaAppPlayFromSearch(context: Context, pkg: String, query: String): Boolean {
        if (!isPackageInstalled(context, pkg)) return false
        if (query.isNotBlank()) {
            val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                setPackage(pkg)
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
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

    private fun openZingMp3(context: Context, query: String): Boolean {
        return playMusicLikeKiki(context, query, preferZing = true) != null
    }

    private fun openYouTube(context: Context, query: String): Boolean {
        val candidates = listOf(
            "app.revanced.android.youtube",
            "com.google.android.youtube",
            "com.vanced.android.youtube",
            "com.liskovsoft.smarttubetv.beta",
            "com.teamsmart.videomanager.tv",
            "com.google.android.youtube.tv"
        )
        val installedPkg = candidates.firstOrNull { isPackageInstalled(context, it) }

        if (query.isNotBlank()) {
            // Tìm nhanh videoId đầu tiên ở luồng nền rồi mở thẳng link watch?v=... để TỰ PHÁT NGAY như Kiki
            val appCtx = context.applicationContext
            Thread {
                val videoId = fetchFirstYouTubeVideoId(query)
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
                    // Fallback nếu mất mạng hoặc không lấy được videoId
                    if (installedPkg != null) {
                        val playSearch = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                            setPackage(installedPkg)
                            putExtra(SearchManager.QUERY, query)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        if (tryStartActivity(appCtx, playSearch)) return@post
                        val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
                            setPackage(installedPkg)
                            putExtra(SearchManager.QUERY, query)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        if (tryStartActivity(appCtx, searchIntent)) return@post
                    }
                    val webIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    tryStartActivity(appCtx, webIntent)
                }
            }.start()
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
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_500
                readTimeout = 2_500
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
            }
            if (conn.responseCode !in 200..299) return null
            val html = conn.inputStream.bufferedReader().use { reader ->
                val buf = CharArray(120_000)
                val n = reader.read(buf)
                if (n > 0) String(buf, 0, n) else ""
            }
            val match = Regex("\"videoId\":\"([A-Za-z0-9_-]{11})\"").find(html)
            match?.groupValues?.getOrNull(1)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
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
     * Dẫn đường ưu tiên số 1: Vietmap Live (kèm tọa độ lat,lon hoặc tên địa điểm),
     * nếu Vietmap Live chưa cài hoặc không nhận intent -> tự chuyển sang Google Maps chế độ lái xe.
     */
    private fun openNavigationSmart(
        context: Context,
        destination: String,
        lat: Double?,
        lon: Double?,
        preferGoogleMaps: Boolean = false
    ): String? {
        val vietmapPkgs = listOf("vn.vietmap.live", "vn.vietmap.s2", "vn.vietmap.s1")
        val geoUri = if (lat != null && lon != null) {
            Uri.parse("geo:$lat,$lon?q=$lat,$lon(${Uri.encode(destination)})")
        } else {
            Uri.parse("geo:0,0?q=${Uri.encode(destination)}")
        }

        fun tryVietmapWithDest(): Boolean {
            for (pkg in vietmapPkgs) {
                if (!isPackageInstalled(context, pkg)) continue
                val vmIntent = Intent(Intent.ACTION_VIEW, geoUri).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (tryStartActivity(context, vmIntent)) return true
            }
            return false
        }

        fun tryGoogleMapsWithDest(): Boolean {
            if (!isPackageInstalled(context, "com.google.android.apps.maps")) return false
            val navUri = if (lat != null && lon != null) {
                Uri.parse("google.navigation:q=$lat,$lon&mode=d")
            } else {
                Uri.parse("google.navigation:q=${Uri.encode(destination)}&mode=d")
            }
            val gmapNav = Intent(Intent.ACTION_VIEW, navUri).apply {
                setPackage("com.google.android.apps.maps")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, gmapNav)) return true

            val gmapGeo = Intent(Intent.ACTION_VIEW, geoUri).apply {
                setPackage("com.google.android.apps.maps")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return tryStartActivity(context, gmapGeo)
        }

        if (!preferGoogleMaps) {
            if (tryVietmapWithDest()) return "Vietmap Live"
            if (tryGoogleMapsWithDest()) return "Google Maps"
        } else {
            if (tryGoogleMapsWithDest()) return "Google Maps"
            if (tryVietmapWithDest()) return "Vietmap Live"
        }

        val genericGeo = Intent(Intent.ACTION_VIEW, geoUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(context, genericGeo)) return "bản đồ"
        if (openVietmap(context)) return "Vietmap Live"
        return null
    }

    private fun openNavigation(context: Context, destination: String): Boolean {
        return openNavigationSmart(context, destination, null, null, preferGoogleMaps = false) != null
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
