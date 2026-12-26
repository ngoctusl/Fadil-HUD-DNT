package com.fadil.obdhud.assistant

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/**
 * Bộ nhận dạng giọng nói Tiếng Việt 100% Offline chạy trên ONNX Runtime Android:
 * - Mô hình ưu tiên: Sherpa-ONNX Zipformer Vi 68M INT8 (huấn luyện trên 70.000 giờ tiếng Việt),
 *   tự động dự phòng bản 30M cũ (6.000 giờ) trong lúc đang chờ mạng tải bản 68M và tự nóng-chuyển ngay khi tải xong.
 * - Nhận trực tiếp mảng PCM 16kHz đã gom trọn câu từ AlwaysOnVoiceWatcher -> KHÔNG BAO GIỜ mất chữ đầu câu.
 * - Giải mã Greedy RNN-T (encoder.int8.onnx + decoder.onnx + joiner.int8.onnx + tokens.txt).
 */
class ZipformerViAsrOnnx(private val resolveModelDir: () -> File) {

    constructor(modelDir: File) : this({ modelDir })

    private var env: OrtEnvironment? = null
    private var encoderSession: OrtSession? = null
    private var decoderSession: OrtSession? = null
    private var joinerSession: OrtSession? = null
    private var tokens: List<String> = emptyList()
    private var loadedDirPath: String? = null

    private var encXName = "x"
    private var encLensName = "x_lens"
    private var encLensIsInt32 = false
    private var decYName = "y"
    private var decContextSize = 2
    private var decIsInt32 = false
    private var joinEncName = "encoder_out"
    private var joinDecName = "decoder_out"

    val isReady: Boolean
        get() = encoderSession != null && decoderSession != null && joinerSession != null && tokens.isNotEmpty()

    @Synchronized
    fun init(): Boolean {
        val modelDir = resolveModelDir()
        if (isReady && loadedDirPath == modelDir.absolutePath) return true

        val encFile = File(modelDir, "encoder.int8.onnx")
        val decFile = File(modelDir, "decoder.onnx")
        val joinFile = File(modelDir, "joiner.int8.onnx")
        val tokFile = File(modelDir, "tokens.txt")

        if (!encFile.exists() || encFile.length() < 15_000_000L) return isReady
        if (!decFile.exists() || decFile.length() < 2_000_000L) return isReady
        if (!joinFile.exists() || joinFile.length() < 500_000L) return isReady
        if (!tokFile.exists() || tokFile.length() < 5_000L) return isReady

        return runCatching {
            val loadedTokens = parseTokens(tokFile)
            if (loadedTokens.size < 100) return isReady

            // Giải phóng phiên cũ nếu đang nóng-chuyển từ bản 30M lên bản 68M
            if (loadedDirPath != null && loadedDirPath != modelDir.absolutePath) {
                close()
            }

            val e = OrtEnvironment.getEnvironment()
            val encThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            var enc: OrtSession? = null
            var dec: OrtSession? = null
            var join: OrtSession? = null
            try {
                OrtSession.SessionOptions().use { encOpts ->
                    encOpts.setIntraOpNumThreads(encThreads)
                    encOpts.setInterOpNumThreads(1)
                    enc = e.createSession(encFile.absolutePath, encOpts)
                }
                OrtSession.SessionOptions().use { smallOpts ->
                    smallOpts.setIntraOpNumThreads(1)
                    smallOpts.setInterOpNumThreads(1)
                    dec = e.createSession(decFile.absolutePath, smallOpts)
                    join = e.createSession(joinFile.absolutePath, smallOpts)
                }
            } catch (t: Throwable) {
                runCatching { enc?.close() }
                runCatching { dec?.close() }
                runCatching { join?.close() }
                throw t
            }
            val encSession = enc
            val decSession = dec
            val joinSession = join
            if (encSession == null || decSession == null || joinSession == null) {
                runCatching { enc?.close() }
                runCatching { dec?.close() }
                runCatching { join?.close() }
                return@runCatching false
            }

            // Tự động đọc tên và kiểu dữ liệu đầu vào từ metadata của ONNX
            val encNames = encSession.inputNames.toList()
            encXName = encNames.firstOrNull { it == "x" } ?: encNames.firstOrNull() ?: "x"
            encLensName = encNames.firstOrNull { it.contains("len") } ?: encNames.getOrElse(1) { "x_lens" }
            val lensInfo = encSession.inputInfo[encLensName]?.info as? TensorInfo
            encLensIsInt32 = lensInfo?.type?.name?.contains("INT32") == true

            decYName = decSession.inputNames.firstOrNull() ?: "y"
            val decInfo = decSession.inputInfo[decYName]?.info as? TensorInfo
            decIsInt32 = decInfo?.type?.name?.contains("INT32") == true
            val shape = decInfo?.shape
            decContextSize = if (shape != null && shape.size >= 2 && shape[1] in 1..4) shape[1].toInt() else 2

            val joinNames = joinSession.inputNames.toList()
            joinEncName = joinNames.firstOrNull { it.contains("enc") } ?: joinNames.firstOrNull() ?: "encoder_out"
            joinDecName = joinNames.firstOrNull { it.contains("dec") } ?: joinNames.getOrElse(1) { "decoder_out" }

            env = e
            encoderSession = encSession
            decoderSession = decSession
            joinerSession = joinSession
            tokens = loadedTokens
            loadedDirPath = modelDir.absolutePath
            true
        }.getOrDefault(isReady)
    }

    /**
     * Chuyển trọn câu PCM 16kHz thành văn bản Tiếng Việt (100% Offline).
     */
    @Synchronized
    fun transcribe(pcm: ShortArray, totalSamples: Int): String? {
        val e = env ?: return null
        val enc = encoderSession ?: return null
        val dec = decoderSession ?: return null
        val join = joinerSession ?: return null
        val safeSamples = totalSamples.coerceAtMost(pcm.size)
        if (tokens.isEmpty() || safeSamples < FRAME_SIZE * 6) return null

        val fbank = computeKaldiFbank80NoCmn(pcm, safeSamples) ?: return null
        val numFrames = fbank.size / NUM_MELS
        if (numFrames < 6) return null

        return runCatching {
            val xTensor = OnnxTensor.createTensor(
                e,
                FloatBuffer.wrap(fbank),
                longArrayOf(1L, numFrames.toLong(), NUM_MELS.toLong())
            )
            val lensTensor = if (encLensIsInt32) {
                OnnxTensor.createTensor(e, IntBuffer.wrap(intArrayOf(numFrames)), longArrayOf(1L))
            } else {
                OnnxTensor.createTensor(e, LongBuffer.wrap(longArrayOf(numFrames.toLong())), longArrayOf(1L))
            }

            val encOutFrames: Array<FloatArray>
            val encOutLen: Int
            try {
                enc.run(mapOf(encXName to xTensor, encLensName to lensTensor)).use { res ->
                    @Suppress("UNCHECKED_CAST")
                    val raw3d = res[0].value as Array<Array<FloatArray>>
                    encOutFrames = raw3d[0]
                    val rawLen = if (res.size() > 1) res[1].value else null
                    encOutLen = when (rawLen) {
                        is LongArray -> rawLen.firstOrNull()?.toInt() ?: encOutFrames.size
                        is IntArray -> rawLen.firstOrNull() ?: encOutFrames.size
                        else -> encOutFrames.size
                    }.coerceIn(0, encOutFrames.size)
                }
            } finally {
                xTensor.close()
                lensTensor.close()
            }

            if (encOutLen <= 0) return null

            // Greedy RNN-T decoding (tái sử dụng decTensor qua các khung blank để giảm ~50% cấp phát JNI tensor)
            val blankId = 0
            val context = IntArray(decContextSize) { blankId }
            var decOut = runDecoder(e, dec, context) ?: return null
            var decTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(decOut), longArrayOf(1L, decOut.size.toLong()))
            val emittedIds = mutableListOf<Int>()

            try {
                for (t in 0 until encOutLen) {
                    val encVec = encOutFrames[t]
                    val encTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(encVec), longArrayOf(1L, encVec.size.toLong()))
                    try {
                        var symbolsThisFrame = 0
                        while (symbolsThisFrame < MAX_SYMBOLS_PER_FRAME) {
                            val sym = runJoinerArgmax(join, encTensor, decTensor)
                            if (sym <= blankId || sym >= tokens.size) {
                                break
                            }
                            emittedIds.add(sym)
                            for (k in 0 until decContextSize - 1) {
                                context[k] = context[k + 1]
                            }
                            context[decContextSize - 1] = sym
                            val nextDecOut = runDecoder(e, dec, context) ?: break
                            decOut = nextDecOut
                            decTensor.close()
                            decTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(decOut), longArrayOf(1L, decOut.size.toLong()))
                            symbolsThisFrame++
                        }
                    } finally {
                        encTensor.close()
                    }
                }
            } finally {
                runCatching { decTensor.close() }
            }

            decodeTokensToVietnamese(emittedIds)
        }.getOrNull()
    }

    private fun runDecoder(e: OrtEnvironment, dec: OrtSession, context: IntArray): FloatArray? {
        val yTensor = if (decIsInt32) {
            OnnxTensor.createTensor(e, IntBuffer.wrap(context), longArrayOf(1L, context.size.toLong()))
        } else {
            val longs = LongArray(context.size) { context[it].toLong() }
            OnnxTensor.createTensor(e, LongBuffer.wrap(longs), longArrayOf(1L, context.size.toLong()))
        }
        return try {
            dec.run(mapOf(decYName to yTensor)).use { res ->
                val raw = res[0].value
                when (raw) {
                    is Array<*> -> (raw[0] as FloatArray).copyOf()
                    is FloatArray -> raw.copyOf()
                    else -> null
                }
            }
        } finally {
            yTensor.close()
        }
    }

    private fun runJoinerArgmax(
        join: OrtSession,
        encTensor: OnnxTensor,
        decTensor: OnnxTensor
    ): Int {
        return join.run(mapOf(joinEncName to encTensor, joinDecName to decTensor)).use { res ->
            val raw = res[0].value
            val logits = when (raw) {
                is Array<*> -> raw[0] as FloatArray
                is FloatArray -> raw
                else -> return 0
            }
            var bestIdx = 0
            var bestVal = Float.NEGATIVE_INFINITY
            for (i in logits.indices) {
                if (logits[i] > bestVal) {
                    bestVal = logits[i]
                    bestIdx = i
                }
            }
            bestIdx
        }
    }

    private fun decodeTokensToVietnamese(ids: List<Int>): String {
        if (ids.isEmpty()) return ""
        val sb = StringBuilder()
        for (id in ids) {
            val tok = tokens.getOrNull(id) ?: continue
            if (tok == "<blk>" || tok == "<unk>" || tok == "<sos/eos>" || tok == "<eps>") continue
            sb.append(tok)
        }
        return sb.toString()
            .replace("\u2581", " ")
            .replace(REGEX_MULTI_SPACE, " ")
            .trim()
            .lowercase(VI_LOCALE)
    }

    private fun parseTokens(file: File): List<String> {
        val pairs = mutableListOf<Pair<Int, String>>()
        file.forEachLine(Charsets.UTF_8) { line ->
            val trimmed = line.trimEnd()
            if (trimmed.isBlank()) return@forEachLine
            val idxSep = trimmed.lastIndexOf(' ')
            if (idxSep <= 0) return@forEachLine
            val sym = trimmed.substring(0, idxSep)
            val id = trimmed.substring(idxSep + 1).trim().toIntOrNull() ?: return@forEachLine
            pairs.add(id to sym)
        }
        val maxId = pairs.maxOfOrNull { it.first } ?: return emptyList()
        val arr = MutableList(maxId + 1) { "" }
        for ((id, sym) in pairs) {
            if (id in arr.indices) arr[id] = sym
        }
        return arr
    }

    @Synchronized
    fun close() {
        runCatching { encoderSession?.close() }
        runCatching { decoderSession?.close() }
        runCatching { joinerSession?.close() }
        encoderSession = null
        decoderSession = null
        joinerSession = null
        loadedDirPath = null
    }

    /**
     * Tính 80-dim Kaldi Log-Mel Fbank (16kHz, 25ms frame, 10ms hop, pre-emphasis 0.97, Povey window, không CMN).
     */
    private fun computeKaldiFbank80NoCmn(pcm: ShortArray, totalSamples: Int): FloatArray? {
        val numFrames = (totalSamples - FRAME_SIZE) / HOP_SIZE + 1
        if (numFrames <= 0) return null

        val out = FloatArray(numFrames * NUM_MELS)
        val real = DoubleArray(FFT_SIZE)
        val imag = DoubleArray(FFT_SIZE)
        val powerSpec = DoubleArray(FFT_BINS)

        for (f in 0 until numFrames) {
            val start = f * HOP_SIZE
            var mean = 0.0
            for (i in 0 until FRAME_SIZE) mean += pcm[start + i].toDouble()
            mean /= FRAME_SIZE

            real.fill(0.0)
            imag.fill(0.0)
            var prev = (pcm[start].toDouble() - mean) / 32768.0
            for (i in 0 until FRAME_SIZE) {
                val cur = (pcm[start + i].toDouble() - mean) / 32768.0
                val emph = if (i == 0) cur * 0.03 else (cur - 0.97 * prev)
                prev = cur
                real[i] = emph * POVEY_WINDOW[i]
            }

            fftRadix2(real, imag)

            for (k in 0 until FFT_BINS) {
                powerSpec[k] = real[k] * real[k] + imag[k] * imag[k]
            }

            val rowOffset = f * NUM_MELS
            for (m in 0 until NUM_MELS) {
                var sum = 0.0
                val weights = MEL_FILTERBANK[m]
                val binStart = MEL_BIN_STARTS[m]
                for (j in weights.indices) {
                    sum += powerSpec[binStart + j] * weights[j]
                }
                out[rowOffset + m] = ln(sum.coerceAtLeast(1e-10)).toFloat()
            }
        }
        return out
    }

    private fun fftRadix2(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenR = cos(ang)
            val wLenI = sin(ang)
            var i = 0
            while (i < n) {
                var wR = 1.0
                var wI = 0.0
                val half = len shr 1
                for (k in 0 until half) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + half] * wR - imag[i + k + half] * wI
                    val vI = real[i + k + half] * wI + imag[i + k + half] * wR
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + half] = uR - vR
                    imag[i + k + half] = uI - vI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }

    companion object {
        private val VI_LOCALE = Locale("vi", "VN")
        private val REGEX_MULTI_SPACE = Regex("""\s+""")
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_SIZE = 400
        private const val HOP_SIZE = 160
        private const val FFT_SIZE = 512
        private const val FFT_BINS = FFT_SIZE / 2 + 1
        private const val NUM_MELS = 80
        private const val LOW_FREQ = 20.0
        private const val HIGH_FREQ = 7600.0
        private const val MAX_SYMBOLS_PER_FRAME = 3

        private val POVEY_WINDOW = DoubleArray(FRAME_SIZE) { n ->
            (0.5 - 0.5 * cos(2.0 * PI * n / (FRAME_SIZE - 1))).pow(0.85)
        }

        private val MEL_BIN_STARTS: IntArray
        private val MEL_FILTERBANK: Array<DoubleArray>

        init {
            fun hzToMel(hz: Double) = 1127.0 * ln(1.0 + hz / 700.0)
            fun melToHz(mel: Double) = 700.0 * (exp(mel / 1127.0) - 1.0)

            val lowMel = hzToMel(LOW_FREQ)
            val highMel = hzToMel(HIGH_FREQ)
            val melPoints = DoubleArray(NUM_MELS + 2) { i ->
                lowMel + (highMel - lowMel) * i / (NUM_MELS + 1)
            }
            val binPoints = IntArray(NUM_MELS + 2) { i ->
                val hz = melToHz(melPoints[i])
                ((FFT_SIZE + 1) * hz / SAMPLE_RATE).toInt().coerceIn(0, FFT_BINS - 1)
            }

            MEL_BIN_STARTS = IntArray(NUM_MELS)
            MEL_FILTERBANK = Array(NUM_MELS) { m ->
                val left = binPoints[m]
                val center = binPoints[m + 1].coerceAtLeast(left + 1)
                val right = binPoints[m + 2].coerceAtLeast(center + 1).coerceAtMost(FFT_BINS - 1)
                MEL_BIN_STARTS[m] = left
                val len = (right - left + 1).coerceAtLeast(1)
                DoubleArray(len) { j ->
                    val bin = left + j
                    when {
                        bin < center -> (bin - left).toDouble() / (center - left).coerceAtLeast(1)
                        bin == center -> 1.0
                        else -> (right - bin).toDouble() / (right - center).coerceAtLeast(1)
                    }.coerceAtLeast(0.0)
                }
            }
        }
    }
}
