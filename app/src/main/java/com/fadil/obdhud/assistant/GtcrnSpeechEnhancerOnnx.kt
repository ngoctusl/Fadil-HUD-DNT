package com.fadil.obdhud.assistant

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bộ lọc khử tạp âm giọng nói AI thời gian thực GTCRN 16kHz (ONNX Runtime, ~536 KB).
 * - Tách giọng nói con người khỏi tiếng ù lốp, gió điều hòa, tiếng máy và nhạc nền trong khoang lái
 *   trước khi đưa vào Zipformer Vi 68M ASR.
 * - Chạy theo luồng khung STFT 512 mẫu / bước nhảy 256 mẫu (16ms), cửa sổ sqrt-Hann,
 *   lưu trạng thái (conv_cache, tra_cache, inter_cache) theo chuẩn k2-fsa/sherpa-onnx `gtcrn_simple.onnx`.
 * - Không tốn CPU khi xe im lặng vì chỉ chạy trên câu nói đã được Silero VAD cắt gọn (~25–60ms/câu).
 */
class GtcrnSpeechEnhancerOnnx(private val modelFile: File) {

    companion object {
        private const val N_FFT = 512
        private const val HOP = 256
        private const val FREQ_BINS = N_FFT / 2 + 1 // 257
        // Giới hạn tối đa 6 giây PCM & ngân sách thời gian 450ms để tuyệt đối không làm nghẽn CPU khi xe đang mở nhạc
        private const val MAX_ENHANCE_SAMPLES = 96_000
        private const val MAX_ENHANCE_MS = 450L

        private val MIX_SHAPE = longArrayOf(1, FREQ_BINS.toLong(), 1, 2)
        private val CONV_CACHE_SHAPE = longArrayOf(2, 1, 16, 16, 33)
        private val TRA_CACHE_SHAPE = longArrayOf(2, 3, 1, 1, 16)
        private val INTER_CACHE_SHAPE = longArrayOf(2, 1, 33, 16)

        private const val CONV_CACHE_SIZE = 2 * 1 * 16 * 16 * 33
        private const val TRA_CACHE_SIZE = 2 * 3 * 1 * 1 * 16
        private const val INTER_CACHE_SIZE = 2 * 1 * 33 * 16

        // Cửa sổ sqrt-Hann chuẩn cho phân tích & tổng hợp STFT/ISTFT 50% overlap (COLA chính xác = 1.0)
        private val SQRT_HANN: FloatArray = FloatArray(N_FFT) { i ->
            val hann = 0.5 * (1.0 - cos(2.0 * PI * i / N_FFT))
            sqrt(hann.coerceAtLeast(0.0)).toFloat()
        }

        // Bảng lượng giác tiền tính cho Radix-2 FFT 512 điểm
        private val COS_TABLE: FloatArray = FloatArray(N_FFT / 2) { k ->
            cos(2.0 * PI * k / N_FFT).toFloat()
        }
        private val SIN_TABLE: FloatArray = FloatArray(N_FFT / 2) { k ->
            sin(2.0 * PI * k / N_FFT).toFloat()
        }
        private val BIT_REV: IntArray = IntArray(N_FFT) { i ->
            var x = i
            var r = 0
            for (b in 0 until 9) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            r
        }
    }

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null

    @Volatile
    var isReady: Boolean = false
        private set

    // Bộ đệm tái sử dụng (giảm cấp phát GC khi khử ồn liên tục)
    private val fftRe = FloatArray(N_FFT)
    private val fftIm = FloatArray(N_FFT)
    private val mixBuf = FloatArray(FREQ_BINS * 2)
    private val enhBuf = FloatArray(FREQ_BINS * 2)
    private val convCache = FloatArray(CONV_CACHE_SIZE)
    private val traCache = FloatArray(TRA_CACHE_SIZE)
    private val interCache = FloatArray(INTER_CACHE_SIZE)

    @Synchronized
    fun init(): Boolean {
        if (isReady) return true
        if (!modelFile.exists() || modelFile.length() < 350_000L) return false
        return runCatching {
            val ortEnv = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                // Mô hình RNN/Conv khung 16ms siêu nhỏ chạy 1 luồng SEQUENTIAL nhanh hơn & tránh tranh chấp spin-wait CPU khi mở nhạc
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val ortSession = ortEnv.createSession(modelFile.absolutePath, opts)
            env = ortEnv
            session = ortSession
            isReady = true
            true
        }.getOrElse {
            close()
            false
        }
    }

    /**
     * Khử tạp âm cho một đoạn câu nói PCM 16kHz (mono 16-bit).
     * Trả về bản sao PCM sạch cùng độ dài, hoặc trả lại nguyên bản nếu model chưa sẵn sàng / gặp lỗi.
     */
    @Synchronized
    fun enhanceUtterance(pcm16: ShortArray, length: Int = pcm16.size): ShortArray {
        val len = length.coerceAtMost(pcm16.size)
        if (!isReady || len < N_FFT || len > MAX_ENHANCE_SAMPLES) return pcm16.copyOf(len)
        val ortEnv = env ?: return pcm16.copyOf(len)
        val ortSession = session ?: return pcm16.copyOf(len)

        return runCatching {
            val deadlineNs = System.nanoTime() + MAX_ENHANCE_MS * 1_000_000L
            // Reset toàn bộ trạng thái cache cho mỗi câu nói độc lập
            convCache.fill(0f)
            traCache.fill(0f)
            interCache.fill(0f)

            val padLen = len + N_FFT
            val inputF = FloatArray(padLen)
            for (i in 0 until len) {
                inputF[i + HOP] = pcm16[i] / 32768f
            }

            val outAccum = FloatArray(padLen)
            val winNorm = FloatArray(padLen)

            var pos = 0
            var frameIdx = 0
            while (pos + N_FFT <= padLen) {
                if ((frameIdx and 7) == 7 && System.nanoTime() > deadlineNs) {
                    // Quá ngân sách 450ms (máy đang tải nặng khi mở nhạc/bản đồ) -> trả nguyên bản ngay, không bao giờ treo!
                    return@runCatching pcm16.copyOf(len)
                }
                frameIdx++
                // 1) Áp dụng cửa sổ sqrt-Hann & biến đổi FFT thuận 512 điểm
                for (i in 0 until N_FFT) {
                    fftRe[i] = inputF[pos + i] * SQRT_HANN[i]
                    fftIm[i] = 0f
                }
                fft512(fftRe, fftIm, inverse = false)

                for (k in 0 until FREQ_BINS) {
                    mixBuf[k * 2] = fftRe[k]
                    mixBuf[k * 2 + 1] = fftIm[k]
                }

                // 2) Suy luận GTCRN ONNX (1 khung 16ms)
                val tMix = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(mixBuf), MIX_SHAPE)
                val tConv = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(convCache), CONV_CACHE_SHAPE)
                val tTra = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(traCache), TRA_CACHE_SHAPE)
                val tInter = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(interCache), INTER_CACHE_SHAPE)
                try {
                    val inputs = mapOf(
                        "mix" to tMix,
                        "conv_cache" to tConv,
                        "tra_cache" to tTra,
                        "inter_cache" to tInter
                    )
                    ortSession.run(inputs).use { res ->
                        copyTensorToFloatArray(res[0] as OnnxTensor, enhBuf)
                        copyTensorToFloatArray(res[1] as OnnxTensor, convCache)
                        copyTensorToFloatArray(res[2] as OnnxTensor, traCache)
                        copyTensorToFloatArray(res[3] as OnnxTensor, interCache)
                    }
                } finally {
                    tMix.close()
                    tConv.close()
                    tTra.close()
                    tInter.close()
                }

                // 3) Khôi phục phổ đối xứng Hermitian & biến đổi IFFT 512 điểm
                fftRe[0] = enhBuf[0]
                fftIm[0] = 0f
                fftRe[N_FFT / 2] = enhBuf[(N_FFT / 2) * 2]
                fftIm[N_FFT / 2] = 0f
                for (k in 1 until N_FFT / 2) {
                    val re = enhBuf[k * 2]
                    val im = enhBuf[k * 2 + 1]
                    fftRe[k] = re
                    fftIm[k] = im
                    fftRe[N_FFT - k] = re
                    fftIm[N_FFT - k] = -im
                }
                fft512(fftRe, fftIm, inverse = true)

                // 4) Cộng chồng lấn (Overlap-Add) với cửa sổ sqrt-Hann
                for (i in 0 until N_FFT) {
                    val w = SQRT_HANN[i]
                    outAccum[pos + i] += fftRe[i] * w
                    winNorm[pos + i] += w * w
                }
                pos += HOP
            }

            // 5) Chuẩn hóa COLA & xuất PCM 16-bit
            val out = ShortArray(len)
            for (i in 0 until len) {
                val idx = i + HOP
                val denom = winNorm[idx]
                val v = if (denom > 1e-4f) outAccum[idx] / denom else outAccum[idx]
                val scaled = (v * 32768f).toInt().coerceIn(-32768, 32767)
                out[i] = scaled.toShort()
            }
            out
        }.getOrElse {
            pcm16.copyOf(len)
        }
    }

    private fun copyTensorToFloatArray(tensor: OnnxTensor, dest: FloatArray) {
        val fb = tensor.floatBuffer
        val count = minOf(fb.remaining(), dest.size)
        fb.get(dest, 0, count)
    }

    private fun fft512(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (i in 0 until N_FFT) {
            val j = BIT_REV[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var size = 2
        while (size <= N_FFT) {
            val half = size ushr 1
            val step = N_FFT / size
            var i = 0
            while (i < N_FFT) {
                var k = 0
                for (j in 0 until half) {
                    val c = COS_TABLE[k]
                    val s = if (inverse) SIN_TABLE[k] else -SIN_TABLE[k]
                    val idx1 = i + j
                    val idx2 = idx1 + half
                    val r2 = re[idx2]
                    val i2 = im[idx2]
                    val tr = r2 * c - i2 * s
                    val ti = r2 * s + i2 * c
                    re[idx2] = re[idx1] - tr
                    im[idx2] = im[idx1] - ti
                    re[idx1] += tr
                    im[idx1] += ti
                    k += step
                }
                i += size
            }
            size = size shl 1
        }
        if (inverse) {
            val invN = 1f / N_FFT.toFloat()
            for (i in 0 until N_FFT) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }

    @Synchronized
    fun close() {
        isReady = false
        runCatching { session?.close() }
        session = null
    }
}
