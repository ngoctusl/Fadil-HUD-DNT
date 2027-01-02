package com.fadil.obdhud.data

import android.content.Context
import android.content.SharedPreferences

class PrefsManager(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("fadil_obd_hud_prefs", Context.MODE_PRIVATE)

    // --- Kết nối ---
    var connectionMode: ConnectionMode
        get() = runCatching {
            ConnectionMode.valueOf(prefs.getString(KEY_CONN_MODE, ConnectionMode.BLUETOOTH_SPP.name) ?: ConnectionMode.BLUETOOTH_SPP.name)
        }.getOrDefault(ConnectionMode.BLUETOOTH_SPP)
        set(value) = prefs.edit().putString(KEY_CONN_MODE, value.name).apply()

    var btDeviceAddress: String
        get() = prefs.getString(KEY_BT_ADDRESS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BT_ADDRESS, value).apply()

    var btDeviceName: String
        get() = prefs.getString(KEY_BT_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BT_NAME, value).apply()

    var wifiHost: String
        get() = prefs.getString(KEY_WIFI_HOST, "192.168.0.10") ?: "192.168.0.10"
        set(value) = prefs.edit().putString(KEY_WIFI_HOST, value.trim()).apply()

    var wifiPort: Int
        get() = prefs.getInt(KEY_WIFI_PORT, 35000)
        set(value) = prefs.edit().putInt(KEY_WIFI_PORT, value).apply()

    var obdProtocol: ObdProtocol
        get() = runCatching {
            ObdProtocol.valueOf(prefs.getString(KEY_PROTOCOL, ObdProtocol.AUTO.name) ?: ObdProtocol.AUTO.name)
        }.getOrDefault(ObdProtocol.AUTO)
        set(value) = prefs.edit().putString(KEY_PROTOCOL, value.name).apply()

    var pollDelayMs: Long
        get() = prefs.getLong(KEY_POLL_DELAY_MS, 95L).coerceIn(50L, 500L)
        set(value) = prefs.edit().putLong(KEY_POLL_DELAY_MS, value.coerceIn(50L, 500L)).apply()

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean(KEY_AUTO_BOOT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_BOOT, value).apply()

    var silentAutoStartHideUi: Boolean
        get() = prefs.getBoolean(KEY_SILENT_AUTO_START_HIDE_UI, true)
        set(value) = prefs.edit().putBoolean(KEY_SILENT_AUTO_START_HIDE_UI, value).apply()

    var autoConnectOnLaunch: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONNECT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CONNECT, value).apply()

    // --- Cửa sổ nổi (Floating Overlay) ---
    var hudStyle: HudStyle
        get() = runCatching {
            HudStyle.valueOf(prefs.getString(KEY_HUD_STYLE, HudStyle.HORIZONTAL_BAR.name) ?: HudStyle.HORIZONTAL_BAR.name)
        }.getOrDefault(HudStyle.HORIZONTAL_BAR)
        set(value) = prefs.edit().putString(KEY_HUD_STYLE, value.name).apply()

    var nightDimmingEnabled: Boolean
        get() = prefs.getBoolean(KEY_NIGHT_DIM, true)
        set(value) = prefs.edit().putBoolean(KEY_NIGHT_DIM, value).apply()

    /** Chế độ Lái Nhàn (Đèn Giao Thông): ẩn số kỹ thuật, nói tiếng Việt đời thường cho người không rành xe & hay quên. */
    var simpleBeginnerModeEnabled: Boolean
        get() = prefs.getBoolean(KEY_SIMPLE_BEGINNER_MODE, true)
        set(value) = prefs.edit().putBoolean(KEY_SIMPLE_BEGINNER_MODE, value).apply()

    /** Mốc thời gian lần gần nhất kiểm tra/bơm áp suất lốp (nhắc lại sau mỗi 14 ngày). */
    var lastTireCheckMs: Long
        get() = prefs.getLong(KEY_LAST_TIRE_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_TIRE_CHECK_MS, value).apply()

    /** Danh sách việc cần nhắc lúc dừng xe tắt máy (mỗi dòng 1 mục). */
    var pendingStopRemindersRaw: String
        get() = prefs.getString(KEY_PENDING_STOP_REMINDERS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PENDING_STOP_REMINDERS, value).apply()

    fun addStopReminder(item: String) {
        val clean = item.trim().replace("\n", " ")
        if (clean.isBlank()) return
        val existing = getPendingStopReminders().toMutableList()
        if (existing.none { it.equals(clean, ignoreCase = true) }) {
            existing.add(clean)
        }
        pendingStopRemindersRaw = existing.takeLast(5).joinToString("\n")
    }

    fun getPendingStopReminders(): List<String> =
        pendingStopRemindersRaw.lines().map { it.trim() }.filter { it.isNotBlank() }

    fun consumeAllStopReminders(): List<String> {
        val list = getPendingStopReminders()
        if (list.isNotEmpty()) pendingStopRemindersRaw = ""
        return list
    }

    /** Số điện thoại người thân (gọi 1 chạm trong Sổ cứu hộ nhanh). */
    var emergencyContactPhone: String
        get() = prefs.getString(KEY_EMERGENCY_CONTACT_PHONE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_EMERGENCY_CONTACT_PHONE, value.trim()).apply()

    /** Số điện thoại gara / thợ quen (gọi 1 chạm trong Sổ cứu hộ nhanh). */
    var favoriteGaragePhone: String
        get() = prefs.getString(KEY_FAVORITE_GARAGE_PHONE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FAVORITE_GARAGE_PHONE, value.trim()).apply()

    /** Đã ẩn hoặc hoàn tất thẻ Thiết lập nhanh 60 giây cho người mới lái. */
    var quickSetupDismissed: Boolean
        get() = prefs.getBoolean(KEY_QUICK_SETUP_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_QUICK_SETUP_DISMISSED, value).apply()

    /** Mốc thời gian bắt đầu bấm giờ gửi xe (ms). */
    var parkedTimerStartMs: Long
        get() = prefs.getLong(KEY_PARKED_TIMER_START_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_PARKED_TIMER_START_MS, value).apply()

    /** Nhấn mạnh nhắc kiểm tra trẻ nhỏ / đồ đạc hàng ghế sau vào khung giờ đưa đón. */
    var childBackseatReminderEnabled: Boolean
        get() = prefs.getBoolean(KEY_CHILD_BACKSEAT_REMINDER, true)
        set(value) = prefs.edit().putBoolean(KEY_CHILD_BACKSEAT_REMINDER, value).apply()

    /** Mốc thời gian hết hạn chế độ Yên tĩnh tạm thời (vd: chở bé ngủ 60 phút; vẫn giữ cảnh báo khẩn cấp DANGER). */
    var quietUntilMs: Long
        get() = prefs.getLong(KEY_QUIET_UNTIL_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_QUIET_UNTIL_MS, value).apply()

    fun isQuietModeActive(nowMs: Long = System.currentTimeMillis()): Boolean =
        quietUntilMs > nowMs

    /** Mã số khung VIN 17 ký tự đọc tự động qua OBD2 Mode 09 02 (nếu adapter/ECU hỗ trợ). */
    var detectedVin: String
        get() = prefs.getString(KEY_DETECTED_VIN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DETECTED_VIN, value.trim().uppercase()).apply()

    /** ID hồ sơ xe đang chọn trong Thư viện xe offline (mặc định VinFast Fadil). */
    var selectedCarId: String
        get() = prefs.getString(KEY_SELECTED_CAR_ID, "vinfast_fadil") ?: "vinfast_fadil"
        set(value) = prefs.edit().putString(KEY_SELECTED_CAR_ID, value.trim()).apply()

    // --- Viền LED 4 cạnh màn hình (Cảnh báo + Nháy theo nhạc) v2.6.0 ---
    var edgeLedEnabled: Boolean
        get() = prefs.getBoolean(KEY_EDGE_LED_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_EDGE_LED_ENABLED, value).apply()

    var edgeLedMode: EdgeLedMode
        get() = runCatching {
            EdgeLedMode.valueOf(prefs.getString(KEY_EDGE_LED_MODE, EdgeLedMode.MUSIC_REACTIVE.name) ?: EdgeLedMode.MUSIC_REACTIVE.name)
        }.getOrDefault(EdgeLedMode.MUSIC_REACTIVE)
        set(value) = prefs.edit().putString(KEY_EDGE_LED_MODE, value.name).apply()

    var edgeLedThicknessDp: Int
        get() = prefs.getInt(KEY_EDGE_LED_THICKNESS, 7).coerceIn(3, 14)
        set(value) = prefs.edit().putInt(KEY_EDGE_LED_THICKNESS, value.coerceIn(3, 14)).apply()

    var edgeLedBrightnessPct: Int
        get() = prefs.getInt(KEY_EDGE_LED_BRIGHTNESS, 80).coerceIn(25, 300)
        set(value) = prefs.edit().putInt(KEY_EDGE_LED_BRIGHTNESS, value.coerceIn(25, 300)).apply()

    var edgeLedBrightRgbPct: Int
        get() = prefs.getInt(KEY_EDGE_LED_BRIGHT_RGB, 100).coerceIn(25, 300)
        set(value) = prefs.edit().putInt(KEY_EDGE_LED_BRIGHT_RGB, value.coerceIn(25, 300)).apply()

    var edgeLedBrightEqPct: Int
        get() = prefs.getInt(KEY_EDGE_LED_BRIGHT_EQ, 100).coerceIn(25, 300)
        set(value) = prefs.edit().putInt(KEY_EDGE_LED_BRIGHT_EQ, value.coerceIn(25, 300)).apply()

    var edgeLedBrightWavePct: Int
        get() = prefs.getInt(KEY_EDGE_LED_BRIGHT_WAVE, 100).coerceIn(25, 300)
        set(value) = prefs.edit().putInt(KEY_EDGE_LED_BRIGHT_WAVE, value.coerceIn(25, 300)).apply()

    var edgeLedBrightAuroraPct: Int
        get() = prefs.getInt(KEY_EDGE_LED_BRIGHT_AURORA, 100).coerceIn(25, 300)
        set(value) = prefs.edit().putInt(KEY_EDGE_LED_BRIGHT_AURORA, value.coerceIn(25, 300)).apply()

    var edgeLedBrightCometPct: Int
        get() = prefs.getInt(KEY_EDGE_LED_BRIGHT_COMET, 100).coerceIn(25, 300)
        set(value) = prefs.edit().putInt(KEY_EDGE_LED_BRIGHT_COMET, value.coerceIn(25, 300)).apply()

    var edgeLedBrightEnginePct: Int
        get() = prefs.getInt(KEY_EDGE_LED_BRIGHT_ENGINE, 100).coerceIn(25, 300)
        set(value) = prefs.edit().putInt(KEY_EDGE_LED_BRIGHT_ENGINE, value.coerceIn(25, 300)).apply()

    fun getEdgeLedModeBrightnessMap(): Map<EdgeLedMode, Int> = mapOf(
        EdgeLedMode.MUSIC_REACTIVE to edgeLedBrightRgbPct,
        EdgeLedMode.MUSIC_EQ_OVERLAY to edgeLedBrightEqPct,
        EdgeLedMode.MUSIC_WAVE_OVERLAY to edgeLedBrightWavePct,
        EdgeLedMode.VIP_AURORA_PULSE to edgeLedBrightAuroraPct,
        EdgeLedMode.VIP_STROBE_BEAM to edgeLedBrightCometPct,
        EdgeLedMode.ENGINE_AMBIENT to edgeLedBrightEnginePct
    )

    var edgeLedAutoCycle: Boolean
        get() = prefs.getBoolean(KEY_EDGE_LED_AUTO_CYCLE, false)
        set(value) = prefs.edit().putBoolean(KEY_EDGE_LED_AUTO_CYCLE, value).apply()

    var edgeLedAutoCycleSec: Int
        get() = prefs.getInt(KEY_EDGE_LED_AUTO_CYCLE_SEC, 30).coerceIn(10, 120)
        set(value) = prefs.edit().putInt(KEY_EDGE_LED_AUTO_CYCLE_SEC, value.coerceIn(10, 120)).apply()

    var edgeLedComboEnabled: Boolean
        get() = prefs.getBoolean(KEY_EDGE_LED_COMBO_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_EDGE_LED_COMBO_ENABLED, value).apply()

    var edgeLedSelectedModes: List<EdgeLedMode>
        get() {
            val raw = prefs.getString(KEY_EDGE_LED_SELECTED_MODES, null)
            if (raw.isNullOrBlank()) {
                return listOf(
                    EdgeLedMode.MUSIC_REACTIVE,
                    EdgeLedMode.MUSIC_EQ_OVERLAY
                )
            }
            val parsed = raw.split(',').mapNotNull { token ->
                runCatching { EdgeLedMode.valueOf(token.trim()) }.getOrNull()
            }.distinct()
            return parsed.ifEmpty { listOf(edgeLedMode) }
        }
        set(value) {
            val csv = value.distinct().joinToString(",") { it.name }
            prefs.edit().putString(KEY_EDGE_LED_SELECTED_MODES, csv).apply()
        }

    fun usesAnyMusicAudio(): Boolean {
        if (edgeLedMode.usesMusicAudio) return true
        if (edgeLedAutoCycle || edgeLedComboEnabled) {
            return edgeLedSelectedModes.any { it.usesMusicAudio }
        }
        return false
    }

    var overlayX: Int
        get() = prefs.getInt(KEY_OVERLAY_X, 24)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_X, value).apply()

    var overlayY: Int
        get() = prefs.getInt(KEY_OVERLAY_Y, 96)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_Y, value).apply()

    var miniOverlayX: Int
        get() = if (prefs.contains(KEY_MINI_OVERLAY_X)) prefs.getInt(KEY_MINI_OVERLAY_X, overlayX) else overlayX
        set(value) = prefs.edit().putInt(KEY_MINI_OVERLAY_X, value).apply()

    var miniOverlayY: Int
        get() = if (prefs.contains(KEY_MINI_OVERLAY_Y)) prefs.getInt(KEY_MINI_OVERLAY_Y, overlayY) else overlayY
        set(value) = prefs.edit().putInt(KEY_MINI_OVERLAY_Y, value).apply()

    var overlayAlphaPercent: Int
        get() = prefs.getInt(KEY_OVERLAY_ALPHA, 86).coerceIn(30, 100)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_ALPHA, value.coerceIn(30, 100)).apply()

    var overlayFontSp: Int
        get() = prefs.getInt(KEY_OVERLAY_FONT_SP, 15).coerceIn(11, 72)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_FONT_SP, value.coerceIn(11, 72)).apply()

    var overlayOnTopOfVietmapEnabled: Boolean
        get() = prefs.getBoolean(KEY_OVERLAY_ON_TOP_VIETMAP, true)
        set(value) = prefs.edit().putBoolean(KEY_OVERLAY_ON_TOP_VIETMAP, value).apply()

    var showEct: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ECT, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_ECT, value).apply()

    var showVoltage: Boolean
        get() = prefs.getBoolean(KEY_SHOW_VOLT, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_VOLT, value).apply()

    var showRpm: Boolean
        get() = prefs.getBoolean(KEY_SHOW_RPM, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_RPM, value).apply()

    var showSpeed: Boolean
        get() = prefs.getBoolean(KEY_SHOW_SPEED, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_SPEED, value).apply()

    var showLoad: Boolean
        get() = prefs.getBoolean(KEY_SHOW_LOAD, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_LOAD, value).apply()

    var showThrottle: Boolean
        get() = prefs.getBoolean(KEY_SHOW_THROTTLE, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_THROTTLE, value).apply()

    var showFuelTrim: Boolean
        get() = prefs.getBoolean(KEY_SHOW_FUEL_TRIM, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_FUEL_TRIM, value).apply()

    var showFuelEco: Boolean
        get() = prefs.getBoolean(KEY_SHOW_FUEL_ECO, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_FUEL_ECO, value).apply()

    var showAltitudeSlope: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ALT_SLOPE, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_ALT_SLOPE, value).apply()

    var showCvtOil: Boolean
        get() = prefs.getBoolean(KEY_SHOW_CVT_OIL, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_CVT_OIL, value).apply()

    var showFuelLevel: Boolean
        get() = prefs.getBoolean(KEY_SHOW_FUEL_LEVEL, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_FUEL_LEVEL, value).apply()

    var showCoolingFan: Boolean
        get() = prefs.getBoolean(KEY_SHOW_COOLING_FAN, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_COOLING_FAN, value).apply()

    // --- Cấu hình riêng cho Màn hình HUD Thu Nhỏ (tách biệt hoàn toàn HUD đầy đủ) ---
    var miniOverlayAlphaPercent: Int
        get() = prefs.getInt(KEY_MINI_OVERLAY_ALPHA, overlayAlphaPercent).coerceIn(30, 100)
        set(value) = prefs.edit().putInt(KEY_MINI_OVERLAY_ALPHA, value.coerceIn(30, 100)).apply()

    var miniWidgetScalePercent: Int
        get() = prefs.getInt(KEY_MINI_WIDGET_SCALE, widgetScalePercent).coerceIn(60, 480)
        set(value) = prefs.edit().putInt(KEY_MINI_WIDGET_SCALE, value.coerceIn(60, 480)).apply()

    var miniOverlayFontSp: Int
        get() = prefs.getInt(KEY_MINI_OVERLAY_FONT_SP, (overlayFontSp - 1).coerceIn(9, 72)).coerceIn(9, 72)
        set(value) = prefs.edit().putInt(KEY_MINI_OVERLAY_FONT_SP, value.coerceIn(9, 72)).apply()

    var miniShowEct: Boolean
        get() = prefs.getBoolean(KEY_MINI_SHOW_ECT, true)
        set(value) = prefs.edit().putBoolean(KEY_MINI_SHOW_ECT, value).apply()

    var miniShowVoltage: Boolean
        get() = prefs.getBoolean(KEY_MINI_SHOW_VOLT, false)
        set(value) = prefs.edit().putBoolean(KEY_MINI_SHOW_VOLT, value).apply()

    var miniShowSpeed: Boolean
        get() = prefs.getBoolean(KEY_MINI_SHOW_SPEED, false)
        set(value) = prefs.edit().putBoolean(KEY_MINI_SHOW_SPEED, value).apply()

    var miniShowRpm: Boolean
        get() = prefs.getBoolean(KEY_MINI_SHOW_RPM, false)
        set(value) = prefs.edit().putBoolean(KEY_MINI_SHOW_RPM, value).apply()

    var miniShowCvtOil: Boolean
        get() = prefs.getBoolean(KEY_MINI_SHOW_CVT_OIL, false)
        set(value) = prefs.edit().putBoolean(KEY_MINI_SHOW_CVT_OIL, value).apply()

    var miniShowFuelLevel: Boolean
        get() = prefs.getBoolean(KEY_MINI_SHOW_FUEL_LEVEL, false)
        set(value) = prefs.edit().putBoolean(KEY_MINI_SHOW_FUEL_LEVEL, value).apply()

    var miniShowCoolingFan: Boolean
        get() = prefs.getBoolean(KEY_MINI_SHOW_COOLING_FAN, false)
        set(value) = prefs.edit().putBoolean(KEY_MINI_SHOW_COOLING_FAN, value).apply()

    var miniShowLoad: Boolean
        get() = prefs.getBoolean(KEY_MINI_SHOW_LOAD, false)
        set(value) = prefs.edit().putBoolean(KEY_MINI_SHOW_LOAD, value).apply()

    var miniShowAltitudeSlope: Boolean
        get() = prefs.getBoolean(KEY_MINI_SHOW_ALT_SLOPE, false)
        set(value) = prefs.edit().putBoolean(KEY_MINI_SHOW_ALT_SLOPE, value).apply()


    // --- Lời chào, lời chúc & nhắc dây an toàn / cửa xe ---
    var startupGreetingEnabled: Boolean
        get() = prefs.getBoolean(KEY_STARTUP_GREETING, true)
        set(value) = prefs.edit().putBoolean(KEY_STARTUP_GREETING, value).apply()

    var customGreetingTemplate: String
        get() = prefs.getString(KEY_CUSTOM_GREETING_TEMPLATE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_GREETING_TEMPLATE, value.trim()).apply()

    var startupGreetingDelaySec: Int
        get() = prefs.getInt(KEY_STARTUP_GREETING_DELAY_SEC, 5).coerceIn(0, 30)
        set(value) = prefs.edit().putInt(KEY_STARTUP_GREETING_DELAY_SEC, value.coerceIn(0, 30)).apply()

    // --- Trợ lý giọng nói Co-Pilot & WebView Gemini Pro riêng ---
    var geminiChatUrl: String
        get() = prefs.getString(KEY_GEMINI_CHAT_URL, "https://gemini.google.com/app") ?: "https://gemini.google.com/app"
        set(value) = prefs.edit().putString(KEY_GEMINI_CHAT_URL, value.trim()).apply()

    var copilotAttachTelemetry: Boolean
        get() = prefs.getBoolean(KEY_COPILOT_ATTACH_TELEMETRY, true)
        set(value) = prefs.edit().putBoolean(KEY_COPILOT_ATTACH_TELEMETRY, value).apply()

    // --- Chế độ khoang lái xe sang (DriveMood) ---
    var driveMood: DriveMood
        get() = runCatching {
            DriveMood.valueOf(prefs.getString(KEY_DRIVE_MOOD, DriveMood.CHILL.name) ?: DriveMood.CHILL.name)
        }.getOrDefault(DriveMood.CHILL)
        set(value) = prefs.edit().putString(KEY_DRIVE_MOOD, value.name).apply()

    var dayDriveMood: DriveMood
        get() = runCatching {
            DriveMood.valueOf(prefs.getString(KEY_DAY_DRIVE_MOOD, DriveMood.CHILL.name) ?: DriveMood.CHILL.name)
        }.getOrDefault(DriveMood.CHILL)
        set(value) = prefs.edit().putString(KEY_DAY_DRIVE_MOOD, value.name).apply()

    var autoNightMoodEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_NIGHT_MOOD, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_NIGHT_MOOD, value).apply()

    var companionModeEnabled: Boolean
        get() = prefs.getBoolean(KEY_COMPANION_MODE, true)
        set(value) = prefs.edit().putBoolean(KEY_COMPANION_MODE, value).apply()

    var ambientMicWatchEnabled: Boolean
        get() = prefs.getBoolean(KEY_AMBIENT_MIC_WATCH, true)
        set(value) = prefs.edit().putBoolean(KEY_AMBIENT_MIC_WATCH, value).apply()

    var alwaysOnVoiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_ALWAYS_ON_VOICE, true)
        set(value) = prefs.edit().putBoolean(KEY_ALWAYS_ON_VOICE, value).apply()

    var farFieldCabinMicEnabled: Boolean
        get() = prefs.getBoolean(KEY_FAR_FIELD_CABIN_MIC, true)
        set(value) = prefs.edit().putBoolean(KEY_FAR_FIELD_CABIN_MIC, value).apply()

    /** Độ nhạy Mic rảnh tay (50%..350%, mặc định 160% tối ưu bắt giọng nói nhỏ tự nhiên trên đầu OXPRO). */
    var micSensitivityPercent: Int
        get() = prefs.getInt(KEY_MIC_SENSITIVITY_PCT, 160).coerceIn(50, 350)
        set(value) = prefs.edit().putInt(KEY_MIC_SENSITIVITY_PCT, value.coerceIn(50, 350)).apply()

    /** Tự động bấm "Bỏ qua quảng cáo" YouTube trên đầu OXPRO qua Trợ năng. */
    var autoSkipYouTubeAdsEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SKIP_YT_ADS, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SKIP_YT_ADS, value).apply()

    // Ứng dụng YouTube mặc định: AUTO | SMARTTUBE | REVANCED | YOUTUBE | NEWPIPE
    var preferredYouTubeApp: String
        get() = prefs.getString(KEY_PREFERRED_YOUTUBE_APP, "AUTO") ?: "AUTO"
        set(value) = prefs.edit().putString(KEY_PREFERRED_YOUTUBE_APP, value.trim().uppercase().ifBlank { "AUTO" }).apply()

    // Ứng dụng dẫn đường mặc định: VIETMAP_LIVE | GOOGLE_MAPS | VIETMAP_S2 | GOFA | NAVITEL | AUTO
    var preferredNavApp: String
        get() {
            val saved = prefs.getString(KEY_PREFERRED_NAV_APP, null)?.trim()?.uppercase()
            if (!saved.isNullOrBlank()) return saved
            return if (labPreferGoogleMaps) "GOOGLE_MAPS" else "VIETMAP_LIVE"
        }
        set(value) {
            val norm = value.trim().uppercase().ifBlank { "VIETMAP_LIVE" }
            prefs.edit()
                .putString(KEY_PREFERRED_NAV_APP, norm)
                .putBoolean(KEY_LAB_PREFER_GOOGLE_MAPS, norm == "GOOGLE_MAPS")
                .apply()
        }

    /** Cảnh báo giọng nói khi vượt tốc độ cài đặt (hoạt động cả GPS lẫn OBD2). */
    var overspeedAlertEnabled: Boolean
        get() = prefs.getBoolean(KEY_OVERSPEED_ALERT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_OVERSPEED_ALERT_ENABLED, value).apply()

    var overspeedLimitKmh: Int
        get() = prefs.getInt(KEY_OVERSPEED_LIMIT_KMH, 80).coerceIn(30, 140)
        set(value) = prefs.edit().putInt(KEY_OVERSPEED_LIMIT_KMH, value.coerceIn(30, 140)).apply()

    /** Nhắc bật đèn chiếu sáng thông minh cho Fadil 2019 khi trời tối (>=18h) hoặc mưa to/sương mù. */
    var headlightReminderEnabled: Boolean
        get() = prefs.getBoolean(KEY_HEADLIGHT_REMINDER, true)
        set(value) = prefs.edit().putBoolean(KEY_HEADLIGHT_REMINDER, value).apply()

    /** Tự ghim vị trí đỗ xe & nhắc kiểm tra đồ đạc / phanh tay / tắt đèn khi kết thúc chuyến đi. */
    var exitReminderEnabled: Boolean
        get() = prefs.getBoolean(KEY_EXIT_REMINDER, true)
        set(value) = prefs.edit().putBoolean(KEY_EXIT_REMINDER, value).apply()

    // Địa điểm quen thuộc (Nhà riêng & Cơ quan / Trường học) để dẫn đường 1 câu nói
    var savedHomeLat: Double
        get() = prefs.getFloat(KEY_HOME_LAT, Float.NaN).toDouble()
        set(value) = prefs.edit().putFloat(KEY_HOME_LAT, value.toFloat()).apply()

    var savedHomeLon: Double
        get() = prefs.getFloat(KEY_HOME_LON, Float.NaN).toDouble()
        set(value) = prefs.edit().putFloat(KEY_HOME_LON, value.toFloat()).apply()

    var savedWorkLat: Double
        get() = prefs.getFloat(KEY_WORK_LAT, Float.NaN).toDouble()
        set(value) = prefs.edit().putFloat(KEY_WORK_LAT, value.toFloat()).apply()

    var savedWorkLon: Double
        get() = prefs.getFloat(KEY_WORK_LON, Float.NaN).toDouble()
        set(value) = prefs.edit().putFloat(KEY_WORK_LON, value.toFloat()).apply()

    var autoLearnNewVoices: Boolean
        get() = prefs.getBoolean(KEY_AUTO_LEARN_VOICES, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_LEARN_VOICES, value).apply()

    var onlyReplyNamedVoices: Boolean
        get() = prefs.getBoolean(KEY_ONLY_REPLY_NAMED_VOICES, false)
        set(value) = prefs.edit().putBoolean(KEY_ONLY_REPLY_NAMED_VOICES, value).apply()

    var wakeWordOnlyMode: Boolean
        get() = prefs.getBoolean(KEY_WAKE_WORD_ONLY_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_WAKE_WORD_ONLY_MODE, value).apply()

    var customWakeWordsCsv: String
        get() = prefs.getString(KEY_CUSTOM_WAKE_WORDS, DEFAULT_WAKE_WORDS_CSV) ?: DEFAULT_WAKE_WORDS_CSV
        set(value) = prefs.edit().putString(KEY_CUSTOM_WAKE_WORDS, value.trim().ifBlank { DEFAULT_WAKE_WORDS_CSV }).apply()

    var geminiApiKey: String
        get() {
            val raw = prefs.getString(KEY_GEMINI_API_KEY, null)
            val resolved = if (raw.isNullOrBlank()) defaultTestGeminiKeys() else raw
            return resolved.split('\n', '\r', ',', ';', ' ', '\t')
                .map { it.trim().trim('"', '\'') }
                .firstOrNull { it.length >= 20 }
                .orEmpty()
        }
        set(value) = prefs.edit().putString(KEY_GEMINI_API_KEY, value.trim()).apply()

    fun getGeminiApiKeyList(): List<String> {
        val out = linkedSetOf<String>()
        val raw = prefs.getString(KEY_GEMINI_API_KEY, null)
        val combined = if (raw.isNullOrBlank()) defaultTestGeminiKeys() else "$raw\n${defaultTestGeminiKeys()}"
        combined.split('\n', '\r', ',', ';', ' ', '\t')
            .map { it.trim().trim('"', '\'') }
            .filter { it.length >= 20 }
            .forEach { out.add(it) }
        return out.toList()
    }

    private fun defaultTestGeminiKeys(): String = runCatching {
        String(android.util.Base64.decode(DEFAULT_GEMINI_KEYS_B64, android.util.Base64.DEFAULT), Charsets.UTF_8)
    }.getOrDefault("")

    // Bật tích hợp Gemini Live (WebSocket hai chiều giọng nói trực tiếp khi có mạng, đẩy toàn bộ dữ liệu xe & tự nối lại)
    var geminiLiveEnabled: Boolean
        get() = prefs.getBoolean(KEY_GEMINI_LIVE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_GEMINI_LIVE_ENABLED, value).apply()

    /** Luôn dùng Gemini 4 Live (Aoede) để đọc mọi câu trả lời, lời chào, xác nhận lệnh & tra cứu khi có mạng. */
    var alwaysUseGemini4Live: Boolean
        get() = prefs.getBoolean("always_use_gemini_4_live", true)
        set(value) = prefs.edit().putBoolean("always_use_gemini_4_live", value).apply()

    /** Model Gemini Live ưu tiên (chỉ dùng v3.55.220 hoặc gemini-4-live; tuyệt đối không dùng gemini-live-1). */
    var geminiLiveModelId: String
        get() {
            val saved = prefs.getString("gemini_live_model_id", "models/gemini-2.5-flash-native-audio-preview-12-2025")
                .orEmpty().trim()
            return if (saved.isBlank() || saved.contains("gemini-live-1", ignoreCase = true)) {
                "models/gemini-2.5-flash-native-audio-preview-12-2025"
            } else {
                saved
            }
        }
        set(value) {
            val clean = value.trim()
            val safe = if (clean.isBlank() || clean.contains("gemini-live-1", ignoreCase = true)) {
                "models/gemini-2.5-flash-native-audio-preview-12-2025"
            } else {
                clean
            }
            prefs.edit().putString("gemini_live_model_id", safe).apply()
        }

    /** Tên giọng nhân vật Gemini Live (Aoede, Leda, Zephyr, Laomedeia, Autonoe, Vindemiatrix, Kore). */
    var geminiLiveVoiceName: String
        get() = prefs.getString("gemini_live_voice_name", "Aoede").orEmpty().trim().ifBlank { "Aoede" }
        set(value) = prefs.edit().putString("gemini_live_voice_name", value.trim().ifBlank { "Aoede" }).apply()

    /** Phong cách giọng nói của Gemini 4 Live (NATURAL_WARM, YOUNG_PLAYFUL, SWEET_COPILOT, BUBBLY_ENERGETIC, CHEERFUL_LIVELY, CALM_GENTLE, NORTHERN_CLEAR, SOUTHERN_SWEET, NEWS_PRO). */
    var gemini4LiveStyle: String
        get() = prefs.getString("gemini_4_live_style", "NATURAL_WARM").orEmpty().trim().ifBlank { "NATURAL_WARM" }
        set(value) = prefs.edit().putString("gemini_4_live_style", value.trim().ifBlank { "NATURAL_WARM" }).apply()

    /** Model hệ thống tư duy riêng (AUTO_HELIUM, gemini-helium, gemini-3.8-flash, gemini-2.5-flash, LIVE_DIRECT). */
    var geminiBrainModelId: String
        get() = prefs.getString("gemini_brain_model_id", "AUTO_HELIUM").orEmpty().trim().ifBlank { "AUTO_HELIUM" }
        set(value) = prefs.edit().putString("gemini_brain_model_id", value.trim().ifBlank { "AUTO_HELIUM" }).apply()

    // Groq AI siêu nhanh: lưu danh sách nhiều API Key (gsk_..., mỗi dòng 1 key) để tự xoay vòng
    var groqApiKeysRaw: String
        get() {
            val saved = prefs.getString(KEY_GROQ_API_KEYS, null)
            val seedVer = prefs.getInt(KEY_API_POOL_SEED_VER, 0)
            if (saved == null) return defaultTestGroqKeys()
            if (seedVer < CURRENT_API_POOL_SEED_VER) {
                val merged = linkedSetOf<String>()
                saved.split('\n', '\r', ',', ';', ' ', '\t')
                    .map { it.trim().trim('"', '\'') }
                    .filter { it.startsWith("gsk_") && it.length >= 20 }
                    .forEach { merged.add(it) }
                defaultTestGroqKeys().split('\n', '\r', ',', ';', ' ', '\t')
                    .map { it.trim().trim('"', '\'') }
                    .filter { it.startsWith("gsk_") && it.length >= 20 }
                    .forEach { merged.add(it) }
                val joined = merged.joinToString("\n")
                prefs.edit()
                    .putString(KEY_GROQ_API_KEYS, joined)
                    .putInt(KEY_API_POOL_SEED_VER, CURRENT_API_POOL_SEED_VER)
                    .apply()
                return joined
            }
            return saved
        }
        set(value) = prefs.edit()
            .putString(KEY_GROQ_API_KEYS, value)
            .putInt(KEY_API_POOL_SEED_VER, CURRENT_API_POOL_SEED_VER)
            .apply()

    private fun defaultTestGroqKeys(): String = runCatching {
        String(android.util.Base64.decode(DEFAULT_GROQ_KEYS_B64, android.util.Base64.DEFAULT), Charsets.UTF_8)
    }.getOrDefault("")

    var groqEnabled: Boolean
        get() = prefs.getBoolean(KEY_GROQ_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_GROQ_ENABLED, value).apply()

    var groqPrimaryModel: String
        get() = prefs.getString(KEY_GROQ_PRIMARY_MODEL, "qwen/qwen3.8-27b") ?: "qwen/qwen3.8-27b"
        set(value) = prefs.edit().putString(KEY_GROQ_PRIMARY_MODEL, value.trim().ifBlank { "qwen/qwen3.8-27b" }).apply()

    fun getGroqApiKeyList(): List<String> {
        val out = linkedSetOf<String>()
        groqApiKeysRaw.split('\n', '\r', ',', ';', ' ', '\t')
            .map { it.trim().trim('"', '\'') }
            .filter { it.startsWith("gsk_") && it.length >= 20 }
            .forEach { out.add(it) }
        return out.toList()
    }

    fun setGroqApiKeyList(keys: List<String>) {
        val cleaned = linkedSetOf<String>()
        keys.map { it.trim().trim('"', '\'') }
            .filter { it.startsWith("gsk_") && it.length >= 20 }
            .forEach { cleaned.add(it) }
        groqApiKeysRaw = cleaned.joinToString("\n")
    }

    fun getActiveWakeWords(): List<String> {
        val rawList = customWakeWordsCsv.split(',', ';', '\n')
            .map { it.trim().lowercase() }
            .filter { it.length >= 2 }
        val base = rawList.ifEmpty { listOf("fadil", "con vợ") }
        val out = linkedSetOf<String>()
        for (w in base) {
            out.add(w)
            val folded = java.text.Normalizer.normalize(w.replace('đ', 'd'), java.text.Normalizer.Form.NFD)
                .replace(REGEX_DIACRITICS, "")
            if (folded.length >= 2) out.add(folded)
            if (w == "fadil" || w == "vinfast fadil") {
                out.addAll(listOf("vinfast fadil", "fadil", "pha điu", "pha điêu", "pha đin", "pha diu"))
            }
        }
        return out.toList()
    }

    var curiousStrangerNamingEnabled: Boolean
        get() = prefs.getBoolean(KEY_CURIOUS_STRANGER_NAMING, false)
        set(value) = prefs.edit().putBoolean(KEY_CURIOUS_STRANGER_NAMING, value).apply()

    var bargeInPriorityListenEnabled: Boolean
        get() {
            if (!prefs.getBoolean("barge_in_default_v3511_migrated", false)) {
                prefs.edit()
                    .putBoolean(KEY_BARGE_IN_PRIORITY_LISTEN, true)
                    .putBoolean("barge_in_default_v3511_migrated", true)
                    .apply()
                return true
            }
            return prefs.getBoolean(KEY_BARGE_IN_PRIORITY_LISTEN, true)
        }
        set(value) = prefs.edit()
            .putBoolean(KEY_BARGE_IN_PRIORITY_LISTEN, value)
            .putBoolean("barge_in_default_v3511_migrated", true)
            .apply()

    var reverseAutoHideEnabled: Boolean
        get() = prefs.getBoolean(KEY_REVERSE_AUTO_HIDE, true)
        set(value) = prefs.edit().putBoolean(KEY_REVERSE_AUTO_HIDE, value).apply()

    var fuelVeMultiplier: Float
        get() = prefs.getFloat(KEY_FUEL_VE_MULT, 1.0f).coerceIn(0.75f, 1.35f)
        set(value) = prefs.edit().putFloat(KEY_FUEL_VE_MULT, value.coerceIn(0.75f, 1.35f)).apply()

    var speedAutoVolumeEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPEED_AUTO_VOLUME, false)
        set(value) = prefs.edit().putBoolean(KEY_SPEED_AUTO_VOLUME, value).apply()

    var contextAutoMusicEnabled: Boolean
        get() = prefs.getBoolean(KEY_CONTEXT_AUTO_MUSIC, false)
        set(value) = prefs.edit().putBoolean(KEY_CONTEXT_AUTO_MUSIC, value).apply()

    var cabinCareSoundEnabled: Boolean
        get() = prefs.getBoolean(KEY_CABIN_CARE_SOUND, true)
        set(value) = prefs.edit().putBoolean(KEY_CABIN_CARE_SOUND, value).apply()

    var lastParkedLat: Double
        get() = prefs.getString(KEY_PARKED_LAT, "0")?.toDoubleOrNull() ?: 0.0
        set(value) = prefs.edit().putString(KEY_PARKED_LAT, value.toString()).apply()

    var lastParkedLon: Double
        get() = prefs.getString(KEY_PARKED_LON, "0")?.toDoubleOrNull() ?: 0.0
        set(value) = prefs.edit().putString(KEY_PARKED_LON, value.toString()).apply()

    var lastParkedTimeMs: Long
        get() = prefs.getLong(KEY_PARKED_TIME_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_PARKED_TIME_MS, value).apply()

    fun applyDriveMood(mood: DriveMood) {
        driveMood = mood
        if (mood != DriveMood.NIGHT_CALM) dayDriveMood = mood
        when (mood) {
            DriveMood.CHILL -> {
                edgeLedEnabled = true
                edgeLedMode = EdgeLedMode.MUSIC_REACTIVE
                edgeLedBrightnessPct = 70
            }
            DriveMood.MOUNTAIN -> {
                edgeLedEnabled = true
                edgeLedMode = EdgeLedMode.ENGINE_AMBIENT
                edgeLedBrightnessPct = 85
                altitudeSlopeEnabled = true
                showAltitudeSlope = true
                downhillAlertEnabled = true
                cooldownAssistEnabled = true
            }
            DriveMood.NIGHT_CALM -> {
                edgeLedEnabled = true
                edgeLedBrightnessPct = 35
                nightDimmingEnabled = true
            }
        }
    }

    var driverName: String
        get() {
            val saved = prefs.getString(KEY_DRIVER_NAME, "ông chủ")?.trim().orEmpty()
            return when {
                saved.isBlank() -> "ông chủ"
                saved.equals("quý khách", ignoreCase = true) -> {
                    prefs.edit().putString(KEY_DRIVER_NAME, "ông chủ").apply()
                    "ông chủ"
                }
                else -> saved
            }
        }
        set(value) {
            val clean = value.trim()
            val finalName = if (clean.isBlank() || clean.equals("quý khách", ignoreCase = true)) "ông chủ" else clean
            prefs.edit().putString(KEY_DRIVER_NAME, finalName).apply()
        }

    /** Trả về tên gọi chuẩn nhất của Chủ xe (ưu tiên tên hồ sơ giọng Chủ xe đã đặt, sau đó đến driverName). */
    fun resolveActiveOwnerName(context: Context): String {
        val ownerName = runCatching {
            com.fadil.obdhud.assistant.SpeakerVoiceprintStore(context)
                .getOwnerProfile()
                ?.takeIf { it.isNamed && it.name.isNotBlank() }
                ?.name
                ?.trim()
        }.getOrNull()
        val raw = ownerName ?: driverName
        return if (raw.isBlank() || raw.equals("quý khách", ignoreCase = true)) "ông chủ" else raw
    }

    var rolloffReminderEnabled: Boolean
        get() = prefs.getBoolean(KEY_ROLLOFF_REMINDER, true)
        set(value) = prefs.edit().putBoolean(KEY_ROLLOFF_REMINDER, value).apply()

    var bodySensorProbeEnabled: Boolean
        get() = prefs.getBoolean(KEY_BODY_SENSOR_PROBE, true)
        set(value) = prefs.edit().putBoolean(KEY_BODY_SENSOR_PROBE, value).apply()

    // --- Ngưỡng cảnh báo giọng nói TTS & Leo đèo ---
    var ttsEnabled: Boolean
        get() = prefs.getBoolean(KEY_TTS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_TTS_ENABLED, value).apply()

    private fun ensureTtsDefaultMigrated() {
        if (!prefs.getBoolean("tts_preset_v3311_migrated", false)) {
            val cur = prefs.getString("tts_voice_preset", null)
            if (cur == null || cur == "SOFT_FEMALE") {
                prefs.edit()
                    .putString("tts_voice_preset", TtsVoicePreset.SWEET_YOUNG.name)
                    .putFloat("tts_speech_rate", TtsVoicePreset.SWEET_YOUNG.defaultRate)
                    .putFloat("tts_pitch", TtsVoicePreset.SWEET_YOUNG.defaultPitch)
                    .putBoolean("tts_preset_v3311_migrated", true)
                    .apply()
            } else {
                prefs.edit().putBoolean("tts_preset_v3311_migrated", true).apply()
            }
        }
    }

    var ttsVoicePreset: TtsVoicePreset
        get() {
            ensureTtsDefaultMigrated()
            return runCatching {
                TtsVoicePreset.valueOf(prefs.getString("tts_voice_preset", TtsVoicePreset.SWEET_YOUNG.name) ?: TtsVoicePreset.SWEET_YOUNG.name)
            }.getOrDefault(TtsVoicePreset.SWEET_YOUNG)
        }
        set(value) = prefs.edit()
            .putString("tts_voice_preset", value.name)
            .putBoolean("tts_preset_v3311_migrated", true)
            .apply()

    var ttsSpeechRate: Float
        get() {
            ensureTtsDefaultMigrated()
            return prefs.getFloat("tts_speech_rate", TtsVoicePreset.SWEET_YOUNG.defaultRate).coerceIn(0.70f, 1.40f)
        }
        set(value) = prefs.edit().putFloat("tts_speech_rate", value.coerceIn(0.70f, 1.40f)).apply()

    var ttsPitch: Float
        get() {
            ensureTtsDefaultMigrated()
            return prefs.getFloat("tts_pitch", TtsVoicePreset.SWEET_YOUNG.defaultPitch).coerceIn(0.75f, 1.35f)
        }
        set(value) = prefs.edit().putFloat("tts_pitch", value.coerceIn(0.75f, 1.35f)).apply()

    var ttsSoftPausesEnabled: Boolean
        get() = prefs.getBoolean("tts_soft_pauses", true)
        set(value) = prefs.edit().putBoolean("tts_soft_pauses", value).apply()

    /** false = tích chọn "Luôn sử dụng giọng Offline" (-local); true = dùng giọng Online (-network) khi có mạng. */
    var ttsPreferOnlineVoice: Boolean
        get() = prefs.getBoolean("tts_prefer_online_voice", true)
        set(value) = prefs.edit().putBoolean("tts_prefer_online_voice", value).apply()


    var ttsDuckMusicEnabled: Boolean
        get() = prefs.getBoolean("tts_duck_music_enabled", true)
        set(value) = prefs.edit().putBoolean("tts_duck_music_enabled", value).apply()

    /** Mức âm lượng nhạc còn lại khi trợ lý trả lời (0..100%, mặc định 30%). 0% = tạm dừng nhạc, 100% = giữ nguyên. */
    var ttsDuckMusicPercent: Int
        get() = prefs.getInt("tts_duck_music_percent", 30).coerceIn(0, 100)
        set(value) = prefs.edit().putInt("tts_duck_music_percent", value.coerceIn(0, 100)).apply()

    /** Tự động giảm nhỏ nhạc êm ái theo từng nấc khi micro phát hiện người nói. */
    var voiceDuckMusicEnabled: Boolean
        get() = false
        set(_) = Unit

    /** Mức âm lượng nhạc hạ êm xuống khi micro phát hiện người nói (0% = im lặng, 5..95% = hạ xuống %, 100% = giữ nguyên). */
    var voiceDuckMusicPercent: Int
        get() = prefs.getInt("voice_duck_music_percent", 25).coerceIn(0, 100)
        set(value) = prefs.edit().putInt("voice_duck_music_percent", value.coerceIn(0, 100)).apply()

    /** Bật/tắt bộ Khử nhạc 2 kênh thực sự (AudioPlaybackCapture + PBFDAF AEC, Android 10+). */
    var twoChannelMusicAecEnabled: Boolean
        get() = prefs.getBoolean("two_channel_music_aec_enabled", false)
        set(value) = prefs.edit().putBoolean("two_channel_music_aec_enabled", value).apply()

    /** Ưu tiên bộ lọc ồn sâu DPDFNet8/4 AI (3.54M tham số, 8 khối DPRNN) thay cho GTCRN nhẹ khi xe chạy hoặc mở nhạc. */
    var dpdfNetHeavyEnhancerEnabled: Boolean
        get() = prefs.getBoolean("dpdfnet_heavy_enhancer_enabled", false)
        set(value) = prefs.edit().putBoolean("dpdfnet_heavy_enhancer_enabled", value).apply()

    /** Tự động khuếch đại giọng nói ở xa (WebRTC-style AGC2 + giới hạn mềm tanh chống vỡ tiếng). */
    var adaptiveAgc2Enabled: Boolean
        get() = prefs.getBoolean("adaptive_agc2_enabled", false)
        set(value) = prefs.edit().putBoolean("adaptive_agc2_enabled", value).apply()

    /** Tự động cứu hộ nhận dạng giọng nói bằng Cloud Whisper 809M (Groq) / Gemini Audio khi ồn hoặc mở nhạc lớn. */
    var cloudWhisperRescueEnabled: Boolean
        get() = prefs.getBoolean("cloud_whisper_rescue_enabled", false)
        set(value) = prefs.edit().putBoolean("cloud_whisper_rescue_enabled", value).apply()

    /** Tọa độ nút Home thật trên đầu OXPRO X360 do người dùng chấm 1 lần (rawX, rawY; <= 0 là chưa chấm). */
    var customHomeButtonX: Float
        get() = prefs.getFloat("custom_home_btn_x", -1f)
        set(value) = prefs.edit().putFloat("custom_home_btn_x", value).apply()

    var customHomeButtonY: Float
        get() = prefs.getFloat("custom_home_btn_y", -1f)
        set(value) = prefs.edit().putFloat("custom_home_btn_y", value).apply()

    fun hasCustomHomeButtonCoords(): Boolean = customHomeButtonX > 0f && customHomeButtonY > 0f

    fun clearCustomHomeButtonCoords() {
        prefs.edit().remove("custom_home_btn_x").remove("custom_home_btn_y").apply()
    }

    /**
     * Di chuyển cấu hình 1 lần duy nhất khi nâng cấp từ v3.55.11–v3.55.19:
     * Tự tắt 4 lớp xử lý nặng/thử nghiệm có thể đã bị lưu `true` từ bản cũ để trả lại luồng mic nhanh, sạch ngay lập tức.
     */
    fun ensureCleanVoiceDefaultsV35522() {
        if (prefs.getBoolean("voice_clean_defaults_v35522_applied", false)) return
        prefs.edit()
            .putBoolean("two_channel_music_aec_enabled", false)
            .putBoolean("dpdfnet_heavy_enhancer_enabled", false)
            .putBoolean("adaptive_agc2_enabled", false)
            .putBoolean("cloud_whisper_rescue_enabled", false)
            .putBoolean("voice_clean_defaults_v35522_applied", true)
            .apply()
    }

    /** Cho phép trợ lý nghe & trả lời khi xe đang phát nhạc hay im lặng hoàn toàn lúc bật nhạc. */
    var replyWhileMusicPlayingEnabled: Boolean
        get() = prefs.getBoolean("reply_while_music_playing", true)
        set(value) = prefs.edit().putBoolean("reply_while_music_playing", value).apply()

    var warmupAlertEnabled: Boolean
        get() = prefs.getBoolean(KEY_WARMUP_ALERT, true)
        set(value) = prefs.edit().putBoolean(KEY_WARMUP_ALERT, value).apply()

    var rapidHeatAlertEnabled: Boolean
        get() = prefs.getBoolean(KEY_RAPID_HEAT_ALERT, true)
        set(value) = prefs.edit().putBoolean(KEY_RAPID_HEAT_ALERT, value).apply()

    var highRpmAlertThreshold: Int
        get() = prefs.getInt(KEY_HIGH_RPM_ALERT, 4500)
        set(value) = prefs.edit().putInt(KEY_HIGH_RPM_ALERT, value).apply()

    var ectWarnTempC: Int
        get() = prefs.getInt(KEY_ECT_WARN, 100)
        set(value) = prefs.edit().putInt(KEY_ECT_WARN, value).apply()

    var ectDangerTempC: Int
        get() = prefs.getInt(KEY_ECT_DANGER, 105)
        set(value) = prefs.edit().putInt(KEY_ECT_DANGER, value).apply()

    var ectHysteresisC: Int
        get() = prefs.getInt(KEY_ECT_HYST, 3).coerceIn(1, 10)
        set(value) = prefs.edit().putInt(KEY_ECT_HYST, value.coerceIn(1, 10)).apply()

    var voltRunningMin: Float
        get() = prefs.getFloat(KEY_VOLT_RUNNING_MIN, 12.2f)
        set(value) = prefs.edit().putFloat(KEY_VOLT_RUNNING_MIN, value).apply()

    var voltRunningMax: Float
        get() = prefs.getFloat(KEY_VOLT_RUNNING_MAX, 15.2f)
        set(value) = prefs.edit().putFloat(KEY_VOLT_RUNNING_MAX, value).apply()

    var voltAccMin: Float
        get() = prefs.getFloat(KEY_VOLT_ACC_MIN, 11.2f)
        set(value) = prefs.edit().putFloat(KEY_VOLT_ACC_MIN, value).apply()

    var voltOffsetV: Float
        get() = prefs.getFloat(KEY_VOLT_OFFSET_V, 0.0f).coerceIn(-1.5f, 1.5f)
        set(value) = prefs.edit().putFloat(KEY_VOLT_OFFSET_V, value.coerceIn(-1.5f, 1.5f)).apply()

    var voltHysteresisV: Float
        get() = prefs.getFloat(KEY_VOLT_HYST, 0.3f).coerceIn(0.1f, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_VOLT_HYST, value.coerceIn(0.1f, 1.0f)).apply()

    var alertCooldownSec: Int
        get() = prefs.getInt(KEY_ALERT_COOLDOWN_SEC, 45).coerceIn(30, 120)
        set(value) = prefs.edit().putInt(KEY_ALERT_COOLDOWN_SEC, value.coerceIn(30, 120)).apply()

    // --- PID Mở rộng tùy chỉnh ---
    var customPidConfig: CustomPidConfig
        get() = CustomPidConfig(
            enabled = prefs.getBoolean(KEY_CUSTOM_PID_ENABLED, false),
            name = prefs.getString(KEY_CUSTOM_PID_NAME, "Dầu hộp số CVT") ?: "Dầu hộp số CVT",
            header = prefs.getString(KEY_CUSTOM_PID_HEADER, "") ?: "",
            command = prefs.getString(KEY_CUSTOM_PID_CMD, "221940") ?: "221940",
            formula = prefs.getString(KEY_CUSTOM_PID_FORMULA, "A-40") ?: "A-40",
            unit = prefs.getString(KEY_CUSTOM_PID_UNIT, "°C") ?: "°C"
        )
        set(value) {
            prefs.edit()
                .putBoolean(KEY_CUSTOM_PID_ENABLED, value.enabled)
                .putString(KEY_CUSTOM_PID_NAME, value.name.trim())
                .putString(KEY_CUSTOM_PID_HEADER, value.header.trim().uppercase())
                .putString(KEY_CUSTOM_PID_CMD, value.command.trim().uppercase().replace(" ", ""))
                .putString(KEY_CUSTOM_PID_FORMULA, value.formula.trim())
                .putString(KEY_CUSTOM_PID_UNIT, value.unit.trim())
                .apply()
        }


    // --- Tính năng nâng cao v2.1.0 (Tất cả đều bật/tắt được) ---
    var smartAutoHudEnabled: Boolean
        get() = prefs.getBoolean(KEY_SMART_AUTO_HUD, false)
        set(value) = prefs.edit().putBoolean(KEY_SMART_AUTO_HUD, value).apply()

    var downhillAlertEnabled: Boolean
        get() = prefs.getBoolean(KEY_DOWNHILL_ALERT, true)
        set(value) = prefs.edit().putBoolean(KEY_DOWNHILL_ALERT, value).apply()

    var crankingMonitorEnabled: Boolean
        get() = prefs.getBoolean(KEY_CRANKING_MONITOR, true)
        set(value) = prefs.edit().putBoolean(KEY_CRANKING_MONITOR, value).apply()

    var highRpmAlertEnabled: Boolean
        get() = prefs.getBoolean(KEY_HIGH_RPM_ALERT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_HIGH_RPM_ALERT_ENABLED, value).apply()

    var csvLoggingEnabled: Boolean
        get() = prefs.getBoolean(KEY_CSV_LOGGING, true)
        set(value) = prefs.edit().putBoolean(KEY_CSV_LOGGING, value).apply()

    var lastCrankingVoltV: Float
        get() = prefs.getFloat(KEY_LAST_CRANKING_VOLT, -1f)
        set(value) = prefs.edit().putFloat(KEY_LAST_CRANKING_VOLT, value).apply()


    // --- Chẩn đoán thông minh đặc thù Fadil v2.2.0 (Bật/tắt riêng từng mục) ---
    var fanThermostatWatchEnabled: Boolean
        get() = prefs.getBoolean(KEY_FAN_THERMO_WATCH, true)
        set(value) = prefs.edit().putBoolean(KEY_FAN_THERMO_WATCH, value).apply()

    var overheatGuideEnabled: Boolean
        get() = prefs.getBoolean(KEY_OVERHEAT_GUIDE, true)
        set(value) = prefs.edit().putBoolean(KEY_OVERHEAT_GUIDE, value).apply()

    var acCutoffEarlyWarnEnabled: Boolean
        get() = prefs.getBoolean(KEY_AC_CUTOFF_WARN, true)
        set(value) = prefs.edit().putBoolean(KEY_AC_CUTOFF_WARN, value).apply()

    var fuelTrimWatchEnabled: Boolean
        get() = prefs.getBoolean(KEY_FUEL_TRIM_WATCH, true)
        set(value) = prefs.edit().putBoolean(KEY_FUEL_TRIM_WATCH, value).apply()

    var fatigueReminderEnabled: Boolean
        get() = prefs.getBoolean(KEY_FATIGUE_REMINDER, true)
        set(value) = prefs.edit().putBoolean(KEY_FATIGUE_REMINDER, value).apply()

    // --- Tiện ích thực chiến v2.4.0 (Bật/tắt riêng từng mục) ---
    var fuelEcoEnabled: Boolean
        get() = prefs.getBoolean(KEY_FUEL_ECO_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_FUEL_ECO_ENABLED, value).apply()

    var fuelPriceVndPerLiter: Int
        get() = prefs.getInt(KEY_FUEL_PRICE_VND, 21500).coerceIn(10000, 60000)
        set(value) = prefs.edit().putInt(KEY_FUEL_PRICE_VND, value.coerceIn(10000, 60000)).apply()

    var altitudeSlopeEnabled: Boolean
        get() = prefs.getBoolean(KEY_ALT_SLOPE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_ALT_SLOPE_ENABLED, value).apply()

    var cooldownAssistEnabled: Boolean
        get() = prefs.getBoolean(KEY_COOLDOWN_ASSIST_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_COOLDOWN_ASSIST_ENABLED, value).apply()

    var idlingAlertEnabled: Boolean
        get() = prefs.getBoolean(KEY_IDLING_ALERT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_IDLING_ALERT_ENABLED, value).apply()

    var idlingAlertMinutes: Int
        get() = prefs.getInt(KEY_IDLING_ALERT_MIN, 5).coerceIn(2, 30)
        set(value) = prefs.edit().putInt(KEY_IDLING_ALERT_MIN, value.coerceIn(2, 30)).apply()

    var healthScoreEnabled: Boolean
        get() = prefs.getBoolean(KEY_HEALTH_SCORE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_HEALTH_SCORE_ENABLED, value).apply()

    // --- Bảo dưỡng offline theo km OBD2 ---
    var maintenanceReminderEnabled: Boolean
        get() = prefs.getBoolean(KEY_MAINT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_MAINT_ENABLED, value).apply()

    var totalOdoKm: Float
        get() = prefs.getFloat(KEY_TOTAL_ODO_KM, 0f)
        set(value) = prefs.edit().putFloat(KEY_TOTAL_ODO_KM, value).apply()

    var lastOilChangeKm: Float
        get() = prefs.getFloat(KEY_LAST_OIL_KM, 0f)
        set(value) = prefs.edit().putFloat(KEY_LAST_OIL_KM, value).apply()

    var oilIntervalKm: Int
        get() = prefs.getInt(KEY_OIL_INTERVAL_KM, 5000)
        set(value) = prefs.edit().putInt(KEY_OIL_INTERVAL_KM, value).apply()

    var lastCvtChangeKm: Float
        get() = prefs.getFloat(KEY_LAST_CVT_KM, 0f)
        set(value) = prefs.edit().putFloat(KEY_LAST_CVT_KM, value).apply()

    var cvtIntervalKm: Int
        get() = prefs.getInt(KEY_CVT_INTERVAL_KM, 40000)
        set(value) = prefs.edit().putInt(KEY_CVT_INTERVAL_KM, value).apply()

    var inspectionDueDate: String
        get() = prefs.getString(KEY_INSPECTION_DATE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_INSPECTION_DATE, value.trim()).apply()

    var insuranceDueDate: String
        get() = prefs.getString(KEY_INSURANCE_DATE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_INSURANCE_DATE, value.trim()).apply()

    var dateCountdownEnabled: Boolean
        get() = prefs.getBoolean(KEY_DATE_COUNTDOWN_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_DATE_COUNTDOWN_ENABLED, value).apply()

    var tripGoodbyeCardEnabled: Boolean
        get() = prefs.getBoolean(KEY_TRIP_GOODBYE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_TRIP_GOODBYE_ENABLED, value).apply()

    // --- Tự cập nhật ứng dụng ---
    var autoCheckAccessibilityEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK_ACCESSIBILITY, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK_ACCESSIBILITY, value).apply()

    var autoDownloadUpdate: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DOWNLOAD_UPDATE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_DOWNLOAD_UPDATE, value).apply()

    var updateEtag: String
        get() = prefs.getString(KEY_UPDATE_ETAG, "") ?: ""
        set(value) = prefs.edit().putString(KEY_UPDATE_ETAG, value).apply()

    var updateCachedJson: String
        get() = prefs.getString(KEY_UPDATE_CACHED_JSON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_UPDATE_CACHED_JSON, value).apply()

    var lastUpdateCheckMs: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, value).apply()

    var cam360Package: String
        get() = prefs.getString(KEY_CAM360_PACKAGE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CAM360_PACKAGE, value.trim()).apply()

    var voiceNotesJson: String
        get() = prefs.getString(KEY_VOICE_NOTES_JSON, "[]") ?: "[]"
        set(value) = prefs.edit().putString(KEY_VOICE_NOTES_JSON, value).apply()


    var zingPlayMode: Int
        get() {
            if (!prefs.getBoolean("zing_mode_v355108_migrated", false)) {
                prefs.edit()
                    .putInt(KEY_ZING_PLAY_MODE, 0)
                    .putBoolean("zing_mode_v355108_migrated", true)
                    .apply()
                return 0
            }
            return prefs.getInt(KEY_ZING_PLAY_MODE, 0).coerceIn(0, 9)
        }
        set(value) = prefs.edit()
            .putInt(KEY_ZING_PLAY_MODE, value.coerceIn(0, 9))
            .putBoolean("zing_mode_v355108_migrated", true)
            .apply()

    var useFrozenZingHiddenPlayer: Boolean
        get() = prefs.getBoolean(KEY_USE_FROZEN_ZING_HIDDEN, true)
        set(value) = prefs.edit().putBoolean(KEY_USE_FROZEN_ZING_HIDDEN, value).apply()

    var micPresetMode: Int
        get() = prefs.getInt(KEY_MIC_PRESET_MODE, 0).coerceIn(0, 3)
        set(value) = prefs.edit().putInt(KEY_MIC_PRESET_MODE, value.coerceIn(0, 3)).apply()

    var micAudioSourceOverride: Int
        get() = prefs.getInt(KEY_MIC_AUDIO_SOURCE_OVERRIDE, 0).coerceIn(0, 3)
        set(value) = prefs.edit().putInt(KEY_MIC_AUDIO_SOURCE_OVERRIDE, value.coerceIn(0, 3)).apply()

    var labFeatureRatings: String
        get() = prefs.getString(KEY_LAB_FEATURE_RATINGS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAB_FEATURE_RATINGS, value).apply()


    var labEnableDpdfNet: Boolean
        get() = prefs.getBoolean(KEY_LAB_ENABLE_DPDFNET, false)
        set(value) = prefs.edit().putBoolean(KEY_LAB_ENABLE_DPDFNET, value).apply()

    var labEnableCarMicDsp: Boolean
        get() = prefs.getBoolean(KEY_LAB_ENABLE_CAR_MIC_DSP, false)
        set(value) = prefs.edit().putBoolean(KEY_LAB_ENABLE_CAR_MIC_DSP, value).apply()

    var labEndOfSpeechMs: Int
        get() = prefs.getInt(KEY_LAB_END_OF_SPEECH_MS, 700).coerceIn(400, 2000)
        set(value) = prefs.edit().putInt(KEY_LAB_END_OF_SPEECH_MS, value.coerceIn(400, 2000)).apply()

    var labPreferGoogleMaps: Boolean
        get() = prefs.getBoolean(KEY_LAB_PREFER_GOOGLE_MAPS, false)
        set(value) = prefs.edit().putBoolean(KEY_LAB_PREFER_GOOGLE_MAPS, value).apply()


    var labBypassVoiceGates: Boolean
        get() = prefs.getBoolean(KEY_LAB_BYPASS_VOICE_GATES, false)
        set(value) = prefs.edit().putBoolean(KEY_LAB_BYPASS_VOICE_GATES, value).apply()

    var widgetScalePercent: Int
        get() = prefs.getInt(KEY_WIDGET_SCALE_PERCENT, 100).coerceIn(60, 480)
        set(value) = prefs.edit().putInt(KEY_WIDGET_SCALE_PERCENT, value.coerceIn(60, 480)).apply()


    var labLogHistory: String
        get() = prefs.getString(KEY_LAB_LOG_HISTORY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAB_LOG_HISTORY, value).apply()

    var obdCapabilityMatrix: String
        get() = prefs.getString(KEY_OBD_CAPABILITY_MATRIX, "") ?: ""
        set(value) = prefs.edit().putString(KEY_OBD_CAPABILITY_MATRIX, value).apply()

    var steeringWheelPttOnlyEnabled: Boolean
        get() = prefs.getBoolean(KEY_STEERING_WHEEL_PTT_ONLY, false)
        set(value) = prefs.edit().putBoolean(KEY_STEERING_WHEEL_PTT_ONLY, value).apply()

    var interceptKikiOnSteeringEnabled: Boolean
        get() = prefs.getBoolean(KEY_INTERCEPT_KIKI_ON_STEERING, true)
        set(value) = prefs.edit().putBoolean(KEY_INTERCEPT_KIKI_ON_STEERING, value).apply()

    var customSteeringVoiceKeyCode: Int
        get() = prefs.getInt(KEY_CUSTOM_STEERING_VOICE_KEYCODE, 0)
        set(value) = prefs.edit().putInt(KEY_CUSTOM_STEERING_VOICE_KEYCODE, value).apply()

    companion object {
        private val REGEX_DIACRITICS = Regex("""\p{InCombiningDiacriticalMarks}+""")
        /** Tự động chọn đại từ tự xưng phù hợp với tên gọi của chủ xe / người nói ("em" hoặc "cháu"). */
        fun selfPronounFor(driverName: String): String {
            val low = driverName.trim().lowercase()
            if (low == "ông chủ" || low.startsWith("ông chủ ")) return "em"
            val elderPrefixes = listOf("chú ", "bác ", "cô ", "bà ", "ông ")
            if (elderPrefixes.any { low.startsWith(it) } || low in setOf("chú", "bác", "cô", "bà", "ông")) {
                return "cháu"
            }
            return "em"
        }
        private const val KEY_CONN_MODE = "conn_mode"
        private const val KEY_BT_ADDRESS = "bt_address"
        private const val KEY_BT_NAME = "bt_name"
        private const val KEY_WIFI_HOST = "wifi_host"
        private const val KEY_WIFI_PORT = "wifi_port"
        private const val KEY_PROTOCOL = "obd_protocol"
        private const val KEY_POLL_DELAY_MS = "poll_delay_ms"
        private const val KEY_AUTO_BOOT = "auto_boot"
        private const val KEY_SILENT_AUTO_START_HIDE_UI = "silent_auto_start_hide_ui"
        private const val KEY_AUTO_CONNECT = "auto_connect"

        private const val KEY_HUD_STYLE = "hud_style"
        private const val KEY_NIGHT_DIM = "night_dim"
        private const val KEY_EDGE_LED_ENABLED = "edge_led_enabled"
        private const val KEY_EDGE_LED_MODE = "edge_led_mode"
        private const val KEY_EDGE_LED_THICKNESS = "edge_led_thickness"
        private const val KEY_EDGE_LED_BRIGHTNESS = "edge_led_brightness"
        private const val KEY_EDGE_LED_BRIGHT_RGB = "edge_led_bright_rgb"
        private const val KEY_EDGE_LED_BRIGHT_EQ = "edge_led_bright_eq"
        private const val KEY_EDGE_LED_BRIGHT_WAVE = "edge_led_bright_wave"
        private const val KEY_EDGE_LED_BRIGHT_AURORA = "edge_led_bright_aurora"
        private const val KEY_EDGE_LED_BRIGHT_COMET = "edge_led_bright_comet"
        private const val KEY_EDGE_LED_BRIGHT_ENGINE = "edge_led_bright_engine"
        private const val KEY_EDGE_LED_AUTO_CYCLE = "edge_led_auto_cycle"
        private const val KEY_EDGE_LED_AUTO_CYCLE_SEC = "edge_led_auto_cycle_sec"
        private const val KEY_EDGE_LED_COMBO_ENABLED = "edge_led_combo_enabled"
        private const val KEY_EDGE_LED_SELECTED_MODES = "edge_led_selected_modes"
        private const val KEY_OVERLAY_X = "overlay_x"
        private const val KEY_OVERLAY_Y = "overlay_y"
        private const val KEY_OVERLAY_ALPHA = "overlay_alpha"
        private const val KEY_OVERLAY_FONT_SP = "overlay_font_sp"
        private const val KEY_OVERLAY_ON_TOP_VIETMAP = "overlay_on_top_vietmap"
        private const val KEY_SHOW_ECT = "show_ect"
        private const val KEY_SHOW_VOLT = "show_volt"
        private const val KEY_SHOW_RPM = "show_rpm"
        private const val KEY_SHOW_SPEED = "show_speed"
        private const val KEY_SHOW_LOAD = "show_load"
        private const val KEY_SHOW_THROTTLE = "show_throttle"
        private const val KEY_SHOW_FUEL_TRIM = "show_fuel_trim"
        private const val KEY_SHOW_FUEL_ECO = "show_fuel_eco"
        private const val KEY_SHOW_ALT_SLOPE = "show_alt_slope"
        private const val KEY_SHOW_CVT_OIL = "show_cvt_oil"
        private const val KEY_SHOW_FUEL_LEVEL = "show_fuel_level"
        private const val KEY_SHOW_COOLING_FAN = "show_cooling_fan"
        private const val KEY_AUTO_CHECK_ACCESSIBILITY = "auto_check_accessibility"
        private const val KEY_MINI_OVERLAY_X = "mini_overlay_x"
        private const val KEY_MINI_OVERLAY_Y = "mini_overlay_y"
        private const val KEY_MINI_OVERLAY_ALPHA = "mini_overlay_alpha"
        private const val KEY_MINI_WIDGET_SCALE = "mini_widget_scale"
        private const val KEY_MINI_OVERLAY_FONT_SP = "mini_overlay_font_sp"
        private const val KEY_MINI_SHOW_ECT = "mini_show_ect"
        private const val KEY_MINI_SHOW_VOLT = "mini_show_volt"
        private const val KEY_MINI_SHOW_SPEED = "mini_show_speed"
        private const val KEY_MINI_SHOW_RPM = "mini_show_rpm"
        private const val KEY_MINI_SHOW_CVT_OIL = "mini_show_cvt_oil"
        private const val KEY_MINI_SHOW_FUEL_LEVEL = "mini_show_fuel_level"
        private const val KEY_MINI_SHOW_COOLING_FAN = "mini_show_cooling_fan"
        private const val KEY_MINI_SHOW_LOAD = "mini_show_load"
        private const val KEY_MINI_SHOW_ALT_SLOPE = "mini_show_alt_slope"


        private const val KEY_STARTUP_GREETING = "startup_greeting"
        private const val KEY_CUSTOM_GREETING_TEMPLATE = "custom_greeting_template"
        private const val KEY_STARTUP_GREETING_DELAY_SEC = "startup_greeting_delay_sec"
        private const val KEY_MIC_SENSITIVITY_PCT = "mic_sensitivity_pct"
        private const val KEY_AUTO_SKIP_YT_ADS = "auto_skip_yt_ads"
        private const val KEY_PREFERRED_YOUTUBE_APP = "preferred_youtube_app"
        private const val KEY_PREFERRED_NAV_APP = "preferred_nav_app"
        private const val KEY_OVERSPEED_ALERT_ENABLED = "overspeed_alert_enabled"
        private const val KEY_OVERSPEED_LIMIT_KMH = "overspeed_limit_kmh"
        private const val KEY_HEADLIGHT_REMINDER = "headlight_reminder"
        private const val KEY_EXIT_REMINDER = "exit_reminder"
        private const val KEY_HOME_LAT = "saved_home_lat"
        private const val KEY_HOME_LON = "saved_home_lon"
        private const val KEY_WORK_LAT = "saved_work_lat"
        private const val KEY_WORK_LON = "saved_work_lon"
        private const val KEY_GEMINI_CHAT_URL = "gemini_chat_url"
        private const val KEY_COPILOT_ATTACH_TELEMETRY = "copilot_attach_telemetry"
        private const val KEY_DRIVE_MOOD = "drive_mood"
        private const val KEY_DAY_DRIVE_MOOD = "day_drive_mood"
        private const val KEY_AUTO_NIGHT_MOOD = "auto_night_mood"
        private const val KEY_SPEED_AUTO_VOLUME = "speed_auto_volume"
        private const val KEY_CONTEXT_AUTO_MUSIC = "context_auto_music_enabled"
        private const val KEY_CABIN_CARE_SOUND = "cabin_care_sound_enabled"
        private const val KEY_REVERSE_AUTO_HIDE = "reverse_auto_hide"
        private const val KEY_COMPANION_MODE = "companion_mode"
        private const val KEY_AMBIENT_MIC_WATCH = "ambient_mic_watch"
        private const val KEY_FUEL_VE_MULT = "fuel_ve_mult"
        private const val KEY_PARKED_LAT = "parked_lat"
        private const val KEY_PARKED_LON = "parked_lon"
        private const val KEY_PARKED_TIME_MS = "parked_time_ms"
        private const val KEY_DRIVER_NAME = "driver_name"
        private const val KEY_ROLLOFF_REMINDER = "rolloff_reminder"
        private const val KEY_BODY_SENSOR_PROBE = "body_sensor_probe"
        private const val KEY_TTS_ENABLED = "tts_enabled"
        private const val KEY_WARMUP_ALERT = "warmup_alert"
        private const val KEY_RAPID_HEAT_ALERT = "rapid_heat_alert"
        private const val KEY_HIGH_RPM_ALERT = "high_rpm_alert"
        private const val KEY_ECT_WARN = "ect_warn"
        private const val KEY_ECT_DANGER = "ect_danger"
        private const val KEY_ECT_HYST = "ect_hyst"
        private const val KEY_VOLT_RUNNING_MIN = "volt_running_min"
        private const val KEY_VOLT_RUNNING_MAX = "volt_running_max"
        private const val KEY_VOLT_ACC_MIN = "volt_acc_min"
        private const val KEY_VOLT_OFFSET_V = "volt_offset_v"
        private const val KEY_VOLT_HYST = "volt_hyst"
        private const val KEY_ALERT_COOLDOWN_SEC = "alert_cooldown_sec"

        private const val KEY_CUSTOM_PID_ENABLED = "custom_pid_enabled"
        private const val KEY_CUSTOM_PID_NAME = "custom_pid_name"
        private const val KEY_CUSTOM_PID_HEADER = "custom_pid_header"
        private const val KEY_CUSTOM_PID_CMD = "custom_pid_cmd"
        private const val KEY_CUSTOM_PID_FORMULA = "custom_pid_formula"
        private const val KEY_CUSTOM_PID_UNIT = "custom_pid_unit"


        private const val KEY_SMART_AUTO_HUD = "smart_auto_hud"
        private const val KEY_DOWNHILL_ALERT = "downhill_alert"
        private const val KEY_CRANKING_MONITOR = "cranking_monitor"
        private const val KEY_HIGH_RPM_ALERT_ENABLED = "high_rpm_alert_enabled"
        private const val KEY_CSV_LOGGING = "csv_logging"
        private const val KEY_LAST_CRANKING_VOLT = "last_cranking_volt"

        private const val KEY_FAN_THERMO_WATCH = "fan_thermo_watch"
        private const val KEY_OVERHEAT_GUIDE = "overheat_guide"
        private const val KEY_AC_CUTOFF_WARN = "ac_cutoff_warn"
        private const val KEY_FUEL_TRIM_WATCH = "fuel_trim_watch"
        private const val KEY_FATIGUE_REMINDER = "fatigue_reminder"
        private const val KEY_FUEL_ECO_ENABLED = "fuel_eco_enabled"
        private const val KEY_FUEL_PRICE_VND = "fuel_price_vnd"
        private const val KEY_ALT_SLOPE_ENABLED = "alt_slope_enabled"
        private const val KEY_COOLDOWN_ASSIST_ENABLED = "cooldown_assist_enabled"
        private const val KEY_IDLING_ALERT_ENABLED = "idling_alert_enabled"
        private const val KEY_IDLING_ALERT_MIN = "idling_alert_min"
        private const val KEY_HEALTH_SCORE_ENABLED = "health_score_enabled"
        private const val KEY_MAINT_ENABLED = "maint_enabled"
        private const val KEY_TOTAL_ODO_KM = "total_odo_km"
        private const val KEY_LAST_OIL_KM = "last_oil_km"
        private const val KEY_OIL_INTERVAL_KM = "oil_interval_km"
        private const val KEY_LAST_CVT_KM = "last_cvt_km"
        private const val KEY_CVT_INTERVAL_KM = "cvt_interval_km"
        private const val KEY_INSPECTION_DATE = "inspection_date"
        private const val KEY_INSURANCE_DATE = "insurance_date"
        private const val KEY_DATE_COUNTDOWN_ENABLED = "date_countdown_enabled"
        private const val KEY_TRIP_GOODBYE_ENABLED = "trip_goodbye_enabled"
        private const val KEY_AUTO_DOWNLOAD_UPDATE = "auto_download_update"
        private const val KEY_UPDATE_ETAG = "update_etag"
        private const val KEY_UPDATE_CACHED_JSON = "update_cached_json"
        private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
        private const val KEY_ALWAYS_ON_VOICE = "always_on_voice_enabled"
        private const val KEY_FAR_FIELD_CABIN_MIC = "far_field_cabin_mic_enabled"
        private const val KEY_AUTO_LEARN_VOICES = "auto_learn_new_voices"
        private const val KEY_ONLY_REPLY_NAMED_VOICES = "only_reply_named_voices"
        private const val KEY_WAKE_WORD_ONLY_MODE = "wake_word_only_mode"
        private const val KEY_CUSTOM_WAKE_WORDS = "custom_wake_words"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_LIVE_ENABLED = "gemini_live_enabled"
        private const val KEY_GROQ_API_KEYS = "groq_api_keys"
        private const val KEY_GROQ_ENABLED = "groq_enabled"
        private const val KEY_GROQ_PRIMARY_MODEL = "groq_primary_model"
        private const val KEY_SIMPLE_BEGINNER_MODE = "simple_beginner_mode"
        private const val KEY_LAST_TIRE_CHECK_MS = "last_tire_check_ms"
        private const val KEY_PENDING_STOP_REMINDERS = "pending_stop_reminders"
        private const val KEY_EMERGENCY_CONTACT_PHONE = "emergency_contact_phone"
        private const val KEY_FAVORITE_GARAGE_PHONE = "favorite_garage_phone"
        private const val KEY_QUICK_SETUP_DISMISSED = "quick_setup_dismissed"
        private const val KEY_PARKED_TIMER_START_MS = "parked_timer_start_ms"
        private const val KEY_CHILD_BACKSEAT_REMINDER = "child_backseat_reminder"
        private const val KEY_QUIET_UNTIL_MS = "quiet_until_ms"
        private const val KEY_DETECTED_VIN = "detected_vin"
        private const val KEY_SELECTED_CAR_ID = "selected_car_id"
        private const val DEFAULT_GROQ_KEYS_B64 = "Z3NrX2k1NjFTak5VekNVS0E4WUJnOU0wV0dkeWIzRllWeFpPQmJHZHV0Vjd1M0JEdjRRNTN5M1YKZ3NrX29pelhsM2xOTVpRVHUzWHFOWFUzV0dkeWIzRll1b2FmOERqTW4zYjRvNVZEcFljNXFPZXcKZ3NrX3E2aGZyS3Q2cXZoMlJ6MW9MQVdZV0dkeWIzRllGTVREd21SWU5raUk0eEdoc3F4MDU5SEoKZ3NrXzdSYlRMUkx0QnhqbnNMcE8zZ2N3V0dkeWIzRllyMkFwRDZqVk43VkQ3QmVKdHNvNGpOUUkKZ3NrX2N0enpTc3E0THVIUDhkdDY1dUhOV0dkeWIzRlk3Z09SaHJmUVhZenI2anBmWDBDRjk0aUQKZ3NrX0hnUzFzTWlDSTAwMndFaUJqR2VnV0dkeWIzRllhMkFkSTU1QlNpemVHbnBpZ0pZeGE4djQKZ3NrX2h4bWJuQXVETXNWTXI1NXh2aVNsV0dkeWIzRll4em80NkZYM0hreWVGSnI2MDNuS1lOTGUKZ3NrX044emZ4MVlaM2VqM2UwZGVWZHhFV0dkeWIzRllKS05qU3IzSUdBYmZKczBsWU1mUUpDYXkKZ3NrX0lJbTIwUldqaW5EanZ6SmdaRnBMV0dkeWIzRllUQzZaQml6bHpWM2k5WUxBQ0FjZGM5WmYKZ3NrX2t0OW5qY0dhVGlSVmQ2dXc3QUtHV0dkeWIzRlloZE1BWTFWY3FiTnN1dGQ0SDBVMlI1YnkKZ3NrX0pjZFlWWTVGc2dOQllGTWNiUVVMV0dkeWIzRlk2aU52bUwxNEg5b1hrczhIUTh4MjBnNjcKZ3NrX0RPaVZGbHJHY0FaRVhnNFhpZWxPV0dkeWIzRll5RVVWYk8zRVJGRnJKajlEUGRHaVdzVGUKZ3NrX0tlVHYwdXZMRDZyTXJ5QzJpYXhYV0dkeWIzRllJWWoxVmJ3cmpwemc1VENaVnBBYkR5Q2EKZ3NrX3JPU1AxYzA0dTFzQkEzTU9ZendDV0dkeWIzRllaZVlPcUo0QldneXg1NjRSVzRFMXZKUFM="
        private const val DEFAULT_GEMINI_KEYS_B64 = "QVEuQWI4Uk42S0I3dFNtbkpaLUZ4UjB5aUxtYUJlRHJvcl9yM0x5a0lTY0liYmVrRk1xc3cKQVEuQWI4Uk42STh1MXVQaVZHNUt6cy04aUp1TFU4VUQydE5DeWUweDdqNXdxNEU3blNMa2cKQVEuQWI4Uk42TFppVmJzeTZnTEF3NUhVOGxWQTVWcUV2YTRPV2VudFZBdzRrems5YVJPS1E="
        private const val KEY_API_POOL_SEED_VER = "api_pool_seed_ver"
        private const val CURRENT_API_POOL_SEED_VER = 213
        const val DEFAULT_WAKE_WORDS_CSV = "fadil, con vợ, xe ơi, trợ lý"
        private const val KEY_CURIOUS_STRANGER_NAMING = "curious_stranger_naming"
        private const val KEY_BARGE_IN_PRIORITY_LISTEN = "barge_in_priority_listen_v2"
        private const val KEY_CAM360_PACKAGE = "cam360_package"
        private const val KEY_VOICE_NOTES_JSON = "voice_notes_json"
        private const val KEY_ZING_PLAY_MODE = "lab_zing_play_mode"
        private const val KEY_USE_FROZEN_ZING_HIDDEN = "use_frozen_zing_hidden_player"
        private const val KEY_MIC_PRESET_MODE = "lab_mic_preset_mode"
        private const val KEY_MIC_AUDIO_SOURCE_OVERRIDE = "lab_mic_audio_source_override"
        private const val KEY_LAB_FEATURE_RATINGS = "lab_feature_ratings"
        private const val KEY_LAB_ENABLE_DPDFNET = "lab_enable_dpdfnet"
        private const val KEY_LAB_ENABLE_CAR_MIC_DSP = "lab_enable_car_mic_dsp"
        private const val KEY_LAB_END_OF_SPEECH_MS = "lab_end_of_speech_ms"
        private const val KEY_LAB_PREFER_GOOGLE_MAPS = "lab_prefer_google_maps"
        private const val KEY_LAB_BYPASS_VOICE_GATES = "lab_bypass_voice_gates"
        private const val KEY_WIDGET_SCALE_PERCENT = "widget_scale_percent"
        private const val KEY_LAB_LOG_HISTORY = "lab_log_history"
        private const val KEY_OBD_CAPABILITY_MATRIX = "obd_capability_matrix"
        private const val KEY_STEERING_WHEEL_PTT_ONLY = "steering_wheel_ptt_only"
        private const val KEY_INTERCEPT_KIKI_ON_STEERING = "intercept_kiki_on_steering"
        private const val KEY_CUSTOM_STEERING_VOICE_KEYCODE = "custom_steering_voice_keycode"




    }
}
