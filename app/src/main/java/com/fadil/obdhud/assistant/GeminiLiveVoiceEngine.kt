package com.fadil.obdhud.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Base64
import com.fadil.obdhud.data.FuelLedgerRepository
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripHistoryRepository
import com.fadil.obdhud.data.TripStats
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Động cơ Gemini Live WebSocket hai chiều (BidiGenerateContent) tích hợp trực tiếp cho Fadil-HUD-DNT:
 * - Chỉ kích hoạt khi người dùng bật tùy chọn Gemini Live trong Cài đặt, đã có API Key và đầu OXPRO đang có mạng.
 * - Tự động đẩy toàn bộ dữ liệu xe (OBD2 sống, chuyến đi, lịch sử đổ xăng, thời tiết GPS, trạng thái đầu OXPRO,
 *   trí nhớ chủ xe) ngay khi khởi tạo phiên VÀ cập nhật ngầm trước mỗi lượt trả lời.
 * - Tự động kết nối lại bằng `sessionResumption` khi máy chủ gửi `goAway`, hết hạn phiên hoặc rớt 4G.
 * - Phát luồng âm thanh gốc 24kHz PCM qua AudioTrack chuẩn định tuyến loa đầu OXPRO X360 (không dùng USAGE_ALARM).
 */
class GeminiLiveVoiceEngine(
    private val context: Context,
    private val prefs: PrefsManager,
    private val telemetryProvider: () -> TelemetryData?,
    private val tripStatsProvider: () -> TripStats?,
    private val onSpeakingChanged: (Boolean) -> Unit = {},
    private val onTranscriptUpdate: (header: String, body: String, durationMs: Long) -> Unit = { _, _, _ -> },
    private val onVisualizerPcm: (pcm: ShortArray, len: Int, rms: Float) -> Unit = { _, _, _ -> },
    private val onTurnCompleted: (userText: String, assistantTranscript: String, speakerName: String) -> Unit = { _, _, _ -> },
    private val onTurnFallback: (userText: String, speakerName: String, reason: String) -> Unit = { _, _, _ -> },
    private val onSpeakTextFallback: (text: String) -> Unit = {}
) {

    companion object {
        private const val WS_ENDPOINT_BASE =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val OUTPUT_SAMPLE_RATE = 24_000
        // Tuyệt đối không nhảy sang gemini-live-1; giữ 4 model Live Free chất lượng cao để chọn & so giọng trực tiếp
        private val LIVE_MODELS = listOf(
            "models/gemini-2.5-flash-native-audio-preview-12-2025",
            "models/gemini-3.1-flash-live-preview",
            "models/gemini-3.8-live",
            "models/gemini-4-live"
        )

        data class LiveModelOption(
            val modelId: String,
            val label: String
        )

        val LIVE_MODEL_OPTIONS: List<LiveModelOption> = listOf(
            LiveModelOption("models/gemini-2.5-flash-native-audio-preview-12-2025", "⭐ Giọng chuẩn v3.55.220 (2.5 Flash Native Audio)"),
            LiveModelOption("models/gemini-3.1-flash-live-preview", "🎵 Gemini 3.1 Flash Live (Preview — Free)"),
            LiveModelOption("models/gemini-3.8-live", "🚀 Gemini 3.8 Live (Nhanh, thông minh — Free)"),
            LiveModelOption("models/gemini-4-live", "⚡ Gemini 4 Live (Free cả ngày — lỗi thì lùi giọng mặc định)")
        )
        private val POISON_PILL = ByteArray(0)
        private const val MAX_PLAYBACK_QUEUE_CHUNKS = 1200
        private const val PREBUFFER_TARGET_BYTES = 9_600 // ~200ms PCM 24kHz 16-bit mono chống giật đầu câu
        private const val TURN_WATCHDOG_MS = 10_500L
        private const val RESUMPTION_HANDLE_MAX_AGE_MS = 50L * 60_000L
        private const val SELF_ECHO_WINDOW_MS = 8_500L
        private val REGEX_ECHO_SPLIT = Regex("""[^\p{L}\p{N}]+""")

        data class LiveStyleOption(
            val id: String,
            val label: String,
            val promptInstruction: String
        )

        data class LiveVoiceOption(
            val voiceName: String,
            val label: String
        )

        val LIVE_VOICE_OPTIONS: List<LiveVoiceOption> = listOf(
            LiveVoiceOption("Aoede", "✨ Aoede — Nữ ấm áp, chuẩn v3.55.220 (mặc định)"),
            LiveVoiceOption("Despina", "💋 Despina — Nữ mượt mà, quyến rũ nhẹ, cuốn hút"),
            LiveVoiceOption("Callirrhoe", "🌹 Callirrhoe — Nữ ngọt ngào, mềm mượt, duyên dáng"),
            LiveVoiceOption("Leda", "🎀 Leda — Nữ trẻ trung, nhí nhảnh, tươi tắn"),
            LiveVoiceOption("Zephyr", "🌸 Zephyr — Nữ trẻ sáng giọng, lanh lợi, dễ thương"),
            LiveVoiceOption("Laomedeia", "🎶 Laomedeia — Nữ trẻ vui tươi, hoạt bát, giàu năng lượng"),
            LiveVoiceOption("Sulafat", "💃 Sulafat — Nữ ấm áp, biểu cảm, tươi vui cuốn hút"),
            LiveVoiceOption("Autonoe", "💫 Autonoe — Nữ trẻ trong trẻo, ngọt ngào"),
            LiveVoiceOption("Achernar", "🦋 Achernar — Nữ mềm mại, dịu ngọt, thanh thoát"),
            LiveVoiceOption("Erinome", "🌟 Erinome — Nữ trẻ sáng rõ, thanh lịch, tươi tắn"),
            LiveVoiceOption("Vindemiatrix", "🌷 Vindemiatrix — Nữ dịu dàng, mềm mại"),
            LiveVoiceOption("Kore", "🎙️ Kore — Nữ rõ ràng, tự tin")
        )

        val LIVE_STYLE_OPTIONS: List<LiveStyleOption> = listOf(
            LiveStyleOption(
                "NATURAL_WARM",
                "✨ Tự nhiên, ấm áp (mặc định)",
                "giọng tiếng Việt tự nhiên, ấm áp, nhanh gọn, dí dỏm vừa phải như người thật ngồi ghế phụ"
            ),
            LiveStyleOption(
                "SEXY_PLAYFUL",
                "💋 Quyến rũ, nhí nhảnh, vui tươi",
                "giọng nữ trẻ quyến rũ nhẹ nhàng, ngọt ngào pha chút nhí nhảnh vui tươi, nhấn nhá duyên dáng, lanh lợi và tạo cảm giác hào hứng dễ chịu khi ngồi ghế phụ"
            ),
            LiveStyleOption(
                "SEXY_PLAYFUL_POLITE",
                "🌹 Quyến rũ, nhí nhảnh nhưng vẫn lịch sự",
                "giọng nữ trẻ quyến rũ nhẹ nhàng, ngọt ngào, nhí nhảnh và vui tươi, nhưng lời lẽ luôn giữ chừng mực, lịch sự, lễ phép (xưng em, gọi anh/chủ xe chuẩn mực, không suồng sã)"
            ),
            LiveStyleOption(
                "CHARMING_SWEET_POLITE",
                "✨ Duyên dáng, tươi vui, lịch sự tinh tế",
                "giọng nữ trẻ duyên dáng, ấm áp, tươi vui và cuốn hút, cách nói chuyện khéo léo, lịch sự, tôn trọng và tinh tế như trợ lý riêng cao cấp"
            ),
            LiveStyleOption(
                "FLIRTY_CHEERFUL",
                "💃 Nũng nịu dễ thương, tươi tắn, hoạt bát",
                "giọng nữ trẻ ngọt ngào, hơi nũng nịu tinh nghịch, tươi tắn và hoạt bát, hay pha trò duyên dáng giúp chuyến đi luôn vui vẻ"
            ),
            LiveStyleOption(
                "YOUNG_PLAYFUL",
                "🎀 Nữ trẻ nhí nhảnh, tinh nghịch, dễ thương",
                "giọng cô gái trẻ tuổi nhí nhảnh, tinh nghịch, tươi tắn, hơi nũng nịu dễ thương và có nhịp điệu sinh động như bạn thân ngồi ghế phụ"
            ),
            LiveStyleOption(
                "SWEET_COPILOT",
                "💕 Em gái ghế phụ ngọt ngào, hay pha trò",
                "giọng nữ trẻ ngọt ngào, thân mật, duyên dáng, hay pha trò nhẹ nhàng giúp người lái tỉnh táo và vui vẻ"
            ),
            LiveStyleOption(
                "BUBBLY_ENERGETIC",
                "⚡ Trẻ trung sôi nổi, lanh lợi, tràn năng lượng",
                "giọng nữ trẻ sôi nổi, lanh lợi, nhanh nhẹn, trong trẻo và tràn đầy năng lượng tích cực"
            ),
            LiveStyleOption(
                "CHEERFUL_LIVELY",
                "😄 Vui vẻ, năng động, dí dỏm",
                "giọng tiếng Việt vui vẻ, tươi tắn, giàu năng lượng, hơi tinh nghịch và dí dỏm để không khí trên xe luôn hào hứng"
            ),
            LiveStyleOption(
                "CALM_GENTLE",
                "🌿 Nhẹ nhàng, êm ái, chậm rãi",
                "giọng tiếng Việt nhẹ nhàng, êm ái, điềm tĩnh và chậm rãi hơn một chút, tạo cảm giác thư giãn khi lái xe"
            ),
            LiveStyleOption(
                "NORTHERN_CLEAR",
                "🎙️ Giọng Bắc chuẩn, rõ ràng",
                "giọng miền Bắc chuẩn, phát âm tròn vành rõ chữ, ngắn gọn, súc tích và lịch sự"
            ),
            LiveStyleOption(
                "SOUTHERN_SWEET",
                "🌸 Giọng Nam ngọt ngào, thân thiện",
                "giọng miền Nam ngọt ngào, mềm mại, thân thiện và gần gũi như người bạn đồng hành"
            ),
            LiveStyleOption(
                "NEWS_PRO",
                "📻 Phát thanh viên chuyên nghiệp",
                "giọng phát thanh viên chuyên nghiệp, mạch lạc, rõ nhịp, dứt khoát và đáng tin cậy"
            )
        )

        fun resolveStyleInstruction(styleId: String): String {
            return LIVE_STYLE_OPTIONS.firstOrNull { it.id.equals(styleId, ignoreCase = true) }?.promptInstruction
                ?: LIVE_STYLE_OPTIONS.first().promptInstruction
        }

        @Volatile
        var lastDiagnosticStatus: String = "⏳ Chưa kết nối Gemini 4 Live (sẽ tự nối khi đọc hoặc hỏi)"
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "GeminiLiveSched").apply { isDaemon = true }
    }

    private val toolExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GeminiLiveTools").apply { isDaemon = true }
    }

    private val stateLock = Any()
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var isStarted = false
    @Volatile private var isSetupComplete = false
    @Volatile private var isConnecting = false
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var resumptionHandleSavedMs = 0L
    @Volatile private var modelIndex = 0
    @Volatile private var apiKeyIndex = 0
    @Volatile private var reconnectAttempt = 0
    @Volatile private var isVerbatimTurn = false
    @Volatile private var isServerTurnInFlight = false
    @Volatile private var activeConnectedModel = ""
    @Volatile private var activeConnectedVoice = "Aoede"
    @Volatile private var activeConnectedStyle = ""
    @Volatile private var consecutive1011Count = 0
    private val socketSeq = AtomicLong(0L)
    @Volatile private var lastCloseCode = 0
    @Volatile private var lastCloseReason = ""
    @Volatile private var reconnectFuture: ScheduledFuture<*>? = null
    @Volatile private var setupLatch: CountDownLatch? = null
    @Volatile private var lastContextPushMs = 0L

    // Trạng thái lượt trả lời & phát âm thanh 24kHz
    private val speakingFlag = AtomicBoolean(false)
    private val audioTurnGen = AtomicInteger(0)
    private val audioQueue = LinkedBlockingQueue<ByteArray>(MAX_PLAYBACK_QUEUE_CHUNKS)
    @Volatile private var playbackThread: Thread? = null
    @Volatile private var activeAudioTrack: AudioTrack? = null
    @Volatile private var activeFocusReq: AudioFocusRequest? = null

    @Volatile private var activeUserText = ""
    @Volatile private var activeSpeakerName = ""
    @Volatile private var toolExecutedInCurrentTurn = false
    @Volatile private var receivedAudioInCurrentTurn = false
    private val transcriptBuilder = StringBuilder()
    @Volatile private var lastCompletedTranscript = ""
    @Volatile private var lastCompletedTranscriptMs = 0L
    private val pendingTurnId = AtomicInteger(0)
    @Volatile private var pendingTurnAwaitingResponse = false
    @Volatile private var pendingTurnFallbackFuture: ScheduledFuture<*>? = null

    val isSpeakingNow: Boolean
        get() = speakingFlag.get()

    /**
     * Lọc chống tự nghe lại giọng của chính Gemini Live phát ra loa xe OXPRO.
     */
    fun isLikelySelfEcho(heard: String): Boolean {
        val cleanHeard = heard.trim().lowercase(Locale("vi", "VN"))
        if (cleanHeard.length < 2) return false
        val now = System.currentTimeMillis()
        val liveSpoken = synchronized(transcriptBuilder) { transcriptBuilder.toString().trim() }
        val candidates = mutableListOf<String>()
        if (liveSpoken.isNotBlank() && (speakingFlag.get() || now - lastCompletedTranscriptMs <= SELF_ECHO_WINDOW_MS)) {
            candidates.add(liveSpoken.lowercase(Locale("vi", "VN")))
        }
        if (lastCompletedTranscript.isNotBlank() && now - lastCompletedTranscriptMs <= SELF_ECHO_WINDOW_MS) {
            candidates.add(lastCompletedTranscript.lowercase(Locale("vi", "VN")))
        }
        if (candidates.isEmpty()) return false

        val heardTokens = REGEX_ECHO_SPLIT.split(cleanHeard).filter { it.length >= 2 }
        for (spokenText in candidates) {
            if (cleanHeard.length >= 6 && spokenText.contains(cleanHeard)) return true
            if (heardTokens.size >= 2) {
                val spokenSet = REGEX_ECHO_SPLIT.split(spokenText).filter { it.length >= 2 }.toHashSet()
                if (spokenSet.isNotEmpty()) {
                    val overlap = heardTokens.count { it in spokenSet }
                    if (overlap >= 2 && overlap.toFloat() / heardTokens.size.toFloat() >= 0.55f) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun cancelPendingTurnWatchdog() {
        pendingTurnAwaitingResponse = false
        synchronized(stateLock) {
            pendingTurnFallbackFuture?.cancel(false)
            pendingTurnFallbackFuture = null
        }
    }

    private fun markTurnResponseReceived() {
        if (pendingTurnAwaitingResponse) {
            cancelPendingTurnWatchdog()
        }
    }

    @Volatile private var pendingVerbatimFallback: (() -> Unit)? = null

    private fun triggerTurnFallbackIfPending(reason: String) {
        val verbatimFb: (() -> Unit)?
        val shouldFallback = synchronized(stateLock) {
            if (!pendingTurnAwaitingResponse) {
                verbatimFb = null
                false
            } else {
                pendingTurnAwaitingResponse = false
                pendingTurnFallbackFuture?.cancel(false)
                pendingTurnFallbackFuture = null
                verbatimFb = pendingVerbatimFallback
                pendingVerbatimFallback = null
                true
            }
        }
        if (!shouldFallback) return
        if (verbatimFb != null) {
            verbatimFb.invoke()
        } else if (activeUserText.isNotBlank()) {
            val uText = activeUserText
            val spk = activeSpeakerName.ifBlank { prefs.resolveActiveOwnerName(appContext) }
            onTurnFallback(uText, spk, reason)
        }
    }

    private fun isLiveRequested(): Boolean = prefs.geminiLiveEnabled || prefs.alwaysUseGemini4Live

    fun isEnabledAndReadyToUse(): Boolean {
        val hasKey = prefs.getGeminiApiKeyList().isNotEmpty() || prefs.geminiApiKey.trim().length >= 20
        val online = OnlineQuickLookupEngine.isOnline(appContext)
        if (!isLiveRequested()) {
            lastDiagnosticStatus = "⚪ Đang tắt Gemini Live"
            return false
        }
        if (!hasKey) {
            lastDiagnosticStatus = "🔴 Thiếu Gemini API Key (chưa thể dùng 4 Live)"
            return false
        }
        if (!online) {
            lastDiagnosticStatus = "📴 Không có mạng — đang dùng giọng dự phòng"
            return false
        }
        return true
    }

    private fun orderedLiveModels(): List<String> {
        val preferred = prefs.geminiLiveModelId.trim()
        // Nếu người dùng chọn riêng Gemini 4 Live: chỉ chạy gemini-4-live, lỗi thì lùi thẳng về giọng mặc định (không nhảy sang gemini-live-1)
        if (preferred == "models/gemini-4-live") {
            return listOf("models/gemini-4-live")
        }
        val list = mutableListOf<String>()
        if (preferred.startsWith("models/") && !preferred.contains("gemini-live-1", ignoreCase = true)) {
            list.add(preferred)
        }
        for (m in LIVE_MODELS) {
            if (m !in list) list.add(m)
        }
        return list
    }

    fun reconnectIfModelChanged() {
        reconnectIfConfigChanged()
    }

    fun reconnectIfConfigChanged() {
        val desiredModel = prefs.geminiLiveModelId.trim()
        val desiredVoice = prefs.geminiLiveVoiceName.trim().ifBlank { "Aoede" }
        val desiredStyle = prefs.gemini4LiveStyle.trim()
        val modelChanged = desiredModel.isNotBlank() && activeConnectedModel.isNotBlank() && activeConnectedModel != desiredModel
        val voiceChanged = activeConnectedVoice.isNotBlank() && !activeConnectedVoice.equals(desiredVoice, ignoreCase = true)
        val styleChanged = activeConnectedStyle.isNotBlank() && !activeConnectedStyle.equals(desiredStyle, ignoreCase = true)
        if (modelChanged || voiceChanged || styleChanged) {
            stopSpeaking()
            synchronized(stateLock) {
                socketSeq.incrementAndGet()
                modelIndex = 0
                consecutive1011Count = 0
                resumptionHandle = null
                isSetupComplete = false
                isConnecting = false
                isServerTurnInFlight = false
                runCatching { webSocket?.close(1000, "Switch config") }
                webSocket = null
            }
            if (isLiveRequested()) {
                isStarted = true
                connectInternal(forceFresh = true)
            }
        }
    }

    /** Chỉ hủy socket cũ nếu server thực sự đang stream dở; nếu chỉ còn xả đuôi AudioTrack cục bộ thì chỉ stopSpeaking() để giữ nguyên kết nối. */
    private fun resetSocketIfTurnInFlight() {
        if (!isServerTurnInFlight) {
            if (speakingFlag.get()) stopSpeaking()
            return
        }
        stopSpeaking()
        synchronized(stateLock) {
            socketSeq.incrementAndGet()
            isSetupComplete = false
            isConnecting = false
            isServerTurnInFlight = false
            runCatching { webSocket?.cancel() }
            webSocket = null
        }
    }

    fun startIfEnabled() {
        val hasKey = prefs.getGeminiApiKeyList().isNotEmpty() || prefs.geminiApiKey.trim().length >= 20
        if (!isLiveRequested() || !hasKey) {
            stop()
            return
        }
        isStarted = true
        ensurePlaybackThread()
        if (OnlineQuickLookupEngine.isOnline(appContext) && !isSetupComplete && !isConnecting) {
            connectInternal(forceFresh = false)
        }
    }

    fun stop() {
        isStarted = false
        cancelPendingTurnWatchdog()
        cancelPendingReconnect()
        stopSpeaking()
        synchronized(stateLock) {
            isSetupComplete = false
            isConnecting = false
            setupLatch?.countDown()
            setupLatch = null
            runCatching { webSocket?.close(1000, "Stopped by user") }
            webSocket = null
        }
    }

    fun release() {
        stop()
        runCatching { playbackThread?.interrupt() }
        playbackThread = null
        runCatching { scheduler.shutdownNow() }
        runCatching { toolExecutor.shutdownNow() }
        runCatching { httpClient.dispatcher.executorService.shutdown() }
    }

    /**
     * Dừng phát âm thanh Gemini Live ngay lập tức (khi người lái ra lệnh dừng hoặc đổi ý quan trọng).
     */
    fun stopSpeaking() {
        cancelPendingTurnWatchdog()
        val partialSpoken = synchronized(transcriptBuilder) { transcriptBuilder.toString().trim() }
        if (partialSpoken.isNotBlank()) {
            lastCompletedTranscript = partialSpoken
            lastCompletedTranscriptMs = System.currentTimeMillis()
        }
        audioTurnGen.incrementAndGet()
        audioQueue.clear()
        val trk = activeAudioTrack
        if (trk != null) {
            runCatching { trk.pause() }
            runCatching { trk.flush() }
        }
        if (speakingFlag.compareAndSet(true, false)) {
            abandonAudioFocusSafely()
            onSpeakingChanged(false)
        }
    }

    /**
     * Gửi lượt hỏi thoại tới Gemini Live:
     * 1. Đảm bảo WebSocket đang mở (tự nối lại nếu vừa hết phiên / nghỉ lâu).
     * 2. Đẩy toàn bộ thông số xe mới nhất (OBD2, chuyến đi, thời tiết, OXPRO) ngầm trước khi hỏi.
     * 3. Gửi câu hỏi của người lái để Gemini Live trả lời trực tiếp bằng giọng nói 24kHz.
     * @return true nếu đã gửi thành công lên Gemini Live; false để HeadlessVoiceAssistant tự lùi về REST/Offline.
     */
    fun sendTurnWithCarContext(
        spokenText: String,
        speakerName: String,
        telemetry: TelemetryData?,
        tripStats: TripStats?
    ): Boolean {
        if (!isEnabledAndReadyToUse()) return false
        isStarted = true
        ensurePlaybackThread()
        reconnectIfConfigChanged()

        resetSocketIfTurnInFlight()
        if (!ensureConnectedAndReady(totalBudgetMs = 6_500L)) {
            return false
        }
        val ws = webSocket ?: return false

        // Dọn hàng đợi âm thanh cũ nếu còn sót
        stopSpeaking()
        synchronized(transcriptBuilder) {
            transcriptBuilder.clear()
        }
        synchronized(stateLock) { pendingVerbatimFallback = null }
        isVerbatimTurn = false
        activeUserText = spokenText.trim()
        activeSpeakerName = speakerName.trim().ifBlank { prefs.resolveActiveOwnerName(appContext) }
        receivedAudioInCurrentTurn = false
        toolExecutedInCurrentTurn = false

        // Gộp dữ liệu sống của xe + câu hỏi người lái vào ĐÚNG 1 gói clientContent nguyên tử (tránh lệch nhịp trên 4G)
        val now = System.currentTimeMillis()
        val partsArr = JSONArray()
        if (now - lastContextPushMs >= 5_000L) {
            val liveSnapshot = buildLiveTelemetrySnapshot(
                speaker = activeSpeakerName,
                telemetry = telemetry ?: telemetryProvider(),
                tripStats = tripStats ?: tripStatsProvider()
            )
            partsArr.put(JSONObject().put("text", liveSnapshot))
            lastContextPushMs = now
        }
        partsArr.put(JSONObject().put("text", "[$activeSpeakerName]: $activeUserText"))

        val combinedMsg = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", partsArr)
                }))
                put("turnComplete", true)
            })
        }.toString()

        toolExecutedInCurrentTurn = false
        val thisTurnId = pendingTurnId.incrementAndGet()
        synchronized(stateLock) {
            pendingTurnAwaitingResponse = true
            pendingTurnFallbackFuture?.cancel(false)
            pendingTurnFallbackFuture = runCatching {
                scheduler.schedule({
                    if (pendingTurnAwaitingResponse && pendingTurnId.get() == thisTurnId) {
                        scheduleReconnect(delayMs = 600L, reason = "turn_timeout", forceReconnect = true)
                        triggerTurnFallbackIfPending("timeout")
                    }
                }, TURN_WATCHDOG_MS, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }

        isServerTurnInFlight = true
        val sent = ws.send(combinedMsg)
        if (!sent) {
            isServerTurnInFlight = false
            cancelPendingTurnWatchdog()
            scheduleReconnect(delayMs = 1_000L, reason = "send_failed", forceReconnect = true)
            return false
        }
        return true
    }

    /**
     * Đọc nguyên văn bất kỳ câu nào (lời chào, xác nhận lệnh nhanh, tra cứu web, thử giọng, cảnh báo)
     * qua đúng giọng hội thoại Gemini 4 Live (Aoede) khi xe có mạng.
     * Chạy kết nối/gửi trên luồng scheduler để không bao giờ khựng UI; lỗi/timeout sẽ gọi onFallback().
     */
    fun speakVerbatimViaGemini4Live(text: String, onFallback: () -> Unit): Boolean {
        val cleanText = text.trim()
        if (cleanText.isBlank()) return false
        if ((!prefs.alwaysUseGemini4Live && !prefs.geminiLiveEnabled) || !prefs.ttsPreferOnlineVoice || !isEnabledAndReadyToUse()) {
            return false
        }
        isStarted = true
        ensurePlaybackThread()
        scheduler.execute {
            try {
                reconnectIfConfigChanged()
                resetSocketIfTurnInFlight()
                if (!ensureConnectedAndReady(totalBudgetMs = 9_500L)) {
                    val reason = if (lastCloseCode != 0) "mã $lastCloseCode ${lastCloseReason.take(48)}" else "hết thời gian chờ kết nối"
                    lastDiagnosticStatus = "⚠️ Rớt về Google TTS ($reason)"
                    onFallback()
                    return@execute
                }
                val ws = webSocket
                if (ws == null) {
                    lastDiagnosticStatus = "⚠️ Rớt về Google TTS (socket null)"
                    onFallback()
                    return@execute
                }
                stopSpeaking()
                synchronized(transcriptBuilder) { transcriptBuilder.clear() }
                isVerbatimTurn = true
                activeUserText = ""
                receivedAudioInCurrentTurn = false
                toolExecutedInCurrentTurn = false

                val styleDesc = resolveStyleInstruction(prefs.gemini4LiveStyle)
                val prompt = "Hãy đọc nguyên văn câu sau bằng đúng 1 giọng nữ tiếng Việt cố định ($styleDesc), giữ đều chất giọng từ đầu đến cuối, tuyệt đối không đổi giọng nam hay thêm bớt lời bình:\n\"$cleanText\""
                val msg = JSONObject().apply {
                    put("clientContent", JSONObject().apply {
                        put("turns", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                        }))
                        put("turnComplete", true)
                    })
                }.toString()

                val thisTurnId = pendingTurnId.incrementAndGet()
                synchronized(stateLock) {
                    pendingVerbatimFallback = onFallback
                    pendingTurnAwaitingResponse = true
                    pendingTurnFallbackFuture?.cancel(false)
                    pendingTurnFallbackFuture = runCatching {
                        scheduler.schedule({
                            if (pendingTurnAwaitingResponse && pendingTurnId.get() == thisTurnId) {
                                lastDiagnosticStatus = "⚠️ Rớt về Google TTS (quá hạn chờ âm thanh Live)"
                                scheduleReconnect(delayMs = 600L, reason = "verbatim_timeout", forceReconnect = true)
                                triggerTurnFallbackIfPending("verbatim_timeout")
                            }
                        }, TURN_WATCHDOG_MS, TimeUnit.MILLISECONDS)
                    }.getOrNull()
                }
                isServerTurnInFlight = true
                val sent = ws.send(msg)
                if (!sent) {
                    isServerTurnInFlight = false
                    lastDiagnosticStatus = "⚠️ Rớt về Google TTS (gửi gói Live thất bại)"
                    triggerTurnFallbackIfPending("verbatim_send_failed")
                }
            } catch (t: Throwable) {
                lastDiagnosticStatus = "⚠️ Rớt về Google TTS (${t.message?.take(48) ?: "lỗi ngoại lệ"})"
                onFallback()
            }
        }
        return true
    }

    private fun ensureConnectedAndReady(totalBudgetMs: Long): Boolean {
        if (isSetupComplete && webSocket != null) return true
        val deadline = System.currentTimeMillis() + totalBudgetMs
        val maxAttempts = (LIVE_MODELS.size * prefs.getGeminiApiKeyList().size.coerceAtLeast(1)).coerceIn(2, 6)
        var attempt = 0
        while (attempt < maxAttempts && System.currentTimeMillis() < deadline) {
            if (isSetupComplete && webSocket != null) return true
            val latch = synchronized(stateLock) {
                if (isSetupComplete && webSocket != null) return true
                if (!isConnecting) {
                    connectInternal(forceFresh = (attempt > 0))
                }
                setupLatch
            }
            if (latch == null) {
                if (isSetupComplete && webSocket != null) return true
                runCatching { Thread.sleep(150L) }
                attempt++
                continue
            }
            val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(200L)
            runCatching { latch.await(remain.coerceAtMost(3_600L), TimeUnit.MILLISECONDS) }
            if (isSetupComplete && webSocket != null) return true
            attempt++
            runCatching { Thread.sleep(120L) }
        }
        return isSetupComplete && webSocket != null
    }

    private fun connectInternal(forceFresh: Boolean) {
        val keys = prefs.getGeminiApiKeyList()
        val apiKey = if (keys.isNotEmpty()) keys[apiKeyIndex.coerceIn(0, keys.lastIndex)] else prefs.geminiApiKey.trim()
        if (!isStarted || !isLiveRequested() || apiKey.length < 20) return
        if (!OnlineQuickLookupEngine.isOnline(appContext)) {
            lastDiagnosticStatus = "📴 Không có mạng — đang dùng giọng dự phòng"
            scheduleReconnect(delayMs = 8_000L, reason = "offline")
            return
        }

        synchronized(stateLock) {
            if (isConnecting) return
            cancelPendingReconnect()
            isConnecting = true
            isSetupComplete = false
            setupLatch = CountDownLatch(1)
            runCatching { webSocket?.cancel() }
            webSocket = null
        }

        val url = "$WS_ENDPOINT_BASE?key=$apiKey"
        val req = Request.Builder().url(url).build()
        val models = orderedLiveModels()
        val chosenModel = models[modelIndex.coerceIn(0, models.lastIndex)]
        val chosenVoice = prefs.geminiLiveVoiceName.trim().ifBlank { "Aoede" }
        activeConnectedModel = chosenModel
        activeConnectedVoice = chosenVoice
        activeConnectedStyle = prefs.gemini4LiveStyle.trim()
        lastDiagnosticStatus = "🔄 Đang nối ${chosenModel.removePrefix("models/")} ($chosenVoice • Key #${apiKeyIndex + 1})..."
        val nowMs = System.currentTimeMillis()
        if (resumptionHandle != null && nowMs - resumptionHandleSavedMs > RESUMPTION_HANDLE_MAX_AGE_MS) {
            resumptionHandle = null
        }
        val handleToUse = if (forceFresh) null else resumptionHandle
        val mySocketId = socketSeq.incrementAndGet()

        webSocket = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (socketSeq.get() != mySocketId) {
                    runCatching { ws.close(1000, "Superseded") }
                    return
                }
                val setupJson = buildSetupMessage(chosenModel, handleToUse)
                ws.send(setupJson)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (socketSeq.get() != mySocketId) return
                handleServerMessage(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (socketSeq.get() != mySocketId) return
                handleServerMessage(bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                if (socketSeq.get() != mySocketId) {
                    runCatching { ws.close(1000, null) }
                    return
                }
                if (code != 1000) {
                    lastCloseCode = code
                    lastCloseReason = reason
                }
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (socketSeq.get() != mySocketId) return
                val effCode = if (code == 1000 && lastCloseCode != 0 && !isSetupComplete) lastCloseCode else code
                val effReason = if (reason.isBlank() && lastCloseReason.isNotBlank()) lastCloseReason else reason
                handleSocketClosed(effCode, effReason)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (socketSeq.get() != mySocketId) return
                handleSocketClosed(-1, t.message.orEmpty())
            }
        })
    }

    private fun handleSocketClosed(code: Int, reason: String) {
        val models = orderedLiveModels()
        var rotatedFallback = false
        synchronized(stateLock) {
            isConnecting = false
            isSetupComplete = false
            isServerTurnInFlight = false
            webSocket = null
            lastCloseCode = code
            lastCloseReason = reason
            if (code != 1000) {
                lastDiagnosticStatus = "⚠️ Ngắt ${activeConnectedModel.removePrefix("models/")} (mã $code: ${reason.take(40)})"
            }
            // Chống nhảy giọng: lỗi rớt mạng 4G tạm thời (code == -1) giữ nguyên đúng model đang dùng,
            // chỉ xoay sang model khác khi bị từ chối rõ ràng (1007/1008) hoặc lỗi 1011 lặp 2 lần liên tiếp!
            val shouldRotateModel = if (code == 1007 || code == 1008) {
                true
            } else if (code == 1011) {
                consecutive1011Count++
                consecutive1011Count >= 2
            } else {
                false
            }
            if (shouldRotateModel) {
                consecutive1011Count = 0
                if (modelIndex < models.lastIndex) {
                    modelIndex++
                    resumptionHandle = null
                    rotatedFallback = true
                } else {
                    val keys = prefs.getGeminiApiKeyList()
                    if (keys.size > 1 && apiKeyIndex < keys.lastIndex) {
                        apiKeyIndex++
                        modelIndex = 0
                        resumptionHandle = null
                        rotatedFallback = true
                    }
                }
            }
            if (code == 1007 || code == 1008) {
                resumptionHandle = null
            }
            setupLatch?.countDown()
        }
        // Nếu rớt kết nối/1011 giữa lượt khi chưa nhận được âm thanh nào -> tự lùi ngay về REST/Offline, không để im bặt!
        triggerTurnFallbackIfPending("closed_$code")
        if (rotatedFallback) {
            scheduleReconnect(delayMs = 350L, reason = "model_fallback_$code")
            return
        }
        if (isStarted && isLiveRequested()) {
            val backoffMs = when (reconnectAttempt) {
                0 -> 1_200L
                1 -> 2_500L
                2 -> 5_000L
                3 -> 10_000L
                else -> 18_000L
            }
            reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(5)
            scheduleReconnect(delayMs = backoffMs, reason = "closed_$code")
        }
    }

    private fun scheduleReconnect(delayMs: Long, reason: String, forceReconnect: Boolean = false) {
        if (!isStarted || !isLiveRequested()) return
        synchronized(stateLock) {
            reconnectFuture?.cancel(false)
            reconnectFuture = runCatching {
                scheduler.schedule({
                    if (!isStarted || !isLiveRequested() || isConnecting) return@schedule
                    if (forceReconnect) {
                        if (speakingFlag.get()) {
                            scheduleReconnect(delayMs = 1_500L, reason = "${reason}_wait_speech", forceReconnect = true)
                        } else {
                            connectInternal(forceFresh = false)
                        }
                    } else if (!isSetupComplete) {
                        connectInternal(forceFresh = false)
                    }
                }, delayMs, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    private fun cancelPendingReconnect() {
        synchronized(stateLock) {
            reconnectFuture?.cancel(false)
            reconnectFuture = null
        }
    }

    private fun handleServerMessage(rawJson: String) {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return

        // 1. Setup hoàn tất -> sẵn sàng nhận câu hỏi
        if (root.has("setupComplete")) {
            synchronized(stateLock) {
                isConnecting = false
                isSetupComplete = true
                reconnectAttempt = 0
                consecutive1011Count = 0
                lastCloseCode = 0
                lastCloseReason = ""
                lastContextPushMs = System.currentTimeMillis()
                lastDiagnosticStatus = "🟢 Đang chạy: ${activeConnectedModel.removePrefix("models/")} ($activeConnectedVoice • Key #${apiKeyIndex + 1})"
                setupLatch?.countDown()
            }
            return
        }

        // 2. Lưu token nối lại phiên (Session Resumption) để tự reconnect mượt khi hết thời gian
        root.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val newHandle = upd.optString("newHandle").trim()
            if (newHandle.isNotBlank()) {
                resumptionHandle = newHandle
                resumptionHandleSavedMs = System.currentTimeMillis()
            }
        }

        // 3. Máy chủ báo sắp hết thời gian phiên (goAway) -> chủ động nối lại phiên sớm ngay sau khi nói xong
        if (root.has("goAway")) {
            val delayMs = if (speakingFlag.get()) 3_000L else 600L
            scheduleReconnect(delayMs = delayMs, reason = "goAway", forceReconnect = true)
        }

        // 3.5. Gemini Live gọi công cụ điều khiển chức năng trên đầu OXPRO / HUD (Function Calling)
        root.optJSONObject("toolCall")?.let { tc ->
            markTurnResponseReceived()
            handleToolCallMessage(tc)
            return
        }
        if (root.has("toolCallCancellation")) {
            return
        }

        // 4. Nội dung phản hồi từ Gemini Live (âm thanh 24kHz PCM + phụ đề tiếng Việt)
        val serverContent = root.optJSONObject("serverContent") ?: return

        if (serverContent.optBoolean("interrupted", false)) {
            isServerTurnInFlight = false
            stopSpeaking()
            return
        }

        // Phụ đề tiếng Việt trực tiếp (outputTranscription)
        serverContent.optJSONObject("outputTranscription")?.optString("text")?.let { delta ->
            if (delta.isNotEmpty()) {
                markTurnResponseReceived()
                val fullNow = synchronized(transcriptBuilder) {
                    transcriptBuilder.append(delta)
                    transcriptBuilder.toString().trim()
                }
                // Khi đọc nguyên văn từ Não riêng (isVerbatimTurn == true), HUD đã hiển thị sẵn câu đó -> không gửi lại để tránh lặp hoặc đơ chữ
                if (fullNow.isNotBlank() && !isVerbatimTurn) {
                    val dur = (fullNow.length * 95L + 5_000L).coerceIn(9_000L, 55_000L)
                    onTranscriptUpdate("Trợ lý Fadil", fullNow, dur)
                }
            }
        }

        // Luồng âm thanh PCM 24kHz
        val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inlineData = part.optJSONObject("inlineData") ?: continue
                val mime = inlineData.optString("mimeType").lowercase(Locale.ROOT)
                val b64 = inlineData.optString("data")
                if (mime.startsWith("audio/pcm") && b64.isNotBlank()) {
                    val pcmBytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                    if (pcmBytes != null && pcmBytes.isNotEmpty()) {
                        markTurnResponseReceived()
                        enqueueAudioChunk(pcmBytes)
                    }
                }
            }
        }

        // Kết thúc lượt trả lời
        if (serverContent.optBoolean("turnComplete", false)) {
            isServerTurnInFlight = false
            markTurnResponseReceived()
            audioQueue.offer(POISON_PILL)
            val wasVerbatim = isVerbatimTurn
            isVerbatimTurn = false
            val finalTranscript = synchronized(transcriptBuilder) { transcriptBuilder.toString().trim() }
            if (finalTranscript.isNotBlank()) {
                lastCompletedTranscript = finalTranscript
                lastCompletedTranscriptMs = System.currentTimeMillis()
                if (!wasVerbatim) {
                    // Nếu toolCall đã thực thi lệnh ở lượt này rồi -> CHỈ làm sạch chữ hiển thị, tuyệt đối KHÔNG chạy lại lệnh lần 2!
                    val alreadyRanTool = toolExecutedInCurrentTurn
                    toolExecutedInCurrentTurn = false
                    val (cleanText, _) = LocalVoiceCommandRouter.processGeminiResponseAndExecute(
                        appContext,
                        finalTranscript,
                        activeSpeakerName,
                        skipActionExecution = alreadyRanTool
                    )
                    val spk = activeSpeakerName.ifBlank { prefs.resolveActiveOwnerName(appContext) }
                    val finalSpoken = cleanText.ifBlank { finalTranscript }
                    onTurnCompleted(activeUserText, finalSpoken, spk)
                    if (!receivedAudioInCurrentTurn && finalSpoken.isNotBlank()) {
                        onSpeakTextFallback(finalSpoken)
                    }
                } else {
                    toolExecutedInCurrentTurn = false
                }
            }
            receivedAudioInCurrentTurn = false
        }
    }

    private fun enqueueAudioChunk(pcmBytes: ByteArray) {
        receivedAudioInCurrentTurn = true
        ensurePlaybackThread()
        if (audioQueue.remainingCapacity() == 0) {
            audioQueue.poll()
        }
        audioQueue.offer(pcmBytes)
    }

    private fun ensurePlaybackThread() {
        val existing = playbackThread
        if (existing != null && existing.isAlive) return
        playbackThread = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
            var currentTrack: AudioTrack? = null
            var lastDuckMode: Boolean? = null
            val vizShorts = ShortArray(512)
            val prebufferChunks = ArrayList<ByteArray>(8)
            var prebufferBytes = 0
            var prebufferStartMs = 0L
            var prebufferTurnGen = -1

            fun feedVisualizer(pcm: ByteArray) {
                val sampleCount = (pcm.size / 2).coerceAtMost(vizShorts.size)
                if (sampleCount <= 0) return
                var sumSq = 0.0
                for (i in 0 until sampleCount) {
                    val lo = pcm[i * 2].toInt() and 0xFF
                    val hi = pcm[i * 2 + 1].toInt() shl 8
                    val s = (hi or lo).toShort()
                    vizShorts[i] = s
                    val d = s.toDouble()
                    sumSq += d * d
                }
                val rms = sqrt(sumSq / sampleCount).toFloat()
                onVisualizerPcm(vizShorts, sampleCount, rms)
            }

            fun flushPrebufferAndPlay(track: AudioTrack, expectedGen: Int) {
                if (prebufferChunks.isEmpty()) return
                if (expectedGen != audioTurnGen.get()) {
                    prebufferChunks.clear()
                    prebufferBytes = 0
                    return
                }
                if (speakingFlag.compareAndSet(false, true)) {
                    requestAudioFocusForLive()
                    onSpeakingChanged(true)
                }
                // Ghi dữ liệu đệm vào AudioTrack TRƯỚC rồi mới play() để triệt tiêu giật tiếng đầu câu
                for (buf in prebufferChunks) {
                    if (expectedGen != audioTurnGen.get()) break
                    track.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)
                    feedVisualizer(buf)
                }
                prebufferChunks.clear()
                prebufferBytes = 0
                if (expectedGen == audioTurnGen.get() && track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    runCatching { track.play() }
                }
            }

            try {
                while (!Thread.currentThread().isInterrupted) {
                    val waitMs = if (prebufferChunks.isNotEmpty()) 40L else 60_000L
                    val chunk = if (prebufferChunks.isNotEmpty()) {
                        audioQueue.poll(waitMs, TimeUnit.MILLISECONDS)
                    } else {
                        audioQueue.take()
                    }

                    // Nếu đang gom đệm quá 220ms mà chưa đủ 200ms audio -> phát luôn để không bị trễ
                    if (chunk == null) {
                        if (prebufferChunks.isNotEmpty() &&
                            System.currentTimeMillis() - prebufferStartMs >= 220L
                        ) {
                            currentTrack?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }?.let { trk ->
                                flushPrebufferAndPlay(trk, prebufferTurnGen)
                            }
                        }
                        continue
                    }

                    if (chunk === POISON_PILL) {
                        // Câu cực ngắn chưa đủ ngưỡng đệm -> xả nốt trước khi kết thúc
                        if (prebufferChunks.isNotEmpty()) {
                            currentTrack?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }?.let { trk ->
                                flushPrebufferAndPlay(trk, prebufferTurnGen)
                            }
                        }
                        val genBeforeDrain = audioTurnGen.get()
                        // Chờ AudioTrack xả mượt hết bộ đệm 512ms (~560ms), thoát ngay trong ≤40ms nếu có câu mới hoặc barge-in
                        var slept = 0L
                        while (slept < 560L && audioQueue.isEmpty() && audioTurnGen.get() == genBeforeDrain) {
                            runCatching { Thread.sleep(40L) }
                            slept += 40L
                        }
                        if (audioQueue.isEmpty() && audioTurnGen.get() == genBeforeDrain && speakingFlag.compareAndSet(true, false)) {
                            runCatching { currentTrack?.pause() }
                            abandonAudioFocusSafely()
                            onSpeakingChanged(false)
                        }
                        continue
                    }

                    val turnGenAtStart = audioTurnGen.get()
                    if (prebufferChunks.isNotEmpty() && prebufferTurnGen != turnGenAtStart) {
                        prebufferChunks.clear()
                        prebufferBytes = 0
                    }

                    val wantDuck = prefs.ttsDuckMusicEnabled && prefs.ttsDuckMusicPercent < 100
                    if (currentTrack == null || lastDuckMode != wantDuck) {
                        runCatching { currentTrack?.stop() }
                        runCatching { currentTrack?.release() }
                        currentTrack = createOxproAudioTrack(wantDuck)
                        activeAudioTrack = currentTrack
                        lastDuckMode = wantDuck
                    }
                    val track = currentTrack ?: continue
                    if (track.state != AudioTrack.STATE_INITIALIZED) continue
                    if (turnGenAtStart != audioTurnGen.get()) continue

                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        if (prebufferChunks.isEmpty()) {
                            prebufferStartMs = System.currentTimeMillis()
                            prebufferTurnGen = turnGenAtStart
                        }
                        prebufferChunks.add(chunk)
                        prebufferBytes += chunk.size
                        if (prebufferBytes >= PREBUFFER_TARGET_BYTES ||
                            System.currentTimeMillis() - prebufferStartMs >= 220L
                        ) {
                            flushPrebufferAndPlay(track, turnGenAtStart)
                        }
                        continue
                    }

                    if (speakingFlag.compareAndSet(false, true)) {
                        requestAudioFocusForLive()
                        onSpeakingChanged(true)
                    }
                    track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                    feedVisualizer(chunk)
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {
            } finally {
                runCatching { currentTrack?.stop() }
                runCatching { currentTrack?.release() }
                activeAudioTrack = null
                if (speakingFlag.compareAndSet(true, false)) {
                    abandonAudioFocusSafely()
                    onSpeakingChanged(false)
                }
            }
        }, "GeminiLiveAudioOut").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Khởi tạo AudioTrack 24kHz chuẩn định tuyến đầu Android ô tô OXPRO X360:
     * - KHÔNG BAO GIỜ dùng USAGE_ALARM (bị MCU FYT khóa tiếng).
     * - Khi bật hạ nhỏ nhạc (0-99%) dùng USAGE_ASSISTANCE_NAVIGATION_GUIDANCE (Navi Mix).
     * - Khi tắt hạ nhạc hoặc 100% dùng USAGE_MEDIA.
     */
    private fun createOxproAudioTrack(duckMusic: Boolean): AudioTrack? {
        return runCatching {
            // Chọn kênh âm thanh tối ưu trên OXPRO X360:
            // - Khi nhạc ẩn nội bộ đang chạy hoặc tắt hạ nhạc -> USAGE_MEDIA
            // - Khi MCU đang ở nguồn BT/Radio hoặc bật hạ nhạc -> USAGE_ASSISTANCE_NAVIGATION_GUIDANCE (Navi Mix luôn mở loa)
            val internalPlaying = FrozenZingHiddenPlayer.isActiveOrPlaying() || HiddenMusicPlayer.isActiveOrPlaying()
            val mcuMediaActive = com.fadil.obdhud.obd.FytSyuCanbusBridge.isMcuMediaSourceActive()
            val usage = when {
                internalPlaying -> AudioAttributes.USAGE_MEDIA
                mcuMediaActive || duckMusic -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
                else -> AudioAttributes.USAGE_MEDIA
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val sysMinBuf = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4_096)
            // 24kHz * 2 byte/sample = 48.000 byte/giây -> >= 24.576 byte (~512ms) chống giật tiếng khi 4G chập chờn
            val minBuf = maxOf(sysMinBuf * 4, 24_576).let { if (it % 2 == 0) it else it + 1 }
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()
    }

    private fun requestAudioFocusForLive() {
        val am = audioManager ?: return
        val wantDuck = prefs.ttsDuckMusicEnabled && prefs.ttsDuckMusicPercent < 100
        if (!wantDuck) return
        val duckFactor = (prefs.ttsDuckMusicPercent.coerceIn(0, 100) / 100f)
        val internalPlaying = FrozenZingHiddenPlayer.isActiveOrPlaying() || HiddenMusicPlayer.isActiveOrPlaying()
        if (internalPlaying) {
            FrozenZingHiddenPlayer.setTtsDuckVolume(duckFactor)
            HiddenMusicPlayer.setTtsDuckVolume(duckFactor)
            return
        }
        val musicPlayingNow = runCatching { am.isMusicActive }.getOrDefault(false)
        if (!musicPlayingNow) return
        val gainType = if (prefs.ttsDuckMusicPercent <= 0) {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        } else {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(gainType)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .build()
        activeFocusReq = req
        runCatching { am.requestAudioFocus(req) }
    }

    private fun abandonAudioFocusSafely() {
        FrozenZingHiddenPlayer.setTtsDuckVolume(null)
        HiddenMusicPlayer.setTtsDuckVolume(null)
        val req = activeFocusReq ?: return
        activeFocusReq = null
        runCatching { audioManager?.abandonAudioFocusRequest(req) }
    }

    private fun handleToolCallMessage(toolCallObj: JSONObject) {
        val calls = toolCallObj.optJSONArray("functionCalls") ?: return
        if (calls.length() == 0) return
        val speakerSnap = activeSpeakerName.ifBlank { prefs.resolveActiveOwnerName(appContext) }
        val wsSnap = webSocket
        toolExecutor.execute {
            val responsesArr = JSONArray()
            val summaryLines = mutableListOf<String>()
            for (i in 0 until calls.length()) {
                val fc = calls.optJSONObject(i) ?: continue
                val callId = fc.optString("id", "").trim()
                val fnName = fc.optString("name", "").trim()
                val fnArgs = fc.optJSONObject("args")
                if (fnName.isBlank()) continue

                val execRes = LocalVoiceCommandRouter.executeLiveToolCall(
                    context = appContext,
                    toolName = fnName,
                    args = fnArgs,
                    speakerName = speakerSnap
                )
                if (execRes.ok) toolExecutedInCurrentTurn = true
                summaryLines.add(execRes.summary)

                val respItem = JSONObject().apply {
                    if (callId.isNotBlank()) put("id", callId)
                    put("name", fnName)
                    put("response", JSONObject().apply {
                        put("ok", execRes.ok)
                        put("result", execRes.summary)
                    })
                }
                responsesArr.put(respItem)
            }

            if (summaryLines.isNotEmpty()) {
                onTranscriptUpdate(
                    "Trợ lý Fadil",
                    summaryLines.joinToString(" • "),
                    6_000L
                )
            }

            if (responsesArr.length() > 0) {
                val replyPayload = JSONObject().put(
                    "toolResponse",
                    JSONObject().put("functionResponses", responsesArr)
                ).toString()
                val activeWs = webSocket ?: wsSnap
                runCatching { activeWs?.send(replyPayload) }
            }
        }
    }

    private fun buildCarToolsJson(): JSONArray {
        fun prop(type: String, desc: String, enumValues: List<String>? = null): JSONObject {
            return JSONObject().apply {
                put("type", type)
                put("description", desc)
                if (!enumValues.isNullOrEmpty()) {
                    put("enum", JSONArray(enumValues))
                }
            }
        }

        fun fnDecl(
            name: String,
            desc: String,
            props: Map<String, JSONObject>,
            required: List<String> = emptyList()
        ): JSONObject {
            val propsObj = JSONObject()
            props.forEach { (k, v) -> propsObj.put(k, v) }
            val params = JSONObject().apply {
                put("type", "OBJECT")
                put("properties", propsObj)
                if (required.isNotEmpty()) {
                    put("required", JSONArray(required))
                }
            }
            return JSONObject().apply {
                put("name", name)
                put("description", desc)
                put("parameters", params)
            }
        }

        val decls = JSONArray().apply {
            put(fnDecl(
                name = "navigate_to",
                desc = "Mở dẫn đường bằng Vietmap Live (mặc định) hoặc Google Maps tới địa điểm, địa chỉ, hoặc tìm nơi gần nhất (cây xăng, quán ăn, gara...).",
                props = mapOf(
                    "destination" to prop("STRING", "Tên địa điểm, địa chỉ hoặc loại nơi cần tìm gần đây. Để trống nếu chỉ cần mở bản đồ."),
                    "app" to prop("STRING", "Ứng dụng bản đồ ưu tiên.", listOf("vietmap", "google_maps"))
                )
            ))
            put(fnDecl(
                name = "play_media",
                desc = "Mở phát bài hát, thể loại nhạc hoặc video trên Zing MP3, YouTube hoặc Spotify trên đầu OXPRO X360.",
                props = mapOf(
                    "query" to prop("STRING", "Tên bài hát, ca sĩ, thể loại nhạc hoặc từ khóa video cần phát."),
                    "app" to prop("STRING", "Ứng dụng ưu tiên phát nhạc/video.", listOf("zing", "youtube", "spotify"))
                ),
                required = listOf("query")
            ))
            put(fnDecl(
                name = "control_media",
                desc = "Điều khiển nhạc đang phát (chuyển bài, lùi bài, tạm dừng, phát tiếp) hoặc tăng/giảm âm lượng loa xe.",
                props = mapOf(
                    "action" to prop("STRING", "Hành động điều khiển media/âm lượng.", listOf("NEXT", "PREV", "PAUSE", "PLAY", "VOL_UP", "VOL_DOWN"))
                ),
                required = listOf("action")
            ))
            put(fnDecl(
                name = "control_hud_and_led",
                desc = "Bật/tắt đèn viền LED màn hình hoặc đổi chế độ giao diện khoang lái HUD (CHILL êm ái, MOUNTAIN leo đèo thể thao, NIGHT ban đêm dịu mắt).",
                props = mapOf(
                    "led" to prop("STRING", "Bật hoặc tắt đèn viền LED màn hình.", listOf("ON", "OFF")),
                    "mood" to prop("STRING", "Chế độ khoang lái HUD.", listOf("CHILL", "MOUNTAIN", "NIGHT"))
                )
            ))
            put(fnDecl(
                name = "control_head_unit",
                desc = "Điều khiển hệ thống màn hình Android OXPRO X360: về màn hình chính, quay lại, đa nhiệm, chia đôi màn hình, thông báo, chụp màn hình, dọn RAM, tắt màn hình, tăng/giảm độ sáng, đóng app.",
                props = mapOf(
                    "action" to prop("STRING", "Hành động trên màn hình OXPRO.", listOf("HOME", "BACK", "RECENTS", "SPLIT", "NOTIF", "SCREENSHOT", "CLEAN_RAM", "SCREEN_OFF", "BRIGHTNESS_UP", "BRIGHTNESS_DOWN", "CLOSE_CURRENT", "CLOSE_APP")),
                    "app_name" to prop("STRING", "Tên ứng dụng cần đóng (chỉ dùng khi action là CLOSE_APP).")
                ),
                required = listOf("action")
            ))
            put(fnDecl(
                name = "open_app",
                desc = "Mở bất kỳ ứng dụng nào đã cài trên màn hình Android OXPRO X360 theo tên (ví dụ: Zalo, Cam 360, Cài đặt, VTVgo, Facebook...).",
                props = mapOf(
                    "app_name" to prop("STRING", "Tên ứng dụng cần mở.")
                ),
                required = listOf("app_name")
            ))
            put(fnDecl(
                name = "save_memory_or_note",
                desc = "Lưu ghi chú, lời dặn, sở thích hoặc thông tin cá nhân của người lái vào trí nhớ trợ lý xe.",
                props = mapOf(
                    "kind" to prop("STRING", "Loại thông tin cần lưu.", listOf("NOTE", "LIKE", "MEMORY")),
                    "content" to prop("STRING", "Nội dung ngắn gọn cần lưu.")
                ),
                required = listOf("kind", "content")
            ))
        }
        return JSONArray().put(JSONObject().put("functionDeclarations", decls))
    }

    private fun buildSetupMessage(modelName: String, resumeHandle: String?): String {
        val systemText = buildFullSystemInstruction(
            telemetry = telemetryProvider(),
            tripStats = tripStatsProvider()
        )
        val setup = JSONObject().apply {
            put("model", modelName)
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put("speechConfig", JSONObject().apply {
                    put("voiceConfig", JSONObject().apply {
                        put("prebuiltVoiceConfig", JSONObject().apply {
                            put("voiceName", prefs.geminiLiveVoiceName.trim().ifBlank { "Aoede" })
                        })
                    })
                })
            })
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemText)))
            })
            put("outputAudioTranscription", JSONObject())
            put("tools", buildCarToolsJson())
            if (!resumeHandle.isNullOrBlank()) {
                put("sessionResumption", JSONObject().put("handle", resumeHandle))
            } else {
                put("sessionResumption", JSONObject())
            }
        }
        return JSONObject().put("setup", setup).toString()
    }

    /**
     * Xây dựng hồ sơ đầy đủ của xe + chủ xe + toàn bộ dữ liệu OBD2/chuyến đi/nhiên liệu/OXPRO/thời tiết/trí nhớ
     * để Gemini Live nắm trọn bối cảnh ngay khi kết nối.
     */
    private fun buildFullSystemInstruction(
        telemetry: TelemetryData?,
        tripStats: TripStats?
    ): String {
        val owner = prefs.resolveActiveOwnerName(appContext)
        val selfPronoun = PrefsManager.selfPronounFor(owner)
        val mem = CompanionMemoryStore(appContext)
        val likes = mem.getUserLikes().takeLast(6)
        val notes = mem.getQuickNotes().takeLast(5)
        val dest = mem.getRecentDestination()

        val recentTrips = runCatching {
            TripHistoryRepository(appContext).loadAll().take(3)
        }.getOrDefault(emptyList())
        val recentFuel = runCatching {
            FuelLedgerRepository(appContext).loadAll().take(3)
        }.getOrDefault(emptyList())

        return buildString {
            append("Bạn là Fadil — người bạn đồng hành bằng giọng nói tiếng Việt trên chiếc VinFast Fadil 2019 bản Nâng cao (Plus, màu đỏ, động cơ 1.4L LV7/B14XE, hộp số vô cấp Jatco CVT7 JF015E, màn hình Android OXPRO X360). ")
            append("Bạn xưng '$selfPronoun', gọi chủ xe là '$owner' (hoặc đúng tên trong ngoặc [Tên]: của người đang hỏi). ")
            val styleDesc = resolveStyleInstruction(prefs.gemini4LiveStyle)
            append("Hãy nói bằng $styleDesc; LUÔN giữ cố định 1 giọng nữ tiếng Việt duy nhất xuyên suốt toàn bộ cuộc trò chuyện, tuyệt đối không đổi giọng nam hay đổi tông giữa chừng; KHÔNG dùng văn phong tổng đài cứng nhắc, KHÔNG dùng 'quý khách'. ")
            append("Khi lái xe hãy trả lời ngắn gọn, súc tích 1 đến 3 câu đi thẳng vào ý chính, dễ nghe trên loa ô tô. ")
            if (prefs.simpleBeginnerModeEnabled) append("Chủ xe không rành kỹ thuật ô tô: hãy giải thích bằng tiếng Việt đời thường cực dễ hiểu, tránh thuật ngữ như ECT, OBD2, STFT, LTFT, MAP hay Mode 03 trừ khi được hỏi kỹ; khi có cảnh báo/sự cố luôn nói theo 3 bước: có đi tiếp được không, 1 việc cần làm ngay, và gợi ý tìm gara hoặc cây xăng. ")
            append("Bạn sẽ liên tục nhận được bản tin [DỮ LIỆU XE CẬP NHẬT] ngay trước mỗi câu hỏi — hãy ghi nhớ ngầm toàn bộ thông số đó để trả lời cực kỳ chính xác khi chủ xe hỏi về tình trạng xe, xăng, nước mát, ắc quy, hành trình, chi phí hay thời tiết; KHÔNG đọc lại bản tin dữ liệu nếu chủ xe không hỏi. ")
            append("Bạn có sẵn các công cụ điều khiển trực tiếp màn hình OXPRO & HUD (dẫn đường Vietmap/Google Maps, phát nhạc/YouTube, chỉnh âm lượng/độ sáng, chia đôi màn hình, bật tắt LED, đổi chế độ lái, mở ứng dụng, lưu ghi chú). Khi chủ xe yêu cầu hoặc nói bóng gió muốn thực hiện các việc đó, hãy GỌI NGAY công cụ tương ứng rồi xác nhận ngắn gọn sau khi có kết quả. Lưu ý: nếu chủ xe nhờ chỉnh phần cứng cơ/điện của xe Fadil 2019 như điều hòa, lên xuống kính, gạt mưa, đèn pha hay chốt cửa thì hãy báo thật thà ngắn gọn là đầu Android không điều khiển được phần cứng đó. ")
            if (!dest.isNullOrBlank()) append("Điểm đến gần đây: $dest. ")
            if (likes.isNotEmpty()) append("Sở thích của chủ xe: ${likes.joinToString(", ")}. ")
            if (notes.isNotEmpty()) append("Lời dặn đang lưu: ${notes.joinToString("; ")}. ")
            if (recentTrips.isNotEmpty()) {
                val tripTxt = recentTrips.joinToString("; ") { t ->
                    "${t.dateLabel}: ${String.format(Locale.US, "%.1f", t.distanceKm)}km, ${String.format(Locale.US, "%.1f", t.fuelLiters)}L, Eco ${t.ecoScore}"
                }
                append("Lịch sử 3 chuyến đi gần nhất: $tripTxt. ")
            }
            if (recentFuel.isNotEmpty()) {
                val fuelTxt = recentFuel.joinToString("; ") { f ->
                    "${String.format(Locale.US, "%.1f", f.liters)}L (${f.totalVnd / 1000}k, ODO ${String.format(Locale.US, "%.0f", f.odoKm)}km)"
                }
                append("Lịch sử đổ xăng gần nhất: $fuelTxt. ")
            }
            OfflineVietnameseBrain.getRecentHealthSummaryForLlm()?.let { symptom ->
                append("Cảnh báo sức khỏe xe gần nhất: $symptom. ")
            }
            append(buildLiveTelemetrySnapshot(owner, telemetry, tripStats))
        }
    }

    /**
     * Bản chụp toàn bộ thông số sống của xe tại thời điểm hiện tại để đẩy lên Gemini Live trước khi trả lời.
     */
    private fun buildLiveTelemetrySnapshot(
        speaker: String,
        telemetry: TelemetryData?,
        tripStats: TripStats?
    ): String {
        val cal = Calendar.getInstance()
        val timeStr = String.format(Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
        val parts = mutableListOf<String>()
        parts.add("Giờ hiện tại: $timeStr")
        parts.add("Người đang nói: $speaker")

        if (telemetry != null) {
            telemetry.speedKmh?.let { parts.add("Tốc độ: $it km/h") }
            telemetry.rpm?.let { parts.add("Vòng tua: $it rpm") }
            telemetry.coolantTempC?.let { parts.add("Nước làm mát: $it°C") }
            telemetry.voltageV?.takeIf { it > 4.0 }?.let { parts.add("Ắc quy: ${String.format(Locale.US, "%.2f", it)}V") }
            telemetry.crankingMinVoltV?.let { parts.add("Điện áp đề máy thấp nhất: ${String.format(Locale.US, "%.2f", it)}V") }
            telemetry.fuelLevelPct?.let { parts.add("Mức xăng: $it%") }
            telemetry.engineLoadPct?.let { parts.add("Tải động cơ: ${String.format(Locale.US, "%.0f", it)}%") }
            telemetry.throttlePct?.let { parts.add("Bướm ga: ${String.format(Locale.US, "%.0f", it)}%") }
            telemetry.intakeTempC?.let { parts.add("Nhiệt khí nạp: $it°C") }
            telemetry.mapKpa?.let { parts.add("Áp suất cổ hút MAP: $it kPa") }
            telemetry.stftPct?.let { parts.add("STFT: ${String.format(Locale.US, "%.1f", it)}%") }
            telemetry.ltftPct?.let { parts.add("LTFT: ${String.format(Locale.US, "%.1f", it)}%") }
            telemetry.ambientTempC?.let { parts.add("Nhiệt độ ngoài trời (OBD): $it°C") }
            if (telemetry.customPidLabel.isNotBlank() && telemetry.customPidValue != null) {
                parts.add("${telemetry.customPidLabel}: ${String.format(Locale.US, "%.1f", telemetry.customPidValue)}${telemetry.customPidUnit}")
            }
            telemetry.instantFuelLPer100Km?.let { parts.add("Tiêu hao tức thời: ${String.format(Locale.US, "%.1f", it)} L/100km") }
            telemetry.altitudeM?.let { parts.add("Độ cao GPS: $it m") }
            telemetry.slopePct?.let { parts.add("Độ dốc: ${String.format(Locale.US, "%.1f", it)}%") }
            parts.add("Điểm Eco: ${telemetry.ecoScore}/100")
            parts.add("Điểm sức khỏe xe: ${telemetry.vehicleHealthScore}/100 (${telemetry.vehicleHealthSummary})")
            if (telemetry.isHeavyClimb) parts.add("Đang leo dốc nặng")
            if (telemetry.isLongDownhillD) parts.add("Đang đổ đèo dài ở số D")
            if (telemetry.needsCooldownAssist) parts.add("Cần để máy nổ giải nhiệt trước khi tắt")
            if (telemetry.seatbeltUnbuckled == true) parts.add("Chưa thắt dây an toàn")
            if (telemetry.doorAjar == true) parts.add("Có cửa xe chưa đóng kín")
            val fullObd = com.fadil.obdhud.obd.ObdSensorCatalog.buildFullAiTelemetrySummary(telemetry, tripStats)
            if (fullObd.isNotBlank()) parts.add("Toàn bộ cảm biến OBD2: $fullObd")
            telemetry.headUnitTempC?.let { parts.add("Nhiệt đầu OXPRO: $it°C") }
            telemetry.freeRamPct?.let { parts.add("RAM trống OXPRO: $it%") }
        }

        if (tripStats != null && (tripStats.distanceKm > 0.05 || tripStats.durationSec > 10L)) {
            parts.add("Chuyến hiện tại: ${String.format(Locale.US, "%.1f", tripStats.distanceKm)} km, thời gian ${tripStats.durationSec / 60} phút, tốc độ TB ${String.format(Locale.US, "%.0f", tripStats.avgSpeedKmh)} km/h, tiêu thụ ${String.format(Locale.US, "%.2f", tripStats.tripFuelLiters)}L (${tripStats.tripFuelCostVnd / 1000}k VND)")
            tripStats.peakEctC?.let { parts.add("Nước mát cao nhất chuyến: $it°C") }
            if (tripStats.alertLog.isNotEmpty()) {
                parts.add("Cảnh báo trong chuyến: ${tripStats.alertLog.takeLast(3).joinToString("; ")}")
            }
        }

        val oxproCtx = OxproSystemController.buildCompactContextForAi(appContext)
        if (oxproCtx.isNotBlank()) parts.add("Đầu OXPRO: $oxproCtx")
        val weatherCtx = OnlineQuickLookupEngine.getCompactWeatherForAi()
        if (weatherCtx.isNotBlank()) parts.add("Thời tiết GPS: $weatherCtx")

        return "[DỮ LIỆU XE CẬP NHẬT — chỉ ghi nhớ ngầm, không tự trả lời bản tin này]: ${parts.joinToString(" | ")}"
    }
}
