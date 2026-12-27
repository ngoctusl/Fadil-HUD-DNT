package com.fadil.obdhud.assistant

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Bộ tiền xử lý DSP thời gian thực chuẩn WebRTC AGC2 cho micro khoang lái ô tô (zero-allocation):
 * - Tự động theo dõi đường bao (envelope) giọng nói ở xa (70–90cm tới đầu Android OXPRO) và nâng
 *   mức âm lượng mượt về đích tối ưu (-18 dBFS ≈ 4100) cho Silero VAD & Zipformer/DPDFNet8.
 * - Khóa nền nhiễu (Noise-Floor Gate): chỉ khuếch đại khi tín hiệu vượt nền ồn > 1.35x, tránh kéo
 *   tiếng ù gầm / quạt điều hòa lên khi người dùng đang im lặng.
 * - Bộ giới hạn mềm Hyperbolic Tangent (`tanh` soft limiter) chống vỡ tiếng / méo dạng khi có tiếng
 *   bass nhạc lớn, còi xe hoặc đóng cửa đột ngột.
 */
class CarMicFrontEndDsp {

    companion object {
        private const val TARGET_RMS = 2400f          // ~ -18 dBFS tối ưu cho Silero VAD & ASR
        private const val MIN_ADAPTIVE_GAIN = 0.72f
        private const val MAX_ADAPTIVE_GAIN = 3.00f
        private const val ATTACK_ALPHA = 0.35f        // Hạ gain nhanh (~15ms) khi có xung lớn
        private const val RELEASE_ALPHA = 0.06f       // Tăng gain êm (~220ms) để không giật nền
        private const val SOFT_CLIP_KNEE = 24000f
        private const val HARD_LIMIT = 32760f
    }

    private var currentGain: Float = 1.0f
    private var smoothedSpeechRms: Float = 400f

    fun reset() {
        currentGain = 1.0f
        smoothedSpeechRms = 400f
    }

    /**
     * Xử lý 1 khung PCM đã lọc HPF/LPF tại chỗ:
     * - Áp dụng hệ số Độ nhạy Mic người dùng (`sensMult`) kết hợp AGC2 thích nghi.
     * - Khi `agcEnabled = false`, giữ nguyên hành vi nhân tuyến tính + giới hạn mềm cổ điển.
     */
    fun processFrameInPlace(
        frame: ShortArray,
        length: Int,
        sensMult: Float,
        noiseFloorRms: Float,
        musicActive: Boolean,
        agcEnabled: Boolean
    ) {
        if (length <= 0) return

        // 1) Tính RMS khung hiện tại & phát hiện mic dỏm bị rè / vỡ sóng (clipping)
        var sumSq = 0.0
        var clippedSamples = 0
        for (i in 0 until length) {
            val rawSample = frame[i].toInt()
            if (abs(rawSample) >= 30000) clippedSamples++
            val v = rawSample.toDouble()
            sumSq += v * v
        }
        val frameRms = sqrt(sumSq / length).toFloat()
        val isHeavilyClipped = clippedSamples * 4 >= length

        // 2) Tính hệ số khuếch đại thích nghi AGC2 (nếu bật):
        // QUAN TRỌNG: Khi đang mở nhạc (musicActive = true), KHÔNG khuếch đại nền nhạc lên (tránh kích hoạt VAD liên tục theo lời ca sĩ!)
        val effectiveGain = if (agcEnabled && !musicActive && sensMult >= 0.90f) {
            val gateFloor = noiseFloorRms.coerceIn(18f, 1200f)
            val isAboveNoise = frameRms > gateFloor * 1.40f && frameRms > 50f

            val targetGain = when {
                isHeavilyClipped -> MIN_ADAPTIVE_GAIN
                isAboveNoise -> {
                    smoothedSpeechRms = smoothedSpeechRms * 0.78f + frameRms * 0.22f
                    (TARGET_RMS / smoothedSpeechRms.coerceAtLeast(220f))
                        .coerceIn(MIN_ADAPTIVE_GAIN, MAX_ADAPTIVE_GAIN)
                }
                else -> 1.0f
            }

            val alpha = if (targetGain < currentGain) ATTACK_ALPHA else RELEASE_ALPHA
            currentGain += alpha * (targetGain - currentGain)
            (currentGain * sensMult).coerceIn(0.45f, 4.00f)
        } else {
            // Khi đang mở nhạc hoặc tắt AGC2: hạ mượt gain tự động về 1.0x, chỉ giữ đúng hệ số Độ nhạy Mic người dùng chỉnh
            currentGain += 0.25f * (1.0f - currentGain)
            sensMult.coerceIn(0.5f, 3.5f)
        }

        // 3) Nhân gain + giới hạn mềm tanh chống vỡ sóng (clipping)
        val kneeInv = 1f / (HARD_LIMIT - SOFT_CLIP_KNEE)
        for (i in 0 until length) {
            val scaled = frame[i].toFloat() * effectiveGain
            val absVal = abs(scaled)
            val out = if (absVal <= SOFT_CLIP_KNEE) {
                scaled
            } else {
                val excess = (absVal - SOFT_CLIP_KNEE) * kneeInv
                val compressed = SOFT_CLIP_KNEE + (HARD_LIMIT - SOFT_CLIP_KNEE) * tanh(excess.toDouble()).toFloat()
                if (scaled >= 0f) compressed else -compressed
            }
            frame[i] = out.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
