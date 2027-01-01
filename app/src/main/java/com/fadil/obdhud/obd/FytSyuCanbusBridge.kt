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

    // Mã cập nhật chuẩn FYT/SYU FinalCanbus (Module 7)
    private const val U_DOOR_ENGINE = 0
    private const val U_DOOR_FL = 1
    private const val U_DOOR_FR = 2
    private const val U_DOOR_RL = 3
    private const val U_DOOR_RR = 4
    private const val U_DOOR_BACK = 5
    private const val U_STEERING_CANDIDATES = 100

    // Mã cập nhật chuẩn FYT/SYU Main/Sound (Module 0 / 4)
    private const val U_MAIN_APP_ID = 0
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
            else -> return
        }
        val prev = map.put(updateCode, payload)
        if (recordingLiveDiffs && prev != null && prev != payload) {
            val tag = when (moduleCode) {
                MODULE_MAIN -> "MAIN"
                MODULE_CANBUS -> "CAN"
                else -> "SND"
            }
            val line = "$tag[$updateCode]: $prev → $payload"
            synchronized(liveDiffLock) {
                if (liveDiffLog.firstOrNull() != line) {
                    liveDiffLog.addFirst(line)
                    while (liveDiffLog.size > 40) liveDiffLog.removeLast()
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
                for (code in listOf(U_DOOR_ENGINE, U_DOOR_FL, U_DOOR_FR, U_DOOR_RL, U_DOOR_RR, U_DOOR_BACK, U_STEERING_CANDIDATES)) {
                    registerModuleCallback(mod, canbusCallback, code)
                }
            }
            soundModule?.let { mod ->
                registerModuleCallback(mod, soundCallback, U_SOUND_VOL)
                registerModuleCallback(mod, soundCallback, U_SOUND_MUTE)
            }
            mainModule?.let { mod ->
                registerModuleCallback(mod, mainCallback, U_MAIN_APP_ID)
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
     * Quét sâu TOÀN BỘ các mã IPC trên đầu OXPRO X360 (FYT/SYU com.syu.ms):
     * - Bước 1: Quét danh sách Module sống (0..15)
     * - Bước 2: Đăng ký nhận trạng thái hiện tại cho MAIN (0..60), SOUND (0..25), CANBUS (0..240)
     * - Bước 3: Nghe trực tiếp biến đổi (Live Diff) trong liveWatchSeconds giây để chủ xe thử
     *   tháo/cài dây an toàn, kéo phanh tay, bật đèn pha, mở cửa, đánh vô lăng, bật A/C...
     */
    fun runDeepCanbusScan(
        context: Context,
        liveWatchSeconds: Int = 10,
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
        if (tk != null && isConnected) {
            for (m in 0..15) {
                if (getRemoteModule(tk, m) != null) aliveModules.add(m)
            }
        }

        mainCodeValues.clear()
        canbusCodeValues.clear()
        soundCodeValues.clear()
        synchronized(liveDiffLock) { liveDiffLog.clear() }
        recordingLiveDiffs = false

        var mainRegOk = 0
        var canRegOk = 0
        var sndRegOk = 0

        if (isConnected) {
            onProgress("🔍 Bước 2/3: Đang quét MAIN (0..60), SOUND (0..25) & CANBUS (0..240)...")
            mainModule?.let { mod ->
                for (code in 0..60) {
                    if (registerModuleCallback(mod, mainCallback, code)) mainRegOk++
                }
            }
            soundModule?.let { mod ->
                for (code in 0..25) {
                    if (registerModuleCallback(mod, soundCallback, code)) sndRegOk++
                }
            }
            canbusModule?.let { mod ->
                for (code in 0..240) {
                    if (registerModuleCallback(mod, canbusCallback, code)) canRegOk++
                }
            }
            // Chờ 700ms để các callback khởi tạo đổ giá trị nền xong rồi mới bắt đầu ghi Live Diff
            runCatching { Thread.sleep(700) }
            recordingLiveDiffs = true

            val totalSec = liveWatchSeconds.coerceIn(3, 20)
            for (secLeft in totalSec downTo 1) {
                val diffCnt = synchronized(liveDiffLock) { liveDiffLog.size }
                onProgress(
                    "🎯 Bước 3/3: Đang nghe biến đổi trực tiếp (còn ${secLeft}s • bắt được $diffCnt thay đổi)\n" +
                    "Hãy thử: tháo/cài dây an toàn, kéo/hạ phanh tay, bật/tắt đèn pha, đánh vô lăng, mở 1 cánh cửa hoặc chỉnh A/C!"
                )
                runCatching { Thread.sleep(1000) }
            }
            recordingLiveDiffs = false
        }

        val diffs = synchronized(liveDiffLock) { liveDiffLog.toList() }
        val nonZeroMain = mainCodeValues.entries
            .filter { it.value != "0" && it.value != "0,0" }
            .sortedBy { it.key }
        val nonZeroCan = canbusCodeValues.entries
            .filter { it.value != "0" && it.value != "0,0" }
            .sortedBy { it.key }

        val baseReport = scanHeadUnitCanbusServices(appCtx)

        return buildString {
            appendLine("=== QUÉT SÂU CANBUS / MCU OXPRO X360 ===")
            appendLine("IPC: ${if (isConnected) "✅ ĐÃ KẾT NỐI" else "❌ CHƯA KẾT NỐI"} ($connectionNote)")
            appendLine("Module sống (0..15): ${if (aliveModules.isEmpty()) "Không có" else aliveModules.joinToString(", ")}")
            appendLine("Đăng ký: MAIN=$mainRegOk/61 (nhận ${mainCodeValues.size}) • CAN=$canRegOk/241 (nhận ${canbusCodeValues.size}) • SND=$sndRegOk/26")
            appendLine()
            appendLine("🔥 BIẾN ĐỔI BẮT ĐƯỢC KHI THỬ NGHIỆM (${diffs.size}):")
            if (diffs.isEmpty()) {
                appendLine("• Chưa thấy mã nào đổi trạng thái trong lúc thử (nếu IPC chưa kết nối thì ROM đang khóa bind com.syu.ms).")
            } else {
                diffs.take(30).forEach { appendLine("• $it") }
            }
            appendLine()
            appendLine("📌 MÃ MODULE_CANBUS KHÁC 0 (${nonZeroCan.size}/${canbusCodeValues.size} mã nhận được):")
            if (nonZeroCan.isEmpty()) {
                appendLine("• Không có mã Canbus nào khác 0")
            } else {
                appendLine(nonZeroCan.joinToString(" | ") { "[${it.key}]=${it.value}" })
            }
            appendLine()
            appendLine("📌 MÃ MODULE_MAIN KHÁC 0 (${nonZeroMain.size}/${mainCodeValues.size} mã nhận được):")
            if (nonZeroMain.isEmpty()) {
                appendLine("• Không có mã Main nào khác 0")
            } else {
                appendLine(nonZeroMain.joinToString(" | ") { "[${it.key}]=${it.value}" })
            }
            appendLine()
            append(baseReport)
        }
    }
}
