package com.fadil.obdhud.obd

import android.content.Context
import com.fadil.obdhud.data.ConnectionMode
import com.fadil.obdhud.data.ConnectionState
import com.fadil.obdhud.data.CustomPidConfig
import com.fadil.obdhud.data.CarKnowledgeRepository
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.dtc.DtcParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Quản lý vòng đời kết nối ELM327 V1.5 (Bluetooth SPP / Wi-Fi TCP),
 * khởi tạo chuẩn ATZ/ATE0/ATL0/ATS0/ATSPx, polling tuần tự chống treo adapter
 * và tự động kết nối lại êm ái khi tắt/mở khóa xe.
 */
class Elm327Manager(
    private val context: Context,
    private val prefs: PrefsManager,
    private val onTelemetryUpdated: (TelemetryData) -> Unit,
    private val onNewActiveDtcDetected: (milOn: Boolean, codes: List<String>) -> Unit = { _, _ -> }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ioMutex = Mutex()

    private var transport: ElmTransport? = null
    private var pollingJob: Job? = null

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _statusDetail = MutableStateFlow("Sẵn sàng kết nối")
    val statusDetail: StateFlow<String> = _statusDetail.asStateFlow()

    private var latestTelemetry = TelemetryData()
    private var controlModuleVoltUnsupported = false
    private var controlModuleVoltFailCount = 0
    private var fuelLevelUnsupported = false
    private var fuelLevelFailCount = 0
    private var ambientTempUnsupported = false
    private var oilTempUnsupported = false
    private var oilTempFailCount = 0
    private var acPressureUnsupported = false
    private var acPressureFailCount = 0
    private var catalystUnsupported = false
    private var catalystFailCount = 0
    private var coolingFanUnsupported = false
    private var coolingFanFailCount = 0
    private var misfireUnsupported = false
    private var misfireFailCount = 0
    private var mafUnsupported = false
    private var mafFailCount = 0
    private var timingUnsupported = false
    private var timingFailCount = 0
    private var o2B1S1Unsupported = false
    private var o2B1S1FailCount = 0
    private var o2B1S2Unsupported = false
    private var o2B1S2FailCount = 0
    private var baroUnsupported = false
    private var baroFailCount = 0
    private var distClearUnsupported = false
    private var distClearFailCount = 0
    private var warmupClearUnsupported = false
    private var warmupClearFailCount = 0
    private var evapUnsupported = false
    private var evapFailCount = 0
    private var knockUnsupported = false
    private var knockFailCount = 0
    private var misfireHistUnsupported = false
    private var misfireHistFailCount = 0

    @Volatile
    private var scanPaused = false

    fun setScanPaused(paused: Boolean) {
        scanPaused = paused
    }
    private var ambientTempFailCount = 0
    private var bodySensorUnsupported = false
    private var bodyProbeFailCount = 0
    private var pollCycleCount = 0

    fun start() {
        if (pollingJob?.isActive == true) return
        pollingJob = scope.launch {
            var reconnectDelayMs = 2000L
            while (isActive) {
                if ((prefs.connectionMode == ConnectionMode.BLUETOOTH_SPP || prefs.connectionMode == ConnectionMode.BLUETOOTH_BLE) && prefs.btDeviceAddress.isBlank()) {
                    _connectionState.value = ConnectionState.DISCONNECTED
                    _statusDetail.value = "Chế độ OXPRO GPS (chưa chọn dongle OBD2)"
                    break
                }
                try {
                    connectAndInit()
                    reconnectDelayMs = 2000L
                    runPollingLoop()
                } catch (ce: CancellationException) {
                    closeTransportQuietly()
                    throw ce
                } catch (e: Exception) {
                    closeTransportQuietly()
                    if (!isActive) break
                    _connectionState.value = ConnectionState.RECONNECTING
                    _statusDetail.value = e.message ?: "Mất kết nối ELM327"
                    // Reset dữ liệu cũ khi xe tắt máy/ngắt nguồn để tránh hiển thị số treo
                    latestTelemetry = TelemetryData()
                    onTelemetryUpdated(latestTelemetry)
                    delay(reconnectDelayMs)
                    reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(15000L)
                }
            }
        }
    }

    fun stop() {
        pollingJob?.cancel()
        pollingJob = null
        closeTransportQuietly()
        _connectionState.value = ConnectionState.DISCONNECTED
        _statusDetail.value = "Đã ngắt kết nối"
    }

    fun reconnectNow() {
        stop()
        start()
    }

    private suspend fun connectAndInit() {
        _connectionState.value = ConnectionState.CONNECTING
        val newTransport: ElmTransport = when (prefs.connectionMode) {
            ConnectionMode.BLUETOOTH_SPP -> {
                val mac = prefs.btDeviceAddress
                if (mac.isBlank()) {
                    _connectionState.value = ConnectionState.ERROR
                    throw IOException("Chưa chọn dongle Bluetooth trong Cài đặt")
                }
                _statusDetail.value = "Kết nối Bluetooth ${prefs.btDeviceName.ifBlank { mac }}..."
                BluetoothSppTransport(context, mac)
            }
            ConnectionMode.BLUETOOTH_BLE -> {
                val mac = prefs.btDeviceAddress
                if (mac.isBlank()) {
                    _connectionState.value = ConnectionState.ERROR
                    throw IOException("Chưa chọn dongle Bluetooth BLE trong Cài đặt")
                }
                _statusDetail.value = "Kết nối BLE 4.0 ${prefs.btDeviceName.ifBlank { mac }}..."
                BluetoothBleTransport(context, mac)
            }
            ConnectionMode.WIFI_TCP -> {
                _statusDetail.value = "Kết nối Wi-Fi ${prefs.wifiHost}:${prefs.wifiPort}..."
                WifiTcpTransport(prefs.wifiHost, prefs.wifiPort)
            }
            ConnectionMode.USB_SERIAL -> {
                _statusDetail.value = "Kết nối cáp OBD2 USB OTG..."
                UsbSerialElmTransport(context)
            }
        }

        ioMutex.withLock {
            try {
                newTransport.connect()
            } catch (e: Throwable) {
                runCatching { newTransport.close() }
                throw e
            }
            transport = newTransport
            _connectionState.value = ConnectionState.INITIALIZING
            _statusDetail.value = "Khởi tạo ELM327..."

            // Chuỗi lệnh khởi tạo chuẩn cho ELM327 V1.5 PIC18F25K80
            newTransport.sendCommand("ATZ", 3500L)
            delay(300)
            newTransport.sendCommand("ATE0") // Tắt echo
            newTransport.sendCommand("ATL0") // Tắt linefeeds
            newTransport.sendCommand("ATS0") // Tắt khoảng trắng để parse nhanh hơn
            newTransport.sendCommand("ATH0") // Tắt header mặc định
            newTransport.sendCommand("ATSP${prefs.obdProtocol.atCode}") // ATSP0 hoặc CAN thủ công

            // Gửi 1 lệnh nhẹ để kích hoạt dò giao thức ECU
            runCatching { newTransport.sendCommand("0100", 4000L) }
            runCatching {
                val vinRaw = newTransport.sendCommand("0902", 2200L)
                val parsedVin = CarKnowledgeRepository.parseVinFromObdHex(vinRaw)
                if (!parsedVin.isNullOrBlank()) {
                    prefs.detectedVin = parsedVin
                    val lowBrand = CarKnowledgeRepository.decodeVinSummary(context, parsedVin).lowercase()
                    if (lowBrand.contains("vinfast") && prefs.selectedCarId.isBlank()) {
                        prefs.selectedCarId = "vinfast_fadil"
                    }
                }
            }
        }

        controlModuleVoltUnsupported = false
        controlModuleVoltFailCount = 0
        catalystUnsupported = false
        catalystFailCount = 0
        coolingFanUnsupported = false
        coolingFanFailCount = 0
        misfireUnsupported = false
        misfireFailCount = 0
        mafUnsupported = false
        mafFailCount = 0
        timingUnsupported = false
        timingFailCount = 0
        o2B1S1Unsupported = false
        o2B1S1FailCount = 0
        o2B1S2Unsupported = false
        o2B1S2FailCount = 0
        baroUnsupported = false
        baroFailCount = 0
        distClearUnsupported = false
        distClearFailCount = 0
        warmupClearUnsupported = false
        warmupClearFailCount = 0
        evapUnsupported = false
        evapFailCount = 0
        knockUnsupported = false
        knockFailCount = 0
        misfireHistUnsupported = false
        misfireHistFailCount = 0
        fuelLevelUnsupported = false
        fuelLevelFailCount = 0
        ambientTempUnsupported = false
        oilTempUnsupported = false
        oilTempFailCount = 0
        acPressureUnsupported = false
        acPressureFailCount = 0
        ambientTempFailCount = 0
        bodySensorUnsupported = false
        bodyProbeFailCount = 0
        pollCycleCount = 0
        _connectionState.value = ConnectionState.CONNECTED
        _statusDetail.value = "Đã kết nối (${prefs.obdProtocol.atCode})"
    }

    private suspend fun runPollingLoop() {
        var consecutiveNoData = 0
        var lastReportedDtcSet: Set<String> = emptySet()
        var lastMilOnState = false
        while (currentCoroutineContext().isActive && transport?.isConnected == true) {
            if (scanPaused) {
                delay(150L)
                continue
            }
            val stepDelay = prefs.pollDelayMs
            pollCycleCount++

            var gotAnyValidData = false
            var ect = latestTelemetry.coolantTempC
            var volt = latestTelemetry.voltageV
            var voltSrc = latestTelemetry.voltageSource
            var rpm = latestTelemetry.rpm
            var speed = latestTelemetry.speedKmh
            var load = latestTelemetry.engineLoadPct
            var throttle = latestTelemetry.throttlePct
            var iat = latestTelemetry.intakeTempC
            var mapKpa = latestTelemetry.mapKpa
            var stft = latestTelemetry.stftPct
            var ltft = latestTelemetry.ltftPct
            var fuelLevelPct = latestTelemetry.fuelLevelPct
            var ambientTempC = latestTelemetry.ambientTempC
            var oilTempC = latestTelemetry.oilTempC
            var acPressureKpa = latestTelemetry.acPressureKpa
            var catalystTempC = latestTelemetry.catalystTempC
            var coolingFanPct = latestTelemetry.coolingFanPct
            var misfireCylTotal = latestTelemetry.misfireCylTotal
            var mafGramsPerSec = latestTelemetry.mafGramsPerSec
            var timingAdvanceDeg = latestTelemetry.timingAdvanceDeg
            var o2B1S1Volts = latestTelemetry.o2B1S1Volts
            var o2B1S2Volts = latestTelemetry.o2B1S2Volts
            var baroKpa = latestTelemetry.baroKpa
            var distSinceClearKm = latestTelemetry.distSinceClearKm
            var warmupsSinceClear = latestTelemetry.warmupsSinceClear
            var evapPurgePct = latestTelemetry.evapPurgePct
            var knockVolts = latestTelemetry.knockVolts
            var misfireHistoryTotal = latestTelemetry.misfireHistoryTotal
            var customVal = latestTelemetry.customPidValue
            var seatbeltUnbuckled = latestTelemetry.seatbeltUnbuckled
            var doorAjar = latestTelemetry.doorAjar

            // 1. Nhiệt độ nước làm mát (01 05) - luôn ưu tiên đọc mỗi vòng
            safeQuery("0105")?.let { raw ->
                PidParser.parseCoolantTemp(raw)?.let { ect = it; gotAnyValidData = true }
            }
            delay(stepDelay)

            // 2. Vòng tua máy (01 0C) - cần để biết động cơ đang nổ máy hay chỉ bật khóa ACC
            safeQuery("010C")?.let { raw ->
                PidParser.parseRpm(raw)?.let { rpm = it; gotAnyValidData = true }
            }
            delay(stepDelay)

            // 3. Điện áp hệ thống (01 42, dự phòng ATRV nếu ECU không trả 01 42)
            var voltOk = false
            if (!controlModuleVoltUnsupported) {
                val raw42 = safeQuery("0142")
                val parsed42 = raw42?.let { PidParser.parseControlModuleVoltage(it) }
                val voltOffset = prefs.voltOffsetV.toDouble()
                if (parsed42 != null) {
                    volt = (parsed42 + voltOffset).coerceIn(5.0, 18.5)
                    voltSrc = "ECU"
                    voltOk = true
                    controlModuleVoltFailCount = 0
                    gotAnyValidData = true
                } else if (gotAnyValidData && raw42 != null && raw42.uppercase().contains("NO DATA")) {
                    // Chỉ đánh dấu xe không hỗ trợ 0142 nếu ECU vẫn đang trả lời 0105/010C mà 0142 xịt 5 lần liên tiếp
                    controlModuleVoltFailCount++
                    if (controlModuleVoltFailCount >= 5) controlModuleVoltUnsupported = true
                }
            }
            val engineOffNow = (rpm ?: 0) <= 50
            if (!voltOk || (engineOffNow && (pollCycleCount == 2 || pollCycleCount % 3 == 0))) {
                val voltOffset = prefs.voltOffsetV.toDouble()
                safeQuery("ATRV")?.let { raw ->
                    PidParser.parseAtrvVoltage(raw)?.let { atrvRaw ->
                        val atrvAdj = (atrvRaw + voltOffset).coerceIn(5.0, 18.5)
                        // Khi chỉ bật khóa ON chưa nổ máy (0 rpm), 0142 tại chân ECU hay bị sụt ~0.7–1.0V qua rơ-le chính;
                        // nếu ATRV (chân 16 nguồn thẳng từ ắc quy) cao hơn >= 0.3V thì ưu tiên ATRV để khớp cọc bình/tẩu sạc!
                        if (!voltOk || (engineOffNow && atrvAdj in 10.5..14.8 && (volt == null || atrvAdj >= volt!! + 0.3))) {
                            volt = atrvAdj
                            voltSrc = "ATRV"
                        }
                        // KHÔNG set gotAnyValidData = true cho ATRV vì ATRV chỉ đọc mạch nội bộ cục Vgate,
                        // nếu ECU mất đồng bộ CAN bus sau khi đề nổ (sụt áp 9V) thì phải phát hiện để tự hồi phục ngay!
                    }
                }
            }
            // Nấc phụ kiện / bật khóa ON chưa nổ máy (rpm <= 50):
            // Ưu tiên số 1: Đọc trực tiếp điện áp thật từ hộp Canbus/OXPRO CAN[203] (khớp tuyệt đối đồng hồ tẩu sạc / cọc bình).
            // Dự phòng: Nếu chưa có CAN[203], tự bù +1.0V cho sụt áp cổng OBD2 trên Fadil. Khi nổ máy giữ nguyên điện áp ECU/RVC 100%!
            if (engineOffNow) {
                val oxproVolt = FytSyuCanbusBridge.getFreshBatteryVolt()
                if (oxproVolt != null && oxproVolt in 9.0..15.5) {
                    volt = oxproVolt
                    voltSrc = "OXPRO"
                } else if (volt != null && volt!! in 9.5..12.1) {
                    volt = (volt!! + 1.0).coerceAtMost(12.8)
                }
            } else if (volt == null) {
                val oxproVolt = FytSyuCanbusBridge.getFreshBatteryVolt()
                if (oxproVolt != null && oxproVolt in 9.0..15.5) {
                    volt = oxproVolt
                    voltSrc = "OXPRO"
                }
            }
            delay(stepDelay)

            // 4. Tốc độ (01 0D) & Tải động cơ (01 04)
            if (prefs.showSpeed || pollCycleCount % 2 == 0) {
                safeQuery("010D")?.let { raw ->
                    PidParser.parseSpeed(raw)?.let { speed = it; gotAnyValidData = true }
                }
                delay(stepDelay)
            }
            if (prefs.showLoad || pollCycleCount % 2 == 1) {
                safeQuery("0104")?.let { raw ->
                    PidParser.parseEngineLoad(raw)?.let { load = it; gotAnyValidData = true }
                }
                delay(stepDelay)
            }

            // 5. Bướm ga (01 11) & Fuel Trim (01 06, 01 07) - giãn nhịp để giữ ổn định adapter
            if (prefs.showThrottle || pollCycleCount % 3 == 0) {
                safeQuery("0111")?.let { raw ->
                    PidParser.parseThrottle(raw)?.let { throttle = it; gotAnyValidData = true }
                }
                delay(stepDelay)
            }
            if (prefs.showFuelTrim || pollCycleCount % 4 == 0) {
                safeQuery("0106")?.let { raw ->
                    PidParser.parseFuelTrim(raw, "06")?.let { stft = it; gotAnyValidData = true }
                }
                delay(stepDelay)
                safeQuery("0107")?.let { raw ->
                    PidParser.parseFuelTrim(raw, "07")?.let { ltft = it; gotAnyValidData = true }
                }
                delay(stepDelay)
            }


            if (pollCycleCount % 4 == 2) {
                safeQuery("010F")?.let { raw ->
                    PidParser.parseIntakeTemp(raw)?.let { iat = it; gotAnyValidData = true }
                }
                delay(stepDelay)
                safeQuery("010B")?.let { raw ->
                    PidParser.parseMapKpa(raw)?.let { mapKpa = it; gotAnyValidData = true }
                }
                delay(stepDelay)
            }

            // 5B. Mức xăng trong bình (01 2F) - đọc mỗi 6 vòng để xe biết tự kêu đói khi gần hết xăng
            if (!fuelLevelUnsupported && (pollCycleCount == 1 || pollCycleCount % 6 == 0)) {
                val raw2f = safeQuery("012F")
                val parsedFuel = raw2f?.let { PidParser.parseFuelLevelPct(it) }
                if (parsedFuel != null) {
                    fuelLevelPct = parsedFuel
                    fuelLevelFailCount = 0
                    gotAnyValidData = true
                } else if (raw2f != null && raw2f.uppercase().contains("NO DATA")) {
                    fuelLevelFailCount++
                    if (fuelLevelFailCount >= 3) fuelLevelUnsupported = true
                }
                delay(stepDelay)
            }

            // 5C. Nhiệt độ môi trường ngoài xe (01 46) - đọc mỗi 8 vòng (tự bỏ qua sau 3 lần NO DATA)
            if (!ambientTempUnsupported && (pollCycleCount == 1 || pollCycleCount % 8 == 0)) {
                val raw46 = safeQuery("0146")
                val parsedAmb = raw46?.let { PidParser.parseAmbientTemp(it) }
                if (parsedAmb != null) {
                    ambientTempC = parsedAmb
                    ambientTempFailCount = 0
                    gotAnyValidData = true
                } else if (raw46 != null && raw46.uppercase().contains("NO DATA")) {
                    ambientTempFailCount++
                    if (ambientTempFailCount >= 3) ambientTempUnsupported = true
                }
                delay(stepDelay)
            }

            // 5D. Nhiệt độ dầu máy ECU GM/Fadil (22 00 5C, A-40 °C) - đọc mỗi 15 vòng (~15s), tự tắt sau 3 lần NO DATA
            if (!oilTempUnsupported && (pollCycleCount == 6 || pollCycleCount % 15 == 0)) {
                val rawOil = safeQuery("22005C", 1800L)
                val parsedOil = rawOil?.let { PidParser.parseCustomPid(it, "22005C", "A-40") }
                if (parsedOil != null && parsedOil in -20.0..180.0) {
                    oilTempC = parsedOil
                    oilTempFailCount = 0
                    gotAnyValidData = true
                } else if (rawOil != null && (rawOil.uppercase().contains("NO DATA") || rawOil.uppercase().contains("7F 22"))) {
                    oilTempFailCount++
                    if (oilTempFailCount >= 3) oilTempUnsupported = true
                }
                delay(stepDelay)
            }

            // 5E. Áp suất gas điều hòa A/C GM/Fadil (22 11 44, A*10 kPa) - đọc mỗi 20 vòng (~20s), tự tắt sau 3 lần NO DATA
            if (!acPressureUnsupported && (pollCycleCount == 7 || pollCycleCount % 20 == 0)) {
                val rawAc = safeQuery("221144", 1800L)
                val parsedAc = rawAc?.let { PidParser.parseCustomPid(it, "221144", "A*10") }
                if (parsedAc != null && parsedAc in 0.0..3500.0) {
                    acPressureKpa = parsedAc
                    acPressureFailCount = 0
                    gotAnyValidData = true
                } else if (rawAc != null && (rawAc.uppercase().contains("NO DATA") || rawAc.uppercase().contains("7F 22"))) {
                    acPressureFailCount++
                    if (acPressureFailCount >= 3) acPressureUnsupported = true
                }
                delay(stepDelay)
            }

            // 5F. Nhiệt độ bầu xúc tác khí thải (01 3C, ((A*256)+B)/10 - 40 °C) — đọc mỗi 25 vòng (~25s)
            if (!catalystUnsupported && (pollCycleCount == 8 || pollCycleCount % 25 == 0)) {
                val rawCat = safeQuery("013C", 1800L)
                val parsedCat = rawCat?.let { PidParser.parseCustomPid(it, "013C", "((A*256)+B)/10-40") }
                if (parsedCat != null && parsedCat in -20.0..1200.0) {
                    catalystTempC = parsedCat
                    catalystFailCount = 0
                    gotAnyValidData = true
                } else if (rawCat != null && rawCat.uppercase().contains("NO DATA")) {
                    catalystFailCount++
                    if (catalystFailCount >= 3) catalystUnsupported = true
                }
                delay(stepDelay)
            }

            // 5G. Lệnh quạt két nước GM/Fadil (7E0 / 22 11 A1, A*100/255 %) — đọc mỗi 20 vòng (~20s)
            if (!coolingFanUnsupported && ((rpm ?: 0) > 200 || (ect ?: 0) >= 85) && (pollCycleCount == 9 || pollCycleCount % 20 == 0)) {
                val rawFan = safeQuery("2211A1", 1800L)
                val parsedFan = rawFan?.let { PidParser.parseCustomPid(it, "2211A1", "A*100/255") }
                if (parsedFan != null && parsedFan in 0.0..100.0) {
                    coolingFanPct = parsedFan
                    coolingFanFailCount = 0
                    gotAnyValidData = true
                } else if (rawFan != null && (rawFan.uppercase().contains("NO DATA") || rawFan.uppercase().contains("7F 22"))) {
                    coolingFanFailCount++
                    if (coolingFanFailCount >= 3) coolingFanUnsupported = true
                }
                delay(stepDelay)
            }

            // 5H. Đếm bỏ máy 4 xi-lanh GM/Fadil (22 11 EA..ED) — đọc mỗi 30 vòng khi máy đang nổ
            if (!misfireUnsupported && (rpm ?: 0) > 300 && (pollCycleCount == 10 || pollCycleCount % 30 == 0)) {
                val rawM1 = safeQuery("2211EA", 1500L)
                val m1 = rawM1?.let { PidParser.parseCustomPid(it, "2211EA", "A") }
                if (m1 != null && m1 in 0.0..255.0) {
                    val m2 = safeQuery("2211EB", 1200L)?.let { PidParser.parseCustomPid(it, "2211EB", "A") } ?: 0.0
                    val m3 = safeQuery("2211EC", 1200L)?.let { PidParser.parseCustomPid(it, "2211EC", "A") } ?: 0.0
                    val m4 = safeQuery("2211ED", 1200L)?.let { PidParser.parseCustomPid(it, "2211ED", "A") } ?: 0.0
                    misfireCylTotal = (m1 + m2 + m3 + m4).toInt().coerceAtLeast(0)
                    misfireFailCount = 0
                    gotAnyValidData = true
                } else if (rawM1 != null && (rawM1.uppercase().contains("NO DATA") || rawM1.uppercase().contains("7F 22"))) {
                    misfireFailCount++
                    if (misfireFailCount >= 3) misfireUnsupported = true
                }
                delay(stepDelay)
            }

            // 5I. TẦNG 1 (3s): Lưu lượng khí nạp MAF (01 10, ((A*256)+B)/100 g/s)
            if (!mafUnsupported && (pollCycleCount == 4 || pollCycleCount % 3 == 0)) {
                val rawMaf = safeQuery("0110", 1500L)
                val parsedMaf = rawMaf?.let { PidParser.parseCustomPid(it, "0110", "((A*256)+B)/100") }
                if (parsedMaf != null && parsedMaf in 0.0..500.0) {
                    mafGramsPerSec = parsedMaf
                    mafFailCount = 0
                    gotAnyValidData = true
                } else if (rawMaf != null && rawMaf.uppercase().contains("NO DATA")) {
                    mafFailCount++
                    if (mafFailCount >= 3) mafUnsupported = true
                }
                delay(stepDelay)
            }

            // 5J. TẦNG 2 (20s): Góc đánh lửa sớm (01 0E, A/2 - 64 °)
            if (!timingUnsupported && (pollCycleCount == 5 || pollCycleCount % 20 == 0)) {
                val rawTim = safeQuery("010E", 1500L)
                val parsedTim = rawTim?.let { PidParser.parseCustomPid(it, "010E", "A/2-64") }
                if (parsedTim != null && parsedTim in -64.0..64.0) {
                    timingAdvanceDeg = parsedTim
                    timingFailCount = 0
                    gotAnyValidData = true
                } else if (rawTim != null && rawTim.uppercase().contains("NO DATA")) {
                    timingFailCount++
                    if (timingFailCount >= 3) timingUnsupported = true
                }
                delay(stepDelay)
            }

            // 5K. TẦNG 2 (25s): Cảm biến Oxy trước & sau bầu xúc tác (01 14 & 01 15, A/200 V)
            if (!o2B1S1Unsupported && (pollCycleCount == 11 || pollCycleCount % 25 == 0)) {
                val rawO1 = safeQuery("0114", 1500L)
                val parsedO1 = rawO1?.let { PidParser.parseCustomPid(it, "0114", "A/200") }
                if (parsedO1 != null && parsedO1 in 0.0..1.5) {
                    o2B1S1Volts = parsedO1
                    o2B1S1FailCount = 0
                    gotAnyValidData = true
                } else if (rawO1 != null && rawO1.uppercase().contains("NO DATA")) {
                    o2B1S1FailCount++
                    if (o2B1S1FailCount >= 3) o2B1S1Unsupported = true
                }
                delay(stepDelay)
            }
            if (!o2B1S2Unsupported && (pollCycleCount == 12 || pollCycleCount % 25 == 1)) {
                val rawO2 = safeQuery("0115", 1500L)
                val parsedO2 = rawO2?.let { PidParser.parseCustomPid(it, "0115", "A/200") }
                if (parsedO2 != null && parsedO2 in 0.0..1.5) {
                    o2B1S2Volts = parsedO2
                    o2B1S2FailCount = 0
                    gotAnyValidData = true
                } else if (rawO2 != null && rawO2.uppercase().contains("NO DATA")) {
                    o2B1S2FailCount++
                    if (o2B1S2FailCount >= 3) o2B1S2Unsupported = true
                }
                delay(stepDelay)
            }

            // 5L. TẦNG 3 GIÃN CÁCH CHẬM (lúc khởi động & mỗi 2–5 phút — không làm chậm CAN bus)
            if (!baroUnsupported && (pollCycleCount == 13 || pollCycleCount % 180 == 0)) {
                val rawBaro = safeQuery("0133", 1500L)
                val parsedBaro = rawBaro?.let { PidParser.parseCustomPid(it, "0133", "A") }
                if (parsedBaro != null && parsedBaro in 50.0..115.0) {
                    baroKpa = parsedBaro.toInt()
                    baroFailCount = 0
                    gotAnyValidData = true
                } else if (rawBaro != null && rawBaro.uppercase().contains("NO DATA")) {
                    baroFailCount++
                    if (baroFailCount >= 3) baroUnsupported = true
                }
                delay(stepDelay)
            }
            if (!distClearUnsupported && (pollCycleCount == 14 || pollCycleCount % 240 == 0)) {
                val rawDist = safeQuery("0131", 1500L)
                val parsedDist = rawDist?.let { PidParser.parseCustomPid(it, "0131", "A*256+B") }
                if (parsedDist != null && parsedDist in 0.0..65535.0) {
                    distSinceClearKm = parsedDist.toInt()
                    distClearFailCount = 0
                    gotAnyValidData = true
                } else if (rawDist != null && rawDist.uppercase().contains("NO DATA")) {
                    distClearFailCount++
                    if (distClearFailCount >= 3) distClearUnsupported = true
                }
                delay(stepDelay)
            }
            if (!warmupClearUnsupported && (pollCycleCount == 15 || pollCycleCount % 240 == 1)) {
                val rawW = safeQuery("0130", 1500L)
                val parsedW = rawW?.let { PidParser.parseCustomPid(it, "0130", "A") }
                if (parsedW != null && parsedW in 0.0..255.0) {
                    warmupsSinceClear = parsedW.toInt()
                    warmupClearFailCount = 0
                    gotAnyValidData = true
                } else if (rawW != null && rawW.uppercase().contains("NO DATA")) {
                    warmupClearFailCount++
                    if (warmupClearFailCount >= 3) warmupClearUnsupported = true
                }
                delay(stepDelay)
            }
            if (!evapUnsupported && (pollCycleCount == 16 || pollCycleCount % 120 == 0)) {
                val rawEvap = safeQuery("012E", 1500L)
                val parsedEvap = rawEvap?.let { PidParser.parseCustomPid(it, "012E", "A*100/255") }
                if (parsedEvap != null && parsedEvap in 0.0..100.0) {
                    evapPurgePct = parsedEvap
                    evapFailCount = 0
                    gotAnyValidData = true
                } else if (rawEvap != null && rawEvap.uppercase().contains("NO DATA")) {
                    evapFailCount++
                    if (evapFailCount >= 3) evapUnsupported = true
                }
                delay(stepDelay)
            }
            if (!knockUnsupported && (rpm ?: 0) > 300 && (pollCycleCount == 17 || pollCycleCount % 60 == 0)) {
                val rawKn = safeQuery("2211A6", 1500L)
                val parsedKn = rawKn?.let { PidParser.parseCustomPid(it, "2211A6", "A*5/255") }
                if (parsedKn != null && parsedKn in 0.0..5.5) {
                    knockVolts = parsedKn
                    knockFailCount = 0
                    gotAnyValidData = true
                } else if (rawKn != null && (rawKn.uppercase().contains("NO DATA") || rawKn.uppercase().contains("7F 22"))) {
                    knockFailCount++
                    if (knockFailCount >= 3) knockUnsupported = true
                }
                delay(stepDelay)
            }
            if (!misfireHistUnsupported && (pollCycleCount == 18 || pollCycleCount % 300 == 0)) {
                val rawH1 = safeQuery("221201", 1500L)
                val h1 = rawH1?.let { PidParser.parseCustomPid(it, "221201", "A") }
                if (h1 != null && h1 in 0.0..255.0) {
                    val h2 = safeQuery("221202", 1200L)?.let { PidParser.parseCustomPid(it, "221202", "A") } ?: 0.0
                    val h3 = safeQuery("221203", 1200L)?.let { PidParser.parseCustomPid(it, "221203", "A") } ?: 0.0
                    val h4 = safeQuery("221204", 1200L)?.let { PidParser.parseCustomPid(it, "221204", "A") } ?: 0.0
                    misfireHistoryTotal = (h1 + h2 + h3 + h4).toInt().coerceAtLeast(0)
                    misfireHistFailCount = 0
                    gotAnyValidData = true
                } else if (rawH1 != null && (rawH1.uppercase().contains("NO DATA") || rawH1.uppercase().contains("7F 22"))) {
                    misfireHistFailCount++
                    if (misfireHistFailCount >= 3) misfireHistUnsupported = true
                }
                delay(stepDelay)
            }

            // 6. PID mở rộng tùy chỉnh (CVT/AT/DCT, tuổi thọ dầu...) — phân tầng tần suất an toàn CAN bus
            // Nếu có đổi header ECU (ATSH) thì quét mỗi 10 vòng (~12s); cùng header mặc định thì mỗi 5 vòng (~6s)
            val customCfg = prefs.customPidConfig
            val customPollModulo = if (customCfg.header.isNotBlank()) 10 else 5
            if (customCfg.enabled && customCfg.command.isNotBlank() && (pollCycleCount == 3 || pollCycleCount % customPollModulo == 0)) {
                queryCustomPidInternal(customCfg)?.let { parsed ->
                    val isTempPid = customCfg.unit.contains("°C", ignoreCase = true) || customCfg.unit.equals("C", ignoreCase = true)
                    // Lọc byte rác 0x00 -> -40°C khi xe tắt máy hoặc hộp số đang ngủ
                    if (isTempPid && (parsed <= -39.5 || ((rpm ?: 0) <= 50 && parsed <= -35.0))) {
                        customVal = null
                    } else {
                        customVal = parsed
                        gotAnyValidData = true
                    }
                }
                delay(stepDelay)
            }


            // 7. Thăm dò cảm biến dây an toàn & cửa mở từ BCM (tự tắt nếu adapter không hỗ trợ sau 3 lần thử)
            if (prefs.bodySensorProbeEnabled && !bodySensorUnsupported && pollCycleCount % 4 == 3) {
                val (sb, door) = queryBodySensorsSafe()
                if (sb != null || door != null) {
                    bodyProbeFailCount = 0
                    seatbeltUnbuckled = sb
                    doorAjar = door
                } else {
                    bodyProbeFailCount++
                    if (bodyProbeFailCount >= 3) {
                        bodySensorUnsupported = true
                    }
                }
                delay(stepDelay)
            }

            // 7B. Tự động canh đèn Check Engine (PID 0101) mỗi 15 vòng (~15 giây) -> bật đèn thì tự đọc mã lỗi Mode 03 ngay
            if (pollCycleCount == 4 || pollCycleCount % 15 == 0) {
                val raw0101 = safeQuery("0101", 1500L)
                val milPair = raw0101?.let { PidParser.parseMilAndDtcCount(it) }
                if (milPair != null) {
                    val (milOn, dtcCount) = milPair
                    if (milOn || dtcCount > 0) {
                        val raw03 = safeQuery("03", 2500L)
                        val codes = raw03?.let { DtcParser.parseDtcCodes(it, "43") }.orEmpty()
                        val codeSet = codes.toSet()
                        if ((milOn && !lastMilOnState) || (codeSet.isNotEmpty() && codeSet != lastReportedDtcSet)) {
                            lastMilOnState = milOn
                            lastReportedDtcSet = codeSet
                            onNewActiveDtcDetected(milOn, codes)
                        }
                    } else {
                        lastMilOnState = false
                        lastReportedDtcSet = emptySet()
                    }
                }
                delay(stepDelay)
            }

            if (gotAnyValidData) {
                consecutiveNoData = 0
                latestTelemetry = latestTelemetry.copy(
                    coolantTempC = ect,
                    voltageV = volt,
                    voltageSource = voltSrc,
                    rpm = rpm,
                    speedKmh = speed,
                    engineLoadPct = load,
                    throttlePct = throttle,
                    intakeTempC = iat,
                    mapKpa = mapKpa,
                    stftPct = stft,
                    ltftPct = ltft,
                    fuelLevelPct = fuelLevelPct,
                    ambientTempC = ambientTempC ?: FytSyuCanbusBridge.getFreshAmbientTempC(),
                    oilTempC = oilTempC,
                    acPressureKpa = acPressureKpa,
                    catalystTempC = catalystTempC,
                    coolingFanPct = coolingFanPct,
                    misfireCylTotal = misfireCylTotal,
                    mafGramsPerSec = mafGramsPerSec,
                    timingAdvanceDeg = timingAdvanceDeg,
                    o2B1S1Volts = o2B1S1Volts,
                    o2B1S2Volts = o2B1S2Volts,
                    baroKpa = baroKpa,
                    distSinceClearKm = distSinceClearKm,
                    warmupsSinceClear = warmupsSinceClear,
                    evapPurgePct = evapPurgePct,
                    knockVolts = knockVolts,
                    misfireHistoryTotal = misfireHistoryTotal,
                    customPidLabel = if (customCfg.enabled) customCfg.name else "",
                    customPidValue = if (customCfg.enabled) customVal else null,
                    customPidUnit = if (customCfg.enabled) customCfg.unit else "",
                    seatbeltUnbuckled = seatbeltUnbuckled,
                    doorAjar = doorAjar,
                    lastUpdatedMs = System.currentTimeMillis()
                )
                onTelemetryUpdated(latestTelemetry)
                if (pollCycleCount == 5 || pollCycleCount % 25 == 0) {
                    saveObdCapabilityMatrix(latestTelemetry, customCfg)
                }
            } else {
                consecutiveNoData++
                if (consecutiveNoData == 2) {
                    // Thử khôi phục nhanh CAN bus (hay gặp ngay sau cú đề nổ sụt áp ~9V hoặc đổi header ATSH)
                    runCatching {
                        safeQuery("ATSH7DF", 1200L)
                        safeQuery("0100", 2000L)
                    }
                }
                if (consecutiveNoData >= 4) {
                    throw IOException("ECU mất đồng bộ CAN bus (tự khởi động lại kết nối Vgate)")
                }
            }
        }
    }

    private fun saveObdCapabilityMatrix(t: TelemetryData, customCfg: CustomPidConfig) {
        val autoLines = mutableListOf<String>()
        val manualLines = mutableListOf<String>()

        // Tầng nhanh (~1 giây)
        if (t.coolantTempC != null) autoLines.add("• Nước làm mát (ECT) & cảnh báo sớm tăng nhiệt — ~1 giây/lần")
        else manualLines.add("• Nhiệt độ nước làm mát (ECT) — ECU chưa phản hồi")
        if (t.voltageV != null) autoLines.add("• Điện áp ắc quy & máy phát — ~1 giây/lần")
        else manualLines.add("• Điện áp ắc quy/máy phát — kiểm tra đồng hồ đo")
        if (t.rpm != null) autoLines.add("• Vòng tua máy (RPM) & cảnh báo tua cao — ~1 giây/lần")
        if (t.speedKmh != null) autoLines.add("• Tốc độ xe OBD2 — ~1 giây/lần")

        // Tầng trung bình (~3 giây)
        if (t.engineLoadPct != null) autoLines.add("• Tải động cơ & cảnh báo ngắt điều hòa leo dốc — ~3 giây/lần")
        if (t.throttlePct != null) autoLines.add("• Vị trí bướm ga — ~3 giây/lần")
        if (t.stftPct != null || t.ltftPct != null) autoLines.add("• Hòa khí xăng-gió (STFT/LTFT) — ~3 giây/lần")
        else manualLines.add("• Hòa khí xăng-gió (Fuel Trim) — xe không trả PID 0106/0107")

        // Tầng chậm (~15-20 giây)
        autoLines.add("• Đèn Check Engine & tự đọc mã lỗi (0101 / Mode 03) — ~15 giây/lần")
        if (!fuelLevelUnsupported && t.fuelLevelPct != null) {
            autoLines.add("• Mức xăng còn lại (PID 012F) — ~20 giây/lần")
        } else {
            manualLines.add("• Mức xăng OBD2 — ECU không cấp (xem đồng hồ taplo)")
        }
        if (!ambientTempUnsupported && t.ambientTempC != null) {
            autoLines.add("• Nhiệt độ môi trường ngoài xe (PID 0146) — ~20 giây/lần")
        }
        if (!oilTempUnsupported && t.oilTempC != null) {
            val tStr = String.format(java.util.Locale.US, "%.0f°C", t.oilTempC)
            autoLines.add("• Nhiệt độ dầu máy ECU (PID 22005C: $tStr) & cảnh báo quá nhiệt dầu — ~15 giây/lần")
        }
        if (!acPressureUnsupported && t.acPressureKpa != null) {
            val kpaStr = String.format(java.util.Locale.US, "%.0f kPa", t.acPressureKpa)
            autoLines.add("• Áp suất gas điều hòa A/C (PID 221144: $kpaStr) & cảnh báo hụt/quá áp — ~20 giây/lần")
        }
        if (!catalystUnsupported && t.catalystTempC != null) {
            val catStr = String.format(java.util.Locale.US, "%.0f°C", t.catalystTempC)
            autoLines.add("• Nhiệt độ bầu xúc tác khí thải (PID 013C: $catStr) — ~25 giây/lần")
        }
        if (!coolingFanUnsupported && t.coolingFanPct != null) {
            val fanStr = String.format(java.util.Locale.US, "%.0f%%", t.coolingFanPct)
            autoLines.add("• Lệnh quạt két nước ECU (PID 2211A1: $fanStr) — ~20 giây/lần")
        }
        if (!misfireUnsupported && t.misfireCylTotal != null) {
            autoLines.add("• Giám sát bỏ máy 4 xi-lanh (PID 2211EA..ED: ${t.misfireCylTotal} lần) — ~30 giây/lần")
        }

        // PID mở rộng (CVT/dầu số/tuổi thọ dầu...)
        if (customCfg.enabled && customCfg.command.isNotBlank()) {
            val secLabel = if (customCfg.header.isNotBlank()) "~12 giây/lần (đổi ECU an toàn)" else "~6 giây/lần"
            if (t.customPidValue != null) {
                autoLines.add("• PID mở rộng: ${customCfg.name} — $secLabel")
            } else {
                manualLines.add("• PID mở rộng (${customCfg.name}) — chưa có phản hồi từ ECU")
            }
        } else {
            manualLines.add("• Nhiệt độ dầu hộp số / Tuổi thọ dầu — chưa bật PID mở rộng (bấm nút 'PID mở rộng' để dò)")
        }

        // Cảm biến thân xe BCM
        if (prefs.bodySensorProbeEnabled && !bodySensorUnsupported && (t.seatbeltUnbuckled != null || t.doorAjar != null)) {
            autoLines.add("• Dây an toàn / Cửa mở (BCM) — ~5 giây/lần")
        } else {
            manualLines.add("• Dây an toàn / Cửa mở qua OBD2 — xe không mở cổng BCM (xem đèn taplo)")
        }

        // Các hạng mục vật lý OBD2 không bao giờ đọc được
        manualLines.add("• Mực nước làm mát trong bình phụ, dầu máy trên que thăm, dầu phanh")
        manualLines.add("• Độ mòn má phanh, dây curoa, lốp xe / áp suất lốp (nếu không có TPMS riêng), gạt mưa")

        val ts = java.text.SimpleDateFormat("HH:mm dd/MM", java.util.Locale.getDefault()).format(java.util.Date())
        val sb = StringBuilder()
        sb.append("Cập nhật lần cuối: ").append(ts).append("\n\n")
        sb.append("✅ TỰ ĐỘNG GIÁM SÁT & NHẮC NHỞ QUA OBD2:\n")
        autoLines.forEach { sb.append(it).append("\n") }
        sb.append("\n🛠️ KHÔNG CÓ QUA OBD2 (CẦN KIỂM TRA THỦ CÔNG):\n")
        manualLines.forEach { sb.append(it).append("\n") }
        prefs.obdCapabilityMatrix = sb.toString().trim()
    }

    private suspend fun safeQuery(cmd: String, timeoutMs: Long = 2000L): String? {
        return ioMutex.withLock {
            val t = transport ?: throw IOException("Mất kết nối")
            t.sendCommand(cmd, timeoutMs)
        }
    }

    private suspend fun queryCustomPidInternal(cfg: CustomPidConfig): Double? {
        return ioMutex.withLock {
            val t = transport ?: return@withLock null
            val cleanHdr = cfg.header.trim().uppercase()
            val restoreHdr = if (cleanHdr.length > 3) "18DB33F1" else "7DF"
            try {
                if (cleanHdr.isNotBlank()) {
                    t.sendCommand("ATSH$cleanHdr", 1500L)
                }
                val raw = t.sendCommand(cfg.command, 2000L)
                if (cleanHdr.isNotBlank()) {
                    t.sendCommand("ATSH$restoreHdr", 1500L) // Khôi phục header broadcast 11-bit/29-bit
                }
                PidParser.parseCustomPid(raw, cfg.command, cfg.formula)
            } catch (_: Exception) {
                runCatching { if (cleanHdr.isNotBlank()) t.sendCommand("ATSH$restoreHdr", 1500L) }
                null
            }
        }
    }

    /**
     * Gửi lệnh thô có khóa đồng bộ (dùng cho Đọc/Xóa mã lỗi Mode 03/07/04 hoặc test PID mở rộng).
     */
    suspend fun executeExclusiveCommand(command: String, header: String = "", timeoutMs: Long = 3500L): String =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                val t = transport ?: throw IOException("Chưa kết nối tới ELM327")
                val cleanHdr = header.trim().uppercase()
                val restoreHdr = if (cleanHdr.length > 3) "18DB33F1" else "7DF"
                if (cleanHdr.isNotBlank()) {
                    t.sendCommand("ATSH$cleanHdr", 1500L)
                }
                try {
                    t.sendCommand(command, timeoutMs)
                } finally {
                    if (cleanHdr.isNotBlank()) {
                        runCatching { t.sendCommand("ATSH$restoreHdr", 1500L) }
                    }
                }
            }
        }


    private suspend fun queryBodySensorsSafe(): Pair<Boolean?, Boolean?> {
        return ioMutex.withLock {
            val t = transport ?: return@withLock (null to null)
            var sb: Boolean? = null
            var door: Boolean? = null
            try {
                t.sendCommand("ATSH${BodyStatusParser.BCM_HEADER}", 1200L)
                val rawSb = t.sendCommand(BodyStatusParser.SEATBELT_CMD, 1200L)
                sb = BodyStatusParser.parseSeatbeltUnbuckled(rawSb)
                val rawDoor = t.sendCommand(BodyStatusParser.DOOR_AJAR_CMD, 1200L)
                door = BodyStatusParser.parseDoorAjar(rawDoor)
            } catch (_: Exception) {
                // Bỏ qua nếu adapter/xe không phản hồi BCM trên HS-CAN
            } finally {
                runCatching { t.sendCommand("ATSH7DF", 1200L) }
            }
            sb to door
        }
    }

    private fun closeTransportQuietly() {
        runCatching { transport?.close() }
        transport = null
    }
}
