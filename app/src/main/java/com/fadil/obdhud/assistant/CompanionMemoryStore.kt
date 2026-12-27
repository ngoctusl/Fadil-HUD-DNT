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

    private val dbHelper = com.fadil.obdhud.data.FadilHudDatabaseHelper.getInstance(context.applicationContext)
    private val file = File(context.applicationContext.filesDir, "companion_memory.json")
    private val speakerMemoryFile = File(context.applicationContext.filesDir, "companion_speaker_memories.json")
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val multiSpaceRegex = Regex("""\s+""")
    private val diacriticsRegex = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val nonAlnumSplitRegex = Regex("""[^a-z0-9]+""")

    @Synchronized
    fun load(): State {
        val rawJson = dbHelper.getKv("companion_state_v1") ?: run {
            if (!file.exists()) return State()
            val legacy = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return State()
            if (legacy.isNotBlank()) dbHelper.putKv("companion_state_v1", legacy)
            legacy
        }
        return runCatching {
            val o = JSONObject(rawJson)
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

    @Synchronized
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
            dbHelper.putKv("companion_state_v1", o.toString())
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
        val today = synchronized(dayFmt) { dayFmt.format(Date(now)) }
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
        val today = synchronized(dayFmt) { dayFmt.format(Date()) }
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

        return "$intro$healthPart$memoryFollowUp $wish".replace(multiSpaceRegex, " ").trim()
    }

    /**
     * Gợi ý phá tan không khí yên ắng / nhàm chán trên xe (không lặp lại).
     */
    fun pickBoredomBreaker(distanceKm: Double, ecoScore: Int, altitudeM: Int?, driverName: String = "anh"): String {
        val kmInt = distanceKm.toInt().coerceAtLeast(1)
        val who = driverName.ifBlank { "ông chủ" }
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
        val who = driverName.ifBlank { "ông chủ" }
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

    data class MemoryEntry(
        val text: String,
        val importance: Int = 3,       // 1..5 (5 = cốt lõi / kỷ niệm rất quan trọng)
        val recallCount: Int = 0,      // số lần được gợi nhớ (càng nhắc càng bền như trí nhớ con người)
        val createdMs: Long = 0L,
        val lastRecalledMs: Long = 0L
    )

    data class SpeakerMemoryProfile(
        val displayName: String,
        val speakingStyle: String = "tự nhiên, thân thiện",
        val entries: List<MemoryEntry> = emptyList(),
        val interactionCount: Int = 0,
        val lastSeenMs: Long = 0L
    )

    private fun speakerKey(name: String): String =
        name.trim().lowercase(Locale("vi", "VN")).replace(multiSpaceRegex, " ")

    private fun tokenizeViKeywords(text: String): Set<String> {
        val stop = setOf(
            "la", "va", "cua", "cho", "voi", "nhung", "thi", "ma", "nay", "kia", "do",
            "anh", "chi", "em", "toi", "minh", "ban", "noi", "hoi", "ngay", "hom", "nay",
            "mot", "hai", "cac", "nhieu", "rat", "qua", "lam", "nhe", "nha", "roi", "chua",
            "co", "khong", "duoc", "bi", "se", "dang", "da", "o", "tai", "ve", "len", "xuong"
        )
        val folded = java.text.Normalizer.normalize(text.lowercase(Locale("vi", "VN")), java.text.Normalizer.Form.NFD)
            .replace(diacriticsRegex, "")
            .replace('đ', 'd')
        return folded.split(nonAlnumSplitRegex)
            .filter { it.length >= 2 && it !in stop }
            .toSet()
    }

    @Synchronized
    private fun loadAllSpeakerMemories(): MutableMap<String, SpeakerMemoryProfile> {
        val map = linkedMapOf<String, SpeakerMemoryProfile>()
        val rawJson = dbHelper.getKv("companion_speaker_memories_v1") ?: run {
            if (!speakerMemoryFile.exists()) return map
            val legacy = runCatching { speakerMemoryFile.readText(Charsets.UTF_8) }.getOrNull() ?: return map
            if (legacy.isNotBlank()) dbHelper.putKv("companion_speaker_memories_v1", legacy)
            legacy
        }
        runCatching {
            val root = JSONObject(rawJson)
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val entries = mutableListOf<MemoryEntry>()

                // Đọc định dạng mới (entries có trọng số & số lần nhớ lại)
                val entArr = obj.optJSONArray("entries")
                if (entArr != null) {
                    for (i in 0 until entArr.length()) {
                        val eObj = entArr.optJSONObject(i) ?: continue
                        val txt = eObj.optString("text", "").trim()
                        if (txt.isNotBlank()) {
                            entries.add(
                                MemoryEntry(
                                    text = txt,
                                    importance = eObj.optInt("importance", 3).coerceIn(1, 5),
                                    recallCount = eObj.optInt("recallCount", 0).coerceAtLeast(0),
                                    createdMs = eObj.optLong("createdMs", 0L),
                                    lastRecalledMs = eObj.optLong("lastRecalledMs", 0L)
                                )
                            )
                        }
                    }
                }
                // Tương thích ngược với mảng chuỗi "memories" cũ nếu có
                if (entries.isEmpty()) {
                    val memArr = obj.optJSONArray("memories")
                    if (memArr != null) {
                        val now = System.currentTimeMillis()
                        for (i in 0 until memArr.length()) {
                            val s = memArr.optString(i).trim()
                            if (s.isNotBlank()) {
                                entries.add(MemoryEntry(text = s, importance = 3, createdMs = now))
                            }
                        }
                    }
                }
                map[k] = SpeakerMemoryProfile(
                    displayName = obj.optString("displayName", k),
                    speakingStyle = obj.optString("speakingStyle", "tự nhiên, thân thiện"),
                    entries = entries,
                    interactionCount = obj.optInt("interactionCount", 0),
                    lastSeenMs = obj.optLong("lastSeenMs", 0L)
                )
            }
        }
        return map
    }

    @Synchronized
    private fun saveAllSpeakerMemories(map: Map<String, SpeakerMemoryProfile>) {
        runCatching {
            val root = JSONObject()
            for ((k, p) in map) {
                val entArr = JSONArray()
                // Giữ tối đa 200 ký ức văn bản cho mỗi người nói (ưu tiên ký ức quan trọng + hay nhắc + mới nhất)
                val trimmed = if (p.entries.size > MAX_MEMORIES_PER_SPEAKER) {
                    p.entries.sortedByDescending {
                        it.importance * 10.0 + it.recallCount * 2.5 + (it.createdMs / 86_400_000.0) * 0.01
                    }.take(MAX_MEMORIES_PER_SPEAKER).sortedBy { it.createdMs }
                } else {
                    p.entries
                }
                for (e in trimmed) {
                    entArr.put(
                        JSONObject().apply {
                            put("text", e.text)
                            put("importance", e.importance)
                            put("recallCount", e.recallCount)
                            put("createdMs", e.createdMs)
                            put("lastRecalledMs", e.lastRecalledMs)
                        }
                    )
                }
                root.put(
                    k,
                    JSONObject().apply {
                        put("displayName", p.displayName)
                        put("speakingStyle", p.speakingStyle)
                        put("entries", entArr)
                        put("interactionCount", p.interactionCount)
                        put("lastSeenMs", p.lastSeenMs)
                    }
                )
            }
            // Lưu nguyên tử vào SQLite WAL chống hỏng ký ức khi tắt khóa điện ACC đột ngột
            dbHelper.putKv("companion_speaker_memories_v1", root.toString())
        }
    }

    private fun mergeOrAddEntry(
        existing: List<MemoryEntry>,
        newText: String,
        importance: Int,
        now: Long
    ): List<MemoryEntry> {
        val clean = newText.trim().take(220)
        if (clean.length < 4) return existing
        val newKw = tokenizeViKeywords(clean)
        val list = existing.toMutableList()

        // Hợp nhất ký ức trùng chủ đề (Memory Consolidation như não người)
        val dupIdx = list.indexOfFirst { old ->
            if (old.text.equals(clean, ignoreCase = true)) return@indexOfFirst true
            val oldKw = tokenizeViKeywords(old.text)
            if (oldKw.size < 2 || newKw.size < 2) return@indexOfFirst false
            val inter = oldKw.intersect(newKw).size
            val denom = minOf(oldKw.size, newKw.size).coerceAtLeast(1)
            inter.toFloat() / denom.toFloat() >= 0.55f
        }
        if (dupIdx >= 0) {
            val old = list[dupIdx]
            val mergedText = if (clean.length >= old.text.length) clean else old.text
            list[dupIdx] = old.copy(
                text = mergedText,
                importance = maxOf(old.importance, importance).coerceAtMost(5),
                recallCount = old.recallCount + 1,
                lastRecalledMs = now
            )
        } else {
            list.add(
                MemoryEntry(
                    text = clean,
                    importance = importance.coerceIn(1, 5),
                    recallCount = 0,
                    createdMs = now,
                    lastRecalledMs = now
                )
            )
        }
        return list
    }

    /**
     * Tự động học cách nói chuyện cơ bản và lưu trữ mọi thông tin / câu chuyện vui / chi tiết quan trọng
     * của TỪNG người nói vào kho văn bản dài hạn (tối đa 200 ký ức/người).
     */
    @Synchronized
    fun observeSpeakerUtterance(speakerName: String, spokenRaw: String) {
        val cleanName = speakerName.trim()
        val spoken = spokenRaw.trim()
        if (cleanName.length < 2 || spoken.length < 4) return
        if (cleanName.startsWith("Giọng nói #", ignoreCase = true)) return
        val now = System.currentTimeMillis()
        val key = speakerKey(cleanName)
        val map = loadAllSpeakerMemories()
        val old = map[key] ?: SpeakerMemoryProfile(displayName = cleanName)

        val low = spoken.lowercase(Locale("vi", "VN"))
        val wc = low.split(multiSpaceRegex).count { it.isNotBlank() }
        val inferredStyle = when {
            listOf("haha", "hihi", "buồn cười", "đùa", "trêu", "chém gió", "kể chuyện cười", "đố vui", "nhé em yêu", "con vợ").any { low.contains(it) } ->
                "vui vẻ, hay trêu đùa thân mật"
            listOf("mệt", "buồn", "áp lực", "tâm sự", "nhớ nhà", "căng thẳng", "thơ", "ngân nga", "chill").any { low.contains(it) } ->
                "tình cảm, nhẹ nhàng, hay tâm sự"
            listOf("làm ơn", "giúp mình", "cảm ơn em", "nhờ em", "ạ").any { low.contains(it) } ->
                "lịch sự, nhẹ nhàng, gần gũi"
            wc <= 5 ->
                "ngắn gọn, dứt khoát, đi thẳng vào ý chính"
            else -> old.speakingStyle
        }

        val extracted = extractPersonalMemoryAndImportance(spoken, low)
        val updatedEntries = if (extracted != null) {
            mergeOrAddEntry(old.entries, extracted.first, extracted.second, now)
        } else {
            old.entries
        }

        map[key] = old.copy(
            displayName = cleanName,
            speakingStyle = inferredStyle,
            entries = updatedEntries,
            interactionCount = old.interactionCount + 1,
            lastSeenMs = now
        )
        saveAllSpeakerMemories(map)
    }

    private fun extractPersonalMemoryAndImportance(raw: String, low: String): Pair<String, Int>? {
        if (raw.length !in 10..220) return null
        if (raw.endsWith("?")) return null
        val highTriggers = listOf(
            "nhớ giúp", "nhớ cho", "ghi nhớ", "quan trọng là", "đừng quên",
            "sinh nhật", "kỷ niệm", "nhà tôi ở", "nhà anh ở", "nhà chị ở",
            "quê tôi ở", "quê anh ở", "quê chị ở", "tôi làm nghề", "anh làm nghề", "chị làm nghề",
            "vợ tôi", "chồng tôi", "con tôi", "gia đình tôi", "tên thật"
        )
        if (highTriggers.any { low.contains(it) }) return raw.trim().take(200) to 5

        val mediumTriggers = listOf(
            "tôi thích ", "anh thích ", "chị thích ", "em thích ", "mình thích ",
            "tôi không thích ", "anh không thích ", "chị không thích ", "hay ăn ", "hay uống ",
            "chuyện vui là", "hôm nay vui quá", "buồn cười quá", "hôm nay tôi vừa",
            "hôm nay anh vừa", "hôm nay chị vừa", "sắp đi ", "chuẩn bị đi ", "cuối tuần này",
            "vừa mới ", "mới mua ", "đang làm ", "công việc "
        )
        if (mediumTriggers.any { low.contains(it) }) return raw.trim().take(200) to 4

        // Lưu thêm các câu kể chuyện đời thường đủ dài (>= 8 từ, không phải lệnh điều khiển xe)
        val wc = low.split(multiSpaceRegex).count { it.isNotBlank() }
        val isCommand = listOf("bật ", "tắt ", "mở ", "dẫn đường", "tăng âm", "giảm âm", "chuyển bài", "mấy giờ").any { low.startsWith(it) }
        if (wc >= 8 && !isCommand) {
            return raw.trim().take(200) to 2
        }
        return null
    }

    @Synchronized
    fun addSpeakerMemory(speakerName: String, memoryText: String, importance: Int = 4) {
        val cleanName = speakerName.trim()
        val cleanMem = memoryText.trim().take(220)
        if (cleanName.length < 2 || cleanMem.length < 4) return
        val now = System.currentTimeMillis()
        val key = speakerKey(cleanName)
        val map = loadAllSpeakerMemories()
        val old = map[key] ?: SpeakerMemoryProfile(displayName = cleanName)
        val updated = mergeOrAddEntry(old.entries, cleanMem, importance, now)
        map[key] = old.copy(
            displayName = cleanName,
            entries = updated,
            lastSeenMs = now
        )
        saveAllSpeakerMemories(map)
    }

    /**
     * Truy hồi trí nhớ theo cơ chế liên tưởng như con người:
     * Chấm điểm = (độ trùng từ khóa bối cảnh * 3.0) + (độ quan trọng * 0.8) + (độ mới) + (số lần gợi nhớ * 0.4).
     * Chỉ kéo ra tối đa 4 ký ức liên quan nhất + 2 ký ức cốt lõi nhất để prompt gọn mà siêu sâu sắc!
     */
    @Synchronized
    fun getAssociativeMemoryForLlm(speakerName: String, currentSpoken: String): String? {
        val key = speakerKey(speakerName)
        val map = loadAllSpeakerMemories()
        val p = map[key] ?: return null
        val sb = StringBuilder()
        sb.append("Phong cách nói chuyện của ${p.displayName}: ${p.speakingStyle} (đã trò chuyện ${p.interactionCount} lần)")

        if (p.entries.isNotEmpty()) {
            val now = System.currentTimeMillis()
            val queryKw = tokenizeViKeywords(currentSpoken)
            val scored = p.entries.mapIndexed { idx, e ->
                val eKw = tokenizeViKeywords(e.text)
                val overlap = if (queryKw.isNotEmpty() && eKw.isNotEmpty()) queryKw.intersect(eKw).size else 0
                val ageDays = ((now - e.createdMs).coerceAtLeast(0L) / 86_400_000.0).coerceAtMost(365.0)
                val recencyBoost = 1.5 / (1.0 + ageDays / 14.0)
                val score = overlap * 3.0 + e.importance * 0.8 + recencyBoost + e.recallCount.coerceAtMost(10) * 0.4
                Triple(idx, e, score)
            }

            val topContext = scored.sortedByDescending { it.third }.take(4)
            val topCore = scored
                .filter { s -> topContext.none { it.first == s.first } && s.second.importance >= 4 }
                .sortedByDescending { it.second.importance * 10 + it.second.recallCount }
                .take(2)
            val recalled = (topContext + topCore).distinctBy { it.first }

            if (recalled.isNotEmpty()) {
                sb.append(". Ký ức gợi nhớ liên quan về ${p.displayName}: ")
                sb.append(recalled.joinToString("; ") { it.second.text })

                // Củng cố ký ức vừa được gợi lại (tăng recallCount giống trí nhớ sinh học)
                val updatedEntries = p.entries.toMutableList()
                for (r in recalled) {
                    val cur = updatedEntries[r.first]
                    updatedEntries[r.first] = cur.copy(
                        recallCount = cur.recallCount + 1,
                        lastRecalledMs = now
                    )
                }
                map[key] = p.copy(entries = updatedEntries)
                saveAllSpeakerMemories(map)
            }
        }
        return sb.toString()
    }

    @Synchronized
    fun getSpeakerMemoryProfile(speakerName: String): SpeakerMemoryProfile? {
        return loadAllSpeakerMemories()[speakerKey(speakerName)]
    }

    @Synchronized
    fun recallSpeakerMemoriesVi(speakerName: String, queryHint: String = ""): String? {
        val key = speakerKey(speakerName)
        val p = loadAllSpeakerMemories()[key] ?: return null
        return if (p.entries.isNotEmpty()) {
            val queryKw = tokenizeViKeywords(queryHint)
            val top = p.entries.sortedByDescending { e ->
                val overlap = if (queryKw.isNotEmpty()) tokenizeViKeywords(e.text).intersect(queryKw).size else 0
                overlap * 3.0 + e.importance * 1.2 + e.recallCount * 0.3
            }.take(3)
            "Dạ em nhớ chứ ${p.displayName} ơi! ${p.displayName} nói chuyện kiểu ${p.speakingStyle}. Trong ${p.entries.size} ký ức em lưu về ${p.displayName}, nổi bật có: ${top.joinToString("; ") { it.text }}."
        } else if (p.interactionCount >= 2) {
            "Em nhớ giọng của ${p.displayName} rồi, ${p.displayName} nói chuyện kiểu ${p.speakingStyle}. ${p.displayName} cứ kể thêm chuyện vui hay điều quan trọng để em lưu vào trí nhớ riêng cho ${p.displayName} nhé!"
        } else {
            null
        }
    }

    companion object {
        private const val MAX_MEMORIES_PER_SPEAKER = 200
    }
}
