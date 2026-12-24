package com.fadil.obdhud.dtc

import com.fadil.obdhud.data.DtcItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Tùy chọn giải thích mã lỗi chuyên sâu khi có mạng 4G bằng Gemini API hoặc Groq API (free tier).
 * Không phụ thuộc thư viện ngoài (dùng HttpURLConnection thuần để giữ APK nhẹ).
 */
object AiDtcExplainer {

    suspend fun explain(
        provider: String,
        apiKey: String,
        codes: List<DtcItem>
    ): Result<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Chưa nhập API Key trong Cài đặt."))
        }
        if (codes.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Không có mã lỗi nào để giải thích."))
        }

        val codeListText = codes.joinToString("\n") {
            val status = if (it.isPending) "Lỗi chờ (Mode 07)" else "Lỗi đã lưu (Mode 03)"
            "- ${it.code} ($status): ${it.titleVi}"
        }

        val prompt = """
            Tôi đang lái xe VinFast Fadil 2019 (động cơ 1.4L, hộp số CVT, nền tảng Opel Karl) chạy đường đèo dốc miền núi.
            Xe báo các mã lỗi OBD2 sau:
            $codeListText

            Hãy trả lời ngắn gọn, dễ hiểu bằng tiếng Việt theo 3 mục:
            1. Nguyên nhân phổ biến nhất trên dòng Fadil / Opel Karl.
            2. Mức độ nguy hiểm: Có thể chạy tiếp tạm thời để về gara không hay phải dừng ngay?
            3. Việc tài xế có thể tự kiểm tra nhanh tại chỗ (nước làm mát, nắp bình xăng, giắc cảm biến, ắc quy...).
        """.trimIndent()

        runCatching {
            if (provider.uppercase() == "GROQ") {
                callGroqApi(apiKey, prompt)
            } else {
                callGeminiApi(apiKey, prompt)
            }
        }
    }

    private fun callGeminiApi(apiKey: String, prompt: String): String {
        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 25000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }

        val body = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(
                    JSONObject().put("text", prompt)
                ))
            ))
        }

        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

        val responseCode = conn.responseCode
        val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
        val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
        if (responseCode !in 200..299) {
            throw RuntimeException("Lỗi Gemini API ($responseCode): ${text.take(200)}")
        }

        val root = JSONObject(text)
        return root.getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
            .trim()
    }

    private fun callGroqApi(apiKey: String, prompt: String): String {
        val endpoint = "https://api.groq.com/openai/v1/chat/completions"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 25000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Authorization", "Bearer $apiKey")
        }

        val body = JSONObject().apply {
            put("model", "llama-3.3-70b-versatile")
            put("temperature", 0.3)
            put("messages", JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                }
            ))
        }

        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

        val responseCode = conn.responseCode
        val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
        val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
        if (responseCode !in 200..299) {
            throw RuntimeException("Lỗi Groq API ($responseCode): ${text.take(200)}")
        }

        val root = JSONObject(text)
        return root.getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")
            .trim()
    }
}
