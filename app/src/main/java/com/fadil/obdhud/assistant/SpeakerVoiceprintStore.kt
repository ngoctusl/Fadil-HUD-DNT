package com.fadil.obdhud.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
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
        val lastHeardMs: Long
    ) {
        val primaryEmbedding: FloatArray get() = embeddings.first()
        val isNeural: Boolean get() = embeddings.any { it.size >= NEURAL_DIM_MIN }
    }

    data class MatchResult(
        val profile: VoiceProfile?,
        val score: Float,
        val newlyAutoEnrolled: Boolean,
        val ownerScore: Float = 0f
    )

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun loadProfiles(): List<VoiceProfile> {
        val raw = prefs.getString(KEY_PROFILES, "[]") ?: "[]"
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
                    name = obj.optString("name", "Giọng nói"),
                    isNamed = obj.optBoolean("isNamed", false),
                    isOwner = obj.optBoolean("isOwner", false),
                    allowReply = obj.optBoolean("allowReply", true),
                    embeddings = embList,
                    pitchHz = obj.optDouble("pitchHz", 150.0).toFloat(),
                    sampleCount = obj.optInt("sampleCount", embList.size),
                    lastHeardMs = obj.optLong("lastHeardMs", 0L)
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
        autoLearnNewVoices: Boolean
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
        var secondBestScore = -1f
        var ownerBestScore = 0f
        var comparableCount = 0

        for (i in profiles.indices) {
            val p = profiles[i]
            val sameDimVecs = p.embeddings.filter { it.size == embedding.size }
            if (sameDimVecs.isEmpty()) continue
            comparableCount++
            var maxForProfile = -1f
            for (v in sameDimVecs) {
                val s = computeSimilarity(embedding, pitchHz, v, p.pitchHz)
                if (s > maxForProfile) maxForProfile = s
            }
            if (p.isOwner && maxForProfile > ownerBestScore) {
                ownerBestScore = maxForProfile
            }
            if (maxForProfile > bestScore) {
                secondBestScore = bestScore
                bestScore = maxForProfile
                bestIdx = i
            } else if (maxForProfile > secondBestScore) {
                secondBestScore = maxForProfile
            }
        }

        val bestIsOwner = bestIdx >= 0 && profiles[bestIdx].isOwner
        val effectiveThreshold = if (bestIsOwner) ownerMatchThreshold else matchThreshold
        val marginOk = comparableCount < 2 || (bestScore - secondBestScore) >= (if (bestIsOwner) minMargin * 0.65f else minMargin)

        if (bestIdx >= 0 && bestScore >= effectiveThreshold && marginOk) {
            val matched = profiles[bestIdx]
            val maxCentroids = if (matched.isOwner) MAX_OWNER_CENTROIDS else MAX_CENTROIDS_PER_PROFILE
            val sameDimCount = matched.embeddings.count { it.size == embedding.size }
            val shouldAppendDiverse = matched.isOwner &&
                sameDimCount < maxCentroids &&
                bestScore in diversityMin..diversityMax

            val updated = when {
                shouldAppendDiverse -> {
                    // Tự động bổ sung mẫu sắc thái giọng mới cho Chủ xe (nói to/nhỏ/hát/cười) tới tối đa 16 mẫu
                    val kept = matched.embeddings.filter { it.size == embedding.size }
                    val merged = (kept + listOf(embedding.copyOf())).takeLast(maxCentroids)
                    matched.copy(
                        embeddings = merged,
                        pitchHz = matched.pitchHz * 0.90f + pitchHz * 0.10f,
                        sampleCount = matched.sampleCount + 1,
                        lastHeardMs = now
                    )
                }
                bestScore >= adaptThreshold -> {
                    val alpha = 0.12f
                    val updatedVecs = matched.embeddings.mapIndexed { idx, v ->
                        if (idx == 0 && v.size == embedding.size) {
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
            profiles[bestIdx] = updated
            saveProfiles(profiles)
            return MatchResult(updated, bestScore, newlyAutoEnrolled = false, ownerScore = ownerBestScore)
        }

        if (autoLearnNewVoices && bestScore < autoEnrollMax && profiles.size < MAX_PROFILES) {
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
        val cleanName = name.trim().ifBlank { "Quý khách" }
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
            val incomingDim = cleanVecs.firstOrNull()?.size ?: EMBEDDING_DIM
            val keptOld = old.embeddings.filter { it.size == incomingDim }
            val maxCap = if (shouldBeOwner || old.isOwner) MAX_OWNER_CENTROIDS else MAX_CENTROIDS_PER_PROFILE
            val merged = (keptOld + cleanVecs).takeLast(maxCap)
            old.copy(
                name = cleanName,
                isNamed = true,
                isOwner = shouldBeOwner || old.isOwner,
                allowReply = true,
                embeddings = merged,
                pitchHz = (old.pitchHz + pitchHz) * 0.5f,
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
            VoiceProfile(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                isNamed = true,
                isOwner = shouldBeOwner,
                allowReply = true,
                embeddings = cleanVecs.takeLast(if (shouldBeOwner) MAX_OWNER_CENTROIDS else MAX_CENTROIDS_PER_PROFILE),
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
                val kept = p.embeddings.filter { it.size == embedding.size }
                val maxCap = if (p.isOwner) MAX_OWNER_CENTROIDS else MAX_CENTROIDS_PER_PROFILE
                val merged = (kept + listOf(embedding.copyOf())).takeLast(maxCap)
                p.copy(
                    embeddings = merged,
                    pitchHz = (p.pitchHz + pitchHz) * 0.5f,
                    sampleCount = p.sampleCount + 1,
                    lastHeardMs = System.currentTimeMillis()
                )
            }
        }
        saveProfiles(profiles)
    }

    @Synchronized
    fun setOwner(id: String) {
        val profiles = loadProfiles().map { p ->
            if (p.id == id) p.copy(isOwner = true, isNamed = true, allowReply = true)
            else p.copy(isOwner = false)
        }
        saveProfiles(profiles)
    }

    @Synchronized
    fun renameProfile(id: String, newName: String) {
        val clean = newName.trim()
        if (clean.isBlank()) return
        val profiles = loadProfiles().map {
            if (it.id == id) it.copy(name = clean, isNamed = true, allowReply = true) else it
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
    fun deleteProfile(id: String) {
        val profiles = loadProfiles().filterNot { it.id == id }
        saveProfiles(profiles)
    }

    private fun computeNextAutoNumber(profiles: List<VoiceProfile>): Int {
        var maxN = 0
        for (p in profiles) {
            val m = Regex("""Giọng nói #(\d+)""").find(p.name)
            val n = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (n > maxN) maxN = n
        }
        return maxN + 1
    }

    private fun saveProfiles(profiles: List<VoiceProfile>) {
        val arr = JSONArray()
        for (p in profiles) {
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
                }
            )
        }
        prefs.edit().putString(KEY_PROFILES, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "fadil_speaker_voiceprints_v1"
        private const val KEY_PROFILES = "voice_profiles_json"
        const val EMBEDDING_DIM = 24
        const val NEURAL_DIM_MIN = 128
        private const val MAX_PROFILES = 12
        private const val MAX_CENTROIDS_PER_PROFILE = 8
        private const val MAX_OWNER_CENTROIDS = 16

        // Ngưỡng chuẩn cho 3D-Speaker CAM++ 192 chiều (Cosine similarity)
        private const val NEURAL_MATCH_THRESHOLD = 0.56f
        private const val NEURAL_OWNER_MATCH_THRESHOLD = 0.49f
        private const val NEURAL_ADAPT_THRESHOLD = 0.72f
        private const val NEURAL_DIVERSITY_MIN = 0.54f
        private const val NEURAL_DIVERSITY_MAX = 0.82f
        private const val NEURAL_AUTO_ENROLL_MAX = 0.46f
        private const val NEURAL_MIN_MARGIN = 0.05f

        // Ngưỡng dự phòng cho DSP 24 chiều khi chưa có mạng tải ONNX
        private const val DSP_MATCH_THRESHOLD = 0.76f
        private const val DSP_OWNER_MATCH_THRESHOLD = 0.69f
        private const val DSP_ADAPT_THRESHOLD = 0.85f
        private const val DSP_DIVERSITY_MIN = 0.73f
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
