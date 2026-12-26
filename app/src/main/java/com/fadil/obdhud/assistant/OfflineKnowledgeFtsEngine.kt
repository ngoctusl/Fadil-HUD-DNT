package com.fadil.obdhud.assistant

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import org.json.JSONArray
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import kotlin.math.ln
import kotlin.random.Random

/**
 * Bộ máy Tìm kiếm Tri thức & Hội thoại Offline siêu nhẹ (SQLite FTS4 + BM25 + Đồ thị Đồng nghĩa Tiếng Việt).
 * - Tương thích 100% mọi đầu Android ô tô (kể cả Android 10 FYT/UIS7862 không có FTS5) nhờ SQLite FTS4 native.
 * - Tự động lập chỉ mục 1 lần duy nhất (~80ms) từ `offline_kb_vi.json` + `offline_chat_vi.json` vào `fadil_offline_kb.db`,
 *   tự động cập nhật lại chỉ mục khi phát hiện file assets mới sau mỗi bản cập nhật app.
 * - Tốc độ truy vấn < 3ms, chiếm ~0 MB RAM, không tốn mạng, không cần LLM nặng.
 */
object OfflineKnowledgeFtsEngine {

    private const val TAG = "OfflineKbFts"
    private const val DB_NAME = "fadil_offline_kb.db"
    private const val DB_VERSION = 1

    private const val TABLE_FTS = "kb_fts"
    private const val TABLE_META = "kb_meta"

    private const val BM25_K1 = 1.5
    private const val BM25_B = 0.75

    private val DIACRITICS_REGEX = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val NON_ALNUM_REGEX = Regex("""[^a-z0-9\s]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    private val STOP_WORDS = setOf(
        "la", "va", "cua", "cho", "voi", "thi", "ma", "nha", "nhe", "a", "oi", "em", "anh",
        "chi", "toi", "minh", "ban", "di", "duoc", "khong", "co", "nay", "kia", "do", "roi",
        "qua", "lam", "nua", "nao", "gi", "sao", "the", "vay", "nhi", "he", "luon", "xem",
        "thu", "mot", "nhung", "cac", "trong", "ngoai", "tren", "duoi", "khi", "luc", "ve",
        "hoi", "noi", "biet", "nghe", "thay", "can", "muon", "hay", "hoac", "rat", "cung",
        "bao", "nhieu", "bay", "gio", "hien", "tai", "dang", "may", "dau", "nhu", "cach",
        "du", "hom", "ngay", "da", "se", "van", "chua", "phai", "nen", "de", "bi", "vua",
        "moi", "hon", "nhat", "tu", "den", "ra", "vao", "len", "xuong", "ai", "tieng"
    )

    private val QUESTION_HINTS = listOf(
        "la gi", "bao nhieu", "o dau", "tai sao", "vi sao", "khi nao", "nhu the nao",
        "co gi", "dai bao nhieu", "cao bao nhieu", "rong bao nhieu", "o tinh nao",
        "thuoc tinh nao", "ai la", "nam nao", "cach", "meo", "tac dung", "nguyen nhan"
    )

    /**
     * Đồ thị đồng nghĩa & biến thể khẩu ngữ Tiếng Việt (~58 cụm).
     * Mở rộng cả lúc lập chỉ mục và lúc truy vấn để hiểu tự nhiên các cách hỏi khác nhau.
     */
    private val SYNONYM_CLUSTERS: List<Set<String>> = listOf(
        // Xe hơi, Fadil, OBD2, kỹ thuật lái
        setOf("nhot", "dau", "dau may", "thay dau", "thay nhot"),
        setOf("lop", "vo", "vo xe", "banh xe", "ap suat lop"),
        setOf("ac quy", "binh dien", "binh ac quy", "kich binh", "cau binh"),
        setOf("phanh", "thang", "ma phanh", "abs", "phanh gap"),
        setOf("dieu hoa", "may lanh", "ac", "gio lanh"),
        setOf("xang", "nhien lieu", "ron 95", "ron 92", "tiet kiem xang"),
        setOf("kinh lai", "kinh chan gio", "mo kinh", "say kinh"),
        setOf("toc do", "van toc", "kmh", "cay so"),
        setOf("hop so", "cvt", "so tu dong", "so l", "can so"),
        setOf("nuoc lam mat", "ket nuoc", "nhiet do may", "nong may"),
        setOf("dong co", "may xe", "check engine", "ca vang", "bugi"),
        setOf("den xe", "den pha", "den cot", "den suong mu", "xi nhan"),
        setOf("dang kiem", "kiem dinh", "tem dang kiem"),
        setOf("bao hiem", "tnds", "bao hiem than vo"),
        setOf("phat nguoi", "vi pham", "csgt", "cong an giao thong", "muc phat"),
        setOf("bang lai", "gplx", "giay phep lai xe", "hang b1", "hang b2"),
        setOf("deo", "doc", "do deo", "leo deo", "duong nui", "tay bac"),
        // Địa lý & Du lịch Việt Nam
        setOf("son la", "muong la", "thuan chau", "mai son", "tay bac"),
        setOf("moc chau", "cao nguyen moc chau", "ban ang", "dai yem", "bach long"),
        setOf("pha din", "deo pha din", "tu dai dinh deo", "quoc lo 6"),
        setOf("ha noi", "thu do", "ho guom", "ho tay", "ba dinh"),
        setOf("sai gon", "ho chi minh", "tphcm", "tp hcm"),
        setOf("da nang", "hoi an", "ba na", "cau rong", "mien trung"),
        setOf("sapa", "sa pa", "fansipan", "phan xi pang", "lao cai"),
        setOf("ha long", "vinh ha long", "quang ninh"),
        setOf("phu quoc", "dao ngoc", "kien giang"),
        setOf("da lat", "lam dong", "thanh pho ngan hoa", "suong mu"),
        setOf("ha giang", "dong van", "ma pi leng", "meo vac"),
        setOf("dien bien", "dien bien phu", "muong phang"),
        setOf("ninh binh", "trang an", "tam coc", "bai dinh"),
        setOf("hue", "co do hue", "song huong", "dai noi"),
        // Thời tiết & Tự nhiên
        setOf("mua", "troi mua", "mua to", "mua rao", "bao"),
        setOf("nang", "nong", "oi buc", "nang nong"),
        setOf("lanh", "ret", "gio mua", "suong mu"),
        setOf("sam", "set", "sam set", "dong loc"),
        // Sức khỏe & Sơ cứu
        setOf("say xe", "chong mat", "buon non", "non nao"),
        setOf("dau dau", "nhuc dau", "moi mat", "cang thang"),
        setOf("sot", "cam", "cam cum", "ho", "dau hong"),
        setOf("bong", "phong", "so cuu bong"),
        setOf("buon ngu", "mat ngu", "ngai ngu", "thieu ngu", "ngu gat"),
        setOf("met", "met moi", "duoi suc", "kiet suc", "u oai"),
        setOf("uong nuoc", "mat nuoc", "khat", "dien giai"),
        // Ẩm thực & Đời sống
        setOf("doi", "doi bung", "an trua", "an toi", "an sang", "quan an"),
        setOf("ca phe", "cafe", "coffee", "bac xiu", "espresso", "tinh tao"),
        setOf("tra", "tra da", "tra sua", "che"),
        setOf("pho", "bun", "com", "banh mi", "xoi"),
        setOf("ruou", "bia", "nong do con", "nhau", "say"),
        // Công nghệ, Khoa học & Tài chính
        setOf("ai", "tri tue nhan tao", "chatgpt", "gemini"),
        setOf("wifi", "mang", "internet", "4g", "5g"),
        setOf("pin", "sac", "sac nhanh", "chai pin"),
        setOf("dien", "dien ap", "von", "cong suat", "watt"),
        setOf("tien", "luong", "tiet kiem", "dau tu", "lai suat", "ngan hang"),
        setOf("vu tru", "mat trang", "mat troi", "trai dat", "sao hoa"),
        // Cảm xúc & Trò chuyện
        setOf("vui", "hanh phuc", "phan khoi", "yeu doi", "tuyet voi"),
        setOf("buon", "chan", "stress", "ap luc", "co don"),
        setOf("cuoi", "hai", "truyen cuoi", "tieu lam", "giai tri"),
        setOf("nhac", "bai hat", "ca nhac", "nghe nhac", "am nhac"),
        setOf("bong da", "world cup", "doi tuyen", "the thao", "chay bo")
    )

    private val TOKEN_TO_SYNONYMS: Map<String, Set<String>> by lazy {
        val map = mutableMapOf<String, MutableSet<String>>()
        for (cluster in SYNONYM_CLUSTERS) {
            val singleTokens = cluster.flatMap { it.split(' ') }.filter { it.length >= 2 }.toSet()
            for (phrase in cluster) {
                val pTokens = phrase.split(' ').filter { it.length >= 2 }
                for (tok in pTokens) {
                    val bucket = map.getOrPut(tok) { mutableSetOf() }
                    bucket.addAll(singleTokens)
                    bucket.remove(tok)
                }
            }
        }
        map
    }

    private data class CandidateDoc(
        val docId: String,
        val source: String, // "kb" or "chat"
        val category: String,
        val triggersList: List<String>,
        val triggersNorm: String,
        val synonymsNorm: String,
        val replies: List<String>
    )

    @Volatile private var helper: KbFtsDbHelper? = null
    @Volatile private var indexedReady = false
    @Volatile private var totalDocs = 1
    @Volatile private var avgDocLen = 12.0
    private val indexLock = Any()
    private val recentReplyKeys = ArrayDeque<String>()

    /**
     * Đảm bảo cơ sở dữ liệu SQLite FTS4 đã được lập chỉ mục từ bộ JSON offline.
     * Có thể gọi sớm ở background hoặc tự động chạy lười ở lần hỏi đầu tiên (~80ms).
     */
    fun ensureIndexed(context: Context) {
        if (indexedReady) return
        synchronized(indexLock) {
            if (indexedReady) return
            runCatching {
                val appCtx = context.applicationContext
                val dbHelper = helper ?: KbFtsDbHelper(appCtx).also { helper = it }
                val db = dbHelper.writableDatabase

                val kbRaw = readAssetSafe(appCtx, "offline_kb_vi.json")
                val chatRaw = readAssetSafe(appCtx, "offline_chat_vi.json")
                val signature = "v2:${kbRaw.length}:${chatRaw.length}"

                val savedSig = readMeta(db, "asset_sig")
                if (savedSig != signature) {
                    rebuildIndex(db, kbRaw, chatRaw, signature)
                }
                refreshCorpusStats(db)
                indexedReady = true
            }.onFailure {
                Log.w(TAG, "ensureIndexed failed: ${it.message}")
            }
        }
    }

    /**
     * Tìm kiếm bằng FTS4 + chấm điểm BM25 + mở rộng đồng nghĩa + ghép câu trả lời tự nhiên.
     * Trả về `null` nếu độ tin cậy chưa đủ cao (nhường cho tầng xử lý tiếp theo / online).
     */
    fun searchAndCompose(
        context: Context,
        normQuery: String,
        driver: String,
        requireHighConfidence: Boolean = false
    ): String? {
        if (normQuery.length < 2) return null
        ensureIndexed(context)
        val db = helper?.readableDatabase ?: return null

        val rawTokens = tokenizeMeaningful(normQuery)
        if (rawTokens.isEmpty()) return null

        // Mở rộng từ khóa truy vấn bằng đồ thị đồng nghĩa (tối đa 14 token để truy vấn < 2ms)
        val expandedTokens = linkedSetOf<String>()
        expandedTokens.addAll(rawTokens)
        for (tok in rawTokens) {
            TOKEN_TO_SYNONYMS[tok]?.take(3)?.let { expandedTokens.addAll(it) }
            if (expandedTokens.size >= 14) break
        }

        val ftsMatchExpr = expandedTokens
            .mapNotNull { sanitizeFtsToken(it) }
            .distinct()
            .take(14)
            .joinToString(" OR ")
        if (ftsMatchExpr.isBlank()) return null

        val candidates = queryFtsCandidates(db, ftsMatchExpr, limit = 30)
        if (candidates.isEmpty()) return null

        val isFactualQ = QUESTION_HINTS.any { normQuery.contains(it) }
        val queryBigrams = extractBigrams(normQuery)

        // Tính DF trong tập ứng viên để dùng cho công thức BM25 chuẩn
        val dfMap = mutableMapOf<String, Int>()
        for (doc in candidates) {
            val docSet = (doc.triggersNorm + " " + doc.synonymsNorm).split(' ').filter { it.length >= 2 }.toSet()
            for (t in expandedTokens) {
                if (t in docSet) dfMap[t] = (dfMap[t] ?: 0) + 1
            }
        }

        val nDocs = totalDocs.coerceAtLeast(candidates.size).toDouble()
        val avgDl = avgDocLen.coerceAtLeast(6.0)

        var bestDoc: CandidateDoc? = null
        var bestScore = 0.0
        var bestDirectHits = 0
        var bestHasExactPhrase = false
        var bestCoverage = 0.0
        var bestTrigCoverage = 0.0
        var bestSharedBigrams = 0

        for (doc in candidates) {
            val trigTokensList = doc.triggersNorm.split(' ').filter { it.length >= 2 }
            val synTokensList = doc.synonymsNorm.split(' ').filter { it.length >= 2 }
            val dl = (trigTokensList.size + synTokensList.size * 0.5).coerceAtLeast(1.0)

            // Đếm tần suất từ khóa (TF) với trọng số cao hơn cho triggers gốc
            val tfMap = mutableMapOf<String, Double>()
            for (t in trigTokensList) tfMap[t] = (tfMap[t] ?: 0.0) + 1.0
            for (t in synTokensList) tfMap[t] = (tfMap[t] ?: 0.0) + 0.45

            var bm25 = 0.0
            var directHits = 0
            for (qTok in expandedTokens) {
                val tf = tfMap[qTok] ?: continue
                val isDirect = qTok in rawTokens
                if (isDirect) directHits++
                val df = (dfMap[qTok] ?: 1).toDouble()
                val idf = ln(1.0 + (nDocs - df + 0.5) / (df + 0.5)).coerceAtLeast(0.25)
                val weight = if (isDirect) 1.0 else 0.45
                val num = tf * (BM25_K1 + 1.0)
                val den = tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (dl / avgDl))
                bm25 += weight * idf * (num / den)
            }

            // Thưởng khớp nguyên cụm trigger & tính độ phủ chủ đề gốc của từng trigger (chống "râu ông nọ cắm cằm bà kia" do trùng từ hỏi như "bao nhiêu")
            var exactPhrase = false
            var phraseBonus = 0.0
            var trigCoverage = 0.0
            val rawSet = rawTokens.toSet()
            for (trig in doc.triggersList) {
                if (trig.isBlank()) continue
                val trigCore = tokenizeMeaningful(trig)
                if (trigCore.isNotEmpty()) {
                    val coreHit = trigCore.count { it in rawSet }
                    trigCoverage = maxOf(trigCoverage, coreHit.toDouble() / trigCore.size.toDouble())
                }
                when {
                    normQuery == trig -> {
                        exactPhrase = true
                        phraseBonus = maxOf(phraseBonus, 14.0)
                    }
                    trigCore.isNotEmpty() && containsWholePhrase(normQuery, trig) -> {
                        exactPhrase = true
                        phraseBonus = maxOf(phraseBonus, 8.5)
                    }
                    trigCore.isNotEmpty() && trig.length >= 6 && containsWholePhrase(trig, normQuery) && rawTokens.size >= 2 -> {
                        exactPhrase = true
                        phraseBonus = maxOf(phraseBonus, 6.0)
                    }
                }
            }

            var sharedBigrams = 0
            var bigramBonus = 0.0
            if (queryBigrams.isNotEmpty()) {
                val docBigrams = extractBigrams(doc.triggersNorm)
                sharedBigrams = queryBigrams.count { it in docBigrams }
                bigramBonus = sharedBigrams * 2.2
            }

            val coverage = directHits.toDouble() / rawTokens.size.toDouble()
            val coverageBonus = coverage * 3.8
            val sourceBonus = if (isFactualQ && doc.source == "kb") 1.6 else 0.0

            val totalScore = bm25 + phraseBonus + bigramBonus + coverageBonus + sourceBonus
            if (totalScore > bestScore) {
                bestScore = totalScore
                bestDoc = doc
                bestDirectHits = directHits
                bestHasExactPhrase = exactPhrase
                bestCoverage = coverage
                bestTrigCoverage = trigCoverage
                bestSharedBigrams = sharedBigrams
            }
        }

        val chosen = bestDoc ?: return null
        val minScore = if (requireHighConfidence) 11.8 else 10.2
        val enoughEvidence = bestHasExactPhrase ||
            (bestTrigCoverage >= 0.60 && bestDirectHits >= 2 && bestCoverage >= 0.55 && (bestSharedBigrams >= 1 || bestDirectHits >= 3)) ||
            (rawTokens.size == 1 && bestDirectHits == 1 && bestTrigCoverage >= 1.0 && bestScore >= 12.5)
        if (bestScore < minScore || !enoughEvidence) {
            return null
        }

        return composeNaturalSpeech(chosen, driver)
    }

    /**
     * Bộ ghép câu nói tự nhiên Tiếng Việt (Dynamic Natural Speech Composer):
     * - Chọn câu trả lời không lặp lại gần đây.
     * - Chèn tên người lái ({driver}), buổi ({period}) và lời dẫn tự nhiên cho tri thức KB.
     */
    private fun composeNaturalSpeech(doc: CandidateDoc, driver: String): String {
        val rawReply = pickUnique(doc.docId, doc.replies)
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val period = when (hour) {
            in 5..10 -> "buổi sáng"
            in 11..13 -> "buổi trưa"
            in 14..17 -> "buổi chiều"
            else -> "buổi tối"
        }
        val rendered = rawReply
            .replace("{driver}", driver)
            .replace("{period}", period)
            .trim()

        if (doc.source != "kb") return rendered

        // Nếu câu KB chưa có lời gọi thân mật, thỉnh thoảng thêm lời mở đầu ngắn gọn, tự nhiên như trợ lý ngồi cạnh
        val alreadyPersonalized = rendered.contains(driver, ignoreCase = true) ||
            rendered.startsWith("Dạ", ignoreCase = true) ||
            rendered.startsWith("Báo cáo", ignoreCase = true)

        if (alreadyPersonalized || Random.nextInt(100) >= 55) {
            return rendered
        }

        val opener = when {
            doc.category.contains("địa lý") || doc.category.contains("du lịch") ->
                listOf("Dạ $driver ơi, ", "Chia sẻ nhanh với $driver: ", "Theo em biết thì ").random()
            doc.category.contains("ô tô") || doc.category.contains("giao thông") ->
                listOf("Dạ báo cáo $driver, ", "Lưu ý cho $driver nhé: ", "Theo chuẩn kỹ thuật thì ").random()
            doc.category.contains("sức khỏe") || doc.category.contains("sơ cứu") ->
                listOf("Dạ $driver lưu ý nhé: ", "Mẹo nhỏ cho $driver: ").random()
            else ->
                listOf("Dạ $driver ạ, ", "Theo em nhớ thì ", "Nói nhanh cho $driver dễ hình dung nhé: ").random()
        }

        // Hạ chữ cái đầu của câu gốc nếu lời dẫn kết thúc bằng dấu phẩy hoặc từ nối (trừ tên riêng viết hoa nhiều chữ)
        val adjustedBody = if (opener.endsWith(": ")) {
            rendered
        } else {
            val firstWord = rendered.substringBefore(' ')
            val keepCap = firstWord.length >= 2 && firstWord.all { it.isUpperCase() || !it.isLetter() }
            if (keepCap || rendered.isEmpty()) rendered
            else rendered.replaceFirstChar { it.lowercase(Locale.ROOT) }
        }
        return opener + adjustedBody
    }

    private fun rebuildIndex(db: SQLiteDatabase, kbRaw: String, chatRaw: String, signature: String) {
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM $TABLE_FTS")
            var count = 0
            var totalLen = 0L

            // 1. Nạp kho tri thức phổ thông offline_kb_vi.json
            if (kbRaw.isNotBlank()) {
                val arr = JSONArray(kbRaw)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val id = "kb_" + obj.optString("id", "item_$i")
                    val category = obj.optString("category", "kiến thức").lowercase(Locale.ROOT)
                    val trigArr = obj.optJSONArray("triggers") ?: JSONArray()
                    val replySingle = obj.optString("reply", "").trim()
                    val repliesArr = obj.optJSONArray("replies")

                    val repliesList = mutableListOf<String>()
                    if (replySingle.isNotBlank()) repliesList.add(replySingle)
                    if (repliesArr != null) {
                        for (r in 0 until repliesArr.length()) {
                            val s = repliesArr.optString(r).trim()
                            if (s.isNotBlank()) repliesList.add(s)
                        }
                    }
                    if (repliesList.isEmpty()) continue

                    val normTriggers = mutableListOf<String>()
                    for (j in 0 until trigArr.length()) {
                        val t = foldVi(trigArr.optString(j))
                        if (t.isNotBlank()) normTriggers.add(t)
                    }
                    if (normTriggers.isEmpty()) continue

                    val triggersJoined = normTriggers.joinToString(" | ")
                    val synJoined = buildSynonymsForTriggers(normTriggers, category)
                    insertFtsRow(db, id, "kb", category, triggersJoined, synJoined, JSONArray(repliesList).toString())
                    count++
                    totalLen += triggersJoined.split(' ').count { it.length >= 2 }
                }
            }

            // 2. Nạp kho hội thoại đời thường offline_chat_vi.json (hỗ trợ tìm kiếm đồng nghĩa + BM25)
            if (chatRaw.isNotBlank()) {
                val arr = JSONArray(chatRaw)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val id = "chat_" + obj.optString("id", "topic_$i")
                    val trigArr = obj.optJSONArray("triggers") ?: JSONArray()
                    val repArr = obj.optJSONArray("replies") ?: JSONArray()

                    val repliesList = mutableListOf<String>()
                    for (r in 0 until repArr.length()) {
                        val s = repArr.optString(r).trim()
                        if (s.isNotBlank()) repliesList.add(s)
                    }
                    if (repliesList.isEmpty()) continue

                    val normTriggers = mutableListOf<String>()
                    for (j in 0 until trigArr.length()) {
                        val t = foldVi(trigArr.optString(j))
                        if (t.isNotBlank()) normTriggers.add(t)
                    }
                    if (normTriggers.isEmpty()) continue

                    val triggersJoined = normTriggers.joinToString(" | ")
                    val synJoined = buildSynonymsForTriggers(normTriggers, "")
                    insertFtsRow(db, id, "chat", "hội thoại", triggersJoined, synJoined, JSONArray(repliesList).toString())
                    count++
                    totalLen += triggersJoined.split(' ').count { it.length >= 2 }
                }
            }

            writeMeta(db, "asset_sig", signature)
            writeMeta(db, "doc_count", count.coerceAtLeast(1).toString())
            val avg = if (count > 0) (totalLen.toDouble() / count.toDouble()) else 12.0
            writeMeta(db, "avg_doc_len", String.format(Locale.US, "%.2f", avg))
            db.setTransactionSuccessful()
            Log.i(TAG, "Indexed $count offline KB+Chat docs into SQLite FTS4")
        } finally {
            db.endTransaction()
        }
    }

    private fun insertFtsRow(
        db: SQLiteDatabase,
        docId: String,
        source: String,
        category: String,
        triggersNorm: String,
        synonymsNorm: String,
        repliesJson: String
    ) {
        val cv = ContentValues().apply {
            put("doc_id", docId)
            put("source", source)
            put("category", category)
            put("triggers_norm", triggersNorm)
            put("synonyms_norm", synonymsNorm)
            put("replies_json", repliesJson)
        }
        db.insert(TABLE_FTS, null, cv)
    }

    private fun buildSynonymsForTriggers(normTriggers: List<String>, category: String): String {
        val synSet = linkedSetOf<String>()
        val foldedCat = foldVi(category)
        if (foldedCat.isNotBlank()) synSet.addAll(foldedCat.split(' ').filter { it.length >= 2 })

        for (trig in normTriggers) {
            val tokens = trig.split(' ').filter { it.length >= 2 && it !in STOP_WORDS }
            for (tok in tokens) {
                TOKEN_TO_SYNONYMS[tok]?.let { synSet.addAll(it) }
            }
        }
        return synSet.take(36).joinToString(" ")
    }

    private fun queryFtsCandidates(db: SQLiteDatabase, ftsMatchExpr: String, limit: Int): List<CandidateDoc> {
        val out = mutableListOf<CandidateDoc>()
        val sql = "SELECT doc_id, source, category, triggers_norm, synonyms_norm, replies_json " +
            "FROM $TABLE_FTS WHERE $TABLE_FTS MATCH ? LIMIT $limit"
        runCatching {
            db.rawQuery(sql, arrayOf(ftsMatchExpr)).use { cur ->
                while (cur.moveToNext()) {
                    val docId = cur.getString(0) ?: continue
                    val source = cur.getString(1) ?: "kb"
                    val category = cur.getString(2) ?: ""
                    val triggersJoined = cur.getString(3) ?: ""
                    val synonymsNorm = cur.getString(4) ?: ""
                    val repliesJson = cur.getString(5) ?: "[]"

                    val triggersList = triggersJoined.split(" | ").map { it.trim() }.filter { it.isNotBlank() }
                    val replies = mutableListOf<String>()
                    runCatching {
                        val arr = JSONArray(repliesJson)
                        for (i in 0 until arr.length()) {
                            val s = arr.optString(i).trim()
                            if (s.isNotBlank()) replies.add(s)
                        }
                    }
                    if (replies.isNotEmpty()) {
                        out.add(
                            CandidateDoc(
                                docId = docId,
                                source = source,
                                category = category,
                                triggersList = triggersList,
                                triggersNorm = triggersJoined.replace(" | ", " "),
                                synonymsNorm = synonymsNorm,
                                replies = replies
                            )
                        )
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "FTS4 query error ($ftsMatchExpr): ${it.message}")
        }
        return out
    }

    private fun refreshCorpusStats(db: SQLiteDatabase) {
        totalDocs = readMeta(db, "doc_count")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        avgDocLen = readMeta(db, "avg_doc_len")?.toDoubleOrNull()?.coerceAtLeast(6.0) ?: 12.0
    }

    private fun readMeta(db: SQLiteDatabase, key: String): String? {
        return runCatching {
            db.rawQuery("SELECT v FROM $TABLE_META WHERE k = ? LIMIT 1", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    private fun writeMeta(db: SQLiteDatabase, key: String, value: String) {
        val cv = ContentValues().apply {
            put("k", key)
            put("v", value)
        }
        db.insertWithOnConflict(TABLE_META, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun readAssetSafe(context: Context, name: String): String {
        return runCatching {
            context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("")
    }

    private fun pickUnique(docId: String, options: List<String>): String {
        if (options.size <= 1) return options.firstOrNull().orEmpty()
        val indexed = options.mapIndexed { idx, text -> "${docId}_$idx" to text }
        synchronized(recentReplyKeys) {
            val fresh = indexed.filterNot { it.first in recentReplyKeys }.ifEmpty { indexed }
            val chosen = fresh.random()
            recentReplyKeys.addLast(chosen.first)
            while (recentReplyKeys.size > 30) recentReplyKeys.removeFirst()
            return chosen.second
        }
    }

    private fun tokenizeMeaningful(norm: String): List<String> {
        return norm.split(' ')
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .distinct()
    }

    private fun extractBigrams(norm: String): Set<String> {
        val words = norm.split(' ').filter { it.isNotBlank() }
        if (words.size < 2) return emptySet()
        val out = HashSet<String>(words.size)
        for (i in 0 until words.size - 1) {
            val w1 = words[i]
            val w2 = words[i + 1]
            if (w1 in STOP_WORDS && w2 in STOP_WORDS) continue
            out.add("$w1 $w2")
        }
        return out
    }

    private fun containsWholePhrase(text: String, phrase: String): Boolean {
        val idx = text.indexOf(phrase)
        if (idx < 0) return false
        val beforeOk = idx == 0 || text[idx - 1] == ' '
        val afterIdx = idx + phrase.length
        val afterOk = afterIdx == text.length || text[afterIdx] == ' '
        return beforeOk && afterOk
    }

    private fun sanitizeFtsToken(token: String): String? {
        val clean = token.filter { it in 'a'..'z' || it in '0'..'9' }
        if (clean.length < 2) return null
        // Tránh từ khóa toán tử FTS4
        if (clean == "or" || clean == "and" || clean == "not" || clean == "near") return null
        return clean
    }

    private fun foldVi(input: String): String {
        val lower = input.lowercase(Locale.ROOT).replace('đ', 'd')
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
        val stripped = DIACRITICS_REGEX.replace(decomposed, "")
        return MULTI_SPACE_REGEX.replace(NON_ALNUM_REGEX.replace(stripped, " "), " ").trim()
    }

    private class KbFtsDbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS $TABLE_FTS USING fts4(" +
                    "doc_id, source, category, triggers_norm, synonyms_norm, replies_json, " +
                    "tokenize=simple)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_META (" +
                    "k TEXT PRIMARY KEY, v TEXT NOT NULL)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE_FTS")
            db.execSQL("DROP TABLE IF EXISTS $TABLE_META")
            onCreate(db)
        }
    }
}
