package com.fadil.obdhud.assistant

import android.content.Context
import android.util.Base64
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.SharedHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Động cơ Siêu nhận dạng giọng nói Cloud ASR cứu hộ (809M Whisper Large-v3-Turbo + Gemini 2.5 Flash Audio):
 * - Tự động kích hoạt khi xe có mạng và môi trường quá ồn / đang mở nhạc lớn khiến Zipformer 68M offline
 *   bỏ sót hoặc đọc chưa rõ câu lệnh.
 * - Tầng 1 (Siêu tốc ~250–450ms): Gửi trực tiếp đoạn WAV 16kHz (~32 KB/giây) lên Groq
 *   `whisper-large-v3-turbo` (809M tham số, ngôn ngữ `vi`, xoay vòng danh sách Groq API Key người dùng đã nhập).
 * - Tầng 2 (Dự phòng đa phương thức): Nếu chưa có Groq Key hoặc chạm giới hạn -> gửi WAV qua Gemini 2.5 Flash
 *   Native Audio (`inlineData: audio/wav`) bằng Gemini API Key đã cấu hình.
 * - Bộ lọc chống ảo giác Whisper (Hallucination Filter): tự loại bỏ các câu phụ đề ảo thường gặp khi nhạc nền lớn.
 */
object CloudWhisperAsrRescue {

    private const val GROQ_TRANSCRIBE_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
    private const val GROQ_WHISPER_MODEL = "whisper-large-v3-turbo"
    private const val GEMINI_AUDIO_MODEL = "gemini-2.5-flash"

    private const val VI_CAR_PROMPT_HINT =
        "Lệnh điều khiển xe ô tô VinFast Fadil tiếng Việt: về màn hình chính, mở YouTube, mở bản đồ Vietmap, " +
            "mở cam 360, phát nhạc Zing MP3, đổi bài, tăng âm lượng, giảm âm lượng, tắt nhạc, gọi điện, " +
            "chỉ đường, kiểm tra tốc độ, nước mát, xăng, điện áp, bật tắt đèn viền HUD."

    private val HALLUCINATION_SUBSTRINGS = listOf(
        "cảm ơn các bạn đã theo dõi",
        "cảm ơn các bạn đã xem",
        "cảm ơn đã xem",
        "hẹn gặp lại",
        "hãy đăng ký kênh",
        "đăng ký kênh",
        "vui lòng đăng ký",
        "nhạc nền",
        "tiếng vỗ tay",
        "tiếng cười",
        "biên dịch",
        "phụ đề",
        "subscribe",
        "thank you for watching",
        "thanks for watching",
        "subtitles by",
        "amara.org",
        "mbc news",
        "ghiền mì gõ",
        "người dịch"
    )

    private val asrClient: OkHttpClient by lazy {
        SharedHttpClient.baseClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    fun isAvailable(context: Context): Boolean {
        val prefs = PrefsManager(context)
        if (!prefs.cloudWhisperRescueEnabled) return false
        if (!OnlineQuickLookupEngine.isOnline(context)) return false
        val hasGroq = prefs.groqEnabled && prefs.getGroqApiKeyList().isNotEmpty()
        val hasGemini = prefs.geminiApiKey.trim().length >= 20
        return hasGroq || hasGemini
    }

    /**
     * Nhận dạng lại đoạn PCM 16kHz mono bằng Cloud Whisper 809M (Groq) hoặc Gemini 2.5 Flash Audio.
     * Trả về cặp `(text, sourceLabel)` hoặc `null` nếu offline / không có key / kết quả là tạp âm.
     */
    fun transcribePcm(context: Context, pcm: ShortArray, length: Int = pcm.size): Pair<String, String>? {
        val n = length.coerceAtMost(pcm.size)
        if (n < 3_200) return null // < 0.2s quá ngắn
        if (!isAvailable(context)) return null

        val prefs = PrefsManager(context)
        val wavBytes = encodePcm16ToWav(pcm, n, sampleRate = 16_000)

        // Tầng 1: Groq whisper-large-v3-turbo (809M tham số, siêu nhanh & kháng nhạc cực mạnh)
        if (prefs.groqEnabled) {
            val groqKeys = prefs.getGroqApiKeyList()
            for (apiKey in groqKeys.take(3)) {
                val res = transcribeWithGroqWhisper(apiKey, wavBytes)
                if (!res.isNullOrBlank()) {
                    return res to "Whisper 809M"
                }
            }
        }

        // Tầng 2: Gemini 2.5 Flash Native Audio (đa phương thức)
        val geminiKey = prefs.geminiApiKey.trim()
        if (geminiKey.length >= 20) {
            val res = transcribeWithGeminiAudio(geminiKey, wavBytes)
            if (!res.isNullOrBlank()) {
                return res to "Gemini Audio"
            }
        }

        return null
    }

    private fun transcribeWithGroqWhisper(apiKey: String, wavBytes: ByteArray): String? {
        return runCatching {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    "cmd.wav",
                    wavBytes.toRequestBody("audio/wav".toMediaType())
                )
                .addFormDataPart("model", GROQ_WHISPER_MODEL)
                .addFormDataPart("language", "vi")
                .addFormDataPart("response_format", "json")
                .addFormDataPart("temperature", "0")
                .addFormDataPart("prompt", VI_CAR_PROMPT_HINT)
                .build()

            val request = Request.Builder()
                .url(GROQ_TRANSCRIBE_URL)
                .addHeader("Authorization", "Bearer $apiKey")
                .post(body)
                .build()

            asrClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string().orEmpty()
                if (raw.isBlank()) return@use null
                val text = JSONObject(raw).optString("text", "").trim()
                sanitizeTranscript(text)
            }
        }.getOrNull()
    }

    private fun transcribeWithGeminiAudio(apiKey: String, wavBytes: ByteArray): String? {
        return runCatching {
            val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
            val inlineData = JSONObject()
                .put("mimeType", "audio/wav")
                .put("data", b64)
            val audioPart = JSONObject().put("inlineData", inlineData)
            val textPart = JSONObject().put(
                "text",
                "Chép chính xác lời nói tiếng Việt của tài xế trong đoạn âm thanh này. " +
                    "Bỏ qua tiếng nhạc nền, ca sĩ hát và tiếng ồn xe. " +
                    "Chỉ trả về đúng câu nói (không giải thích, không ngoặc kép). Nếu không có người nói lệnh, trả về rỗng."
            )
            val userContent = JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(textPart).put(audioPart))
            val genConfig = JSONObject()
                .put("temperature", 0.0)
                .put("maxOutputTokens", 96)
                .put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            val root = JSONObject()
                .put("contents", JSONArray().put(userContent))
                .put("generationConfig", genConfig)

            val url = "https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_AUDIO_MODEL:generateContent?key=$apiKey"
            val request = Request.Builder()
                .url(url)
                .post(root.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            asrClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string().orEmpty()
                if (raw.isBlank()) return@use null
                val candidates = JSONObject(raw).optJSONArray("candidates") ?: return@use null
                if (candidates.length() == 0) return@use null
                val parts = candidates.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts") ?: return@use null
                val sb = StringBuilder()
                for (i in 0 until parts.length()) {
                    val t = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                    if (t.isNotBlank()) sb.append(t).append(' ')
                }
                sanitizeTranscript(sb.toString())
            }
        }.getOrNull()
    }

    private fun sanitizeTranscript(raw: String): String? {
        val cleaned = raw
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('"', '\'', '.', ',', '!', '?', ' ')
        if (cleaned.length < 2) return null
        val lower = cleaned.lowercase()
        if (HALLUCINATION_SUBSTRINGS.any { lower.contains(it) }) return null
        if (lower.startsWith("[") && lower.endsWith("]")) return null
        if (lower.startsWith("(") && lower.endsWith(")")) return null
        if (isRepeatedWhisperLoop(lower)) return null
        return cleaned
    }

    private fun isRepeatedWhisperLoop(lower: String): Boolean {
        val words = lower.split(Regex("""\s+""")).filter { it.isNotBlank() }
        if (words.size >= 3 && words.toSet().size == 1) return true
        if (words.size >= 6 && words.toSet().size <= 2) return true
        return false
    }

    private fun encodePcm16ToWav(pcm: ShortArray, length: Int, sampleRate: Int): ByteArray {
        val dataSize = length * 2
        val totalSize = 36 + dataSize
        val byteRate = sampleRate * 2
        val out = ByteArrayOutputStream(44 + dataSize)
        fun writeAscii(s: String) {
            for (ch in s) out.write(ch.code)
        }
        fun writeIntLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF)
            out.write((v shr 24) and 0xFF)
        }
        fun writeShortLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }

        writeAscii("RIFF")
        writeIntLE(totalSize)
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeIntLE(16)          // PCM subchunk size
        writeShortLE(1)         // AudioFormat = 1 (PCM)
        writeShortLE(1)         // NumChannels = 1 (Mono)
        writeIntLE(sampleRate)
        writeIntLE(byteRate)
        writeShortLE(2)         // BlockAlign
        writeShortLE(16)        // BitsPerSample
        writeAscii("data")
        writeIntLE(dataSize)
        for (i in 0 until length) {
            val s = pcm[i].toInt()
            out.write(s and 0xFF)
            out.write((s shr 8) and 0xFF)
        }
        return out.toByteArray()
    }
}
