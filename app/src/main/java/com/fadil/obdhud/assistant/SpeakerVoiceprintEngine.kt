package com.fadil.obdhud.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Bộ phân tích đặc trưng âm học giọng nói người 100% Offline cho OXPRO:
 * - Ưu tiên trích xuất vân giọng AI Neural 3D-Speaker CAM++ (192 chiều) khi mô hình ONNX đã tải sẵn.
 * - Tự động dự phòng bằng bộ lọc sóng hài giọng người + 24 chiều Mel/Pitch DSP khi chưa có mạng tải ONNX.
 */
object SpeakerVoiceprintEngine {

    const val SAMPLE_RATE = 16_000
    const val FRAME_SIZE = 400   // 25 ms
    const val HOP_SIZE = 160     // 10 ms

    data class FrameAnalysis(
        val rms: Float,
        val zcr: Float,
        val pitchHz: Float,
        val voicing: Float,
        val isHumanVoice: Boolean
    )

    data class VoiceprintSample(
        val embedding: FloatArray,
        val pitchHz: Float,
        val voicedFrames: Int,
        val isNeural: Boolean = false
    )

    // 16 tần số tâm theo thang Mel phủ trọn dải formant giọng người Việt (120Hz -> 3900Hz)
    private val MEL_BAND_FREQS = floatArrayOf(
        130f, 190f, 260f, 340f, 440f, 560f, 700f, 870f,
        1070f, 1300f, 1580f, 1910f, 2300f, 2760f, 3300f, 3900f
    )

    private val HAMMING = FloatArray(FRAME_SIZE) { n ->
        (0.54 - 0.46 * cos(2.0 * PI * n / (FRAME_SIZE - 1))).toFloat()
    }

    private val GOERTZEL_COEFFS = FloatArray(MEL_BAND_FREQS.size) { i ->
        val omega = 2.0 * PI * MEL_BAND_FREQS[i] / SAMPLE_RATE
        (2.0 * cos(omega)).toFloat()
    }

    /**
     * Phân tích nhanh 1 khung (25ms–32ms) để kiểm tra RMS, Pitch F0 và dự phòng lọc giọng người.
     */
    fun analyzeFrame(samples: ShortArray, offset: Int, length: Int, noiseFloorRms: Float, musicActive: Boolean): FrameAnalysis {
        if (offset + length > samples.size || length < 160) {
            return FrameAnalysis(0f, 0f, 0f, 0f, false)
        }
        var sumSq = 0.0
        var zeroCross = 0
        var prev = samples[offset].toInt()
        for (i in 0 until length) {
            val cur = samples[offset + i].toInt()
            sumSq += cur.toDouble() * cur.toDouble()
            if ((cur >= 0 && prev < 0) || (cur < 0 && prev >= 0)) zeroCross++
            prev = cur
        }
        val rms = sqrt(sumSq / length).toFloat()
        val zcr = zeroCross.toFloat() / length.toFloat()

        val minMult = if (musicActive) 2.8f else 2.05f
        val minAbsRms = if (musicActive) 950f else 520f
        if (rms < minAbsRms || rms < noiseFloorRms * minMult) {
            return FrameAnalysis(rms, zcr, 0f, 0f, false)
        }

        if (zcr < 0.018f || zcr > 0.25f) {
            return FrameAnalysis(rms, zcr, 0f, 0f, false)
        }

        val minLag = SAMPLE_RATE / 350 // ~45
        val maxLag = (SAMPLE_RATE / 80).coerceAtMost(length / 2) // 200
        var bestLag = 0
        var bestCorr = 0.0
        var energy0 = 0.0
        for (i in 0 until (length - maxLag)) {
            val s = samples[offset + i].toDouble()
            energy0 += s * s
        }
        if (energy0 < 1e-6) return FrameAnalysis(rms, zcr, 0f, 0f, false)

        var lag = minLag
        while (lag <= maxLag) {
            var corr = 0.0
            var eLag = 0.0
            val limit = length - lag
            var i = 0
            while (i < limit) {
                val a = samples[offset + i].toDouble()
                val b = samples[offset + i + lag].toDouble()
                corr += a * b
                eLag += b * b
                i += 2
            }
            val denom = sqrt((energy0 * 0.5) * eLag)
            val normCorr = if (denom > 1e-6) corr / denom else 0.0
            if (normCorr > bestCorr) {
                bestCorr = normCorr
                bestLag = lag
            }
            lag += 2
        }

        val voicing = bestCorr.toFloat().coerceIn(0f, 1f)
        val pitchHz = if (bestLag > 0) SAMPLE_RATE.toFloat() / bestLag.toFloat() else 0f
        val minVoicing = if (musicActive) 0.44f else 0.35f
        val isVoice = voicing >= minVoicing && pitchHz in 80f..350f
        return FrameAnalysis(rms, zcr, pitchHz, voicing, isVoice)
    }

    /**
     * Trích xuất thông minh: ưu tiên AI CAM++ 192 chiều nếu đã sẵn sàng, tự dự phòng về DSP 24 chiều.
     */
    fun extractVoiceprintSmart(
        pcm: ShortArray,
        totalSamples: Int,
        camPlus: CamPlusSpeakerOnnx? = null
    ): VoiceprintSample? {
        val dsp = extractVoiceprint(pcm, totalSamples)
        if (camPlus != null && camPlus.isReady && totalSamples >= FRAME_SIZE * 10) {
            val neuralEmb = camPlus.extractEmbedding(pcm, totalSamples)
            if (neuralEmb != null && neuralEmb.size >= SpeakerVoiceprintStore.NEURAL_DIM_MIN) {
                return VoiceprintSample(
                    embedding = neuralEmb,
                    pitchHz = dsp?.pitchHz ?: estimateQuickPitch(pcm, totalSamples),
                    voicedFrames = dsp?.voicedFrames ?: (totalSamples / HOP_SIZE),
                    isNeural = true
                )
            }
        }
        return dsp
    }

    /**
     * Trích xuất mẫu giọng nói 24 chiều DSP dự phòng từ đoạn PCM đã thu.
     */
    fun extractVoiceprint(pcm: ShortArray, totalSamples: Int): VoiceprintSample? {
        if (totalSamples < FRAME_SIZE * 4) return null
        val accum = DoubleArray(SpeakerVoiceprintStore.EMBEDDING_DIM)
        val pitches = mutableListOf<Float>()
        var voicedCount = 0

        var pos = 0
        while (pos + FRAME_SIZE <= totalSamples) {
            val fa = analyzeFrame(pcm, pos, FRAME_SIZE, noiseFloorRms = 180f, musicActive = false)
            if (fa.isHumanVoice) {
                voicedCount++
                pitches.add(fa.pitchHz)

                val bandE = DoubleArray(MEL_BAND_FREQS.size)
                var totalBandE = 1e-9
                var weightedFreq = 0.0
                for (b in MEL_BAND_FREQS.indices) {
                    val coeff = GOERTZEL_COEFFS[b].toDouble()
                    var s0: Double
                    var s1 = 0.0
                    var s2 = 0.0
                    for (n in 0 until FRAME_SIZE) {
                        val x = pcm[pos + n].toDouble() * HAMMING[n].toDouble() / 32768.0
                        s0 = x + coeff * s1 - s2
                        s2 = s1
                        s1 = s0
                    }
                    val power = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(1e-12)
                    val logE = ln(power + 1e-9)
                    bandE[b] = logE
                    accum[b] += logE
                    totalBandE += power
                    weightedFreq += power * MEL_BAND_FREQS[b]
                }

                val lowE = (bandE[0] + bandE[1] + bandE[2] + bandE[3]) / 4.0
                val midE = (bandE[4] + bandE[5] + bandE[6] + bandE[7] + bandE[8] + bandE[9]) / 6.0
                val highE = (bandE[10] + bandE[11] + bandE[12] + bandE[13] + bandE[14] + bandE[15]) / 6.0
                val centroidNorm = (weightedFreq / totalBandE) / 4000.0

                accum[16] += lowE - midE
                accum[17] += midE - highE
                accum[18] += lowE - highE
                accum[19] += centroidNorm * 4.0
                accum[20] += fa.zcr * 10.0
                accum[21] += (fa.pitchHz / 350.0) * 4.0
                accum[22] += fa.voicing * 3.0
                accum[23] += ln((fa.rms / 32768.0).coerceAtLeast(1e-6)) * 0.5
            }
            pos += HOP_SIZE
        }

        if (voicedCount < 14 || pitches.isEmpty()) return null

        val emb = FloatArray(SpeakerVoiceprintStore.EMBEDDING_DIM) { i ->
            (accum[i] / voicedCount.toDouble()).toFloat()
        }
        SpeakerVoiceprintStore.normalizeL2(emb)

        pitches.sort()
        val medianPitch = pitches[pitches.size / 2]
        return VoiceprintSample(emb, medianPitch, voicedCount, isNeural = false)
    }

    private fun estimateQuickPitch(pcm: ShortArray, totalSamples: Int): Float {
        val pitches = mutableListOf<Float>()
        var pos = 0
        while (pos + FRAME_SIZE <= totalSamples) {
            val fa = analyzeFrame(pcm, pos, FRAME_SIZE, noiseFloorRms = 140f, musicActive = false)
            if (fa.pitchHz in 80f..350f) pitches.add(fa.pitchHz)
            pos += FRAME_SIZE
        }
        if (pitches.isEmpty()) return 155f
        pitches.sort()
        return pitches[pitches.size / 2]
    }

    /**
     * Thu trực tiếp 1 mẫu giọng nói (3 giây) để đăng ký / đặt tên trong Cài đặt.
     * Tự dùng AI CAM++ 192 chiều nếu đã tải sẵn, dự phòng về DSP 24 chiều nếu chưa tải.
     */
    @SuppressLint("MissingPermission")
    fun recordSampleBlocking(context: Context, durationMs: Long = 3200L): VoiceprintSample? {
        val totalSamples = (SAMPLE_RATE * durationMs / 1000L).toInt()
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FRAME_SIZE * 4)

        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }.getOrNull() ?: return null

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return null
        }

        val buffer = ShortArray(totalSamples)
        var offset = 0
        try {
            recorder.startRecording()
            while (offset < totalSamples) {
                val read = recorder.read(buffer, offset, (totalSamples - offset).coerceAtMost(1024))
                if (read <= 0) break
                offset += read
            }
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }

        val camPlus = CamPlusSpeakerOnnx(VoiceModelDownloader.camPlusFile(context))
        return try {
            camPlus.init()
            extractVoiceprintSmart(buffer, offset, camPlus)
        } finally {
            camPlus.close()
        }
    }

    fun describePitchVi(pitchHz: Float): String {
        return when {
            pitchHz < 145f -> "Giọng trầm (${pitchHz.toInt()} Hz)"
            pitchHz < 205f -> "Giọng trung (${pitchHz.toInt()} Hz)"
            else -> "Giọng cao (${pitchHz.toInt()} Hz)"
        }
    }
}
