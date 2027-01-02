package com.fadil.obdhud.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.fadil.obdhud.R
import com.fadil.obdhud.assistant.AlwaysOnVoiceWatcher
import com.fadil.obdhud.data.AlertLevel
import com.fadil.obdhud.assistant.LocalVoiceCommandRouter
import org.json.JSONObject
import com.fadil.obdhud.data.ConnectionState
import com.fadil.obdhud.data.DriveMood
import com.fadil.obdhud.data.HudStyle
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.assistant.GeminiWebViewActivity
import com.fadil.obdhud.service.ObdForegroundService
import com.fadil.obdhud.service.OxproAccessibilityService
import com.fadil.obdhud.ui.MainActivity
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

/**
 * Cửa sổ nổi Floating HUD v2.0 cho màn ngang OXPRO X360:
 * - 3 chế độ hiển thị: Thanh ngang siêu gọn (mặc định, không che Vietmap Live), Thẻ dọc, Nút tròn.
 * - Tự động giảm độ chói vào ban đêm (18:00-06:00).
 * - Kéo thả tự do + lưu tọa độ, chạm 1 lần thu gọn/mở rộng, nhấn giữ mở Dashboard.
 */
class FloatingOverlayController(
    private val context: Context,
    private val prefs: PrefsManager
) {
    private val defaultWindowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var activeWindowManager: WindowManager = defaultWindowManager
    private var activeWindowType: Int = 0
    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var expandedContainer: LinearLayout? = null
    private var collapsedContainer: View? = null
    private var collapsedBubble: TextView? = null
    private var btnMicContainer: View? = null
    private var btnMicIcon: ImageView? = null
    private var micVoiceWaveView: MicVoiceWaveView? = null
    private var bubbleMicBadge: ImageView? = null
    private var bubbleMicBadgeBg: GradientDrawable? = null
    private var currentMicState: AlwaysOnVoiceWatcher.MicVisualState = AlwaysOnVoiceWatcher.MicVisualState.OFF
    private var currentMicLevel: Float = 0f
    private var tvHeaderStatus: TextView? = null
    private var tvMetricsBody: TextView? = null
    private var tvAlertBanner: TextView? = null

    private var isCollapsed = false
    private var userManuallyExpanded = false
    private var lastShowingBubble: Boolean? = null
    private var lastData = TelemetryData()
    private var lastState = ConnectionState.DISCONNECTED
    private var goodbyeCardText: String? = null
    private var goodbyeUntilMs: Long = 0L
    private var voiceHeaderText: String? = null
    private var voiceBodyText: String? = null
    private var voiceTargetBodyText: String = ""
    private var voiceWordsCache: List<String> = emptyList()
    private var voiceShownWordCount: Int = 0
    private var voiceIsListening: Boolean = false
    private var voiceUntilMs: Long = 0L
    private var lastVoiceStyleApplied: Boolean = false
    private var savedPreVoiceX: Int? = null
    private var savedPreVoiceY: Int? = null

    var onStopSpeakingRequested: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val voiceTypewriterRunnable: Runnable = object : Runnable {
        override fun run() {
            if (voiceBodyText == null || voiceIsListening) {
                return
            }
            val words = voiceWordsCache
            if (voiceShownWordCount < words.size) {
                // Hiện từng chữ đều đặn theo nhịp đọc tự nhiên (không nhảy 2-3 từ làm chữ lướt quá nhanh)
                voiceShownWordCount = (voiceShownWordCount + 1).coerceAtMost(words.size)
                voiceBodyText = words.subList(0, voiceShownWordCount).joinToString(" ")
                if (rootView != null) renderVoiceBodyOnly()
                if (voiceShownWordCount < words.size) {
                    val delayMs = if (words.size > 50) 185L else 225L
                    // Giữ thẻ luôn mở cho tới khi hiện hết toàn bộ câu + thêm 4.5 giây đọc xong
                    val minUntil = System.currentTimeMillis() + (words.size - voiceShownWordCount) * delayMs + 4_500L
                    if (minUntil > voiceUntilMs) {
                        voiceUntilMs = minUntil
                        mainHandler.removeCallbacks(voiceCardExpireRunnable)
                        mainHandler.postDelayed(voiceCardExpireRunnable, (voiceUntilMs - System.currentTimeMillis()).coerceAtLeast(1_500L) + 60L)
                    }
                    mainHandler.postDelayed(this, delayMs)
                }
            }
        }
    }
    private val voiceCardExpireRunnable: Runnable = Runnable {
        if (voiceBodyText != null && System.currentTimeMillis() >= voiceUntilMs) {
            mainHandler.removeCallbacks(voiceTypewriterRunnable)
            voiceHeaderText = null
            voiceBodyText = null
            voiceTargetBodyText = ""
            voiceWordsCache = emptyList()
            voiceShownWordCount = 0
            voiceIsListening = false
            voiceUntilMs = 0L
            if (rootView != null) applyStyleAndRender()
        }
    }
    private val goodbyeCardExpireRunnable = Runnable {
        if (goodbyeCardText != null && System.currentTimeMillis() >= goodbyeUntilMs) {
            goodbyeCardText = null
            goodbyeUntilMs = 0L
            if (rootView != null) applyStyleAndRender()
        }
    }
    private var expandedBgDrawable: HudGlowBorderDrawable? = null
    private var bubbleBgDrawable: HudGlowBorderDrawable? = null
    @Volatile private var musicEnergy: Float = 0f
    @Volatile private var musicBeat: Float = 0f
    private var fxRunning: Boolean = false
    private var lastFxFrameMs: Long = 0L

    private val hudFxRunnable = object : Runnable {
        override fun run() {
            if (!fxRunning || rootView == null) return
            val now = SystemClock.uptimeMillis()
            val dtSec = if (lastFxFrameMs == 0L) 0.033f else ((now - lastFxFrameMs) / 1000f).coerceIn(0.01f, 0.08f)
            lastFxFrameMs = now

            val e = musicEnergy
            val b = musicBeat
            // Tự tiêu hao beat sau khi đọc để chỉ chớp đúng nhịp trống
            if (b > 0f) musicBeat = (b - dtSec * 3.8f).coerceAtLeast(0f)

            val activeDrawable = if (collapsedContainer?.visibility == View.VISIBLE) {
                bubbleBgDrawable
            } else {
                expandedBgDrawable
            }
            val isHighActivity = activeDrawable?.stepAnimation(
                dtSec = dtSec,
                targetMusicEnergy = e,
                targetBeat = b,
                targetVoiceLevel = currentMicLevel
            ) ?: false

            val delayMs = if (isHighActivity) 33L else 45L
            mainHandler.postDelayed(this, delayMs)
        }
    }

    val isShowing: Boolean
        get() = rootView != null

    private fun resolveDesiredWindowTarget(): Pair<WindowManager, Int> {
        if (prefs.overlayOnTopOfVietmapEnabled) {
            val a11y = OxproAccessibilityService.instance
            if (a11y != null) {
                val a11yWm = runCatching {
                    a11y.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                }.getOrNull()
                if (a11yWm != null) {
                    return a11yWm to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                }
            }
        }
        val fallbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return defaultWindowManager to fallbackType
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun show(initialCollapsedOverride: Boolean? = null): Boolean {
        if (rootView != null) return true
        val (targetWm, targetWindowType) = resolveDesiredWindowTarget()
        val isA11yLayer = targetWindowType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        if (!isA11yLayer && !Settings.canDrawOverlays(context)) return false

        val inflateCtx: Context = if (isA11yLayer) (OxproAccessibilityService.instance ?: context) else context
        val view = LayoutInflater.from(inflateCtx).inflate(R.layout.overlay_obd_hud, null)
        expandedContainer = view.findViewById(R.id.overlayExpandedContainer)
        collapsedContainer = view.findViewById(R.id.overlayCollapsedContainer)
        collapsedBubble = view.findViewById(R.id.overlayCollapsedBubble)
        bubbleMicBadge = view.findViewById(R.id.tvBubbleMicBadge)
        tvHeaderStatus = view.findViewById(R.id.tvOverlayStatus)
        tvMetricsBody = view.findViewById(R.id.tvOverlayMetrics)
        tvAlertBanner = view.findViewById(R.id.tvOverlayAlert)
        tvAlertBanner?.setOnClickListener {
            val txt = lastData.activeAlertText.lowercase(Locale("vi", "VN"))
            if (txt.isBlank()) return@setOnClickListener
            val targetDest = when {
                txt.contains("xăng") -> "cây xăng gần nhất"
                txt.contains("nhiệt") || txt.contains("quá nhiệt") || txt.contains("ắc quy") ||
                    txt.contains("bình") || txt.contains("lỗi") || txt.contains("quạt") -> "gara sửa ô tô gần nhất"
                else -> ""
            }
            if (targetDest.isNotBlank()) {
                val args = JSONObject().put("destination", targetDest).put("app", "vietmap")
                LocalVoiceCommandRouter.executeLiveToolCall(context, "navigate_to", args, null)
            }
        }
        val btnMic = view.findViewById<View>(R.id.btnOverlayMic)
        btnMicContainer = btnMic
        btnMicIcon = view.findViewById(R.id.ivOverlayMicIcon)
        micVoiceWaveView = view.findViewById(R.id.micVoiceWave)

        isCollapsed = initialCollapsedOverride ?: (prefs.hudStyle == HudStyle.BUBBLE_ONLY || prefs.smartAutoHudEnabled)

        var windowType = targetWindowType
        var usedWindowManager = targetWm

        val dm = context.resources.displayMetrics
        val maxSafeX = (dm.widthPixels - dpToPx(56)).coerceAtLeast(0)
        val maxSafeY = (dm.heightPixels - dpToPx(56)).coerceAtLeast(0)
        val rawX = if (isCollapsed) prefs.miniOverlayX else prefs.overlayX
        val rawY = if (isCollapsed) prefs.miniOverlayY else prefs.overlayY
        val clampedX = rawX.coerceIn(0, maxSafeX)
        val clampedY = rawY.coerceIn(0, maxSafeY)
        if (isCollapsed) {
            if (clampedX != prefs.miniOverlayX) prefs.miniOverlayX = clampedX
            if (clampedY != prefs.miniOverlayY) prefs.miniOverlayY = clampedY
        } else {
            if (clampedX != prefs.overlayX) prefs.overlayX = clampedX
            if (clampedY != prefs.overlayY) prefs.overlayY = clampedY
        }

        val initialWindowY = clampedY
        lastShowingBubble = isCollapsed

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = clampedX
            y = initialWindowY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        setupDragAndTap(view, params, btnMic)
        var added = runCatching { usedWindowManager.addView(view, params) }.isSuccess
        if (!added && isA11yLayer && Settings.canDrawOverlays(context)) {
            val fallbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            params.type = fallbackType
            windowType = fallbackType
            usedWindowManager = defaultWindowManager
            added = runCatching { usedWindowManager.addView(view, params) }.isSuccess
        }
        if (!added) {
            btnMicIcon = null
            micVoiceWaveView = null
            bubbleMicBadge = null
            return false
        }
        activeWindowManager = usedWindowManager
        activeWindowType = windowType
        rootView = view
        layoutParams = params

        val density = context.resources.displayMetrics.density
        expandedBgDrawable = HudGlowBorderDrawable(density = density, isOval = false).apply {
            triggerEntranceBoost()
        }
        bubbleBgDrawable = HudGlowBorderDrawable(density = density, isOval = true).apply {
            triggerEntranceBoost()
        }
        expandedContainer?.background = expandedBgDrawable
        collapsedBubble?.background = bubbleBgDrawable
        bubbleMicBadgeBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xDD0A1222.toInt())
            setStroke(dpToPx(1).coerceAtLeast(1), 0x44CBD5E1)
        }
        bubbleMicBadge?.background = bubbleMicBadgeBg

        // Reset toàn bộ cache style trước khi render view mới (tránh lỗi HUD thu gọn bị dính cỡ mặc định XML khi reattach)
        lastAppliedAlpha = -1f
        lastAppliedFontSp = -1f
        lastAppliedWidgetScale = -1f
        lastAppliedMiniFontSp = -1f
        lastAppliedMiniScale = -1f
        lastAppliedMiniMultiMode = null
        lastBubbleTextStr = null
        lastAlertBannerStr = null

        applyStyleAndRender()
        startHudFxLoop()
        return true
    }

    fun hide() {
        lastAppliedAlpha = -1f
        lastAppliedFontSp = -1f
        lastAppliedWidgetScale = -1f
        lastAppliedMiniFontSp = -1f
        lastAppliedMiniScale = -1f
        lastAppliedMiniMultiMode = null
        lastBubbleTextStr = null
        lastAlertBannerStr = null
        stopHudFxLoop()
        lastVoiceStyleApplied = false
        savedPreVoiceX = null
        savedPreVoiceY = null
        mainHandler.removeCallbacks(voiceTypewriterRunnable)
        mainHandler.removeCallbacks(voiceCardExpireRunnable)
        mainHandler.removeCallbacks(goodbyeCardExpireRunnable)
        rootView?.let { v -> runCatching { activeWindowManager.removeView(v) } }
        activeWindowManager = defaultWindowManager
        activeWindowType = 0
        rootView = null
        layoutParams = null
        lastShowingBubble = null
        btnMicIcon = null
        micVoiceWaveView = null
        bubbleMicBadge = null
        expandedBgDrawable = null
        bubbleBgDrawable = null
        bubbleMicBadgeBg = null
        musicEnergy = 0f
        musicBeat = 0f
    }

    private fun startHudFxLoop() {
        if (fxRunning) return
        fxRunning = true
        lastFxFrameMs = 0L
        mainHandler.removeCallbacks(hudFxRunnable)
        mainHandler.post(hudFxRunnable)
    }

    private fun stopHudFxLoop() {
        fxRunning = false
        mainHandler.removeCallbacks(hudFxRunnable)
    }

    /**
     * Nhận tín hiệu năng lượng & nhịp trống thời gian thực từ EdgeLedOverlayController (thread-safe, zero allocation).
     */
    fun updateMusicPulse(energy01: Float, beat01: Float) {
        musicEnergy = energy01.coerceIn(0f, 1f)
        val clampedBeat = beat01.coerceIn(0f, 1f)
        if (clampedBeat > musicBeat) {
            musicBeat = clampedBeat
        }
    }

    fun update(state: ConnectionState, data: TelemetryData) {
        lastState = state
        lastData = data
        if (rootView != null) applyStyleAndRender()
    }

    fun updateMicState(state: AlwaysOnVoiceWatcher.MicVisualState) {
        currentMicState = state
        if (state == AlwaysOnVoiceWatcher.MicVisualState.OFF || state == AlwaysOnVoiceWatcher.MicVisualState.DISCONNECTED) {
            currentMicLevel = 0f
            micVoiceWaveView?.setVoiceLevel(0f)
            btnMicIcon?.apply { scaleX = 1f; scaleY = 1f }
            bubbleMicBadge?.apply { scaleX = 1f; scaleY = 1f }
        }
        if (rootView != null) renderMicIndicator()
    }

    fun updateMicLevel(level01: Float) {
        val clamped = level01.coerceIn(0f, 1f)
        currentMicLevel = clamped
        if (rootView == null) return
        micVoiceWaveView?.setVoiceLevel(clamped)
        // Khi có tiếng thu vào từ giọng nói, icon mic nở nhẹ theo cường độ để nhận biết tức thì
        val iconScale = if (clamped >= 0.08f) 1f + clamped * 0.16f else 1f
        btnMicIcon?.apply {
            scaleX = iconScale
            scaleY = iconScale
        }
        bubbleMicBadge?.apply {
            scaleX = iconScale
            scaleY = iconScale
        }
    }

    private fun renderMicIndicator() {
        val (iconRes, iconTint) = when (currentMicState) {
            AlwaysOnVoiceWatcher.MicVisualState.LISTENING -> R.drawable.ic_hud_mic to 0xFF22C55E.toInt()     // Xanh lá: Đang nghe tiếng nói
            AlwaysOnVoiceWatcher.MicVisualState.ACTIVE_MIC -> R.drawable.ic_hud_mic to 0xFFF59E0B.toInt()    // Vàng: Đã nhận lệnh / Đang xử lý
            AlwaysOnVoiceWatcher.MicVisualState.STANDBY -> R.drawable.ic_hud_mic to 0xFF38BDF8.toInt()       // Xanh dương: Đã kết nối, đang chờ
            AlwaysOnVoiceWatcher.MicVisualState.DISCONNECTED -> R.drawable.ic_hud_mic_off to 0xFFEF4444.toInt() // Đỏ: Mất kết nối / Chưa cấp quyền / Bị rớt mic
            AlwaysOnVoiceWatcher.MicVisualState.OFF -> R.drawable.ic_hud_mic_off to 0xFF94A3B8.toInt()       // Xám: Đang tắt mic trong Cài đặt
        }
        btnMicIcon?.apply {
            setImageResource(iconRes)
            clearColorFilter()
            setColorFilter(iconTint, PorterDuff.Mode.SRC_IN)
            background = null
        }
        micVoiceWaveView?.setTintColor(iconTint)
        bubbleMicBadge?.apply {
            setImageResource(iconRes)
            clearColorFilter()
            setColorFilter(iconTint, PorterDuff.Mode.SRC_IN)
            background = bubbleMicBadgeBg
        }
    }

    fun showTripGoodbyeCard(summaryText: String, durationMs: Long = 8000L) {
        val safeDur = durationMs.coerceAtLeast(1_500L)
        goodbyeCardText = summaryText
        goodbyeUntilMs = System.currentTimeMillis() + safeDur
        mainHandler.removeCallbacks(goodbyeCardExpireRunnable)
        mainHandler.postDelayed(goodbyeCardExpireRunnable, safeDur + 60L)
        if (rootView != null) applyStyleAndRender()
    }

    private fun resolveHudVoiceHeader(rawHeader: String?, isListening: Boolean): String {
        val trimmed = rawHeader?.trim().orEmpty()
        if (isListening) {
            return if (trimmed.contains("nhận diện", ignoreCase = true)) {
                "🎙️ Đang nhận diện..."
            } else {
                "🎤 Đang nghe..."
            }
        }
        if (trimmed.startsWith("⚠️")) return trimmed
        return "Trợ lý Fadil"
    }

    private fun normalizeHudCompare(text: String): String {
        return text.lowercase(Locale("vi", "VN"))
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()
    }

    private fun cleanHudVoiceBody(rawBody: String, isListening: Boolean): String {
        var s = rawBody.trim()
        if (!isListening) {
            val arrowIdx = s.indexOf("\n→ ")
            if (arrowIdx >= 0) {
                s = s.substring(arrowIdx + 3).trim()
            } else if (s.startsWith("→ ")) {
                s = s.removePrefix("→ ").trim()
            }
        }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    fun showVoiceCard(header: String, body: String, isListening: Boolean, durationMs: Long = 7000L) {
        val cleanHeader = resolveHudVoiceHeader(header, isListening)
        val cleanBody = cleanHudVoiceBody(body, isListening)
        val wordsPreview = cleanBody.split(' ').filter { it.isNotEmpty() }
        val wordStepMs = if (wordsPreview.size > 50) 185L else 225L
        val minTypewriterDur = if (!isListening && wordsPreview.isNotEmpty()) wordsPreview.size * wordStepMs + 4_500L else 1_500L
        val safeDur = maxOf(durationMs, minTypewriterDur).coerceIn(1_500L, 65_000L)
        val wasAlreadyShowingVoice = voiceBodyText != null &&
            voiceIsListening == isListening &&
            System.currentTimeMillis() < voiceUntilMs &&
            lastVoiceStyleApplied

        // Kiểm tra trùng / echo TRƯỚC khi hủy voiceTypewriterRunnable để không bao giờ làm đơ chữ hoặc nuốt từ cuối!
        if (!isListening && wasAlreadyShowingVoice) {
            val curNorm = normalizeHudCompare(voiceTargetBodyText)
            val newNorm = normalizeHudCompare(cleanBody)
            val isShorterOrEqualEcho = curNorm.isNotEmpty() && newNorm.isNotEmpty() &&
                newNorm.length <= curNorm.length && (
                    newNorm == curNorm ||
                    curNorm.startsWith("$newNorm ") ||
                    (newNorm.length >= 12 && curNorm.startsWith(newNorm.take(minOf(newNorm.length, 28))))
                )
            if (isShorterOrEqualEcho) {
                voiceHeaderText = cleanHeader
                tvHeaderStatus?.text = cleanHeader
                val extendedUntil = System.currentTimeMillis() + safeDur
                if (extendedUntil > voiceUntilMs) {
                    voiceUntilMs = extendedUntil
                    mainHandler.removeCallbacks(voiceCardExpireRunnable)
                    mainHandler.postDelayed(voiceCardExpireRunnable, safeDur + 60L)
                }
                return
            }
        }

        voiceHeaderText = cleanHeader
        voiceIsListening = isListening
        voiceUntilMs = System.currentTimeMillis() + safeDur
        mainHandler.removeCallbacks(voiceTypewriterRunnable)
        mainHandler.removeCallbacks(voiceCardExpireRunnable)
        mainHandler.postDelayed(voiceCardExpireRunnable, safeDur + 60L)

        if (isListening) {
            voiceTargetBodyText = cleanBody
            voiceWordsCache = emptyList()
            voiceShownWordCount = 0
            voiceBodyText = cleanBody
        } else {
            val words = wordsPreview
            val curNorm = normalizeHudCompare(voiceTargetBodyText)
            val newNorm = normalizeHudCompare(cleanBody)
            val isStreamingAppend = voiceTargetBodyText.isNotEmpty() &&
                words.size >= voiceShownWordCount && (
                    cleanBody.startsWith(voiceTargetBodyText.take(24)) ||
                    (curNorm.length >= 6 && newNorm.startsWith(curNorm.take(minOf(curNorm.length, 28))))
                )

            voiceTargetBodyText = cleanBody
            voiceWordsCache = words
            if (words.isEmpty()) {
                voiceShownWordCount = 0
                voiceBodyText = cleanBody
            } else if (isStreamingAppend) {
                if (voiceShownWordCount <= 0) voiceShownWordCount = 1
                voiceBodyText = words.subList(0, voiceShownWordCount.coerceAtMost(words.size)).joinToString(" ")
                if (voiceShownWordCount < words.size) {
                    mainHandler.postDelayed(voiceTypewriterRunnable, wordStepMs)
                }
            } else {
                // Phản hồi mới -> hiện từng chữ bám nhịp giọng nói tiếng Việt
                voiceShownWordCount = 1
                voiceBodyText = words[0]
                if (words.size > 1) {
                    mainHandler.postDelayed(voiceTypewriterRunnable, wordStepMs)
                }
            }
        }

        if (rootView == null) {
            show()
        } else if (wasAlreadyShowingVoice) {
            tvHeaderStatus?.text = voiceHeaderText ?: "Trợ lý Fadil"
            renderVoiceBodyOnly()
        } else {
            applyStyleAndRender()
        }
    }

    fun hasActiveReplyCard(): Boolean {
        return voiceBodyText != null && !voiceIsListening && System.currentTimeMillis() < voiceUntilMs
    }

    fun clearVoiceCard() {
        mainHandler.removeCallbacks(voiceTypewriterRunnable)
        mainHandler.removeCallbacks(voiceCardExpireRunnable)
        voiceHeaderText = null
        voiceBodyText = null
        voiceTargetBodyText = ""
        voiceWordsCache = emptyList()
        voiceShownWordCount = 0
        voiceIsListening = false
        voiceUntilMs = 0L
        if (rootView != null) applyStyleAndRender()
    }

    private fun computeVoiceMaxBodyWidthPx(): Int {
        val dm = context.resources.displayMetrics
        return (dm.widthPixels * 0.44f).toInt().coerceIn(dpToPx(200), dpToPx(320))
    }

    /**
     * Cắt khung chữ dạng phụ đề cuốn tối đa 3 dòng:
     * khi chữ chạy từng từ vượt quá 3 dòng, dòng cũ tự cuộn lên trên
     * để chữ mới nhất luôn hiện rõ và KHÔNG BAO GIỜ tràn HUD.
     */
    private fun formatRollingHudLines(rawText: String, tv: TextView?, maxWidthPx: Int, maxLines: Int = 3): String {
        val clean = rawText.trim()
        if (clean.isEmpty() || tv == null) return clean
        val availW = (maxWidthPx - tv.paddingLeft - tv.paddingRight).coerceAtLeast(dpToPx(140)).toFloat()
        val paint = tv.paint ?: return clean
        val words = clean.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return clean

        val lines = ArrayList<String>(6)
        val cur = StringBuilder()
        for (w in words) {
            val candidate = if (cur.isEmpty()) w else "$cur $w"
            if (paint.measureText(candidate) <= availW || cur.isEmpty()) {
                if (cur.isNotEmpty()) cur.append(' ')
                cur.append(w)
            } else {
                lines.add(cur.toString())
                cur.setLength(0)
                cur.append(w)
            }
        }
        if (cur.isNotEmpty()) lines.add(cur.toString())

        if (lines.size <= maxLines) {
            return lines.joinToString("\n")
        }
        val tail = lines.subList(lines.size - maxLines, lines.size).toMutableList()
        if (!tail[0].startsWith("…")) {
            val prefixed = "… ${tail[0]}"
            tail[0] = if (paint.measureText(prefixed) <= availW) prefixed else tail[0]
        }
        return tail.joinToString("\n")
    }

    private fun renderVoiceBodyOnly() {
        val tv = tvMetricsBody ?: return
        val maxBodyPx = computeVoiceMaxBodyWidthPx()
        val formatted = formatRollingHudLines(voiceBodyText ?: "", tv, maxBodyPx, maxLines = 3)
        if (tv.text?.toString() != formatted) {
            tv.text = formatted
        }
    }

    private fun clampVoiceWindowInsideScreen() {
        val view = rootView ?: return
        val params = layoutParams ?: return
        view.post {
            if (voiceBodyText == null || rootView !== view) return@post
            val dm = context.resources.displayMetrics
            val margin = dpToPx(8)
            val w = view.width.takeIf { it > 0 } ?: dpToPx(280)
            val h = view.height.takeIf { it > 0 } ?: dpToPx(96)
            val maxX = (dm.widthPixels - w - margin).coerceAtLeast(margin)
            val maxY = (dm.heightPixels - h - margin).coerceAtLeast(margin)
            val clampedX = params.x.coerceIn(margin, maxX)
            val clampedY = params.y.coerceIn(margin, maxY)
            if (clampedX != params.x || clampedY != params.y) {
                if (savedPreVoiceX == null) savedPreVoiceX = params.x
                if (savedPreVoiceY == null) savedPreVoiceY = params.y
                params.x = clampedX
                params.y = clampedY
                runCatching { activeWindowManager.updateViewLayout(view, params) }
            }
        }
    }

    private fun restoreWindowAfterVoiceIfClamped() {
        val origX = savedPreVoiceX
        val origY = savedPreVoiceY
        savedPreVoiceX = null
        savedPreVoiceY = null
        if (origX == null && origY == null) return
        val view = rootView ?: return
        val params = layoutParams ?: return
        val targetX = origX ?: params.x
        val targetY = origY ?: params.y
        if (params.x != targetX || params.y != targetY) {
            params.x = targetX
            params.y = targetY
            runCatching { activeWindowManager.updateViewLayout(view, params) }
        }
    }

    fun isUsingAccessibilityLayer(): Boolean =
        activeWindowType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY

    fun bringToFront(): Boolean {
        if (rootView == null) return false
        return reattachPreserveState()
    }

    fun reattachIfWindowLayerChanged(): Boolean {
        if (rootView == null) return false
        val (desiredWm, desiredType) = resolveDesiredWindowTarget()
        if (desiredType == activeWindowType && desiredWm === activeWindowManager) return false
        return reattachPreserveState()
    }

    private fun reattachPreserveState(): Boolean {
        val savedCollapsed = isCollapsed
        val savedManualExpanded = userManuallyExpanded
        val savedMicState = currentMicState
        val nowMs = System.currentTimeMillis()
        val savedVoiceRemain = (voiceUntilMs - nowMs).coerceAtLeast(0L)
        val savedGoodbyeRemain = (goodbyeUntilMs - nowMs).coerceAtLeast(0L)
        hide()
        if (!show(initialCollapsedOverride = savedCollapsed)) return false
        isCollapsed = savedCollapsed
        userManuallyExpanded = savedManualExpanded
        updateMicState(savedMicState)
        if (voiceBodyText != null && savedVoiceRemain > 0L) {
            mainHandler.removeCallbacks(voiceCardExpireRunnable)
            mainHandler.postDelayed(voiceCardExpireRunnable, savedVoiceRemain)
            if (!voiceIsListening && voiceShownWordCount < voiceWordsCache.size) {
                mainHandler.removeCallbacks(voiceTypewriterRunnable)
                mainHandler.postDelayed(voiceTypewriterRunnable, 125L)
            }
        }
        if (goodbyeCardText != null && savedGoodbyeRemain > 0L) {
            mainHandler.removeCallbacks(goodbyeCardExpireRunnable)
            mainHandler.postDelayed(goodbyeCardExpireRunnable, savedGoodbyeRemain)
        }
        applyStyleAndRender()
        return true
    }

    fun refreshPreferences() {
        isCollapsed = prefs.hudStyle == HudStyle.BUBBLE_ONLY || prefs.smartAutoHudEnabled
        if (rootView != null) {
            if (!reattachIfWindowLayerChanged()) {
                applyStyleAndRender()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragAndTap(root: View, params: WindowManager.LayoutParams, btnMic: View?) {
        fun makeTouchListener(isMicButton: Boolean): View.OnTouchListener {
            var initialX = 0
            var initialY = 0
            var initialTouchX = 0f
            var initialTouchY = 0f
            var downTime = 0L
            var isDragging = false

            return View.OnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        downTime = System.currentTimeMillis()
                        isDragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - initialTouchX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        val holdToDragLocked = prefs.simpleBeginnerModeEnabled && !isMicButton && (System.currentTimeMillis() - downTime < 700L)
                        if (!holdToDragLocked && (isDragging || abs(dx) > 8 || abs(dy) > 8)) {
                            isDragging = true
                            val dm = context.resources.displayMetrics
                            val minY = 0
                            val w = root.width.coerceAtLeast(dpToPx(48))
                            val h = root.height.coerceAtLeast(dpToPx(48))
                            val maxX = (dm.widthPixels - w).coerceAtLeast(0)
                            val maxY = (dm.heightPixels - h).coerceAtLeast(minY)
                            params.x = (initialX + dx).coerceIn(0, maxX)
                            params.y = (initialY + dy).coerceIn(minY, maxY)
                            runCatching { activeWindowManager.updateViewLayout(root, params) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (isDragging) {
                            val showingMini = (collapsedContainer?.visibility == View.VISIBLE) && (expandedContainer?.visibility != View.VISIBLE)
                            if (showingMini) {
                                prefs.miniOverlayX = params.x
                                prefs.miniOverlayY = params.y
                            } else {
                                prefs.overlayX = params.x
                                prefs.overlayY = params.y
                            }
                        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                            if (isMicButton) {
                                val pressDuration = System.currentTimeMillis() - downTime
                                if (pressDuration >= 550L) {
                                    // Nhấn giữ nút Mic nếu quý khách chủ động muốn mở tab Gemini đầy đủ
                                    val intent = Intent(context, GeminiWebViewActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        putExtra(GeminiWebViewActivity.EXTRA_AUTO_LISTEN, true)
                                    }
                                    runCatching { context.startActivity(intent) }
                                } else {
                                    // Chạm 1 lần nút Mic: nghe & trả lời 100% OFFLINE ngay trên thanh HUD (KHÔNG MỞ TAB!)
                                    runCatching {
                                        context.startService(
                                            Intent(context, ObdForegroundService::class.java)
                                                .setAction(ObdForegroundService.ACTION_VOICE_LISTEN)
                                        )
                                    }
                                }
                            } else {
                                val pressDuration = System.currentTimeMillis() - downTime
                                if (pressDuration >= 500L) {
                                    val intent = Intent(context, MainActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                        putExtra(MainActivity.EXTRA_USER_EXPLICIT_OPEN, true)
                                    }
                                    runCatching { context.startActivity(intent) }
                                } else if (voiceBodyText != null && !voiceIsListening) {
                                    clearVoiceCard()
                                    onStopSpeakingRequested?.invoke()
                                } else if (goodbyeCardText != null) {
                                    mainHandler.removeCallbacks(goodbyeCardExpireRunnable)
                                    goodbyeCardText = null
                                    goodbyeUntilMs = 0L
                                    applyStyleAndRender()
                                } else {
                                    isCollapsed = !isCollapsed
                                    userManuallyExpanded = !isCollapsed
                                    expandedBgDrawable?.triggerEntranceBoost()
                                    bubbleBgDrawable?.triggerEntranceBoost()
                                    applyStyleAndRender()
                                }
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        val bodyListener = makeTouchListener(isMicButton = false)
        root.setOnTouchListener(bodyListener)
        expandedContainer?.setOnTouchListener(bodyListener)
        collapsedBubble?.setOnTouchListener(bodyListener)
        tvMetricsBody?.setOnTouchListener(bodyListener)
        tvHeaderStatus?.setOnTouchListener(bodyListener)
        btnMic?.setOnTouchListener(makeTouchListener(isMicButton = true))
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * context.resources.displayMetrics.density).toInt()
    }

    /**
     * Khi thu gọn thành nút tròn, hạ nhẹ xuống dưới thanh thông báo trên cùng để dễ chạm kéo;
     * khi bung rộng thanh HUD vẫn giữ nguyên vị trí ở khu vực thông báo top mà người dùng đã kéo lên.
     */
    private fun computeMinBubbleTopY(): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarPx = if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
        return maxOf(statusBarPx + dpToPx(10), dpToPx(48))
    }

    private fun syncBubbleWindowY(showingBubble: Boolean) {
        if (lastShowingBubble == showingBubble) return
        lastShowingBubble = showingBubble
        val view = rootView ?: return
        val params = layoutParams ?: return
        val dm = context.resources.displayMetrics
        val maxX = (dm.widthPixels - dpToPx(48)).coerceAtLeast(0)
        val maxY = (dm.heightPixels - dpToPx(48)).coerceAtLeast(0)
        val targetX = (if (showingBubble) prefs.miniOverlayX else prefs.overlayX).coerceIn(0, maxX)
        val targetY = (if (showingBubble) prefs.miniOverlayY else prefs.overlayY).coerceIn(0, maxY)
        if (params.x != targetX || params.y != targetY) {
            params.x = targetX
            params.y = targetY
            runCatching { activeWindowManager.updateViewLayout(view, params) }
        }
    }

    private var cachedNightHour: Boolean = false
    private var lastNightHourCheckMs: Long = 0L
    private var lastAppliedAlpha: Float = -1f
    private var lastAppliedFontSp: Float = -1f
    private var lastAppliedWidgetScale: Float = -1f
    private var lastAppliedMiniFontSp: Float = -1f
    private var lastAppliedMiniScale: Float = -1f
    private var lastAppliedMiniMultiMode: Boolean? = null
    private var lastBubbleTextStr: String? = null
    private var lastAlertBannerStr: String? = null

    private fun isNightHour(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastNightHourCheckMs >= 60_000L || lastNightHourCheckMs == 0L) {
            lastNightHourCheckMs = now
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            cachedNightHour = (hour >= 18 || hour < 6)
        }
        return cachedNightHour
    }

    private fun countSelectedMiniMetrics(): Int {
        if (prefs.simpleBeginnerModeEnabled) return 1
        var c = 0
        if (prefs.miniShowSpeed) c++
        if (prefs.miniShowEct) c++
        if (prefs.miniShowVoltage) c++
        if (prefs.miniShowCvtOil) c++
        if (prefs.miniShowFuelLevel) c++
        if (prefs.miniShowRpm) c++
        if (prefs.miniShowCoolingFan) c++
        if (prefs.miniShowLoad) c++
        if (prefs.miniShowAltitudeSlope) c++
        return c
    }

    private fun applyStyleAndRender() {
        val targetAlphaPct = if (isCollapsed) prefs.miniOverlayAlphaPercent else prefs.overlayAlphaPercent
        var alphaFloat = targetAlphaPct / 100f
        if (prefs.nightDimmingEnabled && isNightHour() && lastData.alertLevel == AlertLevel.NORMAL) {
            alphaFloat = (alphaFloat * 0.78f).coerceAtLeast(0.35f)
        }
        val fontSp = prefs.overlayFontSp.toFloat()
        val miniFontSp = prefs.miniOverlayFontSp.toFloat()

        if (lastAppliedAlpha != alphaFloat) {
            lastAppliedAlpha = alphaFloat
            rootView?.alpha = alphaFloat
        }
        renderMicIndicator()
        val widgetScale = prefs.widgetScalePercent.coerceIn(60, 480) / 100f
        val miniScale = prefs.miniWidgetScalePercent.coerceIn(60, 480) / 100f
        val miniMultiMode = countSelectedMiniMetrics() >= 2
        var needWindowLayoutUpdate = false

        if (lastAppliedFontSp != fontSp || lastAppliedWidgetScale != widgetScale) {
            lastAppliedFontSp = fontSp
            lastAppliedWidgetScale = widgetScale
            needWindowLayoutUpdate = true
            // 1. HUD Đầy đủ: cỡ chữ & khung riêng biệt hoàn toàn (hỗ trợ phóng đại tới 3x)
            tvMetricsBody?.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp.coerceIn(9f, 72f))
            tvHeaderStatus?.setTextSize(TypedValue.COMPLEX_UNIT_SP, (fontSp * 0.82f).coerceIn(8f, 58f))
            tvAlertBanner?.setTextSize(TypedValue.COMPLEX_UNIT_SP, (fontSp * 0.90f).coerceIn(9f, 64f))

            val padH = dpToPx((12f * widgetScale).toInt().coerceIn(6, 48))
            val padV = dpToPx((7f * widgetScale).toInt().coerceIn(4, 28))
            expandedContainer?.setPadding(padH, padV, padH, padV)
            btnMicContainer?.let { micBox ->
                val lp = micBox.layoutParams
                if (lp != null && (lp.width != ViewGroup.LayoutParams.WRAP_CONTENT || lp.height != ViewGroup.LayoutParams.WRAP_CONTENT)) {
                    lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    micBox.layoutParams = lp
                }
            }
            btnMicIcon?.let { iv ->
                val lp = iv.layoutParams
                val sz = dpToPx((20f * widgetScale).toInt().coerceIn(13, 96))
                if (lp != null && (lp.width != sz || lp.height != sz)) {
                    lp.width = sz
                    lp.height = sz
                    iv.layoutParams = lp
                }
            }
            micVoiceWaveView?.let { wave ->
                val lp = wave.layoutParams
                val w = dpToPx((12f * widgetScale).toInt().coerceIn(8, 60))
                val h = dpToPx((16f * widgetScale).toInt().coerceIn(10, 78))
                if (lp != null && (lp.width != w || lp.height != h)) {
                    lp.width = w
                    lp.height = h
                    wave.layoutParams = lp
                }
            }
        }

        if (lastAppliedMiniFontSp != miniFontSp || lastAppliedMiniScale != miniScale || lastAppliedMiniMultiMode != miniMultiMode) {
            lastAppliedMiniFontSp = miniFontSp
            lastAppliedMiniScale = miniScale
            lastAppliedMiniMultiMode = miniMultiMode
            needWindowLayoutUpdate = true
            // 2. HUD Thu nhỏ: cỡ chữ, khung & dáng tròn/thanh mini riêng biệt (hỗ trợ phóng đại tới 3x)
            collapsedBubble?.setTextSize(TypedValue.COMPLEX_UNIT_SP, miniFontSp.coerceIn(9f, 72f))
            collapsedContainer?.setPadding(0, 0, 0, 0)

            if (miniMultiMode) {
                bubbleBgDrawable?.setCornerRadiusDp((20f * miniScale).coerceIn(12f, 90f))
                collapsedContainer?.let { cc ->
                    val lp = cc.layoutParams
                    if (lp != null) {
                        lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        cc.layoutParams = lp
                    }
                }
                collapsedBubble?.let { cb ->
                    val lp = cb.layoutParams
                    if (lp != null) {
                        lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        cb.layoutParams = lp
                    }
                    cb.minWidth = dpToPx((68f * miniScale).toInt().coerceIn(48, 360))
                    cb.minHeight = dpToPx((38f * miniScale).toInt().coerceIn(28, 216))
                    val pH = dpToPx((11f * miniScale).toInt().coerceIn(7, 56))
                    val pV = dpToPx((6f * miniScale).toInt().coerceIn(4, 36))
                    cb.setPadding(pH, pV, pH, pV)
                    cb.maxLines = 2
                }
            } else {
                bubbleBgDrawable?.setCornerRadiusDp((29f * miniScale).coerceIn(18f, 144f))
                collapsedContainer?.let { cc ->
                    val lp = cc.layoutParams
                    val boxSz = dpToPx((58f * miniScale).toInt().coerceIn(38, 288))
                    if (lp != null && (lp.width != boxSz || lp.height != boxSz)) {
                        lp.width = boxSz
                        lp.height = boxSz
                        cc.layoutParams = lp
                    }
                }
                collapsedBubble?.let { cb ->
                    val lp = cb.layoutParams
                    val bSz = dpToPx((54f * miniScale).toInt().coerceIn(34, 270))
                    if (lp != null && (lp.width != bSz || lp.height != bSz)) {
                        lp.width = bSz
                        lp.height = bSz
                        cb.layoutParams = lp
                    }
                    cb.minWidth = 0
                    cb.minHeight = 0
                    cb.setPadding(0, 0, 0, 0)
                    cb.maxLines = 2
                }
            }
            bubbleMicBadge?.let { badge ->
                val lp = badge.layoutParams
                val mSz = dpToPx((18f * miniScale).toInt().coerceIn(12, 84))
                if (lp != null && (lp.width != mSz || lp.height != mSz)) {
                    lp.width = mSz
                    lp.height = mSz
                    badge.layoutParams = lp
                }
            }
        }

        if (needWindowLayoutUpdate) {
            rootView?.let { v ->
                layoutParams?.let { lp ->
                    runCatching { activeWindowManager.updateViewLayout(v, lp) }
                }
            }
        }

        val normalVisualMode = when {
            lastData.alertLevel == AlertLevel.DANGER -> HudGlowBorderDrawable.VisualMode.DANGER
            lastData.alertLevel == AlertLevel.WARNING -> HudGlowBorderDrawable.VisualMode.WARNING
            prefs.driveMood == DriveMood.MOUNTAIN -> HudGlowBorderDrawable.VisualMode.MOUNTAIN
            prefs.driveMood == DriveMood.NIGHT_CALM || (prefs.nightDimmingEnabled && isNightHour()) ->
                HudGlowBorderDrawable.VisualMode.NIGHT_CALM
            else -> HudGlowBorderDrawable.VisualMode.NORMAL_CHILL
        }


        val voiceActive = voiceBodyText != null && System.currentTimeMillis() < voiceUntilMs
        if (!voiceActive && voiceBodyText != null) {
            mainHandler.removeCallbacks(voiceTypewriterRunnable)
            voiceHeaderText = null
            voiceBodyText = null
            voiceTargetBodyText = ""
            voiceWordsCache = emptyList()
            voiceShownWordCount = 0
            voiceIsListening = false
        }
        if (voiceActive) {
            val enteringVoice = !lastVoiceStyleApplied
            lastVoiceStyleApplied = true
            syncBubbleWindowY(false)
            collapsedContainer?.visibility = View.GONE
            expandedContainer?.visibility = View.VISIBLE
            expandedBgDrawable?.setCornerRadiusDp(16f)
            expandedBgDrawable?.setVisualMode(
                if (voiceIsListening) HudGlowBorderDrawable.VisualMode.VOICE_LISTENING
                else HudGlowBorderDrawable.VisualMode.VOICE_REPLY
            )
            val maxBodyPx = computeVoiceMaxBodyWidthPx()
            val voiceBodySp = fontSp.coerceIn(13f, 16f)
            tvHeaderStatus?.apply {
                visibility = View.VISIBLE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxWidth = maxBodyPx
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                text = voiceHeaderText ?: "Trợ lý Fadil"
            }
            tvMetricsBody?.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, voiceBodySp)
                maxWidth = maxBodyPx
                maxLines = 3
                ellipsize = null
                text = formatRollingHudLines(voiceBodyText ?: "", this, maxBodyPx, maxLines = 3)
            }
            // Cảnh báo NGUY HIỂM (quá nhiệt, mở cửa, lỗi quạt...) luôn phải nổi bật kể cả khi đang hiện thẻ hội thoại
            if (lastData.alertLevel == AlertLevel.DANGER && lastData.activeAlertText.isNotBlank()) {
                tvAlertBanner?.visibility = View.VISIBLE
                val lowAlert = lastData.activeAlertText.lowercase(Locale("vi", "VN"))
                val tapHint = when {
                    lowAlert.contains("xăng") -> " • Chạm tìm cây xăng"
                    lowAlert.contains("nhiệt") || lowAlert.contains("ắc quy") || lowAlert.contains("bình") || lowAlert.contains("lỗi") || lowAlert.contains("dầu") || lowAlert.contains("gas") || lowAlert.contains("cvt") -> " • Chạm tìm gara"
                    else -> ""
                }
                tvAlertBanner?.text = "⚠ ${lastData.activeAlertText}$tapHint"
            } else {
                tvAlertBanner?.visibility = View.GONE
            }
            if (enteringVoice) {
                clampVoiceWindowInsideScreen()
            }
            return
        }

        if (lastVoiceStyleApplied) {
            lastVoiceStyleApplied = false
            tvMetricsBody?.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp.coerceIn(9f, 72f))
            tvHeaderStatus?.setTextSize(TypedValue.COMPLEX_UNIT_SP, (fontSp * 0.82f).coerceIn(8f, 58f))
            tvHeaderStatus?.maxWidth = Int.MAX_VALUE
            restoreWindowAfterVoiceIfClamped()
        }

        val goodbyeActive = goodbyeCardText != null && System.currentTimeMillis() < goodbyeUntilMs
        if (!goodbyeActive && goodbyeCardText != null) {
            goodbyeCardText = null
        }
        if (goodbyeActive) {
            syncBubbleWindowY(false)
            collapsedContainer?.visibility = View.GONE
            expandedContainer?.visibility = View.VISIBLE
            expandedBgDrawable?.setCornerRadiusDp(16f)
            expandedBgDrawable?.setVisualMode(HudGlowBorderDrawable.VisualMode.GOODBYE)
            tvHeaderStatus?.visibility = View.VISIBLE
            tvHeaderStatus?.text = "◆ TỔNG KẾT CHUYẾN ĐI (Tự ẩn sau 8s)"
            tvMetricsBody?.maxWidth = Int.MAX_VALUE
            tvMetricsBody?.maxLines = 5
            tvMetricsBody?.ellipsize = null
            tvMetricsBody?.text = goodbyeCardText ?: ""
            tvAlertBanner?.visibility = View.GONE
            return
        }

        // Smart Auto-HUD: bình thường tự thu gọn thành nút tròn, có cảnh báo tự bung rộng nổi bật
        if (prefs.smartAutoHudEnabled && !userManuallyExpanded) {
            isCollapsed = (lastData.alertLevel == AlertLevel.NORMAL)
        }

        if (isCollapsed) {
            if (expandedContainer?.visibility != View.GONE) expandedContainer?.visibility = View.GONE
            if (collapsedContainer?.visibility != View.VISIBLE) collapsedContainer?.visibility = View.VISIBLE
            syncBubbleWindowY(true)
            val bubbleText = buildCollapsedBubbleText()
            val bubbleStr = bubbleText.toString()
            if (lastBubbleTextStr != bubbleStr) {
                lastBubbleTextStr = bubbleStr
                collapsedBubble?.text = bubbleText
            }
            bubbleBgDrawable?.setVisualMode(normalVisualMode)
        } else {
            collapsedContainer?.visibility = View.GONE
            expandedContainer?.visibility = View.VISIBLE
            syncBubbleWindowY(false)

            val isHorizontal = prefs.hudStyle == HudStyle.HORIZONTAL_BAR
            expandedBgDrawable?.setCornerRadiusDp(if (isHorizontal && lastData.activeAlertText.isBlank()) 22f else 16f)
            expandedBgDrawable?.setVisualMode(normalVisualMode)

            if (isHorizontal) {
                tvHeaderStatus?.visibility = View.GONE
            } else {
                tvHeaderStatus?.visibility = View.VISIBLE
                val dot = when (lastState) {
                    ConnectionState.CONNECTED -> "●"
                    ConnectionState.DEMO -> "◆"
                    else -> "○"
                }
                tvHeaderStatus?.text = if (lastData.isOxproStandalone) "OXPRO GPS" else "$dot ${lastState.labelVi.uppercase(Locale.ROOT)}"
            }

            tvMetricsBody?.maxWidth = Int.MAX_VALUE
            tvMetricsBody?.maxLines = 8
            tvMetricsBody?.ellipsize = null
            tvMetricsBody?.text = buildModernMetricsText(isHorizontal)

            if (lastData.activeAlertText.isNotBlank()) {
                tvAlertBanner?.visibility = View.VISIBLE
                val lowAlert = lastData.activeAlertText.lowercase(Locale("vi", "VN"))
                val tapHint = when {
                    lowAlert.contains("xăng") -> " • Chạm tìm cây xăng"
                    lowAlert.contains("nhiệt") || lowAlert.contains("ắc quy") || lowAlert.contains("bình") || lowAlert.contains("lỗi") || lowAlert.contains("dầu") || lowAlert.contains("gas") || lowAlert.contains("cvt") -> " • Chạm tìm gara"
                    else -> ""
                }
                val bannerStr = "⚠ ${lastData.activeAlertText}$tapHint"
                if (lastAlertBannerStr != bannerStr) {
                    lastAlertBannerStr = bannerStr
                    tvAlertBanner?.text = bannerStr
                }
            } else {
                if (tvAlertBanner?.visibility != View.GONE) tvAlertBanner?.visibility = View.GONE
                lastAlertBannerStr = null
            }
        }
    }

    private fun SpannableStringBuilder.appendStyled(
        text: String,
        color: Int,
        bold: Boolean = false,
        relSize: Float = 1f
    ) {
        if (text.isEmpty()) return
        val start = length
        append(text)
        val end = length
        setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (bold) {
            setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (relSize != 1f) {
            setSpan(RelativeSizeSpan(relSize), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun ectColor(tempC: Int?): Int = when {
        tempC == null -> 0xFF94A3B8.toInt()
        tempC >= 103 -> 0xFFFB7185.toInt() // Đỏ san hô cảnh báo nóng
        tempC >= 98 -> 0xFFFBBF24.toInt()  // Vàng hổ phách hơi cao
        tempC < 65 -> 0xFF7DD3FC.toInt()   // Xanh băng máy còn nguội
        else -> 0xFFF8FAFC.toInt()         // Trắng sáng chuẩn
    }

    private fun voltageColor(voltV: Double?): Int = when {
        voltV == null -> 0xFF94A3B8.toInt()
        voltV < 11.4 || voltV > 15.0 -> 0xFFFB7185.toInt()
        voltV < 12.2 -> 0xFFFBBF24.toInt()
        else -> 0xFF86EFAC.toInt()
    }

    private fun ecoColor(score: Int): Int = when {
        score >= 85 -> 0xFF4ADE80.toInt()
        score >= 65 -> 0xFFFBBF24.toInt()
        else -> 0xFFFB7185.toInt()
    }

    private fun buildCollapsedBubbleText(): CharSequence {
        val sb = SpannableStringBuilder()
        val subColor = 0xFF94A3B8.toInt()
        val colSep = 0xFF475569.toInt()
        val colCyan = 0xFF7DD3FC.toInt()

        if (prefs.simpleBeginnerModeEnabled) {
            val (badge, label, col) = when (lastData.alertLevel) {
                AlertLevel.DANGER -> Triple("🔴", "DỪNG", 0xFFFB7185.toInt())
                AlertLevel.WARNING -> Triple("🟡", "CHÚ Ý", 0xFFFBBF24.toInt())
                else -> Triple("🟢", "KHỎE", 0xFF4ADE80.toInt())
            }
            val spd = lastData.speedKmh
            if (spd != null && spd > 0 && lastData.alertLevel == AlertLevel.NORMAL) {
                sb.appendStyled("$spd", 0xFFE0F2FE.toInt(), bold = true, relSize = 1.08f)
                sb.appendStyled("\n$badge km/h", col, bold = false, relSize = 0.72f)
            } else {
                sb.appendStyled(badge, col, bold = true, relSize = 1.0f)
                sb.appendStyled("\n$label", col, bold = true, relSize = 0.78f)
            }
            return sb
        }

        // Thu thập danh sách thông số người dùng tự chọn cho HUD thu nhỏ (không ép về nhiệt độ nước)
        val items = mutableListOf<Triple<String, String, Int>>() // (giá trị gọn, nhãn ngắn, màu)

        if (prefs.miniShowSpeed) {
            val spd = lastData.speedKmh
            items.add(Triple(spd?.toString() ?: "--", "km/h", 0xFFE0F2FE.toInt()))
        }
        if (prefs.miniShowEct) {
            val ect = lastData.coolantTempC
            items.add(Triple(if (ect != null) "${ect}°" else "--°", "NƯỚC", ectColor(ect)))
        }
        if (prefs.miniShowVoltage) {
            val v = lastData.voltageV ?: com.fadil.obdhud.obd.FytSyuCanbusBridge.getFreshBatteryVolt()
            val vStr = v?.let { String.format(Locale.US, "%.1fV", it) } ?: "--V"
            items.add(Triple(vStr, "BÌNH", voltageColor(v)))
        }
        if (prefs.miniShowCvtOil) {
            val isCvt = lastData.customPidLabel.contains("CVT", ignoreCase = true) ||
                lastData.customPidLabel.contains("hộp số", ignoreCase = true)
            val isTempCustom = lastData.customPidUnit.contains("°C", ignoreCase = true) ||
                lastData.customPidUnit.equals("C", ignoreCase = true)
            val rawC = if (prefs.customPidConfig.enabled) {
                lastData.customPidValue?.takeUnless { isTempCustom && (it <= -39.5 || ((lastData.rpm ?: 0) <= 50 && it <= -35.0)) }
            } else null
            val oilC = lastData.oilTempC
            if (rawC != null) {
                val cCol = when {
                    isCvt && rawC >= 115.0 -> 0xFFFB7185.toInt()
                    isCvt && rawC >= 105.0 -> 0xFFFBBF24.toInt()
                    isCvt && rawC < 50.0 -> colCyan
                    else -> colCyan
                }
                items.add(Triple("${String.format(Locale.US, "%.0f", rawC)}°", if (isCvt) "CVT" else "DẦU", cCol))
            } else if (oilC != null) {
                val oilCol = when {
                    oilC >= 125.0 -> 0xFFFB7185.toInt()
                    oilC >= 115.0 -> 0xFFFBBF24.toInt()
                    oilC < 50.0 -> colCyan
                    else -> 0xFF86EFAC.toInt()
                }
                items.add(Triple("${String.format(Locale.US, "%.0f", oilC)}°", "DẦU", oilCol))
            } else {
                items.add(Triple("--°", "CVT", subColor))
            }
        }
        if (prefs.miniShowFuelLevel) {
            val fPct = lastData.fuelLevelPct
            val fCol = when {
                fPct == null -> subColor
                fPct <= 12 -> 0xFFFB7185.toInt()
                fPct <= 20 -> 0xFFFBBF24.toInt()
                else -> 0xFF38BDF8.toInt()
            }
            items.add(Triple(if (fPct != null) "${fPct}%" else "--%", "XĂNG", fCol))
        }
        if (prefs.miniShowRpm) {
            val rpm = lastData.rpm
            val rpmCol = if (rpm != null && rpm >= 3600) 0xFFFBBF24.toInt() else 0xFFF8FAFC.toInt()
            items.add(Triple(rpm?.toString() ?: "--", "RPM", rpmCol))
        }
        if (prefs.miniShowCoolingFan) {
            val fan = lastData.coolingFanPct
            val fanCol = if ((lastData.coolantTempC ?: 0) >= 100 && (fan ?: 0.0) < 5.0) 0xFFFB7185.toInt() else colCyan
            items.add(Triple(if (fan != null) "${String.format(Locale.US, "%.0f", fan)}%" else "--%", "QUẠT", fanCol))
        }
        if (prefs.miniShowLoad) {
            val load = lastData.engineLoadPct
            items.add(Triple(if (load != null) "${String.format(Locale.US, "%.0f", load)}%" else "--%", "TẢI", 0xFFF8FAFC.toInt()))
        }
        if (prefs.miniShowAltitudeSlope) {
            val alt = lastData.altitudeM
            val slope = lastData.slopePct
            val altStr = when {
                alt != null && slope != null -> "${alt}m ${String.format(Locale.US, "%+.0f%%", slope)}"
                alt != null -> "${alt}m"
                else -> "--m"
            }
            items.add(Triple(altStr, "ĐỘ CAO", colCyan))
        }

        if (items.isEmpty()) {
            sb.appendStyled("HUD", 0xFF38BDF8.toInt(), bold = true, relSize = 1.0f)
            sb.appendStyled("\nMỞ", subColor, bold = false, relSize = 0.78f)
            return sb
        }

        if (items.size == 1) {
            val (valStr, lbl, col) = items[0]
            val unitLbl = if (lbl == "km/h") "km/h" else lbl.lowercase(Locale("vi", "VN"))
            sb.appendStyled(valStr, col, bold = true, relSize = 1.08f)
            sb.appendStyled("\n$unitLbl", subColor, bold = false, relSize = 0.72f)
            return sb
        }

        // Đồng bộ cỡ chữ đồng đều trên cùng hàng HUD thu nhỏ (giá trị 1.0x, nhãn/đơn vị 0.82x)
        val valScale = 1.0f
        val unitScale = 0.82f
        items.forEachIndexed { idx, (valStr, lbl, col) ->
            if (idx > 0) sb.appendStyled(" · ", colSep, bold = false, relSize = unitScale)
            when (lbl) {
                "km/h" -> {
                    sb.appendStyled(valStr, col, bold = true, relSize = valScale)
                    sb.appendStyled(" km/h", subColor, bold = false, relSize = unitScale)
                }
                "NƯỚC" -> {
                    sb.appendStyled(valStr, col, bold = true, relSize = valScale)
                }
                "BÌNH" -> {
                    sb.appendStyled(valStr, col, bold = true, relSize = valScale)
                }
                "CVT", "DẦU" -> {
                    sb.appendStyled("${lbl.lowercase(Locale("vi", "VN"))} ", subColor, relSize = unitScale)
                    sb.appendStyled(valStr, col, bold = true, relSize = valScale)
                }
                "XĂNG" -> {
                    sb.appendStyled("⛽", subColor, relSize = unitScale)
                    sb.appendStyled(valStr, col, bold = true, relSize = valScale)
                }
                "RPM" -> {
                    sb.appendStyled(valStr, col, bold = true, relSize = valScale)
                    sb.appendStyled(" rpm", subColor, relSize = unitScale)
                }
                "QUẠT" -> {
                    sb.appendStyled("quạt ", subColor, relSize = unitScale)
                    sb.appendStyled(valStr, col, bold = true, relSize = valScale)
                }
                "TẢI" -> {
                    sb.appendStyled("tải ", subColor, relSize = unitScale)
                    sb.appendStyled(valStr, col, bold = true, relSize = valScale)
                }
                else -> {
                    sb.appendStyled("▲$valStr", col, bold = true, relSize = valScale)
                }
            }
        }
        return sb
    }

    /**
     * Chế độ Lái Nhàn (Đèn Giao Thông): chỉ hiển thị 3 thông tin đời thường dễ hiểu nhất
     * (Tốc độ • Quãng đường xăng còn đi được • Trạng thái xe Xanh/Vàng/Đỏ).
     */
    private fun buildSimpleBeginnerMetricsText(isHorizontal: Boolean): CharSequence {
        val sb = SpannableStringBuilder()
        val colMuted = 0xFF94A3B8.toInt()
        val colSep = 0xFF475569.toInt()
        val valScale = 1.0f
        val subScale = 0.82f

        val spdStr = lastData.speedKmh?.toString() ?: "--"
        if (!isHorizontal) sb.appendStyled("Tốc độ  ", colMuted, relSize = subScale)
        sb.appendStyled(spdStr, 0xFFE0F2FE.toInt(), bold = true, relSize = valScale)
        sb.appendStyled(" km/h", colMuted, bold = false, relSize = subScale)

        val fuelPct = lastData.fuelLevelPct
        if (fuelPct != null && fuelPct in 0..100) {
            val estKm = ((fuelPct / 100.0) * 32.0 / 0.072).toInt().coerceAtLeast(0)
            val fuelCol = when {
                estKm <= 35 -> 0xFFFB7185.toInt()
                estKm <= 65 -> 0xFFFBBF24.toInt()
                else -> 0xFF86EFAC.toInt()
            }
            sb.appendStyled(if (isHorizontal) "  ·  " else "\n", colSep, bold = false, relSize = subScale)
            sb.appendStyled("⛽ ~${estKm} km", fuelCol, bold = true, relSize = valScale)
        }

        val (statusText, statusCol) = when (lastData.alertLevel) {
            AlertLevel.DANGER -> "🔴 Dừng ngay!" to 0xFFFB7185.toInt()
            AlertLevel.WARNING -> "🟡 Cần để ý" to 0xFFFBBF24.toInt()
            else -> "🟢 Xe khỏe" to 0xFF4ADE80.toInt()
        }
        sb.appendStyled(if (isHorizontal) "  ·  " else "\n", colSep, bold = false, relSize = subScale)
        sb.appendStyled(statusText, statusCol, bold = true, relSize = valScale)
        if (prefs.isQuietModeActive()) {
            sb.appendStyled("  🤫", 0xFFC4B5FD.toInt(), bold = true, relSize = valScale)
        }
        val stopCount = prefs.getPendingStopReminders().size
        if (stopCount > 0) {
            sb.appendStyled("  🔔$stopCount", 0xFFFDE047.toInt(), bold = true, relSize = valScale)
        }
        return sb
    }

    private fun buildModernMetricsText(isHorizontal: Boolean): CharSequence {
        if (prefs.simpleBeginnerModeEnabled) {
            return buildSimpleBeginnerMetricsText(isHorizontal)
        }
        val sb = SpannableStringBuilder()
        val colValue = 0xFFF8FAFC.toInt()
        val colMuted = 0xFF94A3B8.toInt()
        val colSep = 0xFF475569.toInt()
        val colCyan = 0xFF7DD3FC.toInt()
        // Đồng bộ cỡ chữ toàn bộ HUD: mọi giá trị chính = 1.0x, mọi nhãn/đơn vị/dấu ngăn = 0.82x
        val valScale = 1.0f
        val subScale = 0.82f
        var count = 0

        fun addSep() {
            if (count > 0) {
                if (isHorizontal) {
                    sb.appendStyled("  ·  ", colSep, bold = true, relSize = subScale)
                } else {
                    sb.append("\n")
                }
            }
            count++
        }

        if (lastData.isOxproStandalone) {
            addSep()
            val spdStr = lastData.speedKmh?.toString() ?: "--"
            if (!isHorizontal) sb.appendStyled("Tốc độ  ", colMuted, relSize = subScale)
            sb.appendStyled(spdStr, 0xFFE0F2FE.toInt(), bold = true, relSize = valScale)
            sb.appendStyled(" km/h", colMuted, bold = false, relSize = subScale)
            if (lastData.headingVi.isNotBlank()) {
                sb.appendStyled(" ${lastData.headingVi}", colCyan, bold = true, relSize = subScale)
            }

            if (lastData.altitudeM != null) {
                addSep()
                if (!isHorizontal) sb.appendStyled("Độ cao  ", colMuted, relSize = subScale)
                sb.appendStyled("▲", colCyan, relSize = subScale)
                sb.appendStyled("${lastData.altitudeM}", colValue, bold = true, relSize = valScale)
                sb.appendStyled("m", colMuted, relSize = subScale)
                lastData.slopePct?.let {
                    val slpColor = if (abs(it) >= 7.0) 0xFFFBBF24.toInt() else colMuted
                    sb.appendStyled(String.format(Locale.US, " %+.0f%%", it), slpColor, bold = abs(it) >= 7.0, relSize = subScale)
                }
            }

            addSep()
            sb.appendStyled(if (isHorizontal) "Eco " else "Lái êm  ", colMuted, relSize = subScale)
            sb.appendStyled("${lastData.ecoScore}", ecoColor(lastData.ecoScore), bold = true, relSize = valScale)
            if (!isHorizontal) {
                sb.appendStyled("  ·  G ", colMuted, relSize = subScale)
                sb.appendStyled(String.format(Locale.US, "%.2f", lastData.gForce), colValue, bold = true, relSize = valScale)
            }

            lastData.headUnitTempC?.let { cpuT ->
                addSep()
                sb.appendStyled(if (isHorizontal) "CPU " else "Màn OXPRO  ", colMuted, relSize = subScale)
                val cpuCol = if (cpuT >= 75) 0xFFFBBF24.toInt() else colValue
                sb.appendStyled("$cpuT", cpuCol, bold = true, relSize = valScale)
                sb.appendStyled("°C", colMuted, relSize = subScale)
            }
            return sb
        }

        // Chấm trạng thái OBD2 siêu gọn ở đầu thanh ngang
        if (isHorizontal) {
            val (dotChar, dotCol) = when (lastState) {
                ConnectionState.CONNECTED -> "● " to 0xFF22C55E.toInt()
                ConnectionState.DEMO -> "◆ " to 0xFF38BDF8.toInt()
                else -> "○ " to 0xFF64748B.toInt()
            }
            sb.appendStyled(dotChar, dotCol, bold = true, relSize = subScale)
        }

        if (prefs.showEct) {
            addSep()
            if (!isHorizontal) sb.appendStyled("Nước  ", colMuted, relSize = subScale)
            val ect = lastData.coolantTempC
            sb.appendStyled(ect?.toString() ?: "--", ectColor(ect), bold = true, relSize = valScale)
            sb.appendStyled("°C", colMuted, relSize = subScale)
        }
        if (prefs.showVoltage) {
            addSep()
            if (!isHorizontal) sb.appendStyled("Ắc quy  ", colMuted, relSize = subScale)
            val v = lastData.voltageV ?: com.fadil.obdhud.obd.FytSyuCanbusBridge.getFreshBatteryVolt()
            val vStr = v?.let { String.format(Locale.US, "%.1f", it) } ?: "--"
            sb.appendStyled(vStr, voltageColor(v), bold = true, relSize = valScale)
            sb.appendStyled("V", colMuted, relSize = subScale)
        }
        // Đưa Dầu hộp số CVT / Dầu máy lên ngay hàng đầu (sau Nước & Điện áp)
        if (prefs.showCvtOil && (prefs.customPidConfig.enabled || lastData.oilTempC != null)) {
            val isCvt = lastData.customPidLabel.contains("CVT", ignoreCase = true) ||
                lastData.customPidLabel.contains("hộp số", ignoreCase = true)
            val isTempCustom = lastData.customPidUnit.contains("°C", ignoreCase = true) || lastData.customPidUnit.equals("C", ignoreCase = true)
            val rawC = if (prefs.customPidConfig.enabled) {
                lastData.customPidValue?.takeUnless { isTempCustom && (it <= -39.5 || ((lastData.rpm ?: 0) <= 50 && it <= -35.0)) }
            } else null
            val oilC = lastData.oilTempC
            if (rawC != null) {
                addSep()
                val labelShort = if (isCvt) "CVT" else lastData.customPidLabel.take(8)
                sb.appendStyled(if (isHorizontal) "$labelShort " else "$labelShort  ", colMuted, relSize = subScale)
                val cCol = when {
                    isCvt && rawC >= 115.0 -> 0xFFFB7185.toInt()
                    isCvt && rawC >= 105.0 -> 0xFFFBBF24.toInt()
                    isCvt && rawC < 50.0 -> 0xFF7DD3FC.toInt()
                    else -> colCyan
                }
                sb.appendStyled(String.format(Locale.US, "%.0f", rawC), cCol, bold = true, relSize = valScale)
                if (lastData.customPidUnit.isNotBlank()) {
                    sb.appendStyled(lastData.customPidUnit, colMuted, relSize = subScale)
                }
            }
            if (oilC != null && (rawC == null || !isHorizontal || oilC >= 105.0)) {
                addSep()
                val oilCol = when {
                    oilC >= 125.0 -> 0xFFFB7185.toInt()
                    oilC >= 115.0 -> 0xFFFBBF24.toInt()
                    oilC < 50.0 -> 0xFF7DD3FC.toInt()
                    else -> 0xFF86EFAC.toInt()
                }
                sb.appendStyled(if (isHorizontal) "Dầu " else "Dầu máy  ", colMuted, relSize = subScale)
                sb.appendStyled(String.format(Locale.US, "%.0f", oilC), oilCol, bold = true, relSize = valScale)
                sb.appendStyled("°C", colMuted, relSize = subScale)
            }
        }
        // Đưa Mức xăng % + Tầm chạy (~km) lên HUD nổi
        if (prefs.showFuelLevel) lastData.fuelLevelPct?.let { fPct ->
            addSep()
            val fCol = when {
                fPct <= 12 -> 0xFFFB7185.toInt()
                fPct <= 20 -> 0xFFFBBF24.toInt()
                else -> 0xFF38BDF8.toInt()
            }
            val estKm = ((fPct / 100.0) * 32.0 / 6.8 * 100.0).toInt().coerceAtLeast(0)
            sb.appendStyled(if (isHorizontal) "⛽" else "Xăng  ", colMuted, relSize = subScale)
            sb.appendStyled("${fPct}%", fCol, bold = true, relSize = valScale)
            if (estKm > 0) {
                sb.appendStyled(" ~${estKm}km", colMuted, relSize = subScale)
            }
        }
        // Hiện Quạt két nước khi quạt đang chạy hoặc máy nóng >= 95°C
        if (prefs.showCoolingFan) lastData.coolingFanPct?.let { fan ->
            if (fan >= 1.0 || (lastData.coolantTempC ?: 0) >= 95) {
                addSep()
                val fanCol = if ((lastData.coolantTempC ?: 0) >= 100 && fan < 5.0) 0xFFFB7185.toInt() else colCyan
                sb.appendStyled(if (isHorizontal) "Quạt " else "Quạt két  ", colMuted, relSize = subScale)
                sb.appendStyled(String.format(Locale.US, "%.0f%%", fan), fanCol, bold = true, relSize = valScale)
            }
        }
        if (prefs.showRpm) {
            addSep()
            if (!isHorizontal) sb.appendStyled("Vòng tua  ", colMuted, relSize = subScale)
            val rpm = lastData.rpm
            val rpmCol = if (rpm != null && rpm >= 3600) 0xFFFBBF24.toInt() else colValue
            sb.appendStyled(rpm?.toString() ?: "--", rpmCol, bold = true, relSize = valScale)
            sb.appendStyled(" rpm", colMuted, relSize = subScale)
        }
        if (prefs.showSpeed) {
            addSep()
            if (!isHorizontal) sb.appendStyled("Tốc độ  ", colMuted, relSize = subScale)
            val spd = lastData.speedKmh
            sb.appendStyled(spd?.toString() ?: "--", 0xFFE0F2FE.toInt(), bold = true, relSize = valScale)
            sb.appendStyled(" km/h", colMuted, bold = false, relSize = subScale)
        }
        if (prefs.showLoad) {
            addSep()
            sb.appendStyled(if (isHorizontal) "Tải " else "Tải máy  ", colMuted, relSize = subScale)
            val loadStr = lastData.engineLoadPct?.let { String.format(Locale.US, "%.0f", it) } ?: "--"
            sb.appendStyled(loadStr, colValue, bold = true, relSize = valScale)
            sb.appendStyled("%", colMuted, relSize = subScale)
        }
        if (prefs.showThrottle) {
            addSep()
            sb.appendStyled(if (isHorizontal) "Ga " else "Bướm ga  ", colMuted, relSize = subScale)
            val thrStr = lastData.throttlePct?.let { String.format(Locale.US, "%.0f", it) } ?: "--"
            sb.appendStyled(thrStr, colValue, bold = true, relSize = valScale)
            sb.appendStyled("%", colMuted, relSize = subScale)
        }
        if (prefs.showFuelTrim) {
            addSep()
            sb.appendStyled("FT ", colMuted, relSize = subScale)
            val stft = lastData.stftPct?.let { String.format(Locale.US, "%+.0f", it) } ?: "--"
            val ltft = lastData.ltftPct?.let { String.format(Locale.US, "%+.0f", it) } ?: "--"
            sb.appendStyled("$stft/$ltft", colValue, bold = true, relSize = valScale)
            sb.appendStyled("%", colMuted, relSize = subScale)
        }
        if (prefs.fuelEcoEnabled && prefs.showFuelEco) {
            addSep()
            if (!isHorizontal) sb.appendStyled("Xăng  ", colMuted, relSize = subScale)
            val f100 = lastData.instantFuelLPer100Km
            val fh = lastData.instantFuelLPerHour
            when {
                f100 != null -> {
                    sb.appendStyled(String.format(Locale.US, "%.1f", f100), colValue, bold = true, relSize = valScale)
                    sb.appendStyled("L", colMuted, relSize = subScale)
                }
                fh != null -> {
                    sb.appendStyled(String.format(Locale.US, "%.1f", fh), colValue, bold = true, relSize = valScale)
                    sb.appendStyled("L/h", colMuted, relSize = subScale)
                }
                else -> sb.appendStyled("--", colMuted, bold = true, relSize = valScale)
            }
            sb.appendStyled("  Eco ", colMuted, relSize = subScale)
            sb.appendStyled("${lastData.ecoScore}", ecoColor(lastData.ecoScore), bold = true, relSize = valScale)
        }
        if (prefs.altitudeSlopeEnabled && prefs.showAltitudeSlope && lastData.altitudeM != null) {
            addSep()
            if (!isHorizontal) sb.appendStyled("Độ cao  ", colMuted, relSize = subScale)
            sb.appendStyled("▲", colCyan, relSize = subScale)
            sb.appendStyled("${lastData.altitudeM}", colValue, bold = true, relSize = valScale)
            sb.appendStyled("m", colMuted, relSize = subScale)
            lastData.slopePct?.let {
                val slpColor = if (abs(it) >= 7.0) 0xFFFBBF24.toInt() else colMuted
                sb.appendStyled(String.format(Locale.US, " %+.0f%%", it), slpColor, bold = abs(it) >= 7.0, relSize = subScale)
            }
        }
        lastData.acPressureKpa?.let { acKpa ->
            val acAbnormal = acKpa < 180.0 || acKpa >= 2400.0
            if (!isHorizontal || acAbnormal) {
                addSep()
                val acCol = if (acAbnormal) 0xFFFB7185.toInt() else colCyan
                sb.appendStyled(if (isHorizontal) "❄️ " else "Gas A/C  ", colMuted, relSize = subScale)
                sb.appendStyled(String.format(Locale.US, "%.0f", acKpa), acCol, bold = true, relSize = valScale)
                sb.appendStyled("kPa", colMuted, relSize = subScale)
            }
        }

        if (count == 0) {
            sb.appendStyled("Nhấn giữ để cài đặt", colMuted, relSize = subScale)
        }
        return sb
    }
}
