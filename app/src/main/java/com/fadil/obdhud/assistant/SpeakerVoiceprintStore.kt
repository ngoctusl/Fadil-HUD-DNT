package com.fadil.obdhud.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.exp

/**
 * Kho lưu trữ mẫu giọng nói đa vector (Multi-Centroid Voiceprint) 100% Offline:
 * - Hỗ trợ lưu tối đa 5 vector đặc trưng cho mỗi người (thu 3 câu mẫu + tự học thêm ở nhiều điều kiện ồn).
 * - Phân quyền rõ ràng **Chủ xe (`isOwner = true`)**: chỉ giọng nói của Chủ xe mới có quyền đặt tên
 *   và xác nhận lưu người lạ khi Fadil tò mò hỏi.
 * - Tương thích song song AI Neural CAM++ (192D) & DSP dự phòng (24D) kèm khóa khoảng cách an toàn (margin).
 */
class SpeakerVoiceprintStore(context: Context) {

    data class VoiceProfile(
        val id: String,
        val name: String,
        val isNamed: Boolean,
        val isOwner: Boolean,
        val allowReply: Boolean,
        val embeddings: List<FloatArray>,
        val pitchHz: Float,
        val sampleCount: Int,
        val lastHeardMs: Long,
        val sampleTranscript: String = "",
        val audioClipPath: String = ""
    ) {
        val primaryEmbedding: FloatArray get() = embeddings.firstOrNull() ?: FloatArray(0)
        val isNeural: Boolean get() = embeddings.any { it.size >= NEURAL_DIM_MIN }
    }

    data class MatchResult(
        val profile: VoiceProfile?,
        val score: Float,
        val newlyAutoEnrolled: Boolean,
        val ownerScore: Float = 0f
    )

    private val appContext = context.applicationContext
    private val dbHelper = com.fadil.obdhud.data.FadilHudDatabaseHelper.getInstance(appContext)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val clipDir: File get() = File(appContext.filesDir, "speaker_clips")

    @Synchronized
    fun loadProfiles(): List<VoiceProfile> {
        val rawFromDb = dbHelper.getKv(KV_KEY_PROFILES)
        val raw = if (!rawFromDb.isNullOrBlank()) {
            rawFromDb
        } else {
            val legacy = prefs.getString(KEY_PROFILES, "[]") ?: "[]"
            if (legacy.length > 2) dbHelper.putKv(KV_KEY_PROFILES, legacy)
            legacy
        }
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        val list = mutableListOf<VoiceProfile>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val embList = mutableListOf<FloatArray>()

            val multiArr = obj.optJSONArray("embeddings")
            if (multiArr != null && multiArr.length() > 0) {
                for (m in 0 until multiArr.length()) {
                    val vecArr = multiArr.optJSONArray(m) ?: continue
                    if (vecArr.length() >= 16) {
                        embList.add(FloatArray(vecArr.length()) { idx -> vecArr.optDouble(idx, 0.0).toFloat() })
                    }
                }
            }
            if (embList.isEmpty()) {
                val legacyArr = obj.optJSONArray("embedding")
                if (legacyArr != null && legacyArr.length() >= 16) {
                    embList.add(FloatArray(legacyArr.length()) { idx -> legacyArr.optDouble(idx, 0.0).toFloat() })
                }
            }
            if (embList.isEmpty()) continue

            list.add(
                VoiceProfile(
                    id = obj.optString("id", UUID.randomUUID().toString()),
                    name = obj.optString("name", "Giọng nói").let { if (it.equals("quý khách", ignoreCase = true)) "Ông chủ" else it },
                    isNamed = obj.optBoolean("isNamed", false),
                    isOwner = obj.optBoolean("isOwner", false),
                    allowReply = obj.optBoolean("allowReply", true),
                    embeddings = embList,
                    pitchHz = obj.optDouble("pitchHz", 150.0).toFloat(),
                    sampleCount = obj.optInt("sampleCount", embList.size),
                    lastHeardMs = obj.optLong("lastHeardMs", 0L),
                    sampleTranscript = obj.optString("sampleTranscript", ""),
                    audioClipPath = obj.optString("audioClipPath", "")
                )
            )
        }
        return list
    }

    @Synchronized
    fun hasAnyNamedProfile(): Boolean = loadProfiles().any { it.isNamed }

    @Synchronized
    fun getOwnerProfile(): VoiceProfile? = loadProfiles().firstOrNull { it.isOwner }

    @Synchronized
    fun hasOwner(): Boolean = getOwnerProfile() != null

    /**
     * Khớp giọng nói hiện tại với kho mẫu (chỉ đọc/cập nhật nhẹ nếu khớp, KHÔNG tự tạo mẫu lạ nếu `autoLearnNewVoices = false`).
     */
    @Synchronized
    fun matchOrAutoEnroll(
        embedding: FloatArray,
        pitchHz: Float,
        autoLearnNewVoices: Boolean,
        dspEmbedding: FloatArray? = null,
        allowAdaptiveUpdate: Boolean = true
    ): MatchResult {
        val profiles = loadProfiles().toMutableList()
        val now = System.currentTimeMillis()
        val isNeural = embedding.size >= NEURAL_DIM_MIN

        val matchThreshold = if (isNeural) NEURAL_MATCH_THRESHOLD else DSP_MATCH_THRESHOLD
        val ownerMatchThreshold = if (isNeural) NEURAL_OWNER_MATCH_THRESHOLD else DSP_OWNER_MATCH_THRESHOLD
        val adaptThreshold = if (isNeural) NEURAL_ADAPT_THRESHOLD else DSP_ADAPT_THRESHOLD
        val diversityMin = if (isNeural) NEURAL_DIVERSITY_MIN else DSP_DIVERSITY_MIN
        val diversityMax = if (isNeural) NEURAL_DIVERSITY_MAX else DSP_DIVERSITY_MAX
        val autoEnrollMax = if (isNeural) NEURAL_AUTO_ENROLL_MAX else DSP_AUTO_ENROLL_MAX
        val minMargin = if (isNeural) NEURAL_MIN_MARGIN else DSP_MIN_MARGIN

        var bestIdx = -1
        var bestScore = -1f
        var bestCentroidIdx = -1
        var bestMatchedViaDspFallback = false
        var secondBestIdx = -1
        var secondBestScore = -1f
        var ownerIdx = -1
        var ownerBestScore = 0f
        var ownerBestCentroidIdx = -1
        var ownerMatchedViaDspFallback = false
        var comparableCount = 0

        for (i in profiles.indices) {
            val p = profiles[i]
            var maxForProfile = -1f
            var maxCentroidForProfile = -1
            var usedDspFallback = false

            var hasSameDim = false
            for (cIdx in p.embeddings.indices) {
                val v = p.embeddings[cIdx]
                if (v.size == embedding.size) {
                    hasSameDim = true
                    val s = computeSimilarity(embedding, pitchHz, v, p.pitchHz)
                    if (s > maxForProfile) {
                        maxForProfile = s
                        maxCentroidForProfile = cIdx
                    }
                }
            }

            // Nếu hồ sơ (đặc biệt Chủ xe) đăng ký trước khi tải xong ONNX (chỉ có mẫu DSP 24D)
            // -> tự động so bằng dspEmbedding để không mất nhận diện và nâng cấp liền lên 192D!
            if (!hasSameDim && isNeural && dspEmbedding != null && dspEmbedding.size >= 16) {
                for (cIdx in p.embeddings.indices) {
                    val v = p.embeddings[cIdx]
                    if (v.size == dspEmbedding.size) {
                        hasSameDim = true
                        usedDspFallback = true
                        val sDsp = computeSimilarity(dspEmbedding, pitchHz, v, p.pitchHz)
                        // Quy đổi điểm DSP về thang Neural để so sánh công bằng với ngưỡng Neural
                        val mappedScore = if (p.isOwner && sDsp >= DSP_OWNER_MATCH_THRESHOLD) {
                            (NEURAL_OWNER_MATCH_THRESHOLD + (sDsp - DSP_OWNER_MATCH_THRESHOLD) * 0.9f).coerceIn(0f, 0.95f)
                        } else if (!p.isOwner && sDsp >= DSP_MATCH_THRESHOLD) {
                            (NEURAL_MATCH_THRESHOLD + (sDsp - DSP_MATCH_THRESHOLD) * 0.9f).coerceIn(0f, 0.95f)
                        } else {
                            (sDsp * 0.55f).coerceIn(0f, 0.40f)
                        }
                        if (mappedScore > maxForProfile) {
                            maxForProfile = mappedScore
                            maxCentroidForProfile = cIdx
                        }
                    }
                }
            }

            if (!hasSameDim) continue
            comparableCount++
            if (p.isOwner && maxForProfile > ownerBestScore) {
                ownerBestScore = maxForProfile
                ownerIdx = i
                ownerBestCentroidIdx = maxCentroidForProfile
                ownerMatchedViaDspFallback = usedDspFallback
            }
            if (maxForProfile > bestScore) {
                secondBestScore = bestScore
                secondBestIdx = bestIdx
                bestScore = maxForProfile
                bestIdx = i
                bestCentroidIdx = maxCentroidForProfile
                bestMatchedViaDspFallback = usedDspFallback
            } else if (maxForProfile > secondBestScore) {
                secondBestScore = maxForProfile
                secondBestIdx = i
            }
        }

        // Nếu hồ sơ đứng nhất là giọng chưa đặt tên nhưng Chủ xe vẫn đạt ngưỡng nhận diện -> ưu tiên nhận đúng Chủ xe (tránh hồ sơ ồn tự học tranh quyền Chủ xe)
        if (bestIdx >= 0 && !profiles[bestIdx].isNamed && ownerIdx >= 0 && ownerBestScore >= ownerMatchThreshold && (bestScore - ownerBestScore) <= 0.08f) {
            bestIdx = ownerIdx
            bestScore = ownerBestScore
            bestCentroidIdx = ownerBestCentroidIdx
            bestMatchedViaDspFallback = ownerMatchedViaDspFallback
        }

        val bestIsOwner = bestIdx >= 0 && profiles[bestIdx].isOwner
        val secondIsUnnamed = secondBestIdx >= 0 && !profiles[secondBestIdx].isNamed
        val effectiveThreshold = if (bestIsOwner) ownerMatchThreshold else matchThreshold
        val marginOk = comparableCount < 2 ||
            (bestIsOwner && secondIsUnnamed) ||
            (bestScore - secondBestScore) >= (if (bestIsOwner) minMargin * 0.55f else minMargin)

        if (bestIdx >= 0 && bestScore >= effectiveThreshold && marginOk) {
            val matched = profiles[bestIdx]
            val maxCentroids = if (matched.isOwner) MAX_OWNER_CENTROIDS else MAX_CENTROIDS_PER_PROFILE
            val sameDimVecs = matched.embeddings.filter { it.size == embedding.size }
            val otherDimVecs = matched.embeddings.filter { it.size != embedding.size }
            val shouldUpgradeToNeural = bestMatchedViaDspFallback && sameDimVecs.isEmpty()
            val shouldAppendDiverse = matched.isOwner &&
                sameDimVecs.size < maxCentroids &&
                bestScore in diversityMin..diversityMax

            val updated = when {
                !allowAdaptiveUpdate -> matched
                shouldUpgradeToNeural || shouldAppendDiverse -> {
                    // Tự động bổ sung mẫu sắc thái giọng mới cho Chủ xe hoặc nâng cấp liền từ DSP -> Neural 192D mà vẫn giữ nguyên mẫu chiều kia
                    val mergedSame = (sameDimVecs + listOf(embedding.copyOf())).takeLast(maxCentroids)
                    matched.copy(
                        embeddings = otherDimVecs + mergedSame,
                        pitchHz = matched.pitchHz * 0.90f + pitchHz * 0.10f,
                        sampleCount = matched.sampleCount + 1,
                        lastHeardMs = now
                    )
                }
                bestScore >= adaptThreshold && bestCentroidIdx in matched.embeddings.indices && matched.embeddings[bestCentroidIdx].size == embedding.size -> {
                    // Chỉ tinh chỉnh đúng centroid khớp gần nhất để không làm nhòe mẫu gốc ban đầu
                    val alpha = 0.12f
                    val updatedVecs = matched.embeddings.mapIndexed { idx, v ->
                        if (idx == bestCentroidIdx) {
                            FloatArray(embedding.size) { k -> v[k] * (1f - alpha) + embedding[k] * alpha }.also { normalizeL2(it) }
                        } else v
                    }
                    matched.copy(
                        embeddings = updatedVecs,
                        pitchHz = matched.pitchHz * (1f - alpha) + pitchHz * alpha,
                        sampleCount = matched.sampleCount + 1,
                        lastHeardMs = now
                    )
                }
                else -> matched.copy(lastHeardMs = now)
            }
            if (allowAdaptiveUpdate) {
                profiles[bestIdx] = updated
                saveProfiles(profiles)
            }
            return MatchResult(updated, bestScore, newlyAutoEnrolled = false, ownerScore = ownerBestScore)
        }

        // Không tự tạo hồ sơ "Giọng nói #N" nếu điểm khớp với Chủ xe vẫn nằm trong vùng đệm ồn (tránh tách giọng Chủ xe thành người lạ)
        val ownerGuardFloor = if (isNeural) 0.36f else 0.55f
        val looksTooCloseToOwner = ownerIdx >= 0 && ownerBestScore >= ownerGuardFloor
        if (autoLearnNewVoices && !looksTooCloseToOwner && bestScore < autoEnrollMax && profiles.size < MAX_PROFILES) {
            val nextNum = computeNextAutoNumber(profiles)
            val created = VoiceProfile(
                id = UUID.randomUUID().toString(),
                name = "Giọng nói #$nextNum",
                isNamed = false,
                isOwner = false,
                allowReply = true,
                embeddings = listOf(embedding.copyOf()),
                pitchHz = pitchHz,
                sampleCount = 1,
                lastHeardMs = now
            )
            profiles.add(created)
            saveProfiles(profiles)
            return MatchResult(created, 1f, newlyAutoEnrolled = true, ownerScore = ownerBestScore)
        }

        return MatchResult(null, bestScore.coerceAtLeast(0f), newlyAutoEnrolled = false, ownerScore = ownerBestScore)
    }

    @Synchronized
    fun enrollNamedProfile(
        name: String,
        embeddings: List<FloatArray>,
        pitchHz: Float,
        makeOwner: Boolean = false
    ): VoiceProfile {
        val cleanName = name.trim().ifBlank { "Ông chủ" }.let { if (it.equals("quý khách", ignoreCase = true)) "Ông chủ" else it }
        val cleanVecs = embeddings.filter { it.size >= 16 }.map { it.copyOf() }
        val profiles = loadProfiles().toMutableList()
        val now = System.currentTimeMillis()
        val shouldBeOwner = makeOwner || profiles.none { it.isOwner }

        if (shouldBeOwner) {
            for (i in profiles.indices) {
                if (profiles[i].isOwner) profiles[i] = profiles[i].copy(isOwner = false)
            }
        }

        val existingIdx = profiles.indexOfFirst { it.name.equals(cleanName, ignoreCase = true) }
        val saved = if (existingIdx >= 0) {
            val old = profiles[existingIdx]
            val maxCap = if (shouldBeOwner || old.isOwner) MAX_OWNER_CENTROIDS else MAX_CENTROIDS_PER_PROFILE
            val merged = (old.embeddings + cleanVecs)
                .groupBy { it.size }
                .values
                .flatMap { group -> group.takeLast(maxCap) }
            val mergedPitch = when {
                old.pitchHz > 40f && pitchHz > 40f -> (old.pitchHz + pitchHz) * 0.5f
                pitchHz > 40f -> pitchHz
                else -> old.pitchHz
            }
            old.copy(
                name = cleanName,
                isNamed = true,
                isOwner = shouldBeOwner || old.isOwner,
                allowReply = true,
                embeddings = merged,
                pitchHz = mergedPitch,
                sampleCount = old.sampleCount + cleanVecs.size,
                lastHeardMs = now
            ).also { profiles[existingIdx] = it }
        } else {
            if (profiles.size >= MAX_PROFILES) {
                val dropIdx = profiles.indexOfFirst { !it.isNamed && !it.isOwner }.takeIf { it >= 0 }
                    ?: profiles.indexOfFirst { !it.isOwner }.takeIf { it >= 0 }
                    ?: 0
                profiles.removeAt(dropIdx)
            }
            val maxCap = if (shouldBeOwner) MAX_OWNER_CENTROIDS else MAX_CENTROIDS_PER_PROFILE
            val groupedVecs = cleanVecs
                .groupBy { it.size }
                .values
                .flatMap { group -> group.takeLast(maxCap) }
            VoiceProfile(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                isNamed = true,
                isOwner = shouldBeOwner,
                allowReply = true,
                embeddings = groupedVecs,
                pitchHz = pitchHz,
                sampleCount = cleanVecs.size,
                lastHeardMs = now
            ).also { profiles.add(it) }
        }
        saveProfiles(profiles)
        return saved
    }

    @Synchronized
    fun enrollNamedProfile(name: String, embedding: FloatArray, pitchHz: Float): VoiceProfile {
        return enrollNamedProfile(name, listOf(embedding), pitchHz, makeOwner = false)
    }

    @Synchronized
    fun addSampleToProfile(id: String, embedding: FloatArray, pitchHz: Float) {
        val profiles = loadProfiles().map { p ->
            if (p.id != id) p else {
                val keptSame = p.embeddings.filter { it.size == embedding.size }
                val keptOther = p.embeddings.filter { it.size != embedding.size }
                val maxCap = if (p.isOwner) MAX_OWNER_CENTROIDS else MAX_CENTROIDS_PER_PROFILE
                val merged = keptOther + (keptSame + listOf(embedding.copyOf())).takeLast(maxCap)
                p.copy(
                    embeddings = merged,
                    pitchHz = when { p.pitchHz > 40f && pitchHz > 40f -> (p.pitchHz + pitchHz) * 0.5f; pitchHz > 40f -> pitchHz; else -> p.pitchHz },
                    sampleCount = p.sampleCount + 1,
                    lastHeardMs = System.currentTimeMillis()
                )
            }
        }
        saveProfiles(profiles)
    }

    @Synchronized
    fun setOwner(id: String, ownerName: String? = null) {
        val cleanOwnerName = ownerName?.trim()?.takeIf {
            it.isNotBlank() && !it.equals("quý khách", ignoreCase = true)
        }
        val profiles = loadProfiles().map { p ->
            if (p.id == id) {
                val finalName = cleanOwnerName ?: p.name
                p.copy(
                    name = finalName,
                    isOwner = true,
                    isNamed = true,
                    allowReply = true
                )
            } else {
                // Nếu hồ sơ cũ trùng tên chủ xe mới thì saveProfiles() sẽ tự động gộp vào cùng 1 người!
                p.copy(isOwner = false)
            }
        }
        saveProfiles(profiles)
    }

    @Synchronized
    fun syncOwnerProfileName(newOwnerName: String) {
        val clean = newOwnerName.trim()
        if (clean.isBlank() || clean.equals("quý khách", ignoreCase = true)) return
        val profiles = loadProfiles().toMutableList()
        val ownerIdx = profiles.indexOfFirst { it.isOwner }
        if (ownerIdx < 0) return
        profiles[ownerIdx] = profiles[ownerIdx].copy(name = clean, isNamed = true, allowReply = true)
        saveProfiles(profiles)
    }

    @Synchronized
    fun mergeProfiles(sourceId: String, targetId: String): VoiceProfile? {
        if (sourceId == targetId) return loadProfiles().firstOrNull { it.id == targetId }
        val profiles = loadProfiles().toMutableList()
        val srcIdx = profiles.indexOfFirst { it.id == sourceId }
        val tgtIdx = profiles.indexOfFirst { it.id == targetId }
        if (srcIdx < 0 || tgtIdx < 0) return null
        val src = profiles[srcIdx]
        val target = profiles[tgtIdx]
        val merged = mergeTwoProfiles(target, src)
        profiles[tgtIdx] = merged
        if (src.audioClipPath.isNotBlank() && src.audioClipPath != merged.audioClipPath) {
            runCatching { File(src.audioClipPath).delete() }
        }
        profiles.removeAt(srcIdx)
        saveProfiles(profiles)
        return loadProfiles().firstOrNull { it.id == merged.id }
    }

    private fun mergeTwoProfiles(target: VoiceProfile, src: VoiceProfile): VoiceProfile {
        val mergedIsOwner = target.isOwner || src.isOwner
        val maxCap = if (mergedIsOwner) MAX_OWNER_CENTROIDS else MAX_CENTROIDS_PER_PROFILE
        val byDim = LinkedHashMap<Int, MutableList<FloatArray>>()
        for (v in target.embeddings) byDim.getOrPut(v.size) { mutableListOf() }.add(v)
        for (v in src.embeddings) byDim.getOrPut(v.size) { mutableListOf() }.add(v)
        val mergedEmbeddings = byDim.values.flatMap { it.takeLast(maxCap) }
        val mergedPitch = when {
            target.pitchHz > 40f && src.pitchHz > 40f -> (target.pitchHz + src.pitchHz) * 0.5f
            target.pitchHz > 40f -> target.pitchHz
            src.pitchHz > 40f -> src.pitchHz
            else -> target.pitchHz
        }
        val mergedTranscript = listOf(target.sampleTranscript, src.sampleTranscript)
            .filter { it.isNotBlank() }
            .joinToString(" • ")
            .takeLast(420)
            .trimStart('•', ' ')
        val bestClip = target.audioClipPath.takeIf { it.isNotBlank() && File(it).exists() }
            ?: src.audioClipPath.takeIf { it.isNotBlank() && File(it).exists() }
            ?: target.audioClipPath
        return target.copy(
            isNamed = target.isNamed || src.isNamed,
            isOwner = mergedIsOwner,
            allowReply = target.allowReply || src.allowReply,
            embeddings = mergedEmbeddings,
            pitchHz = mergedPitch,
            sampleCount = target.sampleCount + src.sampleCount,
            lastHeardMs = maxOf(target.lastHeardMs, src.lastHeardMs),
            sampleTranscript = mergedTranscript,
            audioClipPath = bestClip
        )
    }

    private fun consolidateSamePersonProfiles(input: List<VoiceProfile>): List<VoiceProfile> {
        val result = mutableListOf<VoiceProfile>()
        for (p in input) {
            if (!p.isNamed || p.name.isBlank() || p.name.startsWith("Giọng nói #", ignoreCase = true)) {
                result.add(p)
                continue
            }
            val existingIdx = result.indexOfFirst {
                it.isNamed && it.name.trim().equals(p.name.trim(), ignoreCase = true)
            }
            if (existingIdx >= 0) {
                val base = result[existingIdx]
                // Ưu tiên giữ tên/ID của hồ sơ Chủ xe nếu một trong hai là Chủ xe
                val (primary, secondary) = if (p.isOwner && !base.isOwner) p to base else base to p
                val merged = mergeTwoProfiles(primary, secondary)
                if (secondary.audioClipPath.isNotBlank() && secondary.audioClipPath != merged.audioClipPath) {
                    runCatching { File(secondary.audioClipPath).delete() }
                }
                result[existingIdx] = merged
            } else {
                result.add(p)
            }
        }
        return result
    }

    @Synchronized
    fun renameProfile(id: String, newName: String) {
        val clean = newName.trim()
        if (clean.isBlank()) return
        val profiles = loadProfiles().toMutableList()
        val srcIdx = profiles.indexOfFirst { it.id == id }
        if (srcIdx < 0) return
        val src = profiles[srcIdx]
        val existingIdx = profiles.indexOfFirst { it.id != id && it.name.equals(clean, ignoreCase = true) }
        if (existingIdx >= 0) {
            // Nếu đặt trùng tên với hồ sơ đã có (VD: nhận ra "Giọng nói #2" chính là giọng Chủ xe) -> GỘP mẫu giọng thay vì tạo 2 hồ sơ trùng tên tranh chấp nhau!
            val target = profiles[existingIdx]
            val mergedIsOwner = target.isOwner || src.isOwner
            val maxCap = if (mergedIsOwner) MAX_OWNER_CENTROIDS else MAX_CENTROIDS_PER_PROFILE
            val byDim = LinkedHashMap<Int, MutableList<FloatArray>>()
            for (v in target.embeddings) byDim.getOrPut(v.size) { mutableListOf() }.add(v)
            for (v in src.embeddings) byDim.getOrPut(v.size) { mutableListOf() }.add(v)
            val mergedEmbeddings = byDim.values.flatMap { it.takeLast(maxCap) }
            val mergedTranscript = listOf(target.sampleTranscript, src.sampleTranscript)
                .filter { it.isNotBlank() }
                .joinToString(" • ")
                .takeLast(420)
                .trimStart('•', ' ')
            profiles[existingIdx] = target.copy(
                name = clean,
                isNamed = true,
                isOwner = mergedIsOwner,
                allowReply = true,
                embeddings = mergedEmbeddings,
                pitchHz = (target.pitchHz + src.pitchHz) * 0.5f,
                sampleCount = target.sampleCount + src.sampleCount,
                lastHeardMs = maxOf(target.lastHeardMs, src.lastHeardMs),
                sampleTranscript = mergedTranscript
            )
            if (src.audioClipPath.isNotBlank() && src.audioClipPath != target.audioClipPath) {
                runCatching { File(src.audioClipPath).delete() }
            }
            profiles.removeAt(srcIdx)
        } else {
            profiles[srcIdx] = src.copy(name = clean, isNamed = true, allowReply = true)
        }
        saveProfiles(profiles)
    }

    @Synchronized
    fun setAllowReply(id: String, allow: Boolean) {
        val profiles = loadProfiles().map {
            if (it.id == id) it.copy(allowReply = allow) else it
        }
        saveProfiles(profiles)
    }

    @Synchronized
    fun updateProfileSampleMedia(id: String, transcript: String?, pcm: ShortArray?) {
        val cleanText = transcript?.trim()?.replace(REGEX_MULTI_SPACE, " ").orEmpty()
        val profiles = loadProfiles().toMutableList()
        val idx = profiles.indexOfFirst { it.id == id }
        if (idx < 0) return
        val old = profiles[idx]

        // Nối đoạn thoại chữ dài (tối đa 420 ký tự) gồm nhiều câu nói gần nhất để Chủ xe đọc là nhận ra ngay
        val mergedTranscript = if (cleanText.length >= 4) {
            val existingParts = old.sampleTranscript.split(" • ").map { it.trim() }.filter { it.isNotBlank() }
            if (existingParts.any { it.equals(cleanText, ignoreCase = true) }) {
                old.sampleTranscript
            } else {
                val combined = (existingParts + cleanText).takeLast(5).joinToString(" • ")
                if (combined.length > 420) combined.takeLast(420).trimStart('•', ' ') else combined
            }
        } else {
            old.sampleTranscript
        }

        // Lưu đoạn ghi âm ngắn WAV (ưu tiên giữ bản rõ/dài hơn hoặc tạo mới nếu chưa có)
        var clipPath = old.audioClipPath
        if (pcm != null && pcm.size >= SpeakerVoiceprintEngine.SAMPLE_RATE / 2) {
            val targetFile = File(clipDir, "voice_${old.id}.wav")
            val oldDur = if (targetFile.exists()) SpeakerVoiceprintEngine.getPreviewDurationSec(targetFile) else 0f
            val newDur = pcm.size.toFloat() / SpeakerVoiceprintEngine.SAMPLE_RATE.toFloat()
            if (!targetFile.exists() || (oldDur < 2.2f && newDur > oldDur + 0.4f) || (!old.isNamed && newDur >= 1.5f)) {
                if (SpeakerVoiceprintEngine.savePreviewWav(targetFile, pcm)) {
                    clipPath = targetFile.absolutePath
                }
            }
        }

        profiles[idx] = old.copy(
            sampleTranscript = mergedTranscript,
            audioClipPath = clipPath,
            lastHeardMs = System.currentTimeMillis()
        )
        saveProfiles(profiles)
    }

    /**
     * Lưu giọng lạ chưa đặt tên vào kho kèm đoạn thoại dài + file ghi âm ngắn để Chủ xe có thể vào Cài đặt
     * nghe lại & đọc thoại rồi xác nhận đặt tên sau.
     */
    @Synchronized
    fun recordPendingUnnamedVoice(
        embedding: FloatArray,
        pitchHz: Float,
        transcript: String,
        pcm: ShortArray?
    ): VoiceProfile? {
        if (embedding.size < 16 || embedding.all { it == 0f }) return null
        val profiles = loadProfiles().toMutableList()
        val now = System.currentTimeMillis()
        val isNeural = embedding.size >= NEURAL_DIM_MIN
        val unnamedMatchThresh = if (isNeural) 0.50f else 0.72f

        // Nếu giọng lạ này khớp với 1 hồ sơ chưa đặt tên đã lưu trước đó -> gộp thêm thoại & mẫu thay vì tạo trùng
        var bestIdx = -1
        var bestScore = -1f
        for (i in profiles.indices) {
            val p = profiles[i]
            if (p.isNamed) continue
            val sameDim = p.embeddings.filter { it.size == embedding.size }
            for (v in sameDim) {
                val s = computeSimilarity(embedding, pitchHz, v, p.pitchHz)
                if (s > bestScore) {
                    bestScore = s
                    bestIdx = i
                }
            }
        }

        val targetId: String
        if (bestIdx >= 0 && bestScore >= unnamedMatchThresh) {
            val old = profiles[bestIdx]
            val mergedVecs = (old.embeddings.filter { it.size == embedding.size } + listOf(embedding.copyOf())).takeLast(MAX_CENTROIDS_PER_PROFILE)
            profiles[bestIdx] = old.copy(
                embeddings = mergedVecs,
                pitchHz = (old.pitchHz + pitchHz) * 0.5f,
                sampleCount = old.sampleCount + 1,
                lastHeardMs = now
            )
            targetId = old.id
            saveProfiles(profiles)
        } else {
            if (profiles.size >= MAX_PROFILES) {
                val dropIdx = profiles.indexOfFirst { !it.isNamed && !it.isOwner }
                if (dropIdx >= 0) {
                    val dropped = profiles.removeAt(dropIdx)
                    if (dropped.audioClipPath.isNotBlank()) runCatching { File(dropped.audioClipPath).delete() }
                } else {
                    return null
                }
            }
            val nextNum = computeNextAutoNumber(profiles)
            val created = VoiceProfile(
                id = UUID.randomUUID().toString(),
                name = "Giọng nói #$nextNum",
                isNamed = false,
                isOwner = false,
                allowReply = true,
                embeddings = listOf(embedding.copyOf()),
                pitchHz = pitchHz,
                sampleCount = 1,
                lastHeardMs = now
            )
            profiles.add(created)
            targetId = created.id
            saveProfiles(profiles)
        }
        updateProfileSampleMedia(targetId, transcript, pcm)
        return loadProfiles().firstOrNull { it.id == targetId }
    }

    @Synchronized
    fun deleteProfile(id: String) {
        val all = loadProfiles()
        all.firstOrNull { it.id == id }?.audioClipPath?.takeIf { it.isNotBlank() }?.let { path ->
            runCatching { File(path).delete() }
        }
        val profiles = all.filterNot { it.id == id }
        saveProfiles(profiles)
    }

    private fun computeNextAutoNumber(profiles: List<VoiceProfile>): Int {
        var maxN = 0
        for (p in profiles) {
            val m = REGEX_VOICE_INDEX.find(p.name)
            val n = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (n > maxN) maxN = n
        }
        return maxN + 1
    }

    private fun saveProfiles(profiles: List<VoiceProfile>) {
        val consolidated = consolidateSamePersonProfiles(profiles)
        val arr = JSONArray()
        for (p in consolidated) {
            val multiArr = JSONArray()
            for (vec in p.embeddings) {
                val vecArr = JSONArray()
                for (v in vec) vecArr.put(v.toDouble())
                multiArr.put(vecArr)
            }
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("isNamed", p.isNamed)
                    put("isOwner", p.isOwner)
                    put("allowReply", p.allowReply)
                    put("embeddings", multiArr)
                    put("pitchHz", p.pitchHz.toDouble())
                    put("sampleCount", p.sampleCount)
                    put("lastHeardMs", p.lastHeardMs)
                    put("sampleTranscript", p.sampleTranscript)
                    put("audioClipPath", p.audioClipPath)
                }
            )
        }
        val serialized = arr.toString()
        dbHelper.putKv(KV_KEY_PROFILES, serialized)
        prefs.edit().putString(KEY_PROFILES, serialized).apply()
    }

    companion object {
        private val REGEX_MULTI_SPACE = Regex("""\s+""")
        private val REGEX_VOICE_INDEX = Regex("""Giọng nói #(\d+)""")
        private const val PREFS_NAME = "fadil_speaker_voiceprints_v1"
        private const val KEY_PROFILES = "voice_profiles_json"
        private const val KV_KEY_PROFILES = "speaker_voiceprints_v1"
        const val EMBEDDING_DIM = 24
        const val NEURAL_DIM_MIN = 128
        private const val MAX_PROFILES = 12
        private const val MAX_CENTROIDS_PER_PROFILE = 12
        private const val MAX_OWNER_CENTROIDS = 24

        // Ngưỡng chuẩn cho 3D-Speaker CAM++ 192 chiều (Cosine similarity — tối ưu cho khoang xe có ồn gió/nhạc)
        private const val NEURAL_MATCH_THRESHOLD = 0.55f
        private const val NEURAL_OWNER_MATCH_THRESHOLD = 0.43f
        private const val NEURAL_ADAPT_THRESHOLD = 0.68f
        private const val NEURAL_DIVERSITY_MIN = 0.45f
        private const val NEURAL_DIVERSITY_MAX = 0.82f
        private const val NEURAL_AUTO_ENROLL_MAX = 0.42f
        private const val NEURAL_MIN_MARGIN = 0.05f

        // Ngưỡng dự phòng cho DSP 24 chiều khi chưa có mạng tải ONNX
        private const val DSP_MATCH_THRESHOLD = 0.75f
        private const val DSP_OWNER_MATCH_THRESHOLD = 0.64f
        private const val DSP_ADAPT_THRESHOLD = 0.83f
        private const val DSP_DIVERSITY_MIN = 0.66f
        private const val DSP_DIVERSITY_MAX = 0.89f
        private const val DSP_AUTO_ENROLL_MAX = 0.68f
        private const val DSP_MIN_MARGIN = 0.04f

        fun computeSimilarity(embA: FloatArray, pitchA: Float, embB: FloatArray, pitchB: Float): Float {
            if (embA.size != embB.size || embA.isEmpty()) return 0f
            var dot = 0.0
            for (i in embA.indices) {
                dot += embA[i].toDouble() * embB[i].toDouble()
            }
            val cosSim = dot.toFloat().coerceIn(0f, 1f)
            if (embA.size >= NEURAL_DIM_MIN) {
                return cosSim
            }
            val pitchDiff = abs(pitchA - pitchB).toDouble()
            val pitchSim = exp(-pitchDiff / 65.0).toFloat()
            return (0.72f * cosSim + 0.28f * pitchSim).coerceIn(0f, 1f)
        }

        fun normalizeL2(v: FloatArray) {
            var sumSq = 0.0
            for (x in v) sumSq += x.toDouble() * x.toDouble()
            val norm = kotlin.math.sqrt(sumSq).toFloat()
            if (norm > 1e-6f) {
                for (i in v.indices) v[i] /= norm
            }
        }
    }
}
