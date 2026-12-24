package com.fadil.obdhud.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.fadil.obdhud.R
import com.fadil.obdhud.assistant.AlwaysOnVoiceWatcher
import com.fadil.obdhud.data.AlertLevel
import com.fadil.obdhud.data.ConnectionState
import com.fadil.obdhud.data.DriveMood
import com.fadil.obdhud.data.HudStyle
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.assistant.GeminiWebViewActivity
import com.fadil.obdhud.service.ObdForegroundService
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
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var expandedContainer: LinearLayout? = null
    private var collapsedContainer: View? = null
    private var collapsedBubble: TextView? = null
    private var btnMicContainer: View? = null
    private var btnMicIcon: ImageView? = null
    private var micVoiceWaveView: MicVoiceWaveView? = null
    private var bubbleMicBadge: ImageView? = null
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
    private var voiceIsListening: Boolean = false
    private var voiceUntilMs: Long = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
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

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun show(): Boolean {
        if (rootView != null) return true
        if (!Settings.canDrawOverlays(context)) return false

        val view = LayoutInflater.from(context).inflate(R.layout.overlay_obd_hud, null)
        expandedContainer = view.findViewById(R.id.overlayExpandedContainer)
        collapsedContainer = view.findViewById(R.id.overlayCollapsedContainer)
        collapsedBubble = view.findViewById(R.id.overlayCollapsedBubble)
        bubbleMicBadge = view.findViewById(R.id.tvBubbleMicBadge)
        tvHeaderStatus = view.findViewById(R.id.tvOverlayStatus)
        tvMetricsBody = view.findViewById(R.id.tvOverlayMetrics)
        tvAlertBanner = view.findViewById(R.id.tvOverlayAlert)
        val btnMic = view.findViewById<View>(R.id.btnOverlayMic)
        btnMicContainer = btnMic
        btnMicIcon = view.findViewById(R.id.ivOverlayMicIcon)
        micVoiceWaveView = view.findViewById(R.id.micVoiceWave)

        isCollapsed = prefs.hudStyle == HudStyle.BUBBLE_ONLY || prefs.smartAutoHudEnabled

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val dm = context.resources.displayMetrics
        val maxSafeX = (dm.widthPixels - dpToPx(56)).coerceAtLeast(0)
        val maxSafeY = (dm.heightPixels - dpToPx(56)).coerceAtLeast(0)
        val clampedX = prefs.overlayX.coerceIn(0, maxSafeX)
        val clampedY = prefs.overlayY.coerceIn(0, maxSafeY)
        if (clampedX != prefs.overlayX) prefs.overlayX = clampedX
        if (clampedY != prefs.overlayY) prefs.overlayY = clampedY

        val initialWindowY = if (isCollapsed) {
            maxOf(clampedY, computeMinBubbleTopY()).coerceIn(0, maxSafeY)
        } else {
            clampedY
        }
        lastShowingBubble = isCollapsed

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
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
        val added = runCatching { windowManager.addView(view, params) }.isSuccess
        if (!added) {
            btnMicIcon = null
            micVoiceWaveView = null
            bubbleMicBadge = null
            return false
        }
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

        applyStyleAndRender()
        startHudFxLoop()
        return true
    }

    fun hide() {
        stopHudFxLoop()
        rootView?.let { v -> runCatching { windowManager.removeView(v) } }
        rootView = null
        layoutParams = null
        lastShowingBubble = null
        btnMicIcon = null
        micVoiceWaveView = null
        bubbleMicBadge = null
        expandedBgDrawable = null
        bubbleBgDrawable = null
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
            background = null
        }
    }

    fun showTripGoodbyeCard(summaryText: String, durationMs: Long = 8000L) {
        goodbyeCardText = summaryText
        goodbyeUntilMs = System.currentTimeMillis() + durationMs
        if (rootView != null) applyStyleAndRender()
    }

    fun showVoiceCard(header: String, body: String, isListening: Boolean, durationMs: Long = 7000L) {
        voiceHeaderText = header
        voiceBodyText = body
        voiceIsListening = isListening
        voiceUntilMs = System.currentTimeMillis() + durationMs
        if (rootView == null) show() else applyStyleAndRender()
    }

    fun clearVoiceCard() {
        voiceHeaderText = null
        voiceBodyText = null
        voiceIsListening = false
        voiceUntilMs = 0L
        if (rootView != null) applyStyleAndRender()
    }

    fun refreshPreferences() {
        isCollapsed = prefs.hudStyle == HudStyle.BUBBLE_ONLY || prefs.smartAutoHudEnabled
        if (rootView != null) applyStyleAndRender()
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
                        if (isDragging || abs(dx) > 8 || abs(dy) > 8) {
                            isDragging = true
                            val dm = context.resources.displayMetrics
                            val minY = 0
                            val w = root.width.coerceAtLeast(dpToPx(48))
                            val h = root.height.coerceAtLeast(dpToPx(48))
                            val maxX = (dm.widthPixels - w).coerceAtLeast(0)
                            val maxY = (dm.heightPixels - h).coerceAtLeast(minY)
                            params.x = (initialX + dx).coerceIn(0, maxX)
                            params.y = (initialY + dy).coerceIn(minY, maxY)
                            runCatching { windowManager.updateViewLayout(root, params) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (isDragging) {
                            prefs.overlayX = params.x
                            prefs.overlayY = params.y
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
        val maxY = (dm.heightPixels - dpToPx(48)).coerceAtLeast(0)
        val targetY = if (showingBubble) {
            maxOf(prefs.overlayY, computeMinBubbleTopY()).coerceIn(0, maxY)
        } else {
            prefs.overlayY.coerceIn(0, maxY)
        }
        if (params.y != targetY) {
            params.y = targetY
            runCatching { windowManager.updateViewLayout(view, params) }
        }
    }

    private fun isNightHour(): Boolean {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return hour >= 18 || hour < 6
    }

    private fun applyStyleAndRender() {
        var alphaFloat = prefs.overlayAlphaPercent / 100f
        if (prefs.nightDimmingEnabled && isNightHour() && lastData.alertLevel == AlertLevel.NORMAL) {
            alphaFloat = (alphaFloat * 0.78f).coerceAtLeast(0.35f)
        }
        val fontSp = prefs.overlayFontSp.toFloat()

        rootView?.alpha = alphaFloat
        renderMicIndicator()
        tvMetricsBody?.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSp)
        collapsedBubble?.setTextSize(TypedValue.COMPLEX_UNIT_SP, (fontSp - 1f).coerceAtLeast(11f))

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
            voiceHeaderText = null
            voiceBodyText = null
            voiceIsListening = false
        }
        if (voiceActive) {
            syncBubbleWindowY(false)
            collapsedContainer?.visibility = View.GONE
            expandedContainer?.visibility = View.VISIBLE
            expandedBgDrawable?.setVisualMode(
                if (voiceIsListening) HudGlowBorderDrawable.VisualMode.VOICE_LISTENING
                else HudGlowBorderDrawable.VisualMode.VOICE_REPLY
            )
            tvHeaderStatus?.visibility = View.VISIBLE
            tvHeaderStatus?.text = voiceHeaderText ?: "🚘 Fadil"
            tvMetricsBody?.maxWidth = dpToPx(420)
            tvMetricsBody?.maxLines = 4
            tvMetricsBody?.ellipsize = TextUtils.TruncateAt.END
            tvMetricsBody?.text = voiceBodyText ?: ""
            tvAlertBanner?.visibility = View.GONE
            return
        }

        val goodbyeActive = goodbyeCardText != null && System.currentTimeMillis() < goodbyeUntilMs
        if (!goodbyeActive && goodbyeCardText != null) {
            goodbyeCardText = null
        }
        if (goodbyeActive) {
            syncBubbleWindowY(false)
            collapsedContainer?.visibility = View.GONE
            expandedContainer?.visibility = View.VISIBLE
            expandedBgDrawable?.setVisualMode(HudGlowBorderDrawable.VisualMode.GOODBYE)
            tvHeaderStatus?.visibility = View.VISIBLE
            tvHeaderStatus?.text = "◆ TỔNG KẾT CHUYẾN ĐI (Tự ẩn sau 8s)"
            tvMetricsBody?.text = goodbyeCardText ?: ""
            tvAlertBanner?.visibility = View.GONE
            return
        }

        // Smart Auto-HUD: bình thường tự thu gọn thành nút tròn, có cảnh báo tự bung rộng nổi bật
        if (prefs.smartAutoHudEnabled && !userManuallyExpanded) {
            isCollapsed = (lastData.alertLevel == AlertLevel.NORMAL)
        }

        syncBubbleWindowY(isCollapsed)
        if (isCollapsed) {
            expandedContainer?.visibility = View.GONE
            collapsedContainer?.visibility = View.VISIBLE
            val ectStr = lastData.coolantTempC?.let { "${it}°" }
                ?: if (lastData.isOxproStandalone) {
                    val spd = lastData.speedKmh
                    when {
                        spd != null && spd > 0 -> "$spd"
                        lastData.headUnitTempC != null -> "${lastData.headUnitTempC}°"
                        else -> "GPS"
                    }
                } else "--" 
            collapsedBubble?.text = ectStr
            bubbleBgDrawable?.setVisualMode(normalVisualMode)
        } else {
            collapsedContainer?.visibility = View.GONE
            expandedContainer?.visibility = View.VISIBLE
            expandedBgDrawable?.setVisualMode(normalVisualMode)

            val isHorizontal = prefs.hudStyle == HudStyle.HORIZONTAL_BAR
            val dot = when (lastState) {
                ConnectionState.CONNECTED -> "●"
                ConnectionState.DEMO -> "◆"
                else -> "○"
            }

            if (isHorizontal) {
                tvHeaderStatus?.visibility = View.GONE
            } else {
                tvHeaderStatus?.visibility = View.VISIBLE
                tvHeaderStatus?.text = if (lastData.isOxproStandalone) "📡 OXPRO" else "$dot ${lastState.labelVi}"
            }

            val items = mutableListOf<String>()
            if (lastData.isOxproStandalone) {
                val spdStr = lastData.speedKmh?.let { "$it km/h" } ?: "-- km/h"
                val headStr = if (lastData.headingVi.isNotBlank()) " ${lastData.headingVi}" else ""
                items.add(if (isHorizontal) "📡 $spdStr$headStr" else "GPS: $spdStr$headStr")
                if (lastData.altitudeM != null) {
                    val slp = lastData.slopePct?.let { String.format(Locale.US, " %+.1f%%", it) } ?: ""
                    items.add(if (isHorizontal) "▲${lastData.altitudeM}m$slp" else "Độ cao: ${lastData.altitudeM}m$slp")
                }
                items.add(if (isHorizontal) "Eco ${lastData.ecoScore}" else "Lái êm: Eco ${lastData.ecoScore} • G ${String.format(Locale.US, "%.2f", lastData.gForce)}")
                lastData.headUnitTempC?.let {
                    items.add(if (isHorizontal) "CPU ${it}°C" else "Màn OXPRO: ${it}°C")
                }
            } else {
            if (isHorizontal) items.add(dot)
            if (prefs.showEct) {
                val ect = lastData.coolantTempC?.let { "${it}°C" } ?: "--°C"
                items.add(if (isHorizontal) ect else "Nước: $ect")
            }
            if (prefs.showVoltage) {
                val volt = lastData.voltageV?.let { String.format(Locale.US, "%.1fV", it) } ?: "--V"
                items.add(if (isHorizontal) volt else "Áp: $volt")
            }
            if (prefs.showRpm) {
                val rpm = lastData.rpm?.toString() ?: "--"
                items.add(if (isHorizontal) "${rpm}rpm" else "RPM: $rpm")
            }
            if (prefs.showSpeed) {
                val spd = lastData.speedKmh?.let { "$it km/h" } ?: "--"
                items.add(if (isHorizontal) spd else "Tốc: $spd")
            }
            if (prefs.showLoad) {
                val load = lastData.engineLoadPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--%"
                items.add(if (isHorizontal) "Tải $load" else "Tải: $load")
            }
            if (prefs.showThrottle) {
                val thr = lastData.throttlePct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--%"
                items.add(if (isHorizontal) "Ga $thr" else "Ga: $thr")
            }
            if (prefs.showFuelTrim) {
                val stft = lastData.stftPct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"
                val ltft = lastData.ltftPct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"
                items.add("FT: $stft/$ltft")
            }
            if (prefs.fuelEcoEnabled && prefs.showFuelEco) {
                val fuelStr = lastData.instantFuelLPer100Km?.let {
                    String.format(Locale.US, "%.1fL/100", it)
                } ?: lastData.instantFuelLPerHour?.let {
                    String.format(Locale.US, "%.1fL/h", it)
                } ?: "--"
                items.add(if (isHorizontal) "$fuelStr • Eco${lastData.ecoScore}" else "Xăng: $fuelStr (Eco ${lastData.ecoScore})")
            }
            if (prefs.altitudeSlopeEnabled && prefs.showAltitudeSlope && lastData.altitudeM != null) {
                val alt = "${lastData.altitudeM}m"
                val slp = lastData.slopePct?.let { String.format(Locale.US, " %+.1f%%", it) } ?: ""
                items.add(if (isHorizontal) "▲$alt$slp" else "Độ cao: $alt$slp")
            }
            if (prefs.customPidConfig.enabled) {
                val cVal = lastData.customPidValue?.let {
                    String.format(Locale.US, "%.0f%s", it, lastData.customPidUnit)
                } ?: "--"
                items.add("${lastData.customPidLabel.take(8)}: $cVal")
            }
            }

            tvMetricsBody?.maxWidth = Int.MAX_VALUE
            tvMetricsBody?.maxLines = 8
            tvMetricsBody?.ellipsize = null
            tvMetricsBody?.text = if (items.isEmpty()) {
                "Nhấn giữ để cài đặt"
            } else if (isHorizontal) {
                items.joinToString("  │  ")
            } else {
                items.joinToString("\n")
            }

            if (lastData.activeAlertText.isNotBlank()) {
                tvAlertBanner?.visibility = View.VISIBLE
                tvAlertBanner?.text = "⚠ ${lastData.activeAlertText}"
            } else {
                tvAlertBanner?.visibility = View.GONE
            }
        }
    }
}
