package com.fadil.obdhud.assistant

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bộ lọc khử tạp âm giọng nói AI hạng nặng DPDFNet8 / DPDFNet4 16kHz (Ceva-IP / k2-fsa/sherpa-onnx):
 * - Ưu tiên mô hình mạnh nhất **DPDFNet8** (8 khối Dual-Path RNN, 3.54M tham số, 4.37 GMACs, ~13.9 MB),
 *   tự dự phòng xuống **DPDFNet4** (2.84M tham số, ~11.1 MB) nếu máy chưa kịp tải bản 8.
 * - Tích hợp chuẩn trộn giới hạn suy hao (`attenuationLimitDb = 12 dB`, khuyến nghị chính thức từ sherpa-onnx)
 *   giúp triệt tiêu nhạc nền/tiếng lốp mạnh nhưng KHÔNG làm mất phụ âm s/x/ch/tr hay thanh điệu tiếng Việt.
 * - Tự đọc metadata ONNX (`n_fft`, `hop_length`, `win_len`, `win_type`) và tự ánh xạ toàn bộ các tensor trạng thái
 *   (cache/state) qua `session.inputInfo` / `session.outputInfo`.
 * - Chạy hậu kỳ theo câu trên luồng nền (không chặn AudioRecord), có ngân sách thời gian 2.0s.
 */
class DpdfNetSpeechEnhancerOnnx(
    private val primaryModelFile: File,
    private val fallbackModelFile: File? = null,
    private val attenuationLimitDb: Float = 12.0f
) {

    companion object {
        private const val MAX_ENHANCE_SAMPLES = 96_000 // Tối đa 6 giây @ 16kHz
        private const val MAX_ENHANCE_MS = 2_000L
        private const val MIN_MODEL_BYTES = 7_500_000L
    }

    private data class CacheSlot(
        val inputName: String,
        val outputName: String,
        val shape: LongArray,
        val buffer: FloatArray
    )

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var loadedModelFile: File? = null

    private var nFft: Int = 320
    private var hopLen: Int = 160
    private var freqBins: Int = 161
    private var window: FloatArray = FloatArray(0)
    private var cosMatrix: Array<FloatArray> = emptyArray()
    private var sinMatrix: Array<FloatArray> = emptyArray()

    private var specInputName: String = "spec"
    private var specOutputName: String = "enh"
    private var specInputShape: LongArray = longArrayOf(1L, 1L, 161L, 2L)
    private var channelFirstSpec: Boolean = false
    private var cacheSlots: List<CacheSlot> = emptyList()

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    var activeModelLabel: String = "DPDFNet"
        private set

    private fun pickBestModelFile(): File? {
        if (primaryModelFile.exists() && primaryModelFile.length() >= MIN_MODEL_BYTES) {
            return primaryModelFile
        }
        val fb = fallbackModelFile
        if (fb != null && fb.exists() && fb.length() >= MIN_MODEL_BYTES) {
            return fb
        }
        return null
    }

    @Synchronized
    fun init(): Boolean {
        val candidate = pickBestModelFile() ?: return false
        if (isReady && loadedModelFile?.absolutePath == candidate.absolutePath) return true
        // Nếu vừa tải xong model nặng hơn (DPDFNet8) -> đóng phiên cũ (DPDFNet4) để nâng cấp nóng
        if (isReady) {
            close()
        }
        return runCatching {
            val ortEnv = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setInterOpNumThreads(1)
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val ortSession = ortEnv.createSession(candidate.absolutePath, opts)
            val meta = runCatching { ortSession.metadata.customMetadata }.getOrDefault(emptyMap())

            val inputInfoMap = ortSession.inputInfo
            val outputInfoMap = ortSession.outputInfo
            val inputNames = inputInfoMap.keys.toList()
            val outputNames = outputInfoMap.keys.toList()
            if (inputNames.isEmpty() || outputNames.isEmpty()) {
                ortSession.close()
                return false
            }

            val chosenSpecIn = inputNames.firstOrNull { n ->
                val l = n.lowercase()
                l.contains("spec") || l.contains("mix") || l.contains("input") || l == "x"
            } ?: inputNames.first()
            val chosenSpecOut = outputNames.firstOrNull { n ->
                val l = n.lowercase()
                l.contains("enh") || l.contains("spec") || l.contains("out") || l == "y"
            } ?: outputNames.first()

            val specTi = inputInfoMap[chosenSpecIn]?.info as? TensorInfo
            val rawShape = specTi?.shape ?: longArrayOf(1L, 1L, 161L, 2L)
            val resolvedShape = LongArray(rawShape.size) { idx ->
                val d = rawShape[idx]
                if (d <= 0L) 1L else d
            }

            val metaNfft = meta["n_fft"]?.toIntOrNull() ?: meta["win_len"]?.toIntOrNull()
            val inferredBins = resolvedShape.firstOrNull { it > 4L }?.toInt()
            val detectedFft = when {
                metaNfft != null && metaNfft >= 128 -> metaNfft
                inferredBins != null && inferredBins >= 65 -> (inferredBins - 1) * 2
                else -> 320
            }
            val detectedHop = (meta["hop_length"]?.toIntOrNull() ?: meta["hop_size"]?.toIntOrNull() ?: (detectedFft / 2))
                .coerceIn(64, detectedFft)
            val detectedBins = detectedFft / 2 + 1
            val winType = meta["win_type"]?.lowercase().orEmpty()

            val lastDimIs2 = resolvedShape.lastOrNull() == 2L
            val chFirst = !lastDimIs2 && resolvedShape.any { it == 2L }

            val stateIns = inputNames.filter { it != chosenSpecIn }
            val stateOuts = outputNames.filter { it != chosenSpecOut }
            val slots = mutableListOf<CacheSlot>()
            for (idx in stateIns.indices) {
                val inName = stateIns[idx]
                val outName = stateOuts.getOrNull(idx) ?: continue
                val ti = inputInfoMap[inName]?.info as? TensorInfo ?: continue
                val s = LongArray(ti.shape.size) { d -> if (ti.shape[d] <= 0L) 1L else ti.shape[d] }
                var total = 1L
                for (dim in s) total *= dim
                if (total <= 0L || total > 6_000_000L) continue
                slots.add(CacheSlot(inName, outName, s, FloatArray(total.toInt())))
            }

            nFft = detectedFft
            hopLen = detectedHop
            freqBins = detectedBins
            specInputName = chosenSpecIn
            specOutputName = chosenSpecOut
            specInputShape = resolvedShape
            channelFirstSpec = chFirst
            cacheSlots = slots
            buildWindowAndDftTables(detectedFft, winType)

            env = ortEnv
            session = ortSession
            loadedModelFile = candidate
            activeModelLabel = if (candidate.name.contains("8")) "DPDFNet8" else "DPDFNet4"
            isReady = true
            true
        }.getOrElse {
            isReady = false
            false
        }
    }

    private fun buildWindowAndDftTables(n: Int, winType: String) {
        window = FloatArray(n) { i ->
            if (winType.contains("vorbis")) {
                val s = sin(PI * (i + 0.5) / n)
                sin(0.5 * PI * s * s).toFloat()
            } else {
                val hann = 0.5 * (1.0 - cos(2.0 * PI * i / n))
                sqrt(hann.coerceAtLeast(0.0)).toFloat()
            }
        }
        val bins = n / 2 + 1
        cosMatrix = Array(bins) { k ->
            FloatArray(n) { idx -> cos(2.0 * PI * k * idx / n).toFloat() }
        }
        sinMatrix = Array(bins) { k ->
            FloatArray(n) { idx -> sin(2.0 * PI * k * idx / n).toFloat() }
        }
    }

    /**
     * Khử ồn sâu 1 đoạn PCM 16-bit 16kHz bằng DPDFNet8/4 có trộn giới hạn suy hao (`attenuationLimitDb`).
     * Trả về bản gốc ngay lập tức nếu model chưa sẵn sàng, quá ngắn, hoặc vượt ngân sách 2.0s.
     */
    @Synchronized
    fun enhanceUtterance(pcm: ShortArray, length: Int = pcm.size): ShortArray {
        val n = length.coerceAtMost(pcm.size)
        if (!isReady || n < nFft || n > MAX_ENHANCE_SAMPLES) {
            return if (n == pcm.size) pcm else pcm.copyOf(n)
        }
        val ortEnv = env ?: return if (n == pcm.size) pcm else pcm.copyOf(n)
        val ortSession = session ?: return if (n == pcm.size) pcm else pcm.copyOf(n)

        return runCatching {
            val deadlineMs = System.currentTimeMillis() + MAX_ENHANCE_MS
            for (slot in cacheSlots) slot.buffer.fill(0f)

            val pad = nFft - hopLen
            val paddedLen = n + pad * 2
            val inFloat = FloatArray(paddedLen)
            for (i in 0 until n) {
                inFloat[pad + i] = pcm[i] / 32768.0f
            }
            val outFloat = FloatArray(paddedLen)
            val normBuf = FloatArray(paddedLen)

            val specBuf = FloatArray(freqBins * 2)
            val outRe = FloatArray(freqBins)
            val outIm = FloatArray(freqBins)
            val frameBuf = FloatArray(nFft)
            val invN = 1f / nFft

            // Hệ số trộn giới hạn suy hao chuẩn sherpa-onnx: noisyWeight = 10^(-L / 20)
            val noisyWeight = if (attenuationLimitDb > 0f && attenuationLimitDb < 100f) {
                10.0.pow((-attenuationLimitDb / 20.0)).toFloat().coerceIn(0f, 0.45f)
            } else {
                0f
            }
            val enhWeight = 1f - noisyWeight

            var pos = 0
            while (pos + nFft <= paddedLen) {
                if (System.currentTimeMillis() > deadlineMs) {
                    return if (n == pcm.size) pcm else pcm.copyOf(n)
                }

                for (i in 0 until nFft) {
                    frameBuf[i] = inFloat[pos + i] * window[i]
                }
                for (k in 0 until freqBins) {
                    val cRow = cosMatrix[k]
                    val sRow = sinMatrix[k]
                    var re = 0f
                    var im = 0f
                    for (i in 0 until nFft) {
                        val v = frameBuf[i]
                        re += v * cRow[i]
                        im -= v * sRow[i]
                    }
                    if (channelFirstSpec) {
                        specBuf[k] = re
                        specBuf[freqBins + k] = im
                    } else {
                        specBuf[k * 2] = re
                        specBuf[k * 2 + 1] = im
                    }
                }

                val inputs = HashMap<String, OnnxTensor>(1 + cacheSlots.size)
                val createdTensors = ArrayList<OnnxTensor>(1 + cacheSlots.size)
                try {
                    val specTensor = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(specBuf), specInputShape)
                    inputs[specInputName] = specTensor
                    createdTensors.add(specTensor)
                    for (slot in cacheSlots) {
                        val t = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(slot.buffer), slot.shape)
                        inputs[slot.inputName] = t
                        createdTensors.add(t)
                    }
                    ortSession.run(inputs).use { res ->
                        val enhTensor = (res.get(specOutputName).orElse(null) as? OnnxTensor)
                            ?: (res[0] as? OnnxTensor)
                            ?: return if (n == pcm.size) pcm else pcm.copyOf(n)
                        val enhFb = enhTensor.floatBuffer
                        val enhCount = enhFb.remaining().coerceAtMost(freqBins * 2)
                        val enhArr = FloatArray(enhCount)
                        enhFb.get(enhArr)
                        if (channelFirstSpec) {
                            for (k in 0 until freqBins) {
                                outRe[k] = enhArr.getOrElse(k) { 0f }
                                outIm[k] = enhArr.getOrElse(freqBins + k) { 0f }
                            }
                        } else {
                            for (k in 0 until freqBins) {
                                outRe[k] = enhArr.getOrElse(k * 2) { 0f }
                                outIm[k] = enhArr.getOrElse(k * 2 + 1) { 0f }
                            }
                        }
                        for (slot in cacheSlots) {
                            val outOpt = res.get(slot.outputName)
                            if (outOpt.isPresent) {
                                val ot = outOpt.get() as? OnnxTensor
                                val fb = ot?.floatBuffer
                                if (fb != null && fb.remaining() == slot.buffer.size) {
                                    fb.get(slot.buffer)
                                }
                            }
                        }
                    }
                } finally {
                    for (t in createdTensors) runCatching { t.close() }
                }

                for (i in 0 until nFft) {
                    var sum = outRe[0] * cosMatrix[0][i]
                    for (k in 1 until freqBins - 1) {
                        sum += 2f * (outRe[k] * cosMatrix[k][i] - outIm[k] * sinMatrix[k][i])
                    }
                    sum += outRe[freqBins - 1] * cosMatrix[freqBins - 1][i]
                    val w = window[i]
                    outFloat[pos + i] += (sum * invN) * w
                    normBuf[pos + i] += w * w
                }
                pos += hopLen
            }

            val result = ShortArray(n)
            var energySum = 0.0
            for (i in 0 until n) {
                val denom = normBuf[pad + i].coerceAtLeast(1e-4f)
                val enhanced = outFloat[pad + i] / denom
                if (!enhanced.isFinite()) {
                    return if (n == pcm.size) pcm else pcm.copyOf(n)
                }
                val blended = if (noisyWeight > 0f) {
                    enhanced * enhWeight + inFloat[pad + i] * noisyWeight
                } else {
                    enhanced
                }
                val s = (blended * 32767.0f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                result[i] = s.toShort()
                energySum += s.toDouble() * s.toDouble()
            }
            if (sqrt(energySum / n) < 4.0) {
                return if (n == pcm.size) pcm else pcm.copyOf(n)
            }
            result
        }.getOrElse {
            if (n == pcm.size) pcm else pcm.copyOf(n)
        }
    }

    @Synchronized
    fun close() {
        isReady = false
        loadedModelFile = null
        runCatching { session?.close() }
        session = null
        env = null
    }
}
