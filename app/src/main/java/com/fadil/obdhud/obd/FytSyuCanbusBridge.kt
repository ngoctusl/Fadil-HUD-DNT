package com.fadil.obdhud.obd

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cầu nối Binder IPC thuần phần mềm tới dịch vụ MCU & Canbus gốc của đầu Android FYT / SYU / OXPRO X360
 * (không cần lắp thêm phần cứng, không cần root):
 * - Kết nối trực tiếp vào `com.syu.ms` (`com.syu.ipc.IRemoteToolkit`) để đọc:
 *   + Trạng thái mở/đóng 4 cửa + cốp sau + nắp capo (Module 7 - Canbus).
 *   + Góc đánh lái vô lăng thật từ hộp Canbus (kể cả khi xe đứng yên).
 *   + Âm lượng loa MCU (0..36), độ sáng nền & tín hiệu số lùi (Module 0 - Main MCU).
 * - Tích hợp trình Quét dịch vụ Canbus/MCU trên thiết bị để chẩn đoán chính xác ROM OXPRO đang mở cổng nào.
 */
object FytSyuCanbusBridge {

    private const val DESC_TOOLKIT = "com.syu.ipc.IRemoteToolkit"
    private const val DESC_MODULE = "com.syu.ipc.IRemoteModule"
    private const val DESC_CALLBACK = "com.syu.ipc.IModuleCallback"

    private const val TX_GET_REMOTE_MODULE = IBinder.FIRST_CALL_TRANSACTION + 0
    private const val TX_MODULE_CMD = IBinder.FIRST_CALL_TRANSACTION + 0
    private const val TX_MODULE_GET = IBinder.FIRST_CALL_TRANSACTION + 1
    private const val TX_MODULE_REGISTER = IBinder.FIRST_CALL_TRANSACTION + 2
    private const val TX_MODULE_UNREGISTER = IBinder.FIRST_CALL_TRANSACTION + 3
    private const val TX_CALLBACK_UPDATE = IBinder.FIRST_CALL_TRANSACTION + 0

    private const val MODULE_MAIN = 0
    private const val MODULE_SOUND = 4
    private const val MODULE_CANBUS = 7
    private const val MODULE_TPMS = 8
    private const val MODULE_STEER = 10
    private const val MODULE_OBD = 12

    // Mã cập nhật chuẩn FYT/SYU FinalCanbus (Module 7)
    private const val U_DOOR_ENGINE = 0
    private const val U_DOOR_FL = 1
    private const val U_DOOR_FR = 2
    private const val U_DOOR_RL = 3
    private const val U_DOOR_RR = 4
    private const val U_DOOR_BACK = 5
    private const val U_STEERING_CANDIDATES = 100
    private const val U_CAN_COOLANT_TEMP = 200   // Nhiệt độ nước làm mát từ hộp Canbus (giá trị - 40 = °C)
    private const val U_CAN_PERCENT_201 = 201    // Giá trị % từ gói 0x4A/04 (GmAndraCarInfo tv_text5: %, KHÔNG phải nhiệt độ ngoài trời!)
    private const val U_CAN_BATTERY_VOLT = 203   // Điện áp thật ắc quy từ hộp Canbus/OXPRO (đơn vị 0.1V, VD 124 = 12.4V)
    private const val U_CAN_BOX_ID = 1000        // Mã nhận diện loại hộp CanBox đang cấu hình trên đầu OXPRO

    // Mã cập nhật chuẩn FYT/SYU Main/Sound (Module 0 / 4)
    private const val U_MAIN_APP_ID = 0
    private const val U_MAIN_ILL = 4             // Tín hiệu đèn pha / đèn lăng-téc (ILL): 0 = tắt, 1 = bật
    private const val U_MAIN_BACKCAR = 12
    private const val U_MAIN_BRIGHT_LEVEL = 17
    private const val U_SOUND_VOL = 2
    private const val U_SOUND_MUTE = 3

    // Mã nguồn phát âm thanh gốc của MCU FYT/SYU (Radio, BT Music A2DP, AUX, Audio/Video Player)
    private val MCU_MEDIA_APP_IDS = setOf(1, 3, 5, 8, 9, 10)

    @Volatile var isConnected: Boolean = false
        private set
    @Volatile var connectionNote: String = "Chưa kết nối"
        private set

    @Volatile var doorEngineOpen: Boolean = false
        private set
    @Volatile var doorFlOpen: Boolean = false
        private set
    @Volatile var doorFrOpen: Boolean = false
        private set
    @Volatile var doorRlOpen: Boolean = false
        private set
    @Volatile var doorRrOpen: Boolean = false
        private set
    @Volatile var doorTrunkOpen: Boolean = false
        private set
    @Volatile var hasDoorUpdate: Boolean = false
        private set

    @Volatile var liveCanbusSteeringDeg: Int? = null
        private set
    @Volatile var liveCanbusSteeringMs: Long = 0L
        private set

    @Volatile var liveMcuVolume: Int? = null
        private set
    @Volatile var liveMcuMuted: Boolean = false
        private set
    @Volatile var liveMcuAppId: Int? = null
        private set
    @Volatile var liveMcuBrightness: Int? = null
        private set
    @Volatile var liveReverseState: Boolean? = null
        private set
    @Volatile var liveHeadlightsOn: Boolean? = null
        private set
    @Volatile var liveHeadlightsMs: Long = 0L
        private set
    @Volatile var liveCanbusBatteryVolt: Double? = null
        private set
    @Volatile var liveCanbusBatteryVoltMs: Long = 0L
        private set
    @Volatile var liveCanBoxId: Int? = null
        private set
    @Volatile var liveCanbusCoolantC: Int? = null
        private set
    @Volatile var liveCanbusCoolantMs: Long = 0L
        private set
    @Volatile var liveCanbusAmbientTempC: Int? = null
        private set
    @Volatile var liveCanbusAmbientTempMs: Long = 0L
        private set

    fun getFreshAmbientTempC(maxAgeMs: Long = 300_000L): Int? {
        // Đã xác minh trực tiếp từ classes.dex (GmAndraCarInfo$1.onNotify): CAN[201] là đơn vị % (không phải °C ngoài trời).
        return null
    }

    fun getFreshCanbusCoolantC(maxAgeMs: Long = 120_000L): Int? {
        val t = liveCanbusCoolantC ?: return null
        if (System.currentTimeMillis() - liveCanbusCoolantMs > maxAgeMs) return null
        return t
    }

    fun getFreshBatteryVolt(maxAgeMs: Long = 120_000L): Double? {
        val v = liveCanbusBatteryVolt ?: return null
        if (System.currentTimeMillis() - liveCanbusBatteryVoltMs > maxAgeMs) return null
        return v
    }

    fun getFreshHeadlightsOn(): Boolean? = if (isConnected) liveHeadlightsOn else null

    fun isMcuMediaSourceActive(): Boolean {
        if (!isConnected) return false
        if (liveMcuMuted || liveMcuVolume == 0) return false
        val appId = liveMcuAppId ?: return false
        return appId in MCU_MEDIA_APP_IDS
    }

    private var boundContext: Context? = null
    private var toolkitBinder: IBinder? = null
    private var mainModule: IBinder? = null
    private var soundModule: IBinder? = null
    private var canbusModule: IBinder? = null

    private val recentEventsLock = Any()
    private val recentEvents = ArrayDeque<String>()

    // Kho lưu toàn bộ mã trả về khi chạy Quét Sâu Canbus/MCU OXPRO
    private val mainCodeValues = ConcurrentHashMap<Int, String>()
    private val canbusCodeValues = ConcurrentHashMap<Int, String>()
    private val soundCodeValues = ConcurrentHashMap<Int, String>()
    private val tpmsCodeValues = ConcurrentHashMap<Int, String>()
    private val steerCodeValues = ConcurrentHashMap<Int, String>()
    private val obdModCodeValues = ConcurrentHashMap<Int, String>()
    @Volatile private var recordingLiveDiffs: Boolean = false
    private val liveDiffLock = Any()
    private val liveDiffLog = ArrayDeque<String>()

    private fun logEvent(msg: String) {
        synchronized(recentEventsLock) {
            recentEvents.addFirst(msg)
            while (recentEvents.size > 12) recentEvents.removeLast()
        }
    }

    val anyDoorOpen: Boolean?
        get() = if (!hasDoorUpdate) null else (
            doorFlOpen || doorFrOpen || doorRlOpen || doorRrOpen || doorTrunkOpen || doorEngineOpen
        )

    fun buildOpenDoorsSummary(): String {
        if (!hasDoorUpdate) return ""
        val list = mutableListOf<String>()
        if (doorFlOpen) list.add("Cửa lái")
        if (doorFrOpen) list.add("Cửa phụ")
        if (doorRlOpen) list.add("Cửa sau trái")
        if (doorRrOpen) list.add("Cửa sau phải")
        if (doorTrunkOpen) list.add("Cốp sau")
        if (doorEngineOpen) list.add("Nắp capo")
        return list.joinToString(", ")
    }

    fun getFreshSteeringAngleDeg(maxAgeMs: Long = 15_000L): Int? {
        val deg = liveCanbusSteeringDeg ?: return null
        return if (System.currentTimeMillis() - liveCanbusSteeringMs <= maxAgeMs) deg else null
    }

    private fun makeCallbackStub(moduleCode: Int): Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(DESC_CALLBACK)
                return true
            }
            if (code == TX_CALLBACK_UPDATE) {
                runCatching {
                    data.enforceInterface(DESC_CALLBACK)
                    val updateCode = data.readInt()
                    val ints = data.createIntArray()
                    val flts = data.createFloatArray()
                    val strs = data.createStringArray()
                    handleModuleUpdate(moduleCode, updateCode, ints, flts, strs)
                    reply?.writeNoException()
                }
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val mainCallback by lazy { makeCallbackStub(MODULE_MAIN) }
    private val soundCallback by lazy { makeCallbackStub(MODULE_SOUND) }
    private val canbusCallback by lazy { makeCallbackStub(MODULE_CANBUS) }

    private fun formatPayload(ints: IntArray?, flts: FloatArray?, strs: Array<String>?): String {
        val parts = mutableListOf<String>()
        if (ints != null && ints.isNotEmpty()) parts.add(ints.take(6).joinToString(","))
        if (flts != null && flts.isNotEmpty()) parts.add("f:${flts.take(3).joinToString(",")}")
        val nonBlankStrs = strs?.filter { !it.isNullOrBlank() }.orEmpty()
        if (nonBlankStrs.isNotEmpty()) parts.add("s:${nonBlankStrs.take(2).joinToString("|")}")
        return parts.joinToString(" ")
    }

    private fun recordCodeValue(moduleCode: Int, updateCode: Int, payload: String) {
        if (payload.isBlank()) return
        val map = when (moduleCode) {
            MODULE_MAIN -> mainCodeValues
            MODULE_CANBUS -> canbusCodeValues
            MODULE_SOUND -> soundCodeValues
            MODULE_TPMS -> tpmsCodeValues
            MODULE_STEER -> steerCodeValues
            MODULE_OBD -> obdModCodeValues
            else -> return
        }
        val prev = map.put(updateCode, payload)
        if (recordingLiveDiffs && prev != null && prev != payload) {
            val tag = when (moduleCode) {
                MODULE_MAIN -> "MAIN"
                MODULE_CANBUS -> "CAN"
                MODULE_SOUND -> "SND"
                MODULE_TPMS -> "TPMS"
                MODULE_STEER -> "STEER"
                MODULE_OBD -> "OBD_M12"
                else -> "M$moduleCode"
            }
            val line = "$tag[$updateCode]: $prev → $payload"
            synchronized(liveDiffLock) {
                if (liveDiffLog.firstOrNull() != line) {
                    liveDiffLog.addFirst(line)
                    while (liveDiffLog.size > 60) liveDiffLog.removeLast()
                }
            }
        }
    }

    private fun handleModuleUpdate(
        moduleCode: Int,
        updateCode: Int,
        ints: IntArray?,
        flts: FloatArray?,
        strs: Array<String>?
    ) {
        val payload = formatPayload(ints, flts, strs)
        recordCodeValue(moduleCode, updateCode, payload)
        val v0 = ints?.firstOrNull() ?: return
        when (moduleCode) {
            MODULE_CANBUS -> {
                when (updateCode) {
                    U_DOOR_ENGINE -> { doorEngineOpen = (v0 != 0); hasDoorUpdate = true }
                    U_DOOR_FL -> { doorFlOpen = (v0 != 0); hasDoorUpdate = true }
                    U_DOOR_FR -> { doorFrOpen = (v0 != 0); hasDoorUpdate = true }
                    U_DOOR_RL -> { doorRlOpen = (v0 != 0); hasDoorUpdate = true }
                    U_DOOR_RR -> { doorRrOpen = (v0 != 0); hasDoorUpdate = true }
                    U_DOOR_BACK -> { doorTrunkOpen = (v0 != 0); hasDoorUpdate = true }
                    U_CAN_COOLANT_TEMP -> {
                        if (v0 in 10..210) {
                            liveCanbusCoolantC = v0 - 40
                            liveCanbusCoolantMs = System.currentTimeMillis()
                        }
                    }
                    U_CAN_PERCENT_201 -> {
                        if (v0 in 0..100) {
                            liveCanbusAmbientTempC = v0
                            liveCanbusAmbientTempMs = System.currentTimeMillis()
                        }
                    }
                    U_CAN_BATTERY_VOLT -> {
                        if (v0 in 80..175) {
                            liveCanbusBatteryVolt = v0 / 10.0
                            liveCanbusBatteryVoltMs = System.currentTimeMillis()
                        }
                    }
                    U_CAN_BOX_ID -> {
                        liveCanBoxId = v0
                    }
                    else -> {
                        // Một số hộp Canbus gửi góc vô lăng trên các mã 35..120 (giá trị -540..540 hoặc 0..1080 tâm 540)
                        if (updateCode in 30..130 && (v0 in -540..540 || v0 in 541..1080)) {
                            val deg = if (v0 in 541..1080) v0 - 540 else v0
                            if (deg in -540..540) {
                                liveCanbusSteeringDeg = deg
                                liveCanbusSteeringMs = System.currentTimeMillis()
                            }
                        }
                    }
                }
                logEvent("CAN[$updateCode]=${ints.take(3).joinToString(",")}")
            }
            MODULE_SOUND -> {
                when (updateCode) {
                    U_SOUND_VOL -> {
                        if (v0 in 0..40) {
                            liveMcuVolume = v0
                            com.fadil.obdhud.service.OxproAccessibilityService.lastKnownMcuVolume = v0
                            logEvent("SND_VOL=$v0")
                        }
                    }
                    U_SOUND_MUTE -> {
                        liveMcuMuted = (v0 != 0)
                        logEvent("SND_MUTE=$v0")
                    }
                }
            }
            MODULE_MAIN -> {
                when (updateCode) {
                    U_MAIN_APP_ID -> {
                        if (v0 in 0..64) {
                            liveMcuAppId = v0
                            logEvent("MAIN_APP=$v0")
                        }
                    }
                    U_MAIN_ILL -> {
                        liveHeadlightsOn = (v0 != 0)
                        liveHeadlightsMs = System.currentTimeMillis()
                        logEvent("MAIN_ILL=$v0")
                    }
                    U_MAIN_BACKCAR -> {
                        liveReverseState = (v0 != 0)
                        logEvent("MAIN_REV=$v0")
                    }
                    U_MAIN_BRIGHT_LEVEL -> {
                        if (v0 in 0..100) {
                            liveMcuBrightness = v0
                            logEvent("MAIN_BRI=$v0")
                        }
                    }
                }
            }
        }
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            toolkitBinder = service
            if (service == null) {
                isConnected = false
                connectionNote = "Binder rỗng"
                return
            }
            isConnected = true
            connectionNote = "Đã kết nối ${name?.flattenToShortString().orEmpty()}"
            logEvent("CONNECTED ${name?.flattenToShortString()}")

            mainModule = getRemoteModule(service, MODULE_MAIN)
            soundModule = getRemoteModule(service, MODULE_SOUND)
            canbusModule = getRemoteModule(service, MODULE_CANBUS)

            canbusModule?.let { mod ->
                for (code in listOf(
                    U_DOOR_ENGINE, U_DOOR_FL, U_DOOR_FR, U_DOOR_RL, U_DOOR_RR, U_DOOR_BACK,
                    U_STEERING_CANDIDATES, U_CAN_COOLANT_TEMP, U_CAN_PERCENT_201, U_CAN_BATTERY_VOLT, U_CAN_BOX_ID
                )) {
                    registerModuleCallback(mod, canbusCallback, code)
                }
            }
            soundModule?.let { mod ->
                registerModuleCallback(mod, soundCallback, U_SOUND_VOL)
                registerModuleCallback(mod, soundCallback, U_SOUND_MUTE)
            }
            mainModule?.let { mod ->
                registerModuleCallback(mod, mainCallback, U_MAIN_APP_ID)
                registerModuleCallback(mod, mainCallback, U_MAIN_ILL)
                registerModuleCallback(mod, mainCallback, U_MAIN_BACKCAR)
                registerModuleCallback(mod, mainCallback, U_MAIN_BRIGHT_LEVEL)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isConnected = false
            toolkitBinder = null
            mainModule = null
            soundModule = null
            canbusModule = null
            connectionNote = "Đã ngắt kết nối IPC"
        }
    }

    private fun getRemoteModule(toolkit: IBinder, moduleCode: Int): IBinder? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESC_TOOLKIT)
            data.writeInt(moduleCode)
            val ok = toolkit.transact(TX_GET_REMOTE_MODULE, data, reply, 0)
            if (!ok) return null
            reply.readException()
            reply.readStrongBinder()
        } catch (_: Throwable) {
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun registerModuleCallback(module: IBinder, callback: Binder, updateCode: Int): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESC_MODULE)
            data.writeStrongBinder(callback)
            data.writeInt(updateCode)
            data.writeInt(1) // update immediately
            val ok = module.transact(TX_MODULE_REGISTER, data, reply, 0)
            if (ok) reply.readException()
            ok
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun unregisterModuleCallback(module: IBinder, callback: Binder, updateCode: Int): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESC_MODULE)
            data.writeStrongBinder(callback)
            data.writeInt(updateCode)
            val ok = module.transact(TX_MODULE_UNREGISTER, data, reply, 0)
            if (ok) reply.readException()
            ok
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun sendModuleCmd(module: IBinder?, cmdCode: Int, ints: IntArray): Boolean {
        if (module == null) return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESC_MODULE)
            data.writeInt(cmdCode)
            data.writeIntArray(ints)
            data.writeFloatArray(null)
            data.writeStringArray(null)
            val ok = module.transact(TX_MODULE_CMD, data, reply, 0)
            if (ok) reply.readException()
            ok
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun setMcuVolumeIpc(level: Int): Boolean {
        val mod = soundModule ?: return false
        val maxVol = com.fadil.obdhud.service.OxproAccessibilityService.lastKnownMcuMax.coerceIn(30, 100)
        val clamped = level.coerceIn(0, maxVol)
        val ok = sendModuleCmd(mod, 0, intArrayOf(clamped))
        if (ok) {
            liveMcuVolume = clamped
            com.fadil.obdhud.service.OxproAccessibilityService.lastKnownMcuVolume = clamped
        }
        return ok
    }

    fun stepMcuVolumeIpc(isRaise: Boolean, steps: Int = 2): Boolean {
        val mod = soundModule ?: return false
        val count = steps.coerceIn(1, 10)
        val cur = liveMcuVolume
        if (cur != null) {
            val maxVol = com.fadil.obdhud.service.OxproAccessibilityService.lastKnownMcuMax.coerceIn(30, 100)
            val target = (if (isRaise) cur + count else cur - count).coerceIn(0, maxVol)
            return setMcuVolumeIpc(target)
        }
        // Chuẩn FYT FinalSound.C_VOL = 0: -1 = VOL+, -2 = VOL-
        val code = if (isRaise) -1 else -2
        var anyOk = false
        repeat(count) {
            if (sendModuleCmd(mod, 0, intArrayOf(code))) anyOk = true
        }
        return anyOk
    }

    fun setMcuMuteIpc(mute: Boolean): Boolean {
        val mod = soundModule ?: return false
        // Chuẩn FYT FinalSound: C_VOL(0, [-3]) toggle mute hoặc C_MUTE(1, [0/1])
        val ok1 = sendModuleCmd(mod, 1, intArrayOf(if (mute) 1 else 0))
        if (ok1) return true
        return if (mute) sendModuleCmd(mod, 0, intArrayOf(-3)) else false
    }

    fun setMcuBrightnessIpc(percent0To100: Int): Boolean {
        val mod = mainModule ?: return false
        val clamped = percent0To100.coerceIn(5, 100)
        val ok = sendModuleCmd(mod, 14, intArrayOf(clamped))
        if (ok) liveMcuBrightness = clamped
        return ok
    }

    /**
     * Gửi lệnh thoát giao diện Camera 360 / AVM về màn hình chính qua Module 0 (Main MCU) của đầu FYT/SYU.
     */
    fun exitCamera360Ipc(): Boolean {
        val mod = mainModule ?: return false
        // C_APP_ID = 0 -> APP_ID_NULL(0) hoặc KEY_HOME trên FYT Main MCU
        val ok1 = sendModuleCmd(mod, 0, intArrayOf(0))
        return ok1
    }

    /**
     * Gửi lệnh phím Home vật lý qua FYT/SYU Main MCU (Module 0) nếu dịch vụ com.syu.ms đang kết nối.
     */
    fun pressHomeKeyIpc(): Boolean {
        val mod = mainModule ?: return false
        // FinalMain: C_APP_ID(0, [0]) thoát về màn hình chính trên đầu FYT/OXPRO
        return sendModuleCmd(mod, 0, intArrayOf(0))
    }

    fun connect(context: Context): Boolean {
        if (isConnected && toolkitBinder?.isBinderAlive == true) return true
        if (isConnected) {
            disconnect()
        }
        val appCtx = context.applicationContext
        boundContext = appCtx
        val candidates = mutableListOf<Intent>()
        for (act in listOf("com.syu.ms.toolkit", "com.syu.ms.main", "com.syu.ms.service")) {
            candidates.add(Intent(act).setPackage("com.syu.ms"))
        }
        candidates.add(Intent().setComponent(ComponentName("com.syu.ms", "app.ToolkitService")))
        candidates.add(Intent().setComponent(ComponentName("com.syu.ms", "com.syu.ms.ToolkitService")))

        // Quét thêm các service được export thật sự của com.syu.ms trên ROM này
        runCatching {
            val pi = appCtx.packageManager.getPackageInfo("com.syu.ms", PackageManager.GET_SERVICES)
            pi.services?.forEach { si ->
                if (si.exported) {
                    candidates.add(Intent().setComponent(ComponentName(si.packageName, si.name)))
                }
            }
        }

        for (intent in candidates) {
            val bound = runCatching {
                appCtx.bindService(intent, serviceConn, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
            if (bound) {
                connectionNote = "Đang bind ${intent.action ?: intent.component?.shortClassName ?: "com.syu.ms"}..."
                return true
            }
        }
        connectionNote = "ROM không mở bind com.syu.ms (chạy chế độ dự phòng Broadcast/Trợ năng)"
        return false
    }

    fun disconnect() {
        val ctx = boundContext ?: return
        runCatching { ctx.unbindService(serviceConn) }
        isConnected = false
        toolkitBinder = null
        mainModule = null
        soundModule = null
        canbusModule = null
        boundContext = null
    }

    fun buildCompactLiveSnapshot(): Pair<String, String> {
        val counts = "CAN:${canbusCodeValues.size} • MAIN:${mainCodeValues.size} • SOUND:${soundCodeValues.size} • STEER:${steerCodeValues.size} • TPMS:${tpmsCodeValues.size}"
        fun formatNonZero(tag: String, map: ConcurrentHashMap<Int, String>): String? {
            val active = map.entries
                .sortedBy { it.key }
                .filter { (_, v) -> v.isNotBlank() && v != "[0]" && v != "[0, 0]" && v != "[]" }
                .take(40)
            if (active.isEmpty()) return null
            return "$tag (${active.size}): " + active.joinToString("  |  ") { "[${it.key}]=${it.value}" }
        }
        val lines = listOfNotNull(
            formatNonZero("CANBUS", canbusCodeValues),
            formatNonZero("MAIN", mainCodeValues),
            formatNonZero("STEER", steerCodeValues),
            formatNonZero("TPMS", tpmsCodeValues),
            formatNonZero("SOUND", soundCodeValues),
            formatNonZero("OBD_MOD", obdModCodeValues)
        )
        return counts to lines.joinToString("\n")
    }

    fun getShortStatusLine(): String {
        val doorTxt = when {
            !hasDoorUpdate -> "chưa có gói cửa"
            anyDoorOpen == true -> "ĐANG MỞ: ${buildOpenDoorsSummary()}"
            else -> "tất cả cửa đóng kín"
        }
        val steerTxt = getFreshSteeringAngleDeg()?.let { "${it}°" } ?: "--"
        val mcuMax = com.fadil.obdhud.service.OxproAccessibilityService.lastKnownMcuMax.coerceIn(10, 100)
        val volTxt = liveMcuVolume?.let { "$it/$mcuMax" } ?: "--"
        return if (isConnected) {
            "✓ Canbus/MCU IPC: Đã kết nối (Cửa: $doorTxt • Vô lăng: $steerTxt • Loa MCU: $volTxt)"
        } else {
            "○ Canbus/MCU IPC: $connectionNote"
        }
    }

    /**
     * Quét toàn bộ dịch vụ Canbus / MCU / Car OEM đang cài trên đầu Android OXPRO X360.
     */
    @Suppress("DEPRECATION")
    fun scanHeadUnitCanbusServices(context: Context): String {
        val appCtx = context.applicationContext
        if (!isConnected) connect(appCtx)
        val pm = appCtx.packageManager
        val oemPrefixes = listOf(
            "com.syu.", "com.fyt.", "com.ts.", "com.xyauto.", "com.canbus",
            "com.microntek.", "com.jancar.", "com.tw.", "com.qf.", "com.autochips.", "com.car."
        )
        val foundPkgs = mutableListOf<String>()
        runCatching {
            val apps = pm.getInstalledApplications(0)
            for (app in apps) {
                val pkg = app.packageName
                val low = pkg.lowercase(Locale.ROOT)
                if (oemPrefixes.any { low.startsWith(it) } || low.contains("canbus") || low.contains("mcu")) {
                    val exportedSvcs = runCatching {
                        pm.getPackageInfo(pkg, PackageManager.GET_SERVICES).services
                            ?.filter { it.exported }
                            ?.map { it.name.substringAfterLast('.') }
                            .orEmpty()
                    }.getOrDefault(emptyList())
                    val svcNote = if (exportedSvcs.isNotEmpty()) " [Exported: ${exportedSvcs.take(4).joinToString(", ")}]" else ""
                    foundPkgs.add("• $pkg$svcNote")
                }
            }
        }
        val evSnapshot = synchronized(recentEventsLock) { recentEvents.take(6).joinToString(" | ") }
        return buildString {
            appendLine("=== CHẨN ĐOÁN CANBUS / MCU OXPRO ===")
            appendLine("Trạng thái IPC: ${if (isConnected) "✅ ĐÃ KẾT NỐI" else "○ Chưa kết nối"} ($connectionNote)")
            appendLine("Module: Main=${mainModule != null}, Sound=${soundModule != null}, Canbus=${canbusModule != null}")
            appendLine("Cửa xe: ${if (!hasDoorUpdate) "Chưa nhận gói" else if (anyDoorOpen == true) "MỞ (${buildOpenDoorsSummary()})" else "Đóng kín"}")
            val vOxproTxt = liveCanbusBatteryVolt?.let { String.format(Locale.US, "%.1fV (CAN[203])", it) } ?: "--"
            val illTxt = when (liveHeadlightsOn) { true -> "ĐANG BẬT (MAIN[4]=1)"; false -> "Đang tắt (MAIN[4]=0)"; null -> "--" }
        val ambTxt = liveCanbusAmbientTempC?.let { "${it}°C (CAN[201])" } ?: "--"
            val boxTxt = liveCanBoxId?.let { "$it (0x${Integer.toHexString(it)})" } ?: "--"
            appendLine("Điện áp OXPRO: $vOxproTxt  •  Đèn pha/ILL: $illTxt  •  Ngoài trời: $ambTxt")
            appendLine("CanBox ID (CAN[1000]): $boxTxt")
            appendLine("Vô lăng Canbus: ${getFreshSteeringAngleDeg()?.let { "$it°" } ?: "Chưa nhận gói"}  •  Loa MCU: ${liveMcuVolume?.let { "$it/36" } ?: "--"}")
            if (evSnapshot.isNotBlank()) {
                appendLine("Gói IPC gần nhất: $evSnapshot")
            }
            appendLine()
            appendLine("Gói hệ thống OEM tìm thấy (${foundPkgs.size}):")
            if (foundPkgs.isEmpty()) {
                appendLine("• Không thấy gói OEM (kiểm tra quyền QUERY_ALL_PACKAGES)")
            } else {
                foundPkgs.sorted().take(18).forEach { appendLine(it) }
            }
        }
    }

    /**
     * Quét sâu TOÀN DIỆN các mã IPC trên đầu OXPRO X360 (FYT/SYU com.syu.ms) không bỏ sót:
     * - Bước 1: Kiểm tra toàn bộ 16 Module (0..15) đang sống trên IRemoteToolkit
     * - Bước 2: Dùng callback quét tạm đăng ký đồng loạt 6 module liên quan đến xe:
     *     + MAIN (M0): 0..150 (đèn pha ILL, số lùi, phanh tay, độ sáng, ACC/MCU)
     *     + SOUND (M4): 0..35 (âm lượng, mute)
     *     + CANBUS (M7): 0..450 + 1000..1040 (cửa, điện áp CAN[203], CanBox ID CAN[1000], A/C, radar, cảnh báo...)
     *     + TPMS (M8): 0..40, STEER (M10): 0..30, OBD_M12 (M12): 0..40
     * - Bước 3: Nghe trực tiếp biến đổi (Live Diff) trong 20 giây trên cả 6 module rồi hủy đăng ký callback tạm sạch sẽ.
     */
    fun runDeepCanbusScan(
        context: Context,
        liveWatchSeconds: Int = 20,
        onProgress: (String) -> Unit = {}
    ): String {
        val appCtx = context.applicationContext
        onProgress("⏳ Bước 1/3: Đang kết nối IPC com.syu.ms...")
        if (!isConnected) {
            connect(appCtx)
            var waited = 0
            while (!isConnected && waited < 2500) {
                runCatching { Thread.sleep(150) }
                waited += 150
            }
        }

        val aliveModules = mutableListOf<Int>()
        val tk = toolkitBinder
        var tpmsMod: IBinder? = null
        var steerMod: IBinder? = null
        var obdMod: IBinder? = null
        if (tk != null && isConnected) {
            for (m in 0..15) {
                val b = getRemoteModule(tk, m)
                if (b != null) {
                    aliveModules.add(m)
                    when (m) {
                        MODULE_TPMS -> tpmsMod = b
                        MODULE_STEER -> steerMod = b
                        MODULE_OBD -> obdMod = b
                    }
                }
            }
        }

        mainCodeValues.clear()
        canbusCodeValues.clear()
        soundCodeValues.clear()
        tpmsCodeValues.clear()
        steerCodeValues.clear()
        obdModCodeValues.clear()
        synchronized(liveDiffLock) { liveDiffLog.clear() }
        recordingLiveDiffs = false

        var mainRegOk = 0
        var canRegOk = 0
        var sndRegOk = 0
        var tpmsRegOk = 0
        var steerRegOk = 0
        var obdRegOk = 0

        val mainRange = (0..150).toList()
        val sndRange = (0..35).toList()
        val canRange = (0..450).toList() + (1000..1040).toList()
        val tpmsRange = (0..40).toList()
        val steerRange = (0..30).toList()
        val obdRange = (0..40).toList()

        // Dùng callback tạm riêng cho phiên quét để sau khi quét xong hủy sạch, không ảnh hưởng callback thường trực
        val tmpMainCb = makeCallbackStub(MODULE_MAIN)
        val tmpSndCb = makeCallbackStub(MODULE_SOUND)
        val tmpCanCb = makeCallbackStub(MODULE_CANBUS)
        val tmpTpmsCb = makeCallbackStub(MODULE_TPMS)
        val tmpSteerCb = makeCallbackStub(MODULE_STEER)
        val tmpObdCb = makeCallbackStub(MODULE_OBD)

        if (isConnected) {
            onProgress("🔍 Bước 2/3: Đang quét toàn diện 6 module (MAIN 0..150 • CANBUS 0..450 & 1000..1040 • TPMS/STEER/OBD)...")
            mainModule?.let { mod ->
                for (code in mainRange) {
                    if (registerModuleCallback(mod, tmpMainCb, code)) mainRegOk++
                }
            }
            soundModule?.let { mod ->
                for (code in sndRange) {
                    if (registerModuleCallback(mod, tmpSndCb, code)) sndRegOk++
                }
            }
            canbusModule?.let { mod ->
                for (code in canRange) {
                    if (registerModuleCallback(mod, tmpCanCb, code)) canRegOk++
                }
            }
            tpmsMod?.let { mod ->
                for (code in tpmsRange) {
                    if (registerModuleCallback(mod, tmpTpmsCb, code)) tpmsRegOk++
                }
            }
            steerMod?.let { mod ->
                for (code in steerRange) {
                    if (registerModuleCallback(mod, tmpSteerCb, code)) steerRegOk++
                }
            }
            obdMod?.let { mod ->
                for (code in obdRange) {
                    if (registerModuleCallback(mod, tmpObdCb, code)) obdRegOk++
                }
            }

            // Chờ 900ms để toàn bộ callback khởi tạo đổ giá trị nền xong rồi mới bật ghi Live Diff
            runCatching { Thread.sleep(900) }
            recordingLiveDiffs = true

            val totalSec = liveWatchSeconds.coerceIn(5, 30)
            for (secLeft in totalSec downTo 1) {
                val diffCnt = synchronized(liveDiffLock) { liveDiffLog.size }
                onProgress(
                    "🎯 Bước 3/3: Đang nghe biến đổi trực tiếp 6 module (còn ${secLeft}s • bắt được $diffCnt thay đổi)\n" +
                    "Hãy thử lần lượt: tháo/cài dây an toàn, kéo/hạ phanh tay, bật/tắt đèn pha, đánh vô lăng, mở 1 cánh cửa, vào số R hoặc bấm nút vô lăng!"
                )
                runCatching { Thread.sleep(1000) }
            }
            recordingLiveDiffs = false

            // Hủy toàn bộ callback tạm để giữ CPU 0% sau khi quét
            mainModule?.let { mod -> for (code in mainRange) unregisterModuleCallback(mod, tmpMainCb, code) }
            soundModule?.let { mod -> for (code in sndRange) unregisterModuleCallback(mod, tmpSndCb, code) }
            canbusModule?.let { mod -> for (code in canRange) unregisterModuleCallback(mod, tmpCanCb, code) }
            tpmsMod?.let { mod -> for (code in tpmsRange) unregisterModuleCallback(mod, tmpTpmsCb, code) }
            steerMod?.let { mod -> for (code in steerRange) unregisterModuleCallback(mod, tmpSteerCb, code) }
            obdMod?.let { mod -> for (code in obdRange) unregisterModuleCallback(mod, tmpObdCb, code) }
        }

        val diffs = synchronized(liveDiffLock) { liveDiffLog.toList() }
        fun nonZeroOf(map: ConcurrentHashMap<Int, String>) = map.entries
            .filter { it.value != "0" && it.value != "0,0" && it.value != "0,0,0" }
            .sortedBy { it.key }

        val nonZeroMain = nonZeroOf(mainCodeValues)
        val nonZeroCan = nonZeroOf(canbusCodeValues)
        val nonZeroTpms = nonZeroOf(tpmsCodeValues)
        val nonZeroSteer = nonZeroOf(steerCodeValues)
        val nonZeroObdM12 = nonZeroOf(obdModCodeValues)

        val baseReport = scanHeadUnitCanbusServices(appCtx)

        return buildString {
            appendLine("=== QUÉT SÂU TOÀN DIỆN CANBUS / MCU OXPRO X360 ===")
            appendLine("IPC: ${if (isConnected) "✅ ĐÃ KẾT NỐI" else "❌ CHƯA KẾT NỐI"} ($connectionNote)")
            appendLine("Module sống (0..15): ${if (aliveModules.isEmpty()) "Không có" else aliveModules.joinToString(", ")}")
            appendLine("Phạm vi quét: MAIN=$mainRegOk/${mainRange.size} (nhận ${mainCodeValues.size}) • CAN=$canRegOk/${canRange.size} (nhận ${canbusCodeValues.size}) • SND=$sndRegOk/${sndRange.size}")
            appendLine("Module phụ: TPMS(M8)=$tpmsRegOk/${tpmsRange.size} (nhận ${tpmsCodeValues.size}) • STEER(M10)=$steerRegOk/${steerRange.size} (nhận ${steerCodeValues.size}) • OBD(M12)=$obdRegOk/${obdRange.size} (nhận ${obdModCodeValues.size})")
            appendLine()
            appendLine("🔥 BIẾN ĐỔI BẮT ĐƯỢC KHI THỬ NGHIỆM (${diffs.size}):")
            if (diffs.isEmpty()) {
                appendLine("• Chưa thấy mã nào đổi trạng thái trong lúc thử.")
            } else {
                diffs.take(45).forEach { appendLine("• $it") }
            }
            appendLine()
            appendLine("📌 MODULE_CANBUS (0..450 & 1000..1040) KHÁC 0 (${nonZeroCan.size}/${canbusCodeValues.size}):")
            if (nonZeroCan.isEmpty()) {
                appendLine("• Không có mã Canbus nào khác 0")
            } else {
                appendLine(nonZeroCan.joinToString(" | ") { "[${it.key}]=${it.value}" })
            }
            appendLine()
            appendLine("📌 MODULE_MAIN (0..150) KHÁC 0 (${nonZeroMain.size}/${mainCodeValues.size}):")
            if (nonZeroMain.isEmpty()) {
                appendLine("• Không có mã Main nào khác 0")
            } else {
                appendLine(nonZeroMain.joinToString(" | ") { "[${it.key}]=${it.value}" })
            }
            if (nonZeroTpms.isNotEmpty()) {
                appendLine()
                appendLine("📌 MODULE_TPMS (M8) KHÁC 0 (${nonZeroTpms.size}/${tpmsCodeValues.size}):")
                appendLine(nonZeroTpms.joinToString(" | ") { "[${it.key}]=${it.value}" })
            }
            if (nonZeroSteer.isNotEmpty()) {
                appendLine()
                appendLine("📌 MODULE_STEER (M10) KHÁC 0 (${nonZeroSteer.size}/${steerCodeValues.size}):")
                appendLine(nonZeroSteer.joinToString(" | ") { "[${it.key}]=${it.value}" })
            }
            if (nonZeroObdM12.isNotEmpty()) {
                appendLine()
                appendLine("📌 MODULE_OBD (M12) KHÁC 0 (${nonZeroObdM12.size}/${obdModCodeValues.size}):")
                appendLine(nonZeroObdM12.joinToString(" | ") { "[${it.key}]=${it.value}" })
            }
            appendLine()
            append(baseReport)
        }
    }

    // =========================================================================
    // QUÉT TỪNG BƯỚC THEO THAO TÁC (KHÔNG ĐẾM GIÂY, TỰ LỌC NHIỄU CAN[1019])
    // =========================================================================
    private val interactiveLock = Any()
    private val interactiveStepToken = AtomicInteger(0)
    private val interactiveValues = ConcurrentHashMap<String, String>()
    private val interactiveNoisyKeys = ConcurrentHashMap.newKeySet<String>()
    private val interactiveRawFramesSeen = ConcurrentHashMap<String, String>()
    private val interactivePendingChanges = mutableListOf<String>()
    @Volatile private var interactiveActive = false
    @Volatile private var interactiveCalibrating = false
    @Volatile private var interactiveArmed = false
    @Volatile private var interactiveCollectorScheduled = false
    @Volatile private var interactiveStepCallback: ((List<String>) -> Unit)? = null

    private var interactiveTmpMainCb: Binder? = null
    private var interactiveTmpSndCb: Binder? = null
    private var interactiveTmpCanCb: Binder? = null
    private var interactiveTmpTpmsCb: Binder? = null
    private var interactiveTmpSteerCb: Binder? = null
    private var interactiveTmpObdCb: Binder? = null
    private var interactiveTpmsMod: IBinder? = null
    private var interactiveSteerMod: IBinder? = null
    private var interactiveObdMod: IBinder? = null

    private val interactiveMainRange = (0..150).toList()
    private val interactiveSndRange = (0..35).toList()
    private val interactiveCanRange = (0..450).toList() + (1000..1040).toList()
    private val interactiveTpmsRange = (0..40).toList()
    private val interactiveSteerRange = (0..30).toList()
    private val interactiveObdRange = (0..40).toList()

    private fun makeInteractiveCallbackStub(moduleCode: Int): Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(DESC_CALLBACK)
                return true
            }
            if (code == TX_CALLBACK_UPDATE) {
                runCatching {
                    data.enforceInterface(DESC_CALLBACK)
                    val updateCode = data.readInt()
                    val ints = data.createIntArray()
                    val flts = data.createFloatArray()
                    val strs = data.createStringArray()
                    onInteractivePacket(moduleCode, updateCode, ints, flts, strs)
                    reply?.writeNoException()
                }
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private fun onInteractivePacket(
        moduleCode: Int,
        updateCode: Int,
        ints: IntArray?,
        flts: FloatArray?,
        strs: Array<String>?
    ) {
        if (!interactiveActive) return
        val payload = formatPayload(ints, flts, strs)
        if (payload.isBlank()) return

        // Giải mã riêng luồng gói thô CAN[1019] (0x2E <cmd> <len> ...) theo từng mã lệnh để không bị nhiễu trôi log!
        val key: String
        if (moduleCode == MODULE_CANBUS && updateCode == 1019) {
            if (ints == null || ints.size < 3 || ints[0] != 46) return
            val cmdByte = ints[1] and 0xFF
            val cmdHex = String.format(Locale.US, "0x%02X", cmdByte)
            val subLen = ints[2]
            val subId = ints.getOrNull(3) ?: 0
            key = "RAW_0x2E[$cmdHex/$subLen/$subId]"
            interactiveRawFramesSeen["RAW_0x2E[$cmdHex/$subLen]"] = payload
            // Bỏ qua 0x7D (điện áp/nhịp tim) và 0x4A (gói ghép nhiệt nước + nhiệt ngoài trời tự đổi định kỳ)
            if (cmdByte == 0x7D || cmdByte == 0x4A) return
        } else {
            val tag = when (moduleCode) {
                MODULE_MAIN -> "MAIN"
                MODULE_CANBUS -> "CAN"
                MODULE_SOUND -> "SND"
                MODULE_TPMS -> "TPMS"
                MODULE_STEER -> "STEER"
                MODULE_OBD -> "OBD_M12"
                else -> "M$moduleCode"
            }
            key = "$tag[$updateCode]"
        }

        val prev = interactiveValues.put(key, payload)

        // Trong pha học nền (1.8s), mã nào tự đổi khi chưa ai chạm vào sẽ bị đưa vào danh sách lọc nhiễu
        if (interactiveCalibrating) {
            if (prev != null && prev != payload) {
                interactiveNoisyKeys.add(key)
            }
            return
        }

        if (!interactiveArmed) return
        if (interactiveNoisyKeys.contains(key)) return

        val changeLine = when {
            prev != null && prev != payload -> "$key: $prev → $payload"
            prev == null && key.startsWith("RAW_0x2E[") -> "$key (gói mới): $payload"
            else -> return
        }

        val tokenSnapshot: Int
        var shouldSchedule = false
        synchronized(interactiveLock) {
            if (!interactiveArmed) return
            if (!interactivePendingChanges.contains(changeLine)) {
                interactivePendingChanges.add(changeLine)
            }
            tokenSnapshot = interactiveStepToken.get()
            if (!interactiveCollectorScheduled) {
                interactiveCollectorScheduled = true
                shouldSchedule = true
            }
        }

        if (shouldSchedule) {
            Thread {
                runCatching { Thread.sleep(450) }
                val collected: List<String>? = synchronized(interactiveLock) {
                    if (!interactiveActive || !interactiveArmed || interactiveStepToken.get() != tokenSnapshot) {
                        null
                    } else {
                        interactiveArmed = false
                        interactiveCollectorScheduled = false
                        val copy = interactivePendingChanges.toList()
                        interactivePendingChanges.clear()
                        copy
                    }
                }
                if (!collected.isNullOrEmpty()) {
                    interactiveStepCallback?.invoke(collected)
                }
            }.start()
        }
    }

    /**
     * Khởi động phiên quét từng bước tương tác (chạy trên background thread).
     * Tự kết nối IPC, đăng ký 6 module, học nền 1.8 giây để lọc sạch nhiễu tự nhảy (CAN[203], MAIN[41], MAIN[146]...).
     */
    fun startInteractiveCanbusSession(
        context: Context,
        onStatus: (String) -> Unit,
        onReady: (Boolean, String) -> Unit,
        onStepSignal: (List<String>) -> Unit
    ) {
        stopInteractiveCanbusSession()
        val appCtx = context.applicationContext
        interactiveStepCallback = onStepSignal
        interactiveValues.clear()
        interactiveNoisyKeys.clear()
        interactiveRawFramesSeen.clear()
        // Lọc sẵn toàn bộ các mã nền tự nhảy định kỳ trên OXPRO X360 + GM-RZ-09
        interactiveNoisyKeys.addAll(listOf(
            "CAN[200]", "CAN[201]", "CAN[203]",
            "MAIN[31]", "MAIN[41]", "MAIN[114]", "MAIN[115]", "MAIN[145]", "MAIN[146]"
        ))
        synchronized(interactiveLock) {
            interactivePendingChanges.clear()
            interactiveArmed = false
            interactiveCollectorScheduled = false
        }

        onStatus("⏳ Đang kết nối IPC com.syu.ms...")
        if (!isConnected) {
            connect(appCtx)
            var waited = 0
            while (!isConnected && waited < 2500) {
                runCatching { Thread.sleep(150) }
                waited += 150
            }
        }
        if (!isConnected) {
            onReady(false, "Chưa kết nối được IPC com.syu.ms ($connectionNote).")
            return
        }

        val tk = toolkitBinder
        interactiveTpmsMod = tk?.let { getRemoteModule(it, MODULE_TPMS) }
        interactiveSteerMod = tk?.let { getRemoteModule(it, MODULE_STEER) }
        interactiveObdMod = tk?.let { getRemoteModule(it, MODULE_OBD) }

        interactiveTmpMainCb = makeInteractiveCallbackStub(MODULE_MAIN)
        interactiveTmpSndCb = makeInteractiveCallbackStub(MODULE_SOUND)
        interactiveTmpCanCb = makeInteractiveCallbackStub(MODULE_CANBUS)
        interactiveTmpTpmsCb = makeInteractiveCallbackStub(MODULE_TPMS)
        interactiveTmpSteerCb = makeInteractiveCallbackStub(MODULE_STEER)
        interactiveTmpObdCb = makeInteractiveCallbackStub(MODULE_OBD)

        interactiveActive = true
        interactiveCalibrating = true

        onStatus("🔍 Đang đăng ký 6 module & học nền lọc nhiễu (3 giây — anh tạm giữ nguyên tay chưa thao tác vội)...")
        mainModule?.let { mod -> interactiveTmpMainCb?.let { cb -> for (c in interactiveMainRange) registerModuleCallback(mod, cb, c) } }
        soundModule?.let { mod -> interactiveTmpSndCb?.let { cb -> for (c in interactiveSndRange) registerModuleCallback(mod, cb, c) } }
        canbusModule?.let { mod -> interactiveTmpCanCb?.let { cb -> for (c in interactiveCanRange) registerModuleCallback(mod, cb, c) } }
        interactiveTpmsMod?.let { mod -> interactiveTmpTpmsCb?.let { cb -> for (c in interactiveTpmsRange) registerModuleCallback(mod, cb, c) } }
        interactiveSteerMod?.let { mod -> interactiveTmpSteerCb?.let { cb -> for (c in interactiveSteerRange) registerModuleCallback(mod, cb, c) } }
        interactiveObdMod?.let { mod -> interactiveTmpObdCb?.let { cb -> for (c in interactiveObdRange) registerModuleCallback(mod, cb, c) } }

        runCatching { Thread.sleep(3000) }
        interactiveCalibrating = false

        val boxTxt = liveCanBoxId?.let { "$it (0x${Integer.toHexString(it)})" } ?: "--"
        val verTxt = interactiveValues["CAN[1005]"] ?: "--"
        onReady(true, "Đã sẵn sàng! Hộp Canbus: $verTxt • CanBox ID: $boxTxt • Đã tự lọc ${interactiveNoisyKeys.size} mã nhiễu nền.")
    }

    /** Bật lắng nghe cho bước thao tác hiện tại (không đếm ngược). */
    fun armInteractiveStep() {
        synchronized(interactiveLock) {
            interactiveStepToken.incrementAndGet()
            interactivePendingChanges.clear()
            interactiveCollectorScheduled = false
            interactiveArmed = interactiveActive
        }
    }

    /** Tắt phiên quét từng bước & hủy sạch toàn bộ callback tạm. */
    fun stopInteractiveCanbusSession(): String {
        val wasActive = interactiveActive
        interactiveActive = false
        interactiveCalibrating = false
        synchronized(interactiveLock) {
            interactiveStepToken.incrementAndGet()
            interactiveArmed = false
            interactiveCollectorScheduled = false
            interactivePendingChanges.clear()
        }
        interactiveStepCallback = null

        if (wasActive) {
            mainModule?.let { mod -> interactiveTmpMainCb?.let { cb -> for (c in interactiveMainRange) unregisterModuleCallback(mod, cb, c) } }
            soundModule?.let { mod -> interactiveTmpSndCb?.let { cb -> for (c in interactiveSndRange) unregisterModuleCallback(mod, cb, c) } }
            canbusModule?.let { mod -> interactiveTmpCanCb?.let { cb -> for (c in interactiveCanRange) unregisterModuleCallback(mod, cb, c) } }
            interactiveTpmsMod?.let { mod -> interactiveTmpTpmsCb?.let { cb -> for (c in interactiveTpmsRange) unregisterModuleCallback(mod, cb, c) } }
            interactiveSteerMod?.let { mod -> interactiveTmpSteerCb?.let { cb -> for (c in interactiveSteerRange) unregisterModuleCallback(mod, cb, c) } }
            interactiveObdMod?.let { mod -> interactiveTmpObdCb?.let { cb -> for (c in interactiveObdRange) unregisterModuleCallback(mod, cb, c) } }
        }

        interactiveTmpMainCb = null
        interactiveTmpSndCb = null
        interactiveTmpCanCb = null
        interactiveTmpTpmsCb = null
        interactiveTmpSteerCb = null
        interactiveTmpObdCb = null
        interactiveTpmsMod = null
        interactiveSteerMod = null
        interactiveObdMod = null

        val boxTxt = liveCanBoxId?.let { "$it (0x${Integer.toHexString(it)})" } ?: "--"
        val verTxt = interactiveValues["CAN[1005]"] ?: "--"
        val vOxproTxt = liveCanbusBatteryVolt?.let { String.format(Locale.US, "%.1fV (CAN[203])", it) } ?: "--"
        val illTxt = when (liveHeadlightsOn) { true -> "ĐANG BẬT (MAIN[4]=1)"; false -> "Đang tắt (MAIN[4]=0)"; null -> "--" }
        val rawSummary = if (interactiveRawFramesSeen.isEmpty()) {
            "Không có"
        } else {
            interactiveRawFramesSeen.entries.sortedBy { it.key }.joinToString(" | ") { "${it.key}=${it.value}" }
        }
        return buildString {
            appendLine("Hộp Canbus: $verTxt  •  CanBox ID: $boxTxt")
            appendLine("Điện áp OXPRO: $vOxproTxt  •  Đèn pha/ILL: $illTxt")
            appendLine("Khung gói thô CAN[1019] đã thấy (${interactiveRawFramesSeen.size}):")
            appendLine(rawSummary)
        }
    }

    /**
     * Đọc trực tiếp bảng tên hằng số (U_* = mã số) từ gói hệ thống com.syu.canbus ngay trên đầu OXPRO X360
     * (không cần root, không đoán mò): tìm đúng class Callback_0061_* theo CanBox ID hiện tại (CAN[1000])
     * cùng FinalCanbus / FinalMain để xuất tên tiếng Anh chính chủ của từng mã.
     */
    @Suppress("DEPRECATION")
    fun dumpOfficialSyuCanbusCodeTable(context: Context): String {
        val appCtx = context.applicationContext
        if (!isConnected) {
            connect(appCtx)
            var waited = 0
            while (!isConnected && waited < 1500) {
                runCatching { Thread.sleep(150) }
                waited += 150
            }
        }
        val boxId = liveCanBoxId
        val canbusId = if (boxId != null) (boxId and 0xFFFF) else 61
        val carId = if (boxId != null) ((boxId ushr 16) and 0xFFFF) else 77
        val idPad4 = String.format(Locale.US, "%04d", canbusId)
        val idPad3 = String.format(Locale.US, "%03d", canbusId)

        val apkPath = runCatching {
            appCtx.packageManager.getApplicationInfo("com.syu.canbus", 0).sourceDir
        }.getOrNull() ?: return "❌ Không tìm thấy gói com.syu.canbus trên thiết bị này."

        // Bước 1: Quét toàn bộ Callback_0061_* và TẤT CẢ các lớp Final* trong APK (không lọc bớt)
        val matchedClasses = linkedSetOf<String>()
        val targetPatterns = listOf(
            "Callback_${idPad4}_",
            "Callback_${idPad3}_",
            "Callback_${canbusId}_",
            "/Final",
            ".Final"
        )

        runCatching {
            java.util.zip.ZipFile(apkPath).use { zf ->
                val entries = zf.entries()
                val regex = Regex("L([a-zA-Z0-9_/$]+(?:Callback_0*${canbusId}_[a-zA-Z0-9_$]*|Final[A-Za-z0-9_]+));")
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (!e.name.endsWith(".dex")) continue
                    val bytes = zf.getInputStream(e).use { it.readBytes() }
                    val latin = String(bytes, Charsets.ISO_8859_1)
                    regex.findAll(latin).forEach { m ->
                        val cls = m.groupValues[1].replace('/', '.')
                        if (!cls.contains('$')) matchedClasses.add(cls)
                    }
                }
            }
        }

        if (matchedClasses.isEmpty()) {
            runCatching {
                val df = dalvik.system.DexFile(apkPath)
                try {
                    val en = df.entries()
                    while (en.hasMoreElements()) {
                        val name = en.nextElement()
                        if (!name.contains('$') && targetPatterns.any { name.contains(it) }) {
                            matchedClasses.add(name)
                        }
                    }
                } finally {
                    runCatching { df.close() }
                }
            }
        }

        // Bước 2: Nạp ClassLoader từ com.syu.canbus
        val loaders = mutableListOf<ClassLoader>()
        runCatching {
            val pkgCtx = appCtx.createPackageContext(
                "com.syu.canbus",
                Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
            )
            loaders.add(pkgCtx.classLoader)
        }
        runCatching {
            loaders.add(dalvik.system.PathClassLoader(apkPath, appCtx.classLoader))
        }

        fun loadClassAny(name: String): Class<*>? {
            for (cl in loaders) {
                val c = runCatching { cl.loadClass(name) }.getOrNull()
                if (c != null) return c
            }
            return null
        }

        fun extractIntConstants(cls: Class<*>): List<Pair<Int, String>> {
            val out = mutableListOf<Pair<Int, String>>()
            val seen = mutableSetOf<String>()
            var cur: Class<*>? = cls
            var depth = 0
            while (cur != null && cur != Any::class.java && depth < 3) {
                runCatching {
                    for (f in cur!!.declaredFields) {
                        if (!java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                        if (f.type != Int::class.javaPrimitiveType) continue
                        val fname = f.name
                        if (!seen.add(fname)) continue
                        runCatching {
                            f.isAccessible = true
                            val v = f.getInt(null)
                            out.add(v to fname)
                        }
                    }
                }
                cur = cur.superclass
                depth++
            }
            return out.sortedWith(compareBy<Pair<Int, String>> { it.first }.thenBy { it.second })
        }

        val callbackClasses = matchedClasses.filter { it.contains("Callback_") }.sorted()
        val finalMainClass = matchedClasses.firstOrNull { it.endsWith(".FinalMain") }
        val finalCanbusClass = matchedClasses.firstOrNull { it.endsWith(".FinalCanbus") }
        val otherFinalClasses = matchedClasses.filter {
            val simple = it.substringAfterLast('.')
            simple.startsWith("Final") && simple != "FinalMain" && simple != "FinalCanbus"
        }.sorted()

        val rawReport = buildString {
            appendLine("=== BẢNG TÊN MÃ GỐC ĐẦY ĐỦ TỪ com.syu.canbus (KHÔNG LỌC) ===")
            appendLine("CanBox ID (CAN[1000]): ${boxId?.let { "$it (0x${Integer.toHexString(it)})" } ?: "mặc định 61"} → canbusId=$canbusId • carId=$carId")
            appendLine("APK: $apkPath")
            appendLine("Tìm thấy: Callback_$idPad4=${callbackClasses.size} • FinalMain=${finalMainClass != null} • FinalCanbus=${finalCanbusClass != null} • Final khác=${otherFinalClasses.size}")
            if (otherFinalClasses.isNotEmpty()) {
                appendLine("Các lớp Final khác: ${otherFinalClasses.joinToString(", ") { it.substringAfterLast('.') }}")
            }
            appendLine()

            // 1) TRỌN BỘ FinalMain (không lọc từ khóa!)
            if (finalMainClass != null) {
                val cls = loadClassAny(finalMainClass)
                if (cls != null) {
                    val mConsts = extractIntConstants(cls).filter { (_, n) -> n.startsWith("U_") }
                    appendLine("📌 TRỌN BỘ FinalMain (${mConsts.size} mã U_*):")
                    mConsts.forEach { (v, n) -> appendLine("  [$v] = $n") }
                    appendLine()
                }
            }

            // 2) TRỌN BỘ FinalCanbus (không lọc khoảng 0..30 nữa — hiện sạch 0..1200!)
            if (finalCanbusClass != null) {
                val cls = loadClassAny(finalCanbusClass)
                if (cls != null) {
                    val uConsts = extractIntConstants(cls).filter { (_, n) -> n.startsWith("U_") }
                    appendLine("📌 TRỌN BỘ FinalCanbus (${uConsts.size} mã U_*):")
                    uConsts.forEach { (v, n) -> appendLine("  [$v] = $n") }
                    appendLine()
                }
            }

            // 3) Các lớp Final khác (FinalSound, FinalSteer, FinalTpms, FinalObd, Final360...)
            for (fName in otherFinalClasses) {
                val cls = loadClassAny(fName) ?: continue
                val uConsts = extractIntConstants(cls).filter { (_, n) -> n.startsWith("U_") }
                if (uConsts.isNotEmpty()) {
                    appendLine("📌 ${fName.substringAfterLast('.')} (${uConsts.size} mã U_*):")
                    uConsts.take(200).forEach { (v, n) -> appendLine("  [$v] = $n") }
                    if (uConsts.size > 200) {
                        appendLine("  ... (còn ${uConsts.size - 200} mã nữa)")
                    }
                    appendLine()
                }
            }

            // 4) Callback_0061_* (đầy đủ)
            if (callbackClasses.isEmpty()) {
                appendLine("⚠️ Không thấy class Callback_$idPad4 trong APK.")
            } else {
                for (clsName in callbackClasses.take(3)) {
                    appendLine("📌 CLASS: ${clsName.substringAfterLast('.')}")
                    val cls = loadClassAny(clsName)
                    if (cls == null) {
                        appendLine("• Không nạp được ClassLoader cho $clsName")
                        continue
                    }
                    val consts = extractIntConstants(cls).filter { (_, n) -> n.startsWith("U_") }
                    appendLine("• Tổng mã U_*: ${consts.size}")
                    consts.forEach { (v, n) -> appendLine("  [$v] = $n") }
                    appendLine()
                }
            }
        }

        // Lưu thêm file .txt vào Download để gửi thẳng 1 file khỏi cần chụp nhiều ảnh
        val savedNote = saveFullDumpToDownloads(appCtx, rawReport)
        return if (savedNote != null) {
            "💾 Đã lưu file trọn bộ: $savedNote\n\n$rawReport"
        } else {
            rawReport
        }
    }

    private fun saveFullDumpToDownloads(ctx: Context, content: String): String? {
        val fileName = "Fadil_Canbus_Full_Dump.txt"
        return runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val resolver = ctx.contentResolver
                val collection = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
                runCatching {
                    resolver.delete(
                        collection,
                        "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME}=?",
                        arrayOf(fileName)
                    )
                }
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = resolver.insert(collection, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                    return@runCatching "Download/$fileName"
                }
            }
            val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val outFile = java.io.File(dir, fileName)
            outFile.writeText(content, Charsets.UTF_8)
            outFile.absolutePath
        }.getOrNull()
    }
}
