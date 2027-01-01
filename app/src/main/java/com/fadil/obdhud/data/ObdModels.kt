package com.fadil.obdhud.data

enum class ConnectionMode {
    BLUETOOTH_SPP,
    BLUETOOTH_BLE,
    WIFI_TCP,
    USB_SERIAL
}

enum class ConnectionState(val labelVi: String) {
    DISCONNECTED("Chưa kết nối"),
    CONNECTING("Đang kết nối..."),
    INITIALIZING("Khởi tạo ELM327..."),
    CONNECTED("Đã kết nối"),
    RECONNECTING("Đang nối lại..."),
    DEMO("Chế độ Mô phỏng"),
    ERROR("Lỗi kết nối")
}

enum class ObdProtocol(val atCode: String, val labelVi: String) {
    AUTO("0", "Tự động dò (ATSP0)"),
    CAN_11BIT_500K("6", "CAN 11-bit 500k (ATSP6 - Khuyên dùng Fadil/Opel Karl)"),
    CAN_29BIT_500K("7", "CAN 29-bit 500k (ATSP7)"),
    CAN_11BIT_250K("8", "CAN 11-bit 250k (ATSP8)"),
    CAN_29BIT_250K("9", "CAN 29-bit 250k (ATSP9)")
}

enum class HudStyle(val labelVi: String) {
    HORIZONTAL_BAR("Thanh ngang siêu gọn (Không che Vietmap)"),
    VERTICAL_CARD("Thẻ dọc chi tiết"),
    BUBBLE_ONLY("Nút tròn tối giản")
}

enum class EdgeLedMode(val labelVi: String, val usesMusicAudio: Boolean = false) {
    MUSIC_REACTIVE("Viền RGB 4 cạnh nháy nhạc (Cơ bản)", true),
    MUSIC_EQ_OVERLAY("Đánh nhạc cột sóng mờ trên màn (Equalizer VIP)", true),
    MUSIC_WAVE_OVERLAY("Sóng âm lụa mờ xuyên màn (Silk Wave VIP)", true),
    VIP_AURORA_PULSE("Cực quang 4 góc tỏa mờ (Maybach Aurora)", true),
    VIP_STROBE_BEAM("Tia sao chổi đua đuổi 4 cạnh (Sport Comet)", true),
    ENGINE_AMBIENT("Theo vòng tua & nhiệt động cơ", false),
    ALERT_ONLY("Chỉ sáng khi có cảnh báo", false)
}

enum class DriveMood(val labelVi: String, val shortLabel: String) {
    CHILL("Thư giãn", "✨ Thư giãn"),
    MOUNTAIN("Đổ đèo", "⛰️ Đổ đèo"),
    NIGHT_CALM("Lái đêm", "🌃 Lái đêm")
}

enum class TtsVoicePreset(
    val labelVi: String,
    val defaultRate: Float,
    val defaultPitch: Float
) {
    SWEET_YOUNG("Nữ trẻ trung, ngọt ngào (Khuyên dùng)", 1.00f, 1.18f),
    ORIGINAL_DEFAULT("Mặc định ban đầu (Hệ thống)", 1.08f, 1.03f),
    WARM_CALM("Nữ trầm ấm, điềm đạm", 0.92f, 1.02f),
    NEWS_CLEAR("Phát thanh rõ ràng, nhanh gọn", 1.08f, 1.04f),
    MALE_WARM("Giọng nam trầm ấm", 0.98f, 0.94f)
}

enum class AlertLevel {
    NORMAL,
    WARNING,
    DANGER
}

data class TelemetryData(
    val coolantTempC: Int? = null,
    val ectRiseRatePerMin: Double = 0.0,
    val voltageV: Double? = null,
    val voltageSource: String = "",
    val rpm: Int? = null,
    val speedKmh: Int? = null,
    val engineLoadPct: Double? = null,
    val throttlePct: Double? = null,
    val intakeTempC: Int? = null,
    val mapKpa: Int? = null,
    val stftPct: Double? = null,
    val ltftPct: Double? = null,
    val fuelLevelPct: Int? = null,
    val ambientTempC: Int? = null,
    val oilTempC: Double? = null,
    val acPressureKpa: Double? = null,
    val catalystTempC: Double? = null,
    val coolingFanPct: Double? = null,
    val misfireCylTotal: Int? = null,
    val mafGramsPerSec: Double? = null,
    val timingAdvanceDeg: Double? = null,
    val o2B1S1Volts: Double? = null,
    val o2B1S2Volts: Double? = null,
    val baroKpa: Int? = null,
    val distSinceClearKm: Int? = null,
    val warmupsSinceClear: Int? = null,
    val evapPurgePct: Double? = null,
    val knockVolts: Double? = null,
    val misfireHistoryTotal: Int? = null,
    val customPidLabel: String = "",
    val customPidValue: Double? = null,
    val customPidUnit: String = "",
    val isHeavyClimb: Boolean = false,
    val seatbeltUnbuckled: Boolean? = null,
    val doorAjar: Boolean? = null,
    val openDoorsSummary: String = "",
    val isLongDownhillD: Boolean = false,
    val crankingMinVoltV: Double? = null,
    val tripDurationSec: Long = 0L,
    val instantFuelLPer100Km: Double? = null,
    val instantFuelLPerHour: Double? = null,
    val tripFuelLiters: Double = 0.0,
    val tripFuelCostVnd: Long = 0L,
    val ecoScore: Int = 100,
    val altitudeM: Int? = null,
    val slopePct: Double? = null,
    val idlingDurationSec: Long = 0L,
    val needsCooldownAssist: Boolean = false,
    val vehicleHealthScore: Int = 100,
    val vehicleHealthSummary: String = "Đang đánh giá...",
    val alertLevel: AlertLevel = AlertLevel.NORMAL,
    val activeAlertText: String = "",
    val isOxproStandalone: Boolean = false,
    val headingVi: String = "",
    val gpsAccuracyM: Int? = null,
    val gForce: Double = 0.0,
    val peakBrakeG: Double = 0.0,
    val peakCornerG: Double = 0.0,
    val headUnitTempC: Int? = null,
    val freeRamPct: Int? = null,
    val wifiLevel: Int = -1,
    val isOnline: Boolean = false,
    val hardBrakeEventMs: Long = 0L,
    val sharpCornerEventMs: Long = 0L,
    val roughRoadEventMs: Long = 0L,
    val steeringAngleDeg: Int? = null,
    val steeringSource: String = "",
    val lastUpdatedMs: Long = 0L
)

data class TripStats(
    val distanceKm: Double = 0.0,
    val durationSec: Long = 0L,
    val avgSpeedKmh: Double = 0.0,
    val peakEctC: Int? = null,
    val minVoltV: Double? = null,
    val maxVoltV: Double? = null,
    val peakRpm: Int? = null,
    val peakLoadPct: Double? = null,
    val tripFuelLiters: Double = 0.0,
    val tripFuelCostVnd: Long = 0L,
    val ecoScore: Int = 100,
    val ectHistory: List<Int> = emptyList(),
    val alertLog: List<String> = emptyList(),
    val best0To60Sec: Double? = null,
    val best0To100Sec: Double? = null
)

data class CustomPidConfig(
    val enabled: Boolean = false,
    val name: String = "Dầu hộp số CVT",
    val header: String = "",
    val command: String = "221940",
    val formula: String = "A-40",
    val unit: String = "°C"
)

data class DtcItem(
    val code: String,
    val isPending: Boolean,
    val titleVi: String,
    val descriptionVi: String,
    val severity: String,
    val actionVi: String = "",
    val canDriveVi: String = ""
)

data class DtcScanResult(
    val storedCodes: List<DtcItem> = emptyList(),
    val pendingCodes: List<DtcItem> = emptyList(),
    val rawResponse: String = "",
    val errorMessage: String? = null
)
