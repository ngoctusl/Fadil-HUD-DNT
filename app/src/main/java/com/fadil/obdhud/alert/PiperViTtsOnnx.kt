package com.fadil.obdhud.alert

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.fadil.obdhud.assistant.VoiceModelDownloader
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.Locale

/**
 * Động cơ đọc giọng AI Neural tiếng Việt 100% OFFLINE (Piper VITS - VAIS-1000 Medium, k2-fsa/sherpa-onnx)
 * chạy trực tiếp trên `com.microsoft.onnxruntime:onnxruntime-android` không cần mạng 4G, không cần espeak-ng C++.
 * - Sử dụng từ điển phát âm chuẩn `lexicon-vi.txt` + `tokens.txt` + `model.onnx` (~61 MB, tải 1 lần).
 * - Xuất trực tiếp file WAV PCM 16-bit mono (22050 Hz) để đi qua bộ khuếch đại 2-pass RMS + tanh limiter của TtsAlertEngine.
 */
object PiperViTtsOnnx {

    private val lock = Any()
    private var ortEnv: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var loadedModelPath: String = ""
    private var sampleRate: Int = 22050

    private val tokenToId = HashMap<String, Long>(256)
    private val lexicon = HashMap<String, List<String>>(16384)
    private var padId: Long = 0L
    private var bosId: Long = 1L
    private var eosId: Long = 2L
    private var spaceId: Long = 3L

    fun isReady(context: Context): Boolean = VoiceModelDownloader.isViTtsReady(context)

    fun release() {
        synchronized(lock) {
            runCatching { session?.close() }
            session = null
            loadedModelPath = ""
            tokenToId.clear()
            lexicon.clear()
        }
    }

    private fun ensureLoadedLocked(context: Context): Boolean {
        val dir = VoiceModelDownloader.viTtsDir(context)
        val modelFile = File(dir, "model.onnx")
        val tokensFile = File(dir, "tokens.txt")
        val lexiconFile = File(dir, "lexicon-vi.txt")
        if (!modelFile.exists() || !tokensFile.exists() || !lexiconFile.exists()) return false
        if (session != null && loadedModelPath == modelFile.absolutePath && tokenToId.isNotEmpty()) {
            return true
        }

        return runCatching {
            runCatching { session?.close() }
            session = null
            tokenToId.clear()
            lexicon.clear()

            // 1. Đọc tokens.txt (tách theo dấu cách cuối cùng để giữ nguyên ký tự khoảng trắng "  3")
            BufferedReader(InputStreamReader(FileInputStream(tokensFile), Charsets.UTF_8)).use { br ->
                br.forEachLine { rawLine ->
                    if (rawLine.isEmpty()) return@forEachLine
                    val lastSp = rawLine.lastIndexOf(' ')
                    if (lastSp <= 0 || lastSp >= rawLine.length - 1) return@forEachLine
                    val sym = rawLine.substring(0, lastSp)
                    val id = rawLine.substring(lastSp + 1).trim().toLongOrNull() ?: return@forEachLine
                    tokenToId[sym] = id
                }
            }
            if (tokenToId.isEmpty()) return false
            padId = tokenToId["_"] ?: 0L
            bosId = tokenToId["^"] ?: 1L
            eosId = tokenToId["$"] ?: 2L
            spaceId = tokenToId[" "] ?: 3L

            // 2. Đọc lexicon-vi.txt (mỗi dòng: <từ tiếng Việt> <âm vị IPA 1> <âm vị IPA 2> ...)
            BufferedReader(InputStreamReader(FileInputStream(lexiconFile), Charsets.UTF_8)).use { br ->
                br.forEachLine { rawLine ->
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachLine
                    val parts = trimmed.split(Regex("\\s+"))
                    if (parts.size < 2) return@forEachLine
                    val word = Normalizer.normalize(parts[0].lowercase(Locale("vi", "VN")), Normalizer.Form.NFC)
                    if (!lexicon.containsKey(word)) {
                        lexicon[word] = parts.subList(1, parts.size)
                    }
                }
            }
            if (lexicon.isEmpty()) return false

            // 3. Khởi tạo ONNX Runtime session (2 luồng vừa nhanh vừa mát đầu Android UIS7862)
            val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val sess = env.createSession(modelFile.absolutePath, opts)
            session = sess
            loadedModelPath = modelFile.absolutePath
            sampleRate = runCatching {
                sess.metadata.customMetadata["sample_rate"]?.toIntOrNull()
            }.getOrNull()?.takeIf { it in 8000..48000 } ?: 22050
            true
        }.getOrDefault(false)
    }

    /**
     * Tổng hợp câu tiếng Việt ra file WAV PCM 16-bit mono (22050 Hz) hoàn toàn offline.
     * Trả về true nếu thành công, false để TtsAlertEngine tự động dự phòng sang Google TTS.
     */
    fun synthesizeToWav(
        context: Context,
        rawText: String,
        outWavFile: File,
        speechRate: Float = 1.0f
    ): Boolean {
        val text = rawText.trim()
        if (text.isBlank()) return false
        synchronized(lock) {
            if (!ensureLoadedLocked(context)) return false
            val env = ortEnv ?: return false
            val sess = session ?: return false
            val tokenIds = textToTokenIds(text)
            if (tokenIds.size < 4) return false

            return runCatching {
                val inputNames = sess.inputNames.toList()
                val inName = inputNames.firstOrNull { it == "input" || it == "x" } ?: inputNames.first()
                val lenName = inputNames.firstOrNull { it.contains("length") }
                val scalesName = inputNames.firstOrNull { it.contains("scale") }

                val lengthScale = (1.0f / speechRate.coerceIn(0.72f, 1.38f)).coerceIn(0.72f, 1.42f)
                val inputs = HashMap<String, OnnxTensor>(3)
                val inputTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(tokenIds), longArrayOf(1L, tokenIds.size.toLong()))
                inputs[inName] = inputTensor
                var lenTensor: OnnxTensor? = null
                var scalesTensor: OnnxTensor? = null
                if (lenName != null) {
                    lenTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(tokenIds.size.toLong())), longArrayOf(1L))
                    inputs[lenName] = lenTensor
                }
                if (scalesName != null) {
                    scalesTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(0.667f, lengthScale, 0.8f)), longArrayOf(3L))
                    inputs[scalesName] = scalesTensor
                }

                try {
                    sess.run(inputs).use { result ->
                        val outTensor = result[0] as? OnnxTensor ?: return@runCatching false
                        val fb = outTensor.floatBuffer ?: return@runCatching false
                        val count = fb.remaining()
                        if (count < 256) return@runCatching false
                        val pcm = ShortArray(count)
                        for (i in 0 until count) {
                            val v = (fb.get() * 32767.0f).toInt().coerceIn(-32768, 32767)
                            pcm[i] = v.toShort()
                        }
                        writeWav16Mono(outWavFile, pcm, sampleRate)
                    }
                } finally {
                    runCatching { inputTensor.close() }
                    runCatching { lenTensor?.close() }
                    runCatching { scalesTensor?.close() }
                }
            }.getOrDefault(false)
        }
    }

    private fun textToTokenIds(rawText: String): LongArray {
        val expanded = expandNumbersToVietnamese(Normalizer.normalize(rawText, Normalizer.Form.NFC))
        val rawIds = ArrayList<Long>(expanded.length * 3)
        val tokens = Regex("[\\p{L}\\p{M}]+|[.,!?;:]").findAll(expanded).map { it.value }.toList()
        var needSpace = false

        for (tok in tokens) {
            if (tok.length == 1 && tok[0] in ".,!?;:") {
                val pId = tokenToId[tok] ?: tokenToId[","]
                if (pId != null) rawIds.add(pId)
                needSpace = true
                continue
            }
            if (needSpace) {
                rawIds.add(spaceId)
            }
            val low = tok.lowercase(Locale("vi", "VN"))
            val phonemes = lexicon[low]
            if (phonemes != null) {
                for (ph in phonemes) {
                    val id = tokenToId[ph]
                    if (id != null) {
                        rawIds.add(id)
                    } else {
                        for (ch in ph) {
                            tokenToId[ch.toString()]?.let { rawIds.add(it) }
                        }
                    }
                }
            } else {
                // Dự phòng khi gặp từ viết tắt/tiếng Anh chưa có trong từ điển
                for (ch in low) {
                    tokenToId[ch.toString()]?.let { rawIds.add(it) }
                }
            }
            needSpace = true
        }

        if (rawIds.isEmpty()) return LongArray(0)
        // Piper VITS interleave: [BOS, PAD, id0, PAD, id1, PAD, ..., EOS]
        val out = LongArray(rawIds.size * 2 + 2)
        var k = 0
        out[k++] = bosId
        out[k++] = padId
        for (id in rawIds) {
            out[k++] = id
            out[k++] = padId
        }
        out[out.lastIndex] = eosId
        return out
    }

    private fun expandNumbersToVietnamese(text: String): String {
        val withDecimals = Regex("(\\d+)[.,](\\d+)").replace(text) { m ->
            val intPart = m.groupValues[1].toIntOrNull()
            val fracPart = m.groupValues[2]
            if (intPart != null && intPart <= 9999) {
                val fracSpoken = fracPart.mapNotNull { it.digitToIntOrNull()?.let { d -> viDigit(d) } }.joinToString(" ")
                "${numberToViWords(intPart)} phẩy $fracSpoken"
            } else {
                m.value
            }
        }
        return Regex("\\b(\\d{1,4})\\b").replace(withDecimals) { m ->
            val n = m.groupValues[1].toIntOrNull()
            if (n != null) numberToViWords(n) else m.value
        }
    }

    private fun viDigit(d: Int): String = when (d) {
        0 -> "không"
        1 -> "một"
        2 -> "hai"
        3 -> "ba"
        4 -> "bốn"
        5 -> "năm"
        6 -> "sáu"
        7 -> "bảy"
        8 -> "tám"
        9 -> "chín"
        else -> ""
    }

    private fun numberToViWords(n: Int): String {
        if (n < 0) return "âm ${numberToViWords(-n)}"
        if (n < 10) return viDigit(n)
        if (n < 20) {
            val u = n % 10
            return when (u) {
                0 -> "mười"
                5 -> "mười lăm"
                else -> "mười ${viDigit(u)}"
            }
        }
        if (n < 100) {
            val t = n / 10
            val u = n % 10
            val tail = when (u) {
                0 -> ""
                1 -> " mốt"
                5 -> " lăm"
                else -> " ${viDigit(u)}"
            }
            return "${viDigit(t)} mươi$tail"
        }
        if (n < 1000) {
            val h = n / 100
            val rem = n % 100
            return when {
                rem == 0 -> "${viDigit(h)} trăm"
                rem < 10 -> "${viDigit(h)} trăm lẻ ${viDigit(rem)}"
                else -> "${viDigit(h)} trăm ${numberToViWords(rem)}"
            }
        }
        val th = n / 1000
        val rem = n % 1000
        return when {
            rem == 0 -> "${viDigit(th)} nghìn"
            rem < 10 -> "${viDigit(th)} nghìn không trăm lẻ ${viDigit(rem)}"
            rem < 100 -> "${viDigit(th)} nghìn không trăm ${numberToViWords(rem)}"
            else -> "${viDigit(th)} nghìn ${numberToViWords(rem)}"
        }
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
