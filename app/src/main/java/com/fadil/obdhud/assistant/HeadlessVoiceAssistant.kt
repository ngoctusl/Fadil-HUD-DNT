package com.fadil.obdhud.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripStats
import com.fadil.obdhud.ui.MainActivity

/**
 * Trợ lý giọng nói chạy ngầm 100% KHÔNG MỞ TAB (Headless Voice Co-Pilot):
 * - Nghe trực tiếp ngay trong ObdForegroundService, hiển thị phụ đề & câu trả lời
 *   ngay trên thanh HUD nổi mà không che Vietmap Live hay màn hình chính.
 * - Tầng 1: Lệnh điều khiển xe/nhạc/bản đồ/LED tức thì (LocalVoiceCommandRouter).
 * - Tầng 1.5: Bộ não hội thoại & kiến thức Tiếng Việt 100% Offline (<5ms).
 * - Tầng 2: CHỈ mở GeminiWebViewActivity kèm sẵn câu hỏi khi người dùng thực sự cần tra mạng online.
 */
class HeadlessVoiceAssistant(
    private val context: Context,
    private val telemetryProvider: () -> TelemetryData,
    private val tripStatsProvider: () -> TripStats,
    private val onSpeak: (text: String, queueAdd: Boolean) -> Unit,
    private val onVoiceUiUpdate: (header: String, body: String, isListening: Boolean, durationMs: Long) -> Unit,
    private val onVoiceUiClear: () -> Unit,
    private val onPauseAmbientMic: (paused: Boolean) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var hasCommittedTurn = false
    private var lastPartialText = ""
    private var partialCommitRunnable: Runnable? = null

    fun toggleListen() {
        mainHandler.post {
            if (isListening) {
                stopListening(showCancelUi = true)
            } else {
                startListening()
            }
        }
    }

    fun shutdown() {
        mainHandler.post {
            clearPartialCommitTimer()
            isListening = false
            runCatching { speechRecognizer?.cancel() }
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            onPauseAmbientMic(false)
        }
    }

    private fun startListening() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(context, "Quý khách cần cấp quyền Micro trong ứng dụng để nói chuyện rảnh tay.", Toast.LENGTH_LONG).show()
            runCatching {
                context.startActivity(
                    Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        putExtra(MainActivity.EXTRA_USER_EXPLICIT_OPEN, true)
                    }
                )
            }
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onSpeak("Màn hình chưa có dịch vụ nhận dạng giọng nói Google.", false)
            return
        }

        onPauseAmbientMic(true)
        clearPartialCommitTimer()
        hasCommittedTurn = false
        lastPartialText = ""
        isListening = true

        onVoiceUiUpdate("🎤 Fadil đang nghe...", "Hãy nói yêu cầu hoặc trò chuyện ngay...", true, 15_000L)

        val recognizer = ensureWarmRecognizer()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 850L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 650L)
            if (!isOnline()) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

        runCatching {
            recognizer?.cancel()
            recognizer?.startListening(intent)
        }.onFailure {
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            runCatching { ensureWarmRecognizer()?.startListening(intent) }.onFailure {
                isListening = false
                onPauseAmbientMic(false)
                onVoiceUiClear()
            }
        }
    }

    private fun stopListening(showCancelUi: Boolean) {
        clearPartialCommitTimer()
        isListening = false
        runCatching { speechRecognizer?.cancel() }
        onPauseAmbientMic(false)
        if (showCancelUi) {
            onVoiceUiClear()
        }
    }

    private fun ensureWarmRecognizer(): SpeechRecognizer? {
        speechRecognizer?.let { return it }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return null
        val rec = SpeechRecognizer.createSpeechRecognizer(context)
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                onVoiceUiUpdate("🎤 Fadil đang nghe...", "Mời quý khách nói...", true, 15_000L)
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                onVoiceUiUpdate("⚡ Đang xử lý...", lastPartialText.ifBlank { "Đang nghe xong..." }, false, 4_000L)
            }

            override fun onError(error: Int) {
                clearPartialCommitTimer()
                isListening = false
                onPauseAmbientMic(false)
                if (hasCommittedTurn) return
                if (lastPartialText.length >= 2) {
                    val committed = lastPartialText
                    hasCommittedTurn = true
                    handleSpokenText(committed)
                    return
                }
                val errMsg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Chưa nghe rõ, quý khách bấm mic nói lại nhé."
                    SpeechRecognizer.ERROR_AUDIO -> "Micro đang bận, thử bấm lại nhé."
                    else -> "Tạm dừng nghe."
                }
                onVoiceUiUpdate("🎤 Trợ lý Fadil", errMsg, false, 3_500L)
            }

            override fun onResults(results: Bundle?) {
                clearPartialCommitTimer()
                isListening = false
                onPauseAmbientMic(false)
                if (hasCommittedTurn) return
                val spoken = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                    .ifBlank { lastPartialText }
                if (spoken.isNotBlank()) {
                    hasCommittedTurn = true
                    handleSpokenText(spoken)
                } else {
                    onVoiceUiClear()
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (hasCommittedTurn) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotBlank()) {
                    lastPartialText = partial
                    onVoiceUiUpdate("🎤 Đang nghe...", "“$partial”", true, 15_000L)
                    scheduleFastPartialCommit(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        speechRecognizer = rec
        return rec
    }

    private fun scheduleFastPartialCommit(partial: String) {
        clearPartialCommitTimer()
        val r = Runnable {
            if (!hasCommittedTurn && isListening && partial.length >= 2) {
                hasCommittedTurn = true
                isListening = false
                runCatching { speechRecognizer?.stopListening() }
                onPauseAmbientMic(false)
                handleSpokenText(partial)
            }
        }
        partialCommitRunnable = r
        mainHandler.postDelayed(r, PARTIAL_FAST_COMMIT_MS)
    }

    private fun clearPartialCommitTimer() {
        partialCommitRunnable?.let { mainHandler.removeCallbacks(it) }
        partialCommitRunnable = null
    }

    private fun handleSpokenText(spoken: String) {
        val telemetry = telemetryProvider()
        val trip = tripStatsProvider()

        // Tầng 1: Lệnh điều khiển cục bộ tức thì (không mở tab)
        val localRes = LocalVoiceCommandRouter.tryHandleLocalCommand(context, spoken, telemetry)
        if (localRes.handled) {
            val reply = localRes.spokenReply
            if (reply.isNotBlank()) {
                onVoiceUiUpdate("⚡ Lệnh nhanh", "“$spoken” → $reply", false, 5_500L)
                onSpeak(reply, false)
            } else {
                onVoiceUiUpdate("⚡ Lệnh nhanh", "Đã thực hiện: $spoken", false, 3_500L)
            }
            return
        }

        // Tầng 1.5: Bộ não Tiếng Việt 100% OFFLINE (< 5ms, KHÔNG MỞ TAB!)
        val offlineReply = OfflineVietnameseBrain.tryReply(context, spoken, telemetry, trip)
        if (!offlineReply.isNullOrBlank()) {
            val showDuration = (offlineReply.length * 65L).coerceIn(5_500L, 11_000L)
            onVoiceUiUpdate("🤖 Fadil Offline", offlineReply, false, showDuration)
            onSpeak(offlineReply, false)
            return
        }

        // Tầng 2: Chỉ mở Gemini WebView khi thực sự cần tra mạng / dữ liệu trực tuyến
        if (!isOnline()) {
            val noNetMsg = "Hiện xe chưa có mạng 4G để tra trực tuyến. Quý khách vẫn có thể hỏi chuyện xe, bảo dưỡng, luật giao thông, tính nhẩm, đố vui hoặc trò chuyện offline ngay trên thanh HUD ạ."
            onVoiceUiUpdate("📡 Chế độ Offline", noNetMsg, false, 7_500L)
            onSpeak(noNetMsg, false)
            return
        }

        onVoiceUiUpdate("✨ Đang mở Gemini tra mạng...", "“$spoken”", false, 4_000L)
        onSpeak("Để em mở Gemini tra mạng cho quý khách ngay nhé.", false)
        runCatching {
            context.startActivity(
                Intent(context, GeminiWebViewActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(GeminiWebViewActivity.EXTRA_INITIAL_PROMPT, spoken)
                }
            )
        }
    }

    private fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    companion object {
        private const val PARTIAL_FAST_COMMIT_MS = 950L
    }
}
