package com.fadil.obdhud.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.databinding.ActivityGeminiCopilotBinding
import com.fadil.obdhud.diagnostics.RuntimeHealthMonitor
import com.fadil.obdhud.service.ObdForegroundService
import org.json.JSONObject

/**
 * Trợ lý Co-Pilot 2 tầng (v3.3.0 Siêu tốc):
 * - Tầng 1: Nghe giọng nói tiếng Việt (tái sử dụng SpeechRecognizer ấm + chốt câu nhanh 950ms)
 *   -> xử lý lệnh tức thì (Zing MP3, YouTube, Vietmap, nhạc, xe).
 * - Tầng 2: Nếu là câu tâm sự/hỏi chuyện -> tự gửi vào cuộc trò chuyện Gemini Pro riêng trong WebView,
 *   đọc cuốn chiếu TỪNG CÂU ngay khi Gemini đang trả lời (Streaming TTS) và tự thực thi thẻ [CMD:...].
 */
class GeminiWebViewActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGeminiCopilotBinding
    private lateinit var prefs: PrefsManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var obdService: ObdForegroundService? = null
    private var serviceBound = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var hasCommittedTurn = false
    private var lastPartialText = ""
    private var partialCommitRunnable: Runnable? = null

    private var isWaitingGemini = false
    @Volatile private var pendingBugReportPrompt: String? = null
    @Volatile private var pendingBugReportAutoReturn: Boolean = false
    private var lastResponseCountBeforeSend = 0
    private var lastReplyTextBeforeSend = ""
    private var lastSentUserPrompt = ""
    private var lastSeenReplyText = ""
    private var spokenCharCount = 0
    private var hasStartedStreamingSpeech = false
    private var stableTicks = 0
    private var pollStartMs = 0L

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startVoiceListening()
        } else {
            Toast.makeText(this, "Cần quyền Micro để nói chuyện với Trợ lý.", Toast.LENGTH_LONG).show()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? ObdForegroundService.LocalBinder ?: return
            obdService = binder.getService()
            serviceBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            obdService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGeminiCopilotBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PrefsManager(this)

        bindService(
            Intent(this, ObdForegroundService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )

        setupWebView()
        setupButtons()

        // Pre-warm SpeechRecognizer ngay khi mở Activity để bấm là nghe tức thì
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            ensureWarmRecognizer()
        }

        val bugPrompt = intent?.getStringExtra(EXTRA_BUG_REPORT_PROMPT)?.trim().orEmpty()
        if (bugPrompt.isNotBlank()) {
            pendingBugReportPrompt = bugPrompt
            pendingBugReportAutoReturn = intent?.getBooleanExtra(EXTRA_BUG_REPORT_AUTO_RETURN, true) ?: true
            binding.tvCopilotStatus.text = "🐞 Đang mở luồng Gemini để gửi báo lỗi..."
            mainHandler.postDelayed({ dispatchPendingBugReport() }, 1_600L)
        } else {
            val initialPrompt = intent?.getStringExtra(EXTRA_INITIAL_PROMPT)?.trim().orEmpty()
            if (initialPrompt.isNotBlank()) {
                mainHandler.postDelayed({ handleSpokenInput(initialPrompt) }, 900L)
            } else if (shouldAutoListen(intent)) {
                mainHandler.postDelayed({ ensureMicAndListen() }, 120L)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val bugPrompt = intent.getStringExtra(EXTRA_BUG_REPORT_PROMPT)?.trim().orEmpty()
        if (bugPrompt.isNotBlank()) {
            val bugUrl = intent.getStringExtra(EXTRA_BUG_REPORT_URL)?.trim().orEmpty()
                .ifBlank { RuntimeHealthMonitor.GEMINI_BUG_REPORT_URL }
            pendingBugReportPrompt = bugPrompt
            pendingBugReportAutoReturn = intent.getBooleanExtra(EXTRA_BUG_REPORT_AUTO_RETURN, true)
            binding.tvCopilotStatus.text = "🐞 Đang mở luồng Gemini để gửi báo lỗi..."
            val currentUrl = binding.webGeminiCopilot.url.orEmpty()
            if (!currentUrl.contains("62156165b7813cfe")) {
                binding.webGeminiCopilot.loadUrl(bugUrl)
            }
            mainHandler.postDelayed({ dispatchPendingBugReport() }, 1_400L)
            return
        }
        val initialPrompt = intent.getStringExtra(EXTRA_INITIAL_PROMPT)?.trim().orEmpty()
        if (initialPrompt.isNotBlank()) {
            mainHandler.postDelayed({ handleSpokenInput(initialPrompt) }, 450L)
        } else if (shouldAutoListen(intent)) {
            mainHandler.postDelayed({ ensureMicAndListen() }, 100L)
        }
    }

    override fun onResume() {
        super.onResume()
        startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_PAUSE_AMBIENT_MIC))
    }

    override fun onPause() {
        super.onPause()
        startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_RESUME_AMBIENT_MIC))
    }

    override fun onDestroy() {
        clearPartialCommitTimer()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
        }
        CookieManager.getInstance().flush()
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(binding.webGeminiCopilot, true)

        binding.webGeminiCopilot.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            // Bỏ chuỗi "; wv" để Google Sign-In hoạt động ổn định trên WebView
            userAgentString = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        }

        binding.webGeminiCopilot.webChromeClient = WebChromeClient()
        binding.webGeminiCopilot.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                if (pendingBugReportPrompt != null) {
                    mainHandler.postDelayed({ dispatchPendingBugReport() }, 600L)
                }
            }
        }

        val bugReportUrl = intent?.getStringExtra(EXTRA_BUG_REPORT_URL)?.trim().orEmpty()
        val targetUrl = when {
            bugReportUrl.isNotBlank() -> bugReportUrl
            else -> prefs.geminiChatUrl.ifBlank { DEFAULT_GEMINI_URL }
        }
        binding.webGeminiCopilot.loadUrl(targetUrl)
    }

    private fun setupButtons() {
        binding.btnCopilotBack.setOnClickListener {
            moveTaskToBack(true)
        }
        binding.btnCopilotMic.setOnClickListener {
            if (isListening) {
                stopVoiceListening()
            } else {
                ensureMicAndListen()
            }
        }
        binding.btnCopilotSaveUrl.setOnClickListener {
            val currentUrl = binding.webGeminiCopilot.url.orEmpty()
            if (currentUrl.startsWith("https://gemini.google.com")) {
                prefs.geminiChatUrl = currentUrl
                Toast.makeText(this, "Đã lưu luồng chat Gemini Pro riêng!", Toast.LENGTH_SHORT).show()
                binding.tvCopilotStatus.text = "Đã lưu link chat riêng"
            } else {
                Toast.makeText(this, "Hãy mở trang gemini.google.com trước khi lưu.", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnCopilotTrain.setOnClickListener {
            val prompt = LocalVoiceCommandRouter.buildCopilotTrainingPrompt(prefs.resolveActiveOwnerName(this))
            sendPromptToGeminiWeb(prompt, speakReply = true)
            binding.tvCopilotStatus.text = "Đã gửi luật Co-Pilot vào Gemini Pro..."
        }
    }

    private fun ensureMicAndListen() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startVoiceListening()
    }

    private fun ensureWarmRecognizer(): SpeechRecognizer? {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return null
        speechRecognizer?.let { return it }
        val created = runCatching { SpeechRecognizer.createSpeechRecognizer(this) }.getOrNull() ?: return null
        created.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                binding.tvCopilotStatus.text = "🎧 Đang nghe..."
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                binding.tvCopilotStatus.text = "⚡ Đang xử lý..."
            }
            override fun onError(error: Int) {
                clearPartialCommitTimer()
                isListening = false
                binding.btnCopilotMic.text = "🎙️ Nói ngay"
                if (hasCommittedTurn) return
                // Nếu đã kịp bắt được câu nói tạm thì chốt luôn thay vì báo lỗi
                if (lastPartialText.length >= 2) {
                    val fallbackText = lastPartialText
                    hasCommittedTurn = true
                    handleSpokenInput(fallbackText)
                    return
                }
                binding.tvCopilotStatus.text = "Chưa nghe rõ (mã $error). Bấm 'Nói ngay' để thử lại."
            }
            override fun onResults(results: Bundle?) {
                clearPartialCommitTimer()
                isListening = false
                binding.btnCopilotMic.text = "🎙️ Nói ngay"
                if (hasCommittedTurn) return
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                    .ifBlank { lastPartialText }
                if (spoken.isBlank()) {
                    binding.tvCopilotStatus.text = "Chưa nghe thấy lời nói."
                    return
                }
                hasCommittedTurn = true
                handleSpokenInput(spoken)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (hasCommittedTurn) return
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotBlank()) {
                    lastPartialText = partial
                    binding.tvCopilotTranscript.text = "${prefs.resolveActiveOwnerName(this@GeminiWebViewActivity)}: $partial"
                    schedulePartialFastCommit()
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        speechRecognizer = created
        return created
    }

    private fun schedulePartialFastCommit() {
        clearPartialCommitTimer()
        val runnable = Runnable {
            if (!isDestroyed && isListening && !hasCommittedTurn && lastPartialText.length >= 2) {
                val committed = lastPartialText
                hasCommittedTurn = true
                isListening = false
                binding.btnCopilotMic.text = "🎙️ Nói ngay"
                runCatching { speechRecognizer?.cancel() }
                handleSpokenInput(committed)
            }
        }
        partialCommitRunnable = runnable
        mainHandler.postDelayed(runnable, PARTIAL_FAST_COMMIT_MS)
    }

    private fun clearPartialCommitTimer() {
        partialCommitRunnable?.let { mainHandler.removeCallbacks(it) }
        partialCommitRunnable = null
    }

    private fun startVoiceListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Màn hình chưa có dịch vụ nhận giọng nói Google.", Toast.LENGTH_LONG).show()
            return
        }
        stopVoiceListening()
        isWaitingGemini = false
        hasCommittedTurn = false
        lastPartialText = ""
        isListening = true
        binding.btnCopilotMic.text = "⏹️ Đang nghe..."
        binding.tvCopilotStatus.text = "🎧 Đang nghe giọng nói tiếng Việt..."

        val recognizer = ensureWarmRecognizer()
        if (recognizer == null) {
            isListening = false
            binding.btnCopilotMic.text = "🎙️ Nói ngay"
            Toast.makeText(this, "Không khởi tạo được micro nhận giọng nói.", Toast.LENGTH_SHORT).show()
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L)
        }
        val started = runCatching { recognizer.startListening(intent) }.isSuccess
        if (!started) {
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            ensureWarmRecognizer()?.startListening(intent)
        }
    }

    private fun stopVoiceListening() {
        clearPartialCommitTimer()
        isListening = false
        binding.btnCopilotMic.text = "🎙️ Nói ngay"
        runCatching { speechRecognizer?.cancel() }
    }

    private fun handleSpokenInput(spoken: String) {
        val ownerName = prefs.resolveActiveOwnerName(this)
        binding.tvCopilotTranscript.text = "$ownerName: $spoken"
        val currentTelemetry = obdService?.telemetry?.value

        // Tầng 1: Thử xử lý lệnh điều khiển cục bộ tức thì (thay Kiki)
        val localRes = LocalVoiceCommandRouter.tryHandleLocalCommand(this, spoken, currentTelemetry)
        if (localRes.handled) {
            binding.tvCopilotStatus.text = "⚡ Thực hiện lệnh tức thì"
            if (localRes.spokenReply.isNotBlank()) {
                binding.tvCopilotTranscript.text = "$ownerName: $spoken  →  ${localRes.spokenReply}"
                speakViaService(localRes.spokenReply, queueAdd = false)
            }
            if (localRes.shouldAutoMinimize) {
                mainHandler.postDelayed({ moveTaskToBack(true) }, 450L)
            }
            return
        }

        // Dừng hội thoại liên tục nếu người dùng nói kết thúc
        val lowerSpoken = spoken.lowercase()
        if (binding.swContinuousChat.isChecked && (lowerSpoken.contains("thôi nhé") || lowerSpoken.contains("tạm dừng") || lowerSpoken.contains("dừng lại") || lowerSpoken == "cảm ơn")) {
            binding.swContinuousChat.isChecked = false
            binding.tvCopilotStatus.text = "Đã kết thúc trò chuyện liên tục."
            speakViaService("Dạ vâng, lái xe thật êm và an toàn nhé!", queueAdd = false)
            return
        }

        // Tầng 1.5: Bộ não trả lời Tiếng Việt 100% OFFLINE (<5ms, không cần mạng hay Gemini Pro)
        val offlineReply = OfflineVietnameseBrain.tryReply(this, spoken, currentTelemetry)
        if (!offlineReply.isNullOrBlank()) {
            binding.tvCopilotStatus.text = "⚡ Trả lời Offline tức thì"
            binding.tvCopilotTranscript.text = "$ownerName: $spoken  →  $offlineReply"
            speakViaService(offlineReply, queueAdd = false)
            if (binding.swContinuousChat.isChecked) {
                val estSpeakMs = (offlineReply.length * 52L).coerceIn(1600L, 9500L)
                mainHandler.postDelayed({
                    if (!isDestroyed && binding.swContinuousChat.isChecked && !isListening && !isWaitingGemini) {
                        ensureMicAndListen()
                    }
                }, estSpeakMs)
            }
            return
        }

        // Kiểm tra mạng Wi-Fi tức thì (tránh treo 30s khi đi đèo mất sóng)
        if (!isOnline()) {
            binding.tvCopilotStatus.text = "Mất mạng Wi-Fi • Chế độ Offline"
            speakViaService("Hiện chưa có mạng nên em chưa tra trực tuyến được, nhưng hỏi em thông số xe, bảo dưỡng, luật giao thông, tính nhẩm, đố vui hay mở nhạc thì em cân hết luôn ạ!", queueAdd = false)
            return
        }

        // Tầng 2: Gửi sang luồng chat Gemini Pro riêng trong WebView kèm ngữ cảnh xe
        val contextLine = if (prefs.copilotAttachTelemetry) {
            LocalVoiceCommandRouter.buildVehicleContextLine(currentTelemetry)
        } else {
            ""
        }
        val finalPrompt = if (contextLine.isNotBlank()) "$contextLine $spoken" else spoken
        lastSentUserPrompt = spoken
        binding.tvCopilotStatus.text = "✨ Đang hỏi Gemini Pro..."
        sendPromptToGeminiWeb(finalPrompt, speakReply = true)
    }

    private fun dispatchPendingBugReport() {
        val prompt = pendingBugReportPrompt ?: return
        val autoReturn = pendingBugReportAutoReturn
        pendingBugReportPrompt = null
        binding.tvCopilotStatus.text = "🐞 Đang gửi báo lỗi trực tiếp về Gemini..."
        sendPromptToGeminiWeb(
            prompt = prompt,
            speakReply = false,
            retryCount = 0,
            isBugReport = true,
            autoReturnOnSuccess = autoReturn
        )
    }

    private fun sendPromptToGeminiWeb(
        prompt: String,
        speakReply: Boolean,
        retryCount: Int = 0,
        isBugReport: Boolean = false,
        autoReturnOnSuccess: Boolean = false
    ) {
        val escaped = JSONObject.quote(prompt)
        val js = """
            (function() {
                var responses = document.querySelectorAll('model-response, .model-response-text, message-content');
                var prevCount = responses.length;
                var prevLastText = prevCount > 0 ? (responses[prevCount - 1].innerText || '').trim() : '';
                var input = document.querySelector('div.ql-editor[contenteditable="true"], rich-textarea div[contenteditable="true"], div[role="textbox"][contenteditable="true"], textarea');
                if (!input) return JSON.stringify({ok: false, reason: 'no_input', count: prevCount, lastText: prevLastText});
                input.focus();
                if (input.tagName === 'TEXTAREA') {
                    input.value = $escaped;
                    input.dispatchEvent(new Event('input', {bubbles: true}));
                } else {
                    input.innerText = $escaped;
                    input.dispatchEvent(new InputEvent('input', {bubbles: true, inputType: 'insertText'}));
                }
                setTimeout(function() {
                    var btn = document.querySelector('button.send-button, button[aria-label*="Send"], button[aria-label*="Gửi"], button[data-mat-icon-name="send"]');
                    if (btn && !btn.disabled) {
                        btn.click();
                    } else {
                        var ev = new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true});
                        input.dispatchEvent(ev);
                    }
                }, 80);
                return JSON.stringify({ok: true, count: prevCount, lastText: prevLastText});
            })();
        """.trimIndent()

        binding.webGeminiCopilot.evaluateJavascript(js) { raw ->
            val parsed = runCatching {
                val unquoted = JSONObject("{\"v\":$raw}").getString("v")
                JSONObject(unquoted)
            }.getOrNull()
            val maxRetries = if (isBugReport) 14 else 8
            if (parsed == null || !parsed.optBoolean("ok", false)) {
                if (retryCount < maxRetries && !isDestroyed) {
                    binding.tvCopilotStatus.text = if (isBugReport) {
                        "🐞 Đang chờ luồng Gemini sẵn sàng (${retryCount + 1}/$maxRetries)..."
                    } else {
                        "✨ Đang chờ trang Gemini sẵn sàng (${retryCount + 1}/$maxRetries)..."
                    }
                    mainHandler.postDelayed({
                        sendPromptToGeminiWeb(prompt, speakReply, retryCount + 1, isBugReport, autoReturnOnSuccess)
                    }, 700L)
                    return@evaluateJavascript
                }
                binding.tvCopilotStatus.text = "Chưa thấy ô nhập Gemini. Hãy đăng nhập Gemini Pro bên dưới."
                if (!isBugReport) {
                    speakViaService("Em chưa kết nối được với Gemini Pro, kiểm tra lại đăng nhập trên màn hình giúp em nhé!", queueAdd = false)
                }
                return@evaluateJavascript
            }
            lastResponseCountBeforeSend = parsed.optInt("count", 0)
            lastReplyTextBeforeSend = parsed.optString("lastText", "").trim()
            lastSeenReplyText = ""
            spokenCharCount = 0
            hasStartedStreamingSpeech = false
            stableTicks = 0
            pollStartMs = System.currentTimeMillis()
            isWaitingGemini = !isBugReport
            if (isBugReport) {
                RuntimeHealthMonitor.markBugReportSent(this)
                binding.tvCopilotStatus.text = "✅ Đã gửi báo lỗi trực tiếp về Gemini để yêu cầu chỉnh sửa!"
                Toast.makeText(this, "Đã gửi báo lỗi về Gemini để yêu cầu chỉnh sửa!", Toast.LENGTH_SHORT).show()
                if (autoReturnOnSuccess) {
                    mainHandler.postDelayed({
                        if (!isDestroyed) moveTaskToBack(true)
                    }, 2_500L)
                }
            } else if (speakReply) {
                mainHandler.postDelayed({ pollGeminiReply() }, INITIAL_POLL_DELAY_MS)
            }
        }
    }

    private fun pollGeminiReply() {
        if (!isWaitingGemini || isDestroyed) return
        if (System.currentTimeMillis() - pollStartMs > 30_000L) {
            isWaitingGemini = false
            binding.tvCopilotStatus.text = "Gemini phản hồi quá lâu, thử lại nhé."
            return
        }
        val js = """
            (function() {
                var nodes = document.querySelectorAll('model-response, .model-response-text, message-content');
                var count = nodes.length;
                var text = '';
                if (count > 0) {
                    text = (nodes[count - 1].innerText || '').trim();
                }
                var stopBtn = document.querySelector('button[aria-label*="Stop"], button[aria-label*="Dừng"], .stop-icon');
                var streaming = !!stopBtn;
                return JSON.stringify({count: count, text: text, streaming: streaming});
            })();
        """.trimIndent()

        binding.webGeminiCopilot.evaluateJavascript(js) { raw ->
            val parsed = runCatching {
                val unquoted = JSONObject("{\"v\":$raw}").getString("v")
                JSONObject(unquoted)
            }.getOrNull()
            val count = parsed?.optInt("count", 0) ?: 0
            val text = parsed?.optString("text", "").orEmpty()
            val streaming = parsed?.optBoolean("streaming", false) ?: false

            // Tuyệt đối KHÔNG đọc lại tin nhắn cũ trước khi Gemini thực sự tạo phản hồi mới!
            val isTrulyNew = text.isNotBlank() &&
                text != lastReplyTextBeforeSend &&
                (count > lastResponseCountBeforeSend || streaming)

            if (isTrulyNew) {
                binding.tvCopilotTranscript.text = "Gemini: ${stripCmdTagsForSpeech(text)}"
                // Streaming TTS: vừa thấy xong câu đầu tiên của phản hồi MỚI là đọc ngay
                flushStreamingSentences(text)
            }

            if (isTrulyNew && !streaming && text == lastSeenReplyText) {
                stableTicks++
            } else {
                if (isTrulyNew) lastSeenReplyText = text
                stableTicks = 0
            }

            if (isTrulyNew && lastSeenReplyText.isNotBlank() && !streaming && stableTicks >= 1) {
                isWaitingGemini = false
                val (cleanReply, launchedApp) = LocalVoiceCommandRouter.processGeminiResponseAndExecute(this, lastSeenReplyText)
                if (lastSentUserPrompt.isNotBlank() && cleanReply.isNotBlank()) {
                    OfflineVietnameseBrain.recordExternalTurn(lastSentUserPrompt, cleanReply, prefs.resolveActiveOwnerName(this), this)
                }
                binding.tvCopilotStatus.text = if (launchedApp) "✨ Đã trả lời & mở ứng dụng" else "🔊 Gemini Pro đã trả lời"
                binding.tvCopilotTranscript.text = "Gemini: $cleanReply"

                val remaining = if (spokenCharCount < cleanReply.length) {
                    cleanReply.substring(spokenCharCount).trim()
                } else {
                    ""
                }
                if (remaining.isNotBlank() && spokenCharCount < MAX_SPOKEN_CHARS) {
                    val allowedTail = remaining.take((MAX_SPOKEN_CHARS - spokenCharCount).coerceAtLeast(0))
                    if (allowedTail.isNotBlank()) {
                        speakViaService(allowedTail, queueAdd = hasStartedStreamingSpeech)
                        spokenCharCount += allowedTail.length
                        hasStartedStreamingSpeech = true
                    }
                }

                if (launchedApp) {
                    mainHandler.postDelayed({ moveTaskToBack(true) }, 650L)
                } else if (binding.swContinuousChat.isChecked) {
                    val tailChars = remaining.length.coerceAtMost(MAX_SPOKEN_CHARS)
                    val estSpeakMs = (tailChars * 52L).coerceIn(1400L, 9000L)
                    mainHandler.postDelayed({
                        if (!isDestroyed && binding.swContinuousChat.isChecked && !isListening && !isWaitingGemini) {
                            ensureMicAndListen()
                        }
                    }, estSpeakMs)
                }
            } else {
                mainHandler.postDelayed({ pollGeminiReply() }, POLL_INTERVAL_MS)
            }
        }
    }

    private fun flushStreamingSentences(rawText: String) {
        if (spokenCharCount >= MAX_SPOKEN_CHARS) return
        // Tránh đọc sớm nếu cuối chuỗi đang có thẻ [CMD:...] chưa đóng ngoặc
        val openBracket = rawText.lastIndexOf("[CMD:")
        val closeBracket = rawText.lastIndexOf(']')
        val safeRaw = if (openBracket >= 0 && openBracket > closeBracket) {
            rawText.substring(0, openBracket)
        } else {
            rawText
        }
        val clean = stripCmdTagsForSpeech(safeRaw)
        if (clean.length <= spokenCharCount + 16) return

        val pending = clean.substring(spokenCharCount)
        val boundaryIdx = findLastSentenceBoundary(pending)
        if (boundaryIdx < 16) return

        val rawChunk = pending.substring(0, boundaryIdx + 1).trim()
        val allowedChunk = rawChunk.take((MAX_SPOKEN_CHARS - spokenCharCount).coerceAtLeast(0))
        if (allowedChunk.isNotBlank()) {
            binding.tvCopilotStatus.text = "🔊 Đang đọc trực tiếp..."
            speakViaService(allowedChunk, queueAdd = hasStartedStreamingSpeech)
            hasStartedStreamingSpeech = true
        }
        spokenCharCount += boundaryIdx + 1
    }

    private fun findLastSentenceBoundary(text: String): Int {
        for (i in text.length - 1 downTo 0) {
            val c = text[i]
            if (c == '.' || c == '!' || c == '?' || c == '\n') {
                return i
            }
        }
        return -1
    }

    private fun stripCmdTagsForSpeech(raw: String): String {
        return raw.replace(CMD_TAG_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    private fun shouldAutoListen(intent: Intent?): Boolean {
        if (intent == null) return false
        return intent.getBooleanExtra(EXTRA_AUTO_LISTEN, false) ||
            intent.action == Intent.ACTION_ASSIST ||
            intent.action == "android.intent.action.VOICE_ASSIST"
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun speakViaService(text: String, queueAdd: Boolean = false) {
        if (text.isBlank()) return
        startService(
            Intent(this, ObdForegroundService::class.java)
                .setAction(ObdForegroundService.ACTION_SPEAK_TEXT)
                .putExtra(ObdForegroundService.EXTRA_SPEAK_TEXT, text)
                .putExtra(ObdForegroundService.EXTRA_SPEAK_QUEUE, queueAdd)
        )
    }

    companion object {
        const val EXTRA_AUTO_LISTEN = "extra_auto_listen"
        const val EXTRA_INITIAL_PROMPT = "extra_initial_prompt"
        const val EXTRA_BUG_REPORT_URL = "extra_bug_report_url"
        const val EXTRA_BUG_REPORT_PROMPT = "extra_bug_report_prompt"
        const val EXTRA_BUG_REPORT_AUTO_RETURN = "extra_bug_report_auto_return"
        const val DEFAULT_GEMINI_URL = "https://gemini.google.com/app"
        private const val PARTIAL_FAST_COMMIT_MS = 2_400L
        private const val INITIAL_POLL_DELAY_MS = 350L
        private const val POLL_INTERVAL_MS = 280L
        private const val MAX_SPOKEN_CHARS = 480
        private val CMD_TAG_REGEX = Regex("""\[CMD:[^\]]+\]""")
        private val MULTI_SPACE_REGEX = Regex("""\s{2,}""")
    }
}
