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
        val pendingRiddleAnswer: String = "",
        val userLikes: List<String> = emptyList(),
        val quickNotes: List<String> = emptyList(),
        val currentDestination: String = "",
        val currentDestinationMs: Long = 0L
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
            val likesArr = o.optJSONArray("userLikes") ?: JSONArray()
            val likes = mutableListOf<String>()
            for (i in 0 until likesArr.length()) {
                val s = likesArr.optString(i).trim()
                if (s.isNotBlank()) likes.add(s)
            }
            val notesArr = o.optJSONArray("quickNotes") ?: JSONArray()
            val notes = mutableListOf<String>()
            for (i in 0 until notesArr.length()) {
                val s = notesArr.optString(i).trim()
                if (s.isNotBlank()) notes.add(s)
            }
            State(
                totalBootCount = o.optInt("totalBootCount", 0),
                bootCountToday = o.optInt("bootCountToday", 0),
                lastBootDate = o.optString("lastBootDate", ""),
                lastBootTimeMs = o.optLong("lastBootTimeMs", 0L),
                lastTripKm = o.optDouble("lastTripKm", 0.0),
                lastTripEco = o.optInt("lastTripEco", 0),
                lastTripDate = o.optString("lastTripDate", ""),
                recentSpokenIds = ids,
                pendingRiddleAnswer = o.optString("pendingRiddleAnswer", ""),
                userLikes = likes,
                quickNotes = notes,
                currentDestination = o.optString("currentDestination", ""),
                currentDestinationMs = o.optLong("currentDestinationMs", 0L)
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
                put("userLikes", JSONArray().apply { st.userLikes.takeLast(12).forEach { put(it) } })
                put("quickNotes", JSONArray().apply { st.quickNotes.takeLast(8).forEach { put(it) } })
                put("currentDestination", st.currentDestination)
                put("currentDestinationMs", st.currentDestinationMs)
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
                        "away_1" to "Mấy hôm rồi mới gặp lại $driverName đấy, em nhớ cảm giác lăn bánh cùng $driverName quá luôn!",
                        "away_2" to "Chào $driverName quay lại khoang lái nhé! Chúc $driverName một $period thật nhiều năng lượng và niềm vui!",
                        "away_3" to "Cuối cùng cũng được đi chơi cùng $driverName rồi! Chúc $driverName một $period thật êm ái nhé."
                    )
                )
            }
            hour >= 22 || hour < 5 -> {
                pickNonRepeating(
                    listOf(
                        "night_1" to "Chào $driverName, trời khuya rồi nhé! Em sẽ đồng hành thật êm ái và giữ ánh sáng dịu mắt cho $driverName.",
                        "night_2" to "Đường đêm thoáng đãng ghê $driverName nhỉ, mình chạy thong thả cho an toàn rồi sớm về nghỉ ngơi nhé!",
                        "night_3" to "Khuya rồi nhưng em vẫn tỉnh táo lắm $driverName ơi, cần mở nhạc nhẹ hay nói chuyện cho đỡ buồn ngủ cứ gọi em nha!"
                    )
                )
            }
            dow == Calendar.SATURDAY || dow == Calendar.SUNDAY -> {
                pickNonRepeating(
                    listOf(
                        "wknd_1" to "Chào $period cuối tuần thật chill nhé $driverName! Hôm nay mình đi đâu chơi đây ạ?",
                        "wknd_2" to "Cuối tuần rồi $driverName ơi! Em đã sẵn sàng đưa $driverName vi vu thật êm ái rồi đây!",
                        "wknd_3" to "Chúc $driverName một $period cuối tuần thật thảnh thơi và ngập tràn tiếng cười nhé!"
                    )
                )
            }
            else -> {
                pickNonRepeating(
                    listOf(
                        "greet_1" to "Chào $period vui vẻ nha $driverName! Em sẵn sàng lên đường rồi đây!",
                        "greet_2" to "Chào $driverName, chúc $driverName một $period thật nhiều năng lượng và suôn sẻ nhé!",
                        "greet_3" to "Hôm nay tinh thần $driverName thế nào? Chúc $driverName một $period thật êm ái và may mắn nhé!",
                        "greet_4" to "Chào $driverName một $period rực rỡ! Mọi hệ thống trên người em đều đang ngon lành sẵn sàng lăn bánh!",
                        "greet_5" to "Lên xe rồi $driverName ơi! Chúc $driverName một $period thật thoải mái, công việc hanh thông nhé!",
                        "greet_6" to "Chào $period thật dễ chịu nha $driverName! Hôm nay mình cùng lăn bánh thật mượt nhé!",
                        "greet_7" to "Chào $driverName! Có em đồng hành rồi, chúc $driverName một $period thật vui tươi và bình an!",
                        "greet_8" to "Chào $period nha $driverName! Cần mở nhạc, chỉ đường hay tám chuyện dọc đường cứ gọi em một tiếng nhé!"
                    )
                )
            }
        }

        val memoryFollowUp = if (st.bootCountToday == 1 && st.lastTripKm >= 3.0) {
            val kmStr = String.format(Locale.US, "%.1f", st.lastTripKm).replace(".", " phẩy ")
            " Chuyến trước $driverName chạy $kmStr cây mượt thật sự, điểm lái êm tới ${st.lastTripEco} điểm luôn!"
        } else {
            ""
        }

        val wish = pickNonRepeating(
            listOf(
                "wish_1" to "Nhớ thắt dây an toàn rồi mình xuất phát nhé $driverName, chúc $driverName thượng lộ bình an!",
                "wish_2" to "Cài dây an toàn cho yên tâm nha $driverName, chúc mình có chuyến đi thật êm và vui vẻ!",
                "wish_3" to "Mọi thứ sẵn sàng hết rồi, $driverName kiểm tra gương với dây an toàn rồi lên đường thôi!",
                "wish_4" to "Chúc $driverName tay lái vững vàng, đường đi thông thoáng và gặp toàn chuyện vui nhé!",
                "wish_5" to "Mình cài dây an toàn rồi lăn bánh thôi $driverName ơi, chúc chuyến đi thật trọn vẹn!"
            )
        )

        return "$intro$healthPart$memoryFollowUp $wish".replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Gợi ý phá tan không khí yên ắng / nhàm chán trên xe (không lặp lại).
     */
    fun pickBoredomBreaker(distanceKm: Double, ecoScore: Int, altitudeM: Int?, driverName: String = "anh"): String {
        val kmInt = distanceKm.toInt().coerceAtLeast(1)
        val who = driverName.ifBlank { "anh" }
        val candidates = mutableListOf(
            "bore_music_1" to "Trong xe im ắng quá $who nhỉ, có muốn em mở chút nhạc Zing MP3 cho vui tai không?",
            "bore_music_2" to "Đường chạy êm ghê $who ơi! Nếu hơi buồn miệng thì cứ gọi em tám chuyện hoặc bảo em kể chuyện cười nha.",
            "bore_riddle_1" to "Không khí hơi trầm rồi $who ơi, làm một câu đố vui cho tỉnh táo không? Cứ bảo em đố vui nhé!",
            "bore_eco_1" to "Khen nhẹ $who một cái nhé: chạy liền $kmInt cây cực kỳ mượt luôn, điểm lái êm đang đạt $ecoScore trên 100 đấy!",
            "bore_chat_1" to "Đang suy nghĩ gì thế $who? Cần ai nghe tâm sự dọc đường cứ gọi em một tiếng, em lúc nào cũng nghe đây!",
            "bore_stretch_1" to "Lái nãy giờ dễ mỏi vai gáy lắm $who ạ, dừng đèn đỏ nhớ thả lỏng vai với uống ngụm nước cho tỉnh táo nhé!"
        )
        if (altitudeM != null && altitudeM >= 500) {
            candidates.add("bore_alt_1" to "Mình đang ở độ cao khoảng $altitudeM mét so với mực nước biển rồi đấy $who ơi, không khí vùng cao thoáng đãng thật sự!")
        }
        return pickNonRepeating(candidates)
    }

    /**
     * Trả về 1 câu đố vui tiếng Việt chưa từng đố gần đây và lưu sẵn đáp án để trả lời khi quý khách hỏi.
     */
    fun pickNextRiddle(): String {
        val riddles = listOf(
            "rid_1" to ("Em đố nhé: Cái gì càng chạy càng đứng yên một chỗ? Đoán thử xem, không ra cứ bảo đáp án nhé!" to "Đáp án là cái đồng hồ hoặc động cơ nổ máy tại chỗ ạ!"),
            "rid_2" to ("Em có câu đố vui: Con đường nào dài nhất Việt Nam mà không có điểm dừng?" to "Đáp án là đường đời ạ!"),
            "rid_3" to ("Em đố nhé: Cái gì có bốn bánh mà không bao giờ tự chạy được nếu thiếu người đẩy?" to "Đáp án là xe đẩy siêu thị, còn em thì chỉ cần ngồi lên đề máy là lăn bánh ngay ạ!"),
            "rid_4" to ("Đố nhẹ một câu: Thứ gì càng rửa thì càng bẩn?" to "Đáp án là nước ạ!"),
            "rid_5" to ("Em đố nhé: Cái gì đập thì sống, mà không đập thì chết?" to "Đáp án là trái tim ạ!"),
            "rid_6" to ("Đố vui nè: Xe gì không có bánh, không cần xăng mà vẫn đi khắp thế gian?" to "Đáp án là xe chỉ luồn kim, hoặc trí tưởng tượng ạ!"),
            "rid_7" to ("Em đố nhé: Mắt gì không nhìn thấy đường nhưng lại giúp xe đi đêm an toàn?" to "Đáp án là mắt mèo phản quang trên đường ạ!"),
            "rid_8" to ("Đố vui nè: Cái gì luôn đi trước mũi xe nhưng mình không bao giờ chạm tới được?" to "Đáp án là đường chân trời hoặc ánh đèn pha ạ!")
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
            return "Em chưa đố câu nào mà! Bảo em đố vui đi để em đọc một câu thật hay nhé!"
        }
        val ans = st.pendingRiddleAnswer
        save(st.copy(pendingRiddleAnswer = ""))
        return ans
    }

    fun buildMemorySummaryReply(driverName: String = "anh"): String {
        val st = load()
        val who = driverName.ifBlank { "anh" }
        return if (st.lastTripKm >= 0.5) {
            "Chuyến gần nhất $who chạy ${String.format(Locale.US, "%.1f", st.lastTripKm).replace(".", " phẩy ")} cây với điểm lái êm ${st.lastTripEco} trên 100, mượt lắm luôn!"
        } else {
            "Em vẫn đang sẵn sàng ghi lại hành trình mới cùng $who đây ạ!"
        }
    }

    fun addUserLike(thing: String) {
        val clean = thing.trim()
        if (clean.length < 2) return
        val st = load()
        val updated = (st.userLikes.filterNot { it.equals(clean, ignoreCase = true) } + clean).takeLast(12)
        save(st.copy(userLikes = updated))
    }

    fun getUserLikes(): List<String> = load().userLikes

    fun addQuickNote(note: String) {
        val clean = note.trim()
        if (clean.length < 2) return
        val st = load()
        val updated = (st.quickNotes.filterNot { it.equals(clean, ignoreCase = true) } + clean).takeLast(8)
        save(st.copy(quickNotes = updated))
    }

    fun getQuickNotes(): List<String> = load().quickNotes

    fun clearQuickNotes() {
        val st = load()
        if (st.quickNotes.isNotEmpty()) {
            save(st.copy(quickNotes = emptyList()))
        }
    }

    fun setCurrentDestination(place: String) {
        val clean = place.trim()
        if (clean.length < 2) return
        val st = load()
        save(st.copy(currentDestination = clean, currentDestinationMs = System.currentTimeMillis()))
    }

    fun getRecentDestination(maxAgeMs: Long = 12L * 3600L * 1000L): String? {
        val st = load()
        if (st.currentDestination.isBlank()) return null
        if (System.currentTimeMillis() - st.currentDestinationMs > maxAgeMs) return null
        return st.currentDestination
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
