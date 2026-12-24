package com.fadil.obdhud.assistant

import android.content.Context
import com.fadil.obdhud.data.TripStats
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Trí nhớ dài hạn Offline của người bạn đồng hành Fadil (lưu tại filesDir/companion_memory.json):
 * - Ghi nhớ mỗi lần mở máy (tổng số lần, số lần trong ngày, khoảng cách từ lần chạy gần nhất).
 * - Ghi nhớ tóm tắt chuyến đi gần nhất (quãng đường, điểm Eco, độ cao) để hỏi thăm tự nhiên.
 * - Lưu danh sách 30 ID câu chào / câu đố / gợi ý gần nhất để KHÔNG BAO GIỜ lặp lại nhàm chán.
 * - Kho câu đố vui, sự thật thú vị & lời gợi mở 100% tiếng Việt, chạy hoàn toàn offline.
 */
class CompanionMemoryStore(context: Context) {

    data class State(
        val totalBootCount: Int = 0,
        val bootCountToday: Int = 0,
        val lastBootDate: String = "",
        val lastBootTimeMs: Long = 0L,
        val lastTripKm: Double = 0.0,
        val lastTripEco: Int = 0,
        val lastTripDate: String = "",
        val recentSpokenIds: List<String> = emptyList(),
        val pendingRiddleAnswer: String = ""
    )

    private val file = File(context.applicationContext.filesDir, "companion_memory.json")
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    fun load(): State {
        if (!file.exists()) return State()
        return runCatching {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            val arr = o.optJSONArray("recentIds") ?: JSONArray()
            val ids = mutableListOf<String>()
            for (i in 0 until arr.length()) ids.add(arr.optString(i))
            State(
                totalBootCount = o.optInt("totalBootCount", 0),
                bootCountToday = o.optInt("bootCountToday", 0),
                lastBootDate = o.optString("lastBootDate", ""),
                lastBootTimeMs = o.optLong("lastBootTimeMs", 0L),
                lastTripKm = o.optDouble("lastTripKm", 0.0),
                lastTripEco = o.optInt("lastTripEco", 0),
                lastTripDate = o.optString("lastTripDate", ""),
                recentSpokenIds = ids,
                pendingRiddleAnswer = o.optString("pendingRiddleAnswer", "")
            )
        }.getOrDefault(State())
    }

    private fun save(st: State) {
        runCatching {
            val arr = JSONArray()
            st.recentSpokenIds.takeLast(45).forEach { arr.put(it) }
            val o = JSONObject().apply {
                put("totalBootCount", st.totalBootCount)
                put("bootCountToday", st.bootCountToday)
                put("lastBootDate", st.lastBootDate)
                put("lastBootTimeMs", st.lastBootTimeMs)
                put("lastTripKm", st.lastTripKm)
                put("lastTripEco", st.lastTripEco)
                put("lastTripDate", st.lastTripDate)
                put("recentIds", arr)
                put("pendingRiddleAnswer", st.pendingRiddleAnswer)
            }
            file.writeText(o.toString(2), Charsets.UTF_8)
        }
    }

    /**
     * Ghi nhận 1 lần khởi động xe mới (có chống đếm trùng nếu service vừa khởi động lại trong 5 phút).
     */
    fun recordAppBoot(): Pair<State, Long> {
        val prev = load()
        val now = System.currentTimeMillis()
        val gapMs = if (prev.lastBootTimeMs > 0L) now - prev.lastBootTimeMs else 0L
        if (gapMs in 1L..300_000L) {
            return prev to gapMs
        }
        val today = dayFmt.format(Date(now))
        val todayCount = if (prev.lastBootDate == today) prev.bootCountToday + 1 else 1
        val next = prev.copy(
            totalBootCount = prev.totalBootCount + 1,
            bootCountToday = todayCount,
            lastBootDate = today,
            lastBootTimeMs = now
        )
        save(next)
        return next to gapMs
    }

    fun recordCompletedTrip(stats: TripStats) {
        if (stats.distanceKm < 0.5) return
        val prev = load()
        val today = dayFmt.format(Date())
        save(
            prev.copy(
                lastTripKm = stats.distanceKm,
                lastTripEco = stats.ecoScore,
                lastTripDate = today
            )
        )
    }

    /**
     * Tạo lời chào khởi động thông minh, dựa theo lịch sử mở máy, ngày trong tuần, khoảng nghỉ
     * và KHÔNG lặp lại các câu vừa nói gần đây.
     */
    fun buildSmartStartupGreeting(
        driverName: String,
        healthPart: String
    ): String {
        val (st, gapMs) = recordAppBoot()
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val period = when (hour) {
            in 5..10 -> "buổi sáng"
            in 11..13 -> "buổi trưa"
            in 14..17 -> "buổi chiều"
            else -> "buổi tối"
        }

        val intro = when {
            gapMs >= 3L * 24 * 3600 * 1000L -> {
                pickNonRepeating(
                    listOf(
                        "away_1" to "VinFast Fadil kính chào $driverName một $period thật là vui vẻ! Mấy hôm rồi mới lại được đồng hành cùng $driverName, cảm giác lăn bánh thật tuyệt ạ.",
                        "away_2" to "VinFast Fadil rất vui được gặp lại $driverName! Chúc $driverName một $period thật nhiều năng lượng và niềm vui.",
                        "away_3" to "Chào mừng $driverName trở lại khoang lái! VinFast Fadil kính chào $driverName một $period thật êm ái và trọn vẹn."
                    )
                )
            }
            hour >= 22 || hour < 5 -> {
                pickNonRepeating(
                    listOf(
                        "night_1" to "VinFast Fadil kính chào $driverName một buổi tối thật nhẹ nhàng và bình an! Trời đã khuya rồi, xe sẽ đồng hành thật êm ái cùng $driverName.",
                        "night_2" to "Trời đã về khuya, VinFast Fadil kính chào $driverName và giữ ánh sáng dịu mắt để $driverName chạy xe thật thư thái.",
                        "night_3" to "VinFast Fadil xin chào $driverName! Đường đêm thoáng đãng, chúc $driverName chạy thật êm và sớm về nghỉ ngơi ạ.",
                        "night_4" to "VinFast Fadil kính chào $driverName một buổi tối thật yên bình! Có em đồng hành suốt chặng đường đêm rồi nhé."
                    )
                )
            }
            dow == Calendar.SATURDAY || dow == Calendar.SUNDAY -> {
                pickNonRepeating(
                    listOf(
                        "wknd_1" to "VinFast Fadil kính chào $driverName một $period cuối tuần thật là vui vẻ và thư thái!",
                        "wknd_2" to "Cuối tuần tuyệt đẹp! VinFast Fadil kính chào $driverName một $period ngập tràn niềm vui và tiếng cười.",
                        "wknd_3" to "VinFast Fadil kính chào $driverName! Chúc $driverName một $period cuối tuần thật nhẹ nhàng và nhiều kỷ niệm đẹp.",
                        "wknd_4" to "Chào $period cuối tuần tuyệt vời! VinFast Fadil đã sẵn sàng đưa $driverName vi vu thật êm ái ạ."
                    )
                )
            }
            else -> {
                pickNonRepeating(
                    listOf(
                        "greet_1" to "VinFast Fadil kính chào $driverName một $period thật là vui vẻ!",
                        "greet_2" to "VinFast Fadil kính chào $driverName một $period thật nhiều niềm vui và năng lượng!",
                        "greet_3" to "VinFast Fadil kính chào $driverName một $period thật êm ái và thư thái!",
                        "greet_4" to "VinFast Fadil kính chào $driverName một $period thật suôn sẻ và may mắn!",
                        "greet_5" to "VinFast Fadil kính chào $driverName một $period rực rỡ và đầy hứng khởi!",
                        "greet_6" to "VinFast Fadil xin kính chào $driverName! Chúc $driverName một $period thật nhẹ nhàng và thuận lợi.",
                        "greet_7" to "VinFast Fadil kính chào $driverName một $period an lành và tràn ngập tiếng cười!",
                        "greet_8" to "Kính chào $driverName một $period thật tuyệt vời! VinFast Fadil đã sẵn sàng đồng hành cùng $driverName.",
                        "greet_9" to "VinFast Fadil kính chào $driverName một $period thật thoải mái và nhiều điều tốt đẹp!",
                        "greet_10" to "VinFast Fadil kính chào $driverName một $period thật rạng rỡ! Mọi hệ thống trên xe đều đang sẵn sàng.",
                        "greet_11" to "VinFast Fadil kính chào $driverName một $period bình an và mọi việc hanh thông!",
                        "greet_12" to "VinFast Fadil kính chào $driverName một $period thật vui tươi! Rất hân hạnh được đồng hành cùng $driverName.",
                        "greet_13" to "VinFast Fadil kính chào $driverName một $period thật khoan khoái và tràn đầy sức sống!",
                        "greet_14" to "VinFast Fadil kính chào $driverName một $period thật nhiều may mắn và nụ cười!",
                        "greet_15" to "VinFast Fadil kính chào $driverName một $period thật dịu êm và dễ chịu!",
                        "greet_16" to "VinFast Fadil kính chào $driverName một $period thật hứng khởi! Chúc $driverName công việc thuận buồm xuôi gió.",
                        "greet_17" to "VinFast Fadil kính chào $driverName một $period thật ấm áp và trọn vẹn niềm vui!",
                        "greet_18" to "VinFast Fadil kính chào $driverName một $period thật khỏe khoắn và đầy năng lượng tích cực!",
                        "greet_19" to "VinFast Fadil kính chào $driverName một $period thật thảnh thơi! Hôm nay mình cùng lăn bánh thật êm nhé.",
                        "greet_20" to "VinFast Fadil kính chào $driverName một $period thật rộn ràng niềm vui và bình an trên mọi nẻo đường!"
                    )
                )
            }
        }

        val memoryFollowUp = if (st.bootCountToday == 1 && st.lastTripKm >= 3.0) {
            val kmStr = String.format(Locale.US, "%.1f", st.lastTripKm).replace(".", " phẩy ")
            " Chuyến trước $driverName chạy $kmStr ki-lô-mét với điểm lái êm ${st.lastTripEco} điểm rất mượt mà."
        } else {
            ""
        }

        val wish = pickNonRepeating(
            listOf(
                "wish_1" to "Xin $driverName thắt dây an toàn, kiểm tra cửa xe và hạ phanh tay. Kính chúc $driverName thượng lộ bình an!",
                "wish_2" to "Nhớ cài dây an toàn trước khi lăn bánh nhé $driverName. Kính chúc $driverName vạn dặm bình an!",
                "wish_3" to "Xin $driverName kiểm tra gương và dây an toàn. Chúc $driverName lái xe thật êm và nhiều niềm vui!",
                "wish_4" to "Mọi thứ đã sẵn sàng, xin $driverName thắt dây an toàn nhé. Chúc $driverName có một chuyến đi suôn sẻ!",
                "wish_5" to "Chúc $driverName tay lái vững vàng, đường đi thông thoáng và mọi điều tốt đẹp ạ!",
                "wish_6" to "Xin $driverName cài dây an toàn cho yên tâm nhé. Chúc $driverName hành trình thật thoải mái và bình an!",
                "wish_7" to "Cần mở nhạc hay trò chuyện dọc đường, $driverName cứ bấm nút mic trên thanh HUD nhé. Chúc $driverName thượng lộ bình an!",
                "wish_8" to "Chúc $driverName một chặng đường thật êm ái, an toàn và gặp nhiều niềm vui bất ngờ ạ!",
                "wish_9" to "Nhớ kiểm tra dây an toàn và gương chiếu hậu trước khi xuất phát nhé $driverName. Chúc $driverName vạn sự hanh thông!",
                "wish_10" to "Xe đã sẵn sàng lăn bánh. Kính chúc $driverName đi đến nơi, về đến chốn thật an toàn và vui vẻ ạ!"
            )
        )

        return "$intro$healthPart$memoryFollowUp $wish".replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Gợi ý phá tan không khí yên ắng / nhàm chán trên xe (không lặp lại).
     */
    fun pickBoredomBreaker(distanceKm: Double, ecoScore: Int, altitudeM: Int?): String {
        val kmInt = distanceKm.toInt().coerceAtLeast(1)
        val candidates = mutableListOf(
            "bore_music_1" to "Fadil thấy không gian trên xe đang khá yên ắng. Quý khách có muốn Fadil mở chút nhạc Zing MP3 cho vui tai không ạ?",
            "bore_music_2" to "Đường chạy êm quá quý khách nhỉ. Nếu hơi buồn chán, quý khách cứ nói mở nhạc hoặc bấm mic trò chuyện cùng Fadil nhé.",
            "bore_riddle_1" to "Không khí hơi trầm lắng một chút, quý khách có muốn nghe Fadil đố một câu đố vui nhẹ nhàng cho tỉnh táo không ạ? Cứ nói đố vui nhé.",
            "bore_eco_1" to "Fadil khen nhẹ một chút nhé: quý khách đã chạy được $kmInt ki-lô-mét rất êm ái, điểm lái mượt đang đạt $ecoScore trên 100 đấy ạ!",
            "bore_chat_1" to "Nếu quý khách đang suy nghĩ hay muốn tìm ai đó tâm sự dọc đường, cứ bấm nút mic trên vô lăng, Fadil luôn sẵn sàng lắng nghe quý khách.",
            "bore_stretch_1" to "Ngồi lái một lúc dễ mỏi vai gáy, khi dừng đèn đỏ quý khách nhớ thả lỏng vai và uống ngụm nước cho tỉnh táo nhé."
        )
        if (altitudeM != null && altitudeM >= 500) {
            candidates.add("bore_alt_1" to "Mình đang ở độ cao khoảng $altitudeM mét so với mực nước biển rồi đấy quý khách ạ. Không khí vùng cao thật thoáng đãng!")
        }
        return pickNonRepeating(candidates)
    }

    /**
     * Trả về 1 câu đố vui tiếng Việt chưa từng đố gần đây và lưu sẵn đáp án để trả lời khi quý khách hỏi.
     */
    fun pickNextRiddle(): String {
        val riddles = listOf(
            "rid_1" to ("Fadil đố quý khách nhé: Cái gì càng chạy càng đứng yên một chỗ? Khi nào muốn biết đáp án, quý khách cứ nói đáp án nhé." to "Đáp án là chiếc đồng hồ hoặc động cơ nổ máy tại chỗ ạ!"),
            "rid_2" to ("Fadil có câu đố vui: Con đường nào dài nhất Việt Nam mà không có điểm dừng? Quý khách đoán thử xem ạ." to "Đáp án là đường đời ạ!"),
            "rid_3" to ("Fadil đố quý khách: Cái gì có bốn bánh mà không bao giờ tự chạy được nếu thiếu người yêu thương? Cứ nói đáp án để Fadil bật mí nhé." to "Đáp án là chiếc xe đẩy siêu thị, còn chiếc Fadil thì chỉ cần quý khách ngồi lên là sẵn sàng lăn bánh ạ!"),
            "rid_4" to ("Fadil đố vui nhẹ nhàng: Thứ gì càng rửa thì càng bẩn?" to "Đáp án là nước ạ!"),
            "rid_5" to ("Fadil đố quý khách: Cái gì đập thì sống, mà không đập thì chết?" to "Đáp án là trái tim ạ!"),
            "rid_6" to ("Fadil đố vui: Xe gì không có bánh, không cần xăng mà vẫn đưa người đi khắp thế gian?" to "Đáp án là xe chỉ luồn kim, hoặc trí tưởng tượng ạ!"),
            "rid_7" to ("Fadil đố quý khách: Mắt gì không nhìn thấy đường nhưng lại giúp xe đi đêm an toàn?" to "Đáp án là mắt mèo phản quang trên đường ạ!"),
            "rid_8" to ("Fadil đố vui: Cái gì luôn đi trước mũi xe nhưng quý khách không bao giờ chạm tới được?" to "Đáp án là đường chân trời hoặc ánh đèn pha ạ!")
        )
        val st = load()
        val fresh = riddles.filterNot { it.first in st.recentSpokenIds }.ifEmpty { riddles }
        val chosen = fresh.random()
        val updatedIds = (st.recentSpokenIds + chosen.first).takeLast(45)
        save(st.copy(recentSpokenIds = updatedIds, pendingRiddleAnswer = chosen.second.second))
        return chosen.second.first
    }

    fun consumePendingRiddleAnswer(): String {
        val st = load()
        if (st.pendingRiddleAnswer.isBlank()) {
            return "Hiện Fadil chưa đố câu nào ạ. Quý khách cứ nói đố vui để Fadil đọc một câu mới nhé!"
        }
        val ans = st.pendingRiddleAnswer
        save(st.copy(pendingRiddleAnswer = ""))
        return ans
    }

    fun buildMemorySummaryReply(): String {
        val st = load()
        return if (st.lastTripKm >= 0.5) {
            "Chuyến gần nhất quý khách chạy ${String.format(Locale.US, "%.1f", st.lastTripKm).replace(".", " phẩy ")} ki-lô-mét với điểm lái êm ${st.lastTripEco} trên 100 ạ."
        } else {
            "Fadil đang sẵn sàng ghi nhận hành trình mới cùng quý khách ạ."
        }
    }

    private fun pickNonRepeating(options: List<Pair<String, String>>): String {
        val st = load()
        val fresh = options.filterNot { it.first in st.recentSpokenIds }.ifEmpty { options }
        val chosen = fresh.random()
        val updatedIds = (st.recentSpokenIds + chosen.first).takeLast(45)
        save(st.copy(recentSpokenIds = updatedIds))
        return chosen.second
    }
}
