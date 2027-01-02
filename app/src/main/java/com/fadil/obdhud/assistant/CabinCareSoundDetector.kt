package com.fadil.obdhud.assistant

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/**
 * Bộ phân tích âm thanh sinh lý, nhạc cụ & môi trường trong cabin xe 100% OFFLINE
 * (DSP 9 băng tần Goertzel + Độ thuần âm Tonality + Theo dõi dao động cao độ còi hú, 0 phân bổ bộ nhớ trong vòng lặp):
 * - Nhận khung PCM 16kHz trực tiếp từ AlwaysOnVoiceWatcher (hoặc mic dự phòng của AmbientCompanionEngine),
 *   không mở thêm AudioRecord nên không tranh chấp micro trên đầu Android OXPRO/FYT.
 * - Phân biệt 17 nhóm âm thanh rõ nét:
 *   [Sức khỏe & Sinh lý]
 *     1. COUGH                : Tiếng ho lẻ (1-2 tiếng rõ nét).
 *     2. COUGH_BOUT           : Ho kéo dài thành cơn (>=3 tiếng trong 6 giây).
 *     3. SNEEZE               : Tiếng hắt xì hơi (xung nổ gắt 100-580ms, bùng nổ 3400-4800Hz + ZCR & crest cao).
 *     4. SNIFFLE_OR_NOSE_BLOW : Tiếng xịt mũi / hỉ mũi / khụt khịt (luồng khí ma sát cao 3400-4800Hz, crest êm hơn hắt xì).
 *     5. THROAT_CLEAR         : Tiếng hắng giọng / đằng hắng (khàn trầm-trung, êm hơn ho).
 *     6. CRYING               : Tiếng khóc / em bé quấy.
 *     7. SIGH_OR_YAWN         : Tiếng ngáp dài / thở dài mệt mỏi.
 *     8. SNORE                : Tiếng ngáy đều nhịp.
 *     9. HICCUP               : Tiếng nấc cụt đều nhịp.
 *   [Nhạc cụ, Giải trí & Giao tiếp]
 *    10. WHISTLING            : Tiếng huýt sáo (âm thuần sin sắc nét 1650-2400Hz, tonality cực cao, ít hài trầm).
 *    11. FLUTE                : Tiếng thổi sáo (âm sáo trúc/sáo điện tử 1150Hz + hài 2350Hz kèm tiếng hơi nhẹ 3400-4800Hz).
 *    12. HORN_OR_TRUMPET      : Tiếng kèn / còi xe (dải kèn đồng/còi ô tô 420Hz + 520Hz + hài 1150Hz, âm sắc ổn định).
 *    13. LAUGHTER             : Tiếng cười giòn vui vẻ.
 *    14. APPLAUSE_OR_CLAP     : Tiếng vỗ tay (>=3 nhịp đập phổ rộng liên tiếp).
 *    15. FINGER_SNAP          : Tiếng búng tay (2+ xung siêu sắc dải cao 2350-3400Hz).
 *    16. SHUSH                : Tiếng suỵt ("suỵt / shhh", âm gió rít cực cao 4800Hz, ZCR rất cao).
 *   [An toàn giao thông]
 *    17. SIREN_EMERGENCY      : Tiếng còi hú xe ưu tiên (cấp cứu / cứu hỏa / cảnh sát dao động tần số 750-1650Hz).
 * - Lọc triệt để tiếng đóng cửa, ổ gà, ù lốp (lowRatio > 0.58 ở 180Hz) và tạm dừng khi nhạc/TTS/cuộc gọi đang phát.
 */
class CabinCareSoundDetector(
    private val sampleRate: Int = 16000
) {
    enum class CareSoundType {
        COUGH,
        COUGH_BOUT,
        SNEEZE,
        SNIFFLE_OR_NOSE_BLOW,
        THROAT_CLEAR,
        CRYING,
        SIGH_OR_YAWN,
        SNORE,
        HICCUP,
        WHISTLING,
        FLUTE,
        HORN_OR_TRUMPET,
        LAUGHTER,
        APPLAUSE_OR_CLAP,
        FINGER_SNAP,
        SHUSH,
        SIREN_EMERGENCY
    }

    data class DetectionEvent(
        val type: CareSoundType,
        val detectedAtMs: Long,
        val confidence: Float
    )

    private fun goertzelCoeff(targetHz: Double): Double {
        val safeHz = targetHz.coerceAtMost(sampleRate * 0.44)
        return 2.0 * cos(2.0 * PI * safeHz / sampleRate)
    }

    // 9 băng tần Goertzel tính sẵn (0 allocation khi chạy):
    // B0: 180Hz  (ù lốp / đóng cửa / ngáy trầm)
    // B1: 420Hz  (còi ô tô / kèn đồng trầm)
    // B2: 520Hz  (còi đôi ô tô / kèn đồng)
    // B3: 750Hz  (ho / ngáp / hắng giọng / còi hú thấp)
    // B4: 1150Hz (thổi sáo / kèn trung / còi hú cao)
    // B5: 1650Hz (huýt sáo trầm / khóc / cười / còi hú cao)
    // B6: 2350Hz (huýt sáo cao / hài bậc 2 sáo / búng tay)
    // B7: 3400Hz (hắt xì / búng tay / tiếng hơi sáo)
    // B8: 4800Hz (xịt mũi / hỉ mũi / suỵt "shhh" / ma sát khí)
    private val c180 = goertzelCoeff(180.0)
    private val c420 = goertzelCoeff(420.0)
    private val c520 = goertzelCoeff(520.0)
    private val c750 = goertzelCoeff(750.0)
    private val c1150 = goertzelCoeff(1150.0)
    private val c1650 = goertzelCoeff(1650.0)
    private val c2350 = goertzelCoeff(2350.0)
    private val c3400 = goertzelCoeff(3400.0)
    private val c4800 = goertzelCoeff(4800.0)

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
    private var sumTonality = 0f

    private var sumB180 = 0f
    private var sumB420 = 0f
    private var sumB520 = 0f
    private var sumB750 = 0f
    private var sumB1150 = 0f
    private var sumB1650 = 0f
    private var sumB2350 = 0f
    private var sumB3400 = 0f
    private var sumB4800 = 0f

    // Theo dõi các chuỗi nhiều nhịp & dao động tần số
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

    private var lastSniffleMs = 0L
    private var sniffleCount = 0

    private var lastClapMs = 0L
    private var clapWindowStartMs = 0L
    private var clapCount = 0

    private var lastSnapMs = 0L
    private var snapCount = 0

    private var lastThroatMs = 0L
    private var throatCount = 0

    private var lastWhistleMs = 0L
    private var whistleNoteCount = 0

    private var lastFluteMs = 0L
    private var fluteNoteCount = 0

    // Bộ theo dõi còi hú xe ưu tiên (dao động giữa băng 750Hz và 1150/1650Hz)
    private var sirenWindowStartMs = 0L
    private var sirenLastBand = 0 // 1 = low (750Hz), 2 = high (1150/1650Hz)
    private var sirenSwitchCount = 0
    private var sirenActiveMs = 0L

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
        lastSniffleMs = 0L
        sniffleCount = 0
        lastClapMs = 0L
        clapWindowStartMs = 0L
        clapCount = 0
        lastSnapMs = 0L
        snapCount = 0
        lastThroatMs = 0L
        throatCount = 0
        lastWhistleMs = 0L
        whistleNoteCount = 0
        lastFluteMs = 0L
        fluteNoteCount = 0
        sirenWindowStartMs = 0L
        sirenLastBand = 0
        sirenSwitchCount = 0
        sirenActiveMs = 0L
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
        sumTonality = 0f
        sumB180 = 0f
        sumB420 = 0f
        sumB520 = 0f
        sumB750 = 0f
        sumB1150 = 0f
        sumB1650 = 0f
        sumB2350 = 0f
        sumB3400 = 0f
        sumB4800 = 0f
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
        val activeThreshold = maxOf(floor * 2.10f, 215f)
        val isActive = rms >= activeThreshold

        if (!isActive) {
            if (inEvent && (nowMs - lastActiveMs) >= 110L) {
                val result = evaluateFinishedSegment(floor, nowMs)
                clearCurrentSegment()
                return result
            }
            // Dọn các cửa sổ quá hạn
            if (cryWindowStartMs > 0L && nowMs - cryWindowStartMs > 5_200L) {
                cryWindowStartMs = 0L; cryVoicedMs = 0L; cryPulseCount = 0
            }
            if (laughWindowStartMs > 0L && nowMs - laughWindowStartMs > 2_800L) {
                laughWindowStartMs = 0L; laughPulseCount = 0
            }
            if (coughWindowStartMs > 0L && nowMs - coughWindowStartMs > 6_500L) {
                coughWindowStartMs = 0L; coughPulseCount = 0
            }
            if (lastSnoreEndMs > 0L && nowMs - lastSnoreEndMs > 7_000L) {
                lastSnoreEndMs = 0L; snoreCycleCount = 0
            }
            if (lastHiccupMs > 0L && nowMs - lastHiccupMs > 5_500L) {
                lastHiccupMs = 0L; hiccupCount = 0
            }
            if (lastSniffleMs > 0L && nowMs - lastSniffleMs > 4_200L) {
                lastSniffleMs = 0L; sniffleCount = 0
            }
            if (clapWindowStartMs > 0L && nowMs - clapWindowStartMs > 2_600L) {
                clapWindowStartMs = 0L; clapCount = 0
            }
            if (lastSnapMs > 0L && nowMs - lastSnapMs > 1_200L) {
                lastSnapMs = 0L; snapCount = 0
            }
            if (lastThroatMs > 0L && nowMs - lastThroatMs > 5_500L) {
                lastThroatMs = 0L; throatCount = 0
            }
            if (lastWhistleMs > 0L && nowMs - lastWhistleMs > 2_800L) {
                lastWhistleMs = 0L; whistleNoteCount = 0
            }
            if (lastFluteMs > 0L && nowMs - lastFluteMs > 3_800L) {
                lastFluteMs = 0L; fluteNoteCount = 0
            }
            if (sirenWindowStartMs > 0L && nowMs - sirenWindowStartMs > 4_500L) {
                sirenWindowStartMs = 0L; sirenLastBand = 0; sirenSwitchCount = 0; sirenActiveMs = 0L
            }
            return null
        }

        // Tính đặc trưng âm học 9 băng tần Goertzel (0 allocation)
        var peakAbs = 0
        var zeroCrossings = 0
        var prevSign = pcm[0] >= 0

        var s1_180 = 0.0; var s2_180 = 0.0
        var s1_420 = 0.0; var s2_420 = 0.0
        var s1_520 = 0.0; var s2_520 = 0.0
        var s1_750 = 0.0; var s2_750 = 0.0
        var s1_1150 = 0.0; var s2_1150 = 0.0
        var s1_1650 = 0.0; var s2_1650 = 0.0
        var s1_2350 = 0.0; var s2_2350 = 0.0
        var s1_3400 = 0.0; var s2_3400 = 0.0
        var s1_4800 = 0.0; var s2_4800 = 0.0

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
            var s0 = x + c180 * s1_180 - s2_180; s2_180 = s1_180; s1_180 = s0
            s0 = x + c420 * s1_420 - s2_420; s2_420 = s1_420; s1_420 = s0
            s0 = x + c520 * s1_520 - s2_520; s2_520 = s1_520; s1_520 = s0
            s0 = x + c750 * s1_750 - s2_750; s2_750 = s1_750; s1_750 = s0
            s0 = x + c1150 * s1_1150 - s2_1150; s2_1150 = s1_1150; s1_1150 = s0
            s0 = x + c1650 * s1_1650 - s2_1650; s2_1650 = s1_1650; s1_1650 = s0
            s0 = x + c2350 * s1_2350 - s2_2350; s2_2350 = s1_2350; s1_2350 = s0
            s0 = x + c3400 * s1_3400 - s2_3400; s2_3400 = s1_3400; s1_3400 = s0
            s0 = x + c4800 * s1_4800 - s2_4800; s2_4800 = s1_4800; s1_4800 = s0
        }

        val p180 = (s1_180 * s1_180 + s2_180 * s2_180 - c180 * s1_180 * s2_180).coerceAtLeast(0.0)
        val p420 = (s1_420 * s1_420 + s2_420 * s2_420 - c420 * s1_420 * s2_420).coerceAtLeast(0.0)
        val p520 = (s1_520 * s1_520 + s2_520 * s2_520 - c520 * s1_520 * s2_520).coerceAtLeast(0.0)
        val p750 = (s1_750 * s1_750 + s2_750 * s2_750 - c750 * s1_750 * s2_750).coerceAtLeast(0.0)
        val p1150 = (s1_1150 * s1_1150 + s2_1150 * s2_1150 - c1150 * s1_1150 * s2_1150).coerceAtLeast(0.0)
        val p1650 = (s1_1650 * s1_1650 + s2_1650 * s2_1650 - c1650 * s1_1650 * s2_1650).coerceAtLeast(0.0)
        val p2350 = (s1_2350 * s1_2350 + s2_2350 * s2_2350 - c2350 * s1_2350 * s2_2350).coerceAtLeast(0.0)
        val p3400 = (s1_3400 * s1_3400 + s2_3400 * s2_3400 - c3400 * s1_3400 * s2_3400).coerceAtLeast(0.0)
        val p4800 = (s1_4800 * s1_4800 + s2_4800 * s2_4800 - c4800 * s1_4800 * s2_4800).coerceAtLeast(0.0)
        val pTot = p180 + p420 + p520 + p750 + p1150 + p1650 + p2350 + p3400 + p4800 + 1e-9

        val b180 = (p180 / pTot).toFloat()
        val b420 = (p420 / pTot).toFloat()
        val b520 = (p520 / pTot).toFloat()
        val b750 = (p750 / pTot).toFloat()
        val b1150 = (p1150 / pTot).toFloat()
        val b1650 = (p1650 / pTot).toFloat()
        val b2350 = (p2350 / pTot).toFloat()
        val b3400 = (p3400 / pTot).toFloat()
        val b4800 = (p4800 / pTot).toFloat()

        // Độ thuần âm Tonality (1.0 = nhiễu trắng phẳng, 9.0 = sóng sin thuần tuyệt đối ở 1 băng tần)
        val maxBand = maxOf(b180, b420, b520, b750, b1150, b1650, b2350, b3400, b4800)
        val tonality = maxBand * 9.0f
        val zcr = zeroCrossings.toFloat() / n.toFloat()
        val highAir = b3400 + b4800

        // Lọc bỏ ngay khung tiếng trầm thuần (đóng cửa, qua gờ giảm tốc, bass)
        if (!inEvent && b180 > 0.65f && highAir < 0.08f && (b420 + b520) < 0.25f) {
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
        sumTonality += tonality
        sumB180 += b180
        sumB420 += b420
        sumB520 += b520
        sumB750 += b750
        sumB1150 += b1150
        sumB1650 += b1650
        sumB2350 += b2350
        sumB3400 += b3400
        sumB4800 += b4800

        // Theo dõi trực tiếp TIẾNG CÒI HÚ XE ƯU TIÊN (dao động cao độ giữa 750Hz và 1150/1650Hz)
        if (tonality >= 3.8f && rms >= floor * 2.8f && b180 <= 0.20f && highAir <= 0.18f) {
            val curBand = when {
                b750 >= 0.42f -> 1
                (b1150 + b1650) >= 0.46f -> 2
                else -> 0
            }
            if (curBand != 0) {
                if (sirenWindowStartMs == 0L || nowMs - sirenWindowStartMs > 4_200L) {
                    sirenWindowStartMs = nowMs
                    sirenLastBand = curBand
                    sirenSwitchCount = 0
                    sirenActiveMs = frameDurationMs
                } else {
                    sirenActiveMs += frameDurationMs
                    if (curBand != sirenLastBand) {
                        sirenSwitchCount++
                        sirenLastBand = curBand
                    }
                }
                if (sirenSwitchCount >= 3 && sirenActiveMs >= 1_200L) {
                    sirenWindowStartMs = 0L
                    sirenLastBand = 0
                    sirenSwitchCount = 0
                    sirenActiveMs = 0L
                    clearCurrentSegment()
                    return emitIfNotCooling(CareSoundType.SIREN_EMERGENCY, nowMs, 0.88f, 90_000L)
                }
            }
        }

        // Kiểm tra tiếng khóc kéo dài ngay trong lúc đang diễn ra
        val midHigh = b1150 + b1650
        if (midHigh >= 0.44f && b180 <= 0.26f && tonality < 5.5f && zcr in 0.07f..0.30f && rms >= floor * 2.4f) {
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

        // Nếu sự kiện kéo dài quá 3.4 giây -> đánh giá trước rồi cắt để không bỏ sót tiếng thổi sáo/huýt sáo/kèn kéo dài
        if (nowMs - eventStartMs > 3_400L) {
            val res = evaluateFinishedSegment(floor, nowMs)
            clearCurrentSegment()
            return res
        }
        return null
    }

    private fun evaluateFinishedSegment(floor: Float, nowMs: Long): DetectionEvent? {
        if (eventFrameCount < 2) return null
        val durationMs = (lastActiveMs - eventStartMs).coerceAtLeast(32L)
        val invN = 1f / eventFrameCount
        val avgRms = sumRms * invN
        val avgZcr = sumZcr * invN
        val avgTonality = sumTonality * invN

        val avg180 = sumB180 * invN
        val avg420 = sumB420 * invN
        val avg520 = sumB520 * invN
        val avg750 = sumB750 * invN
        val avg1150 = sumB1150 * invN
        val avg1650 = sumB1650 * invN
        val avg2350 = sumB2350 * invN
        val avg3400 = sumB3400 * invN
        val avg4800 = sumB4800 * invN

        val avgHornBand = avg420 + avg520
        val avgMidLow = avg420 + avg520 + avg750
        val avgMidHigh = avg1150 + avg1650
        val avgWhistleBand = avg1650 + avg2350
        val avgHigh = avg3400 + avg4800

        val snr = eventPeakRms / floor.coerceAtLeast(75f)
        val crest = eventPeakSample / avgRms.coerceAtLeast(1f)
        val attackRatio = eventPeakRms / eventInitialRms.coerceAtLeast(floor)

        // Loại bỏ va đập cơ khí / đóng cửa / xóc ổ gà (dải trầm 180Hz chiếm ưu thế tuyệt đối & ngắn)
        if (avg180 > 0.56f && avgHigh < 0.12f && avgHornBand < 0.25f && durationMs < 650L) return null

        // 1) TIẾNG HUÝT SÁO (WHISTLING): sóng gần thuần sin sắc nét ở 1650-2350Hz, tonality rất cao, ít hài trầm & ít tiếng hơi
        val looksLikeWhistle = durationMs in 260L..3_500L &&
            snr >= 2.6f &&
            avgWhistleBand >= 0.62f &&
            avgTonality >= 5.0f &&
            (avg180 + avgHornBand) <= 0.14f &&
            avg4800 <= 0.08f &&
            crest <= 2.4f
        if (looksLikeWhistle) {
            if (durationMs >= 520L) {
                whistleNoteCount = 0
                lastWhistleMs = 0L
                return emitIfNotCooling(CareSoundType.WHISTLING, nowMs, 0.90f, 180_000L)
            }
            val gap = nowMs - lastWhistleMs
            if (lastWhistleMs == 0L || gap > 2_500L) whistleNoteCount = 1 else whistleNoteCount++
            lastWhistleMs = nowMs
            if (whistleNoteCount >= 2) {
                whistleNoteCount = 0
                lastWhistleMs = 0L
                return emitIfNotCooling(CareSoundType.WHISTLING, nowMs, 0.87f, 180_000L)
            }
            return null
        }

        // 2) TIẾNG THỔI SÁO (FLUTE): âm sáo trúc/sáo diều có nền 1150Hz (+ hài 2350Hz/1650Hz) kèm tiếng hơi nhẹ 3400-4800Hz, tonality vừa
        val looksLikeFlute = durationMs in 380L..3_500L &&
            snr >= 2.5f &&
            (avg1150 + avg1650 + avg2350) >= 0.56f &&
            avg1150 >= 0.24f &&
            avgTonality >= 2.8f &&
            avg180 <= 0.16f &&
            avgHigh <= 0.32f &&
            crest <= 2.7f
        if (looksLikeFlute) {
            if (durationMs >= 850L) {
                fluteNoteCount = 0
                lastFluteMs = 0L
                return emitIfNotCooling(CareSoundType.FLUTE, nowMs, 0.86f, 240_000L)
            }
            val gap = nowMs - lastFluteMs
            if (lastFluteMs == 0L || gap > 3_200L) fluteNoteCount = 1 else fluteNoteCount++
            lastFluteMs = nowMs
            if (fluteNoteCount >= 2) {
                fluteNoteCount = 0
                lastFluteMs = 0L
                return emitIfNotCooling(CareSoundType.FLUTE, nowMs, 0.84f, 240_000L)
            }
            return null
        }

        // 3) TIẾNG KÈN / CÒI XE (HORN_OR_TRUMPET): năng lượng dồn mạnh vào dải còi đôi/kèn đồng 420Hz + 520Hz (+ hài 1150Hz), âm đều
        if (durationMs in 180L..2_800L &&
            snr >= 3.4f &&
            avgHornBand >= 0.46f &&
            avgTonality >= 2.8f &&
            avg180 <= 0.24f &&
            avgHigh <= 0.16f &&
            crest <= 2.7f
        ) {
            return emitIfNotCooling(CareSoundType.HORN_OR_TRUMPET, nowMs, 0.88f, 120_000L)
        }

        // 4) TIẾNG SUỴT ("suỵt / shhh" - SHUSH): âm gió rít cực cao 4800Hz, ZCR rất cao, gần như không có trầm
        if (durationMs in 260L..1_500L &&
            snr >= 2.4f &&
            avg4800 >= 0.44f &&
            avgHigh >= 0.62f &&
            avgZcr >= 0.34f &&
            avg180 <= 0.10f &&
            avgWhistleBand <= 0.25f &&
            crest <= 2.9f
        ) {
            return emitIfNotCooling(CareSoundType.SHUSH, nowMs, 0.85f, 120_000L)
        }

        // 5) TIẾNG HẮT XÌ (SNEEZE): xung nổ cực gắt 100-580ms, bùng nổ dải cao 3400-4800Hz + crest & ZCR cao
        if (durationMs in 100L..580L &&
            snr >= 3.8f &&
            crest >= 3.15f &&
            avgHigh >= 0.36f &&
            avgZcr >= 0.20f &&
            avgWhistleBand <= 0.30f
        ) {
            return emitIfNotCooling(CareSoundType.SNEEZE, nowMs, 0.89f, 150_000L)
        }

        // 6) TIẾNG XỊT MŨI / HỈ MŨI / KHỤT KHỊT (SNIFFLE_OR_NOSE_BLOW):
        //    Khác hắt xì ở chỗ âm ma sát khí 3400-4800Hz êm/kéo dài hơn (crest < 3.15), hoặc 2 nhịp khụt khịt liên tiếp
        val looksLikeNoseBlow = durationMs in 280L..1_600L &&
            snr >= 2.4f &&
            crest in 1.5f..3.12f &&
            avgHigh >= 0.34f &&
            avgZcr >= 0.21f &&
            avg180 <= 0.24f &&
            avgWhistleBand <= 0.30f
        if (looksLikeNoseBlow) {
            return emitIfNotCooling(CareSoundType.SNIFFLE_OR_NOSE_BLOW, nowMs, 0.84f, 180_000L)
        }
        val looksLikeShortSniffle = durationMs in 95L..279L &&
            snr >= 2.5f &&
            crest in 1.6f..3.12f &&
            avgHigh >= 0.32f &&
            avgZcr >= 0.19f &&
            avg180 <= 0.25f &&
            avgWhistleBand <= 0.30f
        if (looksLikeShortSniffle) {
            val gap = nowMs - lastSniffleMs
            if (lastSniffleMs == 0L || gap > 3_800L) sniffleCount = 1
            else if (gap >= 220L) sniffleCount++
            lastSniffleMs = nowMs
            if (sniffleCount >= 2) {
                sniffleCount = 0
                lastSniffleMs = 0L
                return emitIfNotCooling(CareSoundType.SNIFFLE_OR_NOSE_BLOW, nowMs, 0.82f, 180_000L)
            }
            return null
        }

        // 7) TIẾNG BÚNG TAY (FINGER_SNAP): 2+ xung siêu sắc 25-95ms, crest rất cao >=4.0, tập trung 2350-3400Hz
        if (durationMs in 25L..95L &&
            snr >= 3.6f &&
            crest >= 4.0f &&
            (avg2350 + avg3400) >= 0.44f &&
            avg180 <= 0.18f
        ) {
            val gap = nowMs - lastSnapMs
            if (lastSnapMs == 0L || gap > 1_100L) snapCount = 1
            else if (gap >= 140L) snapCount++
            lastSnapMs = nowMs
            if (snapCount >= 2) {
                snapCount = 0
                lastSnapMs = 0L
                return emitIfNotCooling(CareSoundType.FINGER_SNAP, nowMs, 0.84f, 120_000L)
            }
            return null
        }

        // 8) TIẾNG VỖ TAY (APPLAUSE_OR_CLAP): >=3 nhịp đập gọn 35-145ms cách đều 120-520ms, phổ rộng trung-cao
        if (durationMs in 35L..145L &&
            snr >= 3.0f &&
            crest >= 3.2f &&
            avg180 <= 0.28f &&
            (avg750 + avg1150 + avg1650 + avg2350 + avg3400) >= 0.58f &&
            avgTonality < 4.0f
        ) {
            val gap = nowMs - lastClapMs
            if (clapWindowStartMs == 0L || gap > 520L) {
                clapWindowStartMs = nowMs
                clapCount = 1
            } else if (gap in 120L..520L) {
                clapCount++
            }
            lastClapMs = nowMs
            if (clapCount >= 3 && (nowMs - clapWindowStartMs) in 300L..2_200L) {
                clapWindowStartMs = 0L
                clapCount = 0
                return emitIfNotCooling(CareSoundType.APPLAUSE_OR_CLAP, nowMs, 0.85f, 240_000L)
            }
        }

        // 9) TIẾNG NẤC CỤT (HICCUP): 3+ xung siêu gọn 45-155ms, crest cao, cách đều 1.1s..4.8s
        if (durationMs in 45L..155L &&
            snr >= 3.2f &&
            crest >= 3.3f &&
            (avgMidLow + avgMidHigh) >= 0.52f &&
            avg180 <= 0.35f &&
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

        // 10) TIẾNG HO (COUGH / COUGH_BOUT): xung ngắn gắt 85-440ms, dải trung-trầm + trung, crest cao
        val looksLikeCough = durationMs in 85L..440L &&
            snr >= 3.6f &&
            crest >= 3.1f &&
            (avgMidLow + avgMidHigh) >= 0.50f &&
            avgZcr in 0.05f..0.25f &&
            avg180 <= 0.42f &&
            avgTonality < 4.5f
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

        // 11) TIẾNG HẮNG GIỌNG / ĐẰNG HẮNG (THROAT_CLEAR): khàn trầm-trung 180-620ms, crest vừa (mềm hơn ho), 2 nhịp trong 5s
        val looksLikeThroatClear = durationMs in 180L..620L &&
            snr in 2.6f..5.5f &&
            crest in 1.9f..3.05f &&
            (avg180 + avgMidLow) >= 0.65f &&
            avgHigh <= 0.16f &&
            avgZcr in 0.04f..0.15f &&
            avgTonality < 3.6f
        if (looksLikeThroatClear) {
            val gap = nowMs - lastThroatMs
            if (lastThroatMs == 0L || gap > 5_000L) throatCount = 1
            else if (gap >= 250L) throatCount++
            lastThroatMs = nowMs
            if (throatCount >= 2) {
                throatCount = 0
                lastThroatMs = 0L
                return emitIfNotCooling(CareSoundType.THROAT_CLEAR, nowMs, 0.80f, 300_000L)
            }
        }

        // 12) CẬP NHẬT NHỊP TIẾNG KHÓC (CRYING): nhiều nhịp âm trung-cao kéo dài trong 5 giây
        if (durationMs in 260L..1_800L &&
            avgMidHigh >= 0.44f &&
            avg180 <= 0.26f &&
            avgTonality < 5.5f &&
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

        // 13) TIẾNG CƯỜI GIÒN (LAUGHTER): chuỗi >=4 nhịp ngắn liên tiếp cách nhau 100-420ms ở dải trung
        if (durationMs in 90L..320L &&
            (avgMidLow + avgMidHigh) >= 0.54f &&
            avg180 <= 0.34f &&
            avgTonality < 4.5f &&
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

        // 14) TIẾNG NGÁY ĐỀU NHỊP (SNORE): 2+ nhịp trầm-trung rè êm 800-2400ms cách nhau 1.8-6.5s
        if (durationMs in 800L..2_400L &&
            snr in 2.2f..5.0f &&
            crest <= 2.9f &&
            (avg180 + avgMidLow) >= 0.72f &&
            avgHigh <= 0.14f &&
            avgZcr in 0.03f..0.14f &&
            avgTonality < 3.6f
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

        // 15) TIẾNG NGÁP DÀI / THỞ DÀI MỆT MỎI (SIGH_OR_YAWN): âm hơi êm kéo dài 700-2600ms, crest thấp
        if (durationMs in 700L..2_600L &&
            snr in 2.3f..5.2f &&
            crest <= 3.0f &&
            attackRatio <= 2.2f &&
            (avgMidLow + avgMidHigh) >= 0.50f &&
            avgHigh <= 0.25f &&
            avgZcr in 0.04f..0.18f &&
            avgTonality < 4.0f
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
