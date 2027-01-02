package com.fadil.obdhud.alert

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import android.util.Log
import com.fadil.obdhud.data.PrefsManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Động cơ giọng nói AI tạo sinh Gemini 3.8 Flash TTS (gemini-3.8-flash-tts).
 * - Dùng chung Gemini API Key (hỗ trợ tự xoay vòng nhiều key, tự làm mát key bị 429).
 * - Trả về WAV 24 kHz 16-bit PCM chất lượng phòng thu giống hệt giọng Gemini Live.
 * - Khi mất mạng, timeout hoặc hết quota -> trả về false ngay để TtsAlertEngine tự lùi mượt về Google TTS.
 */
object GeminiFlashTtsEngine {

    private const val TAG = "GeminiFlashTts"
    private const val KEY_COOLDOWN_MS = 10 * 60_000L
    private const val CONNECT_TIMEOUT_MS = 4_500
    private const val READ_TIMEOUT_MS = 12_000

    private val MODEL_CHAIN = listOf(
        "gemini-3.8-flash-tts",
        "gemini-3.8-flash-lite-tts",
        "gemini-2.5-flash-tts"
    )

    data class GeminiVoiceOption(val id: String, val label: String)

    val CURATED_VOICES: List<GeminiVoiceOption> = listOf(
        GeminiVoiceOption("Aoede", "✨ Aoede — Nữ nhẹ nhàng (Chuẩn Gemini Live)"),
        GeminiVoiceOption("Kore", "💎 Kore — Nữ rõ ràng, sắc nét"),
        GeminiVoiceOption("Leda", "🌸 Leda — Nữ trẻ trung, tươi tắn"),
        GeminiVoiceOption("Sulafat", "☀️ Sulafat — Nữ ấm áp, gần gũi"),
        GeminiVoiceOption("Umbriel", "🎙️ Umbriel — Trợ lý ảo dễ chịu, tự nhiên"),
        GeminiVoiceOption("Achird", "😊 Achird — Thân thiện, giao tiếp mượt"),
        GeminiVoiceOption("Vindemiatrix", "🌿 Vindemiatrix — Nữ dịu dàng, êm ái"),
        GeminiVoiceOption("Puck", "⚡ Puck — Nam sôi nổi, vui vẻ"),
        GeminiVoiceOption("Charon", "📻 Charon — Nam trầm rõ, phát thanh"),
        GeminiVoiceOption("Orus", "🎯 Orus — Nam điềm đạm, chuyên nghiệp")
    )

    private val keyCooldownUntil = ConcurrentHashMap<String, Long>()
    private val rateRegex = Regex("rate=(\\d+)", RegexOption.IGNORE_CASE)

    data class SynthResult(
        val ok: Boolean,
        val errorMessage: String = "",
        val modelUsed: String = ""
    )

    fun isNetworkAvailable(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(false)
    }

    fun synthesizeToWav(
        context: Context,
        prefs: PrefsManager,
        text: String,
        outWavFile: File,
        voiceName: String = prefs.geminiTtsVoiceName
    ): SynthResult {
        val cleanText = text.trim()
        if (cleanText.isBlank()) return SynthResult(false, "Nội dung trống")
        if (!isNetworkAvailable(context)) return SynthResult(false, "Không có kết nối mạng")

        val allKeys = prefs.getGeminiApiKeyList()
        if (allKeys.isEmpty()) return SynthResult(false, "Chưa cấu hình Gemini API Key")

        val now = System.currentTimeMillis()
        val availableKeys = allKeys.filter { k -> (keyCooldownUntil[k] ?: 0L) <= now }
        if (availableKeys.isEmpty()) {
            return SynthResult(false, "Các Gemini API Key đang tạm nghỉ do chạm giới hạn lượt (429)")
        }

        val resolvedVoice = voiceName.trim().ifBlank { "Aoede" }
        var lastError = "Không thể tạo âm thanh từ Gemini TTS"

        for (apiKey in availableKeys) {
            var keyRateLimited = false
            for (modelId in MODEL_CHAIN) {
                val res = callGenerateSpeech(apiKey, modelId, cleanText, resolvedVoice, outWavFile)
                if (res.ok) return res
                lastError = res.errorMessage
                if (res.errorMessage.contains("429") || res.errorMessage.contains("RESOURCE_EXHAUSTED")) {
                    keyCooldownUntil[apiKey] = System.currentTimeMillis() + KEY_COOLDOWN_MS
                    keyRateLimited = true
                    break
                }
                if (res.errorMessage.contains("401") || res.errorMessage.contains("403") || res.errorMessage.contains("API_KEY_INVALID")) {
                    keyCooldownUntil[apiKey] = System.currentTimeMillis() + KEY_COOLDOWN_MS
                    keyRateLimited = true
                    break
                }
                // Chỉ fallback sang model kế tiếp nếu gặp 404 / model không hỗ trợ
                if (!res.errorMessage.contains("404") && !res.errorMessage.contains("NOT_FOUND")) {
                    break
                }
            }
            if (!keyRateLimited && !lastError.contains("404")) {
                // Lỗi mạng tạm thời -> thoát sớm để lùi về Google TTS ngay, tránh trễ câu
                break
            }
        }
        return SynthResult(false, lastError)
    }

    private fun callGenerateSpeech(
        apiKey: String,
        modelId: String,
        text: String,
        voiceName: String,
        outWavFile: File
    ): SynthResult {
        var conn: HttpURLConnection? = null
        return try {
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent?key=$apiKey"
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }

            val payload = JSONObject().apply {
                put("contents", JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", text)))
                    }
                ))
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName))
                        })
                    })
                })
            }

            conn.outputStream.use { os ->
                os.write(payload.toString().toByteArray(Charsets.UTF_8))
                os.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                val brief = body.take(180).replace('\n', ' ')
                Log.w(TAG, "[$modelId] HTTP $code: $brief")
                return SynthResult(false, "HTTP $code ($modelId): $brief")
            }

            val root = JSONObject(body)
            val candidates = root.optJSONArray("candidates")
                ?: return SynthResult(false, "Phản hồi không có candidates")
            val firstCand = candidates.optJSONObject(0)
                ?: return SynthResult(false, "Phản hồi candidates rỗng")
            val parts = firstCand.optJSONObject("content")?.optJSONArray("parts")
                ?: return SynthResult(false, "Phản hồi không có dữ liệu âm thanh")

            var audioB64 = ""
            var mimeType = ""
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                val inline = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data") ?: continue
                val d = inline.optString("data", "")
                if (d.isNotBlank()) {
                    audioB64 = d
                    mimeType = inline.optString("mimeType", inline.optString("mime_type", ""))
                    break
                }
            }
            if (audioB64.isBlank()) {
                return SynthResult(false, "Không tìm thấy inlineData âm thanh trong phản hồi")
            }

            val rawBytes = Base64.decode(audioB64, Base64.DEFAULT)
            if (rawBytes.size < 64) {
                return SynthResult(false, "Dữ liệu âm thanh quá ngắn (${rawBytes.size} bytes)")
            }

            val isAlreadyWav = rawBytes.size >= 44 &&
                rawBytes[0] == 'R'.code.toByte() &&
                rawBytes[1] == 'I'.code.toByte() &&
                rawBytes[2] == 'F'.code.toByte() &&
                rawBytes[3] == 'F'.code.toByte()

            outWavFile.parentFile?.mkdirs()
            if (isAlreadyWav) {
                BufferedOutputStream(FileOutputStream(outWavFile)).use { bos ->
                    bos.write(rawBytes)
                    bos.flush()
                }
            } else {
                val sampleRate = rateRegex.find(mimeType)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?.coerceIn(8000, 48000) ?: 24000
                writePcm16MonoAsWav(rawBytes, sampleRate, outWavFile)
            }

            SynthResult(true, modelUsed = modelId)
        } catch (t: Throwable) {
            Log.w(TAG, "[$modelId] Exception: ${t.message}")
            SynthResult(false, t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun writePcm16MonoAsWav(pcmBytes: ByteArray, sampleRate: Int, outFile: File) {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val dataSize = pcmBytes.size
        val chunkSize = 36 + dataSize

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(chunkSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM fmt chunk size
            putShort(1.toShort()) // AudioFormat = 1 (PCM)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()

        BufferedOutputStream(FileOutputStream(outFile)).use { bos ->
            bos.write(header)
            bos.write(pcmBytes)
            bos.flush()
        }
    }
}
