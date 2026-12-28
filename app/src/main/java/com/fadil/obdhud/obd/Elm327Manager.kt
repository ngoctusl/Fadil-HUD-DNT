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
    private var fuelLevelUnsupported = false
    private var fuelLevelFailCount = 0
    private var ambientTempUnsupported = false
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
        fuelLevelUnsupported = false
        fuelLevelFailCount = 0
        ambientTempUnsupported = false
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
                if (parsed42 != null) {
                    volt = parsed42
                    voltSrc = "ECU"
                    voltOk = true
                    gotAnyValidData = true
                } else if (raw42 != null && raw42.uppercase().contains("NO DATA") && pollCycleCount >= 3) {
                    controlModuleVoltUnsupported = true
                }
            }
            if (!voltOk) {
                safeQuery("ATRV")?.let { raw ->
                    PidParser.parseAtrvVoltage(raw)?.let {
                        volt = it
                        voltSrc = "ATRV"
                        gotAnyValidData = true
                    }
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

            // 6. PID mở rộng tùy chỉnh (ví dụ nhiệt độ dầu hộp số CVT) - đọc mỗi 3 vòng
            val customCfg = prefs.customPidConfig
            if (customCfg.enabled && customCfg.command.isNotBlank() && pollCycleCount % 3 == 0) {
                queryCustomPidInternal(customCfg)?.let {
                    customVal = it
                    gotAnyValidData = true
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
                    ambientTempC = ambientTempC,
                    customPidLabel = if (customCfg.enabled) customCfg.name else "",
                    customPidValue = if (customCfg.enabled) customVal else null,
                    customPidUnit = if (customCfg.enabled) customCfg.unit else "",
                    seatbeltUnbuckled = seatbeltUnbuckled,
                    doorAjar = doorAjar,
                    lastUpdatedMs = System.currentTimeMillis()
                )
                onTelemetryUpdated(latestTelemetry)
            } else {
                consecutiveNoData++
                if (consecutiveNoData >= 6) {
                    throw IOException("ECU không phản hồi (có thể đã tắt khóa máy)")
                }
            }
        }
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
