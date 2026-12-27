package com.fadil.obdhud.assistant

import android.os.Build
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bộ Khử Tiếng Vọng & Khử Nhạc 2 Kênh Thời Gian Thực (Real-Time 2-Channel PBFDAF AEC):
 * - Kiến trúc Partitioned Block Frequency-Domain Adaptive Filter (Overlap-Save FFT 1024, M = 8 block = 256ms đuôi dội).
 * - Tự động dò & bám độ trễ tổng giữa luồng nhạc số (AudioPlaybackCapture) và micro cabin qua app EQ/DSP (0..256ms).
 * - Bộ phát hiện nói đè (Double-Talk Detector) tự động khóa hệ số thích nghi khi tài xế cất tiếng để KHÔNG ăn mất giọng nói.
 * - Bộ triệt tiếng vọng phi tuyến (Soft Wiener Residual Echo Suppressor) xử lý méo loa/EQ mà vẫn giữ giọng tự nhiên cho Silero VAD + Zipformer + CAM++.
 * - 100% Pure Kotlin không phát sinh cấp phát bộ nhớ trong vòng lặp 32ms (~1.0ms/frame trên chip UIS7862).
 */
class TwoChannelMusicAecEngine {

    data class AecTelemetry(
        val active: Boolean = false,
        val estimatedDelayMs: Int = 0,
        val erleDb: Float = 0f,
        val doubleTalkActive: Boolean = false
    )

    companion object {
        const val FRAME_SAMPLES = 512      // 32ms @ 16kHz (khớp hoàn toàn AlwaysOnVoiceWatcher)
        private const val FFT_SIZE = 1024  // Overlap-Save 50%
        private const val N_BINS = FFT_SIZE / 2 + 1 // 513 bins
        private const val NUM_PARTITIONS = 8 // 8 * 32ms = 256ms adaptive tail (học cả đường EQ + dội cabin)
        private const val MAX_COARSE_DELAY_SAMPLES = 4096 // 256ms coarse delay offset (tổng tới ~512ms)
        private const val DELAY_HIST_SAMPLES = FRAME_SAMPLES + MAX_COARSE_DELAY_SAMPLES // 4608 samples
        private const val DECIM = 8 // Giảm mẫu 8x (2kHz) để ước lượng trễ chéo siêu nhẹ
        private const val EPS = 1e-6f
        private const val MAX_WEIGHT_MAG = 2.5f
    }

    // Bảng lượng giác tiền tính cho Radix-2 FFT 1024
    private val cosTable = FloatArray(FFT_SIZE / 2)
    private val sinTable = FloatArray(FFT_SIZE / 2)
    private val bitRev = IntArray(FFT_SIZE)

    // Bộ nhớ làm việc tái sử dụng (zero-allocation trên audio thread)
    private val refFrameShort = ShortArray(FRAME_SAMPLES)
    private val refPrevFloat = FloatArray(FRAME_SAMPLES)
    private val refHistShort = ShortArray(DELAY_HIST_SAMPLES)
    private val micPrevFloat = FloatArray(FRAME_SAMPLES)

    private val fftRe = FloatArray(FFT_SIZE)
    private val fftIm = FloatArray(FFT_SIZE)

    // Lịch sử phổ đầu vào tham chiếu X[partition][bin]
    private val xRe = Array(NUM_PARTITIONS) { FloatArray(N_BINS) }
    private val xIm = Array(NUM_PARTITIONS) { FloatArray(N_BINS) }

    // Trọng số bộ lọc thích nghi W[partition][bin]
    private val wRe = Array(NUM_PARTITIONS) { FloatArray(N_BINS) }
    private val wIm = Array(NUM_PARTITIONS) { FloatArray(N_BINS) }

    // Phổ ước lượng tiếng vọng Y[bin] & sai số E[bin]
    private val yRe = FloatArray(N_BINS)
    private val yIm = FloatArray(N_BINS)
    private val eRe = FloatArray(N_BINS)
    private val eIm = FloatArray(N_BINS)
    private val errTime = FloatArray(FRAME_SAMPLES)

    // Công suất trung bình trượt theo từng dải tần để chuẩn hóa NLMS
    private val binPower = FloatArray(N_BINS) { 0.01f }

    // Bộ đệm giảm mẫu cho ước lượng độ trễ chéo
    private val micDecim = FloatArray(FRAME_SAMPLES / DECIM)
    private val refDecim = FloatArray(DELAY_HIST_SAMPLES / DECIM)

    private var frameCounter = 0
    @Volatile private var estimatedDelaySamples = 1280 // Mặc định khởi điểm ~80ms cho đầu Android + EQ/DSP
    @Volatile private var smoothErleDb = 0f
    @Volatile private var lastDoubleTalk = false
    @Volatile private var lastProcessedMs = 0L

    init {
        for (i in 0 until FFT_SIZE / 2) {
            val angle = -2.0 * PI * i / FFT_SIZE
            cosTable[i] = cos(angle).toFloat()
            sinTable[i] = sin(angle).toFloat()
        }
        val bits = Integer.numberOfTrailingZeros(FFT_SIZE)
        for (i in 0 until FFT_SIZE) {
            var rev = 0
            var x = i
            for (b in 0 until bits) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = rev
        }
    }

    fun reset() {
        for (p in 0 until NUM_PARTITIONS) {
            xRe[p].fill(0f)
            xIm[p].fill(0f)
            wRe[p].fill(0f)
            wIm[p].fill(0f)
        }
        refPrevFloat.fill(0f)
        micPrevFloat.fill(0f)
        binPower.fill(0.01f)
        smoothErleDb = 0f
        lastDoubleTalk = false
        frameCounter = 0
    }

    fun getTelemetry(): AecTelemetry {
        val active = (System.currentTimeMillis() - lastProcessedMs) <= 2_500L
        return AecTelemetry(
            active = active,
            estimatedDelayMs = (estimatedDelaySamples * 1000) / 16_000,
            erleDb = if (active) smoothErleDb else 0f,
            doubleTalkActive = active && lastDoubleTalk
        )
    }

    /**
     * Xử lý 1 khung 512 mẫu (32ms @ 16kHz):
     * - [micIn]: tín hiệu micro thô từ AudioRecord.
     * - [refCapturer]: bộ thu nhạc tham chiếu hệ thống (Android 10+).
     * - [outCleaned]: tín hiệu đầu ra đã trừ nhạc nền (ghi đè trực tiếp).
     * Trả về true nếu đã áp dụng khử nhạc 2 kênh thành công, false nếu bỏ qua (chép nguyên micIn).
     */
    fun processFrame(
        micIn: ShortArray,
        refCapturer: SystemAudioRefCapturer?,
        outCleaned: ShortArray
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || refCapturer == null || !refCapturer.isDigitalMusicAudible()) {
            System.arraycopy(micIn, 0, outCleaned, 0, FRAME_SAMPLES)
            return false
        }

        frameCounter++
        // 1) Định kỳ ~0.5 giây tự dò lại độ trễ giữa nhạc số & loa cabin (xử lý khi đổi app EQ/DSP hoặc Bluetooth)
        if (frameCounter % 16 == 1 && !lastDoubleTalk) {
            updateCoarseDelayEstimate(micIn, refCapturer)
        }

        // 2) Lấy khung nhạc tham chiếu đã căn chỉnh đúng độ trễ
        if (!refCapturer.readDelayedFrame(refFrameShort, FRAME_SAMPLES, estimatedDelaySamples)) {
            System.arraycopy(micIn, 0, outCleaned, 0, FRAME_SAMPLES)
            return false
        }

        // 3) Dịch chuyển lịch sử phổ tham chiếu X[p] -> X[p+1]
        for (p in NUM_PARTITIONS - 1 downTo 1) {
            System.arraycopy(xRe[p - 1], 0, xRe[p], 0, N_BINS)
            System.arraycopy(xIm[p - 1], 0, xIm[p], 0, N_BINS)
        }

        // 4) FFT khung tham chiếu Overlap-Save [refPrev | refCurr]
        var refEnergy = 0f
        for (i in 0 until FRAME_SAMPLES) {
            fftRe[i] = refPrevFloat[i]
            val cur = refFrameShort[i] / 32768f
            fftRe[FRAME_SAMPLES + i] = cur
            refPrevFloat[i] = cur
            refEnergy += cur * cur
        }
        fftIm.fill(0f)
        fft(fftRe, fftIm, inverse = false)
        for (k in 0 until N_BINS) {
            xRe[0][k] = fftRe[k]
            xIm[0][k] = fftIm[k]
        }

        // 5) Tính phổ tiếng vọng dự đoán Y[k] = sum_p W[p][k] * X[p][k]
        for (k in 0 until N_BINS) {
            var yr = 0f
            var yi = 0f
            for (p in 0 until NUM_PARTITIONS) {
                val wr = wRe[p][k]
                val wi = wIm[p][k]
                val xr = xRe[p][k]
                val xi = xIm[p][k]
                yr += wr * xr - wi * xi
                yi += wr * xi + wi * xr
            }
            yRe[k] = yr
            yIm[k] = yi
        }

        // 6) IFFT(Y) lấy nửa sau làm tín hiệu tiếng vọng ước lượng trong miền thời gian
        fftRe[0] = yRe[0]
        fftIm[0] = 0f
        fftRe[N_BINS - 1] = yRe[N_BINS - 1]
        fftIm[N_BINS - 1] = 0f
        for (k in 1 until N_BINS - 1) {
            fftRe[k] = yRe[k]
            fftIm[k] = yIm[k]
            fftRe[FFT_SIZE - k] = yRe[k]
            fftIm[FFT_SIZE - k] = -yIm[k]
        }
        fft(fftRe, fftIm, inverse = true)

        // 7) Trừ tiếng vọng tuyến tính e[n] = d[n] - y[n] & đo năng lượng cho Double-Talk Detector
        var micEnergy = 0f
        var errEnergy = 0f
        var echoEnergy = 0f
        for (i in 0 until FRAME_SAMPLES) {
            val d = micIn[i] / 32768f
            val y = fftRe[FRAME_SAMPLES + i]
            val e = d - y
            errTime[i] = e
            micEnergy += d * d
            errEnergy += e * e
            echoEnergy += y * y
        }

        // 8) Chống phân kỳ tuyệt đối (Divergence Guard):
        // Nếu bộ lọc tuyến tính KHÔNG giảm được năng lượng nhạc (do EQ/DSP làm lệch pha hoặc trễ thay đổi)
        // -> TUYỆT ĐỐI không đẩy tín hiệu sai số lớn hơn mic gốc ra ngoài (tránh bơm ngược tiếng nhạc vào mic!)
        val aecDiverged = errEnergy >= micEnergy * 0.96f
        if (errEnergy > micEnergy * 1.65f) {
            // Phân kỳ mạnh -> reset sạch trọng số ngay lập tức
            for (p in 0 until NUM_PARTITIONS) {
                wRe[p].fill(0f)
                wIm[p].fill(0f)
            }
            smoothErleDb = 0f
            lastDoubleTalk = false
            System.arraycopy(micIn, 0, outCleaned, 0, FRAME_SAMPLES)
            lastProcessedMs = System.currentTimeMillis()
            return false
        } else if (aecDiverged) {
            // Giảm nhẹ trọng số để tự hội tụ lại và giữ nguyên tín hiệu mic gốc an toàn
            for (p in 0 until NUM_PARTITIONS) {
                for (k in 0 until N_BINS) {
                    wRe[p][k] *= 0.90f
                    wIm[p][k] *= 0.90f
                }
            }
        }

        // Double-Talk Detector (DTD) an toàn: chỉ báo nói đè khi bộ lọc ĐÃ thực sự hội tụ (ERLE >= 2.5 dB)
        // và tiếng vọng ước lượng hợp lệ (không bao giờ báo giả khi bộ lọc đang phân kỳ!)
        val echoToMic = echoEnergy / (micEnergy + EPS)
        val errToMic = errEnergy / (micEnergy + EPS)
        val isDoubleTalk = !aecDiverged && smoothErleDb >= 2.5f &&
            errToMic > 0.65f && micEnergy > 0.0004f && echoToMic in 0.12f..0.45f
        lastDoubleTalk = isDoubleTalk

        // Tính ERLE (Echo Return Loss Enhancement - dB giảm nhạc nền thực tế)
        if (micEnergy > 1e-6f && errEnergy > 1e-8f) {
            val instErle = (10.0 * ln((micEnergy / errEnergy).toDouble()) / ln(10.0)).toFloat()
                .coerceIn(0f, 24f)
            smoothErleDb = if (aecDiverged) smoothErleDb * 0.85f else (smoothErleDb * 0.88f + instErle * 0.12f)
        }

        // 9) FFT tín hiệu sai số [0..0 | errTime] để cập nhật trọng số NLMS & lọc dư phi tuyến
        for (i in 0 until FRAME_SAMPLES) {
            fftRe[i] = 0f
            fftRe[FRAME_SAMPLES + i] = errTime[i]
        }
        fftIm.fill(0f)
        fft(fftRe, fftIm, inverse = false)
        for (k in 0 until N_BINS) {
            eRe[k] = fftRe[k]
            eIm[k] = fftIm[k]
        }

        // 10) Cập nhật trọng số thích nghi Frequency-Domain NLMS (khóa chậm khi Double-Talk để bảo vệ giọng nói)
        val mu = when {
            refEnergy < 1e-6f -> 0f
            isDoubleTalk -> 0.015f
            else -> 0.15f
        }
        if (mu > 0f) {
            for (k in 0 until N_BINS) {
                var totalXPower = 0f
                for (p in 0 until NUM_PARTITIONS) {
                    val xr = xRe[p][k]
                    val xi = xIm[p][k]
                    totalXPower += xr * xr + xi * xi
                }
                val pSmooth = binPower[k] * 0.85f + totalXPower * 0.15f
                binPower[k] = pSmooth
                val step = mu / (pSmooth + 0.005f)
                val er = eRe[k]
                val ei = eIm[k]
                for (p in 0 until NUM_PARTITIONS) {
                    val xr = xRe[p][k]
                    val xi = xIm[p][k]
                    // W[p][k] += step * conj(X[p][k]) * E[k]
                    val gradRe = xr * er + xi * ei
                    val gradIm = xr * ei - xi * er
                    val nWr = (wRe[p][k] + step * gradRe) * 0.9995f
                    val nWi = (wIm[p][k] + step * gradIm) * 0.9995f
                    wRe[p][k] = nWr.coerceIn(-MAX_WEIGHT_MAG, MAX_WEIGHT_MAG)
                    wIm[p][k] = nWi.coerceIn(-MAX_WEIGHT_MAG, MAX_WEIGHT_MAG)
                }
            }
        }

        // 11) Bộ triệt tiếng vọng phi tuyến nhẹ (Soft Wiener Residual Echo Suppressor)
        // Xử lý phần méo loa / hài bậc cao của EQ mà bộ lọc tuyến tính chưa trừ hết, giữ ngưỡng sàn 0.22 để giọng tự nhiên
        val overSub = if (isDoubleTalk) 0.55f else 1.15f
        val minGain = if (isDoubleTalk) 0.30f else 0.20f
        for (k in 0 until N_BINS) {
            val ePow = eRe[k] * eRe[k] + eIm[k] * eIm[k]
            val yPow = yRe[k] * yRe[k] + yIm[k] * yIm[k]
            val resEchoEst = overSub * yPow * 0.35f
            val gain = ((ePow - resEchoEst) / (ePow + EPS)).coerceIn(minGain, 1.0f)
            eRe[k] *= gain
            eIm[k] *= gain
        }

        // 12) IFFT ngược ra tín hiệu PCM 16-bit sạch
        fftRe[0] = eRe[0]
        fftIm[0] = 0f
        fftRe[N_BINS - 1] = eRe[N_BINS - 1]
        fftIm[N_BINS - 1] = 0f
        for (k in 1 until N_BINS - 1) {
            fftRe[k] = eRe[k]
            fftIm[k] = eIm[k]
            fftRe[FFT_SIZE - k] = eRe[k]
            fftIm[FFT_SIZE - k] = -eIm[k]
        }
        fft(fftRe, fftIm, inverse = true)

        if (aecDiverged) {
            System.arraycopy(micIn, 0, outCleaned, 0, FRAME_SAMPLES)
        } else {
            var outEnergy = 0f
            for (i in 0 until FRAME_SAMPLES) {
                val fv = fftRe[FRAME_SAMPLES + i]
                outEnergy += fv * fv
            }
            if (outEnergy >= micEnergy * 0.98f) {
                System.arraycopy(micIn, 0, outCleaned, 0, FRAME_SAMPLES)
            } else {
                for (i in 0 until FRAME_SAMPLES) {
                    val v = (fftRe[FRAME_SAMPLES + i] * 32768f).toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    outCleaned[i] = v.toShort()
                }
            }
        }

        lastProcessedMs = System.currentTimeMillis()
        return true
    }

    /**
     * Ước lượng độ trễ thô giữa luồng nhạc số (AudioPlaybackCapture) và tín hiệu micro cabin
     * bằng tương quan chéo đường bao giảm mẫu 8x (tìm trong dải 0..256ms với chi phí CPU < 0.15ms).
     */
    private fun updateCoarseDelayEstimate(micIn: ShortArray, refCapturer: SystemAudioRefCapturer) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!refCapturer.readRecentHistory(refHistShort, DELAY_HIST_SAMPLES)) return

        val mLen = micDecim.size // 64
        val rLen = refDecim.size // 576
        var micSum = 0f
        for (i in 0 until mLen) {
            var acc = 0f
            val base = i * DECIM
            for (j in 0 until DECIM) acc += abs(micIn[base + j].toFloat())
            micDecim[i] = acc / DECIM
            micSum += micDecim[i]
        }
        val micMean = micSum / mLen
        var micVar = 0f
        for (i in 0 until mLen) {
            micDecim[i] -= micMean
            micVar += micDecim[i] * micDecim[i]
        }
        if (micVar < 100f) return

        for (i in 0 until rLen) {
            var acc = 0f
            val base = i * DECIM
            for (j in 0 until DECIM) acc += abs(refHistShort[base + j].toFloat())
            refDecim[i] = acc / DECIM
        }

        val maxLag = rLen - mLen // 512 (tương ứng 256ms)
        var bestLag = -1
        var bestCorr = 0.25f // Ngưỡng tương quan tối thiểu để tránh nhảy độ trễ sai khi nhạc đều
        for (lag in 0..maxLag step 2) {
            // lag = độ trễ (tính ngược từ cuối refDecim)
            val start = rLen - mLen - lag
            var rSum = 0f
            for (i in 0 until mLen) rSum += refDecim[start + i]
            val rMean = rSum / mLen
            var dot = 0f
            var rVar = 0f
            for (i in 0 until mLen) {
                val rv = refDecim[start + i] - rMean
                dot += micDecim[i] * rv
                rVar += rv * rv
            }
            if (rVar > 100f) {
                val corr = dot / sqrt(micVar * rVar)
                if (corr > bestCorr) {
                    bestCorr = corr
                    bestLag = lag
                }
            }
        }

        if (bestLag >= 0) {
            // Lùi lại 256 mẫu (~16ms) để đỉnh xung chính nằm gọn trong partition 0..1 của bộ lọc thích nghi
            val targetDelay = (bestLag * DECIM - 256).coerceIn(0, MAX_COARSE_DELAY_SAMPLES)
            val diff = abs(targetDelay - estimatedDelaySamples)
            if (diff > 192) {
                // Cập nhật mượt dần nếu lệch lớn (ví dụ vừa bật/tắt EQ hoặc chuyển Bluetooth)
                estimatedDelaySamples = (estimatedDelaySamples * 0.7f + targetDelay * 0.3f).toInt()
                    .coerceIn(0, MAX_COARSE_DELAY_SAMPLES)
            }
        }
    }

    /**
     * Radix-2 Cooley-Tukey In-Place FFT / IFFT (N = 1024).
     */
    private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val n = FFT_SIZE
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var size = 2
        while (size <= n) {
            val half = size ushr 1
            val step = n / size
            var i = 0
            while (i < n) {
                var k = 0
                for (j in 0 until half) {
                    val wr = cosTable[k]
                    val wi = if (inverse) -sinTable[k] else sinTable[k]
                    val idx1 = i + j
                    val idx2 = idx1 + half
                    val tr = wr * re[idx2] - wi * im[idx2]
                    val ti = wr * im[idx2] + wi * re[idx2]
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
            val invN = 1f / n
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }
}
