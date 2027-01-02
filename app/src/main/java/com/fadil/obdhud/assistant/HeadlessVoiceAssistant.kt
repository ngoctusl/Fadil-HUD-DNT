package com.fadil.obdhud.assistant

import android.Manifest
import android.content.Context
import com.fadil.obdhud.data.PrefsManager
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
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    private val onPauseAmbientMic: (paused: Boolean) -> Unit,
    private val onActiveListeningChanged: (active: Boolean) -> Unit = {},
    private val onManualMicStateChanged: (AlwaysOnVoiceWatcher.MicVisualState?) -> Unit = {},
    private val onMicLevelChanged: (Float) -> Unit = {},
    private val onTryGeminiLiveTurn: ((spokenText: String, speakerName: String, telemetry: TelemetryData?, tripStats: TripStats?) -> Boolean)? = null
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastRmsEmitMs = 0L
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var hasCommittedTurn = false
    private var currentSpeakerName: String? = null
    private var isAutoTriggeredTurn = false
    private data class QueuedSpeakerTurn(
        val spoken: String,
        val speakerName: String?,
        val isAutoTriggered: Boolean,
        val enqueuedMs: Long
    )

    private var lastPartialText = ""
    private var partialCommitRunnable: Runnable? = null
    private val requestSeq = AtomicLong(0L)
    private val listenSessionId = AtomicLong(0L)
    private var pendingStartRunnable: Runnable? = null
    private var pendingReleaseActiveRunnable: Runnable? = null
    private var manualMicRetryCount = 0
    private val speakerQueue = ArrayDeque<QueuedSpeakerTurn>()
    private var isBusyHandlingTurn = false
    private var awaitingAsyncNetworkReply = false
    private var activeTurnSpeaker: String? = null
    private var busyReleaseRunnable: Runnable? = null
    private val prefs by lazy { PrefsManager(context.applicationContext) }
    private val aiNetworkExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "Fadil-VoiceNet").apply { isDaemon = true }
    }

    private fun runOnAiExecutor(block: () -> Unit) {
        if (aiNetworkExecutor.isShutdown) return
        runCatching { aiNetworkExecutor.execute(block) }
    }

    fun toggleListen() {
        mainHandler.post {
            if (isListening) {
                stopListening(showCancelUi = true)
            } else {
                currentSpeakerName = null
                isAutoTriggeredTurn = false
                startListening()
            }
        }
    }

    fun isListeningNow(): Boolean = isListening

    /**
     * Nút mic vô lăng lần 1: bắt đầu ép nghe.
     */
    fun restartListen() {
        mainHandler.post {
            if (isListening) return@post
            currentSpeakerName = null
            isAutoTriggeredTurn = false
            startListening()
        }
    }

    /**
     * Nút mic vô lăng lần 2 khi đang nghe: hủy ép nghe ngay lập tức (không chốt, không gửi xử lý).
     */
    fun cancelListening() {
        mainHandler.post {
            if (!isListening) return@post
            hasCommittedTurn = true
            lastPartialText = ""
            stopListening(showCancelUi = true)
            com.fadil.obdhud.alert.TtsAlertEngine.notifyMicReleased()
        }
    }

    fun startAutoDetectedListen(speakerName: String?, newlyEnrolledName: String?) {
        mainHandler.post {
            if (isListening || isBusyHandlingTurn || awaitingAsyncNetworkReply) return@post
            currentSpeakerName = speakerName
            isAutoTriggeredTurn = true
            startListening(newlyEnrolledName = newlyEnrolledName)
        }
    }

    fun processUnifiedUtterance(spoken: String, speakerName: String?, isAutoTriggered: Boolean) {
        mainHandler.post {
            if (isListening) return@post
            val now = System.currentTimeMillis()
            val resolvedSpeaker = speakerName?.trim()?.takeIf { it.isNotBlank() }
                ?: prefs.resolveActiveOwnerName(context)
            val activeSpk = activeTurnSpeaker?.trim()
            val isDifferentSpeaker = isBusyHandlingTurn &&
                !activeSpk.isNullOrBlank() &&
                !activeSpk.equals(resolvedSpeaker, ignoreCase = true)

            if (isDifferentSpeaker) {
                while (speakerQueue.isNotEmpty() && now - speakerQueue.first().enqueuedMs > 25_000L) {
                    speakerQueue.removeFirst()
                }
                if (speakerQueue.size >= 3) speakerQueue.removeFirst()
                speakerQueue.addLast(QueuedSpeakerTurn(spoken, resolvedSpeaker, isAutoTriggered, now))
                onVoiceUiUpdate(
                    "👥 Đã ghi nhận câu hỏi của $resolvedSpeaker",
                    "Trả lời xong $activeSpk em sẽ quay sang $resolvedSpeaker ngay...",
                    false,
                    3_000L
                )
                return@post
            }

            currentSpeakerName = speakerName
            isAutoTriggeredTurn = isAutoTriggered
            handleSpokenText(spoken, isQueuedFollowUp = false)
        }
    }

    fun shutdown() {
        requestSeq.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            busyReleaseRunnable = null
            partialCommitRunnable = null
            isBusyHandlingTurn = false
            awaitingAsyncNetworkReply = false
            activeTurnSpeaker = null
            speakerQueue.clear()
            runCatching { aiNetworkExecutor.shutdownNow() }
            isListening = false
            runCatching { speechRecognizer?.cancel() }
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            onMicLevelChanged(0f)
            onManualMicStateChanged(null)
            releaseActiveListeningDelayed(1_200L)
        }
    }

    private fun releaseActiveListeningDelayed(delayMs: Long = 1_300L) {
        pendingReleaseActiveRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            pendingReleaseActiveRunnable = null
            if (!isListening) {
                onPauseAmbientMic(false)
                onActiveListeningChanged(false)
            }
        }
        pendingReleaseActiveRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun startListening(newlyEnrolledName: String? = null, isMicRetry: Boolean = false) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(context, "Cấp quyền Micro cho ứng dụng để nói chuyện rảnh tay nhé.", Toast.LENGTH_LONG).show()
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

        pendingReleaseActiveRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReleaseActiveRunnable = null
        pendingStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingStartRunnable = null

        onPauseAmbientMic(true)
        onActiveListeningChanged(true)
        onManualMicStateChanged(AlwaysOnVoiceWatcher.MicVisualState.LISTENING)
        requestSeq.incrementAndGet()
        val sessionId = listenSessionId.incrementAndGet()
        clearPartialCommitTimer()
        hasCommittedTurn = false
        lastPartialText = ""
        if (!isMicRetry) manualMicRetryCount = 0
        isListening = true

        val spkTag = currentSpeakerName?.let { " ($it)" } ?: ""
        val subHint = if (!newlyEnrolledName.isNullOrBlank()) {
            "Đã lưu mẫu $newlyEnrolledName (vào Cài đặt để đặt tên) • Đang nghe..."
        } else {
            "Hãy nói yêu cầu hoặc trò chuyện ngay..."
        }
        onVoiceUiUpdate("🎤 Fadil đang nghe$spkTag...", subHint, true, 15_000L)

        // Hủy SpeechRecognizer cũ hoàn toàn trước khi tạo mới (tránh lỗi cancel()+startListening() đè nhau trên Android 10)
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2400L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
            if (!isOnline()) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

        scheduleListenWatchdog()
        // Chờ 120ms để AlwaysOnVoiceWatcher nhả hẳn micro phần cứng trên đầu OXPRO trước khi SpeechRecognizer mở mic
        val startRun = Runnable {
            pendingStartRunnable = null
            if (!isListening || listenSessionId.get() != sessionId) return@Runnable
            val recognizer = ensureWarmRecognizer(sessionId)
            if (recognizer == null) {
                clearListenWatchdog()
                isListening = false
                onMicLevelChanged(0f)
                onManualMicStateChanged(null)
                releaseActiveListeningDelayed(800L)
                onVoiceUiClear()
                return@Runnable
            }
            runCatching {
                recognizer.startListening(intent)
            }.onFailure {
                runCatching { speechRecognizer?.destroy() }
                speechRecognizer = null
                clearListenWatchdog()
                isListening = false
                onMicLevelChanged(0f)
                onManualMicStateChanged(null)
                releaseActiveListeningDelayed(800L)
                onVoiceUiClear()
            }
        }
        pendingStartRunnable = startRun
        mainHandler.postDelayed(startRun, if (isMicRetry) 220L else 120L)
    }

    private fun stopListening(showCancelUi: Boolean) {
        requestSeq.incrementAndGet()
        listenSessionId.incrementAndGet()
        pendingStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingStartRunnable = null
        clearPartialCommitTimer()
        clearListenWatchdog()
        isListening = false
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
        onMicLevelChanged(0f)
        onManualMicStateChanged(null)
        releaseActiveListeningDelayed(1_200L)
        if (showCancelUi) {
            onVoiceUiClear()
        }
    }

    private fun ensureWarmRecognizer(sessionId: Long): SpeechRecognizer? {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return null
        val rec = SpeechRecognizer.createSpeechRecognizer(context)
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (listenSessionId.get() != sessionId) return
                isListening = true
                onManualMicStateChanged(AlwaysOnVoiceWatcher.MicVisualState.LISTENING)
                onVoiceUiUpdate("🎤 Em đang nghe...", "Nói đi ạ...", true, 15_000L)
            }

            override fun onBeginningOfSpeech() {
                if (listenSessionId.get() != sessionId) return
                onManualMicStateChanged(AlwaysOnVoiceWatcher.MicVisualState.LISTENING)
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (listenSessionId.get() != sessionId) return
                val now = System.currentTimeMillis()
                if (now - lastRmsEmitMs < 50L) return
                lastRmsEmitMs = now
                val lvl = ((rmsdB + 0.5f) / 8.5f).coerceIn(0f, 1f)
                onMicLevelChanged(lvl)
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                if (listenSessionId.get() != sessionId || hasCommittedTurn) return
                onMicLevelChanged(0f)
                if (lastPartialText.isNotBlank()) {
                    onManualMicStateChanged(AlwaysOnVoiceWatcher.MicVisualState.ACTIVE_MIC)
                    onVoiceUiUpdate("⚡ Đang xử lý...", lastPartialText, false, 4_000L)
                }
            }

            override fun onError(error: Int) {
                if (listenSessionId.get() != sessionId) return
                clearPartialCommitTimer()
                clearListenWatchdog()
                isListening = false
                onMicLevelChanged(0f)
                onManualMicStateChanged(null)
                runCatching { speechRecognizer?.destroy() }
                speechRecognizer = null
                if (hasCommittedTurn) {
                    releaseActiveListeningDelayed(1_300L)
                    return
                }
                if (lastPartialText.length >= 2) {
                    val committed = lastPartialText
                    hasCommittedTurn = true
                    releaseActiveListeningDelayed(1_500L)
                    com.fadil.obdhud.alert.TtsAlertEngine.notifyMicReleased()
                    handleSpokenText(committed)
                    return
                }
                // Nếu bấm mic thủ công mà gặp lỗi bận micro (ERROR_AUDIO / ERROR_RECOGNIZER_BUSY) -> tự thử lại 1 lần duy nhất sau 220ms
                if (!isAutoTriggeredTurn && manualMicRetryCount == 0 &&
                    (error == SpeechRecognizer.ERROR_AUDIO || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
                ) {
                    manualMicRetryCount = 1
                    startListening(isMicRetry = true)
                    return
                }
                releaseActiveListeningDelayed(1_300L)
                if (isAutoTriggeredTurn) {
                    onVoiceUiClear()
                    return
                }
                val errMsg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Em chưa nghe rõ, nói lại giúp em nhé!"
                    SpeechRecognizer.ERROR_AUDIO -> "Micro đang bận, thử bấm lại nhé."
                    else -> "Tạm dừng nghe."
                }
                onVoiceUiUpdate("🎤 Trợ lý Fadil", errMsg, false, 3_500L)
            }

            override fun onResults(results: Bundle?) {
                if (listenSessionId.get() != sessionId) return
                clearPartialCommitTimer()
                clearListenWatchdog()
                isListening = false
                // Giải phóng NGAY LẬP TỨC SpeechRecognizer để Google Voice nhả mic phần cứng & AudioFocus trước khi trả lời
                // (tránh tình trạng trên OXPRO khi đang bật nhạc: Google Voice nhả focus muộn làm nhạc nhảy lên nuốt mất câu trả lời!)
                runCatching { speechRecognizer?.cancel() }
                runCatching { speechRecognizer?.destroy() }
                speechRecognizer = null
                onMicLevelChanged(0f)
                onManualMicStateChanged(null)
                releaseActiveListeningDelayed(1_500L)
                if (hasCommittedTurn) return
                val spoken = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                    .ifBlank { lastPartialText }
                if (spoken.isNotBlank()) {
                    hasCommittedTurn = true
                    com.fadil.obdhud.alert.TtsAlertEngine.notifyMicReleased()
                    onVoiceUiUpdate("🗣️ Nghe được", "“$spoken”", false, 3_800L)
                    handleSpokenText(spoken)
                } else {
                    onVoiceUiClear()
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (listenSessionId.get() != sessionId || hasCommittedTurn) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotBlank()) {
                    val changed = !partial.equals(lastPartialText, ignoreCase = true)
                    lastPartialText = partial
                    onVoiceUiUpdate("🎤 Đang nghe...", "“$partial”", true, 15_000L)
                    if (changed || partialCommitRunnable == null) {
                        scheduleFastPartialCommit(partial)
                    }
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        speechRecognizer = rec
        return rec
    }

    /**
     * Tính ngưỡng chờ dứt câu thích ứng theo ngữ cảnh:
     * - Câu đang bỏ lửng từ dẫn/từ nối ("mở bài...", "chỉ đường đến...", "và", "à"...) -> 2.35s để kịp nghĩ tiếp.
     * - Lệnh cứng ngắn đã trọn ý ("dừng nhạc", "bài tiếp", "tăng âm lượng", "mấy giờ rồi"...) -> 0.90s xử lý nhanh.
     * - Câu nói chuyện / hỏi đáp bình thường -> 1.55s đủ lấy hơi giữa câu.
     */
    private fun computeAdaptiveCommitDelayMs(partial: String): Long {
        val norm = partial.lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
        if (norm.isBlank()) return 1_550L
        val words = norm.split(" ")

        // 1. Câu bỏ lửng ý ở cuối -> nới rộng 2.35s
        val trailingTwoWord = if (words.size >= 2) "${words[words.size - 2]} ${words.last()}" else ""
        val openTwoWords = setOf(
            "mở bài", "nghe bài", "phát bài", "bật bài", "chỉ đường", "dẫn đường",
            "đi đến", "đi tới", "đến chỗ", "tìm bài", "tìm đường", "nhắn cho", "gọi cho"
        )
        val openOneWord = setOf(
            "mở", "bật", "nghe", "phát", "tìm", "tra", "hỏi", "gọi", "nhắn", "gửi",
            "đến", "tới", "về", "ở", "tại", "và", "nhưng", "hay", "hoặc", "với",
            "là", "thì", "mà", "của", "cho", "để", "nếu", "vì", "như", "từ",
            "à", "ờ", "ừm", "ơ", "em", "ơi", "này", "ê"
        )
        if (trailingTwoWord in openTwoWords || words.last() in openOneWord || (words.size == 1 && norm.length <= 3)) {
            return 2_350L
        }

        // 2. Lệnh ngắn đã hoàn chỉnh trọn ý -> chốt nhanh 0.90s
        val completeShortCmds = listOf(
            "dừng nhạc", "tắt nhạc", "tạm dừng", "tiếp tục", "phát tiếp",
            "bài tiếp", "qua bài", "chuyển bài", "bài trước", "lùi bài",
            "tăng âm lượng", "giảm âm lượng", "to lên", "nhỏ xuống", "tắt tiếng",
            "mấy giờ", "nhiệt độ", "áp suất lốp", "tốc độ",
            "cửa xe nào đang mở", "cửa nào mở", "đóng hết cửa chưa",
            "tắt điều hòa", "bật điều hòa", "trạm xăng gần nhất",
            "bật hiệu ứng", "mở hiệu ứng", "tắt hiệu ứng", "đổi hiệu ứng",
            "bật sóng nhạc", "tắt sóng nhạc", "bật đèn viền", "tắt đèn viền",
            "bật đèn led", "tắt đèn led",
            "đóng toàn bộ ứng dụng", "đóng tất cả ứng dụng", "tắt hết ứng dụng", "xóa hết đa nhiệm",
            "im đi", "thôi", "hủy", "dừng lại"
        )
        if (words.size <= 6 && completeShortCmds.any { norm == it || norm.endsWith(" $it") || norm.startsWith("$it ") }) {
            return 900L
        }

        // 3. Câu nói bình thường -> 1.55s đủ lấy hơi không bị cắt ngang
        return 1_550L
    }

    private fun scheduleFastPartialCommit(partial: String) {
        clearPartialCommitTimer()
        val r = Runnable {
            if (!hasCommittedTurn && isListening && partial.length >= 2) {
                clearListenWatchdog()
                hasCommittedTurn = true
                isListening = false
                // Hủy hẳn SpeechRecognizer ngay lập tức (không chỉ stopListening) để nhả AudioFocus & mic phần cứng OXPRO trước khi phát tiếng trả lời
                runCatching { speechRecognizer?.cancel() }
                runCatching { speechRecognizer?.destroy() }
                speechRecognizer = null
                onMicLevelChanged(0f)
                com.fadil.obdhud.alert.TtsAlertEngine.notifyMicReleased()
                onManualMicStateChanged(null)
                releaseActiveListeningDelayed(1_500L)
                handleSpokenText(partial)
            }
        }
        partialCommitRunnable = r
        mainHandler.postDelayed(r, computeAdaptiveCommitDelayMs(partial))
    }

    private fun clearPartialCommitTimer() {
        partialCommitRunnable?.let { mainHandler.removeCallbacks(it) }
        partialCommitRunnable = null
    }

    private var listenWatchdogRunnable: Runnable? = null

    private fun scheduleListenWatchdog() {
        clearListenWatchdog()
        val r = Runnable {
            if (!isListening) return@Runnable
            clearPartialCommitTimer()
            isListening = false
            runCatching { speechRecognizer?.cancel() }
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            onPauseAmbientMic(false)
            onActiveListeningChanged(false)
            onMicLevelChanged(0f)
            onManualMicStateChanged(null)
            if (!hasCommittedTurn && lastPartialText.length >= 2) {
                val committed = lastPartialText
                hasCommittedTurn = true
                handleSpokenText(committed)
            } else {
                onVoiceUiClear()
            }
        }
        listenWatchdogRunnable = r
        mainHandler.postDelayed(r, 16_000L)
    }

    private fun clearListenWatchdog() {
        listenWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        listenWatchdogRunnable = null
    }

    fun onExternalBargeIn() {
        // Barge-in gọi từ luồng thu âm nền -> đồng bộ về mainHandler & hủy yêu cầu mạng cũ đang treo để không nói đè câu mới
        requestSeq.incrementAndGet()
        mainHandler.post {
            busyReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
            busyReleaseRunnable = null
            isBusyHandlingTurn = false
            awaitingAsyncNetworkReply = false
            activeTurnSpeaker = null
        }
    }

    /**
     * Được gọi tự động khi Gemini Live rớt mạng/1011/quá hạn 6.5 giây giữa lượt trước khi kịp phát âm thanh:
     * tự lùi êm sang Gemini REST -> Tra cứu ẩn -> Bộ não Offline để người lái không bao giờ bị im lặng.
     */
    fun fallbackFromGeminiLive(spoken: String, speakerName: String) {
        val cleanSpoken = spoken.trim()
        if (cleanSpoken.isBlank()) return
        val reqId = requestSeq.incrementAndGet()
        val appCtxAi = context.applicationContext
        val telSnap = telemetryProvider()
        val tripSnap = tripStatsProvider()
        val resolvedSpeaker = speakerName.trim().ifBlank { PrefsManager(appCtxAi).resolveActiveOwnerName(appCtxAi) }
        val selfPronoun = PrefsManager.selfPronounFor(resolvedSpeaker)

        mainHandler.post {
            if (reqId != requestSeq.get()) return@post
            awaitingAsyncNetworkReply = true
            isBusyHandlingTurn = true
            activeTurnSpeaker = resolvedSpeaker
            onVoiceUiUpdate("✨ Fadil AI • Dự phòng", "Gemini Live chập chờn, đang chuyển nhánh trả lời nhanh...", false, 4_500L)
        }

        runOnAiExecutor {
            val groqReply = if (GroqApiEngine.hasApiKey(appCtxAi) && isOnline()) {
                runCatching {
                    GroqApiEngine.generateNaturalReply(appCtxAi, cleanSpoken, telSnap, tripSnap, resolvedSpeaker)
                }.getOrNull()
            } else null
            val aiReply = groqReply ?: if (HeadlessGeminiApiEngine.hasApiKey(appCtxAi) && isOnline()) {
                runCatching {
                    HeadlessGeminiApiEngine.generateNaturalReply(appCtxAi, cleanSpoken, telSnap, tripSnap, resolvedSpeaker)
                }.getOrNull()
            } else null
            val quickFallback = if (aiReply.isNullOrBlank() && isOnline()) {
                runCatching { OnlineQuickLookupEngine.quickSearchAnswer(appCtxAi, cleanSpoken) }.getOrNull()
            } else null

            mainHandler.post {
                if (reqId != requestSeq.get()) return@post
                awaitingAsyncNetworkReply = false
                if (!aiReply.isNullOrBlank()) {
                    val (cleanReply, _) = LocalVoiceCommandRouter.processGeminiResponseAndExecute(appCtxAi, aiReply, resolvedSpeaker)
                    val spokenReply = cleanReply.ifBlank { "Dạ em thực hiện ngay đây ạ!" }
                    OfflineVietnameseBrain.recordExternalTurn(cleanSpoken, spokenReply, resolvedSpeaker, appCtxAi)
                    val dur = (spokenReply.length * 72L).coerceIn(6_000L, 45_000L)
                    onVoiceUiUpdate("✨ Fadil AI • $resolvedSpeaker", "“$cleanSpoken”\n→ $spokenReply", false, dur)
                    onSpeak(spokenReply, false)
                    scheduleBusyReleaseAndDrain(spokenReply.length)
                } else if (!quickFallback.isNullOrBlank()) {
                    OfflineVietnameseBrain.recordExternalTurn(cleanSpoken, quickFallback, resolvedSpeaker, appCtxAi)
                    val dur = (quickFallback.length * 72L).coerceIn(6_500L, 45_000L)
                    onVoiceUiUpdate(if (quickFallback.startsWith("Theo Google", ignoreCase = true)) "🔎 Tra Google • $resolvedSpeaker" else "🌐 Tra cứu ẩn • $resolvedSpeaker", "“$cleanSpoken”\n→ $quickFallback", false, dur)
                    onSpeak(quickFallback, false)
                    scheduleBusyReleaseAndDrain(quickFallback.length)
                } else {
                    val offline = OfflineVietnameseBrain.tryReply(appCtxAi, cleanSpoken, telSnap, tripSnap, resolvedSpeaker, requireHighConfidence = false)
                    val finalMsg = if (!offline.isNullOrBlank()) {
                        offline
                    } else {
                        "Dạ sóng 4G hơi yếu nên $selfPronoun chưa nối kịp Gemini Live, $resolvedSpeaker hỏi lại sau mấy giây nhé!"
                    }
                    val dur = (finalMsg.length * 65L).coerceIn(5_500L, 11_000L)
                    onVoiceUiUpdate("🚘 Fadil • $resolvedSpeaker", "“$cleanSpoken”\n→ $finalMsg", false, dur)
                    onSpeak(finalMsg, false)
                    scheduleBusyReleaseAndDrain(finalMsg.length)
                }
            }
        }
    }

    /**
     * Được gọi khi TtsAlertEngine vừa đọc xong câu trả lời hiện tại -> giải phóng khóa lượt nói sớm
     * (sau nhịp thở 450ms) để người ngồi cùng trong hàng đợi được trả lời liền mạch thay vì phải chờ timeout cố định.
     */
    fun onTtsSpeechFinished() {
        mainHandler.post {
            // Không mở khóa lượt sớm khi câu hỏi hiện tại vẫn đang chờ kết quả mạng/AI
            if (!isBusyHandlingTurn || awaitingAsyncNetworkReply) return@post
            busyReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                isBusyHandlingTurn = false
                activeTurnSpeaker = null
                drainNextQueuedSpeaker()
            }
            busyReleaseRunnable = r
            mainHandler.postDelayed(r, 450L)
        }
    }

    private fun scheduleBusyReleaseAndDrain(spokenReplyLen: Int) {
        busyReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
        val holdMs = (spokenReplyLen * 78L + 1_800L).coerceIn(2_000L, 28_000L)
        val r = Runnable {
            isBusyHandlingTurn = false
            activeTurnSpeaker = null
            drainNextQueuedSpeaker()
        }
        busyReleaseRunnable = r
        mainHandler.postDelayed(r, holdMs)
    }

    private fun drainNextQueuedSpeaker() {
        val now = System.currentTimeMillis()
        while (speakerQueue.isNotEmpty() && now - speakerQueue.first().enqueuedMs > 25_000L) {
            speakerQueue.removeFirst()
        }
        val next = speakerQueue.removeFirstOrNull() ?: return
        currentSpeakerName = next.speakerName
        isAutoTriggeredTurn = next.isAutoTriggered
        handleSpokenText(next.spoken, isQueuedFollowUp = true)
    }

    private fun handleSpokenText(spoken: String, isQueuedFollowUp: Boolean = false) {
        val reqId = requestSeq.incrementAndGet()
        awaitingAsyncNetworkReply = false
        val telemetry = telemetryProvider()
        val trip = tripStatsProvider()
        val resolvedSpeaker = currentSpeakerName?.trim()?.takeIf { it.isNotBlank() }
            ?: PrefsManager(context).resolveActiveOwnerName(context)
        val selfPronoun = PrefsManager.selfPronounFor(resolvedSpeaker)
        OfflineVietnameseBrain.ensureHistoryLoaded(context)
        isBusyHandlingTurn = true
        activeTurnSpeaker = resolvedSpeaker
        val queuePrefix = if (isQueuedFollowUp) "Còn $resolvedSpeaker ơi, " else ""

        // Tự động học phong cách nói & lưu ký ức văn bản riêng cho từng người nói
        runCatching { CompanionMemoryStore(context).observeSpeakerUtterance(resolvedSpeaker, spoken) }

        // Kiểm tra sẵn sàng AI online trước khi quyết định có để regex Tầng 1 chặn câu nói tự nhiên hay không
        val onlineNow = isOnline()
        val isDetLocal = OfflineVietnameseBrain.isDeterministicLocalQuery(spoken)
        val isLiveWeb = OfflineVietnameseBrain.isLiveWebLookupQuery(spoken)
        val prefsNow = PrefsManager(context)
        val useGeminiLive = (prefsNow.geminiLiveEnabled || prefsNow.alwaysUseGemini4Live) &&
            prefsNow.ttsPreferOnlineVoice &&
            onTryGeminiLiveTurn != null &&
            HeadlessGeminiApiEngine.hasApiKey(context) &&
            onlineNow &&
            spoken.trim().length >= 3 &&
            !isLiveWeb
        val hasGroq = GroqApiEngine.hasApiKey(context)
        val hasGeminiKey = HeadlessGeminiApiEngine.hasApiKey(context)
        val canUseHeadlessAi = useGeminiLive || (
            (hasGroq || hasGeminiKey) &&
            onlineNow &&
            spoken.trim().length >= 3 &&
            !isDetLocal &&
            !isLiveWeb
        )

        // Khi đang có mạng + AI key và câu nói mang tính hội thoại tự nhiên / phủ định / chọn app / câu dài
        // -> ưu tiên để Groq/Gemini hiểu ngữ cảnh + 8 lượt thoại trước rồi xuất [CMD:...] chuẩn,
        //    tránh regex Tầng 1 cắt nhầm cả câu làm tên địa điểm hoặc tên bài hát!
        val delegateNaturalToAi = canUseHeadlessAi && shouldDelegateToAiFirst(spoken)

        // Tầng 1: Lệnh điều khiển cục bộ & dẫn đường thông minh tức thì (không mở tab)
        if (!delegateNaturalToAi) {
            val localRes = LocalVoiceCommandRouter.tryHandleLocalCommand(
                context = context,
                rawText = spoken,
                telemetry = telemetry,
                onAsyncStatus = { header, body, speakNow ->
                    mainHandler.post {
                        if (reqId != requestSeq.get()) return@post
                        val dur = (body.length * 65L).coerceIn(5_500L, 10_000L)
                        onVoiceUiUpdate(header, body, false, dur)
                        if (speakNow && body.isNotBlank()) onSpeak(body, false)
                    }
                }
            )
            if (localRes.handled) {
                val reply = localRes.spokenReply
                if (reply.isNotBlank()) {
                    val finalReply = "$queuePrefix$reply"
                    OfflineVietnameseBrain.recordExternalTurn(spoken, reply, resolvedSpeaker, context)
                    onVoiceUiUpdate("⚡ Lệnh nhanh • $resolvedSpeaker", "“$spoken”\n→ $finalReply", false, 6_500L)
                    onSpeak(finalReply, isQueuedFollowUp)
                    scheduleBusyReleaseAndDrain(finalReply.length)
                } else {
                    onVoiceUiUpdate("⚡ Lệnh nhanh", "Đã thực hiện: $spoken", false, 3_500L)
                    scheduleBusyReleaseAndDrain(25)
                }
                return
            }
        }

        // Tầng 1.5 (LOCAL-FIRST < 5ms): Bộ não AI nội bộ xử lý trước HẦU HẾT câu hỏi thông số xe,
        // đồng hồ, tính nhẩm, bảo dưỡng, kỹ thuật Fadil, luật giao thông, đố vui, trò chuyện & tri thức FTS4/BM25!
        // Chỉ khi nào bộ não nội bộ trả về null (câu hỏi mở, sáng tác dài, tin tức/thời tiết live) mới gọi Cloud API!
        if (!isLiveWeb && !delegateNaturalToAi) {
            val localAiReply = OfflineVietnameseBrain.tryReply(
                context = context,
                rawText = spoken,
                telemetry = telemetry,
                tripStats = trip,
                speakerOverride = currentSpeakerName,
                requireHighConfidence = isAutoTriggeredTurn,
                allowGenericFallback = false
            )
            if (!localAiReply.isNullOrBlank()) {
                val finalLocal = "$queuePrefix$localAiReply"
                val dur = (finalLocal.length * 72L).coerceIn(5_500L, 20_000L)
                val spkBadge = currentSpeakerName?.let { " • $it" } ?: ""
                onVoiceUiUpdate("🧠 Fadil Nội Bộ$spkBadge", "“$spoken”\n→ $finalLocal", false, dur)
                onSpeak(finalLocal, isQueuedFollowUp)
                scheduleBusyReleaseAndDrain(finalLocal.length)
                return
            }
        }

        if (canUseHeadlessAi) {
            val appCtxAi = context.applicationContext
            val spkSnap = currentSpeakerName
            val telSnap = telemetry
            val tripSnap = trip
            val turnCompleted = AtomicBoolean(false)
            val deliverLocalOrGentleFallback: (Boolean) -> Unit = { isTimeout ->
                awaitingAsyncNetworkReply = false
                if (delegateNaturalToAi) {
                    val localFallback = LocalVoiceCommandRouter.tryHandleLocalCommand(
                        context = appCtxAi,
                        rawText = spoken,
                        telemetry = telSnap
                    )
                    if (localFallback.handled) {
                        val rText = localFallback.spokenReply.ifBlank { "Dạ em thực hiện ngay ạ!" }
                        onVoiceUiUpdate("⚡ Lệnh nhanh • $resolvedSpeaker", "“$spoken”\n→ $rText", false, 5_500L)
                        onSpeak("$queuePrefix$rText", isQueuedFollowUp)
                        scheduleBusyReleaseAndDrain(rText.length)
                        Unit
                    } else {
                        val fallback = OfflineVietnameseBrain.tryReply(appCtxAi, spoken, telSnap, tripSnap, spkSnap, requireHighConfidence = false, allowGenericFallback = true)
                        if (!fallback.isNullOrBlank()) {
                            val finalFallback = "$queuePrefix$fallback"
                            val dur = (finalFallback.length * 65L).coerceIn(5_500L, 11_000L)
                            onVoiceUiUpdate("🚘 Fadil • $resolvedSpeaker", "“$spoken”\n→ $finalFallback", false, dur)
                            onSpeak(finalFallback, isQueuedFollowUp)
                            scheduleBusyReleaseAndDrain(finalFallback.length)
                        } else if (!isAutoTriggeredTurn || isTimeout) {
                            val gentle = if (isTimeout) {
                                "${queuePrefix}Dạ mạng 4G hơi chậm nên $selfPronoun chưa nối kịp máy chủ, $resolvedSpeaker thử hỏi lại sau mấy giây nhé!"
                            } else {
                                "${queuePrefix}Dạ mạng hơi chập chờn nên $selfPronoun chưa tra kịp câu này, $resolvedSpeaker thử hỏi lại sau mấy giây nhé!"
                            }
                            onVoiceUiUpdate("🚘 Fadil • $resolvedSpeaker", "“$spoken”\n→ $gentle", false, 5_500L)
                            onSpeak(gentle, isQueuedFollowUp)
                            scheduleBusyReleaseAndDrain(gentle.length)
                        } else {
                            onVoiceUiClear()
                            isBusyHandlingTurn = false
                            activeTurnSpeaker = null
                            drainNextQueuedSpeaker()
                        }
                    }
                } else {
                    val fallback = OfflineVietnameseBrain.tryReply(appCtxAi, spoken, telSnap, tripSnap, spkSnap, requireHighConfidence = false, allowGenericFallback = true)
                    if (!fallback.isNullOrBlank()) {
                        val finalFallback = "$queuePrefix$fallback"
                        val dur = (finalFallback.length * 65L).coerceIn(5_500L, 11_000L)
                        onVoiceUiUpdate("🚘 Fadil • $resolvedSpeaker", "“$spoken”\n→ $finalFallback", false, dur)
                        onSpeak(finalFallback, isQueuedFollowUp)
                        scheduleBusyReleaseAndDrain(finalFallback.length)
                    } else if (!isAutoTriggeredTurn || isTimeout) {
                        val gentle = if (isTimeout) {
                            "${queuePrefix}Dạ mạng 4G hơi chậm nên $selfPronoun chưa nối kịp máy chủ, $resolvedSpeaker thử hỏi lại sau mấy giây nhé!"
                        } else {
                            "${queuePrefix}Dạ mạng hơi chập chờn nên $selfPronoun chưa tra kịp câu này, $resolvedSpeaker thử hỏi lại sau mấy giây nhé!"
                        }
                        onVoiceUiUpdate("🚘 Fadil • $resolvedSpeaker", "“$spoken”\n→ $gentle", false, 5_500L)
                        onSpeak(gentle, isQueuedFollowUp)
                        scheduleBusyReleaseAndDrain(gentle.length)
                    } else {
                        onVoiceUiClear()
                        isBusyHandlingTurn = false
                        activeTurnSpeaker = null
                        drainNextQueuedSpeaker()
                    }
                }
            }

            awaitingAsyncNetworkReply = true
            // Watchdog chủ động 9.5s: KHÔNG BAO GIỜ im lặng biến mất — quá hạn sẽ tự rơi ngay về bộ não nội bộ / báo ngắn!
            mainHandler.postDelayed({
                if (reqId == requestSeq.get() && awaitingAsyncNetworkReply && turnCompleted.compareAndSet(false, true)) {
                    deliverLocalOrGentleFallback(true)
                }
            }, 9_500L)
            val loadingTitle = if (useGeminiLive) "⚡ Gemini Live • $resolvedSpeaker" else "✨ Fadil AI Online"
            val loadingBody = if (useGeminiLive) "Đang kết nối trực tiếp..." else "Đang hỏi AI mở rộng (tối đa 8 giây)..."
            onVoiceUiUpdate(loadingTitle, loadingBody, false, 10_500L)
            scheduleBusyReleaseAndDrain(180)
            runOnAiExecutor {
                val aiStartMs = System.currentTimeMillis()
                val totalCloudBudgetMs = 8_200L
                val lowSpokenForGoogle = spoken.lowercase(Locale("vi", "VN"))
                val isExplicitGoogleReq = listOf(
                    "tra google", "tìm trên google", "tìm google", "hỏi google", "search google", "tra gú gồ", "tìm gú gồ"
                ).any { lowSpokenForGoogle.contains(it) }
                if (isExplicitGoogleReq) {
                    val googleAns = runCatching { OnlineQuickLookupEngine.quickSearchAnswer(appCtxAi, spoken) }.getOrNull()
                    if (!googleAns.isNullOrBlank()) {
                        mainHandler.post {
                            if (reqId != requestSeq.get() || !turnCompleted.compareAndSet(false, true)) return@post
                            awaitingAsyncNetworkReply = false
                            val finalGoogle = "$queuePrefix$googleAns"
                            OfflineVietnameseBrain.recordExternalTurn(spoken, googleAns, resolvedSpeaker, appCtxAi)
                            val dur = (finalGoogle.length * 72L).coerceIn(6_500L, 45_000L)
                            onVoiceUiUpdate("🔎 Tra Google • $resolvedSpeaker", "“$spoken”\n→ $finalGoogle", false, dur)
                            onSpeak(finalGoogle, isQueuedFollowUp)
                            scheduleBusyReleaseAndDrain(finalGoogle.length)
                        }
                        return@runOnAiExecutor
                    }
                }
                val brainPref = PrefsManager(appCtxAi).geminiBrainModelId
                val useSeparateBrain = !brainPref.equals("LIVE_DIRECT", ignoreCase = true) &&
                    HeadlessGeminiApiEngine.hasApiKey(appCtxAi)

                // Chế độ tách Não tư duy riêng (Helium -> 3.8 -> 2.5) + giữ nguyên hệ thống giọng đọc hiện tại
                var separateBrainReply: String? = null
                if (useSeparateBrain) {
                    separateBrainReply = runCatching {
                        HeadlessGeminiApiEngine.generateNaturalReply(
                            appCtxAi, spoken, telSnap, tripSnap, spkSnap,
                            deadlineMs = 5_800L
                        )
                    }.getOrNull()
                }

                // Nếu chọn LIVE_DIRECT hoặc bộ não tách riêng chưa trả lời được -> chạy thẳng Gemini Live như cũ
                if (separateBrainReply.isNullOrBlank() && useGeminiLive) {
                    val sentToLive = runCatching {
                        onTryGeminiLiveTurn?.invoke(spoken, resolvedSpeaker, telSnap, tripSnap) == true
                    }.getOrDefault(false)
                    if (sentToLive) {
                        mainHandler.post {
                            if (reqId == requestSeq.get() && turnCompleted.compareAndSet(false, true)) {
                                awaitingAsyncNetworkReply = false
                                // Đảm bảo tự giải phóng khóa lượt tối đa sau ~9.5s nếu hỏi liên tục mà callback kết thúc bị trễ
                                scheduleBusyReleaseAndDrain(140)
                            }
                        }
                        return@runOnAiExecutor
                    }
                }
                // Dự phòng Groq siêu tốc -> rồi Gemini REST (nếu chưa gọi ở bước não riêng)
                val groqReply = if (separateBrainReply.isNullOrBlank() && GroqApiEngine.hasApiKey(appCtxAi)) {
                    runCatching {
                        GroqApiEngine.generateNaturalReply(
                            appCtxAi, spoken, telSnap, tripSnap, spkSnap,
                            deadlineMs = 4_500L,
                            maxAttempts = 2
                        )
                    }.getOrNull()
                } else null
                val remAfterGroq = totalCloudBudgetMs - (System.currentTimeMillis() - aiStartMs)
                val aiReply = separateBrainReply ?: groqReply ?: if (!useSeparateBrain && HeadlessGeminiApiEngine.hasApiKey(appCtxAi) && remAfterGroq >= 2_000L) {
                    runCatching {
                        HeadlessGeminiApiEngine.generateNaturalReply(
                            appCtxAi, spoken, telSnap, tripSnap, spkSnap,
                            deadlineMs = remAfterGroq.coerceAtMost(5_000L)
                        )
                    }.getOrNull()
                } else null
                // Chỉ tra cứu web ẩn bổ sung nếu vẫn còn thời gian trong ngân sách 8.2s
                val remAfterGemini = totalCloudBudgetMs - (System.currentTimeMillis() - aiStartMs)
                val quickFallback = if (aiReply.isNullOrBlank() && remAfterGemini >= 1_800L) {
                    runCatching { OnlineQuickLookupEngine.quickSearchAnswer(appCtxAi, spoken) }.getOrNull()
                } else null
                mainHandler.post {
                    if (reqId != requestSeq.get() || !turnCompleted.compareAndSet(false, true)) return@post
                    awaitingAsyncNetworkReply = false
                    if (!aiReply.isNullOrBlank()) {
                        val (cleanReply, _) = LocalVoiceCommandRouter.processGeminiResponseAndExecute(appCtxAi, aiReply, resolvedSpeaker)
                        val spokenReply = cleanReply.ifBlank { "Dạ em thực hiện ngay đây ạ!" }
                        val finalReply = "$queuePrefix$spokenReply"
                        OfflineVietnameseBrain.recordExternalTurn(spoken, spokenReply, resolvedSpeaker, appCtxAi)
                        val dur = (finalReply.length * 72L).coerceIn(6_000L, 45_000L)
                        val spkBadge = spkSnap?.let { " • $it" } ?: ""
                        onVoiceUiUpdate("✨ Fadil AI$spkBadge", "“$spoken”\n→ $finalReply", false, dur)
                        onSpeak(finalReply, isQueuedFollowUp)
                        scheduleBusyReleaseAndDrain(finalReply.length)
                    } else if (!quickFallback.isNullOrBlank()) {
                        val finalQuick = "$queuePrefix$quickFallback"
                        OfflineVietnameseBrain.recordExternalTurn(spoken, quickFallback, resolvedSpeaker, appCtxAi)
                        val dur = (finalQuick.length * 72L).coerceIn(6_500L, 45_000L)
                        onVoiceUiUpdate(if (quickFallback.startsWith("Theo Google", ignoreCase = true)) "🔎 Tra Google • $resolvedSpeaker" else "🌐 Tra cứu ẩn • $resolvedSpeaker", "“$spoken”\n→ $finalQuick", false, dur)
                        onSpeak(finalQuick, isQueuedFollowUp)
                        scheduleBusyReleaseAndDrain(finalQuick.length)
                    } else {
                        deliverLocalOrGentleFallback(false)
                    }
                }
            }
            return
        }

        val lowForRouting = spoken.lowercase(Locale("vi", "VN"))
        val isPersonalOrCarContext = listOf(
            "em là gì", "em là ai", "em tên gì", "tôi là ai", "anh là ai",
            "em bao nhiêu tuổi", "đang ở đâu", "mình ở đâu", "xe ở đâu",
            "đây là đâu", "đây là đường nào", "đường nào", "vị trí hiện tại",
            "đang phát bài gì", "bài này tên gì", "ai hát bài này",
            "cửa xe", "cốp xe", "góc vô lăng", "góc đánh lái", "bánh xe thẳng",
            "chạy bao nhiêu", "đi bao nhiêu", "nhiệt độ máy", "nhiệt độ xe", "nhiệt độ động cơ", "nước mát", "ắc quy", "xăng còn"
        ).any { lowForRouting.contains(it) }
        val isOpenFactualOnlineQuestion = onlineNow && !isDetLocal && !isPersonalOrCarContext && listOf(
            "là gì", "là ai", "tại sao", "vì sao", "như thế nào", "bao nhiêu", "ở đâu", "khi nào",
            "ai là", "cách làm", "so sánh", "có nên", "giải thích", "kể về", "thông tin về",
            "thời tiết", "giá vàng", "tỷ giá", "tin tức", "lịch sử", "thủ đô", "dân số", "công thức"
        ).any { lowForRouting.contains(it) }

        // Tầng 1.5B: Bộ não Tiếng Việt 100% OFFLINE (< 5ms, KHÔNG MỞ TAB!)
        // - Khi hỏi câu kiến thức mở/tra cứu live lúc có mạng -> nhường xuống tầng tra mạng ẩn để lấy thông tin mới nhất.
        // - Khi trò chuyện đời thường/cảm xúc/lái xe trực tiếp (không có Gemini API key) -> trả lời ngữ cảnh TỨC THÌ (<5ms), không chờ spinner tra mạng!
        val offlineReply = if (isOpenFactualOnlineQuestion || isLiveWeb) {
            null
        } else {
            OfflineVietnameseBrain.tryReply(
                context = context,
                rawText = spoken,
                telemetry = telemetry,
                tripStats = trip,
                speakerOverride = currentSpeakerName,
                requireHighConfidence = isAutoTriggeredTurn
            )
        }
        if (!offlineReply.isNullOrBlank()) {
            val finalReply = "$queuePrefix$offlineReply"
            val showDuration = (finalReply.length * 72L).coerceIn(6_000L, 45_000L)
            val spkBadge = currentSpeakerName?.let { " • $it" } ?: ""
            onVoiceUiUpdate("🚘 Fadil$spkBadge", "“$spoken”\n→ $finalReply", false, showDuration)
            onSpeak(finalReply, isQueuedFollowUp)
            scheduleBusyReleaseAndDrain(finalReply.length)
            return
        }

        // Nhận diện câu hỏi, câu trò chuyện hoặc yêu cầu tự nhiên dành cho xe để không bị bỏ sót im lặng
        val lowSpoken = spoken.lowercase(Locale("vi", "VN"))
        val wordCount = lowSpoken.split(REGEX_WHITESPACE).count { it.length >= 2 }
        val looksLikeRealQuestion = (lowSpoken.length >= 5 && wordCount >= 2) && listOf(
            "?", "là gì", "tại sao", "vì sao", "như thế nào", "bao nhiêu", "ở đâu", "khi nào",
            "ai là", "có nên", "thời tiết", "giá vàng", "tin tức", "gemini", "tra mạng", "kể", "hỏi",
            "em ơi", "xe ơi", "fadil", "mấy giờ", "hôm nay", "chào", "cảm ơn", "xin lỗi",
            "mệt", "buồn", "chán", "đói", "nóng", "lạnh", "ngộp", "bí", "mở", "bật", "tắt",
            "kiểm tra", "xem", "nhiệt độ", "xăng", "ắc quy", "lốp", "đường", "đi đâu", "giúp"
        ).any { lowSpoken.contains(it) }

        // Nếu đang OFFLINE và nghe nền khớp ý định trò chuyện/hỏi -> thử lại bộ não offline ở mức tự nhiên
        if (!onlineNow && isAutoTriggeredTurn && looksLikeRealQuestion) {
            val naturalReply = OfflineVietnameseBrain.tryReply(
                context = context,
                rawText = spoken,
                telemetry = telemetry,
                tripStats = trip,
                speakerOverride = currentSpeakerName,
                requireHighConfidence = false
            )
            if (!naturalReply.isNullOrBlank()) {
                val finalReply = "$queuePrefix$naturalReply"
                val showDuration = (finalReply.length * 72L).coerceIn(6_000L, 45_000L)
                val spkBadge = currentSpeakerName?.let { " • $it" } ?: ""
                onVoiceUiUpdate("🚘 Fadil$spkBadge", finalReply, false, showDuration)
                onSpeak(finalReply, isQueuedFollowUp)
                scheduleBusyReleaseAndDrain(finalReply.length)
                return
            }
        }
        if (isAutoTriggeredTurn && !looksLikeRealQuestion) {
            onVoiceUiClear()
            isBusyHandlingTurn = false
            activeTurnSpeaker = null
            drainNextQueuedSpeaker()
            return
        }

        // Tầng 2: Tra cứu online chính xác (luôn có câu yêu cầu đợi -> tra nhanh trên HUD trước, cần chuyên sâu mới mở Gemini)
        if (!isOnline()) {
            val noNetMsg = "${queuePrefix}Hiện $selfPronoun chưa có mạng 4G để tra câu này trên mạng. Nhưng $resolvedSpeaker vẫn cứ hỏi tình trạng máy, bảo dưỡng, luật giao thông, tính nhẩm hay trò chuyện với $selfPronoun thoải mái nhé!"
            onVoiceUiUpdate("🚘 Fadil • $resolvedSpeaker", "“$spoken”\n→ $noNetMsg", false, 7_500L)
            onSpeak(noNetMsg, isQueuedFollowUp)
            scheduleBusyReleaseAndDrain(noNetMsg.length)
            return
        }

        val who = resolvedSpeaker
        onVoiceUiUpdate("🌐 Đang tra ẩn trên mạng...", "“$spoken”\n→ Đang lấy thông tin mới nhất cho $who...", false, 8_000L)

        val appCtx = context.applicationContext
        val spkSnap = currentSpeakerName
        val telSnap = telemetry
        val tripSnap = trip
        val explicitOpenGeminiUi = listOf("mở gemini", "mở màn hình gemini", "mở tab gemini").any { spoken.lowercase(Locale("vi", "VN")).contains(it) }
        awaitingAsyncNetworkReply = true
        scheduleBusyReleaseAndDrain(180)
        runOnAiExecutor {
            // Tra cứu 100% ẨN hoàn toàn ở nền: Web công khai (0 đồng) -> Headless Gemini AI ngầm (nếu có key) -> Bộ não offline; TUYỆT ĐỐI không bật tab đè màn hình!
            val quickAns = if (explicitOpenGeminiUi) null else runCatching {
                OnlineQuickLookupEngine.quickSearchAnswer(appCtx, spoken)
            }.getOrNull()
            val silentAiAns = if (quickAns.isNullOrBlank() && !explicitOpenGeminiUi && HeadlessGeminiApiEngine.hasApiKey(appCtx)) {
                runCatching {
                    HeadlessGeminiApiEngine.generateNaturalReply(appCtx, spoken, telSnap, tripSnap, spkSnap)
                }.getOrNull()
            } else null

            mainHandler.post {
                if (reqId != requestSeq.get()) return@post
                awaitingAsyncNetworkReply = false
                if (!quickAns.isNullOrBlank()) {
                    val finalAns = "$queuePrefix$quickAns"
                    OfflineVietnameseBrain.recordExternalTurn(spoken, quickAns, resolvedSpeaker, appCtx)
                    val dur = (finalAns.length * 72L).coerceIn(7_000L, 45_000L)
                    onVoiceUiUpdate(if (quickAns.startsWith("Theo Google", ignoreCase = true)) "🔎 Tra Google • $resolvedSpeaker" else "🌐 Tra cứu ẩn • $resolvedSpeaker", "“$spoken”\n→ $finalAns", false, dur)
                    onSpeak(finalAns, isQueuedFollowUp)
                    scheduleBusyReleaseAndDrain(finalAns.length)
                } else if (!silentAiAns.isNullOrBlank()) {
                    val (cleanAi, _) = LocalVoiceCommandRouter.processGeminiResponseAndExecute(appCtx, silentAiAns, resolvedSpeaker)
                    val spokenAi = cleanAi.ifBlank { silentAiAns }
                    val finalAns = "$queuePrefix$spokenAi"
                    OfflineVietnameseBrain.recordExternalTurn(spoken, spokenAi, resolvedSpeaker, appCtx)
                    val dur = (finalAns.length * 72L).coerceIn(7_000L, 45_000L)
                    onVoiceUiUpdate("✨ Fadil AI • $resolvedSpeaker", "“$spoken”\n→ $finalAns", false, dur)
                    onSpeak(finalAns, isQueuedFollowUp)
                    scheduleBusyReleaseAndDrain(finalAns.length)
                } else if (explicitOpenGeminiUi) {
                    onVoiceUiUpdate("✨ Đang mở Gemini...", "“$spoken”", false, 4_500L)
                    onSpeak("Dạ $selfPronoun mở màn hình Gemini cho $who ngay ạ!", isQueuedFollowUp)
                    scheduleBusyReleaseAndDrain(40)
                    runCatching {
                        appCtx.startActivity(
                            Intent(appCtx, GeminiWebViewActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                putExtra(GeminiWebViewActivity.EXTRA_INITIAL_PROMPT, spoken)
                            }
                        )
                    }
                } else {
                    val fallbackOffline = OfflineVietnameseBrain.tryReply(appCtx, spoken, telSnap, tripSnap, spkSnap, requireHighConfidence = false)
                    val finalAns = if (!fallbackOffline.isNullOrBlank()) {
                        "$queuePrefix$fallbackOffline"
                    } else {
                        "Dạ $selfPronoun đã tra ẩn trên mạng nhưng chưa thấy thông tin khớp rõ cho câu này, $who thử hỏi cụ thể hơn một chút giúp $selfPronoun nhé!"
                    }
                    val dur = (finalAns.length * 65L).coerceIn(5_500L, 10_000L)
                    onVoiceUiUpdate("🚘 Fadil • $resolvedSpeaker", "“$spoken”\n→ $finalAns", false, dur)
                    onSpeak(finalAns, isQueuedFollowUp)
                    scheduleBusyReleaseAndDrain(finalAns.length)
                }
            }
        }
    }

    /**
     * Quyết định câu nói nào nên nhường cho Groq/Gemini AI xử lý trước (LLM-First)
     * thay vì để regex Tầng 1 bắt cứng:
     * - Câu hội thoại dài (>= 9 từ) hoặc có phủ định / so sánh / giải thích / hỏi gợi ý ("nhưng mà",
     *   "vấn đề là", "chứ không phải", "đừng", "thay vì", "phần mềm", "bài gì", "nhạc gì"...).
     * - Không trì hoãn các lệnh điều khiển ngắn/khẩn cấp (dừng nhạc, qua bài, tăng giảm âm lượng, nhắc dừng xe,
     *   sổ xăng, nhiệt độ nước, ắc quy, SOS...).
     */
    private fun shouldDelegateToAiFirst(spoken: String): Boolean {
        val low = LocalVoiceCommandRouter.normalizeVietnameseAsrTypos(spoken).lowercase(Locale("vi", "VN"))
        if (low.isBlank()) return false

        // Luôn ưu tiên chạy CỤC BỘ (<30ms) cho mọi lệnh điều khiển, mở app, nhạc, YouTube, dẫn đường & lệnh ghép
        val urgentLocalKeywords = listOf(
            "dừng nhạc", "tạm dừng", "tắt nhạc", "qua bài", "đổi bài", "chuyển bài", "bài tiếp", "bài trước",
            "mở youtube", "youtube", "smarttube", "revanced", "mở bài", "bật bài", "phát bài", "phát nhạc", "nghe nhạc", "mở nhạc", "tìm bài", "tìm video",
            "dẫn đường", "chỉ đường", "vietmap", "bản đồ", "google maps", "mở ứng dụng", "mở app",
            "bật đèn viền", "tắt đèn viền",
            "zing", "mp3", "chạy ẩn", "chạy nền", "dưới nền", "chế độ nền", "nhạc nền", "phát nền", "bản cập nhật", "cài bản mới", "cài cập nhật", "cập nhật ngay", "màn hình chính", "trang chủ", "về home", "góc đánh lái", "độ đánh lái", "góc vô lăng",
            "âm lượng", "tâm lượng", "độ sáng", "tăng âm lượng", "giảm âm lượng", "to lên", "nhỏ xuống", "có mạng không", "wifi", "cam 360", "camera 360", "toàn cảnh", "phiên bản", "cập nhật", "bản mới",
            "tắt màn hình", "bật màn hình", "chụp màn hình", "về trang chủ", "màn hình chính", "về home", "nút home", "bấm home", "ấn home", "quay lại", "đa nhiệm", "bảo vệ mắt", "dọn bộ nhớ", "dọn ram", "đóng hết", "dọn hết", "đóng ứng dụng", "tắt ứng dụng", "đóng app", "tắt app", "thoát app", "thoát ứng dụng",
            "nhắc dừng xe", "xóa nhắc", "xem nhắc", "chế độ yên lặng", "tắt yên lặng",
            "đổ xăng", "ghi xăng", "nhiệt độ nước", "ắc quy", "áp suất lốp",
            "cứu hộ", "gửi vị trí", "sos",
            "đọc màn hình", "màn hình đang có gì", "màn hình đang hiện gì", "chọn kết quả", "chọn mục", "chọn cái", "chọn số", "gõ ", "nhập chữ", "điền chữ", "đóng hộp thoại", "đóng quảng cáo",
            "bấm đồng ý", "bấm xác nhận", "bấm cho phép", "bấm ok", "lên đầu trang", "phóng to toàn màn hình", "thu nhỏ màn hình", "tua tới", "tua lại", "phụ đề", "thích video", "bắt đầu dẫn đường", "hủy dẫn đường", "dừng dẫn đường", "căn giữa bản đồ", "trả lời tin nhắn", "nhắn lại", "phát wifi", "hotspot", "bật gps", "tắt gps", "chế độ tối", "các nút trên màn hình",
            "phóng to bản đồ", "thu nhỏ bản đồ", "zoom to", "zoom nhỏ", "nghe máy", "bắt máy", "cúp máy", "từ chối cuộc gọi", "loa ngoài", "bấm góc", "chạm góc", "giữa màn hình", "nhấn giữ", "bấm giữ", "xóa ô nhập", "xóa ô tìm kiếm", "quay lại 2 bước", "quay lại 3 bước", "đọc chỉ đường", "gạt công tắc", "tìm chữ", "trên màn hình có chữ", "hộp thoại đang báo gì", "đọc hộp thoại", "sao chép màn hình", "dán vào ô nhập", "dán chữ", "thanh trượt", "phát ngẫu nhiên", "trộn bài", "lặp lại bài này", "tải lại trang", "làm mới màn hình"
        )
        if (urgentLocalKeywords.any { low.contains(it) }) return false

        // Chỉ nhường trước cho AI online khi có phủ định/sửa ý rõ ràng hoặc yêu cầu giải thích/tư vấn sâu
        val strictCloudDisambiguationCues = listOf(
            "chứ không phải", "không phải cái", "thay vì", "ý anh là", "ý của anh",
            "giải thích chi tiết", "so sánh chi tiết", "tư vấn mua", "viết một bài"
        )
        return strictCloudDisambiguationCues.any { low.contains(it) }
    }

    private fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    companion object {
        private val REGEX_WHITESPACE = Regex("""\s+""")
        private const val PARTIAL_FAST_COMMIT_MS = 2_450L
    }
}
