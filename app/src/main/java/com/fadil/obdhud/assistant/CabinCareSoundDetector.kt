package com.fadil.obdhud.assistant

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/**
 * Bộ phân tích âm thanh sinh lý & cảm xúc trong cabin xe 100% OFFLINE (DSP nhẹ, 0 phân bổ bộ nhớ trong vòng lặp):
 * - Nhận khung PCM 16kHz trực tiếp từ AlwaysOnVoiceWatcher (hoặc mic dự phòng của AmbientCompanionEngine),
 *   không mở thêm AudioRecord nên không tranh chấp micro trên đầu Android OXPRO/FYT.
 * - Phát hiện 8 nhóm tín hiệu để trợ lý chủ động thể hiện sự quan tâm, hỏi thăm tinh tế đúng lúc:
 *   1. COUGH        : Tiếng ho lẻ (1-2 tiếng rõ nét).
 *   2. COUGH_BOUT   : Ho kéo dài thành cơn (>=3 tiếng trong 6 giây) -> hỏi thăm kỹ hơn, gợi ý hiệu thuốc.
 *   3. SNEEZE       : Tiếng hắt xì hơi (xung nổ gắt 110-560ms, bùng nổ tần số cao >2500Hz + ZCR cao).
 *   4. CRYING       : Tiếng khóc / em bé quấy (dải trung-cao 600-2200Hz kéo dài theo nhịp >=1.5s trong 5s).
 *   5. SIGH_OR_YAWN : Tiếng ngáp dài / thở dài mệt mỏi (âm hơi êm kéo dài 700-2600ms, crest thấp).
 *   6. SNORE        : Tiếng ngáy đều nhịp của người ngủ trên xe (2+ nhịp trầm-trung êm 800-2400ms cách nhau 2.5-6.5s).
 *   7. HICCUP       : Tiếng nấc cụt đều nhịp (3+ xung cực ngắn 45-150ms cách nhau 1.2-4.8s).
 *   8. LAUGHTER     : Tiếng cười giòn vui vẻ (chuỗi >=4 nhịp ngắn liên tiếp cách nhau 100-420ms ở dải trung).
 * - Lọc triệt để tiếng đóng cửa, ổ gà, ù lốp (lowRatio > 0.58 ở 180Hz) và tạm dừng khi nhạc/TTS/cuộc gọi đang phát.
 */
class CabinCareSoundDetector(
    private val sampleRate: Int = 16000
) {
    enum class CareSoundType {
        COUGH,
        COUGH_BOUT,
        SNEEZE,
        CRYING,
        SIGH_OR_YAWN,
        SNORE,
        HICCUP,
        LAUGHTER
    }

    data class DetectionEvent(
        val type: CareSoundType,
        val detectedAtMs: Long,
        val confidence: Float
    )

    // Hệ số Goertzel tính sẵn cho 4 băng tần đại diện (0 allocation khi chạy):
    // 180Hz (ù lốp/đóng cửa/ngáy trầm), 650Hz (trung trầm/ho/ngáp/ngáy), 1400Hz (trung cao/khóc/cười), 3400Hz (hắt xì)
    private val coeffLow = 2.0 * cos(2.0 * PI * 180.0 / sampleRate)
    private val coeffMidLow = 2.0 * cos(2.0 * PI * 650.0 / sampleRate)
    private val coeffMidHigh = 2.0 * cos(2.0 * PI * 1400.0 / sampleRate)
    private val coeffHigh = 2.0 * cos(2.0 * PI * 3400.0 / sampleRate)

    // Trạng thái theo dõi cụm âm thanh (burst/segment) đang diễn ra
    private var inEvent = false
    private var eventStartMs = 0L
    private var lastActiveMs = 0L
    private var eventFrameCount = 0
    private var eventPeakRms = 0f
    private var eventPeakSample = 0f
    private var eventInitialRms = 0f
    private var sumRms = 0f
    private var sumZcr = 0f
    private var sumLowRatio = 0f
    private var sumMidLowRatio = 0f
    private var sumMidHighRatio = 0f
    private var sumHighRatio = 0f

    // Theo dõi các chuỗi nhiều nhịp
    private var lastCoughPulseMs = 0L
    private var coughWindowStartMs = 0L
    private var coughPulseCount = 0

    private var cryWindowStartMs = 0L
    private var cryVoicedMs = 0L
    private var cryPulseCount = 0

    private var laughWindowStartMs = 0L
    private var lastLaughPulseMs = 0L
    private var laughPulseCount = 0

    private var lastSnoreEndMs = 0L
    private var snoreCycleCount = 0

    private var lastHiccupMs = 0L
    private var hiccupCount = 0

    // Nền ồn nội bộ nếu caller không truyền noiseFloor hợp lệ
    private var internalNoiseFloor = 140f

    // Chống lặp tức thì cấp detector
    private val lastEmitMs = HashMap<CareSoundType, Long>()

    fun reset() {
        clearCurrentSegment()
        lastCoughPulseMs = 0L
        coughWindowStartMs = 0L
        coughPulseCount = 0
        cryWindowStartMs = 0L
        cryVoicedMs = 0L
        cryPulseCount = 0
        laughWindowStartMs = 0L
        lastLaughPulseMs = 0L
        laughPulseCount = 0
        lastSnoreEndMs = 0L
        snoreCycleCount = 0
        lastHiccupMs = 0L
        hiccupCount = 0
    }

    private fun clearCurrentSegment() {
        inEvent = false
        eventStartMs = 0L
        lastActiveMs = 0L
        eventFrameCount = 0
        eventPeakRms = 0f
        eventPeakSample = 0f
        eventInitialRms = 0f
        sumRms = 0f
        sumZcr = 0f
        sumLowRatio = 0f
        sumMidLowRatio = 0f
        sumMidHighRatio = 0f
        sumHighRatio = 0f
    }

    /**
     * Nạp 1 khung PCM 16kHz (thường 512 mẫu = 32ms). Trả về DetectionEvent nếu nhận diện chắc chắn.
     */
    fun processFrame(
        pcm: ShortArray,
        len: Int,
        rms: Float,
        externalNoiseFloor: Float,
        nowMs: Long = System.currentTimeMillis()
    ): DetectionEvent? {
        if (len < 128) return null

        val floor = if (externalNoiseFloor > 25f) {
            internalNoiseFloor = internalNoiseFloor * 0.85f + externalNoiseFloor * 0.15f
            maxOf(externalNoiseFloor, 75f)
        } else {
            if (!inEvent && rms > 10f) {
                internalNoiseFloor = (internalNoiseFloor * 0.96f + rms * 0.04f).coerceIn(75f, 1800f)
            }
            internalNoiseFloor
        }

        val frameDurationMs = (len * 1000L) / sampleRate.coerceAtLeast(8000)
        val activeThreshold = maxOf(floor * 2.15f, 220f)
        val isActive = rms >= activeThreshold

        if (!isActive) {
            if (inEvent && (nowMs - lastActiveMs) >= 110L) {
                val result = evaluateFinishedSegment(floor, nowMs)
                clearCurrentSegment()
                return result
            }
            // Dọn các cửa sổ quá hạn
            if (cryWindowStartMs > 0L && nowMs - cryWindowStartMs > 5_200L) {
                cryWindowStartMs = 0L
                cryVoicedMs = 0L
                cryPulseCount = 0
            }
            if (laughWindowStartMs > 0L && nowMs - laughWindowStartMs > 2_800L) {
                laughWindowStartMs = 0L
                laughPulseCount = 0
            }
            if (coughWindowStartMs > 0L && nowMs - coughWindowStartMs > 6_500L) {
                coughWindowStartMs = 0L
                coughPulseCount = 0
            }
            if (lastSnoreEndMs > 0L && nowMs - lastSnoreEndMs > 7_000L) {
                lastSnoreEndMs = 0L
                snoreCycleCount = 0
            }
            if (lastHiccupMs > 0L && nowMs - lastHiccupMs > 5_500L) {
                lastHiccupMs = 0L
                hiccupCount = 0
            }
            return null
        }

        // Tính đặc trưng âm học siêu nhẹ trên khung đang hoạt động
        var peakAbs = 0
        var zeroCrossings = 0
        var prevSign = pcm[0] >= 0

        var s1Low = 0.0; var s2Low = 0.0
        var s1ML = 0.0; var s2ML = 0.0
        var s1MH = 0.0; var s2MH = 0.0
        var s1Hi = 0.0; var s2Hi = 0.0

        val n = len.coerceAtMost(pcm.size)
        for (i in 0 until n) {
            val v = pcm[i].toInt()
            val av = abs(v)
            if (av > peakAbs) peakAbs = av
            val sign = v >= 0
            if (sign != prevSign) {
                zeroCrossings++
                prevSign = sign
            }
            val x = v / 32768.0
            val s0Low = x + coeffLow * s1Low - s2Low; s2Low = s1Low; s1Low = s0Low
            val s0ML = x + coeffMidLow * s1ML - s2ML; s2ML = s1ML; s1ML = s0ML
            val s0MH = x + coeffMidHigh * s1MH - s2MH; s2MH = s1MH; s1MH = s0MH
            val s0Hi = x + coeffHigh * s1Hi - s2Hi; s2Hi = s1Hi; s1Hi = s0Hi
        }

        val pLow = (s1Low * s1Low + s2Low * s2Low - coeffLow * s1Low * s2Low).coerceAtLeast(0.0)
        val pML = (s1ML * s1ML + s2ML * s2ML - coeffMidLow * s1ML * s2ML).coerceAtLeast(0.0)
        val pMH = (s1MH * s1MH + s2MH * s2MH - coeffMidHigh * s1MH * s2MH).coerceAtLeast(0.0)
        val pHi = (s1Hi * s1Hi + s2Hi * s2Hi - coeffHigh * s1Hi * s2Hi).coerceAtLeast(0.0)
        val pTot = pLow + pML + pMH + pHi + 1e-9

        val lowRatio = (pLow / pTot).toFloat()
        val midLowRatio = (pML / pTot).toFloat()
        val midHighRatio = (pMH / pTot).toFloat()
        val highRatio = (pHi / pTot).toFloat()
        val zcr = zeroCrossings.toFloat() / n.toFloat()

        // Lọc bỏ ngay khung tiếng trầm thuần (đóng cửa, qua gờ giảm tốc, bass)
        if (!inEvent && lowRatio > 0.68f && highRatio < 0.08f) {
            return null
        }

        if (!inEvent) {
            inEvent = true
            eventStartMs = nowMs
            eventInitialRms = rms
            eventPeakRms = rms
            eventPeakSample = peakAbs.toFloat()
        }
        lastActiveMs = nowMs
        eventFrameCount++
        if (rms > eventPeakRms) eventPeakRms = rms
        if (peakAbs.toFloat() > eventPeakSample) eventPeakSample = peakAbs.toFloat()
        sumRms += rms
        sumZcr += zcr
        sumLowRatio += lowRatio
        sumMidLowRatio += midLowRatio
        sumMidHighRatio += midHighRatio
        sumHighRatio += highRatio

        // Kiểm tra tiếng khóc kéo dài ngay trong lúc đang diễn ra (không chờ dứt hẳn)
        if (midHighRatio >= 0.44f && lowRatio <= 0.28f && zcr in 0.07f..0.30f && rms >= floor * 2.4f) {
            if (cryWindowStartMs == 0L || nowMs - cryWindowStartMs > 5_200L) {
                cryWindowStartMs = nowMs
                cryVoicedMs = 0L
                cryPulseCount = 1
            }
            cryVoicedMs += frameDurationMs
            if (cryVoicedMs >= 1_650L && cryPulseCount >= 2) {
                cryWindowStartMs = 0L
                cryVoicedMs = 0L
                cryPulseCount = 0
                clearCurrentSegment()
                return emitIfNotCooling(CareSoundType.CRYING, nowMs, 0.85f, 180_000L)
            }
        }

        // Nếu sự kiện kéo dài quá 3.2 giây (thường là nói chuyện liên tục) -> cắt để không phân loại nhầm
        if (nowMs - eventStartMs > 3_200L) {
            clearCurrentSegment()
        }
        return null
    }

    private fun evaluateFinishedSegment(floor: Float, nowMs: Long): DetectionEvent? {
        if (eventFrameCount < 2) return null
        val durationMs = (lastActiveMs - eventStartMs).coerceAtLeast(32L)
        val avgRms = sumRms / eventFrameCount
        val avgZcr = sumZcr / eventFrameCount
        val avgLow = sumLowRatio / eventFrameCount
        val avgMidLow = sumMidLowRatio / eventFrameCount
        val avgMidHigh = sumMidHighRatio / eventFrameCount
        val avgHigh = sumHighRatio / eventFrameCount
        val snr = eventPeakRms / floor.coerceAtLeast(75f)
        val crest = eventPeakSample / avgRms.coerceAtLeast(1f)
        val attackRatio = eventPeakRms / eventInitialRms.coerceAtLeast(floor)

        // Loại bỏ va đập cơ khí / đóng cửa / xóc ổ gà (dải trầm chiếm ưu thế tuyệt đối & ngắn)
        if (avgLow > 0.58f && avgHigh < 0.12f && durationMs < 650L) return null

        // 1) TIẾNG HẮT XÌ (SNEEZE): xung bùng nổ cực gắt, dải cao >2500Hz + ZCR cao
        if (durationMs in 110L..560L &&
            snr >= 4.2f &&
            crest >= 3.3f &&
            avgHigh >= 0.40f &&
            avgZcr >= 0.22f
        ) {
            return emitIfNotCooling(CareSoundType.SNEEZE, nowMs, 0.88f, 150_000L)
        }

        // 2) TIẾNG NẤC CỤT (HICCUP): 3+ xung siêu gọn 45-155ms, crest cao, cách đều 1.2s..4.8s
        if (durationMs in 45L..155L &&
            snr >= 3.2f &&
            crest >= 3.3f &&
            (avgMidLow + avgMidHigh) >= 0.55f &&
            avgLow <= 0.35f &&
            avgZcr in 0.06f..0.24f
        ) {
            val gap = nowMs - lastHiccupMs
            if (lastHiccupMs == 0L || gap > 5_000L) {
                hiccupCount = 1
            } else if (gap in 1_100L..4_800L) {
                hiccupCount++
            }
            lastHiccupMs = nowMs
            if (hiccupCount >= 3) {
                hiccupCount = 0
                lastHiccupMs = 0L
                return emitIfNotCooling(CareSoundType.HICCUP, nowMs, 0.82f, 360_000L)
            }
        }

        // 3) TIẾNG HO (COUGH / COUGH_BOUT): xung ngắn gắt 85-440ms, dải trung-trầm + trung, crest cao
        val looksLikeCough = durationMs in 85L..440L &&
            snr >= 3.6f &&
            crest >= 3.1f &&
            (avgMidLow + avgMidHigh) >= 0.52f &&
            avgZcr in 0.05f..0.25f &&
            avgLow <= 0.42f
        if (looksLikeCough) {
            val gap = nowMs - lastCoughPulseMs
            if (coughWindowStartMs == 0L || nowMs - coughWindowStartMs > 6_200L || gap > 2_600L) {
                coughWindowStartMs = nowMs
                coughPulseCount = 1
            } else if (gap >= 160L) {
                coughPulseCount++
            }
            lastCoughPulseMs = nowMs
            if (coughPulseCount >= 3) {
                coughPulseCount = 0
                coughWindowStartMs = 0L
                return emitIfNotCooling(CareSoundType.COUGH_BOUT, nowMs, 0.90f, 300_000L)
            }
            if (coughPulseCount == 2 || (snr >= 5.5f && crest >= 3.8f && attackRatio >= 1.6f)) {
                return emitIfNotCooling(CareSoundType.COUGH, nowMs, 0.86f, 180_000L)
            }
        }

        // 4) CẬP NHẬT NHỊP TIẾNG KHÓC (CRYING): nhiều nhịp âm trung-cao kéo dài trong 5 giây
        if (durationMs in 260L..1_800L &&
            avgMidHigh >= 0.46f &&
            avgLow <= 0.26f &&
            snr >= 2.8f &&
            avgZcr in 0.07f..0.28f
        ) {
            if (cryWindowStartMs == 0L || nowMs - cryWindowStartMs > 5_200L) {
                cryWindowStartMs = nowMs
                cryVoicedMs = durationMs
                cryPulseCount = 1
            } else {
                cryVoicedMs += durationMs
                cryPulseCount++
            }
            if (cryPulseCount >= 3 && cryVoicedMs >= 1_400L) {
                cryWindowStartMs = 0L
                cryVoicedMs = 0L
                cryPulseCount = 0
                return emitIfNotCooling(CareSoundType.CRYING, nowMs, 0.84f, 180_000L)
            }
        }

        // 5) TIẾNG CƯỜI GIÒN (LAUGHTER): chuỗi >=4 nhịp ngắn liên tiếp cách nhau 100-420ms ở dải trung
        if (durationMs in 90L..320L &&
            (avgMidLow + avgMidHigh) >= 0.58f &&
            avgLow <= 0.34f &&
            snr >= 3.0f &&
            avgZcr in 0.06f..0.22f
        ) {
            val gap = nowMs - lastLaughPulseMs
            if (laughWindowStartMs == 0L || gap > 420L) {
                laughWindowStartMs = nowMs
                laughPulseCount = 1
            } else if (gap in 100L..420L) {
                laughPulseCount++
            }
            lastLaughPulseMs = nowMs
            if (laughPulseCount >= 4 && (nowMs - laughWindowStartMs) in 550L..2_400L) {
                laughWindowStartMs = 0L
                laughPulseCount = 0
                return emitIfNotCooling(CareSoundType.LAUGHTER, nowMs, 0.80f, 900_000L)
            }
        }

        // 6) TIẾNG NGÁY ĐỀU NHỊP (SNORE): 2+ nhịp trầm-trung rè êm 800-2400ms cách nhau 2.2-6.5s
        if (durationMs in 800L..2_400L &&
            snr in 2.2f..5.0f &&
            crest <= 2.9f &&
            (avgLow + avgMidLow) >= 0.72f &&
            avgHigh <= 0.14f &&
            avgZcr in 0.03f..0.14f
        ) {
            val gap = eventStartMs - lastSnoreEndMs
            if (lastSnoreEndMs == 0L || gap > 6_800L) {
                snoreCycleCount = 1
            } else if (gap in 1_800L..6_500L) {
                snoreCycleCount++
            }
            lastSnoreEndMs = nowMs
            if (snoreCycleCount >= 2) {
                snoreCycleCount = 0
                lastSnoreEndMs = 0L
                return emitIfNotCooling(CareSoundType.SNORE, nowMs, 0.80f, 1_200_000L)
            }
        }

        // 7) TIẾNG NGÁP DÀI / THỞ DÀI MỆT MỎI (SIGH_OR_YAWN): âm hơi êm kéo dài 700-2600ms, crest thấp
        if (durationMs in 700L..2_600L &&
            snr in 2.3f..5.2f &&
            crest <= 3.0f &&
            attackRatio <= 2.2f &&
            (avgMidLow + avgMidHigh) >= 0.52f &&
            avgHigh <= 0.25f &&
            avgZcr in 0.04f..0.18f
        ) {
            return emitIfNotCooling(CareSoundType.SIGH_OR_YAWN, nowMs, 0.78f, 480_000L)
        }

        return null
    }

    private fun emitIfNotCooling(
        type: CareSoundType,
        nowMs: Long,
        confidence: Float,
        minIntervalMs: Long
    ): DetectionEvent? {
        val prev = lastEmitMs[type] ?: 0L
        if (nowMs - prev < minIntervalMs) return null
        lastEmitMs[type] = nowMs
        return DetectionEvent(type, nowMs, confidence)
    }
}
