package com.fadil.obdhud.alert

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import com.fadil.obdhud.assistant.VoiceModelDownloader
import com.fadil.obdhud.data.TtsVoicePreset
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.Random

/**
 * Động cơ giọng AI Neural tiếng Việt 100% OFFLINE — Supertonic 3 INT8 (Supertone / k2-fsa sherpa-onnx):
 * - 99M tham số, lượng tử hóa INT8 (~79 MB), chạy trực tiếp trên ONNX Runtime Android (CPU), không cần mạng 4G.
 * - Không cần espeak-ng hay từ điển IPA: tách trực tiếp ký tự NFKD Unicode với thẻ ngôn ngữ `<vi>...</vi>`.
 * - Hỗ trợ 4 chất giọng phòng thu 44.1 kHz (F1/F2/F3 nữ & M1 nam) tự động khớp theo TtsVoicePreset.
 * - Xuất WAV PCM 16-bit mono 44.1 kHz để đi qua bộ chuẩn hóa RMS + LoudnessEnhancer của TtsAlertEngine.
 */
object SupertonicViTtsOnnx {

    private data class VoiceStyle(
        val ttlData: FloatArray,
        val ttlShape: LongArray,
        val dpData: FloatArray,
        val dpShape: LongArray
    )

    private val lock = Any()
    private var ortEnv: OrtEnvironment? = null
    private var dpSession: OrtSession? = null
    private var teSession: OrtSession? = null
    private var veSession: OrtSession? = null
    private var vocSession: OrtSession? = null
    private var loadedDirPath: String = ""

    private var sampleRate: Int = 44100
    private var baseChunkSize: Int = 512
    private var chunkCompressFactor: Int = 6
    private var latentDim: Int = 24
    private var unicodeIndexer: IntArray = IntArray(0)
    private val styleCache = HashMap<String, VoiceStyle>(6)

    // 6 bước flow-matching ODE: cân bằng tuyệt vời giữa độ tự nhiên 44.1kHz và tốc độ CPU UIS7862
    private const val FLOW_MATCHING_STEPS = 6

    fun isReady(context: Context): Boolean = VoiceModelDownloader.isViTtsReady(context)

    fun release() {
        synchronized(lock) {
            runCatching { dpSession?.close() }
            runCatching { teSession?.close() }
            runCatching { veSession?.close() }
            runCatching { vocSession?.close() }
            dpSession = null
            teSession = null
            veSession = null
            vocSession = null
            loadedDirPath = ""
            unicodeIndexer = IntArray(0)
            styleCache.clear()
        }
    }

    private fun ensureLoadedLocked(context: Context): Boolean {
        val dir = VoiceModelDownloader.viTtsDir(context)
        if (!VoiceModelDownloader.isViTtsReady(context)) return false
        if (dpSession != null && teSession != null && veSession != null && vocSession != null &&
            loadedDirPath == dir.absolutePath && unicodeIndexer.isNotEmpty()
        ) {
            return true
        }

        return runCatching {
            releaseSessionsOnlyLocked()
            styleCache.clear()

            // 1. Đọc cấu hình tts.json
            val ttsJson = JSONObject(File(dir, "tts.json").readText(Charsets.UTF_8))
            val ae = ttsJson.optJSONObject("ae")
            val ttl = ttsJson.optJSONObject("ttl")
            sampleRate = (ae?.optInt("sample_rate", 44100) ?: 44100).coerceIn(16000, 48000)
            baseChunkSize = (ae?.optInt("base_chunk_size", 512) ?: 512).coerceIn(64, 2048)
            chunkCompressFactor = (ttl?.optInt("chunk_compress_factor", 6) ?: 6).coerceIn(1, 16)
            latentDim = (ttl?.optInt("latent_dim", 24) ?: 24).coerceIn(8, 128)

            // 2. Đọc bảng ánh xạ Unicode (unicode_indexer.json -> IntArray)
            val idxArr = JSONArray(File(dir, "unicode_indexer.json").readText(Charsets.UTF_8))
            val table = IntArray(idxArr.length()) { i -> idxArr.optInt(i, -1) }
            if (table.isEmpty()) return false
            unicodeIndexer = table

            // 3. Khởi tạo 4 ONNX Runtime sessions (2 luồng CPU mượt & mát đầu OXPRO)
            val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
            fun createSess(fileName: String): OrtSession {
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(2)
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                return env.createSession(File(dir, fileName).absolutePath, opts)
            }

            dpSession = createSess("duration_predictor.int8.onnx")
            teSession = createSess("text_encoder.int8.onnx")
            veSession = createSess("vector_estimator.int8.onnx")
            vocSession = createSess("vocoder.int8.onnx")
            loadedDirPath = dir.absolutePath
            true
        }.getOrElse {
            releaseSessionsOnlyLocked()
            false
        }
    }

    private fun releaseSessionsOnlyLocked() {
        runCatching { dpSession?.close() }
        runCatching { teSession?.close() }
        runCatching { veSession?.close() }
        runCatching { vocSession?.close() }
        dpSession = null
        teSession = null
        veSession = null
        vocSession = null
        loadedDirPath = ""
    }

    private fun loadVoiceStyleLocked(context: Context, preset: TtsVoicePreset): VoiceStyle? {
        val styleId = when (preset) {
            TtsVoicePreset.SWEET_YOUNG, TtsVoicePreset.ORIGINAL_DEFAULT -> "F1"
            TtsVoicePreset.WARM_CALM -> "F2"
            TtsVoicePreset.NEWS_CLEAR -> "F3"
            TtsVoicePreset.MALE_WARM -> "M1"
        }
        styleCache[styleId]?.let { return it }
        val dir = VoiceModelDownloader.viTtsDir(context)
        val file = File(dir, "$styleId.json").takeIf { it.exists() }
            ?: File(dir, "F1.json").takeIf { it.exists() }
            ?: return null

        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val ttlObj = root.getJSONObject("style_ttl")
            val dpObj = root.getJSONObject("style_dp")
            val ttlDims = parseLongArray(ttlObj.getJSONArray("dims"))
            val dpDims = parseLongArray(dpObj.getJSONArray("dims"))
            val ttlFloats = flattenJsonFloats(ttlObj.getJSONArray("data"))
            val dpFloats = flattenJsonFloats(dpObj.getJSONArray("data"))
            if (ttlFloats.isEmpty() || dpFloats.isEmpty()) return null
            val style = VoiceStyle(ttlFloats, ttlDims, dpFloats, dpDims)
            styleCache[styleId] = style
            style
        }.getOrNull()
    }

    private fun parseLongArray(arr: JSONArray): LongArray =
        LongArray(arr.length()) { i -> arr.getLong(i) }

    private fun flattenJsonFloats(arr: JSONArray): FloatArray {
        val out = ArrayList<Float>(1024)
        fun walk(a: JSONArray) {
            for (i in 0 until a.length()) {
                val v = a.get(i)
                if (v is JSONArray) {
                    walk(v)
                } else if (v is Number) {
                    out.add(v.toFloat())
                }
            }
        }
        walk(arr)
        return FloatArray(out.size) { out[it] }
    }

    /**
     * Tổng hợp câu tiếng Việt ra file WAV PCM 16-bit mono 44.1 kHz hoàn toàn offline.
     * Trả về true nếu thành công, false để TtsAlertEngine tự dự phòng mượt sang Google TTS.
     */
    fun synthesizeToWav(
        context: Context,
        rawText: String,
        outWavFile: File,
        speechRate: Float = 1.0f,
        preset: TtsVoicePreset = TtsVoicePreset.SWEET_YOUNG
    ): Boolean {
        val cleaned = preprocessVietnameseText(rawText)
        if (cleaned.isBlank()) return false

        synchronized(lock) {
            if (!ensureLoadedLocked(context)) return false
            val env = ortEnv ?: return false
            val dpSess = dpSession ?: return false
            val teSess = teSession ?: return false
            val veSess = veSession ?: return false
            val vocSess = vocSession ?: return false
            val style = loadVoiceStyleLocked(context, preset) ?: return false

            val textIds = encodeTextToIds(cleaned)
            if (textIds.size < 6) return false
            val seqLen = textIds.size
            val speed = speechRate.coerceIn(0.75f, 1.35f)

            return runCatching {
                val textMaskArr = FloatArray(seqLen) { 1.0f }
                val textIdsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(textIds), longArrayOf(1L, seqLen.toLong()))
                val textMaskTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(textMaskArr), longArrayOf(1L, 1L, seqLen.toLong()))
                val styleDpTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(style.dpData), style.dpShape)
                val styleTtlTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(style.ttlData), style.ttlShape)

                var textEmbTensor: OnnxTensor? = null
                var latentMaskTensor: OnnxTensor? = null
                var totalStepTensor: OnnxTensor? = null

                try {
                    // 1. Duration Predictor -> dự đoán độ dài câu (giây)
                    val dpInputs = mapOf(
                        "text_ids" to textIdsTensor,
                        "style_dp" to styleDpTensor,
                        "text_mask" to textMaskTensor
                    )
                    val rawDurationSec = dpSess.run(dpInputs).use { res ->
                        val t = res[0] as? OnnxTensor ?: return@runCatching false
                        t.floatBuffer?.get(0) ?: return@runCatching false
                    }
                    if (!rawDurationSec.isFinite() || rawDurationSec <= 0.05f) return@runCatching false
                    val durSec = (rawDurationSec / speed).coerceIn(0.25f, 14.0f)

                    // 2. Text Encoder -> text_emb [1, D, T]
                    val teInputs = mapOf(
                        "text_ids" to textIdsTensor,
                        "style_ttl" to styleTtlTensor,
                        "text_mask" to textMaskTensor
                    )
                    val textEmbData: FloatArray
                    val textEmbShape: LongArray
                    teSess.run(teInputs).use { res ->
                        val t = res[0] as? OnnxTensor ?: return@runCatching false
                        val info = t.info as? TensorInfo ?: return@runCatching false
                        textEmbShape = info.shape
                        val fb = t.floatBuffer ?: return@runCatching false
                        textEmbData = FloatArray(fb.remaining())
                        fb.get(textEmbData)
                    }
                    textEmbTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(textEmbData), textEmbShape)

                    // 3. Khởi tạo nhiễu Gaussian latent [1, ldim, latentLen]
                    val chunkSize = baseChunkSize * chunkCompressFactor
                    val ldim = latentDim * chunkCompressFactor
                    val wavLen = (durSec * sampleRate).toInt().coerceAtLeast(chunkSize)
                    val latentLen = ((wavLen + chunkSize - 1) / chunkSize).coerceIn(2, 320)

                    val rng = Random()
                    var xt = FloatArray(ldim * latentLen) { rng.nextGaussian().toFloat() }
                    val latentShape = longArrayOf(1L, ldim.toLong(), latentLen.toLong())
                    val latentMaskArr = FloatArray(latentLen) { 1.0f }
                    latentMaskTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(latentMaskArr), longArrayOf(1L, 1L, latentLen.toLong()))
                    totalStepTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(FLOW_MATCHING_STEPS.toFloat())), longArrayOf(1L))

                    // 4. Flow-Matching Vector Estimator (6 bước khử nhiễu ODE)
                    for (step in 0 until FLOW_MATCHING_STEPS) {
                        val noisyTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(xt), latentShape)
                        val curStepTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(step.toFloat())), longArrayOf(1L))
                        try {
                            val veInputs = mapOf(
                                "noisy_latent" to noisyTensor,
                                "text_emb" to textEmbTensor,
                                "style_ttl" to styleTtlTensor,
                                "latent_mask" to latentMaskTensor,
                                "text_mask" to textMaskTensor,
                                "current_step" to curStepTensor,
                                "total_step" to totalStepTensor
                            )
                            veSess.run(veInputs).use { res ->
                                val outT = res[0] as? OnnxTensor ?: return@runCatching false
                                val fb = outT.floatBuffer ?: return@runCatching false
                                val nextXt = FloatArray(fb.remaining())
                                fb.get(nextXt)
                                xt = nextXt
                            }
                        } finally {
                            runCatching { noisyTensor.close() }
                            runCatching { curStepTensor.close() }
                        }
                    }

                    // 5. Vocoder -> sóng âm 44.1 kHz PCM 16-bit
                    val finalLatentTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(xt), latentShape)
                    try {
                        vocSess.run(mapOf("latent" to finalLatentTensor)).use { res ->
                            val outT = res[0] as? OnnxTensor ?: return@runCatching false
                            val fb = outT.floatBuffer ?: return@runCatching false
                            val totalSamples = fb.remaining()
                            if (totalSamples < 256) return@runCatching false
                            val trimmedCount = minOf(totalSamples, wavLen).coerceAtLeast(256)
                            val pcm = ShortArray(trimmedCount)
                            for (i in 0 until trimmedCount) {
                                val v = (fb.get() * 32767.0f).toInt().coerceIn(-32768, 32767)
                                pcm[i] = v.toShort()
                            }
                            writeWav16Mono(outWavFile, pcm, sampleRate)
                        }
                    } finally {
                        runCatching { finalLatentTensor.close() }
                    }
                } finally {
                    runCatching { textIdsTensor.close() }
                    runCatching { textMaskTensor.close() }
                    runCatching { styleDpTensor.close() }
                    runCatching { styleTtlTensor.close() }
                    runCatching { textEmbTensor?.close() }
                    runCatching { latentMaskTensor?.close() }
                    runCatching { totalStepTensor?.close() }
                }
            }.getOrDefault(false)
        }
    }

    private fun preprocessVietnameseText(rawText: String): String {
        var s = rawText
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (s.isBlank()) return ""
        // Đảm bảo câu kết thúc bằng dấu chấm câu để Supertonic kết câu êm gọn, không bị dư hơi
        if (s.last() !in ".!?;:") {
            s = "$s."
        }
        return s
    }

    private fun encodeTextToIds(text: String): LongArray {
        val nfkd = Normalizer.normalize(text, Normalizer.Form.NFKD)
        val wrapped = "<vi>$nfkd</vi>"
        val ids = ArrayList<Long>(wrapped.length)
        var i = 0
        while (i < wrapped.length) {
            val cp = wrapped.codePointAt(i)
            i += Character.charCount(cp)
            if (cp in unicodeIndexer.indices) {
                val mapped = unicodeIndexer[cp]
                if (mapped >= 0) {
                    ids.add(mapped.toLong())
                }
            }
        }
        return LongArray(ids.size) { ids[it] }
    }

    private fun writeWav16Mono(file: File, pcm: ShortArray, sr: Int): Boolean {
        val dataBytes = pcm.size * 2
        val totalSize = 36 + dataBytes
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // Mono
            putInt(sr)
            putInt(sr * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()

        file.parentFile?.mkdirs()
        val part = File(file.parentFile, "${file.name}.part")
        return runCatching {
            BufferedOutputStream(FileOutputStream(part), 32 * 1024).use { bos ->
                bos.write(header)
                val bb = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
                for (s in pcm) {
                    if (bb.remaining() < 2) {
                        bos.write(bb.array(), 0, bb.position())
                        bb.clear()
                    }
                    bb.putShort(s)
                }
                if (bb.position() > 0) {
                    bos.write(bb.array(), 0, bb.position())
                }
                bos.flush()
            }
            if (file.exists()) file.delete()
            part.renameTo(file)
        }.getOrElse {
            runCatching { part.delete() }
            false
        }
    }
}
