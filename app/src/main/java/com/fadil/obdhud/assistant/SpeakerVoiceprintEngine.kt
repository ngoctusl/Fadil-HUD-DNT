package com.fadil.obdhud.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
        val isNeural: Boolean = false,
        val previewPcm: ShortArray? = null,
        val dspEmbedding: FloatArray? = null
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

        val minMult = if (musicActive) 1.95f else 1.35f
        val minAbsRms = if (musicActive) 260f else 42f
        if (rms < minAbsRms || rms < noiseFloorRms * minMult) {
            return FrameAnalysis(rms, zcr, 0f, 0f, false)
        }

        if (zcr < 0.015f || zcr > 0.28f) {
            return FrameAnalysis(rms, zcr, 0f, 0f, false)
        }

        val minLag = SAMPLE_RATE / 350 // ~45
        val maxLag = (SAMPLE_RATE / 80).coerceAtMost(length / 2) // 200
        var bestLag = 0
        var bestCorr = 0.0

        var lag = minLag
        while (lag <= maxLag) {
            var corr = 0.0
            var e0 = 0.0
            var eLag = 0.0
            val limit = length - lag
            var i = 0
            while (i < limit) {
                val a = samples[offset + i].toDouble()
                val b = samples[offset + i + lag].toDouble()
                corr += a * b
                e0 += a * a
                eLag += b * b
                i += 2
            }
            val denom = sqrt(e0 * eLag)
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
                    isNeural = true,
                    previewPcm = copyPreviewClip(pcm, totalSamples),
                    dspEmbedding = dsp?.embedding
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
            val fa = analyzeFrame(pcm, pos, FRAME_SIZE, noiseFloorRms = 45f, musicActive = false)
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

        if (voicedCount < 5 || pitches.isEmpty()) return null

        val emb = FloatArray(SpeakerVoiceprintStore.EMBEDDING_DIM) { i ->
            (accum[i] / voicedCount.toDouble()).toFloat()
        }
        SpeakerVoiceprintStore.normalizeL2(emb)

        pitches.sort()
        val medianPitch = pitches[pitches.size / 2]
        return VoiceprintSample(emb, medianPitch, voicedCount, isNeural = false, previewPcm = copyPreviewClip(pcm, totalSamples))
    }

    private fun estimateQuickPitch(pcm: ShortArray, totalSamples: Int): Float {
        val pitches = mutableListOf<Float>()
        var pos = 0
        while (pos + FRAME_SIZE <= totalSamples) {
            val fa = analyzeFrame(pcm, pos, FRAME_SIZE, noiseFloorRms = 45f, musicActive = false)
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

        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )
        var recorder: AudioRecord? = null
        for (src in sources) {
            val candidate = runCatching {
                AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                recorder = candidate
                break
            } else {
                runCatching { candidate?.release() }
            }
        }
        val activeRec = recorder ?: return null

        val buffer = ShortArray(totalSamples)
        var offset = 0
        try {
            activeRec.startRecording()
            while (offset < totalSamples) {
                val read = activeRec.read(buffer, offset, (totalSamples - offset).coerceAtMost(1024))
                if (read <= 0) break
                offset += read
            }
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { activeRec.stop() }
            runCatching { activeRec.release() }
        }

        // Lọc thông cao 2 tầng (~140Hz) đồng nhất với AlwaysOnVoiceWatcher để cắt ù điều hòa/máy nổ trước khi khuếch đại mẫu đăng ký
        var hp1In = 0f; var hp1Out = 0f
        var hp2In = 0f; var hp2Out = 0f
        for (i in 0 until offset) {
            val x = buffer[i].toFloat()
            val y1 = 0.945f * (hp1Out + x - hp1In)
            hp1In = x; hp1Out = y1
            val y2 = 0.945f * (hp2Out + y1 - hp2In)
            hp2In = y1; hp2Out = y2
            buffer[i] = y2.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }

        // Khuếch đại mềm đoạn thu mẫu (tối đa 10x) để chủ xe nói giọng nhỏ đăng ký mẫu 1 lần là chuẩn ngay
        var peak = 0
        for (i in 0 until offset) {
            val a = kotlin.math.abs(buffer[i].toInt())
            if (a > peak) peak = a
        }
        if (peak in 50..18000) {
            val gain = (21000f / peak).coerceIn(1.1f, 10.0f)
            for (i in 0 until offset) {
                val boosted = buffer[i].toFloat() * gain
                val limited = if (kotlin.math.abs(boosted) > 24000f) {
                    val sign = if (boosted >= 0f) 1f else -1f
                    val over = (kotlin.math.abs(boosted) - 24000f) / 8767f
                    sign * (24000f + 8767f * kotlin.math.tanh(over.toDouble()).toFloat())
                } else boosted
                buffer[i] = limited.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }

        val camPlus = CamPlusSpeakerOnnx(VoiceModelDownloader.camPlusFile(context))
        return try {
            camPlus.init()
            extractVoiceprintSmart(buffer, offset, camPlus)
        } finally {
            camPlus.close()
        }
    }

    private const val MAX_PREVIEW_SAMPLES = SAMPLE_RATE * 5 // Tối đa 5 giây (~160 KB WAV)
    @Volatile
    private var activePreviewTrack: AudioTrack? = null

    private fun copyPreviewClip(pcm: ShortArray, totalSamples: Int): ShortArray? {
        val len = totalSamples.coerceAtMost(pcm.size).coerceAtMost(MAX_PREVIEW_SAMPLES)
        if (len < SAMPLE_RATE / 2) return null
        return pcm.copyOf(len)
    }

    /**
     * Lưu đoạn ghi âm ngắn (16kHz 16-bit mono WAV) để Chủ xe nghe lại khi xác nhận tên trong Cài đặt.
     */
    fun savePreviewWav(file: File, pcm: ShortArray): Boolean {
        val len = pcm.size.coerceAtMost(MAX_PREVIEW_SAMPLES)
        if (len < SAMPLE_RATE / 2) return false
        return runCatching {
            file.parentFile?.mkdirs()
            val dataBytes = len * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + dataBytes)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1) // PCM
                putShort(1) // Mono
                putInt(SAMPLE_RATE)
                putInt(SAMPLE_RATE * 2)
                putShort(2)
                putShort(16)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataBytes)
            }.array()
            val pcmBytes = ByteArray(dataBytes)
            val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until len) bb.putShort(pcm[i])
            FileOutputStream(file).use { out ->
                out.write(header)
                out.write(pcmBytes)
            }
            true
        }.getOrDefault(false)
    }

    fun getPreviewDurationSec(file: File): Float {
        if (!file.exists() || file.length() <= 44L) return 0f
        val samples = (file.length() - 44L) / 2L
        return samples.toFloat() / SAMPLE_RATE.toFloat()
    }

    fun stopPreviewPlayback() {
        val t = activePreviewTrack
        activePreviewTrack = null
        if (t != null) {
            runCatching { t.stop() }
            runCatching { t.release() }
        }
    }

    /**
     * Phát lại đoạn ghi âm ngắn của mẫu giọng nói qua loa xe (an toàn, tự ngắt clip cũ nếu bấm nhanh).
     */
    fun playPreviewWavAsync(file: File, onFinished: (() -> Unit)? = null): Boolean {
        if (!file.exists() || file.length() <= 44L) return false
        stopPreviewPlayback()
        Thread {
            var track: AudioTrack? = null
            try {
                val raw = file.readBytes()
                if (raw.size <= 44) return@Thread
                val pcmSize = raw.size - 44
                val minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                activePreviewTrack = track
                track.play()
                var offset = 44
                while (offset < raw.size && activePreviewTrack === track) {
                    val toWrite = (raw.size - offset).coerceAtMost(4096)
                    val written = track.write(raw, offset, toWrite)
                    if (written <= 0) break
                    offset += written
                }
                if (activePreviewTrack === track) {
                    val waitMs = ((pcmSize / 2L) * 1000L / SAMPLE_RATE).coerceIn(200L, 450L)
                    Thread.sleep(waitMs)
                }
            } catch (_: Throwable) {
            } finally {
                if (track != null) {
                    if (activePreviewTrack === track) activePreviewTrack = null
                    runCatching { track.stop() }
                    runCatching { track.release() }
                }
                onFinished?.invoke()
            }
        }.start()
        return true
    }

    fun describePitchVi(pitchHz: Float): String {
        return when {
            pitchHz < 145f -> "Giọng trầm (${pitchHz.toInt()} Hz)"
            pitchHz < 205f -> "Giọng trung (${pitchHz.toInt()} Hz)"
            else -> "Giọng cao (${pitchHz.toInt()} Hz)"
        }
    }
}
